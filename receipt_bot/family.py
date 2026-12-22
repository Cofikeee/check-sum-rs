"""One household per PostgreSQL database. All devices share the same ledger."""
from __future__ import annotations

from collections import defaultdict
from contextlib import contextmanager
from datetime import date
from decimal import Decimal
from hashlib import sha256
import json
from uuid import UUID

from .category import HeuristicCategoryClassifier
from .family_analytics import enrich_history
from .input_parser import InputDraft
from .models import ParsedReceipt
from .slipapp import SlipAppRecord
from .warehouse import WarehouseRepository, WAREHOUSE_TABLES


class FamilyLedger(WarehouseRepository):
    def __init__(self, database: str, *, schema: str = "bronze"):
        super().__init__(database)
        if schema not in {"bronze", "stg"}:
            raise ValueError("FAMILY_SCHEMA must be bronze or stg")
        self.schema = schema
        if schema == "stg":
            self.table_names = {
                name: target.replace("bronze.", "stg.") for name, target in WAREHOUSE_TABLES.items()
            }

    @contextmanager
    def _connection(self):
        with super()._connection() as db:
            if self.is_postgres:
                db.execute("SET LOCAL search_path TO " + self.schema + ", pg_catalog")
                db.execute("SET LOCAL TIME ZONE 'Europe/Belgrade'")
            yield db

    def prepare(self) -> None:
        if not self.is_postgres:
            raise RuntimeError("The family API requires PostgreSQL")
        if self.schema == "stg":
            # The deployed bot owns stg. Never run warehouse migrations under its API user.
            with self._connection() as db:
                db.execute("SELECT cost, purchase_date, unit_price FROM stg.input_entries LIMIT 0")
                db.execute("SELECT member, receipt_id, input_id FROM stg.family_entries LIMIT 0")
                enrich_history(db, [])
            return
        self.initialise(bronze_only=True)
        with self._connection() as db:
            db.execute("""
                CREATE TABLE IF NOT EXISTS bronze.family_entries (
                    member TEXT NOT NULL,
                    receipt_id BIGINT UNIQUE REFERENCES bronze.slipapp_receipts(id),
                    input_id BIGINT UNIQUE REFERENCES bronze.input_entries(id),
                    request_id UUID UNIQUE,
                    amount NUMERIC(14,2),
                    CHECK ((receipt_id IS NULL) <> (input_id IS NULL))
                )
            """)

    def _lookup(self, db, url: str, number: str | None = None):
        return db.execute("""
            SELECT id, to_char(coalesce(receipt_datetime, first_seen_at)::timestamptz, 'YYYY-MM') AS month
            FROM slipapp_receipts
            WHERE qr_url = %s OR fiscal_receipt_number = %s
            ORDER BY id LIMIT 1
        """, (url, number)).fetchone()

    def find(self, url: str):
        with self._connection() as db:
            return self._lookup(db, url)

    def scan(self, receipt: ParsedReceipt, member: str) -> dict:
        url = receipt.qr_url
        assert url and receipt.receipt_datetime
        digest = sha256(url.encode()).hexdigest()
        with self._connection() as db:
            # Serialize just the short insertion step, never the remote fetch.
            db.execute("SELECT pg_advisory_xact_lock(7358101)")
            existing = self._lookup(db, url, receipt.fiscal_receipt_number)
            if existing:
                return dict(existing, duplicate=True)
            row = db.execute("""
                INSERT INTO slipapp_imports(sha256, stored_path, original_filename, imported_at)
                VALUES (%s, %s, 'receipt-qr.json', now()) ON CONFLICT (sha256) DO NOTHING RETURNING id
            """, (digest, "qr-scan:" + digest)).fetchone()
            if row is None:
                row = db.execute("SELECT id FROM slipapp_imports WHERE sha256 = %s", (digest,)).fetchone()
            ids, _ = self.store_bronze_slipapp_records(
                row["id"], [SlipAppRecord(digest, receipt)], transaction=db
            )
            db.execute("INSERT INTO family_entries(member, receipt_id) VALUES (%s, %s)",
                       (member, ids[0]))
            return dict(self._lookup(db, url), duplicate=False)

    def manual(self, member: str, request_id: UUID, text: str, draft: InputDraft, amount: Decimal):
        with self._connection() as db:
            db.execute("SELECT pg_advisory_xact_lock(7358102)")
            previous = db.execute("""
                SELECT input_id AS id, to_char(created_at::timestamptz AT TIME ZONE 'Europe/Belgrade',
                       'YYYY-MM') AS month FROM family_entries f
                JOIN input_entries i ON i.id = f.input_id WHERE request_id = %s
            """, (request_id,)).fetchone()
            if previous:
                return dict(previous, duplicate=True)
            if self.schema == "stg":
                row = db.execute("""
                    INSERT INTO input_entries(merchant_name_source, product_name_source, unit, quantity,
                        parser_metadata, created_at, purchase_date, unit_price, cost, currency)
                    VALUES (%s, %s, %s, %s, %s, now(), current_date, %s, %s, 'RSD')
                    RETURNING id, to_char(purchase_date, 'YYYY-MM') AS month
                """, (draft.merchant_name_source, draft.product_name_source, draft.unit,
                      str(draft.quantity), json.dumps({"source": "android"}),
                      amount / draft.quantity, amount)).fetchone()
            else:
                row = db.execute("""
                    INSERT INTO input_entries(source_text, merchant_name_source,
                        product_name_source, unit, quantity, parser_metadata, created_at)
                    VALUES (%s,%s,%s,%s,%s,%s,now())
                    RETURNING id, to_char(now() AT TIME ZONE 'Europe/Belgrade','YYYY-MM') AS month
                """, (text, draft.merchant_name_source, draft.product_name_source, draft.unit,
                      str(draft.quantity), json.dumps({"source": "android"}))).fetchone()
            db.execute("""
                INSERT INTO family_entries(member, input_id, request_id, amount)
                VALUES (%s, %s, %s, %s)
            """, (member, row["id"], request_id, amount))
            return dict(row, duplicate=False)

    def suggestions(self) -> list[dict]:
        """Most frequent shop/product combinations across the whole household."""
        if self.schema == "stg":
            source = "SELECT shop_name AS shop, name_normalized AS name, unit FROM star.f_purchase"
        else:
            source = """
                SELECT r.merchant_name_source AS shop, i.name_source AS name, i.unit
                FROM slipapp_items i JOIN slipapp_receipts r ON r.id = i.bronze_receipt_id
                UNION ALL
                SELECT merchant_name_source, product_name_source, unit FROM input_entries
            """
        with self._connection() as db:
            return db.execute(f"""
                SELECT shop, name, unit FROM ({source}) AS purchases
                WHERE shop IS NOT NULL AND name IS NOT NULL
                GROUP BY shop, name, unit ORDER BY count(*) DESC, shop, name, unit LIMIT 3000
            """).fetchall()

    def history(self, month: date) -> dict:
        key = month.strftime("%Y-%m")
        with self._connection() as db:
            db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            rows = db.execute("""
                SELECT r.id, merchant_name_source AS shop, member, payment_method AS payment,
                       fiscal_receipt_number AS number, gross_total AS amount,
                       to_char(coalesce(receipt_datetime, first_seen_at)::timestamptz,
                               'YYYY-MM-DD"T"HH24:MI:SS') AS purchased, tax_total AS tax
                FROM slipapp_receipts r
                LEFT JOIN family_entries f ON f.receipt_id = r.id
                WHERE to_char(coalesce(receipt_datetime, first_seen_at)::timestamptz, 'YYYY-MM') = %s
            """, (key,)).fetchall()
            items = defaultdict(list)
            for item in db.execute("""
                SELECT id AS source_id, bronze_receipt_id, name_source AS name, quantity, unit,
                       unit_price AS price, line_total AS amount
                FROM slipapp_items WHERE bronze_receipt_id = ANY(%s)
                ORDER BY bronze_receipt_id, position
            """, ([r["id"] for r in rows],)):
                if self.schema != "stg":
                    item.pop("source_id")
                items[item.pop("bronze_receipt_id")].append(item)
            for row in rows:
                row.update(items=items[row["id"]], manual=False)
            if self.schema == "stg":
                manual_rows = db.execute("""
                    SELECT i.id, merchant_name_source AS shop, member,
                           c.input_id IS NOT NULL AS bank, c.source AS bank_source, c.original_amount::text, c.original_currency,
                           c.rate_date, c.rsd_rate::text,
                           CASE WHEN currency = 'EUR' THEN fx.line_total ELSE coalesce(cost, amount) END::text AS amount,
                           to_char(coalesce(purchase_date, created_at::timestamptz::date),
                                   'YYYY-MM-DD') || to_char(created_at::timestamptz, '"T"HH24:MI:SS') AS purchased,
                           product_name_source AS name, i.quantity, i.unit,
                           CASE WHEN currency = 'EUR' THEN fx.unit_price ELSE i.unit_price END::text AS price
                    FROM input_entries i LEFT JOIN family_entries f ON f.input_id = i.id
                    LEFT JOIN card_entries c ON c.input_id = i.id
                    LEFT JOIN (
                        SELECT id, line_total, unit_price FROM star.f_purchase WHERE source_type = 'tg'
                    ) fx ON currency = 'EUR' AND fx.id = i.id
                    WHERE to_char(coalesce(purchase_date, created_at::timestamptz::date), 'YYYY-MM') = %s
                      AND currency IN ('RSD', 'EUR')
                      AND NOT EXISTS (SELECT 1 FROM card_matches m WHERE m.input_id = i.id)
                """, (key,))
            else:
                manual_rows = db.execute("""
                    SELECT i.id, merchant_name_source AS shop, member,
                           amount::text,
                           to_char(created_at::timestamptz, 'YYYY-MM-DD"T"HH24:MI:SS') AS purchased,
                           product_name_source AS name, quantity, unit, NULL AS price
                    FROM input_entries i LEFT JOIN family_entries f ON f.input_id = i.id
                    WHERE to_char(created_at::timestamptz, 'YYYY-MM') = %s
                """, (key,))
            for row in manual_rows:
                item = {k: row.pop(k) for k in ("name", "quantity", "unit", "price")}
                if self.schema == "stg":
                    item["source_id"] = row["id"]
                row.update(items=[dict(item, amount=row["amount"])], manual=True)
                rows.append(row)
            if self.schema == "stg":
                enrich_history(db, rows)
        classifier = HeuristicCategoryClassifier() if self.schema == "bronze" else None
        total = Decimal(0)
        categories = defaultdict(Decimal)
        shops = defaultdict(Decimal)
        for row in rows:
            amount = Decimal(row["amount"] or "0")
            total += amount
            shops[row["shop"] or "Без магазина"] += amount
            remaining = amount
            for item in row["items"]:
                if classifier:
                    item["category"] = classifier.classify(item["name"], row["shop"]).narrow
                category = item["category"]
                value = Decimal(item["amount"] or "0")
                categories[category] += value
                remaining -= value
            if remaining:
                categories["adjustment"] += remaining
        rows.sort(key=lambda r: r["purchased"], reverse=True)
        return dict(month=key, total=str(total), entries=rows, pending=any(r.get("pending") for r in rows),
                    categories={k: str(v) for k, v in categories.items()},
                    shops={k: str(v) for k, v in shops.items()})
