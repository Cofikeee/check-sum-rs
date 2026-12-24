"""One household per PostgreSQL database. All devices share the same ledger."""
from __future__ import annotations

from collections import defaultdict
from contextlib import contextmanager
from datetime import date, time
from zoneinfo import ZoneInfo
from decimal import Decimal
from dataclasses import asdict, replace
import json
from uuid import UUID

import psycopg
from psycopg.rows import dict_row

from .family_analytics import enrich_history
from .input_parser import InputDraft
from .models import ParsedReceipt
from .taxcore import is_refund
from .upgrade import prepare_upgrade, finish_upgrade


class FamilyLedger:
    def __init__(self, database: str):
        self.database_url = database

    @contextmanager
    def _connection(self):
        with psycopg.connect(self.database_url, row_factory=dict_row) as db:
            db.execute("SET LOCAL search_path TO stg, pg_catalog")
            db.execute("SET LOCAL TIME ZONE 'Europe/Belgrade'")
            yield db

    def prepare(self) -> None:
        with self._connection() as db:
            db.execute("SELECT member, processed_at FROM family_entries LIMIT 0")
            enrich_history(db, [])

    def _lookup(self, db, url: str, number: str | None = None):
        return db.execute("""
            SELECT id, to_char(purchase_date, 'YYYY-MM') AS month
            FROM effective_receipts
            WHERE qr_url = %s OR fiscal_receipt_number = %s
            ORDER BY id LIMIT 1
        """, (url, number)).fetchone()

    def find(self, url: str):
        with self._connection() as db:
            return self._lookup(db, url)

    @staticmethod
    def _chat_by_request(db, request_id: UUID):
        return db.execute("""
            SELECT r.id, to_char(r.purchase_date, 'YYYY-MM') AS month
            FROM effective_receipts r WHERE r.id IN (
                SELECT receipt_id FROM family_entries WHERE request_id = %s
                UNION SELECT receipt_id FROM photo_matches WHERE photo_id = %s
            ) LIMIT 1
        """, (request_id, request_id)).fetchone()

    def has_photo(self, photo_id: UUID) -> bool:
        with self._connection() as db:
            return self._chat_by_request(db, photo_id) is not None

    @staticmethod
    def _chat_match(db, receipt: ParsedReceipt, from_chat: bool):
        # Noon is the placeholder for an unknown time. A date and price alone
        # cannot distinguish separate purchases. OCR may reorder or rename items.
        if (receipt.receipt_datetime.time() == time(12) or not receipt.items
                or any(item.line_total is None for item in receipt.items)):
            return None
        return db.execute("""
            SELECT r.id, to_char(e.purchase_date, 'YYYY-MM') AS month
            FROM receipts r JOIN effective_receipts e ON r.id=e.id
            LEFT JOIN family_entries f ON f.receipt_id = r.id
            WHERE (%s OR f.request_id IS NOT NULL)
              AND (r.fiscal_receipt_number IS NULL OR %s::text IS NULL)
              AND r.receipt_datetime::timestamptz = %s::timestamptz
              AND nullif(r.gross_total, '')::numeric = %s
              AND stg.card_shop_key(r.merchant_name_source) NOT IN ('', stg.card_shop_key('Без магазина'))
              AND stg.card_shop_key(r.merchant_name_source) = stg.card_shop_key(%s)
              AND ARRAY(SELECT nullif(line_total, '')::numeric AS amount FROM receipt_items
                        WHERE receipt_id = r.id ORDER BY amount) = %s::numeric[]
            ORDER BY r.id LIMIT 1
        """, (from_chat, receipt.fiscal_receipt_number, receipt.receipt_datetime, receipt.gross_total,
              receipt.merchant_name_source, sorted(i.line_total for i in receipt.items))).fetchone()

    def scan(self, receipt: ParsedReceipt, member: str) -> dict:
        assert receipt.qr_url
        if is_refund(receipt.transaction_type):
            # Fiscal providers use both positive and already signed return lines.
            # Reverse the basket together so a printed discount keeps its relative sign.
            subtotal = sum(i.line_total or 0 for i in receipt.items)
            sign = -1 if subtotal > 0 or (not subtotal and receipt.gross_total > 0) else 1
            items = [replace(i, line_total=i.line_total * sign if i.line_total is not None else None,
                             unit_price=-abs(i.unit_price) if i.unit_price is not None else None)
                     for i in receipt.items]
            receipt = replace(receipt, gross_total=-abs(receipt.gross_total), items=items,
                              tax_total=-abs(receipt.tax_total) if receipt.tax_total is not None else None)
        return self.save_receipt(receipt, member)

    def save_receipt(self, receipt: ParsedReceipt, member: str, request_id: UUID | None = None) -> dict:
        url = receipt.qr_url
        assert (url or request_id) and receipt.receipt_datetime
        if receipt.receipt_datetime.tzinfo is None:
            receipt.receipt_datetime = receipt.receipt_datetime.replace(tzinfo=ZoneInfo("Europe/Belgrade"))
        with self._connection() as db:
            # Serialize just the short insertion step, never the remote fetch.
            db.execute("SELECT pg_advisory_xact_lock(7358101)")
            existing = request_id and self._chat_by_request(db, request_id)
            if not existing:
                existing = self._lookup(db, url, receipt.fiscal_receipt_number)
            if not existing:
                existing = self._chat_match(db, receipt, request_id is not None)
            upgrade = (prepare_upgrade(db, existing["id"], receipt)
                       if existing and url and receipt.fiscal_receipt_number else None)
            if existing and not upgrade:
                if request_id and request_id.version == 5:
                    db.execute("""INSERT INTO photo_matches(photo_id, receipt_id) VALUES (%s, %s)
                                  ON CONFLICT DO NOTHING""", (request_id, existing["id"]))
                return dict(existing, duplicate=True)
            if upgrade:
                row = existing
                db.execute("SELECT stg.upgrade_receipt(%s, %s::jsonb)",
                           (row["id"], json.dumps(asdict(receipt), ensure_ascii=False, default=str)))
            else:
                row = db.execute("""
                    INSERT INTO receipts (
                        fiscal_receipt_number, qr_url, merchant_name_source, merchant_tax_id,
                        merchant_location_name, merchant_administrative_unit, merchant_city,
                        merchant_address, merchant_cashier, buyer, receipt_datetime, currency,
                        gross_total, tax_total, payment_method, fiscal_esir, receipt_type,
                        transaction_type, payment_details, tax_details, raw_text, source_payload,
                        first_seen_at, last_seen_at
                    ) VALUES (
                        %(fiscal_receipt_number)s, %(qr_url)s, %(merchant_name_source)s, %(merchant_tax_id)s,
                        %(merchant_location_name)s, %(merchant_administrative_unit)s, %(merchant_city)s,
                        %(merchant_address)s, %(merchant_cashier)s, %(buyer)s, %(receipt_datetime)s, %(currency)s,
                        %(gross_total)s, %(tax_total)s, %(payment_method)s, %(fiscal_esir)s, %(receipt_type)s,
                        %(transaction_type)s, %(payment_details)s, %(tax_details)s, %(raw_text)s, %(payload)s,
                        now(), now()
                    ) RETURNING id, to_char(receipt_datetime::timestamptz, 'YYYY-MM') AS month
                """, dict(vars(receipt), receipt_datetime=receipt.receipt_datetime.isoformat(),
                          payment_details=json.dumps(receipt.payment_details, ensure_ascii=False),
                          tax_details=json.dumps(receipt.tax_details, ensure_ascii=False),
                          payload=json.dumps(asdict(receipt), ensure_ascii=False, default=str))).fetchone()
            with db.cursor() as cursor:
                cursor.executemany("""
                    INSERT INTO receipt_items (receipt_id, position, name_source, quantity, unit,
                        unit_price, line_total, producer_source, tax_symbol, tax_name, source_payload)
                    VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s)
                """, [(row["id"], i.position, i.name_source, i.quantity, i.unit, i.unit_price,
                       i.line_total, i.producer_source, i.tax_symbol, i.tax_name,
                       json.dumps(vars(i), default=str, ensure_ascii=False)) for i in receipt.items])
            if upgrade:
                ids = {r["position"]: r["id"] for r in db.execute(
                    "SELECT id, position FROM receipt_items WHERE receipt_id=%s", (row["id"],))}
                return finish_upgrade(db, member, upgrade, ids)
            db.execute("INSERT INTO family_entries(member, receipt_id, request_id) VALUES (%s, %s, %s)",
                       (member, row["id"], request_id))
            return dict(row, duplicate=False)

    def manual(self, member: str, request_id: UUID, draft: InputDraft, amount: Decimal, purchased: date | None = None):
        with self._connection() as db:
            db.execute("SELECT pg_advisory_xact_lock(7358102)")
            previous = db.execute("""
                SELECT input_id AS id, to_char(i.purchase_date, 'YYYY-MM') AS month FROM family_entries f
                JOIN effective_input_entries i ON i.id = f.input_id WHERE request_id = %s
            """, (request_id,)).fetchone()
            if previous:
                return dict(previous, duplicate=True)
            row = db.execute("""
                INSERT INTO input_entries(merchant_name_source, product_name_source, unit, quantity,
                    parser_metadata, created_at, purchase_date, unit_price, cost, currency)
                VALUES (%s, %s, %s, %s, %s, now(), coalesce(%s, current_date), %s, %s, 'RSD')
                RETURNING id, to_char(purchase_date, 'YYYY-MM') AS month
            """, (draft.merchant_name_source, draft.product_name_source, draft.unit,
                  str(draft.quantity), json.dumps({"source": "android"}),
                  purchased, amount / draft.quantity, amount)).fetchone()
            db.execute("""
                INSERT INTO family_entries(member, input_id, request_id, amount)
                VALUES (%s, %s, %s, %s)
            """, (member, row["id"], request_id, amount))
            return dict(row, duplicate=False)

    def delete_purchase(self, *, manual: bool, purchase_id: int, version: int | None = None) -> bool:
        from .edits import lock_changes, purchase_at_version

        with self._connection() as db:
            if version is not None:
                lock_changes(db)
                if not purchase_at_version(db, manual, purchase_id, version):
                    return False
            return db.execute("SELECT stg.delete_purchase(%s, %s) AS deleted",
                              (manual, purchase_id)).fetchone()["deleted"]

    def suggestions(self) -> list[dict]:
        """Most frequent shop/product combinations across the whole household."""
        with self._connection() as db:
            return db.execute("""
                SELECT shop_name AS shop, name_normalized AS name, unit FROM star.f_purchase
                WHERE shop_name IS NOT NULL AND name_normalized IS NOT NULL
                GROUP BY shop, name, unit ORDER BY count(*) DESC, shop, name, unit LIMIT 3000
            """).fetchall()

    def history(self, month: date) -> dict:
        from .duplicates import annotate
        from .sync import revision

        key = month.strftime("%Y-%m")
        with self._connection() as db:
            db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
            rows = db.execute("""
                SELECT r.id, r.version, r.edit_pending, f.request_id::text, r.shop_source, r.shop_edit,
                       member, payment_method AS payment, r.gross_total < 0 AS refund,
                       fiscal_receipt_number AS number, gross_total::text AS amount, r.amount_source,
                       m.input_id IS NOT NULL AS linked_card,
                       to_char(r.purchase_date, 'YYYY-MM-DD') ||
                           coalesce(to_char(nullif(receipt_datetime, '')::timestamptz,
                                            '"T"HH24:MI:SS'), '') AS purchased,
                       to_char(nullif(receipt_datetime, '')::timestamptz,
                               'YYYY-MM-DD"T"HH24:MI:SS') AS purchased_source, tax_total AS tax
                FROM effective_receipts r
                LEFT JOIN family_entries f ON f.receipt_id = r.id
                LEFT JOIN card_matches m ON m.receipt_id = r.id
                WHERE to_char(r.purchase_date, 'YYYY-MM') = %s
            """, (key,)).fetchall()
            items = defaultdict(list)
            for item in db.execute("""
                SELECT id, receipt_id, original_name AS name_source, name_edit, quantity, unit,
                       nullif(trim(quantity), '')::numeric AS quantity_value, category_id,
                       unit_price::text AS price, line_total::text AS amount, amount_source, price_source
                FROM effective_receipt_items WHERE receipt_id = ANY(%s)
                ORDER BY receipt_id, position
            """, ([r["id"] for r in rows],)):
                items[item.pop("receipt_id")].append(item)
            for row in rows:
                row.update(items=items[row["id"]], manual=False)
            manual_rows = db.execute("""
                SELECT i.id, i.version, i.edit_pending, f.request_id::text, i.shop_source, i.shop_edit, member,
                       c.input_id IS NOT NULL AS bank, c.source AS bank_source, c.original_amount::text, c.original_currency,
                       c.rate_date, c.rsd_rate::text,
                       CASE WHEN currency = 'EUR' THEN fx.line_total ELSE coalesce(cost, f.amount) END::text AS amount,
                       coalesce(i.amount_source, f.amount)::text AS amount_source, i.currency_source,
                       to_char(i.purchase_date, 'YYYY-MM-DD') AS purchased,
                       to_char(i.date_source, 'YYYY-MM-DD') AS purchased_source,
                       i.original_name AS name_source, i.name_edit, i.quantity, i.unit, i.category_id,
                       nullif(trim(i.quantity), '')::numeric AS quantity_value, i.price_source::text,
                       CASE WHEN currency = 'EUR' THEN fx.unit_price ELSE i.unit_price END::text AS price
                FROM effective_input_entries i LEFT JOIN family_entries f ON f.input_id = i.id
                LEFT JOIN card_entries c ON c.input_id = i.id
                LEFT JOIN (
                    SELECT id, line_total, unit_price FROM star.f_purchase WHERE source_type = 'manual'
                ) fx ON currency = 'EUR' AND fx.id = i.id
                WHERE to_char(i.purchase_date, 'YYYY-MM') = %s
                  AND currency IN ('RSD', 'EUR')
                  AND NOT EXISTS (SELECT 1 FROM card_matches m WHERE m.input_id = i.id)
            """, (key,))
            for row in manual_rows:
                item = {k: row.pop(k) for k in ("name_source", "name_edit", "quantity", "quantity_value",
                                                "unit", "price", "price_source", "category_id")}
                item.update(id=row["id"], amount=row["amount"], amount_source=row["amount_source"])
                row.update(items=[item], manual=True)
                rows.append(row)
            enrich_history(db, rows)
            annotate(db, rows)
            rev = revision(db)
        total = Decimal(0)
        categories = defaultdict(Decimal)
        shops = defaultdict(Decimal)
        for row in rows:
            amount = Decimal(row["amount"] or "0")
            total += amount
            shops[row["shop"] or "Без магазина"] += amount
            remaining = amount
            for item in row["items"]:
                category = item["category"]
                value = Decimal(item["amount"] or "0")
                categories[category] += value
                remaining -= value
            if remaining:
                categories["adjustment"] += remaining
        rows.sort(key=lambda r: r["purchased"], reverse=True)
        return dict(month=key, revision=rev, total=str(total), entries=rows, pending=any(r.get("pending") for r in rows),
                    categories={k: str(v) for k, v in categories.items()},
                    shops={k: str(v) for k, v in shops.items()})
