"""Versioned household corrections. Receipt and card source data stay immutable."""
from datetime import date as Date, datetime
from decimal import Decimal
from hashlib import sha256
from typing import Annotated
from uuid import UUID

from fastapi import HTTPException
from psycopg.types.json import Jsonb
from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator

from .category import CATEGORY_PAIRS
from .chat_purchase import BELGRADE, CENT, Name
from .normalize import _name_without_code

Id = Annotated[int, Field(strict=True, gt=0, le=2**63 - 1)]
Money = Annotated[Decimal, Field(max_digits=14, decimal_places=2),
                  AfterValidator(lambda amount: amount.quantize(CENT))]


class EditItem(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: Id
    name: Name | None = None
    amount: Money | None = None
    category: str | None = Field(default=None, max_length=80)

    @model_validator(mode="after")
    def check_item(self):
        if self.name is None and self.amount is None and self.category is None:
            raise ValueError("Нет изменений позиции")
        if self.category is not None and self.category not in CATEGORY_PAIRS:
            raise ValueError("Неизвестная категория")
        return self


class EditPurchase(BaseModel):
    model_config = ConfigDict(extra="forbid")
    request_id: UUID
    manual: bool = Field(strict=True)
    id: Id
    version: int = Field(strict=True, ge=0, lt=2**63 - 1)
    shop: Name | None = None
    date: Date | None = None
    amount: Money | None = None
    items: list[EditItem] = Field(default_factory=list, max_length=500)

    @model_validator(mode="after")
    def check_purchase(self):
        if not self.items and self.shop is None and self.date is None and self.amount is None:
            raise ValueError("Нет изменений покупки")
        if self.date is not None and not Date(2000, 1, 1) <= self.date <= datetime.now(BELGRADE).date():
            raise ValueError("Проверь дату покупки")
        if self.amount == 0:
            raise ValueError("Проверь итог покупки")
        if len({item.id for item in self.items}) != len(self.items):
            raise ValueError("Позиция указана дважды")
        if self.manual:
            if self.amount is not None and self.amount < 0:
                raise ValueError("Проверь сумму покупки")
            for item in self.items:
                if item.id != self.id:
                    raise ValueError("Позиция не относится к покупке")
                if (item.amount is not None and item.amount <= 0) or (self.amount is not None and item.amount not in (None, self.amount)):
                    raise ValueError("Проверь сумму единственной позиции")
        return self


def lock_changes(db):
    # Use the same locks as receipt ingestion and bank import, in a fixed order.
    # A bank charge can become hidden when a matching receipt arrives.
    db.execute("SELECT pg_advisory_xact_lock(7358101)")
    db.execute("SELECT pg_advisory_xact_lock(7358102)")


def purchase_at_version(db, manual, purchase_id, version):
    if manual:
        row = db.execute("""
            SELECT i.*, EXISTS (SELECT 1 FROM card_matches WHERE input_id = i.id) AS matched
            FROM effective_input_entries i WHERE i.id = %s
        """, (purchase_id,)).fetchone()
    else:
        row = db.execute("SELECT * FROM effective_receipts WHERE id = %s", (purchase_id,)).fetchone()
    if row and (row["version"] != version or row.get("matched")):
        raise HTTPException(409, "Покупка изменилась. Обнови историю и проверь правки")
    return row


def _apply_items(db, body, row):
    if body.manual:
        lines = {body.id: row}
        amount = row["amount_edit"]
    else:
        lines = {line["id"]: line for line in db.execute("""
            SELECT id, original_name, line_total FROM effective_receipt_items
            WHERE receipt_id = %s AND id = ANY(%s)
        """, (body.id, [item.id for item in body.items]))}
        amount = row["gross_total"]

    refund = not body.manual and row["gross_total"] is not None and row["gross_total"] < 0
    if body.amount is not None and (body.amount < 0) != refund:
        raise HTTPException(422, "Проверь знак суммы покупки")
    items = row["item_edits"] or {}
    rules = {}
    for change in body.items:
        if change.id not in lines:
            raise HTTPException(422, "Позиция не относится к покупке")
        line = lines[change.id]
        item = items.setdefault(str(change.id), {})
        if change.name is not None:
            item["name"] = change.name
        if change.amount is not None:
            if body.manual:
                amount = change.amount
            else:
                if change.amount and (change.amount < 0) != refund:
                    raise HTTPException(422, "Проверь знак суммы позиции")
                # Carry forward any existing adjustment between the receipt and its lines.
                amount = (amount or 0) + change.amount - (line["line_total"] or 0)
                item["amount"] = str(change.amount)
        if change.category is not None:
            item["category"] = change.category
        if change.category or (change.name and "category" in item):
            # A future scan has the raw label, while a manual purchase may use the new name.
            for name in (line["original_name"], item.get("name")):
                if name and (key := _name_without_code(name)):
                    rules[key] = item["category"].split("/")
    if body.amount is not None:
        amount = body.amount
    if any(i.amount is not None for i in body.items) and not 0 < (-amount if refund else amount) < 10**12:
        raise HTTPException(422, "Проверь итог покупки")
    if rules:
        with db.cursor() as cursor:
            cursor.executemany("""
                INSERT INTO meta.category_overrides (name_normalized, category_wide, category_narrow, updated_at)
                VALUES (%s, %s, %s, clock_timestamp())
                ON CONFLICT (name_normalized) DO UPDATE SET
                    category_wide = excluded.category_wide, category_narrow = excluded.category_narrow,
                    updated_at = excluded.updated_at
            """, [(name, wide, narrow) for name, (wide, narrow) in rules.items()])
    return amount, items


def edit_purchase(ledger, member, body: EditPurchase):
    fingerprint = sha256(body.model_dump_json(exclude_none=True).encode()).digest()
    with ledger._connection() as db:
        lock_changes(db)
        previous = db.execute("""
            SELECT member, request_hash, version, purchase_date FROM purchase_edits WHERE request_id = %s
        """, (body.request_id,)).fetchone()
        if previous:
            if previous["member"] != member or previous["request_hash"] != fingerprint:
                raise HTTPException(409, "Идентификатор правки уже использован")
            return dict(id=body.id, manual=body.manual, version=previous["version"], duplicate=True,
                        month=previous["purchase_date"].strftime("%Y-%m"))
        row = purchase_at_version(db, body.manual, body.id, body.version)
        if not row:
            raise HTTPException(404, "Покупка удалена или не найдена")
        amount, items = _apply_items(db, body, row)
        day = body.date or row["purchase_date"]
        db.execute("""
            INSERT INTO purchase_edits (request_id, member, request_hash, receipt_id, input_id,
                                        version, shop, purchase_date, amount, items)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
        """, (body.request_id, member, fingerprint, None if body.manual else body.id,
              body.id if body.manual else None, body.version + 1, body.shop or row["shop_edit"],
              day, amount, Jsonb(items)))
        return dict(id=body.id, manual=body.manual, version=body.version + 1, duplicate=False,
                    month=day.strftime("%Y-%m"))
