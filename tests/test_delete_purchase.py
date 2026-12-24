"""Exercise actual receipt deletion and refreshes against disposable PostgreSQL."""
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

from fastapi.testclient import TestClient
import psycopg
import pytest

from receipts.api import make_app
from receipts.category import UnclassifiedCategoryClassifier
from receipts.verification import VerificationParser
from receipts.worker import refresh
from tests.test_family import KEYS, URL, auth, ledger, verifier
from tests.test_verification import HTML

DELETE = "/v1/purchases/delete"
APRIL = "/v1/history?month=2023-04"


@pytest.fixture
def client(ledger, verifier):
    return TestClient(make_app(ledger, verifier, KEYS))


def scan(ledger):
    parsed = VerificationParser().from_html(HTML, URL, "text/html", 200)
    parsed.qr_url = URL
    parsed.payment_method = "card"
    parsed.merchant_name_source = "Test Market"
    return ledger.scan(parsed, "Аня")["id"]


def test_delete_requires_auth_and_an_exact_source(client, ledger):
    receipt_id = scan(ledger)
    manual = client.post("/v1/manual", headers=auth(), json={
        "request_id": str(uuid4()), "text": "Lidl | Milk | l | 1", "amount": "128.00"
    }).json()
    assert manual["id"] == receipt_id  # IDs overlap across the two sources.
    key = {"id": receipt_id, "manual": False}
    assert client.post(DELETE, json=key).status_code == 401
    for invalid in ({"id": receipt_id}, {"manual": True}, dict(key, id=0), dict(key, id=True),
                    dict(key, manual="false"), dict(key, id=2**63)):
        assert client.post(DELETE, json=invalid, headers=auth()).status_code == 422
    assert client.get(APRIL, headers=auth()).json()["total"] == "5618.00"

    def remove(member):
        return client.post(DELETE, json=key, headers=auth(member)).json()["deleted"]

    with ThreadPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(remove, KEYS)) == [False, True]
    assert client.get(APRIL, headers=auth()).json()["entries"] == []
    month = "/v1/history?month=" + manual["month"]
    assert client.get(month, headers=auth()).json()["total"] == "128.00"
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM receipt_items").fetchone()
        assert db.execute("SELECT count(*) AS n FROM pending_deletions").fetchone()["n"] == 1
    assert client.post(DELETE, json=dict(key, manual=True), headers=auth()).json()["deleted"]
    assert not client.get(month, headers=auth()).json()["entries"]
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM family_entries").fetchone()
    assert scan(ledger) != receipt_id  # re-scanning is possible and an old retry cannot delete it
    assert not remove("Аня")
    assert ledger.find(URL)


def test_linked_bank_entry_survives_receipt_deletion(client, ledger):
    payment = {"request_id": str(uuid4()), "purchased": "2023-04-26", "merchant": "Test Market",
               "amount": "5618.00", "currency": "RSD"}
    for entry in [payment, dict(payment, request_id=str(uuid4()), source="push")]:
        assert client.post("/v1/statement", headers=auth(), json={"purchases": [entry]}).status_code == 200
    key = {"id": scan(ledger), "manual": False}
    row, = client.get(APRIL, headers=auth()).json()["entries"]
    assert row["linked_card"]
    assert client.post(DELETE, headers=auth(), json=key).json()["deleted"]
    assert refresh(ledger.database_url, UnclassifiedCategoryClassifier())
    history = client.get(APRIL, headers=auth()).json()
    row, = history["entries"]
    assert row["manual"] and row["bank"] and not row["pending"]
    assert history["total"] == "5618.00"
    assert client.post(DELETE, headers=auth(), json={"id": row["id"], "manual": True}).json()["deleted"]
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM card_entries").fetchone()
        assert not db.execute("SELECT 1 FROM card_aliases").fetchone()


def test_last_deletion_exports_empty_history_and_retries(ledger, monkeypatch):
    dsn = ledger.database_url
    classifier = UnclassifiedCategoryClassifier()
    receipt_id = scan(ledger)
    assert refresh(dsn, classifier)
    assert ledger.suggestions()
    assert ledger.delete_purchase(manual=False, purchase_id=receipt_id)

    def fail_export(dsn, config):
        raise RuntimeError("offline")

    monkeypatch.setattr("receipts.worker.sync_star_to_sheets", fail_export)
    assert refresh(dsn, classifier, object())
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM pending_deletions").fetchone()
        db.execute("UPDATE meta.worker_retry SET retry_at=now() WHERE job='sheets'")
    assert not ledger.suggestions()

    def export_while_deleting(dsn, config):
        with ledger._connection() as db:
            for table in ("f_purchase", "d_receipt", "d_shop", "d_product"):
                assert not db.execute(f"SELECT 1 FROM star.{table}").fetchone()
        # A new change arriving during this export still needs another refresh.
        assert ledger.delete_purchase(manual=False, purchase_id=scan(ledger))

    monkeypatch.setattr("receipts.worker.sync_star_to_sheets", export_while_deleting)
    assert refresh(dsn, classifier, object())
    assert refresh(dsn, classifier)
    assert not refresh(dsn, classifier)


def test_delete_and_queue_are_atomic(ledger):
    receipt_id = scan(ledger)
    with ledger._connection() as db:
        db.execute("ALTER TABLE pending_deletions ADD CONSTRAINT deny_insert CHECK (false)")
    with pytest.raises(psycopg.errors.CheckViolation):
        ledger.delete_purchase(manual=False, purchase_id=receipt_id)
    with ledger._connection() as db:
        assert db.execute("""
            SELECT f.member FROM family_entries AS f
            JOIN receipts r ON r.id = f.receipt_id
            JOIN receipt_items i ON i.receipt_id = r.id
            WHERE r.id = %s
        """, (receipt_id,)).fetchone()["member"] == "Аня"


def test_deleted_chat_request_can_be_saved_again(client):
    purchase = dict(request_id=str(uuid4()), merchant="Cafe", purchased="2023-04-26",
                    clock="15:12:42", amount="120", items=[dict(name="Espresso", amount="120")])
    path = "/v1/chat/purchases"
    first = client.post(path, headers=auth(), json=purchase).json()
    assert not first["duplicate"]
    key = {"id": first["id"], "manual": False}
    assert client.post(DELETE, headers=auth(), json=key).json()["deleted"]
    second = client.post(path, headers=auth(), json=purchase).json()
    assert not second["duplicate"] and second["id"] != first["id"]
    assert client.post(path, headers=auth(), json=purchase).json()["duplicate"]
    assert not client.post(DELETE, headers=auth(), json=key).json()["deleted"]
    entries = client.get(APRIL, headers=auth()).json()["entries"]
    assert [row["id"] for row in entries] == [second["id"]]
