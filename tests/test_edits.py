"""Exercise corrections with real transactions and the same snapshots Sheets reads."""
from concurrent.futures import ThreadPoolExecutor
from datetime import date
from decimal import Decimal
from uuid import uuid4

from fastapi.testclient import TestClient
import pytest

from receipts.api import make_app
from receipts.category import UnclassifiedCategoryClassifier
from receipts.database import initialize
from receipts.sheets_sync import read_star_tables
from receipts.worker import refresh
from tests.test_delete_purchase import DELETE, scan
from tests.test_family import KEYS, URL, auth, ledger, verifier

EDIT = "/v1/purchases/edit"


@pytest.fixture
def client(ledger, verifier):
    return TestClient(make_app(ledger, verifier, KEYS))


def history(client, month="2023-04"):
    return client.get("/v1/history?month=" + month, headers=auth("Саша")).json()


def change(row, **fields):
    return dict(request_id=str(uuid4()), manual=row["manual"], id=row["id"], version=row["version"], **fields)


def post(client, body):
    result = client.post(EDIT, json=body, headers=auth())
    assert result.status_code == 200, result.text
    return result.json()


def test_fiscal_edit_preserves_original_and_adjustment_and_rebuilds_sheets(client, ledger):
    receipt = scan(ledger)
    dsn = ledger.database_url
    classifier = UnclassifiedCategoryClassifier()
    assert refresh(dsn, classifier)
    before = history(client)
    row, = before["entries"]
    line, = row["items"]
    assert row["version"] == 0 and line["quantity_value"] == 1
    body = change(row, date="2023-05-01", shop="Спорт",
                  items=[dict(id=line["id"], amount="2801.35", name="Мяч", category="SPORTS/FITNESS EQUIPMENT")])
    assert post(client, body) == dict(id=receipt, manual=False, month="2023-05", version=1, duplicate=False)
    assert post(client, body)["duplicate"]
    assert history(client)["entries"] == []
    edited = history(client, "2023-05")
    assert edited["revision"] != before["revision"] and edited["pending"]
    assert edited["total"] == "5620.35" and edited["categories"]["adjustment"] == "2819.00"
    assert edited["shops"] == {"Спорт": "5620.35"}
    current, = edited["entries"]
    assert current["amount_source"] == "5618.00" and current["shop_source"] == "Test Market"
    assert current["purchased"] == "2023-05-01T13:15:12"
    assert current["purchased_source"] == row["purchased"]
    item, = current["items"]
    assert item["name"] == "Мяч" and item["name_source"] == line["name_source"]
    assert item["price"] == "2801.35" and item["amount_source"] == "2799.00"
    assert item["category_narrow"] == "Спортинвентарь"
    assert client.post("/v1/scan", json={"url": URL}, headers=auth()).json()["month"] == "2023-05"
    assert post(client, change(current, amount="2900.10"))["version"] == 2
    assert post(client, body)["version"] == 1
    assert refresh(dsn, classifier) and not refresh(dsn, classifier)
    published = history(client, "2023-05")
    assert not published["pending"] and published["total"] == "2900.10"
    assert published["categories"]["adjustment"] == "98.75"
    fact, sale = read_star_tables(dsn, ["f_purchase", "d_receipt"])
    f, r = (dict(zip(table.columns, table.rows[0])) for table in (fact, sale))
    assert f["name_normalized"] == "МЯЧ" and f["line_total"] == Decimal("2801.35")
    assert f["category_source"] == "manual" and f["category_narrow"] == "FITNESS EQUIPMENT"
    assert r["shop_name"] == "СПОРТ" and r["total"] == Decimal("2900.10")
    assert f["purchase_date"] == r["receipt_date"] == date(2023, 5, 1)
    with ledger._connection() as db:
        original = db.execute("SELECT * FROM receipts").fetchone()
        assert original["gross_total"] == "5618.00" and original["merchant_name_source"] == "Test Market"
        assert db.execute("SELECT line_total FROM receipt_items").fetchone()["line_total"] == "2799.00"


def test_chat_edit_remembers_categories_and_updates_prices(client, ledger):
    draft = dict(request_id=str(uuid4()), merchant="Store", purchased="2023-04-02", amount="120.10",
                 items=[dict(name="[123] Mleko /KOM", amount="100.10", quantity=2), dict(name="Tea", amount=20)])
    assert client.post("/v1/chat/purchases", json=draft, headers=auth()).status_code == 200
    row, = history(client)["entries"]
    assert row["request_id"] == draft["request_id"]
    milk, tea = row["items"]
    post(client, change(row, items=[
        dict(id=milk["id"], category="FOOD/DAIRY", name="Молоко", amount="111.01"),
        dict(id=tea["id"], category="BEVERAGES/COFFEE AND TEA", amount="25.50"),
    ]))
    result = history(client)
    assert result["total"] == "136.51" and result["categories"]["dairy"] == "111.01"
    assert result["entries"][0]["items"][0]["price"] == "55.51"
    for name in ("Mleko", "Молоко"):
        request = dict(request_id=str(uuid4()), text=f"Shop | {name} | l | 2",
                       amount="190.60", purchased="2023-04-03")
        assert client.post("/v1/manual", headers=auth(), json=request).status_code == 200

    class NoPaidCalls:
        def classify(self, *args):
            pytest.fail(f"Explicit category ignored for {args}")

    assert refresh(ledger.database_url, NoPaidCalls())
    result = history(client)
    assert result["categories"]["dairy"] == "492.21" and not result["pending"]
    manual = next(r for r in result["entries"] if r["manual"] and r["items"][0]["name_source"] == "Mleko")
    post(client, change(manual, amount="121.25",
                        items=[dict(id=manual["id"], category="FOOD/DESSERTS")]))
    assert refresh(ledger.database_url, NoPaidCalls())
    result = history(client)
    updated = next(r for r in result["entries"] if r["manual"] and r["id"] == manual["id"])
    assert updated["items"][0]["category_id"] == "FOOD/DESSERTS" and updated["items"][0]["price"] == "60.63"
    assert updated["amount_source"] == "190.60" and updated["amount"] == "121.25"
    with ledger._connection() as db:
        assert db.execute("""
            SELECT category_narrow FROM star.f_purchase WHERE source_type = 'receipt' AND id = %s
        """, (milk["id"],)).fetchone()["category_narrow"] == "DAIRY"


def test_bank_edits_do_not_break_matching_or_reimport(client, ledger):
    payment = dict(request_id=str(uuid4()), purchased="2023-04-26", merchant="Test Market",
                   amount="5618.00", currency="RSD")

    def upload(item):
        return client.post("/v1/statement", headers=auth(), json={"purchases": [item]}).json()

    assert upload(payment)["added"] == 1
    row, = history(client)["entries"]
    post(client, change(row, date="2023-03-25", shop="Другой магазин", items=[
        dict(id=row["id"], amount="520.10", name="Кофе", category="BEVERAGES/COFFEE AND TEA")]))
    bank, = history(client, "2023-03")["entries"]
    assert bank["amount"] == "520.10" and bank["original_amount"] == "5618.00"
    assert upload(dict(payment, request_id=str(uuid4()), source="push"))["duplicates"] == 1
    receipt = scan(ledger)
    assert history(client, "2023-03")["entries"] == []
    fiscal, = history(client)["entries"]
    assert fiscal["linked_card"]
    assert client.post(EDIT, json=change(bank, amount=15), headers=auth()).status_code == 409
    post(client, change(fiscal, amount="6000.10"))
    assert history(client)["total"] == "6000.10"
    assert ledger.delete_purchase(manual=False, purchase_id=receipt, version=1)
    assert history(client, "2023-03")["total"] == "520.10"
    assert refresh(ledger.database_url, UnclassifiedCategoryClassifier())
    with ledger._connection() as db:
        assert db.execute("SELECT line_total FROM star.f_purchase").fetchone()["line_total"] == Decimal("520.10")


def test_edit_validation_conflicts_and_versioned_delete(client, ledger):
    scan(ledger)
    row, = history(client)["entries"]
    item_id = row["items"][0]["id"]
    valid = change(row, shop="А")
    assert client.post(EDIT, json=valid).status_code == 401
    for invalid in (change(row), dict(valid, version=True), dict(valid, manual=0), dict(valid, shop="  "),
                    change(row, date="1999-12-31"), change(row, amount="1.001"), change(row, amount=0),
                    change(row, items=[dict(id=item_id, category="FOOD/WATER")]),
                    change(row, items=[dict(id=item_id, amount=10)] * 2),
                    change(row, items=[dict(id=item_id, category="FOOD/DAIRY"), dict(id=9999, amount=12)])):
        assert client.post(EDIT, headers=auth(), json=invalid).status_code == 422
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM meta.category_overrides").fetchone()
    assert client.post(EDIT, headers=auth(), json=dict(valid, id=9999)).status_code == 404
    edits = [valid, change(row, shop="Б")]
    with ThreadPoolExecutor(max_workers=2) as pool:
        responses = list(pool.map(lambda edit: client.post(EDIT, headers=auth(), json=edit), edits))
    assert sorted(resp.status_code for resp in responses) == [200, 409]
    winner = next(edit for edit, resp in zip(edits, responses) if resp.status_code == 200)
    assert post(client, winner)["duplicate"]
    assert client.post(EDIT, json=dict(winner, shop="В"), headers=auth()).status_code == 409
    key = dict(id=row["id"], manual=False, version=0)
    assert client.post(DELETE, json=key, headers=auth()).status_code == 409
    assert client.post(DELETE, json=dict(key, version=1), headers=auth()).json()["deleted"]
    assert not client.post(DELETE, json=dict(key, version=1), headers=auth()).json()["deleted"]
    assert history(client)["entries"] == []
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM purchase_edits").fetchone()


def test_edit_during_export_stays_queued_and_survives_init(client, ledger, monkeypatch):
    scan(ledger)
    dsn = ledger.database_url
    classifier = UnclassifiedCategoryClassifier()
    assert refresh(dsn, classifier)
    row, = history(client)["entries"]
    post(client, change(row, amount="100.05"))
    initialize(dsn)

    def export(*args):
        updated, = history(client)["entries"]
        post(client, change(updated, amount="100.06"))

    monkeypatch.setattr("receipts.worker.sync_star_to_sheets", export)
    assert refresh(dsn, classifier, object())
    assert history(client)["pending"]
    assert refresh(dsn, classifier) and not refresh(dsn, classifier)
    assert not history(client)["pending"]
    with ledger._connection() as db:
        assert db.execute("SELECT total FROM star.d_receipt").fetchone()["total"] == Decimal("100.06")
