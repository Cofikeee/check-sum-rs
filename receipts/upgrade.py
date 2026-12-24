"""Match only edited chat lines before promoting a receipt to its verified QR source."""
from datetime import datetime
from decimal import Decimal
from uuid import uuid4
from zoneinfo import ZoneInfo

from fastapi import HTTPException
from psycopg.types.json import Jsonb

from .normalize import _name_without_code

BELGRADE = ZoneInfo("Europe/Belgrade")


def prepare_upgrade(db, receipt_id, receipt):
    old = db.execute("""
        SELECT r.* FROM effective_receipts r JOIN family_entries f ON f.receipt_id=r.id
        WHERE r.id=%s AND r.qr_url IS NULL AND f.request_id IS NOT NULL
          AND r.fiscal_receipt_number=%s
    """, (receipt_id, receipt.fiscal_receipt_number)).fetchone()
    if not old:
        return None
    lines = db.execute("SELECT * FROM effective_receipt_items WHERE receipt_id=%s", (receipt_id,)).fetchall()
    edits = old["item_edits"] or {}
    mapped = {}
    adjusted = Decimal(old["amount_source"])
    total = receipt.gross_total
    for line in lines:
        patch = edits.get(str(line["id"]))
        if not patch:
            continue
        name = _name_without_code(line["original_name"])
        price = Decimal(line["amount_source"])
        by_name = [i for i in receipt.items if _name_without_code(i.name_source) == name]
        by_price = [i for i in receipt.items if i.line_total == price]
        matches = [i for i in by_name if i in by_price] or by_name or by_price
        if len(lines) == len(receipt.items) == 1:
            matches = receipt.items
        if len(matches) != 1 or matches[0].position in mapped:
            raise HTTPException(409, "Не удалось однозначно перенести правки товаров. Чек из чата сохранён")
        item = matches[0]
        mapped[item.position] = patch
        if "amount" in patch:
            adjusted += Decimal(patch["amount"]) - price
            total += Decimal(patch["amount"]) - (item.line_total or 0)
    if old["gross_total"] != adjusted:
        total = old["gross_total"]
    if receipt.gross_total < 0 and (total != receipt.gross_total or any("amount" in p for p in mapped.values())):
        raise HTTPException(409, "В чеке из чата исправлена сумма, а QR относится к возврату. Проверь чек")
    if total <= 0 < receipt.gross_total:
        raise HTTPException(409, "После переноса правок итог стал неположительным. Проверь чек из чата")
    day = receipt.receipt_datetime.astimezone(BELGRADE).date()
    original = datetime.fromisoformat(old["receipt_datetime"]).astimezone(BELGRADE).date()
    if old["purchase_date"] != original:
        day = old["purchase_date"]
    return old, mapped, day, total


def finish_upgrade(db, member, upgrade, ids):
    old, mapped, day, total = upgrade
    items = {str(ids[pos]): patch for pos, patch in mapped.items()}
    # Even an unedited chat receipt needs a new version to reject stale offline edits.
    db.execute("""
        INSERT INTO purchase_edits(request_id, member, request_hash, receipt_id, version,
                                   shop, purchase_date, amount, items)
        VALUES (%s,%s,%s,%s,%s,%s,%s,%s,%s)
    """, (uuid4(), member, b"verified-qr", old["id"], old["version"] + 1,
          old["shop_edit"], day, total, Jsonb(items)))
    return dict(id=old["id"], month=day.strftime("%Y-%m"), previous_month=old["purchase_date"].strftime("%Y-%m"),
                duplicate=True, upgraded=True)
