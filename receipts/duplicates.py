"""Flag similar purchases without hiding money or trusting OCR as a unique key."""
from collections import Counter, defaultdict
from datetime import time
from decimal import Decimal, ROUND_HALF_UP
import re
from typing import Literal

from fastapi import HTTPException
from pydantic import BaseModel, Field

from .normalize import _merchant_display, _name_without_code


class Decision(BaseModel):
    pair: str = Field(pattern=r"^[rm][0-9]+v[0-9]+-[rm][0-9]+v[0-9]+$", max_length=86)
    keep: Literal["both", "left", "right"]


def _key(row):
    return f"{'m' if row['manual'] else 'r'}{row['id']}v{row['version']}"


def _basket(items):
    prices, words = Counter(), set()
    for item in items:
        amount = item["amount"]
        if not amount:
            continue
        qty = item["quantity"] or Decimal(1)
        if qty <= 0:
            continue
        price = (amount / qty).quantize(Decimal(".01"), rounding=ROUND_HALF_UP)
        prices[price] += qty
        words.update(re.findall(r"[^\W\d_]{3,}", _name_without_code(item["name"])))
    return prices, words


def _reason(a, b):
    if a["number"] and b["number"]:
        return None  # Two different fiscal numbers are stronger evidence than similarity.
    shop = _merchant_display(a["shop"])
    same_shop = shop and shop != "БЕЗ МАГАЗИНА" and shop == _merchant_display(b["shop"])
    same_time = a["clock"] not in (None, time(12)) and a["clock"] == b["clock"]
    same_day = a["day"] == b["day"]
    prices_a, words_a = _basket(a["items"])
    prices_b, words_b = _basket(b["items"])
    same_basket = prices_a and prices_a == prices_b
    same_goods = len(prices_a) > 1 or (words_a and words_b and
                  len(words_a & words_b) >= min(len(words_a), len(words_b)) * .6)
    if same_time and same_basket and same_goods:
        return "Совпали время, сумма и товары" + ("" if same_day else ". Даты отличаются на день")
    if same_time and same_day and same_shop:
        return "Совпали магазин, сумма и время"
    if same_day and same_shop and same_basket and same_goods:
        return "Совпали дата, магазин, сумма и товары"
    return None


def _rows(db, amounts=None):
    # Never compare card notifications as product baskets. The bank has its own
    # one-to-one matching rules. Read line items only for amounts that repeat.
    rows = db.execute("""
        WITH candidates AS (
          SELECT r.id, false AS manual, r.version, r.merchant_name_source AS shop,
                 r.purchase_date AS day, r.receipt_datetime::timestamptz::time AS clock,
                 r.gross_total AS amount, nullif(r.fiscal_receipt_number,'') AS number,
                 CASE WHEN r.qr_url IS NOT NULL THEN 'QR' ELSE 'Чат' END AS source
          FROM effective_receipts r
          UNION ALL
          SELECT i.id, true, i.version, i.merchant_name_source, i.purchase_date, NULL,
                 i.cost, NULL, 'Вручную'
          FROM effective_input_entries i WHERE i.currency = 'RSD'
            AND NOT EXISTS (SELECT 1 FROM card_entries c WHERE c.input_id = i.id)
        )
        SELECT * FROM candidates WHERE amount > 0
          AND (CASE WHEN %s::numeric[] IS NULL THEN
            amount IN (SELECT amount FROM candidates GROUP BY amount HAVING count(*) > 1)
            ELSE amount = ANY(%s::numeric[]) END)
        ORDER BY day, manual, id
    """, (amounts, amounts)).fetchall()
    by_id = {(r["manual"], r["id"]): r for r in rows}
    for row in rows:
        row["items"] = []
    if rows:
        for line in db.execute("""
            SELECT false AS manual, receipt_id AS id, name_source AS name,
                   nullif(quantity, '')::numeric AS quantity, line_total AS amount
            FROM effective_receipt_items WHERE receipt_id = ANY(%s)
            UNION ALL
            SELECT true, id, product_name_source, nullif(quantity, '')::numeric, cost
            FROM effective_input_entries WHERE id = ANY(%s)
        """, ([r["id"] for r in rows if not r["manual"]], [r["id"] for r in rows if r["manual"]])):
            by_id[line.pop("manual"), line.pop("id")]["items"].append(line)
    return rows


def _pairs(db):
    dismissed = {item["pair"] for item in db.execute("SELECT pair FROM distinct_purchases")}
    prior = defaultdict(list)
    for row in _rows(db):
        group = prior[row["amount"]]
        for other in reversed(group):
            if (row["day"] - other["day"]).days > 1:
                break
            pair = _key(other) + "-" + _key(row)
            if pair not in dismissed and (reason := _reason(other, row)):
                yield pair, reason, other, row
        group.append(row)


def annotate(db, rows):
    if not rows:
        return
    flagged = {(row["manual"], row["id"]) for _, _, a, b in _pairs(db) for row in (a, b)}
    for row in rows:
        if (row["manual"], row["id"]) in flagged:
            row["possible_duplicate"] = True


def warn_draft(ledger, draft):
    if draft.currency != "RSD":
        return None
    row = dict(shop=draft.merchant, day=draft.purchased, number=draft.number,
               clock=time.fromisoformat(draft.clock) if draft.clock else None,
               items=[item.model_dump() for item in draft.items])
    with ledger._connection() as db:
        for other in _rows(db, [draft.amount]):
            if abs((other["day"] - row["day"]).days) > 1:
                continue
            if (row["number"] and row["number"].upper() == other["number"]) or _reason(row, other):
                return f"Похожая покупка уже есть. {other['shop']} · {other['day']:%d.%m.%Y} · {other['amount']} RSD"
    return None


def _description(row):
    return dict(shop=row["shop"], amount=str(row["amount"]), date=row["day"].isoformat(),
                clock=str(row["clock"]) if row["clock"] else None, number=row["number"],
                source=row["source"], items=[{"name": i["name"], "amount": str(i["amount"] or 0)}
                                             for i in row["items"]])


def review(ledger):
    with ledger._connection() as db:
        db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        return {"pairs": [dict(pair=pair, reason=reason, left=_description(a), right=_description(b))
                          for pair, reason, a, b in _pairs(db)]}


def resolve(ledger, decision):
    with ledger._connection() as db:
        db.execute("SELECT pg_advisory_xact_lock(7358101)")
        db.execute("SELECT pg_advisory_xact_lock(7358102)")
        for pair, _, a, b in _pairs(db):
            if pair != decision.pair:
                continue
            if decision.keep == "both":
                db.execute("INSERT INTO distinct_purchases(pair) VALUES (%s) ON CONFLICT DO NOTHING", (pair,))
            else:
                remove = b if decision.keep == "left" else a
                db.execute("SELECT stg.delete_purchase(%s, %s)", (remove["manual"], remove["id"]))
            return {"resolved": True}
        raise HTTPException(409, "Покупки изменились. Обнови список и проверь их заново.")
