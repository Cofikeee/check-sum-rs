"""Use published dimensions, retaining original lines and exact RSD values."""
from decimal import Decimal

from .catalogue import produce_weights
from .normalize import _merchant_display, _name_without_code
from .packaging import receipt_unit

LABELS = {
    "BEVERAGES": "Напитки", "CLOTHING": "Одежда", "DIGITAL SERVICES": "Цифровые сервисы",
    "ELECTRONICS": "Электроника", "FOOD": "Продукты", "FOOD SERVICE": "Питание вне дома",
    "HEALTH": "Здоровье", "HOME": "Дом", "HOME IMPROVEMENT": "Ремонт", "HOUSEHOLD": "Бытовые товары",
    "OFFICE": "Офис", "OTHER": "Прочее", "PERSONAL CARE": "Личная гигиена",
    "SPORTS": "Спорт", "TRANSPORT": "Транспорт", "TRAVEL": "Путешествия",
    "ALCOHOL": "Алкоголь", "APPLIANCES": "Бытовая техника", "BAKERY": "Хлеб и выпечка",
    "BATHROOM ACCESSORIES": "Для ванной", "CLEANING": "Уборка",
    "CLOTHING AND ACCESSORIES": "Одежда и аксессуары", "COFFEE AND TEA": "Кофе и чай",
    "CONDIMENTS": "Приправы и соусы", "DAIRY": "Молочные продукты", "DESSERTS": "Десерты",
    "EGGS": "Яйца", "FISH": "Рыба", "FITNESS EQUIPMENT": "Спортинвентарь",
    "MEDICINE": "Лекарства", "FEMININE HYGIENE": "Женская гигиена",
    "FUEL": "Топливо", "FLOWERS AND PLANTS": "Цветы и растения", "FOOD DELIVERY": "Доставка еды",
    "FOOTWEAR": "Обувь", "FRUIT": "Фрукты", "FURNITURE": "Мебель",
    "GRAINS AND PASTA": "Крупы и макароны", "HAIR CARE": "Уход за волосами",
    "HOME ACCESSORIES": "Аксессуары для дома", "HOME TEXTILES": "Домашний текстиль",
    "KITCHENWARE": "Посуда и кухня", "LAUNDRY": "Стирка", "LEGUMES": "Бобовые",
    "MEAT": "Мясо", "NUTS AND SEEDS": "Орехи и семечки", "ORAL CARE": "Уход за полостью рта",
    "PANTRY": "Бакалея", "PAPER GOODS": "Бумажные изделия", "PREPARED FOOD": "Готовая еда",
    "PUBLIC TRANSPORT": "Общественный транспорт", "RIDE HAILING": "Такси", "SHAVING": "Бритьё",
    "SKIN AND BODY CARE": "Уход за кожей и телом", "SOFT DRINKS": "Безалкогольные напитки",
    "STATIONERY": "Канцелярия", "SUBSCRIPTION": "Подписки", "SWEETS AND SNACKS": "Сладости и снеки",
    "TOOLS AND SUPPLIES": "Инструменты и материалы", "TRAVEL SERVICES": "Туристические услуги",
    "VEGETABLES": "Овощи", "WATER": "Вода",
}


def legacy_category(wide, narrow):
    """Keep the original Android clients' smaller set of category keys."""
    if narrow in {"DAIRY", "BAKERY", "MEAT", "VEGETABLES", "FRUIT", "PREPARED FOOD"}:
        return narrow.lower().replace(" ", "_")
    if narrow in {"SWEETS AND SNACKS", "DESSERTS", "NUTS AND SEEDS"}:
        return "snacks"
    return {"BEVERAGES": "beverages", "PERSONAL CARE": "personal_care",
            "HOME": "household", "HOUSEHOLD": "household", "FOOD SERVICE": "prepared_food"}.get(wide, "other")


def enrich_history(db, rows):
    receipts = [r["id"] for r in rows if not r["manual"]]
    manual = [r["id"] for r in rows if r["manual"]]
    shops = {r["id"]: r["shop_name"] for r in db.execute("""
        SELECT id, shop_name FROM star.d_receipt WHERE id = ANY(%s)
    """, (receipts,))}
    # IDs are unique only within a source. The two primary key sequences overlap.
    purchases = {(p["source_type"], p["id"]): p for p in db.execute("""
        SELECT id, source_type, shop_name, name_normalized, unit, category_wide, category_narrow
        FROM star.f_purchase
        WHERE (source_type = 'receipt' AND receipt_id = ANY(%s))
           OR (source_type = 'manual' AND id = ANY(%s))
    """, (receipts, manual))}
    # A newly remembered category should be visible even before the next refresh.
    rules = {_name_without_code(r["name_normalized"]): (r["category_wide"], r["category_narrow"])
             for r in db.execute("""
                 SELECT name_normalized, category_wide, category_narrow
                 FROM meta.category_overrides ORDER BY updated_at, name_normalized DESC
             """)}
    candidates = []
    by_id = {}
    for row in rows:
        source = "manual" if row["manual"] else "receipt"
        shop = row.pop("shop_edit") or (None if row["manual"] else shops.get(row["id"]))
        row["pending"] = row.pop("edit_pending") or (not row["manual"] and row["id"] not in shops)
        for item in row["items"]:
            purchase = purchases.get((source, item["id"]))
            # Analytics omit free receipt lines. They never block completion.
            zero = not row["manual"] and Decimal(item["amount"] or "0") == 0
            item["pending"] = purchase is None and not zero
            row["pending"] |= item["pending"]
            p = purchase or {}
            shop = shop or p.get("shop_name")
            edited = item.pop("name_edit")
            key = _name_without_code(edited or item["name_source"])
            item["name"] = edited or p.get("name_normalized") or key or item["name_source"]
            if row["manual"]:
                item["unit"] = p.get("unit") or item["unit"]
            else:
                item["unit"] = receipt_unit(item["name_source"] or "", item["unit"])
            if item["category_id"]:
                wide, narrow = item["category_id"].split("/")
            else:
                wide, narrow = rules.get(key, (p.get("category_wide"), p.get("category_narrow")))
                if wide and narrow:
                    item["category_id"] = f"{wide}/{narrow}"
            if (purchase and not row["manual"] and not item["unit"] and narrow in {"FRUIT", "VEGETABLES"}
                    and item["price"] and item["amount"]):
                candidates.append(dict(p, name_source=item["name_source"], receipt_unit=None, category_narrow=narrow,
                                       quantity=item["quantity_value"], unit_price=Decimal(item["price"]),
                                       line_total=Decimal(item["amount"])))
                by_id[item["id"]] = item
            item["category"] = legacy_category(wide, narrow)
            if purchase or item["category_id"]:
                item["category_wide"] = LABELS.get(wide, "Прочее")
                item["category_narrow"] = LABELS.get(narrow, "Прочее")
        row["shop"] = shop or _merchant_display(row["shop_source"]) or row["shop_source"]
    for item_id, (_, weighed) in produce_weights(db, candidates).items():
        if weighed:
            by_id[item_id]["unit"] = "kg"
