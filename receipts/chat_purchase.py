"""A structured purchase extracted by the user's chat, with no transcript or photo."""
from datetime import date, datetime, time
from decimal import Decimal, ROUND_HALF_UP
from typing import Annotated, Literal
from uuid import UUID
from zoneinfo import ZoneInfo

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, model_validator

from .bank import convert
from .category import CATEGORY_PAIRS
from .models import ParsedReceipt, ReceiptItemDraft

BELGRADE = ZoneInfo("Europe/Belgrade")
Name = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=180,
                                        pattern=r"^[^\x00-\x1f\x7f]+$")]
CENT = Decimal("0.01")


class ChatItem(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: Name
    category: str | None = Field(default=None, max_length=80)
    amount: Decimal = Field(ge=0, max_digits=12, decimal_places=2)
    quantity: Decimal = Field(default=Decimal(1), gt=0, le=1_000_000, decimal_places=4)
    unit: Literal["pcs", "kg", "g", "l", "ml", "pack", "set"] = "pcs"


class ChatPurchase(BaseModel):
    model_config = ConfigDict(extra="forbid")
    request_id: UUID
    merchant: Name
    purchased: date
    clock: str | None = Field(default=None, pattern=r"^([01][0-9]|2[0-3]):[0-5][0-9](:[0-5][0-9])?$")
    number: str | None = Field(default=None, pattern=r"^[A-Za-z0-9]{8}-[A-Za-z0-9]{8}-[0-9]{1,14}$")
    payment: Literal["cash", "card"] | None = None
    amount: Decimal = Field(gt=0, max_digits=12, decimal_places=2)
    currency: str = Field(default="RSD", pattern=r"^[A-Z]{3}$")
    items: list[ChatItem] = Field(min_length=1, max_length=200)

    @model_validator(mode="after")
    def check_purchase(self):
        if not date(2000, 1, 1) <= self.purchased <= datetime.now(BELGRADE).date():
            raise ValueError("Проверь дату покупки")
        if any(i.category is not None and i.category not in CATEGORY_PAIRS for i in self.items):
            raise ValueError("Неизвестная категория")
        if sum(item.amount for item in self.items) != self.amount:
            raise ValueError("Сумма позиций не совпадает с итогом")
        return self

    def receipt(self) -> ParsedReceipt:
        total, rate_date, rate = convert(self)
        if total <= 0 or total > Decimal("2000000000"):
            raise ValueError("Проверь сумму покупки в динарах")
        receipt = ParsedReceipt(
            merchant_name_source=self.merchant,
            receipt_datetime=datetime.combine(self.purchased, time.fromisoformat(self.clock or "12:00"), BELGRADE),
            gross_total=total, payment_method=self.payment,
            fiscal_receipt_number=self.number.upper() if self.number else None,
            source_method="chat",
        )
        if self.currency != "RSD":
            receipt.payment_details.append({"currency": self.currency, "amount": str(self.amount),
                                            "rate": str(rate), "rate_date": rate_date.isoformat()})
        # Round running totals so converted lines always sum to the converted purchase.
        subtotal = previous = Decimal(0)
        for index, item in enumerate(self.items, 1):
            subtotal += item.amount
            converted = (subtotal * rate).quantize(CENT, rounding=ROUND_HALF_UP)
            line = converted - previous
            price = (line / item.quantity).quantize(CENT, rounding=ROUND_HALF_UP)
            if price > 2_147_483_647:
                raise ValueError("Проверь цену за единицу")
            receipt.items.append(ReceiptItemDraft(index, item.name, item.quantity, item.unit, price, line,
                                                  category_hint=item.category))
            previous = converted
        return receipt
