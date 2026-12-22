"""Use the bot's published dimensions, retaining original lines and exact RSD values."""
from decimal import Decimal

from .warehouse import _merchant_display, _name_without_code

LABELS = {
    "BEVERAGES": "Напитки", "CLOTHING": "Одежда", "DIGITAL SERVICES": "Цифровые сервисы",
    "ELECTRONICS": "Электроника", "FOOD": "Продукты", "FOOD SERVICE": "Питание вне дома",
    "HOME": "Дом", "HOME IMPROVEMENT": "Ремонт", "HOUSEHOLD": "Бытовые товары",
    "OFFICE": "Офис", "OTHER": "Прочее", "PERSONAL CARE": "Личная гигиена",
    "SPORTS": "Спорт", "TRANSPORT": "Транспорт", "TRAVEL": "Путешествия",
    "ALCOHOL": "Алкоголь", "APPLIANCES": "Бытовая техника", "BAKERY": "Хлеб и выпечка",
    "BATHROOM ACCESSORIES": "Для ванной", "CLEANING": "Уборка",
    "CLOTHING AND ACCESSORIES": "Одежда и аксессуары", "COFFEE AND TEA": "Кофе и чай",
    "CONDIMENTS": "Приправы и соусы", "DAIRY": "Молочные продукты", "DESSERTS": "Десерты",
    "EGGS": "Яйца", "FISH": "Рыба", "FITNESS EQUIPMENT": "Спортинвентарь",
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
        SELECT id, shop_name FROM star.d_slipapp_reciept WHERE id = ANY(%s)
    """, (receipts,))}
    # IDs are unique only within a source. The two primary key sequences overlap.
    purchases = {(p["source_type"], p["id"]): p for p in db.execute("""
        SELECT id, source_type, shop_name, name_normalized, unit, category_wide, category_narrow
        FROM star.f_purchase
        WHERE (source_type = 'slipapp' AND receipt_id = ANY(%s))
           OR (source_type = 'tg' AND id = ANY(%s))
    """, (receipts, manual))}
    for row in rows:
        source = "tg" if row["manual"] else "slipapp"
        row["shop_source"] = row["shop"]
        shop = None if row["manual"] else shops.get(row["id"])
        row["pending"] = not row["manual"] and row["id"] not in shops
        for item in row["items"]:
            purchase = purchases.get((source, item.pop("source_id")))
            # dbt intentionally omits free receipt lines. They never block completion.
            zero = not row["manual"] and Decimal(item["amount"] or "0") == 0
            item["pending"] = purchase is None and not zero
            row["pending"] |= item["pending"]
            p = purchase or {}
            shop = shop or p.get("shop_name")
            item["name_source"] = item["name"]
            item["name"] = p.get("name_normalized") or _name_without_code(item["name"]) or item["name"]
            item["unit"] = p.get("unit") or item["unit"]
            wide, narrow = p.get("category_wide"), p.get("category_narrow")
            item["category"] = legacy_category(wide, narrow)
            if purchase:
                item["category_wide"] = LABELS.get(wide, "Прочее")
                item["category_narrow"] = LABELS.get(narrow, "Прочее")
        row["shop"] = shop or _merchant_display(row["shop"]) or row["shop"]
