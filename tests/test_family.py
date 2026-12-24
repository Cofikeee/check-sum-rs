from concurrent.futures import ThreadPoolExecutor
import os
from threading import Barrier
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
import psycopg

from receipts.category import CategoryResult, UnclassifiedCategoryClassifier
from receipts.database import initialize
from receipts.worker import refresh
from receipts.api import make_app
from receipts.family import FamilyLedger
from receipts.verification import ReceiptVerificationClient, VerificationParser, VerificationError
from tests.test_verification import HTML

KEYS = {"Аня": "a" * 64, "Саша": "b" * 64}
URL = "https://suf.purs.gov.rs/v/?vl=test"


def auth(name="Аня"):
    return {"Authorization": "Bearer " + KEYS[name]}


@pytest.fixture
def ledger():
    dsn = os.getenv("FAMILY_TEST_DATABASE_URL")
    if not dsn:
        pytest.skip("Set FAMILY_TEST_DATABASE_URL to run disposable PostgreSQL tests")
    name = "family_test_" + uuid4().hex
    with psycopg.connect(dsn, autocommit=True) as admin:
        admin.execute(f"CREATE DATABASE {name}")
        try:
            from urllib.parse import urlsplit
            parts = urlsplit(dsn)
            store = FamilyLedger(parts._replace(path="/" + name).geturl())
            initialize(store.database_url)
            store.prepare()
            yield store
        finally:
            admin.execute(f"DROP DATABASE {name}")


@pytest.fixture
def verifier():
    return ReceiptVerificationClient(("suf.purs.gov.rs",))


def test_access_and_qr_restrictions(verifier):
    client = TestClient(make_app(None, verifier, KEYS))
    assert client.get("/v1/history?month=2023-04").status_code == 401
    assert client.post("/v1/scan", json={"url": URL}, headers={"Authorization": "Bearer wrong"}).status_code == 401
    for url in ["{}", "https://example.org", "https://suf.purs.gov.rs:8080", "http://suf.purs.gov.rs"]:
        assert client.post("/v1/scan", json={"url": url}, headers=auth()).status_code == 400
    with pytest.raises(RuntimeError):
        make_app(None, verifier, {})
    with pytest.raises(RuntimeError):
        make_app(None, verifier, {"one": "a"*64, "two": "a"*64})


def test_shared_receipt(ledger, verifier, monkeypatch):
    client = TestClient(make_app(ledger, verifier, KEYS))
    gate = Barrier(2, timeout=10)

    def fetch(url):
        gate.wait()
        return VerificationParser().from_html(HTML, url, "text/html", 200), None

    monkeypatch.setattr(verifier, "fetch", fetch)
    def scan(name):
        return client.post("/v1/scan", json={"url": URL}, headers=auth(name)).json()
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(scan, KEYS))
    assert sorted(r["duplicate"] for r in results) == [False, True]
    assert scan("Аня")["duplicate"]
    monkeypatch.setattr(verifier, "fetch", lambda u: (VerificationParser().from_html(HTML, u, "text/html", 200), None))
    assert client.post("/v1/scan", json={"url": URL+"2"}, headers=auth()).json()["duplicate"]
    result = client.get("/v1/history?month=2023-04", headers=auth("Саша")).json()
    assert result["total"] == "5618.00"
    entry, = result["entries"]
    assert entry["member"] in KEYS
    assert entry["items"][0]["price"] == "2799.00"
    assert entry["number"] == "H453PTCR-T84XL200-618"


def test_manual_retry_and_failed_scan(ledger, verifier, monkeypatch):
    client = TestClient(make_app(ledger, verifier, KEYS))
    body = {"request_id": str(uuid4()), "text": "Lidl | Mleko | l | 2", "amount": "220.10"}
    for duplicate in [False, True]:
        result = client.post("/v1/manual", json=body, headers=auth()).json()
        assert result["duplicate"] is duplicate
    data = client.get("/v1/history?month=" + result["month"], headers=auth("Саша")).json()
    assert data["total"] == "220.10"
    assert data["pending"]
    assert len(data["entries"]) == 1
    def failed(url):
        raise VerificationError("bad receipt")
    monkeypatch.setattr(verifier, "fetch", failed)
    assert client.post("/v1/scan", json={"url": URL}, headers=auth()).status_code == 422
    assert ledger.find(URL) is None


@pytest.fixture
def deployed(ledger):
    with ledger._connection() as db:
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity,
                unit, purchase_date, created_at, cost, unit_price)
            VALUES ('Shop', 'Milk', '1', 'l', '2023-04-30', '2023-05-01T00:01:00+02:00', 150, 150)
        """)
    return ledger


def test_published_history(deployed, verifier, monkeypatch):
    store = deployed
    client = TestClient(make_app(store, verifier, KEYS))
    monkeypatch.setattr(verifier, "fetch", lambda url: (
        VerificationParser().from_html(HTML, url, "text/html", 200), None
    ))
    for duplicate in (False, True):
        assert client.post("/v1/scan", json={"url": URL}, headers=auth()).json()["duplicate"] is duplicate
    history = client.get("/v1/history?month=2023-04", headers=auth("Саша")).json()
    assert history["total"] == "5768.00"
    assert client.get("/v1/backup").status_code == 401
    assert client.get("/v1/suggestions").status_code == 401
    assert client.post("/v1/statement", json={"purchases": []}).status_code == 401
    assert history["pending"] and all(row["pending"] for row in history["entries"])
    with store._connection() as db:
        db.execute("INSERT INTO star.d_receipt (id, shop_name) VALUES (1, 'SPORT')")
        db.execute("""
            INSERT INTO star.f_purchase (id, source_type, receipt_id, shop_name, name_normalized,
                unit, category_wide, category_narrow, line_total, unit_price) VALUES
                (1, 'receipt', 1, 'SPORT', 'Мяч', 'pcs', 'SPORTS', 'FITNESS EQUIPMENT', 2799, 2799),
                (1, 'manual', NULL, 'SHOP', 'Молоко', 'l', 'FOOD', 'DAIRY', 150, 150),
                (2, 'manual', NULL, 'SHOP', 'Чай', 'pcs', 'BEVERAGES', 'COFFEE AND TEA', 230, 230)
        """)
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity,
                unit, purchase_date, created_at, cost, unit_price, currency)
            VALUES ('Shop', 'Tea', '1', 'pcs', '2023-04-30', '2023-04-30T13:01:00+02:00', 2, 2, 'EUR')
        """)
    processed = client.get("/v1/history?month=2023-04", headers=auth()).json()
    assert not processed["pending"]
    assert processed["total"] == "5998.00"
    assert processed["categories"]["dairy"] == "150"
    assert processed["categories"]["beverages"] == "230"
    receipt = next(r for r in processed["entries"] if not r["manual"])
    assert receipt["shop"] == "SPORT" and receipt["shop_source"] != receipt["shop"]
    item, = receipt["items"]
    assert item["name"] == "Мяч" and item["name_source"].startswith("LOPTA")
    assert item["category_wide"] == "Спорт" and item["category_narrow"] == "Спортинвентарь"
    with store._connection() as db:
        db.execute("UPDATE stg.receipt_items SET line_total = '0.00'")
        db.execute("DELETE FROM star.f_purchase WHERE source_type = 'receipt'")
    assert not client.get("/v1/history?month=2023-04", headers=auth()).json()["pending"]
    body = {"request_id": str(uuid4()), "text": "Shop | Mleko | l | 2", "amount": "220.10"}
    response = client.post("/v1/manual", json=body, headers=auth()).json()
    with store._connection() as db:
        row = db.execute("""
            SELECT cost = 220.10 AND unit_price = 110.05 AND purchase_date = current_date AS ok
            FROM stg.input_entries WHERE id = %s
        """, (response["id"],)).fetchone()
        assert row["ok"]


def test_refresh_retries_only_unfinished_entries(ledger, verifier, monkeypatch):
    client = TestClient(make_app(ledger, verifier, KEYS))
    body = {"request_id": str(uuid4()), "text": "Lidl | Mleko | l | 2", "amount": "220.10"}
    month = client.post("/v1/manual", json=body, headers=auth()).json()["month"]
    calls = []

    class Classifier:
        def classify(self, name, shop):
            calls.append(name)
            return CategoryResult("FOOD", "DAIRY", 1.0, "openai")

    def failed(dsn, config):
        raise RuntimeError("offline")

    def succeeded(dsn, config):
        with ledger._connection() as db:
            assert db.execute("SELECT revision FROM sync_state").fetchone() == revision
        new = dict(body, request_id=str(uuid4()))
        assert client.post("/v1/manual", json=new, headers=auth()).status_code == 200

    monkeypatch.setattr("receipts.worker.sync_star_to_sheets", failed)
    assert refresh(ledger.database_url, Classifier(), object())
    assert not refresh(ledger.database_url, Classifier(), object())
    with ledger._connection() as db:
        original_id = db.execute("SELECT id FROM star.d_product").fetchone()["id"]
        assert db.execute("SELECT processed_at FROM family_entries").fetchone()["processed_at"] is not None
        revision = db.execute("SELECT revision FROM sync_state").fetchone()
        db.execute("UPDATE meta.worker_retry SET retry_at=now() WHERE job='sheets'")
    monkeypatch.setattr("receipts.worker.sync_star_to_sheets", succeeded)
    assert refresh(ledger.database_url, Classifier(), object())
    assert refresh(ledger.database_url, Classifier())
    assert not refresh(ledger.database_url, Classifier())
    assert calls == ["MLEKO"]
    with ledger._connection() as db:
        assert db.execute("SELECT id FROM star.d_product").fetchone()["id"] == original_id
    data = client.get("/v1/history?month=" + month, headers=auth()).json()
    assert not data["pending"]
    assert data["categories"]["dairy"] == "440.20"


def test_bank_receipt_wins_in_both_orders_and_repeat_import_is_safe(deployed, verifier, monkeypatch):
    from decimal import Decimal
    from datetime import date
    client = TestClient(make_app(deployed, verifier, KEYS))
    payment = dict(request_id=str(uuid4()), purchased="2023-04-26", merchant="Lidl 123",
                   amount="5618.00", currency="RSD")

    def upload(item):
        response = client.post("/v1/statement", headers=auth(), json={"purchases": [item]})
        assert response.status_code == 200, response.text
        return response.json()

    def history():
        return client.get("/v1/history?month=2023-04", headers=auth()).json()

    assert upload(payment)["added"] == 1
    assert upload(payment)["duplicates"] == 1
    push = dict(payment, request_id=str(uuid4()), source="push")
    assert upload(push)["duplicates"] == 1
    assert upload(push)["duplicates"] == 1
    assert Decimal(history()["total"]) == Decimal("5768")
    parsed = VerificationParser().from_html(HTML, URL, "text/html", 200)
    parsed.merchant_name_source = "Lidl"
    parsed.payment_method = "card"
    parsed.qr_url = URL
    deployed.scan(parsed, "Аня")
    assert Decimal(history()["total"]) == Decimal("5768")
    assert not any(r.get("bank") for r in history()["entries"])
    # Two identical card transactions can only consume one receipt.
    assert upload(dict(payment, request_id=str(uuid4())))["added"] == 1
    assert Decimal(history()["total"]) == Decimal("11386")
    parsed.qr_url = URL + "2"
    parsed.fiscal_receipt_number = "OTHER"
    parsed.gross_total = Decimal("340")
    deployed.scan(parsed, "Аня")
    assert upload(dict(payment, request_id=str(uuid4()), amount="340"))["matched"] == 1
    parsed.qr_url = URL + "3"
    parsed.fiscal_receipt_number = "CASH"
    parsed.payment_method = "cash"
    parsed.gross_total = Decimal("100")
    deployed.scan(parsed, "Аня")
    assert upload(dict(payment, request_id=str(uuid4()), amount="100"))["added"] == 1
    monkeypatch.setattr("receipts.bank.daily_rates", lambda d: (date(2023, 4, 25),
                        {"KZT": Decimal("0.2"), "RSD": Decimal("0.8")}))
    kzt = dict(payment, request_id=str(uuid4()), amount="503.99", currency="KZT")
    assert upload(kzt)["added"] == 1
    bank = next(r for r in history()["entries"] if r.get("original_currency") == "KZT")
    assert Decimal(bank["amount"]) == Decimal("126.00") and bank["rate_date"] == "2023-04-25"
    assert upload(kzt)["duplicates"] == 1
    new_push = dict(push, request_id=str(uuid4()), amount="750", merchant="Market 123 Beograd")
    assert upload(new_push)["added"] == 1
    assert upload(dict(new_push, source="pdf", request_id=str(uuid4()),
                       merchant="MARKET 123 BEOGRAD"))["duplicates"] == 1
    before = history()["total"]
    invalid = [dict(payment, request_id=str(uuid4())), dict(kzt, request_id=str(uuid4()), currency="XXX")]
    assert client.post("/v1/statement", headers=auth(), json={"purchases": invalid}).status_code == 503
    assert history()["total"] == before
    assert refresh(deployed.database_url, UnclassifiedCategoryClassifier())
    with deployed._connection() as db:
        assert db.execute("""
            SELECT count(*) AS n FROM star.f_purchase p JOIN stg.card_matches m ON p.id = m.input_id
            WHERE p.source_type = 'manual'
        """).fetchone()["n"] == 0


def test_scan_without_invoice_number_and_retry_after_classifier_failure(ledger):
    parsed = VerificationParser().from_html(HTML, URL, "text/html", 200)
    parsed.fiscal_receipt_number = None
    parsed.qr_url = URL
    assert not ledger.scan(parsed, "Аня")["duplicate"]
    assert ledger.scan(parsed, "Саша")["duplicate"]

    class Unavailable:
        def classify(self, name, shop):
            raise RuntimeError("offline")

    assert refresh(ledger.database_url, Unavailable())
    assert not refresh(ledger.database_url, Unavailable())
    with ledger._connection() as db:
        assert db.execute("SELECT category_source FROM star.f_purchase").fetchone()["category_source"] == "unclassified"
        assert not db.execute("SELECT 1 FROM family_entries WHERE processed_at IS NULL").fetchone()
        db.execute("UPDATE meta.worker_retry SET retry_at=now() WHERE job='categories'")
        db.execute("""
            INSERT INTO meta.category_overrides VALUES ('LOPTA UCL','SPORTS','FITNESS EQUIPMENT',now())
        """)
    assert refresh(ledger.database_url, Unavailable())
    with ledger._connection() as db:
        row = db.execute("SELECT name_normalized, category_source FROM star.f_purchase").fetchone()
        assert row == {"name_normalized": "LOPTA UCL", "category_source": "manual"}


def test_chat_receipt_keeps_positions_and_avoids_duplicates(ledger):
    from datetime import date
    from receipts.chat_purchase import ChatPurchase

    draft = ChatPurchase(request_id=uuid4(), merchant="Test Market", purchased="2023-04-26",
                         number="H453PTCR-T84XL200-618", amount="270.10",
                         items=[dict(name="Mleko", quantity=2, amount="220.10"),
                                dict(name="Hleb", amount=50)])

    def save(_):
        return ledger.save_receipt(draft.receipt(), "Аня", draft.request_id)

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(r["duplicate"] for r in pool.map(save, range(2))) == [False, True]
    qr = draft.receipt()
    qr.qr_url = URL
    assert ledger.scan(qr, "Саша")["duplicate"]
    assert refresh(ledger.database_url, UnclassifiedCategoryClassifier())
    history = ledger.history(date(2023, 4, 1))
    assert history["total"] == "270.10" and not history["pending"]
    row, = history["entries"]
    assert row["member"] == "Аня"
    assert [i["name"] for i in row["items"]] == ["MLEKO", "HLEB"]
    assert row["items"][0]["price"] == "110.05"


def test_chat_duplicate_without_fiscal_number(ledger):
    from receipts.chat_purchase import ChatPurchase

    def save(**changes):
        data = dict(merchant="Test Market", purchased="2023-04-26", clock="13:32:17",
                    amount="120", items=[dict(name="Milk", amount=70), dict(name="Tea", amount=50)])
        draft = ChatPurchase(request_id=uuid4(), **(data | changes))
        return ledger.save_receipt(draft.receipt(), "Аня", draft.request_id)

    number = "H453PTCR-T84XL200-618"
    original = save(number=number)
    repeat = save(merchant="TEST-MARKET", items=[dict(name="Чай", amount=50), dict(name="Молоко", amount=70)])
    assert repeat["duplicate"] and original["id"] == repeat["id"]
    assert not save(number="H453PTCR-T84XL200-619")["duplicate"]
    assert not save(clock="13:32:18")["duplicate"]
    assert not save(purchased="2023-04-24")["duplicate"]
    assert not save(merchant="Other")["duplicate"]
    assert not save(items=[dict(name="Chocolate", amount=120)])["duplicate"]
    for _ in range(2):
        assert not save(clock=None)["duplicate"]
        assert not save(merchant="Без магазина")["duplicate"]


def test_chat_text_validation_retry_and_shared_history(ledger, verifier):
    client = TestClient(make_app(ledger, verifier, KEYS))
    path = "/v1/chat/purchases"
    draft = dict(request_id=str(uuid4()), merchant="Кафе", purchased="2023-04-26", amount="120",
                 items=[dict(name="Кофе", amount="120")])
    assert client.post(path, json=draft).status_code == 401
    assert client.post(path, json=dict(draft, amount=121), headers=auth()).status_code == 422
    for duplicate in (False, True):
        result = client.post(path, json=draft, headers=auth())
        assert result.status_code == 200 and result.json()["duplicate"] is duplicate
    history = client.get("/v1/history?month=2023-04", headers=auth("Саша")).json()
    assert history["total"] == "120"
    assert len(history["entries"]) == 1


def test_chat_usage_and_confirmation(ledger, verifier, monkeypatch):
    import json
    import httpx
    from datetime import datetime
    from decimal import Decimal
    from receipts.chat_purchase import BELGRADE

    monkeypatch.setenv("CHAT_OPENAI_API_KEY", "mock")
    calls = []

    def model(url, **kwargs):
        request = kwargs["json"]
        assert not request["store"]
        calls.append(request)
        content = request["input"][0]["content"]
        if len(calls) == 1:
            assert content[1]["image_url"].startswith("data:image/jpeg;base64,")
            draft = None
        else:
            assert "цена" in content[0]["text"]
            draft = dict(merchant="Market", purchased="2023-04-26", clock=None,
                         number=None, payment=None, currency="RSD", amount="122.00",
                         items=[dict(name="Milk", quantity="2", amount="122.00", unit="pcs",
                                     category="FOOD/DAIRY")])
        return httpx.Response(200, request=httpx.Request("POST", url), json={
            "id": f"resp_{len(calls)}", "model": "gpt-5.4-mini-2026-03-17", "status": "completed",
            "usage": {"input_tokens": 2000, "input_tokens_details": {"cached_tokens": 1000},
                      "output_tokens": 100},
            "output": [{"content": [{"type": "output_text",
                                     "text": json.dumps({"draft": draft, "reply": "Проверим?"})}]}]})

    monkeypatch.setattr(httpx, "post", model)
    client = TestClient(make_app(ledger, verifier, KEYS))
    path = "/v1/chat/message"
    month = datetime.now(BELGRADE).strftime("%Y-%m")
    url = "/v1/usage?month=" + month
    assert client.get(url).status_code == 401
    assert client.get(url, headers=auth()).json()["calls"] == 0
    assert client.post(path, json={"text": "test"}).status_code == 401
    for bad in ({}, {"photo": "invalid"}, {"text": "X" * 3001}):
        assert client.post(path, json=bad, headers=auth()).status_code == 422
    assert calls == []
    first = client.post(path, json={"photo": "/9j/2Q=="}, headers=auth()).json()
    assert first["draft"] is None
    correction = {"context": "цена", "text": "122", "photo_id": first["photo_id"]}
    result = client.post(path, json=correction, headers=auth()).json()
    assert result["draft"]["request_id"] == first["photo_id"]
    assert Decimal(result["usd"]) == Decimal("0.001275")
    assert client.get("/v1/history?month=2023-04", headers=auth()).json()["entries"] == []
    for duplicate in (False, True):
        saved = client.post("/v1/chat/purchases", json=result["draft"], headers=auth()).json()
        assert saved["duplicate"] is duplicate
    assert refresh(ledger.database_url, UnclassifiedCategoryClassifier())
    history = client.get("/v1/history?month=2023-04", headers=auth()).json()
    assert history["categories"]["dairy"] == "122.00"
    repeat = client.post(path, json={"photo": "/9j/2Q=="}, headers=auth("Саша")).json()
    assert repeat["duplicate"] and repeat["draft"] is None and repeat["usd"] is None
    usage = client.get(url, headers=auth("Саша")).json()
    assert usage["input_tokens"] == 4000 and usage["cached_tokens"] == 2000
    assert usage["output_tokens"] == 200 and usage["calls"] == 2
    assert Decimal(usage["usd"]) == Decimal("0.00255")
    assert {g["purpose"] for g in usage["groups"]} == {"photo", "text"}
    assert len(calls) == 2


def test_category_cost_retries_and_month_boundary(ledger, monkeypatch):
    from datetime import date
    from decimal import Decimal
    import httpx
    from receipts.category import OpenAICategoryClassifier
    from receipts.usage import record_usage, summary

    attempts = []
    def complete(url, **kwargs):
        body = {"id": "cat-" + str(len(attempts)), "model": "gpt-4.1-mini",
                "usage": {"input_tokens": 1000, "output_tokens": 30},
                "output_text": '{"category":"FOOD/WATER"}' if not attempts
                else '{"category":"BEVERAGES/WATER"}'}
        attempts.append(body)
        return httpx.Response(200, request=httpx.Request("POST", url), json=body)
    monkeypatch.setattr(httpx, "post", complete)
    dsn = ledger.database_url
    assert OpenAICategoryClassifier("test", dsn=dsn).classify("Voda").wide == "BEVERAGES"
    record_usage(dsn, attempts[0], "category")
    record_usage(dsn, dict(attempts[0], id="unknown", model="custom"), "category")
    with ledger._connection() as db:
        db.execute("UPDATE stg.ai_usage SET recorded_at = '2024-01-31T23:30:00Z'")
    assert summary(dsn, date(2024, 1, 1))["calls"] == 0
    feb = summary(dsn, date(2024, 2, 1))
    assert feb["calls"] == 3 and feb["unpriced"] == 1
    assert Decimal(feb["usd"]) == Decimal("0.000896")
