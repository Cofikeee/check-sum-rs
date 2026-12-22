"""Install the schema once and publish each analytics snapshot in one transaction."""
from functools import lru_cache
import os
from pathlib import Path

from jinja2 import Environment, StrictUndefined
import psycopg
from psycopg import sql

SQL = Path(__file__).with_name("sql")
TABLES = ("d_shop", "d_receipt", "d_product", "_receipt_item", "_manual_item", "f_purchase")


@lru_cache
def model(table):
    macros = (SQL / "normalize_text.sql").read_text()
    template = (SQL / f"{table}.sql").read_text()
    return Environment(undefined=StrictUndefined).from_string(macros + template).render()


def rebuild(db, *, install=False):
    # DELETE preserves grants and lets concurrent readers finish using the previous snapshot.
    for table in TABLES:
        query = model(table)
        if install:
            db.execute(f"CREATE TABLE star.{table} AS {query} WITH NO DATA")
        else:
            db.execute(f"DELETE FROM star.{table}")
        db.execute(f"INSERT INTO star.{table} {query}")
        if table == "d_product":
            db.execute("""
                INSERT INTO star.d_product_id_map (product_key, id)
                SELECT product_key, id FROM star.d_product ON CONFLICT DO NOTHING
            """)


def initialize(dsn, *, api_password=None, backup_password=None):
    with psycopg.connect(dsn) as db:
        db.execute("SELECT pg_advisory_xact_lock(7358104)")
        if db.execute("SELECT to_regclass('stg.receipts')").fetchone()[0] is None:
            db.execute((SQL / "schema.sql").read_text())
            rebuild(db, install=True)
        db.execute((SQL / "usage.sql").read_text())
        db.execute((SQL / "delete_purchase.sql").read_text())
        if api_password and backup_password:
            for role, password in (("family_api", api_password), ("family_backup", backup_password)):
                if not db.execute("SELECT 1 FROM pg_roles WHERE rolname=%s", (role,)).fetchone():
                    db.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(
                        sql.Identifier(role), sql.Literal(password)))
            db.execute("""
                GRANT USAGE ON SCHEMA stg, star TO family_api;
                GRANT SELECT ON ALL TABLES IN SCHEMA stg, star TO family_api;
                GRANT INSERT ON stg.ai_usage, stg.receipts, stg.receipt_items, stg.family_entries,
                    stg.input_entries, stg.card_entries, stg.card_aliases TO family_api;
                GRANT USAGE ON ALL SEQUENCES IN SCHEMA stg TO family_api;
                GRANT EXECUTE ON FUNCTION stg.delete_purchase(boolean, bigint) TO family_api;
                GRANT pg_read_all_data TO family_backup;
            """)


if __name__ == "__main__":
    initialize(os.environ["DATABASE_URL"], api_password=os.environ["API_PASSWORD"],
               backup_password=os.environ["BACKUP_PASSWORD"])
