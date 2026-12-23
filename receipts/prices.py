"""Household prices from the published ledger, measured in paid RSD per unit."""
from calendar import monthrange
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, timedelta
from decimal import Decimal, ROUND_HALF_UP
import re

from fastapi import HTTPException

from .catalogue import WRITE_LOCK, catalogue, incomplete, save_settings


_MEASURES = {
    **dict.fromkeys(("KG", "КГ"), ("kg", 1)),
    **dict.fromkeys(("G", "GR", "Г", "ГР"), ("kg", 1000)),
    **dict.fromkeys(("L", "Л", "LIT", "LITAR", "LITRA"), ("l", 1)),
    **dict.fromkeys(("ML", "МЛ"), ("l", 1000)),
    "CL": ("l", 100), "DL": ("l", 10),
}
_PACK = re.compile(
    r"(?<![\d.,])(?:(\d{1,4})\s*[XХ×*]\s*)?(\d{1,6}(?:[.,]\d{1,4})?)\s*"
    rf"({'|'.join(_MEASURES)})(?:\s*[XХ×*]\s*(\d{{1,4}}))?(?!\w)"
)
_PIECES = {"PCS", "PC", "KOM", "KOMADA", "КОМ", "ШТ"}
_NO_PACK = {"CLOTHING", "ELECTRONICS", "HOME", "SPORTS", "OFFICE", "HOME IMPROVEMENT"}
_CENT = Decimal("0.01")


def _round(value):
    rounded = value.quantize(_CENT, rounding=ROUND_HALF_UP)
    return rounded if rounded else Decimal("0.00")


def _percent(part, total):
    return str(_round(100 * part / total)) if total else None


def _product(row):
    """Keep flavours, brands and fat percentages. Product IDs are shop-specific."""
    name = " ".join((row["name_normalized"] or "").upper().split())
    name = re.sub(r"(?<=\d),(?=\d)", ".", name)
    unit = (row["unit"] or "").upper().strip().rstrip(".")
    qty = row["quantity"]
    if not name or qty is None or not qty.is_finite() or qty <= 0:
        return None
    # A capacity (e.g. 35 L bin liners) needn't describe the amount being sold.
    capacity = row["category_wide"] in _NO_PACK or row["category_narrow"] == "PAPER GOODS"
    packs = [] if capacity else list(_PACK.finditer(name))
    if len(packs) > 1:
        return None
    if packs:
        pack, = packs
        before, size, measure, after = pack.groups()
        dimension, divisor = _MEASURES[measure]
        count = Decimal(before or after or 1)
        if (before and after) or not count or not Decimal(size):
            return None
        if unit in _PIECES or unit == "PACK":
            qty = qty * Decimal(size) * count / divisor
            unit = dimension.upper()
        elif unit not in _MEASURES or _MEASURES[unit][0] != dimension:
            return None
        # Measured receipt quantities already include the weight/volume.
        name = " ".join((name[:pack.start()] + " " + name[pack.end():]).split())
    if unit in _MEASURES:
        unit, divisor = _MEASURES[unit]
        qty /= divisor
        suffix = name.split()[-1].rstrip(".") if name else ""
        if suffix in _MEASURES and _MEASURES[suffix][0] == unit:
            name = name.rsplit(None, 1)[0] if len(name.split()) > 1 else ""
    elif unit in _PIECES:
        unit = "pcs"
    else:
        return None
    name = name.strip(" -/.,;()[]")
    if not any(c.isalpha() for c in name):
        return None
    return (name, unit), qty


@dataclass
class _Total:
    amount: Decimal = Decimal(0)
    quantity: Decimal = Decimal(0)
    count: int = 0

    def add(self, cost, quantity):
        self.amount += cost
        self.quantity += quantity
        self.count += 1

    @property
    def price(self):
        return self.amount / self.quantity


@dataclass
class _Period:
    start: date
    end: date
    amount: Decimal = Decimal(0)
    positive: Decimal = Decimal(0)
    observed: bool = False
    items: dict = field(default_factory=lambda: defaultdict(_Total))

    @property
    def eligible(self):
        return sum((item.amount for item in self.items.values()), Decimal(0))

    def summary(self, common_amount):
        return dict(start=self.start.isoformat(), end=self.end.isoformat(),
                    total=str(_round(self.amount)) if self.observed else None,
                    coverage=_percent(common_amount, self.positive))


def _periods(month, today):
    previous_end = month - timedelta(days=1)
    end = month.replace(day=monthrange(month.year, month.month)[1])
    if month <= today <= end:
        days = min(today.day, previous_end.day)
        end, previous_end = month.replace(day=days), previous_end.replace(day=days)
    return _Period(previous_end.replace(day=1), previous_end), _Period(month, end)


def _compare(old, new):
    common = sorted(old.items.keys() & new.items.keys(), key=lambda k: (-old.items[k].amount, k))
    base = sum((old.items[key].amount for key in common), Decimal(0))
    current = sum((new.items[key].amount for key in common), Decimal(0))
    # Laspeyres: reprice the previous basket at current quantity-weighted prices.
    repriced = sum((old.items[key].quantity * new.items[key].amount / new.items[key].quantity
                    for key in common), Decimal(0))
    items = [dict(name=key[0], unit=key[1], previous=str(_round(old.items[key].price)),
                  current=str(_round(new.items[key].price))) for key in common]
    result = dict(previous=old.summary(base), current=new.summary(current), common=len(common),
                  inflation=_percent(repriced - base, base), matched=items, change=None)
    if old.observed and new.observed:
        # Difference rounded subtotals so even the displayed cents reconcile.
        delta = _round(new.amount) - _round(old.amount)
        eligible = _round(new.eligible) - _round(old.eligible)
        result["change"] = dict(
            total=str(delta),
            price=str(_round(repriced) - _round(base)) if common else None,
            quantity=str(_round(current) - _round(repriced)) if common else None,
            basket=str(eligible - (_round(current) - _round(base))),
            other=str(delta - eligible),
        )
    return result


def _detail(key, lines):
    name, unit = key
    shops = defaultdict(_Total)
    latest = {}
    history = []
    for day, shop, quantity, cost, label in lines:
        if shop != "Без магазина":
            shops[shop].add(cost, quantity)
            latest[shop] = day
        point = dict(date=day, shop=shop, price=str(_round(cost / quantity)),
                     quantity=format(quantity.normalize(), "f"))
        if label != name:
            point["label"] = label
        history.append(point)
    stores = [dict(shop=shop, price=str(_round(total.price)), count=total.count, last=latest[shop])
              for shop, total in sorted(shops.items(), key=lambda pair: (pair[1].price, pair[0]))]
    return dict(name=name, unit=unit, shops=stores, history=history)


def _report(rows, month, today, *, with_products=True):
    old, new = _periods(month, today)
    catalogue = defaultdict(list)
    for row in rows:
        day, cost = row["purchase_date"], row["line_total"]
        if day is None or day > today or cost is None or not cost.is_finite() or not cost:
            continue
        period = old if old.start <= day <= old.end else new if new.start <= day <= new.end else None
        if period:
            period.observed = True
            period.amount += cost
            if cost > 0:
                period.positive += cost
        if cost < 0 or not row["has_product"]:
            continue
        item = _product(row)
        if item is None:
            continue
        key, quantity = item
        if period:
            period.items[key].add(cost, quantity)
        if not with_products:
            continue
        shop = (row["shop_name"] or "").strip()
        if not shop or shop.upper() == "БЕЗ МАГАЗИНА":
            shop = "Без магазина"
        catalogue[key].append((day.isoformat(), shop, quantity, cost, row["name_normalized"]))
    products = [_detail(key, catalogue[key])
                for key in sorted(catalogue, key=lambda k: (-len(catalogue[k]), k))]
    return dict(month=month.isoformat()[:7], products=products, **_compare(old, new))


def prices(ledger, month: date, *, compare=False, include_hidden=False):
    with ledger._connection() as db:
        db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        state = db.execute("""
            SELECT current_date AS today, EXISTS (
                SELECT 1 FROM stg.family_entries WHERE processed_at IS NULL
            ) OR EXISTS (SELECT 1 FROM stg.pending_deletions)
              OR EXISTS (SELECT 1 FROM stg.purchase_edits WHERE processed_at IS NULL) AS pending
        """).fetchone()
        rows = published_rows(db)
        report = _report(rows, month, state["today"], with_products=not compare)
        if compare:
            del report["products"]
            items = catalogue(db, rows, state["today"])
            if not include_hidden:  # Older phones cannot filter hidden rows locally.
                items = [item for item in items if not item["hidden"]]
            report.update(as_of=state["today"].isoformat(), catalogue=items)
        return dict(report, pending=state["pending"])


def edit_catalogue(ledger, changes):
    with ledger._connection() as db:
        db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
        today = db.execute("SELECT current_date AS today").fetchone()["today"]
        return save_settings(db, catalogue(db, published_rows(db), today), changes)


def set_visibility(ledger, change):
    result = {"key": change.key, "hidden": change.hidden}
    with ledger._connection() as db:
        db.execute("SELECT pg_advisory_xact_lock(%s)", (WRITE_LOCK,))
        if change.hidden:
            today = db.execute("SELECT current_date AS today").fetchone()["today"]
            items = catalogue(db, published_rows(db), today)
            item = next((p for p in items if p["key"] == change.key), None)
            if not item or not incomplete(item):
                raise HTTPException(409, "Товар уже уточнён или удалён. Обнови цены.")
            # A retry from another phone should not move the item to the top.
            if item["hidden"]:
                result["hidden_at"] = item["hidden_at"]
            else:
                row = db.execute("INSERT INTO meta.price_hidden (product_key) VALUES (%s) RETURNING hidden_at",
                                 (change.key,)).fetchone()
                result["hidden_at"] = row["hidden_at"].isoformat()
        else:
            db.execute("DELETE FROM meta.price_hidden WHERE product_key = %s", (change.key,))
    return result


def published_rows(db):
    return db.execute("""
        SELECT f.purchase_date, f.shop_name, f.name_normalized, f.quantity, f.unit,
               f.line_total, f.category_wide, f.category_narrow,
               CASE WHEN f.source_type = 'receipt' THEN true
                    WHEN f.source_type <> 'manual' THEN false
                    WHEN c.input_id IS NULL THEN true
                    ELSE NOT i.edit_pending AND upper(trim(i.name_edit)) NOT IN
                        (upper(trim(i.shop_source)), upper(trim(i.merchant_name_source)))
               END AS has_product,
               f.source_type, f.id, f.receipt_id, f.name_source, f.unit_price,
               raw.unit AS receipt_unit, raw.name_source AS receipt_name,
               coalesce(nullif(r.first_seen_at, ''), nullif(i.created_at, ''))::timestamptz AS added_at
        FROM star.f_purchase f
        LEFT JOIN stg.receipt_items raw ON f.source_type = 'receipt' AND raw.id = f.id
        LEFT JOIN stg.receipts r ON r.id = raw.receipt_id
        LEFT JOIN stg.card_entries c ON f.source_type = 'manual' AND f.id = c.input_id
        LEFT JOIN stg.effective_input_entries i ON f.source_type = 'manual' AND f.id = i.id
        WHERE f.currency = 'RSD'
        UNION ALL
        SELECT r.receipt_date, NULL, NULL, NULL, NULL,
               r.total - coalesce(sum(f.line_total), 0), NULL, NULL, false, 'adjustment', r.id,
               NULL, NULL, NULL, NULL, NULL, NULL
        FROM star.d_receipt r
        LEFT JOIN star.f_purchase f ON f.source_type = 'receipt' AND f.receipt_id = r.id
        WHERE r.currency = 'RSD'
        GROUP BY r.id, r.receipt_date, r.total
        HAVING r.total <> coalesce(sum(f.line_total), 0)
        ORDER BY purchase_date, source_type, id
    """).fetchall()
