"""Card purchases parsed on the device. The statement and account never enter the API."""
from datetime import date, datetime, timedelta
from decimal import Decimal, ROUND_HALF_UP
from functools import lru_cache
import json
from typing import Literal
from uuid import UUID
import xml.etree.ElementTree as ET

import httpx
from pydantic import BaseModel, Field

from .family import FamilyLedger


class CardPurchase(BaseModel):
    request_id: UUID
    source: Literal["pdf", "push"] = "pdf"
    purchased: date
    merchant: str = Field(min_length=1, max_length=180, pattern=r"^[^|\x00-\x1f]+$")
    amount: Decimal = Field(gt=0, max_digits=16, decimal_places=2)
    currency: str = Field(pattern="^[A-Z]{3}$")


class Statement(BaseModel):
    purchases: list[CardPurchase] = Field(min_length=1, max_length=500)


class RateUnavailable(Exception):
    pass


@lru_cache(maxsize=512)
def daily_rates(day: date):
    try:
        response = httpx.get("https://www.cbr.ru/scripts/XML_daily.asp",
                             params={"date_req": day.strftime("%d/%m/%Y")}, timeout=8)
        response.raise_for_status()
        root = ET.fromstring(response.content)
        effective = datetime.strptime(root.attrib["Date"], "%d.%m.%Y").date()
        if not day - timedelta(days=14) <= effective <= day:
            raise RateUnavailable()
        rates = {"RUB": Decimal(1)}
        for row in root.findall("Valute"):
            rates[row.findtext("CharCode")] = (
                Decimal(row.findtext("Value").replace(",", ".")) / Decimal(row.findtext("Nominal"))
            )
        return effective, rates
    except (httpx.HTTPError, ET.ParseError, KeyError, ValueError, AttributeError, ArithmeticError, TypeError):
        raise RateUnavailable() from None


def convert(item):
    if item.currency == "RSD":
        return item.amount, item.purchased, Decimal(1)
    effective, rates = daily_rates(item.purchased)
    if not rates.get("RSD") or not rates.get(item.currency):
        raise RateUnavailable()
    rate = rates[item.currency] / rates["RSD"]
    return (item.amount * rate).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP), effective, rate


def _known(db, ids):
    return {r["request_id"] for r in db.execute("""
        SELECT request_id FROM family_entries WHERE request_id = ANY(%s)
        UNION ALL SELECT request_id FROM card_aliases WHERE request_id = ANY(%s)
    """, (ids, ids))}


def _other_channel(db, item):
    # A statement and a notification have independent IDs. Pair them one-to-one,
    # never merge purchases solely because two charges are for the same amount.
    return db.execute("""
        SELECT c.input_id FROM card_entries c JOIN input_entries i ON i.id = c.input_id
        WHERE c.source <> %s AND i.purchase_date = %s
          AND c.original_amount = %s AND c.original_currency = %s
          AND stg.card_shop_key(i.merchant_name_source) = stg.card_shop_key(%s)
          AND NOT EXISTS (SELECT 1 FROM card_aliases a WHERE a.input_id = c.input_id)
        ORDER BY c.input_id LIMIT 1
    """, (item.source, item.purchased, item.amount, item.currency, item.merchant)).fetchone()


def import_statement(ledger: FamilyLedger, member: str, statement: Statement):
    if ledger.schema != "stg":
        raise ValueError("Импорт выписок требует серверного режима stg")
    purchases = {p.request_id: p for p in statement.purchases}
    ids = list(purchases)
    if any(p.purchased > date.today() + timedelta(days=1) or p.purchased.year < 2000
           or not p.merchant.strip() for p in purchases.values()):
        raise ValueError("Проверьте дату и магазин в выписке")
    with ledger._connection() as db:
        known = _known(db, ids)
    # Never hold database locks over a network call. Recheck after acquiring the write lock.
    converted = {key: convert(p) for key, p in purchases.items() if key not in known}
    inserted = []
    with ledger._connection() as db:
        db.execute("SELECT pg_advisory_xact_lock(7358102)")
        existing = _known(db, ids)
        for key, (cost, effective, rate) in converted.items():
            if key in existing:
                continue
            p = purchases[key]
            if not Decimal(0) < cost < Decimal("1000000000000"):
                raise ValueError("Сумма вне диапазона")
            counterpart = _other_channel(db, p)
            if counterpart:
                db.execute("INSERT INTO card_aliases(request_id, input_id) VALUES (%s, %s)",
                           (key, counterpart["input_id"]))
                continue
            merchant = p.merchant.strip()
            row = db.execute("""
                INSERT INTO input_entries(merchant_name_source, product_name_source, unit, quantity,
                    parser_metadata, created_at, purchase_date, unit_price, cost, currency)
                VALUES (%s, %s, 'pcs', '1', %s, now(), %s, %s, %s, 'RSD') RETURNING id
            """, (merchant, merchant, json.dumps({"source": "bank_" + p.source}),
                  p.purchased, cost, cost)).fetchone()
            iid = row["id"]
            db.execute("""
                INSERT INTO family_entries(member, input_id, request_id, amount) VALUES (%s, %s, %s, %s)
            """, (member, iid, key, cost))
            db.execute("""
                INSERT INTO card_entries(input_id, original_amount, original_currency, rate_date, rsd_rate, source)
                VALUES (%s, %s, %s, %s, %s, %s)
            """, (iid, p.amount, p.currency, effective, rate, p.source))
            inserted.append(iid)
        matched = db.execute("SELECT count(*) AS n FROM card_matches WHERE input_id = ANY(%s)",
                             (inserted,)).fetchone()["n"]
    return {"added": len(inserted) - matched, "matched": matched,
            "duplicates": len(statement.purchases) - len(inserted),
            "month": max(p.purchased for p in purchases.values()).strftime("%Y-%m")}
