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
    db.execute("SET LOCAL TIME ZONE 'Europe/Belgrade'")
    # Avoid repeated regex normalization in nested loops over the product catalogue.
    db.execute("SET LOCAL enable_nestloop = off")
    db.execute("SET LOCAL jit = off")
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


def initialize(dsn, *, api_password=None, backup_password=None, worker_password=None):
    with psycopg.connect(dsn) as db:
        db.execute("SELECT pg_advisory_xact_lock(7358104)")
        fresh = db.execute("SELECT to_regclass('stg.receipts')").fetchone()[0] is None
        if fresh:
            db.execute((SQL / "schema.sql").read_text())
        db.execute((SQL / "card_matches.sql").read_text())
        db.execute((SQL / "edits.sql").read_text())
        if fresh:
            rebuild(db, install=True)
        # Older installations materialized amounts as integers. Recompute from
        # the original decimal strings, including dates near local midnight.
        if db.execute("""
            SELECT 1 FROM information_schema.columns WHERE table_schema='star'
            AND ((table_name='d_receipt' AND column_name='total')
              OR (table_name='f_purchase' AND column_name IN ('unit_price','line_total')))
            AND data_type='integer' LIMIT 1
        """).fetchone():
            db.execute("SELECT pg_advisory_xact_lock(7358103)")
            db.execute("ALTER TABLE star.d_receipt ALTER COLUMN total TYPE numeric")
            db.execute("""ALTER TABLE star.f_purchase ALTER COLUMN unit_price TYPE numeric,
                          ALTER COLUMN line_total TYPE numeric""")
            rebuild(db)
        db.execute((SQL / "sync.sql").read_text())
        db.execute((SQL / "usage.sql").read_text())
        db.execute((SQL / "price_catalogue.sql").read_text())
        db.execute((SQL / "delete_purchase.sql").read_text())
        db.execute((SQL / "upgrade_receipt.sql").read_text())
        for role, password in (("family_api", api_password), ("family_backup", backup_password),
                               ("family_worker", worker_password)):
            if password and not db.execute("SELECT 1 FROM pg_roles WHERE rolname=%s", (role,)).fetchone():
                db.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(
                    sql.Identifier(role), sql.Literal(password)))
        if worker_password:
            db.execute("""
                GRANT USAGE ON SCHEMA stg, meta, star TO family_worker;
                GRANT SELECT ON ALL TABLES IN SCHEMA stg, meta, star TO family_worker;
                GRANT UPDATE (revision) ON stg.sync_state TO family_worker;
                GRANT UPDATE (processed_at) ON stg.family_entries, stg.purchase_edits TO family_worker;
                GRANT DELETE ON stg.pending_deletions, meta.purchase_trash TO family_worker;
                GRANT INSERT ON stg.ai_usage, star.d_product_id_map TO family_worker;
                GRANT INSERT, UPDATE ON meta.product_classification, meta.price_labels TO family_worker;
                GRANT INSERT, UPDATE, DELETE ON meta.worker_retry TO family_worker;
                GRANT USAGE ON SEQUENCE star.d_product_id_seq TO family_worker;
                GRANT INSERT, DELETE ON star.d_shop, star.d_receipt, star.d_product,
                    star._receipt_item, star._manual_item, star.f_purchase TO family_worker;
            """)
        if api_password and backup_password:
            db.execute("""
                GRANT USAGE ON SCHEMA stg, star TO family_api;
                GRANT SELECT ON ALL TABLES IN SCHEMA stg, star TO family_api;
                GRANT INSERT ON stg.ai_usage, stg.receipts, stg.receipt_items, stg.family_entries,
                    stg.input_entries, stg.card_entries, stg.card_aliases TO family_api;
                GRANT USAGE ON ALL SEQUENCES IN SCHEMA stg TO family_api;
                GRANT INSERT (request_id, member, request_hash, receipt_id, input_id, version,
                              shop, purchase_date, amount, items) ON stg.purchase_edits TO family_api;
                GRANT USAGE ON SCHEMA meta TO family_api;
                GRANT SELECT ON meta.price_labels TO family_api;
                GRANT SELECT, INSERT, DELETE ON meta.price_hidden TO family_api;
                GRANT SELECT, INSERT, UPDATE ON meta.price_settings TO family_api;
                GRANT SELECT, INSERT, UPDATE (category_wide, category_narrow, updated_at)
                    ON meta.category_overrides TO family_api;
                GRANT EXECUTE ON FUNCTION stg.upgrade_receipt(bigint,jsonb) TO family_api;
                GRANT EXECUTE ON FUNCTION stg.delete_purchase(boolean, bigint), stg.restore_purchase(bigint) TO family_api;
                GRANT SELECT (id, deleted_at, expires_at, manual, shop, purchase_date, amount, currency)
                    ON meta.purchase_trash TO family_api;
                GRANT INSERT ON stg.distinct_purchases, stg.photo_matches TO family_api;
            """)
        if backup_password:
            db.execute("""
                REVOKE pg_read_all_data FROM family_backup;
                GRANT USAGE ON SCHEMA stg, meta, star TO family_backup;
                GRANT SELECT ON ALL TABLES IN SCHEMA stg, meta, star TO family_backup;
                GRANT SELECT ON ALL SEQUENCES IN SCHEMA stg, meta, star TO family_backup;
            """)


if __name__ == "__main__":
    initialize(os.environ["DATABASE_URL"], api_password=os.environ["API_PASSWORD"],
               backup_password=os.environ["BACKUP_PASSWORD"], worker_password=os.environ["WORKER_PASSWORD"])
