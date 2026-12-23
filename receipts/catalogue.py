"""Per-product comparison attributes, separate from spending categories and inflation."""
from decimal import Decimal, ROUND_HALF_UP
from hashlib import sha256
import json
import re
from typing import Annotated, Literal
from unicodedata import normalize

from fastapi import HTTPException
from pydantic import BaseModel, ConfigDict, Field, field_validator, model_validator

from .packaging import labelled_in_grams, measured_unit, package_size, receipt_unit, source_count, without_pack_measure

CENT = Decimal("0.01")
Label = Annotated[str, Field(max_length=80)]
Unit = Literal["kg", "l", "pcs"]
_FIELDS = ("kind", "brand", "variant", "group", "unit", "size")
# A manual change and an arriving recognition result must not race. Neither
# performs a network operation while holding this transaction-scoped lock.
WRITE_LOCK = 7358111


class ProductVisibility(BaseModel):
    model_config = ConfigDict(extra="forbid")
    key: str = Field(pattern=r"^[0-9a-f]{64}$")
    hidden: bool = Field(strict=True)


class ProductEdit(BaseModel):
    model_config = ConfigDict(extra="forbid")
    key: str = Field(pattern=r"^[0-9a-f]{64}$")
    version: int = Field(strict=True, ge=0, lt=2**63-1)
    kind: Label | None = None
    brand: Label | None = None
    variant: Label | None = None
    group: Label | None = None
    unit: Unit | None = None
    size: Decimal | None = Field(default=None, gt=0, le=100000, decimal_places=6)

    @field_validator(*_FIELDS, mode="before")
    @classmethod
    def text(cls, value):
        if isinstance(value, str):
            if "\x00" in value:
                raise ValueError("Недопустимый символ")
            return " ".join(normalize("NFC", value).split()) or None
        return value

    @model_validator(mode="after")
    def validate_patch(self):
        if not self.model_fields_set.intersection(_FIELDS):
            raise ValueError("Нет изменений")
        return self


class CatalogueEdits(BaseModel):
    model_config = ConfigDict(extra="forbid")
    edits: list[ProductEdit] = Field(min_length=1, max_length=100)

    @model_validator(mode="after")
    def unique(self):
        if len({item.key for item in self.edits}) != len(self.edits):
            raise ValueError("Товар указан дважды")
        return self


def _money(value):
    return str(value.quantize(CENT, rounding=ROUND_HALF_UP))


def _size(value):
    return format(value.normalize(), "f") if value is not None else None


def _sold_unit(row):
    if row["source_type"] == "receipt":
        return receipt_unit(row.get("receipt_name") or row["name_source"] or "", row.get("receipt_unit", row["unit"]))
    return row["unit"]


def _printed_amounts(row):
    """Recover measures hidden by cleaning or a shorter display name."""
    name = row["name_normalized"]
    raw = row.get("receipt_name") or row.get("name_source") or ""
    amounts = {unit: n for unit in ("kg", "l", "pcs") if (n := package_size(name, unit))}
    if not ("kg" in amounts or "l" in amounts):
        for unit in ("kg", "l"):
            if (n := package_size(raw, unit)) and n <= 100000 and n.normalize().as_tuple().exponent >= -6:
                amounts[unit] = n
    if count := source_count(raw):
        amounts["pcs"] = count
    return amounts


def _last_purchase(row, weighed):
    from .family_analytics import LABELS

    unit_price = row["unit_price"]
    return dict(quantity=_size(row["quantity"]), unit="kg" if weighed else _sold_unit(row),
                unit_price=_money(unit_price) if unit_price is not None else None,
                total=_money(row["line_total"]), category=LABELS.get(row["category_narrow"]))


def _possible_weight(row):
    if row["source_type"] != "receipt" or row["category_narrow"] not in {"FRUIT", "VEGETABLES"}:
        return False
    quantity, price, total = row["quantity"], row["unit_price"], row["line_total"]
    return (all(x is not None and x.is_finite() and x > 0 for x in (quantity, price, total))
            and quantity != quantity.to_integral_value() and not _sold_unit(row)
            and (price * quantity).quantize(CENT, rounding=ROUND_HALF_UP) == total
            and not _printed_amounts(row))


def _product_key(row, sale):
    # Historical manual lines may have no shop-specific surrogate id.
    parts = [row["shop_name"] or "", row["name_normalized"], sale]
    return sha256(json.dumps(parts, ensure_ascii=False).encode()).hexdigest()


def _identity(row):
    measure = measured_unit(_sold_unit(row) or "")
    return _product_key(row, measure[0] if measure else "pack"), measure


def produce_weights(db, rows, *, labels=None, settings=None):
    """Receipt item id -> (catalogue key, kg enabled). No raw receipt is rewritten."""
    candidates = [r for r in rows if r["name_normalized"] and _possible_weight(r)]
    if not candidates:
        return {}
    if labels is None:
        names = list({r["name_normalized"] for r in candidates})
        labels = {r["name_normalized"]: r for r in db.execute(
            "SELECT * FROM meta.price_labels WHERE name_normalized = ANY(%s)", (names,))}
    if settings is None:
        settings = {r["product_key"]: r for r in db.execute("SELECT * FROM meta.price_settings")}
    choices = {}
    for row in candidates:
        # Split inferred weight from whole/pack sales of the same item. Retain
        # overrides from the previous editor, which stored them under "pack".
        key = _product_key(row, "produce")
        old_key = _product_key(row, "pack")
        custom = settings.get(key) or settings.get(old_key)
        name = row["name_normalized"]
        fields = custom or _attributes(name, labels.get(name, {}), None)
        if fields["unit"] != "kg" or (not fields["kind"] and not custom):
            continue
        if fields["size"] is None or (custom and fields["size"] == 1):
            # A manually cleared size explicitly disables this inference.
            choices[row["id"]] = (key, not custom or fields["size"] == 1)
    return choices


def comparable(row, today):
    qty, amount, day = row["quantity"], row["line_total"], row["purchase_date"]
    return (row["has_product"] and row["name_normalized"] and day and day <= today
            and qty and qty.is_finite() and qty > 0 and amount and amount.is_finite() and amount > 0
            and (measured_unit(row["unit"] or "") or (row["unit"] or "").strip().upper().rstrip(".") in
                 {"PCS", "PC", "KOM", "KOMADA", "КОМ", "ШТ", "PACK", "PAK", "PAKET", "SET"}))


_SPICES = {
    "KECAP": "Кетчуп", "KETCHUP": "Кетчуп", "SENF": "Горчица", "HUMUS": "Хумус",
    "KORNISONI": "Корнишоны", "BIBER": "Перец чёрный", "BOSILJAK": "Базилик",
    "SIRCE": "Уксус", "PAPRIKA": "Паприка", "MIRODJIJA": "Укроп", "PERSUN": "Петрушка",
    "SO": "Соль", "SOJA": "Соевый соус", "OSTRIGA": "Устричный соус",
}
_FALLBACK_TYPES = (
    (r"\bSAMP(?:ON)?\b", "Шампунь", "l"),
    (r"\bBALZAM[ /]+(?:ZA )?KOSU", "Бальзам для волос", "l"),
    (r"\bTECNI SAPUN\b", "Жидкое мыло", "l"),
    (r"\bTOALET(?:NI)? PAPI", "Туалетная бумага", "pcs"),
    (r"\bUBRUS\b", "Бумажные полотенца", "pcs"),
    (r"\bSUN(?:DJ|Đ)ER\b", "Губки", "pcs"),
    (r"\bSRED(?:STVO|\.)\s*ZA SUD", "Средство для мытья посуды", "l"),
    (r"\bSUPA\b", "Суп", "kg"),
    (r"\b(?:COCA[ -]?COLA|PEPSI|COLA)\b", "Кола", "l"),
    (r"\b(?:ICE TEA|LEDENI CAJ)\b", "Холодный чай", "l"),
    (r"\b(?:RED BULL|ENERGETSKO PICE)\b", "Энергетический напиток", "l"),
    (r"\b(?:SCHWEP+S|SCHWEPPES)\b", "Тоник", "l"),
    (r"\bSOK OD POMORAN", "Апельсиновый сок", "l"),
)
_MILK = {"молоко", "mleko", "sveže mleko", "sveze mleko", "молоко длительного хранения", "молоко свежее", "свежее молоко",
         "молоко ультрапастеризованное", "ультрапастеризованное молоко",
         "коровье молоко", "молоко коровье", "молоко пастеризованное", "пастеризованное молоко"}


_LONG_LIFE = {"UHT", "DUGOTRAJ", "DUGOTRAJNO", "TRAJNO", "DUG", "TR", "ДУГОТРАЈНО"}


def _milk_kind(search, tokens, kind):
    milk = (kind or "").casefold()
    named = tokens & {"MLEKO", "МЛЕКО", "МОЛОКО", "MILK"} or re.search(r"\bSVEZE ML\.", search)
    if milk not in _MILK and (kind or not named):
        return None
    if re.search(r"\b(?:KISELO|POWDER|COKOLAD\w*|CHOCOLATE|KOKOS\w*|SOJ\w*|BADEM\w*|OVS\w*|"
                 r"CONDENSED|U PRAHU|BEZ LAKTOZE|LACTOSE|КОКОС\w*|СГУЩ\w*|ШОКОЛАД\w*|БЕЗЛАКТОЗ\w*|"
                 r"КИСЕЛО|БЕЗ ЛАКТОЗЕ|ОВС\w*|СОЕВ\w*|МИНДАЛЬ\w*|OAT|ALMOND|SOY|COCONUT)\b", search):
        return None
    fresh = tokens & {"SVEZE", "SV", "СВЕЖЕ", "СВ", "СВЕЖЕЕ", "FRESH"} or milk in {
        "молоко свежее", "свежее молоко", "sveže mleko", "sveze mleko"}
    return "Sveže mleko" if fresh and not tokens & _LONG_LIFE else "Mleko"


def _milk_label(name, kind):
    search = normalize("NFC", name.upper()).translate(str.maketrans("ČĆŠŽ", "CCSZ"))
    tokens = set(re.findall(r"[A-ZА-ЯЈ]+", search))
    return search, tokens, _milk_kind(search, tokens, kind)


def _attributes(name, label, measure):
    """Resolve common Serbian aliases without relying on the model for arithmetic."""
    kind, brand, variant, unit = (label.get(k) for k in ("kind", "brand", "variant", "unit"))
    search, tokens, milk = _milk_label(name, kind)
    if milk:
        kind, unit = milk, "l"
        for token, alias in (("KRAVICA", "Moja Kravica"), ("ZDRAVO", "Zdravo"), ("SUBOTICA", "Subotica"),
                             ("MAXI", "Maxi"), ("PILOS", "Pilos"), ("IMLEK", "Imlek")):
            if token in tokens:
                brand = alias
                break
        details = []
        if tokens & _LONG_LIFE:
            details.append("длительного хранения")
        fat = re.search(r"(\d+(?:[.,]\d+)?)\s*%", name)
        if fat:
            details.append(fat[1].replace(".", ",") + "%")
        if "D3" in search:
            details.append("D3")
        variant = " · ".join(details) or None
    elif re.search(r"^(JAJA|ЯЙЦА|EGGS)\b", search) and (not kind or "яйц" in kind.casefold()):
        kind, unit = "Яйца", "pcs"
    elif re.fullmatch(r"(?:PARADAJZ|ТОМАТЫ|ПОМИДОРЫ)(?: KG)?", search):
        kind, unit = "Помидоры", "kg"
    elif kind in {"Кондимент", "Приправа", "Соус", "Специи", "Приправы"}:
        kind = next((value for token, value in _SPICES.items() if token in tokens), None)
    elif kind == "Кофе в капсулах":
        unit = "pcs"
    elif kind in {"Вода", "Вода негазированная", "Вода минеральная", "Минеральная вода",
                  "Негазированная вода", "Вода газированная", "Газированная вода"}:
        if "минеральная" in kind.casefold():
            variant = variant or "минеральная"
        if tokens & {"NEGAZIRANA", "NEGAZ", "NG"}:
            variant = "негазированная"
        kind, unit = "Вода", "l"
    if not kind or kind in {"PREPARED FOOD", "SOFT DRINKS"}:
        kind = None
        for pattern, product_type, base_unit in _FALLBACK_TYPES:
            if re.search(pattern, search):
                kind, unit = product_type, base_unit
                break
    if not brand and kind:
        for token in ("PILOS", "MAXI", "PREMIA", "DOBRO", "BALEA", "ALVERDE", "FAIRY", "ZEWA", "VICHY"):
            if token in tokens:
                brand = token.title()
                break
    # Litres printed on empty containers describe their capacity.
    if (unit == "l" and kind and
            re.match(r"(?:(?:KERAMICKA|KVADRATNA) )?(?:FLASICA ZA VODU|SOLJA|CINIJA|POSUDA|PRSKALICA)\b", search)):
        unit = "pcs"
        label = dict(label, single_piece=True)
    if re.search(r"(?:^|[ ,])KOMAD$", search):
        unit = "pcs"
        label = dict(label, single_piece=True)
    chocolate = bool(re.fullmatch(
        r"(?:COKOLADA (?:FERRERO )?KINDER|KINDER (?:COKOLADA|CHOCOLATE))"
        r"(?:\s+(?:T\s*\d+|\d+(?:[.,]\d+)?\s*(?:KG|GR|G|КГ|ГР|Г)|FER|FERRERO))*", search))
    if chocolate:
        kind, brand, variant, unit = "Kinder Chocolate", "Kinder", None, "kg"
    elif re.search(r"\bKINDER\s+(SURPRISE|IZNENADJENJE|СЮРПРИЗ)\b", search):
        kind, brand, unit = "Kinder Surprise", "Kinder", "pcs"
    if measure:
        return dict(kind=kind, brand=brand, variant=variant, unit=measure[0], size=Decimal(1))
    # A net weight takes precedence over a classifier's guessed piece count.
    # Manual settings bypass this path entirely.
    weight = package_size(name, "kg")
    if weight and (chocolate or labelled_in_grams(name)):
        unit = "kg"
    elif chocolate and package_size(name, "pcs", allow_bare_count=True):
        unit = "pcs"
    if not unit and not label:
        for candidate in ("l", "kg", "pcs"):
            if package_size(name, candidate):
                unit = candidate
                break
    bare = kind in {"Яйца", "Kinder Chocolate", "Kinder Surprise", "Кофе в капсулах",
                    "Туалетная бумага", "Бумажные полотенца", "Губки"}
    size = weight if unit == "kg" else package_size(name, unit, allow_bare_count=bare) if unit else None
    if size is None and label.get("unit") == unit:
        size = label.get("size")
    if unit == "pcs" and size is None and label.get("single_piece") and not chocolate and kind != "Яйца":
        # A missing count on a multipack is not a single piece.
        if not re.search(r"\d+\s*[XХ×*/+]\s*\d+|\d+\s*(?:PCS|KOM|ШТ)|\bPACK\b", search):
            size = Decimal(1)
    if size is not None and (not 0 < size <= 100000 or size.normalize().as_tuple().exponent < -6):
        size = None
    return dict(kind=kind, brand=brand, variant=variant, unit=unit, size=size)


def _receipt_group(product):
    """A retail variant across shops, independent of comparison groups and filters."""
    unit, size = product["unit"], product["size"]
    if not unit or not size:
        return product["key"]  # Unknown packs cannot reliably match across shops.
    name, kind, brand, variant = (product[k] or "" for k in ("name", "kind", "brand", "variant"))
    if not product["measured"]:
        name = without_pack_measure(name, unit, Decimal(size))
    name = normalize("NFC", name.upper()).translate(str.maketrans("ČĆŠŽ", "CCSZ"))
    name = " ".join(re.sub(r"(?<=\d),(?=\d)", ".", name).split())
    # Only established aliases may override the label. Kind + brand alone
    # would also join different flavours sold in the same package.
    if kind == "Kinder Chocolate" and brand == "Kinder" and re.fullmatch(
            r"(?:COKOLADA (?:FERRERO )?KINDER|KINDER (?:COKOLADA|CHOCOLATE))(?: (?:T\s*\d+|FER|FERRERO))*", name):
        name = "KINDER CHOCOLATE"
    elif (kind in {"Mleko", "Sveže mleko"} and brand and "%" in variant
          and not package_size(name, unit) and not re.search(r"\b(?:BIO|ORGANIC|BARISTA)\b", name)):
        name = kind
    elif re.fullmatch(r"(?:SOK )?PEPSI", name) and variant in {"", "сок"}:
        name, variant = "PEPSI", ""
    elif (variant in {"", "чили", "рёбрастые чили"}
          and re.fullmatch(r"(?:CIPS REBRASTI CH?ILI CHIPSY|CHIPSY REBRASTI CH?ILI(?: /\d+)?)", name)):
        name, variant = "CHIPSY REBRASTI CILI", ""
    parts = [name, kind.casefold(), brand.casefold(), variant.casefold(), unit, size, product["measured"]]
    return sha256(json.dumps(parts, ensure_ascii=False).encode()).hexdigest()


def catalogue(db, rows, today):
    labels = {r["name_normalized"]: r for r in db.execute("SELECT * FROM meta.price_labels")}
    settings = {r["product_key"]: r for r in db.execute("SELECT * FROM meta.price_settings")}
    hidden = {r["product_key"]: r["hidden_at"] for r in db.execute(
        "SELECT product_key, hidden_at FROM meta.price_hidden")}
    products = {}
    per_hundred = set()
    rows = [row for row in rows if comparable(row, today)]
    choices = produce_weights(db, rows, labels=labels, settings=settings)
    entries = []
    for row in rows:
        key, measure = _identity(row)
        choice = choices.get(row["id"]) if row["source_type"] == "receipt" else None
        entries.append((row, choice[0] if choice else key, measure, choice))
    # One shorter name can cover several different original labels. Never
    # apply a conflicting pack size to the entire history of that name.
    printed = {}
    for row, key, measure, choice in entries:
        if measure or choice or key in settings:
            continue
        for unit, amount in _printed_amounts(row).items():
            printed.setdefault((key, unit), set()).add(amount)
    for row, key, measure, choice in entries:
        weighed = choice is not None and choice[1]
        if key not in products:
            name = row["name_normalized"]
            label = labels.get(name)
            custom = settings.get(key)
            if choice and not custom:
                custom = settings.get(_product_key(row, "pack"))
            if custom:
                fields = {k: custom[k] for k in ("kind", "brand", "variant", "unit", "size")}
                # Older edits stored a snapshot of the generic milk type, even if
                # only the size changed. Preserve the family's actual sizes/groups.
                if fields["kind"] == "Молоко" and fields["unit"] == "l":
                    milk = _milk_label(name, None)[2]
                    if milk:
                        fields["kind"] = milk
                        if milk == "Sveže mleko":
                            fields["variant"] = re.sub(r"^свежее(?: · |$)", "", fields["variant"] or "") or None
                fields["group"] = custom["group_name"]
                version = custom["version"]
            else:
                fields = _attributes(name, label or {}, measure)
                sizes = printed.get((key, fields["unit"]))
                if sizes:
                    fields["size"] = next(iter(sizes)) if len(sizes) == 1 else None
                fields["group"] = None
                version = 0 if label is None else label["version"]
            fields["size"] = "1" if weighed else _size(fields["size"])
            products[key] = dict(key=key, name=name, shop=row["shop_name"] or "Без магазина",
                                 version=version, measured=bool(measure) or weighed,
                                 weight_option=choice is not None, history=[], added_at=None, **fields)
        product = products[key]
        # Purchase dates can be backdated. Track the first actual import of this variant.
        if row["added_at"] and (not product["added_at"] or row["added_at"] < product["added_at"]):
            product["added_at"] = row["added_at"]
        product["last_purchase"] = _last_purchase(row, weighed)
        sold = row["quantity"]
        cost = row["line_total"]
        size = product["size"]
        amount = sold * measure[1] if measure else sold * Decimal(size) if size else None
        # The receipt total is rounded. For validated loose produce the
        # printed rate is more accurate than dividing it back by a small weight.
        rate = row["unit_price"] if weighed else cost / amount if amount else None
        manual = row["source_type"] == "manual"
        point = dict(date=row["purchase_date"].isoformat(),
                     receipt_id=row["id"] if manual else row["receipt_id"], manual=manual,
                     item_id=row["id"], total=_money(cost),
                     price=_money(rate) if rate is not None else None,
                     pack_price=None if product["measured"] else _money(cost / sold))
        if product["unit"] == "kg" and amount:
            # Derive both prices before rounding. Older clients read RSD/kg.
            point["price_100g"] = _money(rate / 10)
            if ((not measure and (Decimal(size) < 1 or labelled_in_grams(product["name"])))
                    or (measure and measure[1] == Decimal("0.001"))):
                per_hundred.add(_group(product))
        product["history"].append(point)
    # A group can contain 200 g packs, kilo packs and loose goods. Always
    # rank and label all variants using the same denominator.
    for product in products.values():
        if product["added_at"]:
            product["added_at"] = product["added_at"].isoformat()
        product["hidden"] = product["key"] in hidden and incomplete(product)
        if product["hidden"]:
            product["hidden_at"] = hidden[product["key"]].isoformat()
        product["receipt_group"] = _receipt_group(product)
        if product["unit"] == "kg" and _group(product) not in per_hundred:
            for point in product["history"]:
                point.pop("price_100g", None)
    return list(products.values())


def incomplete(product):
    return not (product["kind"] and product["unit"] and product["size"] and product["history"][-1]["price"])


def _group(product):
    return bool(product["group"]), (product["group"] or product["kind"] or "").lower()


def save_settings(db, products, changes):
    index = {p["key"]: p for p in products}
    for item in changes.edits:
        current = index.get(item.key)
        if not current or item.version != current["version"]:
            raise HTTPException(409, "Данные товара изменились. Обнови цены и повтори правку.")
        patch = item.model_dump(exclude_unset=True)
        if current["weight_option"] and (patch.get("unit", "kg") != "kg" or patch.get("size") not in (None, 1)):
            raise HTTPException(422, "Для весового товара можно включить или отключить расчёт в кг.")
        if current["measured"] and not current["weight_option"] and {"unit", "size"} & patch.keys():
            raise HTTPException(422, "Вес или объём уже указан в чеке.")
        if patch.get("unit", current["unit"]) != current["unit"] and "size" not in patch:
            raise HTTPException(422, "Для новой единицы укажи размер упаковки.")
        values = current | patch
        unit = values["unit"]
        size = Decimal(values["size"]) if values["size"] is not None else None
        if size is not None and (not unit or (unit == "pcs" and size != size.to_integral_value())):
            raise HTTPException(422, "Выбери единицу. Количество штук должно быть целым.")
        db.execute("""
            INSERT INTO meta.price_settings (product_key, version, kind, brand, variant, group_name, unit, size)
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s)
            ON CONFLICT (product_key) DO UPDATE SET
              version = excluded.version, kind = excluded.kind, brand = excluded.brand,
              variant = excluded.variant, group_name = excluded.group_name, unit = excluded.unit,
              size = excluded.size, updated_at = now()
        """, (item.key, max(2, item.version + 1), values["kind"], values["brand"],
              values["variant"], values["group"], unit, size))
    return {"updated": len(changes.edits)}
