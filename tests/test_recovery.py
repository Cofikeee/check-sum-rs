from datetime import date, datetime
from decimal import Decimal
from uuid import uuid4, uuid5, NAMESPACE_URL

from fastapi.testclient import TestClient
import psycopg
from psycopg.conninfo import make_conninfo
import pytest

from receipts.api import make_app
from receipts.category import UnclassifiedCategoryClassifier
from receipts.database import initialize
from receipts.family import FamilyLedger
from receipts.models import ParsedReceipt, ReceiptItemDraft
from receipts.worker import refresh
from tests.test_family import KEYS, URL, auth, ledger, verifier

NUMBER = "H453PTCR-T84XL200-618"


@pytest.fixture
def client(ledger, verifier):
    initialize(ledger.database_url, api_password="test-api", backup_password="test-backup",
               worker_password="test-worker")
    api = FamilyLedger(make_conninfo(ledger.database_url, user="family_api", password="test-api"))
    return TestClient(make_app(api, verifier, KEYS), raise_server_exceptions=True)


def post(client, path, **body):
    r = client.post("/v1/" + path, headers=auth(), json=body)
    assert r.status_code == 200, r.text
    return r.json()


def read(client, path="history?month=2023-04"):
    response = client.get("/v1/" + path, headers=auth("Саша"))
    response.raise_for_status()
    return response.json()


def publish(ledger):
    dsn = make_conninfo(ledger.database_url, user="family_worker", password="test-worker")
    return refresh(dsn, UnclassifiedCategoryClassifier())


def receipt(*lines, number=NUMBER, day="2023-04-26", operation="Sale"):
    return ParsedReceipt("Market", datetime.fromisoformat(day + "T17:35:00+02:00"),
                         fiscal_receipt_number=number, transaction_type=operation,
                         gross_total=sum(Decimal(price) for _, price in lines),
                         items=[ReceiptItemDraft(n, label, Decimal(1), "pcs", Decimal(price), Decimal(price))
                                for n, (label, price) in enumerate(lines, 1)])


def fake_qr(monkeypatch, verifier, parsed):
    monkeypatch.setattr(verifier, "fetch", lambda url: (parsed, None))


@pytest.mark.parametrize("value,mode", [(100, "Refund"), (-100, "Refundacija"), (100, "Рефундација")])
def test_refund_keeps_its_date_and_sign(client, ledger, verifier, monkeypatch, value, mode):
    fake_qr(monkeypatch, verifier, receipt(("Milk", 100)))
    post(client, "scan", url=URL)
    fake_qr(monkeypatch, verifier, receipt(("Milk", value), day="2023-05-01", number="return", operation=mode))
    post(client, "scan", url=URL+"2")
    assert post(client, "scan", url=URL+"2")["duplicate"]
    assert publish(ledger)
    assert Decimal(read(client)["total"]) == 100
    may = read(client, "history?month=2023-05")
    row, = may["entries"]
    assert Decimal(may["total"]) == Decimal(row["items"][0]["amount"]) == -100
    assert row["refund"] and row["purchased"].startswith("2023-05-01")
    item, = read(client, "prices?month=2023-05&compare=true")["catalogue"]
    assert len(item["history"]) == 1
    post(client, "purchases/edit", manual=False, id=row["id"], request_id=str(uuid4()), version=0,
         items=[dict(id=row["items"][0]["id"], amount="-89.90")])
    assert Decimal(read(client, "history?month=2023-05")["total"]) == Decimal("-89.90")
    with ledger._connection() as db:
        assert db.execute("SELECT sum(line_total) AS total FROM star.f_purchase").fetchone()["total"] == 0


def test_promote_with_edits_and_restore_full_receipt(client, ledger, verifier, monkeypatch):
    request = str(uuid5(NAMESPACE_URL, "test-photo"))
    draft = dict(request_id=request, number=NUMBER, merchant="OCR", purchased="2023-03-20",
                 amount="150", items=[dict(name="Mleko", amount=100), dict(name="Bread", amount=50)])
    source = post(client, "chat/purchases", **draft)
    original, = read(client, "history?month=2023-03")["entries"]
    post(client, "purchases/edit", id=source["id"], version=0, manual=False, request_id=str(uuid4()),
         shop="Correct shop", items=[dict(id=original["items"][0]["id"], name="Milk",
                                          category="FOOD/DAIRY", amount="90")])
    fake_qr(monkeypatch, verifier, receipt(("Hleb/KOM", 55), ("Mleko/KOM", 100), ("Extra", 10)))
    result = post(client, "scan", url=URL)
    assert result["upgraded"] and result["previous_month"] == "2023-03" and result["month"] == "2023-04"
    assert post(client, "scan", url=URL)["duplicate"]
    assert post(client, "chat/purchases", **draft)["duplicate"]
    assert publish(ledger)
    assert not read(client, "history?month=2023-03")["entries"]
    row, = read(client)["entries"]
    assert row["id"] == source["id"] and row["version"] == 2
    assert row["shop"] == "Correct shop" and Decimal(row["amount"]) == 155
    assert row["items"][1]["name"] == "Milk" and row["items"][1]["category_id"] == "FOOD/DAIRY"
    assert row["items"][1]["name_source"] == "Mleko/KOM"
    assert row["items"][0]["name_source"] == "Hleb/KOM"
    assert post(client, "purchases/delete", id=row["id"], manual=False, version=2)["deleted"]
    assert not read(client)["entries"]
    trash, = read(client, "trash")["entries"]
    assert "snapshot" not in trash and trash["shop"] == "Correct shop"
    assert post(client, "trash/restore", id=trash["id"])["month"] == "2023-04"
    assert not post(client, "purchases/delete", id=row["id"], manual=False, version=2)["deleted"]
    assert publish(ledger)
    restored, = read(client)["entries"]
    assert restored["items"] == row["items"] and restored["id"] != row["id"]
    assert restored["member"] == row["member"]
    assert post(client, "chat/purchases", **draft)["duplicate"]
    assert post(client, "scan", url=URL)["duplicate"]
    assert not read(client, "trash")["entries"]
    assert client.post("/v1/trash/restore", headers=auth(), json={"id":trash["id"]}).status_code == 404


def test_conflict_and_expiry(client, ledger, verifier, monkeypatch):
    fake_qr(monkeypatch, verifier, receipt(("Bread", 55)))
    first = post(client, "scan", url=URL)
    assert post(client, "purchases/delete", manual=False, id=first["id"])["deleted"]
    trash, = read(client,"trash")["entries"]
    post(client, "scan", url=URL)
    assert client.post("/v1/trash/restore", headers=auth(), json={"id":trash["id"]}).status_code == 409
    assert len(read(client,"trash")["entries"]) == 1
    with ledger._connection() as db:
        db.execute("UPDATE meta.purchase_trash SET expires_at = now() - interval '1 second'")
    assert client.post("/v1/trash/restore", headers=auth(), json={"id":trash["id"]}).status_code == 404
    assert not read(client,"trash")["entries"]
    publish(ledger)
    with ledger._connection() as db:
        assert not db.execute("SELECT 1 FROM meta.purchase_trash").fetchone()


@pytest.mark.parametrize("keep", ["left","right","both"])
def test_bank_adjacent_dates_review_once_and_restore(client, ledger, keep):
    first = dict(request_id=str(uuid4()), merchant="Test Market", currency="RSD", amount="750",
                 purchased="2023-04-30", source="push")
    second = dict(first, request_id=str(uuid4()), purchased="2023-05-01", source="pdf")
    assert post(client,"statement",purchases=[second,first])["added"] == 2
    pair, = read(client,"duplicates")["pairs"]
    assert "Уведомление" in pair["left"]["source"] and "Выписка" in pair["right"]["source"]
    assert read(client)["entries"][0]["possible_duplicate"]
    assert post(client,"duplicates/resolve",pair=pair["pair"],keep=keep)["resolved"]
    assert not read(client,"duplicates")["pairs"]
    assert post(client,"statement",purchases=[first,second])["duplicates"] == 2
    if keep == "both":
        assert not read(client,"trash")["entries"]
        return
    trash, = read(client,"trash")["entries"]
    post(client,"trash/restore",id=trash["id"])
    assert len(read(client,"duplicates")["pairs"]) == 1
    assert post(client,"statement",purchases=[first,second])["duplicates"] == 2
    assert publish(ledger)


def test_restore_manual_and_permissions(client, ledger):
    assert client.get("/v1/trash").status_code == 401
    assert client.post("/v1/trash/restore",json={"id":1}).status_code == 401
    request = dict(text="Shop | Tea | pcs | 1", amount="42", request_id=str(uuid4()), purchased="2023-04-21")
    sale = post(client,"manual",**request)
    post(client,"purchases/delete",manual=True,id=sale["id"])
    trash, = read(client,"trash")["entries"]
    post(client,"trash/restore",id=trash["id"])
    assert post(client,"manual",**request)["duplicate"]
    assert publish(ledger)
    assert Decimal(read(client)["total"]) == 42


def test_ambiguous_qr_preserves_edited_photo(client, ledger, verifier, monkeypatch):
    draft = dict(request_id=str(uuid4()), number=NUMBER, merchant="Chat", purchased="2023-04-26",
                 amount="100", items=[dict(name="Unknown", amount=50), dict(name="Extra", amount=50)])
    source = post(client, "chat/purchases", **draft)
    row, = read(client)["entries"]
    post(client, "purchases/edit", manual=False, id=source["id"], version=0, request_id=str(uuid4()),
         items=[dict(id=row["items"][0]["id"], name="Saved")])
    fake_qr(monkeypatch, verifier, receipt(("Tea", 50), ("Coffee", 50)))
    assert client.post("/v1/scan", json={"url": URL}, headers=auth()).status_code == 409
    assert ledger.find(URL) is None
    row, = read(client)["entries"]
    assert row["items"][0]["name"] == "Saved" and row["version"] == 1


def test_banked_purchase_restore_keeps_both_ids(client):
    base = dict(merchant="Test", currency="RSD", amount="55", purchased="2023-04-26")
    pair = [dict(base, request_id=str(uuid4()), source=s) for s in ("push", "pdf")]
    assert post(client, "statement", purchases=pair)["added"] == 1
    row, = read(client)["entries"]
    post(client, "purchases/delete", manual=True, id=row["id"])
    entry, = read(client, "trash")["entries"]
    assert post(client, "statement", purchases=pair)["duplicates"] == 2
    post(client, "trash/restore", id=entry["id"])
    assert post(client, "statement", purchases=pair)["duplicates"] == 2
    assert len(read(client)["entries"]) == 1
