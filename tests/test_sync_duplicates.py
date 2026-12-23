from datetime import date
from decimal import Decimal
from hashlib import sha256
import json
from uuid import uuid4, uuid5, NAMESPACE_URL

from fastapi.testclient import TestClient
import pytest

from receipts.api import make_app
from receipts.category import UnclassifiedCategoryClassifier
from receipts.chat_purchase import ChatPurchase
from receipts.database import initialize
from receipts.duplicates import warn_draft
from receipts.worker import refresh
from receipts import updates
from tests.test_family import KEYS, auth, ledger, verifier


@pytest.fixture
def client(ledger, verifier):
    return TestClient(make_app(ledger, verifier, KEYS))


def draft(**changes):
    data = dict(request_id=uuid4(), merchant="Test market", purchased="2023-05-01", clock="00:15:12",
                amount="979.99", items=[dict(name="Chocolate", amount="849.99"),
                                        dict(name="Wafer 30g", quantity=2, amount="130")])
    return ChatPurchase(**(data | changes))


def submit(client, data):
    r = client.post("/v1/chat/purchases", json=data.model_dump(mode="json"), headers=auth())
    assert r.status_code == 200
    return r.json()


def split():
    return draft(merchant="Без магазина", purchased="2023-05-02",
                 items=[dict(name="Wafer", amount="65"), dict(name="Wafer", amount="65"),
                        dict(name="Chocolate 300 g", amount="849.99")])


def test_review_split_units_across_midnight(ledger, client):
    submit(client, draft(number="H453PTCR-T84XL200-618"))
    assert warn_draft(ledger, split())
    submit(client, split())
    review = "/v1/duplicates"
    assert client.get(review).status_code == 401
    pair, = client.get(review, headers=auth()).json()["pairs"]
    assert pair["left"]["number"] and not pair["right"]["number"]
    old = ledger.history(date(2023, 5, 1))
    assert all(r["possible_duplicate"] for r in old["entries"])
    decision = dict(pair=pair["pair"], keep="left")
    assert client.post(review + "/resolve", json=decision).status_code == 401
    assert client.post(review + "/resolve", json=decision, headers=auth()).status_code == 200
    assert client.post(review + "/resolve", json=decision, headers=auth()).status_code == 409
    history = ledger.history(date(2023, 5, 1))
    assert history["revision"] != old["revision"] and history["total"] == "979.99"
    assert len(history["entries"]) == 1 and not history["entries"][0].get("possible_duplicate")


def test_distinct_and_stale_review(ledger, client):
    first = submit(client, draft())
    submit(client, split())
    get = lambda: client.get("/v1/duplicates", headers=auth()).json()["pairs"]
    pair, = get()
    body = dict(pair=pair["pair"], keep="both")
    assert client.post("/v1/duplicates/resolve", json=body, headers=auth()).status_code == 200
    assert not get()
    s = client.post("/v1/purchases/edit", headers=auth(), json=dict(
        manual=False, request_id=str(uuid4()), version=0, id=first["id"], shop="New shop"))
    assert s.status_code == 200
    assert get()[0]["pair"] != pair["pair"]
    assert client.post("/v1/duplicates/resolve", headers=auth(), json=dict(body, keep="right")).status_code == 409
    assert len(ledger.history(date(2023, 5, 1))["entries"]) == 2


def test_different_numbers_and_price_only_never_merge(client):
    for number in ("H453PTCR-T84XL200-618", "H453PTCR-T84XL200-619"):
        assert not submit(client, draft(number=number))["duplicate"]
    assert not submit(client, draft(clock=None, merchant="Elsewhere",
                                    items=[dict(name="Dinner", amount="979.99")]))["duplicate"]
    assert not client.get("/v1/duplicates", headers=auth()).json()["pairs"]


def test_photo_matching_existing_receipt_avoids_second_gpt_call(ledger, client):
    pfr = "H453PTCR-T84XL200-618"
    receipt = draft(number=pfr).receipt()
    receipt.qr_url = "https://suf.purs.gov.rs/v/?vl=example"
    saved = ledger.scan(receipt, "Аня")
    key = uuid5(NAMESPACE_URL, "urn:rs.checksum:photo:/9j/2Q==")
    assert submit(client, draft(number=pfr, request_id=key))["duplicate"]
    assert client.post("/v1/chat/message", headers=auth(), json={"photo": "/9j/2Q=="}).json()["duplicate"]
    assert ledger.delete_purchase(manual=False, purchase_id=saved["id"])
    assert not ledger.has_photo(key)


def test_sync_dates_money_and_upgrade(client, ledger):
    def sync(since=""):
        return client.get("/v1/sync", params={"since": since}, headers=auth("Саша")).json()
    assert client.get("/v1/sync").status_code == 401
    initial = sync()
    assert initial["months"] == [] and any(c["id"] == "FOOD/DAIRY" for c in initial["categories"])
    assert sync(initial["revision"]) == {"revision":initial["revision"]}
    submit(client, draft())
    second = sync(initial["revision"])
    assert second["months"] == ["2023-05"]
    assert refresh(ledger.database_url, UnclassifiedCategoryClassifier())
    assert sync(second["revision"])["revision"] != second["revision"]
    # Recreate old materialized types, including the UTC month rollover.
    with ledger._connection() as db:
        db.execute("ALTER TABLE star.d_receipt ALTER COLUMN total TYPE integer")
        db.execute("UPDATE star.d_receipt SET receipt_date='2023-04-30'")
        db.execute("""ALTER TABLE star.f_purchase ALTER COLUMN unit_price TYPE integer,
                   ALTER COLUMN line_total TYPE integer""")
    initialize(ledger.database_url)
    initialize(ledger.database_url)
    with ledger._connection() as db:
        assert db.execute("SELECT total,receipt_date FROM star.d_receipt").fetchone() == {
            "total": Decimal("979.99"), "receipt_date": date(2023,5,1)}
        row = db.execute("SELECT sum(line_total) AS paid, max(unit_price) AS price FROM star.f_purchase").fetchone()
        assert row == dict(paid=Decimal("979.99"), price=Decimal("849.99"))
    payload = dict(text="Market | Bread | pcs | 1", amount="12.02", request_id=str(uuid4()), purchased="2023-04-30")
    for duplicate in (False,True):
        r = client.post("/v1/manual", headers=auth(), json=payload).json()
        assert r["month"] == "2023-04" and r["duplicate"] is duplicate
    assert sync()["months"] == ["2023-05", "2023-04"]


def test_update_only_returns_the_published_build(client, tmp_path, monkeypatch):
    monkeypatch.setattr(updates, "DIRECTORY", tmp_path)
    for path in ("/v1/android","/v1/android/apk"):
        assert client.get(path).status_code == 401
        assert client.get(path,headers=auth()).status_code == 503
    data = b"test build"
    package = tmp_path / "14.apk"
    package.write_bytes(data)
    manifest = dict(code=14, name="0.8.0", sha256=sha256(data).hexdigest())
    (tmp_path / "latest.json").write_text(json.dumps(manifest))
    assert client.get("/v1/android", headers=auth()).json() == dict(manifest, size=len(data))
    assert client.get("/v1/android/apk", headers=auth()).content == data
    package.write_bytes(b"different package")
    assert client.get("/v1/android/apk", headers=auth()).status_code == 503
