from datetime import date
from decimal import Decimal

from fastapi.testclient import TestClient
import psycopg
import pytest

from receipts.api import make_app
from receipts.database import rebuild
from receipts.prices import _product, _report, prices
from tests.test_family import KEYS, auth, ledger, verifier


def line(day="2025-02-05", name="MLEKO", unit="l", quantity="1", amount="120", shop="LIDL", **extra):
    return dict(purchase_date=date.fromisoformat(day), name_normalized=name, shop_name=shop,
                quantity=Decimal(quantity) if quantity is not None else None, unit=unit,
                line_total=Decimal(amount), category_wide="FOOD", category_narrow="DAIRY",
                has_product=True) | extra


@pytest.mark.parametrize("label,unit,quantity,name,measure,expected", [
    ("MLEKO 2,8% 0,5 L", "pcs", "2", "MLEKO 2.8%", "l", "1"),
    ("MLEKO 2.8% 1 LITAR", "kom", "1", "MLEKO 2.8%", "l", "1"),
    ("Молоко 6 × 250 мл", "pack", "2", "МОЛОКО", "l", "3"),
    ("SOK 330MLX2", "pcs", "1", "SOK", "l", ".66"),
    ("Сыр 200 г", "шт.", "2", "СЫР", "kg", ".4"),
    ("Сыр 200 г", "g", "400", "СЫР", "kg", ".4"),
    ("Сыр 200 г", "kg", ".4", "СЫР", "kg", ".4"),
    ("Сыр", "г", "400", "СЫР", "kg", ".4"),
    ("KAFA 4X125GR", "kom", "2", "KAFA", "kg", "1"),
    ("VODA", "ml", "200", "VODA", "l", ".2"),
    ("BANANA KG", "kg", ".6", "BANANA", "kg", ".6"),
    ("JAJA 10 PCS", "pcs", "1", "JAJA 10 PCS", "pcs", "1"),
])
def test_unit_or_packaging_applies_once(label, unit, quantity, name, measure, expected):
    assert _product(line(name=label, unit=unit, quantity=quantity)) == ((name, measure), Decimal(expected))


@pytest.mark.parametrize("changes", [
    dict(name=""), dict(name="1L", unit="pcs"), dict(unit="m"), dict(unit="set"),
    dict(quantity=None), dict(quantity="-1"), dict(quantity="0"), dict(quantity="NaN"),
    dict(name="SOK 1L + 200ML", unit="pcs"), dict(name="MLEKO 500ML", unit="kg"),
    dict(name="MLEKO 0L", unit="pcs"),
])
def test_incomparable_items(changes):
    assert _product(line(**changes)) is None


def test_container_capacity_is_not_food_volume_and_unknown_shops_do_not_compete():
    lines = [line(name="KESA 35L", unit="pcs", category_wide="HOME", shop=None),
             line(name="KESA 35L", unit="pcs", category_wide="HOME", shop="БЕЗ МАГАЗИНА")]
    item, = _report(lines, date(2025, 2, 1), date(2025, 3, 5))["products"]
    assert item["name"] == "KESA 35L" and item["unit"] == "pcs"
    assert not item["shops"] and len(item["history"]) == 2


def test_all_time_history_and_weighted_comparison_preserve_variants():
    rows = [
        line("2020-05-10", quantity="3", amount="300", shop="MAXI"),
        line("2024-11-03", name="MLEKO 500ML", unit="pcs", quantity="2", amount="140", shop="MAXI"),
        line("2024-12-04", name="MLEKO 500ML", unit="pcs", amount="50", shop="DIS"),
        line("2025-01-09", amount="123.49"), line("2025-02-06", name="MLEKO 2.8%"),
        line("2025-02-07", unit="kg"), line("2025-02-08", unit="pcs"),
        line("2025-02-09", name="MLEKO 3.2%"), line("2025-03-01", amount="99"),
    ]
    data = _report(rows, date(2024, 12, 1), date(2025, 2, 28))
    assert [(p["name"], p["unit"]) for p in data["products"]] == [
        ("MLEKO", "l"), ("MLEKO", "kg"), ("MLEKO", "pcs"), ("MLEKO 2.8%", "l"), ("MLEKO 3.2%", "l")]
    milk = data["products"][0]
    assert [point["date"] for point in milk["history"]] == [
        "2020-05-10", "2024-11-03", "2024-12-04", "2025-01-09"]
    assert milk["history"][2]["quantity"] == "0.5"
    assert milk["history"][2]["label"] == "MLEKO 500ML"
    assert milk["shops"] == [
        {"shop": "DIS", "price": "100.00", "count": 1, "last": "2024-12-04"},
        {"shop": "MAXI", "price": "110.00", "count": 2, "last": "2024-11-03"},
        {"shop": "LIDL", "price": "123.49", "count": 1, "last": "2025-01-09"},
    ]


def test_price_quantity_basket_and_unknown_reconcile_to_spending():
    rows = [
        line("2025-01-01", quantity="2", amount="200"),
        line("2025-01-31", name="SIR 500G", unit="pcs", amount="100"),
        line("2025-01-31", name="HLEB", unit="pcs", amount="80"),
        line("2025-01-31", name="CARD", has_product=False, amount="20"),
        line(name="MLEKO 500ML", unit="pcs", quantity="2", amount="130"),
        line(quantity="2", amount="230", shop="MAXI"),
        line(name="SIR", unit="g", quantity="250", amount="40"),
        line(name="VODA", amount="110"), line(name="CARD", amount="17", has_product=False),
        line(name="REFUND", amount="-7"), line(name="UNKNOWN", amount="10", quantity=None),
        line(name="FREE", amount="0"),
    ]
    data = _report(rows, date(2025, 2, 1), date(2025, 3, 22))
    assert data["previous"]["total"] == "400.00"
    assert data["current"]["total"] == "530.00"
    assert data["common"] == 2 and data["inflation"] == "6.67"
    assert data["matched"] == [
        dict(name="MLEKO", unit="l", previous="100.00", current="120.00"),
        dict(name="SIR", unit="kg", previous="200.00", current="160.00"),
    ]
    assert data["previous"]["coverage"] == "75.00"
    assert data["current"]["coverage"] == "74.49"
    assert data["change"] == dict(total="130.00", price="20.00", quantity="80.00", basket="30.00", other="0.00")
    assert {item["name"] for item in data["products"]} == {"MLEKO", "SIR", "VODA", "HLEB"}


def test_partial_month_clamps_both_periods_and_keeps_outside_prices_searchable():
    rows = [
        line("2024-02-29", amount="200"), line("2024-03-29", amount="210"),
        line("2024-03-30", amount="300"),
    ]
    data = _report(rows, date(2024, 3, 1), date(2024, 3, 30))
    assert data["previous"]["end"] == "2024-02-29"
    assert data["current"]["end"] == "2024-03-29"
    assert data["inflation"] == "5.00" and len(data["products"][0]["history"]) == 3
    data = _report(rows, date(2024, 3, 1), date(2024, 4, 1))
    assert data["current"]["end"] == "2024-03-31" and data["current"]["total"] == "510.00"


def test_missing_period_or_disjoint_products_are_not_zero_inflation():
    rows = [line("2024-12-04", amount="17"), line("2024-12-15", amount="900"),
            line("2025-01-04", name="SIR", amount="100")]
    data = _report(rows, date(2025, 1, 1), date(2025, 1, 10))
    assert data["previous"]["end"] == "2024-12-10" and data["current"]["end"] == "2025-01-10"
    assert data["inflation"] is None and data["common"] == 0
    assert data["change"] == dict(total="83.00", price=None, quantity=None, basket="83.00", other="0.00")
    data = _report(rows, date(2025, 2, 1), date(2025, 3, 1))
    assert data["change"] is None and data["previous"]["total"] == "100.00"
    assert data["current"]["total"] is None and data["current"]["coverage"] is None


def test_repeating_prices_do_not_lose_cents():
    rows = [line("2025-01-01", quantity="3", amount="9.365"), line(quantity="7", amount="25.444"),
            line(name="B", amount="12.345"), line(name="C", amount="1.005", has_product=False)]
    data = _report(rows, date(2025, 2, 1), date(2025, 3, 1))
    effects = data["change"]
    delta = Decimal(data["current"]["total"]) - Decimal(data["previous"]["total"])
    assert delta == Decimal(effects["total"]) == sum(Decimal(effects[k]) for k in ("price", "quantity", "basket", "other"))


def test_published_prices_include_receipt_adjustment_without_bank_fake_product(ledger):
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity, unit,
                                          purchase_date, created_at, cost)
            VALUES ('DIS', 'DIS', '1', 'pcs', '2025-01-01', '2025-01-01', 50.49),
                   ('Maxi', 'Kafa 250 g', '2', 'pcs', '2025-02-01', '2025-02-01', 110.03)
        """)
        db.execute("""
            INSERT INTO stg.card_entries(input_id, original_amount, original_currency, rate_date, rsd_rate)
            VALUES (1, 50.49, 'RSD', '2025-01-01', 1)
        """)
        db.execute("""
            INSERT INTO stg.receipts(merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES ('Lidl', '2025-01-01T00:30:00+01:00', '95.63', '2025-01-01', '2025-01-01')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Kafa/KG', '0.5', 'kg', '300', '100.01')
        """)
        rebuild(db)
    data = prices(ledger, date(2025, 2, 1))
    product, = data["products"]
    assert product["name"] == "KAFA" and product["unit"] == "kg"
    assert [p["price"] for p in product["history"]] == ["200.02", "220.06"]
    assert data["previous"]["total"] == "146.12" and data["current"]["total"] == "110.03"
    assert data["change"] == dict(total="-36.09", price="10.02", quantity="0.00", basket="0.00", other="-46.11")
    assert not data["pending"]


def test_edited_card_requires_a_published_product_name(ledger):
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity, unit,
                                          purchase_date, created_at, cost)
            VALUES ('DIS', 'DIS', '1', 'pcs', '2025-01-01', '2025-01-01', 65.79)
        """)
        db.execute("""
            INSERT INTO stg.card_entries(input_id, original_amount, original_currency, rate_date, rsd_rate)
            VALUES (1, 65.79, 'RSD', '2025-01-01', 1)
        """)
        rebuild(db)
        db.execute("""
            INSERT INTO stg.purchase_edits(request_id, member, request_hash, input_id, version, purchase_date, items)
            VALUES (gen_random_uuid(), 'Аня', '0', 1, 1, '2025-01-01', '{"1": {"name": "Sok 500 ml"}}')
        """)
    before = prices(ledger, date(2025, 1, 1))
    assert before["pending"] and not before["products"]
    with psycopg.connect(ledger.database_url) as db:
        rebuild(db)
        db.execute("UPDATE stg.purchase_edits SET processed_at = now()")
    after = prices(ledger, date(2025, 1, 1))
    assert not after["pending"]
    product, = after["products"]
    assert product["name"] == "SOK" and product["history"][0]["price"] == "131.58"


def test_api_access_validation_and_empty_ledger(ledger, verifier):
    client = TestClient(make_app(ledger, verifier, KEYS))
    path = "/v1/prices?month=2025-02"
    assert client.get(path).status_code == 401
    assert client.get(path + "-02", headers=auth()).status_code == 400
    response = client.get(path, headers=auth())
    assert response.status_code == 200 and response.headers["Cache-Control"] == "no-store"
    assert response.json() == prices(ledger, date(2025, 2, 1))
    assert response.json()["products"] == [] and response.json()["change"] is None
