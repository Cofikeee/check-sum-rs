from datetime import date
from decimal import Decimal
from uuid import uuid4

import pytest
from pydantic import ValidationError

from receipts.chat_purchase import ChatPurchase


def example(**kwargs):
    values = dict(request_id=uuid4(), purchased="2023-04-26", merchant="Test Market",
                  amount="270.10", items=[dict(name="Mleko", quantity=2, amount="220.10"),
                                         dict(name="Hleb", amount=50)])
    return ChatPurchase.model_validate(dict(values, **kwargs))


def test_photo_totals_quantity_and_time():
    parsed = example(clock="18:52", payment="cash").receipt()
    assert parsed.receipt_datetime.isoformat() == "2023-04-26T18:52:00+02:00"
    assert parsed.gross_total == Decimal("270.10")
    assert parsed.items[0].unit_price == Decimal("110.05")
    assert parsed.items[1].quantity == 1
    assert not parsed.qr_url and not parsed.fiscal_receipt_number


@pytest.mark.parametrize("invalid", [
    dict(amount="290"), dict(currency="дин"), dict(items=[]),
    dict(merchant=" "), dict(purchased="2999-01-01"), dict(clock="24:00"),
    dict(items=[dict(name="Test", quantity=0, amount="270.10")]),
    dict(items=[dict(name="Test", amount="270.10", account="private")]),
])
def test_malformed_purchase(invalid):
    with pytest.raises(ValidationError):
        example(**invalid)


def test_historical_rate_keeps_line_totals_consistent(monkeypatch):
    monkeypatch.setattr("receipts.bank.daily_rates",
                        lambda day: (date(2023, 4, 25), {"KZT": Decimal("1"), "RSD": Decimal("4")}))
    receipt = example(amount="0.06", currency="KZT",
                      items=[dict(name="Test", amount="0.02")] * 3).receipt()
    assert receipt.gross_total == sum(i.line_total for i in receipt.items) == Decimal("0.02")
    assert receipt.payment_details[0]["rate_date"] == "2023-04-25"
