from concurrent.futures import ThreadPoolExecutor
import os
from threading import Barrier
from uuid import uuid4

import pytest
from fastapi.testclient import TestClient
import psycopg

from receipt_bot.api import make_app
from receipt_bot.family import FamilyLedger
from receipt_bot.verification import ReceiptVerificationClient, VerificationParser, VerificationError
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
            # ReceiptRepository accepts URL DSNs only.
            from urllib.parse import urlsplit
            parts = urlsplit(dsn)
            store = FamilyLedger(parts._replace(path="/" + name).geturl())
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


def test_manual_and_legacy(ledger, verifier, monkeypatch):
    client = TestClient(make_app(ledger, verifier, KEYS))
    ledger.add_bronze_input("old", "Shop", "Milk", "l", None)
    body = {"request_id": str(uuid4()), "text": "Lidl | Mleko | l | 2", "amount": "220.10"}
    for duplicate in [False, True]:
        result = client.post("/v1/manual", json=body, headers=auth()).json()
        assert result["duplicate"] is duplicate
    data = client.get("/v1/history?month=" + result["month"], headers=auth("Саша")).json()
    assert data["total"] == "220.10"
    assert data["categories"]["dairy"] == "220.10"
    assert len(data["entries"]) == 2
    def failed(url):
        raise VerificationError("bad receipt")
    monkeypatch.setattr(verifier, "fetch", failed)
    assert client.post("/v1/scan", json={"url": URL}, headers=auth()).status_code == 422
    assert ledger.find(URL) is None


def test_old_backup_and_phone_share_the_same_receipt(ledger, verifier, tmp_path, monkeypatch):
    from receipt_bot.slipapp import SlipAppBackupReader, sha256_file
    from tests.test_slipapp import make_backup

    backup = tmp_path / "old.db"
    make_backup(backup)
    batch, _ = ledger.register_bronze_slipapp_import(backup, sha256_file(backup), backup.name)
    ids, _ = ledger.store_bronze_slipapp_records(batch, SlipAppBackupReader().read(backup))
    ledger.prepare()
    monkeypatch.setattr(verifier, "fetch", lambda url: pytest.fail("duplicate should not require network"))
    client = TestClient(make_app(ledger, verifier, KEYS))
    response = client.post("/v1/scan", json={"url": URL}, headers=auth())
    assert response.json() == {"id": ids[0], "month": "2026-10", "duplicate": True}
    data = client.get("/v1/history?month=2026-10", headers=auth("Саша")).json()
    entry, = data["entries"]
    assert entry["member"] is None
    assert entry["items"][0]["name"] == "Млеко/KOM/12345"


@pytest.fixture
def deployed(ledger):
    # Reproduce the deployed bot's staging schema in the disposable database.
    with ledger._connection() as db:
        db.execute("ALTER SCHEMA bronze RENAME TO stg")
        db.execute("CREATE SCHEMA star")
        db.execute("CREATE TABLE star.d_slipapp_reciept (id bigint, shop_name text)")
        db.execute("""
            CREATE TABLE star.f_purchase (
                id bigint, source_type text, receipt_id bigint, shop_name text, name_normalized text,
                unit text, category_wide text, category_narrow text, line_total int, unit_price int
            )
        """)
        db.execute("""
            ALTER TABLE stg.input_entries
              DROP COLUMN source_text, DROP COLUMN source_chat_id, DROP COLUMN source_message_id,
              ADD COLUMN cost numeric, ADD COLUMN unit_price numeric,
              ADD COLUMN purchase_date date, ADD COLUMN currency text NOT NULL DEFAULT 'RSD'
        """)
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity,
                unit, purchase_date, created_at, cost, unit_price)
            VALUES ('Shop', 'Milk', '1', 'l', '2023-04-30', '2023-05-01T00:01:00+02:00', 150, 150)
        """)
        from pathlib import Path
        migration = Path("deploy/family/cards.sql").read_text()
        db.execute(migration.split("BEGIN;", 1)[1].split("GRANT SELECT, INSERT", 1)[0])
    store = FamilyLedger(ledger.database_url, schema="stg")
    store.prepare()
    return store


def test_deployed_stg_schema_is_shared_with_bot(deployed, verifier, monkeypatch):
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
        db.execute("INSERT INTO star.d_slipapp_reciept VALUES (1, 'SPORT')")
        db.execute("""
            INSERT INTO star.f_purchase VALUES
                (1, 'slipapp', 1, 'SPORT', 'Мяч', 'pcs', 'SPORTS', 'FITNESS EQUIPMENT', 2799, 2799),
                (1, 'tg', NULL, 'SHOP', 'Молоко', 'l', 'FOOD', 'DAIRY', 150, 150),
                (2, 'tg', NULL, 'SHOP', 'Чай', 'pcs', 'BEVERAGES', 'COFFEE AND TEA', 230, 230)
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
        db.execute("UPDATE stg.slipapp_items SET line_total = '0.00'")
        db.execute("DELETE FROM star.f_purchase WHERE source_type = 'slipapp'")
    assert not client.get("/v1/history?month=2023-04", headers=auth()).json()["pending"]
    body = {"request_id": str(uuid4()), "text": "Shop | Mleko | l | 2", "amount": "220.10"}
    response = client.post("/v1/manual", json=body, headers=auth()).json()
    with store._connection() as db:
        assert db.execute("SELECT to_regnamespace('bronze') AS schema").fetchone()["schema"] is None
        row = db.execute("""
            SELECT cost = 220.10 AND unit_price = 110.05 AND purchase_date = current_date AS ok
            FROM stg.input_entries WHERE id = %s
        """, (response["id"],)).fetchone()
        assert row["ok"]


def test_refresh_retries_only_unfinished_entries(ledger):
    import asyncio
    from deploy.family.family_refresh import pending_batch, refresh_once

    dsn = ledger.database_url
    with ledger._connection() as db:
        db.execute("CREATE SCHEMA stg")
        db.execute("CREATE TABLE stg.family_entries(receipt_id bigint, input_id bigint, processed_at timestamptz)")
        db.execute("INSERT INTO stg.family_entries(receipt_id) VALUES (1)")

    class Queue:
        error = "Sheets unavailable"
        requests = 0

        def request(self, callback):
            self.requests += 1
            if self.requests == 2:
                with psycopg.connect(dsn) as db:
                    db.execute("INSERT INTO stg.family_entries(input_id) VALUES (1)")
            asyncio.create_task(callback(self.error))

    queue = Queue()
    with pytest.raises(RuntimeError):
        asyncio.run(refresh_once(dsn, queue))
    assert pending_batch(dsn) == [(1, None)]
    queue.error = None
    asyncio.run(refresh_once(dsn, queue))
    assert pending_batch(dsn) == [(None, 1)]
    asyncio.run(refresh_once(dsn, queue))
    asyncio.run(refresh_once(dsn, queue))
    assert not pending_batch(dsn) and queue.requests == 3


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
    monkeypatch.setattr("receipt_bot.bank.daily_rates", lambda d: (date(2023, 4, 25),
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
