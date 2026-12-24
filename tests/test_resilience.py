from unittest.mock import patch
from uuid import uuid4

import httpx
import pytest
from fastapi.testclient import TestClient

from receipts.api import make_app
from receipts.category import CategoryResult, OpenAICategoryClassifier
from receipts.verification import VerificationParser
from receipts.worker import refresh
from tests.test_family import KEYS, URL, auth, ledger, verifier
from tests.test_verification import HTML


def test_auth_before_body_and_limits(verifier):
    client = TestClient(make_app(None, verifier, KEYS))
    def unread():
        pytest.fail("Read unauthenticated body")
        yield b""
    assert client.post("/v1/scan", content=unread()).status_code == 401
    assert client.post("/v1/scan", headers=auth(), content=b"x"*64001).status_code == 413
    assert client.post("/v1/scan", headers=auth(), content=iter([b"x"*40000]*2)).status_code == 413
    assert client.post("/v1/statement", headers=auth(), content=b"x"*512001).status_code == 413
    # Large but valid statement reaches the handler. No exchange rate lookup or writes.
    item = dict(request_id=str(uuid4()), merchant="Store", purchased="2023-04-26", amount="75", currency="RSD")
    with patch("receipts.api.import_statement", return_value={"added": 0}) as ingest:
        result = client.post("/v1/statement", headers=auth(), json={"purchases": [item]*500})
        assert result.status_code == 200 and ingest.called


@pytest.mark.parametrize("code, expected", [(408,503), (429,503), (500,503), (503,503), (404,422), (None,503)])
def test_tax_retry(ledger, verifier, monkeypatch, code, expected):
    monkeypatch.setattr("socket.getaddrinfo", lambda *a, **k: [(None,None,None,None,("1.1.1.1",443))])
    def get(self, request):
        if code is None:
            raise httpx.ReadTimeout("offline")
        return httpx.Response(code)
    monkeypatch.setattr(httpx.HTTPTransport, "handle_request", get)
    client = TestClient(make_app(ledger, verifier, KEYS))
    assert client.post("/v1/scan", headers=auth(), json={"url":URL}).status_code == expected
    assert ledger.find(URL) is None


@pytest.mark.parametrize("kind, transaction", [
    ("Training","Sale"),
    ("Предрачун","Продаја"), ("Proforma","Sale"), ("Copy","Sale"),
])
def test_non_sales_are_not_expenses(ledger, verifier, monkeypatch, kind, transaction):
    parsed = VerificationParser().from_html(HTML, URL, "text/html", 200)
    parsed.receipt_type, parsed.transaction_type = kind, transaction
    monkeypatch.setattr(verifier, "fetch", lambda url: (parsed, None))
    client = TestClient(make_app(ledger, verifier, KEYS))
    assert client.post("/v1/scan", headers=auth(), json={"url":URL}).status_code == 422
    assert ledger.find(URL) is None


@pytest.mark.parametrize("method, matched", [
    ("Drugo bezgotovinsko plaćanje",1), ("Друго безготовинско плаћање",1),
    ("Gotovina",0), ("Готовина",0), ("cash",0), ("cashless",1),
])
def test_bank_payment_boundaries(ledger, verifier, method, matched):
    parsed = VerificationParser().from_html(HTML, URL, "text/html", 200)
    parsed.merchant_name_source, parsed.payment_method = "Lidl", method
    ledger.scan(parsed,"A")
    item = dict(request_id=str(uuid4()), merchant="Lidl", purchased="2023-04-26", amount="5618", currency="RSD")
    result = TestClient(make_app(ledger, verifier, KEYS)).post("/v1/statement", headers=auth(),
                                                             json={"purchases":[item]})
    assert result.json()["matched"] == matched


def test_categories_recover_without_another_purchase(ledger, verifier, monkeypatch):
    client = TestClient(make_app(ledger, verifier, KEYS))
    body = dict(request_id=str(uuid4()), text="Lidl | Voda | l | 2", amount="110")
    client.post("/v1/manual", json=body, headers=auth()).raise_for_status()
    with ledger._connection() as db:
        db.execute("""INSERT INTO meta.product_classification VALUES
                      ('LIDL','VODA','OTHER','OTHER','openai_invalid_pair',0,now())""")
    def invalid(url, **kwargs):
        schema = kwargs["json"]["text"]["format"]["schema"]
        assert "FOOD/WATER" not in schema["properties"]["category"]["enum"]
        return httpx.Response(200, request=httpx.Request("POST",url), json={"output_text":'{"category":"FOOD/WATER"}'})
    monkeypatch.setattr(httpx,"post",invalid)
    assert refresh(ledger.database_url, OpenAICategoryClassifier("test"))
    with ledger._connection() as db:
        version = db.execute("SELECT revision FROM sync_state").fetchone()
        db.execute("UPDATE meta.worker_retry SET retry_at=now() WHERE job='categories'")
    assert not refresh(ledger.database_url, OpenAICategoryClassifier("test"))
    with ledger._connection() as db:
        assert version == db.execute("SELECT revision FROM sync_state").fetchone()
        db.execute("UPDATE meta.worker_retry SET retry_at=now() WHERE job='categories'")
    class Recovered:
        def classify(self, name, shop):
            return CategoryResult("BEVERAGES", "WATER", 1.0, "openai")
    assert refresh(ledger.database_url, Recovered())
    with ledger._connection() as db:
        assert db.execute("SELECT category_narrow FROM star.f_purchase").fetchone()["category_narrow"] == "WATER"
        assert not db.execute("SELECT 1 FROM meta.worker_retry").fetchone()


def test_worker_can_publish_but_cannot_change_receipts(ledger):
    import psycopg
    from psycopg.conninfo import make_conninfo
    from receipts.database import initialize
    from receipts.sheets_sync import read_star_tables
    from tests.test_delete_purchase import scan

    initialize(ledger.database_url, worker_password="test-worker")
    dsn = make_conninfo(ledger.database_url, user="family_worker", password="test-worker")
    with psycopg.connect(dsn) as db:
        assert not db.execute("SELECT rolsuper FROM pg_roles WHERE rolname = current_user").fetchone()[0]
        for right in ("DELETE", "UPDATE", "INSERT"):
            assert not db.execute("SELECT has_table_privilege('stg.receipts', %s)", (right,)).fetchone()[0]
        assert not db.execute("SELECT has_function_privilege('stg.delete_purchase(boolean,bigint)', 'EXECUTE')").fetchone()[0]

    class Classifier:
        def classify(self, name, shop):
            return CategoryResult("SPORTS", "FITNESS EQUIPMENT", 1, "openai")

    from receipts.usage import record_usage
    record_usage(dsn, {"id": "worker-test", "model": "test"}, "category")
    receipt_id = scan(ledger)
    assert refresh(dsn, Classifier())
    assert len(read_star_tables(dsn, ["f_purchase"])[0].rows) == 1
    assert ledger.delete_purchase(manual=False, purchase_id=receipt_id)
    assert refresh(dsn, Classifier())
    assert not read_star_tables(dsn, ["f_purchase"])[0].rows


@pytest.mark.parametrize("delete", [False, True])
def test_write_during_publication_stays_queued(ledger, verifier, monkeypatch, delete):
    from receipts import worker
    from receipts.category import UnclassifiedCategoryClassifier
    from tests.test_delete_purchase import scan

    rid = scan(ledger)
    client = TestClient(make_app(ledger, verifier, KEYS))
    classifier = UnclassifiedCategoryClassifier()
    original = worker.rebuild

    def concurrent_write(db):
        db.execute("SELECT count(*) FROM stg.family_entries")  # Fix the snapshot.
        if delete:
            assert ledger.delete_purchase(manual=False, purchase_id=rid)
        else:
            body = dict(request_id=str(uuid4()), text="Lidl | Voda | l | 2", amount="110")
            client.post("/v1/manual", json=body, headers=auth()).raise_for_status()
        original(db)

    with monkeypatch.context() as patcher:
        patcher.setattr(worker, "rebuild", concurrent_write)
        assert refresh(ledger.database_url, classifier)
    with ledger._connection() as db:
        assert db.execute("SELECT count(*) FROM star.f_purchase").fetchone()["count"] == 1
        before = db.execute("SELECT revision FROM sync_state").fetchone()
    assert refresh(ledger.database_url, classifier)
    assert not refresh(ledger.database_url, classifier)
    with ledger._connection() as db:
        assert db.execute("SELECT count(*) FROM star.f_purchase").fetchone()["count"] == (0 if delete else 2)
        assert db.execute("SELECT revision FROM sync_state").fetchone() != before


def test_manual_quantity_range(ledger, verifier):
    client = TestClient(make_app(ledger, verifier, KEYS))
    for qty in ("1e-17000", "0.00009", "NaN", "Infinity", "1000001", "0.0001"):
        body = dict(request_id=str(uuid4()), text=f"Lidl | Mleko | l | {qty}", amount="110")
        result = client.post("/v1/manual", json=body, headers=auth())
        assert result.status_code == (200 if qty == "0.0001" else 400)
    with ledger._connection() as db:
        assert db.execute("SELECT count(*) FROM input_entries").fetchone()["count"] == 1


def test_backup_role_is_scoped_to_the_ledger(ledger):
    from receipts.database import initialize

    initialize(ledger.database_url, backup_password="test-backup")
    with ledger._connection() as db:
        db.execute("SET ROLE family_backup")
        assert not db.execute("SELECT has_table_privilege('pg_authid', 'SELECT') AS ok").fetchone()["ok"]
        for table in ("stg.receipts", "star.f_purchase", "meta.purchase_trash"):
            db.execute(f"SELECT * FROM {table} LIMIT 1")
        db.execute("SELECT last_value FROM star.d_product_id_seq")
