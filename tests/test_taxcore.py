from decimal import Decimal

import pytest

from receipts.taxcore import FiscalReceiptError, parse_taxcore
from receipts.verification import VerificationParser


QR_URL = "https://suf.purs.gov.rs/v/?vl=QUJDREVGR0g%3D"

JOURNAL = "\n".join([
    "============ ФИСКАЛНИ РАЧУН ============",
    "               100000207                ",
    "-------------ПРОМЕТ ПРОДАЈА-------------",
    "Артикли",
    "========================================",
    "Назив   Цена         Кол.         Укупно",
    "4342300 Jast. od mem.pene 30x50x10/7 WEL",
    "L KVINA/KOM (Ђ)                         ",
    "     2.250,00          1        2.250,00",
    "Luk crni/KG/0083325 (Е)                 ",
    "        39,99      0,636           25,43",
    "KESA ZA SMECE  35L 30/1  KOM (Ђ)      ",
    "        79,99          1           79,99",
    "----------------------------------------",
    "Укупан износ:                   2.355,42",
    "Платна картица:                 2.355,42",
    "========================================",
    "Ознака       Име      Стопа        Порез",
    "Ђ           О-ПДВ   20,00%        388,33",
    "----------------------------------------",
    "Укупан износ пореза:              388,33",
])


def _payload(items: list[dict] | None, total: str = "2355.42") -> dict:
    return {
        "isValid": True,
        "invoiceRequest": {
            "businessName": "TEST DOO",
            "taxId": "100000207",
            "invoiceType": 0,
            "transactionType": 0,
            "payments": [{"paymentType": 2, "amount": 2355.42}],
            "items": items,
        },
        "invoiceResult": {
            "invoiceNumber": "ABCDEFGH-ABCDEFGH-1",
            "sdcTime": "2026-10-11T00:30:00.000+02:00",
            "totalAmount": total,
        },
        "journal": JOURNAL,
    }


def test_journal_parser_handles_wrapped_names_weights_and_thousands() -> None:
    items = parse_taxcore(_payload([]), QR_URL).items
    assert [(item.name_source, item.quantity, item.unit_price, item.line_total, item.tax_symbol)
            for item in items] == [
        ("4342300 Jast. od mem.pene 30x50x10/7 WELL KVINA/KOM", Decimal("1"), Decimal("2250.00"), Decimal("2250.00"), "Ђ"),
        ("Luk crni/KG/0083325", Decimal("0.636"), Decimal("39.99"), Decimal("25.43"), "Е"),
        ("KESA ZA SMECE  35L 30/1  KOM", Decimal("1"), Decimal("79.99"), Decimal("79.99"), "Ђ"),
    ]
    assert [item.position for item in items] == [1, 2, 3]
    assert items[1].unit == "kg"


def test_nested_taxcore_json_preserves_amounts_and_offset():
    data = _payload([{"name": "Mleko/KOM", "quantity": 2, "unitPrice": 100.5,
                      "totalAmount": 201, "labels": ["Ђ"]}], total="201")
    parsed = VerificationParser().from_mapping(data, QR_URL, "application/json", 200)
    assert parsed.merchant_name_source == "TEST DOO"
    assert parsed.receipt_datetime.isoformat() == "2026-10-11T00:30:00+02:00"
    assert parsed.items[0].line_total == Decimal(201)
    assert parsed.payment_method == "Card"
    assert parsed.fiscal_receipt_number == "ABCDEFGH-ABCDEFGH-1"
    assert parsed.tax_total == Decimal("388.33")


def test_invalid_receipt_and_inconsistent_journal_fail_closed():
    with pytest.raises(FiscalReceiptError):
        parse_taxcore(_payload([], total="123.00"), QR_URL)
    with pytest.raises(FiscalReceiptError):
        parse_taxcore(dict(_payload([]), isValid=False), QR_URL)


def test_taxcore_sale_unit_from_dedicated_field_and_label():
    items = parse_taxcore(_payload([
        {"name": "Sir", "quantity": "0.25", "unitOfMeasure": "kg", "unitPrice": 400, "totalAmount": 100},
        {"name": "Badem/KG", "quantity": "0.1", "unitPrice": 1000, "totalAmount": 100},
        {"name": "Sok 500ml/KOM", "quantity": "2", "unitPrice": 50, "totalAmount": 100},
    ], total="300"), QR_URL).items
    assert [i.unit for i in items] == ["kg", "kg", "kom"]
    assert [i.quantity for i in items] == [Decimal("0.25"), Decimal("0.1"), Decimal("2")]
