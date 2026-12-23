from decimal import Decimal

import pytest

from receipts.verification import ReceiptVerificationClient, VerificationParser, VerificationError


HTML = """
<html><body>
<div>ПИБ: 100039229</div>
<div>Предузеће: ОГРАНАК 081 НОВИ ПАЗАР</div>
<div>За уплату: 5.618,00</div>
<div>Порез укупно: 936,33</div>
<div>Начин плаћања: Готовина</div>
<div>Време на безбедносном елементу: 26.04.2023. 13:15:12</div>
<div>Број рачуна: H453PTCR-T84XL200-618</div>
<table>
 <tr><th>Назив</th><th>Количина</th><th>Јед. цена са ПДВ</th><th>Укупна цена</th></tr>
 <tr><td>LOPTA UCL /KOM</td><td>1,00</td><td>2.799,00</td><td>2.799,00</td></tr>
</table>
</body></html>
"""


def test_official_html_parser_extracts_receipt_and_items() -> None:
    parsed = VerificationParser().from_html(HTML, "https://suf.purs.gov.rs/v/?vl=test", "text/html", 200)
    assert parsed.merchant_name_source == "ОГРАНАК 081 НОВИ ПАЗАР"
    assert parsed.gross_total == Decimal("5618.00")
    assert parsed.tax_total == Decimal("936.33")
    assert parsed.payment_method == "cash"
    assert parsed.fiscal_receipt_number == "H453PTCR-T84XL200-618"
    assert parsed.items[0].line_total == Decimal("2799.00")
    assert parsed.items[0].unit == "kom"


def test_json_parser_extracts_receipt() -> None:
    parsed = VerificationParser().from_mapping({
        "companyName": "MAXI",
        "sdcDateTime": "2026-10-13T10:00:00+02:00",
        "totalAmount": 100.0,
        "invoiceNumber": "A-1",
        "paymentType": "Card",
        "items": [{"name": "HLEB", "quantity": 1, "unitPrice": 100, "totalAmount": 100}],
    }, None, "application/json", 200)
    assert parsed.merchant_name_source == "MAXI"
    assert parsed.payment_method == "card"
    assert parsed.items[0].name_source == "HLEB"


def test_client_rejects_non_https_and_non_allowlisted_host() -> None:
    client = ReceiptVerificationClient(("suf.purs.gov.rs",))
    with pytest.raises(VerificationError):
        client.fetch("http://suf.purs.gov.rs/v/?vl=test")
    with pytest.raises(VerificationError):
        client.fetch("https://example.com/receipt")


def test_fetch_split_html_fields_and_enforce_limit(monkeypatch) -> None:
    import httpx

    html = HTML.replace("Предузеће: ", "Предузеће:</div><div>")
    url = "https://suf.purs.gov.rs/v/?vl=test"
    client = ReceiptVerificationClient(("suf.purs.gov.rs",))
    monkeypatch.setattr("socket.getaddrinfo", lambda *a, **k: [(None, None, None, None, ("1.1.1.1", 443))])
    monkeypatch.setattr(httpx.HTTPTransport, "handle_request",
                        lambda self, request: httpx.Response(200, text=html, headers={"content-type": "text/html"}))
    receipt, _ = client.fetch(url)
    assert receipt.merchant_name_source == "ОГРАНАК 081 НОВИ ПАЗАР"
    assert receipt.merchant_tax_id == "100039229"
    client.max_response_bytes = 10
    with pytest.raises(VerificationError, match="too large"):
        client.fetch(url)


def test_html_and_json_read_sale_unit_separately_from_product_size():
    html = HTML.replace("Назив</th>", "Назив</th><th>Јединица мере</th>").replace(
        "LOPTA UCL /KOM</td><td>1,00", "Badem</td><td>кг</td><td>0,250")
    item, = VerificationParser().from_html(html, None, "text/html", 200).items
    assert (item.quantity, item.unit, item.unit_price) == (Decimal("0.25"), "kg", Decimal("2799"))
    items = VerificationParser()._items_from_mapping([
        dict(name="Sir", quantity=200, unitOfMeasure="g"),
        dict(name="Mleko 968ml", quantity=2, unit="KOM"),
        dict(name="Sok [ML]", quantity=250, unitPrice=1),
        dict(name="Brašno 1 KG", quantity=2, unitPrice=110),
        dict(name="Kinder čokolada 100G/kg", quantity=1),
        dict(name="Sveže mleko 3.2%", quantity=1, unitPrice=124.99),
        dict(name="Luk", quantity="0,138 кг", unitPrice=499.99),
        dict(name="Sok", quantity="500ml", unitPrice=0.3),
        dict(name="Banane", quantity="2 g", unit="kg"),
    ])
    assert [item.unit for item in items] == ["g", "kom", "ml", None, None, None, "kg", "ml", None]
    assert [item.quantity for item in items[-3:]] == [Decimal("0.138"), Decimal("500"), None]
