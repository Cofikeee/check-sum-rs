from concurrent.futures import ThreadPoolExecutor

from fastapi.testclient import TestClient
import httpx
import psycopg
import pytest

from receipts.api import make_app
from receipts.database import initialize, rebuild
from receipts.price_recognition import fill_batch, review_batch
from receipts.usage import summary
from tests.test_family import KEYS, auth, ledger, verifier

GET = "/v1/prices?month=2025-02&compare=true"
POST = "/v1/prices/catalogue"


def seed(ledger, *items):
    with psycopg.connect(ledger.database_url) as db:
        with db.cursor() as cur:
            cur.executemany("""
                INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity, unit,
                    purchase_date, created_at, cost) VALUES (%s, %s, %s, %s, %s, %s, %s)
            """, [(shop, name, qty, unit, day, day, cost) for shop, name, qty, unit, day, cost in items])
        rebuild(db)


@pytest.fixture
def client(ledger, verifier):
    return TestClient(make_app(ledger, verifier, KEYS))


def edit(item, **changes):
    return {"key": item["key"], "version": item["version"], **changes}


def test_catalogue_units_uncertain_packs_and_inflation(client, ledger):
    seed(ledger,
         ("Lidl", "Mleko 968ml", "2", "pcs", "2025-01-31", 193.60),
         ("Lidl", "Mleko 968ml", "2", "pcs", "2025-02-03", 242),
         ("Maxi", "Kravica UHT mleko 2,8% 1,5l", "1", "pcs", "2025-02-04", 180),
         ("Maxi", "Sveže mleko 3,2%", "1", "pcs", "2025-02-04", 150),
         ("DIS", "Kinder Surprise 3x20g", "2", "pcs", "2025-02-04", 600),
         ("DIS", "Kinder cokolada T 8 100g", "1", "pcs", "2025-02-04", 200),
         ("DIS", "Paradajz", "250", "g", "2025-02-04", 50),
         ("DIS", "JAJA M 30/1 DOBRO", "1", "pcs", "2025-02-04", 600))
    assert client.get(GET).status_code == 401
    assert client.post(POST, json={"edits": []}).status_code == 401
    payload = client.get(GET, headers=auth()).json()
    old = client.get(GET.split("&")[0], headers=auth()).json()
    assert "products" in old and "catalogue" not in old
    assert "products" not in payload and len(payload["catalogue"]) == 7
    assert {k: v for k, v in old.items() if k != "products"} == {
        k: v for k, v in payload.items() if k not in {"catalogue", "as_of"}}
    assert old["inflation"] == "25.00"
    milk, other, unknown, eggs, choc, tomato, tray = payload["catalogue"]
    assert milk["kind"] == other["kind"] == "Mleko"
    assert unknown["kind"] == "Sveže mleko"
    assert milk["size"] == "0.968" and other["brand"] == "Moja Kravica"
    assert other["size"] == "1.5" and other["history"][0]["price"] == "120.00"
    assert [h["price"] for h in milk["history"]] == ["100.00", "125.00"]
    assert unknown["size"] is None and unknown["history"][0]["price"] is None
    assert eggs["history"][0] == dict(date="2025-02-04", price="5000.00", price_100g="500.00", pack_price="300.00",
                                      manual=True, receipt_id=5, item_id=5, total="600.00")
    assert eggs["kind"] == "Kinder Surprise" and eggs["size"] == "0.06" and eggs["unit"] == "kg"
    assert choc["kind"] == "Kinder Chocolate" and choc["size"] == "0.1"
    assert choc["history"][0]["price_100g"] == "200.00"
    assert tomato["history"][0]["price_100g"] == "20.00"
    assert tomato["measured"] and tomato["history"][0]["price"] == "200.00"
    assert tomato["history"][0]["pack_price"] is None
    assert tray["size"] == "30" and tray["history"][0]["price"] == "20.00"


def test_family_overrides_survive_rebuild_and_reject_stale_batch(client, ledger):
    seed(ledger, ("Lidl", "Mleko", "1", "pcs", "2025-01-04", 120),
         ("Maxi", "Mleko", "2", "pcs", "2025-02-04", 300))
    before = client.get(GET.split("&")[0], headers=auth()).json()
    a, b = client.get(GET, headers=auth()).json()["catalogue"]
    assert a["key"] != b["key"]
    first = edit(a, kind="Молоко", brand="  Pilos ", size="0.8", unit="l", group=" К   кофе ")
    second = edit(b, variant="2.8%", size="1", unit="l", group="К кофе")
    assert client.post(POST, headers=auth(), json={"edits": [first, second]}).json() == {"updated": 2}
    assert client.get(GET.split("&")[0], headers=auth()).json() == before
    a1, b1 = client.get(GET, headers=auth("Саша")).json()["catalogue"]
    assert a1["brand"] == "Pilos" and a1["group"] == b1["group"] == "К кофе"
    assert b1["brand"] is None and b1["history"][0]["price"] == "150.00"
    stale = {"edits": [edit(a1, group=None), second]}
    assert client.post(POST, headers=auth(), json=stale).status_code == 409
    assert client.get(GET, headers=auth()).json()["catalogue"] == [a1, b1]
    initialize(ledger.database_url)
    seed(ledger, ("Lidl", "Mleko", "2", "pcs", "2025-02-21", 320))
    after = client.get(GET, headers=auth()).json()["catalogue"][0]
    assert after["group"] == "К кофе" and after["key"] == a["key"]
    assert [h["price"] for h in after["history"]] == ["150.00", "200.00"]
    assert fill_batch(ledger.database_url, lambda *args: pytest.fail("manual labels already known")) == 0


def test_settings_permissions_validations_and_simultaneous_changes(ledger, verifier):
    seed(ledger, ("DIS", "Caj", "1", "pcs", "2025-02-04", 124),
         ("DIS", "Paradajz", "1", "kg", "2025-02-04", 65))
    from psycopg.conninfo import make_conninfo
    from receipts.family import FamilyLedger
    initialize(ledger.database_url, api_password="test-api", backup_password="test-backup")
    api = FamilyLedger(make_conninfo(ledger.database_url, user="family_api", password="test-api"))
    client = TestClient(make_app(api, verifier, KEYS))
    a, b = client.get(GET, headers=auth()).json()["catalogue"]
    for patch in [edit(a, unit="pcs", size="1.2"), edit(a, unit="g", size="105"),
                  edit(a, unit="l", size="-1"), edit(a, kind="a"*81), edit(a, size="NaN"),
                  edit(a, brand="bad\x00name"), edit(a, unit="pcs", size=0),
                  edit(b, size="1.2"), edit(b, unit="pcs"), edit(a, unit="kg"), edit(a)]:
        assert client.post(POST, headers=auth(), json={"edits": [patch]}).status_code == 422
    def save(kind):
        return client.post(POST, headers=auth(), json={"edits": [edit(a, kind=kind, unit="kg", size="0.2")]}).status_code
    with ThreadPoolExecutor(2) as pool:
        assert sorted(pool.map(save, ["Чай", "Зелёный чай"])) == [200, 409]
    assert client.get(GET, headers=auth()).json()["catalogue"][0]["history"][0]["price"] == "620.00"


def test_paid_classification_is_cached_and_metered(ledger, client, monkeypatch):
    seed(ledger, ("Lidl", "Tea 20 PCS", "1", "pcs", "2025-02-04", 200),
         ("Maxi", "Tea 20 PCS", "1", "pcs", "2025-02-04", 224),
         ("Maxi", "Yogurt 200 g", "1", "pcs", "2025-02-04", 80))
    old = client.get(GET, headers=auth()).json()["catalogue"][0]
    calls = []
    def mock(url, headers, json, timeout):
        assert json["store"] is False
        assert "LIDL" not in json["input"] and "MAXI" not in json["input"]
        import json as codec
        products = codec.loads(json["input"])["products"]
        assert len(products) == 2
        assert {p["label"]: p["label_amounts"] for p in products} == {
            "TEA 20 PCS": {"pcs": "20"}, "YOGURT 200 G": {"kg": "0.200"}}
        calls.append(url)
        result = [dict(i=p["i"], kind="Чай" if "TEA" in p["label"] else "Йогурт", brand=None, variant=None,
                       unit="pcs" if "TEA" in p["label"] else "kg", single_piece=False) for p in reversed(products)]
        return httpx.Response(200, request=httpx.Request("POST", url), json={
            "id": "test_recognition", "model": "gpt-4.1-mini",
            "usage": {"input_tokens": 77, "output_tokens": 55},
            "output": [{"content": [{"type": "output_text", "text": codec.dumps({"items": result})}]}],
        })
    monkeypatch.setenv("CATEGORY_OPENAI_API_KEY", "test-only")
    monkeypatch.setattr(httpx, "post", mock)
    assert fill_batch(ledger.database_url) == 2
    initialize(ledger.database_url)
    assert fill_batch(ledger.database_url) == 0 and len(calls) == 1
    tea, other, yoghurt = client.get(GET, headers=auth()).json()["catalogue"]
    assert tea["kind"] == other["kind"] == "Чай" and tea["size"] == "20"
    assert yoghurt["kind"] == "Йогурт" and yoghurt["size"] == "0.2"
    assert client.post(POST, headers=auth(), json={"edits": [edit(old, brand="Tea")]}).status_code == 409
    assert client.post(POST, headers=auth(), json={"edits": [edit(tea, brand="Tea")]}).status_code == 200
    with ledger._connection() as db:
        day = db.execute("SELECT current_date AS today").fetchone()["today"].replace(day=1)
    usage = summary(ledger.database_url, day)
    assert usage["groups"][0]["purpose"] == "catalogue" and usage["calls"] == 1
    assert float(usage["usd"]) > 0


def test_unknown_label_can_be_saved_without_unit_and_completed_later(ledger, client):
    seed(ledger, ("Maxi", "Novi proizvod", "2", "pcs", "2025-02-13", 190))
    def unrecognized(dsn, items, known):
        return [(name, None, None, None, None, False) for name, _ in items]
    assert fill_batch(ledger.database_url, unrecognized) == 1
    assert fill_batch(ledger.database_url, unrecognized) == 0
    item, = client.get(GET, headers=auth()).json()["catalogue"]
    assert item["history"][0]["price"] is None
    assert item["size"] is None and item["unit"] is None and item["version"] == 1
    patch = edit(item, kind="Молоко", brand="Пример")
    assert client.post(POST, headers=auth(), json={"edits": [patch]}).status_code == 200
    item, = client.get(GET, headers=auth()).json()["catalogue"]
    fix = edit(item, unit="l", size="0.5")
    assert client.post(POST, headers=auth(), json={"edits": [fix]}).status_code == 200
    updated, = client.get(GET, headers=auth("Саша")).json()["catalogue"]
    assert updated["history"][0]["price"] == "190.00"
    assert updated["kind"] == "Молоко" and updated["brand"] == "Пример"


def test_piece_price_uses_both_counts_and_ignores_ambiguous_pack(ledger, client):
    seed(ledger, ("Lidl", "Kinder Surprise 3 PCS FERRERO", "1", "pcs", "2025-01-31", 399),
         ("Lidl", "Kinder Surprise 3 PCS FERRERO", "2", "pcs", "2025-02-12", 798),
         ("Lidl", "Kinder Chocolate", "1", "pcs", "2025-02-12", 180))
    first, unknown = client.get(GET, headers=auth()).json()["catalogue"]
    assert [h["price"] for h in first["history"]] == ["133.00", "133.00"]
    assert [h["pack_price"] for h in first["history"]] == ["399.00", "399.00"]
    assert unknown["size"] is None and unknown["history"][0]["price"] is None


def test_milk_splits_fresh_from_long_life_and_excludes_alternatives():
    from receipts.catalogue import _attributes
    uht = _attributes("KRAVICA UHT MLEKO 2,8% 1L",
                      {"kind": "Молоко длительного хранения", "unit": "l", "brand": "Kravica"}, None)
    fresh = _attributes("SVEŽE MLEKO 2.8% MAXI 1.5L", {"kind": "Молоко"}, None)
    assert uht["kind"] == "Mleko" and fresh["kind"] == "Sveže mleko"
    assert uht["variant"] == "длительного хранения · 2,8%" and fresh["variant"] == "2,8%"
    assert uht["brand"] == "Moja Kravica" and fresh["brand"] == "Maxi"
    lactose = _attributes("MLEKO BEZ LAKTOZE 1L", {"kind": "Молоко безлактозное", "unit": "l"}, None)
    assert lactose["kind"] != fresh["kind"]
    assert _attributes("OVSENO MLEKO 1L", {}, None)["kind"] is None
    assert _attributes("KINDER CARDS 128 GR", {"kind": "Kinder Cards", "unit": "kg"}, None)["kind"] == "Kinder Cards"


def test_legacy_scale_markers_only_affect_catalogue(ledger):
    from receipts.prices import prices
    from datetime import date
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipts(merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES ('Lidl', '2025-01-01T00:30:00+01:00', '650', '2025-01-01', '2025-01-01')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Banane /kg', '0.5', NULL, '200', '100'),
                   (1, 2, 'Banana      KG', '0.5', NULL, '200', '100'),
                   (1, 3, 'Krompir [KG]', '0.5', 'pcs', '200', '100'),
                   (1, 4, 'Krompir 1 KG', '1', 'pcs', '150', '150'),
                   (1, 5, 'KINDER ČOKOLADA 100G/kg', '1', 'pcs', '200', '200')
        """)
        rebuild(db)
    month = date(2025, 1, 1)
    a, b, c, d, chocolate = prices(ledger, month, compare=True)["catalogue"]
    for item in (a, b, c):
        assert item["measured"] and item["unit"] == "kg"
        assert item["history"][0]["price"] == "200.00" and item["history"][0]["pack_price"] is None
    assert not d["measured"] and d["size"] == "1"
    assert "price_100g" not in d["history"][0]
    assert not chocolate["measured"] and chocolate["size"] == "0.1"
    assert chocolate["history"][0]["price_100g"] == "200.00"
    assert prices(ledger, month)["current"]["total"] == "650.00"


def test_hand_edits_win_race_with_first_recognition(ledger, client):
    seed(ledger, ("Shop", "Kafa", "1", "pcs", "2025-02-04", 250))
    item, = client.get(GET, headers=auth()).json()["catalogue"]
    def fix_then_respond(dsn, products, known):
        patch = edit(item, kind="Молотый кофе", brand="Исправлено", unit="kg", size="0.5")
        assert client.post(POST, headers=auth(), json={"edits": [patch]}).status_code == 200
        return [(name, "Кофе", None, None, "pcs", True) for name, _ in products]
    assert fill_batch(ledger.database_url, fix_then_respond) == 1
    saved, = client.get(GET, headers=auth()).json()["catalogue"]
    assert saved["brand"] == "Исправлено" and saved["kind"] == "Молотый кофе"
    assert saved["history"][0]["price"] == "500.00"


def test_chocolate_is_compared_by_weight_without_guessing_piece_counts(ledger, client):
    seed(ledger, ("Maxi", "Kinder Cokolada T 8 100g", "1", "pcs", "2025-01-10", 190),
         ("Lidl", "Kinder Chocolate 150g", "1", "pcs", "2025-02-10", 270),
         ("Lidl", "Kinder Chocolate 300g", "1", "pcs", "2025-02-11", 500),
         ("Lidl", "Kinder Cards 125g", "1", "pcs", "2025-02-11", 180),
         ("Lidl", "Kinder Chocolate 150g", "2", "pcs", "2025-02-12", 539.99))
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO meta.price_labels(name_normalized, kind, unit, size)
            VALUES ('KINDER CHOCOLATE 150G', 'Kinder Chocolate', 'pcs', 12),
                   ('KINDER CARDS 125G', 'Kinder Cards', 'kg', 0.125)
        """)
    first, medium, large, other = client.get(GET, headers=auth()).json()["catalogue"]
    assert first["kind"] == medium["kind"] == large["kind"] == "Kinder Chocolate"
    assert other["kind"] == "Kinder Cards"
    assert all(p["unit"] == "kg" and "piece_hint" not in p for p in (first, medium, large, other))
    assert [p["size"] for p in (first, medium, large)] == ["0.1", "0.15", "0.3"]
    assert [p["history"][0]["price_100g"] for p in (first, medium, large)] == ["190.00", "180.00", "166.67"]
    assert medium["history"][1]["price_100g"] == "180.00"
    assert medium["history"][0]["price"] == "1800.00"
    assert medium["history"][0]["pack_price"] == "270.00"
    change = edit(medium, unit="pcs", size="10")
    assert client.post(POST, headers=auth(), json={"edits": [change]}).status_code == 200
    corrected = client.get(GET, headers=auth()).json()["catalogue"][1]
    assert corrected["history"][0]["price"] == "27.00"
    assert "price_100g" not in corrected["history"][0]


def test_packaged_and_loose_goods_share_a_price_basis_in_one_group(ledger, client):
    seed(ledger, ("Maxi", "Sir 200g", "1", "pcs", "2025-01-10", 240),
         ("Lidl", "Sir 1kg", "1", "pcs", "2025-02-10", 1100),
         ("DIS", "Sir", "0.5", "kg", "2025-02-11", 500))
    items = client.get(GET, headers=auth()).json()["catalogue"]
    changes = [edit(p, kind="Сыр", group="Для пиццы") for p in items]
    assert client.post(POST, headers=auth(), json={"edits": changes}).status_code == 200
    items = client.get(GET, headers=auth()).json()["catalogue"]
    assert [p["history"][0]["price_100g"] for p in items] == ["120.00", "110.00", "100.00"]


@pytest.mark.parametrize("name", [
    "SVEŽE MLEKO 2.8% 1L", "SVEZE MLEKO 1L", "MLEKO SV.2,8%,D3 VIT 0.968LPCT", "SV.MLEKO 2%",
    "СВЕЖЕ МЛЕКО 1Л", "MLEKO SVEZE 2,8% 1,5L", "SVEZE ML. 2.8% D3 VIT. 1.75L PET",
])
def test_fresh_milk_aliases_in_existing_labels(name):
    from receipts.catalogue import _attributes
    assert _attributes(name, {"kind": "Молоко"}, None)["kind"] == "Sveže mleko"


def test_milk_split_preserves_edited_pack_and_explicit_group(ledger, client):
    seed(ledger, ("Maxi", "Sveže mleko 2,8%", "1", "pcs", "2025-02-01", 240),
         ("Lidl", "Mleko 1L", "1", "pcs", "2025-02-02", 120))
    fresh, other = client.get(GET, headers=auth()).json()["catalogue"]
    old = edit(fresh, kind="Молоко", variant="свежее · 2,8%", group="Для кофе", size="1.5")
    assert client.post(POST, headers=auth(), json={"edits": [old]}).status_code == 200
    fresh, other = client.get(GET, headers=auth()).json()["catalogue"]
    assert (fresh["kind"], fresh["variant"], fresh["size"]) == ("Sveže mleko", "2,8%", "1.5")
    assert fresh["group"] == "Для кофе" and fresh["history"][0]["price"] == "160.00"
    assert other["kind"] == "Mleko"


def test_review_only_incomplete_labels_once_and_never_guesses_quantity(ledger, client, monkeypatch):
    seed(ledger, ("Maxi", "Gel/tuš 300ml", "1", "pcs", "2025-02-01", 240),
         ("Lidl", "Gel/tuš 300ml", "1", "pcs", "2025-02-02", 120),
         ("Maxi", "Šolja 450ml", "1", "pcs", "2025-02-03", 500),
         ("Maxi", "Mleko 1L", "1", "pcs", "2025-02-04", 120),
         ("Maxi", "Mleko 2,8%", "1", "pcs", "2025-02-05", 120),
         ("Maxi", "XYZ", "1", "pcs", "2025-02-06", 80),
         ("Maxi", "Prašak", "1", "pcs", "2025-02-07", 500))
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO meta.price_labels (name_normalized, unit, size)
            SELECT DISTINCT name_normalized, 'l', NULL::numeric FROM star.f_purchase
        """)
    initial = client.get(GET, headers=auth()).json()["catalogue"]
    manual = edit(initial[-1], kind="Порошок", unit="kg", size="2")
    assert client.post(POST, headers=auth(), json={"edits": [manual]}).status_code == 200
    calls = []

    def mock(url, headers, json, timeout):
        import json as codec
        assert json["store"] is False and "certain" in json["text"]["format"]["schema"]["properties"]["items"]["items"]["required"]
        products = codec.loads(json["input"])["products"]
        assert all(set(item) <= {"i", "label", "category", "kind", "unit", "label_amounts"} for item in products)
        gel = next(item for item in products if item["label"].startswith("GEL"))
        assert gel["label_amounts"] == {"l": "0.300"}
        assert {p["label"] for p in products} == {"GEL/TUŠ 300ML", "ŠOLJA 450ML", "MLEKO 2,8%", "XYZ"}
        assert len(products) == 4
        answers = {"GEL/TUŠ 300ML": ("Гель для душа", "liquid", True),
                   "ŠOLJA 450ML": ("Кружка", "single", True),
                   "MLEKO 2,8%": ("Молоко", "single", True),
                   "XYZ": ("Книга", "single", False)}
        result = []
        for p in reversed(products):
            kind, basis, certain = answers[p["label"]]
            result.append(dict(i=p["i"], kind=kind, basis=basis, certain=certain))
        calls.append(1)
        return httpx.Response(200, request=httpx.Request("POST", url), json={
            "id": "test_review", "model": "gpt-4.1-mini", "usage": {"input_tokens": 101, "output_tokens": 57},
            "output_text": codec.dumps({"items": result}),
        })
    monkeypatch.setenv("CATEGORY_OPENAI_API_KEY", "test-only")
    monkeypatch.setattr(httpx, "post", mock)
    assert review_batch(ledger.database_url) == 4
    initialize(ledger.database_url)
    assert review_batch(ledger.database_url) == 0 and len(calls) == 1
    a, b, mug, complete, milk, dubious, manual = client.get(GET, headers=auth()).json()["catalogue"]
    assert a["kind"] == b["kind"] == "Гель для душа" and b["history"][0]["price"] == "400.00"
    assert mug["unit"] == "pcs" and mug["size"] == "1" and mug["history"][0]["price"] == "500.00"
    assert complete == initial[3] and milk == initial[4] and dubious == initial[5]
    assert manual["kind"] == "Порошок" and manual["size"] == "2"
    stale = edit(initial[0], size="1")
    assert client.post(POST, headers=auth(), json={"edits": [stale]}).status_code == 409
    with ledger._connection() as db:
        assert db.execute("SELECT cost_usd FROM stg.ai_usage WHERE purpose='catalogue'").fetchone()["cost_usd"] > 0


def test_review_failure_retries_and_manual_edit_wins(ledger, client, monkeypatch):
    seed(ledger, ("Lidl", "Sok", "1", "pcs", "2025-01-01", 90))
    with psycopg.connect(ledger.database_url) as db:
        db.execute("INSERT INTO meta.price_labels(name_normalized) VALUES ('SOK')")
    first, = client.get(GET, headers=auth()).json()["catalogue"]
    def fail(*args, **kwargs):
        raise ValueError("malformed response")
    monkeypatch.setattr("receipts.price_recognition._ask", fail)
    with pytest.raises(ValueError):
        review_batch(ledger.database_url)

    def respond(*args, **kwargs):
        decision = edit(first, kind="Апельсиновый сок", unit="l", size="0.75")
        assert client.post(POST, headers=auth(), json={"edits": [decision]}).status_code == 200
        return [dict(kind="Сок", basis="liquid", certain=True)]
    monkeypatch.setattr("receipts.price_recognition._ask", respond)
    assert review_batch(ledger.database_url) == 1
    saved, = client.get(GET, headers=auth()).json()["catalogue"]
    assert saved["kind"] == "Апельсиновый сок" and saved["size"] == "0.75"
    assert review_batch(ledger.database_url) == 0


def test_review_safeguards_and_printed_counts(ledger, client):
    from receipts.price_recognition import _reviewed_fields
    from decimal import Decimal
    assert _reviewed_fields("KINDER CHOCOLATE", {"unit": "kg", "kind": "Kinder Chocolate"},
                            dict(kind="Шоколад", basis="single", certain=True)) is None
    assert _reviewed_fields("NEPOZNATO", {}, dict(kind="Предмет", basis="single")) is None
    bags = _reviewed_fields("KESE ZA SMECE 35L 30/1", {"unit": "l"},
                            dict(kind="Мешки для мусора", basis="count", certain=True))
    assert bags["size"] == Decimal(30) and bags["unit"] == "pcs"
    seed(ledger, ("Lidl", "ŠTAPIĆI ZA UŠI, 200 KOM/KOM", "1", "pcs", "2025-02-05", 400))
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO meta.price_labels (name_normalized, kind, unit)
            SELECT DISTINCT name_normalized, 'Ватные палочки', 'pcs' FROM star.f_purchase
        """)
    row, = client.get(GET, headers=auth()).json()["catalogue"]
    assert row["size"] == "200" and row["history"][0]["price"] == "2.00"


def test_model_sees_measures_without_personal_fields():
    from decimal import Decimal
    from receipts.price_recognition import _review_input
    row = dict(name_normalized="SIR", category_narrow="Сыр", quantity=Decimal("275"),
               purchase_date="2025-12-01", shop_name="Семейный", line_total=Decimal("490"))
    info = _review_input(row, dict(kind=None, unit="kg"), ("kg", Decimal("0.001")))
    assert info == dict(label="SIR", category="Сыр", measured_sale={"kg": "0.275"})
    row.update(name_normalized="SIR 2x150g", quantity=Decimal("3"))
    info = _review_input(row, dict(kind=None, unit=None), None)
    assert info["label_amounts"] == {"kg": "0.300", "pcs": "2"}
    assert "measured_sale" not in info


@pytest.mark.parametrize("name", ["TORTILJA WRAPS", "SUŠI AKI", "PANIRANI MEDALJONI"])
def test_food_without_a_reliable_count_is_not_a_single_piece(name):
    from receipts.price_recognition import _reviewed_fields
    assert _reviewed_fields(name, {}, dict(kind="Еда", basis="single", certain=True), food=True) is None


def test_container_capacity_and_source_piece_count():
    from receipts.catalogue import _attributes
    from receipts.price_recognition import _review_input
    from decimal import Decimal
    item = _attributes("PRSKALICA MINI 0.4L", dict(kind="Опрыскиватель", unit="l", size=Decimal("0.4")), None)
    assert item["unit"] == "pcs" and item["size"] == 1
    soap = _attributes("SREDSTVO ZA PRANJE POSUDA 1.5L", dict(kind="Средство для посуды", unit="l"), None)
    assert soap["unit"] == "l" and soap["size"] == Decimal("1.5")
    item = _attributes("SVEZE ML. 2.8% D3 VIT. 1.75L PET", {}, None)
    assert item["kind"] == "Sveže mleko" and item["size"] == Decimal("1.75")
    row = dict(name_normalized="KRPA 5", name_source="KRPA 5 KOM./KOM", category_narrow=None)
    assert _review_input(row, dict(kind=None, unit=None), None)["label_amounts"] == {"pcs": "5"}


def test_receipt_evidence_separates_sold_packs_from_contents_and_missing_units(client, ledger):
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipts(merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES ('Lidl', '2025-02-01T12:30:00+01:00', '655.99', '2025-02-01', '2025-02-01')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Mleko Kravica 968ml/KOM', '2', 'kom', '148', '296'),
                   (1, 2, 'Sveže mleko 3,2%/KOM', '1', 'kom', '124.99', '124.99'),
                   (1, 3, 'Luk beli/1234567', '0.138', NULL, '499.99', '69'),
                   (1, 4, 'Sok [ML]', '500', NULL, '0.2', '100'),
                   (1, 5, 'Paprika', '0.5', NULL, '140', '66')
        """)
        rebuild(db)
        db.execute("""UPDATE star.f_purchase SET category_narrow='VEGETABLES' WHERE id IN (3,5)""")
        db.execute("""INSERT INTO meta.price_labels (name_normalized, kind, unit)
                      SELECT name_normalized, 'Овощ', 'kg' FROM star.f_purchase WHERE id IN (3,5)""")
    milk, fresh, garlic, juice, discount = client.get(GET, headers=auth()).json()["catalogue"]
    assert milk["last_purchase"]["quantity"] == "2" and milk["last_purchase"]["unit"] == "kom"
    assert milk["size"] == "0.968" and milk["history"][0]["price"] == "152.89"
    assert fresh["size"] is None and fresh["last_purchase"]["unit_price"] == "124.99"
    assert garlic["last_purchase"] == dict(date="2025-02-01", quantity="0.138", unit="kg", unit_price="499.99",
                                            total="69.00", category="Овощи")
    assert garlic["weight_option"] and garlic["measured"] and garlic["size"] == "1"
    assert garlic["history"][0]["price"] == "499.99" and garlic["history"][0]["pack_price"] is None
    assert not discount["weight_option"]
    assert juice["measured"] and juice["last_purchase"]["unit"] == "ml"
    assert juice["unit"] == "l" and juice["history"][0]["price"] == "200.00"
    history = "/v1/history?month=2025-02"
    old = client.get(history, headers=auth()).json()
    assert old["entries"][0]["items"][2]["unit"] == "kg"
    assert old["entries"][0]["items"][4]["unit"] is None
    assert client.post(POST, json={"edits": [edit(garlic, size=None)]}, headers=auth()).status_code == 200
    disabled = client.get(GET, headers=auth()).json()["catalogue"][2]
    assert disabled["weight_option"] and not disabled["measured"] and disabled["history"][0]["price"] is None
    new = client.get(history, headers=auth()).json()
    assert new["revision"] != old["revision"] and new["total"] == old["total"]
    assert new["entries"][0]["items"][2]["unit"] is None
    assert client.post(POST, json={"edits": [edit(disabled, size="1")]}, headers=auth()).status_code == 200
    weighed = client.get(GET, headers=auth()).json()["catalogue"][2]
    assert weighed["measured"] and weighed["history"][0]["price"] == "499.99"
    with psycopg.connect(ledger.database_url) as db:
        assert db.execute("SELECT unit FROM stg.receipt_items WHERE id = 3").fetchone() == (None,)


def test_source_measures_and_till_quantity_are_distinct_in_recognition():
    from decimal import Decimal
    from receipts.price_recognition import _review_input
    row = dict(name_normalized="MLEKO", receipt_name="Mleko 968ml/KOM/1234567",
               category_narrow="DAIRY", source_type="receipt", receipt_unit="kom", unit="pcs",
               quantity=Decimal("2"), shop_name="Private", unit_price=Decimal(148))
    info = _review_input(row, dict(kind=None), None)
    assert info == dict(label="MLEKO", category="DAIRY", label_amounts={"l": "0.968"},
                        sale_quantity={"quantity": "2", "unit": "kom"})


def test_loose_fruit_stays_separate_from_whole_or_discounted_sales(ledger, client, monkeypatch):
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipts(merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES ('Shop', '2025-02-05T12:00:00+01:00', '277.50', '2025-02-05', '2025-02-05')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Jabuka', '1.125', NULL, '100', '112.5')
        """)
        rebuild(db)
        db.execute("UPDATE star.f_purchase SET category_narrow='FRUIT'")
        db.execute("""INSERT INTO meta.price_labels(name_normalized, kind, unit)
                      SELECT name_normalized, 'Яблоки', 'kg' FROM star.f_purchase""")
    monkeypatch.setattr("receipts.price_recognition._ask", lambda *a, **kw: pytest.fail("already known weight"))
    assert review_batch(ledger.database_url) == 0
    fruit, = client.get(GET, headers=auth()).json()["catalogue"]
    assert fruit["measured"] and fruit["last_purchase"]["unit"] == "kg"
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 2, 'Jabuka', '1', NULL, '100', '100'),
                   (1, 3, 'Jabuka', '0.5', NULL, '100', '40'),
                   (1, 4, 'Jabuka', '0.25', 'kom', '100', '25')
        """)
        rebuild(db)
        db.execute("UPDATE star.f_purchase SET category_narrow='FRUIT'")
    loose, other = client.get(GET, headers=auth()).json()["catalogue"]
    assert loose == fruit and loose["key"] != other["key"]
    assert not other["weight_option"] and not other["measured"] and len(other["history"]) == 3
    history = client.get("/v1/history?month=2025-02", headers=auth()).json()
    assert [i["unit"] for i in history["entries"][0]["items"]] == ["kg", None, None, "kom"]


def test_produce_weight_respects_printed_sizes_explicit_units_and_prior_edits():
    from decimal import Decimal
    from receipts.catalogue import _identity, produce_weights
    row = dict(id=1, name_normalized="KROMPIR", name_source="Krompir/1234567", source_type="receipt",
               category_narrow="VEGETABLES", receipt_unit=None, unit="pcs", shop_name="DIS",
               quantity=Decimal("0.994"), unit_price=Decimal("69.99"), line_total=Decimal("69.57"))

    def infer(**overrides):
        labels = {"KROMPIR": dict(kind="Картофель", unit="kg")}
        return produce_weights(None, [row | overrides], labels=labels, settings={})

    assert infer()[1][1]
    assert not infer(receipt_name="Krompir 500g")
    assert not infer(receipt_unit="pcs")
    assert not infer(unit_price=None)
    assert not infer(category_narrow="MEAT")
    assert not infer(source_type="manual")
    assert not infer(line_total=Decimal("69.56"))
    assert not infer(name_normalized="UNKNOWN")
    old_key = _identity(row)[0]
    settings = {old_key: dict(kind="Картофель", unit="pcs", size=Decimal(1))}
    assert not produce_weights(None, [row], labels={}, settings=settings)


def test_last_purchase_uses_receipt_or_payment_date_regardless_of_import_and_rebuild(ledger, client):
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipts(merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES ('Shop', '2025-01-01', '120', '2025-02-05 11:50+01', '2025-02-05'),
                   ('Shop', '2025-02-02', '135', '2025-02-03 11:30+01', '2025-02-06')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Mleko', '1', 'kom', '120', '120'), (2, 1, 'Mleko', '1', 'kom', '135', '135')
        """)
        db.execute("""
            INSERT INTO stg.input_entries(merchant_name_source, product_name_source, quantity, unit,
                purchase_date, created_at, cost) VALUES ('Shop', 'Caj', '1', 'pcs', '2025-01-30', '2025-02-07 12:00+01', 100)
        """)
        rebuild(db)
    items = client.get(GET, headers=auth()).json()["catalogue"]
    milk, tea = items
    assert all("added_at" not in item for item in items)
    assert milk["last_purchase"]["date"] == milk["history"][-1]["date"] == "2025-02-02"
    assert milk["last_purchase"]["total"] == "135.00"
    assert tea["last_purchase"]["date"] == "2025-01-30"
    january = client.get("/v1/history?month=2025-01", headers=auth()).json()["entries"]
    assert january[0]["purchased"] == january[0]["purchased_source"] == "2025-01-30"
    assert january[1]["purchased"].startswith("2025-01-01")
    with psycopg.connect(ledger.database_url) as db:
        rebuild(db)
    assert client.get(GET, headers=auth()).json()["catalogue"] == items


def test_visibility_shared_between_members_without_affecting_prices_or_edits(ledger, verifier):
    from datetime import datetime
    from psycopg.conninfo import make_conninfo
    from receipts.family import FamilyLedger
    seed(ledger, ("Shop", "Mleko", "1", "pcs", "2025-01-04", 120),
         ("Other", "Mleko", "2", "pcs", "2025-02-04", 300),
         ("Other", "Mleko 1L", "1", "pcs", "2025-02-04", 120))
    initialize(ledger.database_url, api_password="test-api", backup_password="test-backup")
    api = FamilyLedger(make_conninfo(ledger.database_url, user="family_api", password="test-api"))
    client = TestClient(make_app(api, verifier, KEYS))
    url = "/v1/prices/visibility"
    report = GET + "&include_hidden=true"
    before = client.get(report, headers=auth()).json()
    item, other, done = before["catalogue"]
    change = {"key": item["key"], "hidden": True}
    assert client.post(url, json=change).status_code == 401
    for invalid in [dict(change, hidden="no"), dict(change, key=""), dict(change, size="123")]:
        assert client.post(url, json=invalid, headers=auth()).status_code == 422
    for key in ["0"*64, done["key"]]:
        assert client.post(url, json=dict(change, key=key), headers=auth()).status_code == 409
    saved = client.post(url, json=change, headers=auth()).json()
    hidden_at = datetime.fromisoformat(saved["hidden_at"])
    assert hidden_at.utcoffset() is not None
    assert saved == dict(change, hidden_at=hidden_at.isoformat())
    assert client.post(url, json=change, headers=auth("Саша")).json() == saved
    with psycopg.connect(ledger.database_url) as db:
        assert db.execute("SELECT hidden_at FROM meta.price_hidden").fetchone()[0] == hidden_at
        assert db.execute("SELECT count(*) FROM meta.price_settings").fetchone()[0] == 0
        rebuild(db)
    initialize(ledger.database_url)
    after = client.get(report, headers=auth("Саша")).json()
    assert after == dict(before, catalogue=[dict(item, hidden=True, hidden_at=saved["hidden_at"]), other, done])
    assert client.get(GET, headers=auth()).json()["catalogue"] == [other, done]
    for _ in range(2):
        assert client.post(url, json=dict(change, hidden=False), headers=auth("Саша")).status_code == 200
    assert client.get(report, headers=auth()).json() == before
    again = client.post(url, json=change, headers=auth()).json()
    assert datetime.fromisoformat(again["hidden_at"]) > hidden_at
    assert client.post(POST, json={"edits": [edit(item, size="1")]}, headers=auth()).status_code == 200
    resolved = client.get(GET, headers=auth()).json()["catalogue"][0]
    assert not resolved["hidden"] and "hidden_at" not in resolved and resolved["history"][0]["price"] == "120.00"


def test_receipt_links_keep_line_ids_across_shops_manual_ids_and_sizes(client, ledger):
    seed(ledger, ("Lidl", "Kinder Čokolada 100G", "1", "pcs", "2024-06-10", 160),
         ("Maxi", "Kinder Chocolate 150g", "1", "pcs", "2025-02-04", 270))
    with psycopg.connect(ledger.database_url) as db:
        db.execute("""
            INSERT INTO stg.receipts(id, merchant_name_source, receipt_datetime, gross_total, first_seen_at, last_seen_at)
            VALUES (1, 'DIS', '2025-02-05T12:00:00+01:00', '815', '2025-02-05', '2025-02-05')
        """)
        db.execute("""
            INSERT INTO stg.receipt_items(receipt_id, position, name_source, quantity, unit, unit_price, line_total)
            VALUES (1, 1, 'Cokolada Ferrero Kinder 100g/KOM', '1', 'kom', '175', '175'),
                   (1, 2, 'Cokolada Ferrero Kinder 100g/KOM', '2', 'kom', '175', '350'),
                   (1, 3, 'Pepsi Max 1,5l/L', '1', 'pcs', '145', '145'),
                   (1, 4, 'Pepsi Max 1.5l/l', '1', 'pcs', '145', '145')
        """)
        rebuild(db)
    manual, large, small, cola, other = client.get(GET, headers=auth()).json()["catalogue"]
    assert manual["receipt_group"] == small["receipt_group"] != large["receipt_group"]
    assert manual["key"] != small["key"]
    assert manual["history"][0]["manual"] and manual["history"][0]["item_id"] == 1
    assert [(p["manual"], p["receipt_id"], p["item_id"], p["total"]) for p in small["history"]] == [
        (False, 1, 1, "175.00"), (False, 1, 2, "350.00")]
    assert cola["receipt_group"] == other["receipt_group"]
    for bottle in (cola, other):
        assert not bottle["measured"] and bottle["size"] == "1.5"
        point, = bottle["history"]
        assert point["price"] == "96.67" and point["pack_price"] == "145.00"
    history = client.get("/v1/history?month=2025-02", headers=auth()).json()
    receipt = next(row for row in history["entries"] if not row["manual"])
    assert [line["id"] for line in receipt["items"]] == [1, 2, 3, 4]
    assert receipt["amount"] == "815" and receipt["items"][-1]["unit"] == "pcs"


def test_receipt_group_excludes_unrelated_sizes_brands_and_unknown_packs():
    from receipts.catalogue import _receipt_group
    attrs = dict(name="Sok 1000ml", kind="Сок", brand="A", variant="яблоко",
                 unit="l", size="1", measured=False, key="shop1")

    def identity(**changes):
        return _receipt_group(attrs | changes)

    assert identity() == identity(key="shop2", name="SOK 1 L", group="Любимые")
    for change in (dict(size="0.5"), dict(unit="kg"), dict(name="Sok 2x500ml"),
                   dict(brand="B"), dict(variant="груша"), dict(measured=True), dict(name="Sok Light 1L")):
        assert identity() != identity(**change)
    assert identity(size=None) != identity(size=None, key="shop2")


def test_store_aliases_do_not_expand_to_every_product_in_the_category():
    from receipts.catalogue import _receipt_group

    def milk(name, **fields):
        product = dict(name=name, kind="Mleko", brand="Zdravo", variant="длительного хранения · 2%",
                       unit="l", size="1", measured=False, key="a")
        return _receipt_group(product | fields)

    first = milk("IML.MLEKO TR.ZDRAVO SUB.2% 1L")
    assert first == milk("ZDRAVO TRAJNO MLEKO 2%1L IMLEK", key="b")
    assert first != milk("ZDRAVO TRAJNO MLEKO 2% 2x500ml")
    assert first != milk("Mleko 1L", variant="3,2%")
    assert first != milk("Mleko 1L", kind="Sveže mleko")
    assert first != milk("Mleko BIO 2% 1L")
