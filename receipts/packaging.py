"""Read the contents of one retail package from its receipt label."""
from decimal import Decimal
import re


_UNIT_ALIASES = {
    "kg": ("KG", "КГ"), "g": ("G", "GR", "Г", "ГР"),
    "l": ("L", "Л", "LIT", "LITAR", "LITRA", "ЛИТАР", "ЛИТРА", "ЛИТР"),
    "ml": ("ML", "МЛ"), "cl": ("CL", "ЦЛ"), "dl": ("DL", "ДЛ"),
    "kom": ("KOM", "KOMADA", "КОМ", "КОМАДА"), "pcs": ("PCS", "PC", "ШТ"),
    "pack": ("PAKET", "PAK", "PACK"), "set": ("SET",), "m": ("M",),
}
_SALE_UNITS = {alias: key for key, aliases in _UNIT_ALIASES.items() for alias in aliases}
_FACTORS = {
    "kg": ("kg", Decimal(1)), "g": ("kg", Decimal("0.001")),
    "l": ("l", Decimal(1)), "ml": ("l", Decimal("0.001")),
    "cl": ("l", Decimal("0.01")), "dl": ("l", Decimal("0.1")),
}
_MEASURES = {alias: _FACTORS[key] for alias, key in _SALE_UNITS.items() if key in _FACTORS}
_PACK = re.compile(
    r"(?:(?<![\d.,])|(?<=[A-ZА-ЯČĆŠŽĐ]\.))(?:(\d{1,4})\s*[XХ×*]\s*)?(\d{1,6}(?:[.,]\d{1,4})?)\s*"
    rf"({'|'.join(_MEASURES)})(?:PCT|PP)?\.?(?:\s*[XХ×*]\s*(\d{{1,4}}))?(?!\w|[.,]\d)"
)
_PIECES = re.compile(
    r"(?:(?<![\d.,+/])|(?<=[A-ZА-ЯČĆŠŽĐ]\.))(?:(\d{1,4})\s*\+\s*)?(\d{1,4})\s*"
    r"(?:PCS?|KAPS\.?|TABL\.?|KOM(?:ADA)?|КОМ(?:АДА)?|ШТ(?:УК[ИА]?)?)(?!\w)"
)
_BARE = re.compile(
    r"(?<![\w.,/])(?:(\d{1,3})\s*/\s*1|(?:NP|XL|[SML]|T\s*)(\d{1,2}))"
    r"(?!\w|[.,/]\d|\s*%)"
)


def labelled_in_grams(name: str) -> bool:
    """Whether a printed pack measure uses grams, rather than kilograms."""
    match = _PACK.search(name.upper())
    return bool(match and _MEASURES[match[3]] == ("kg", Decimal("0.001")))


def measured_unit(unit: str) -> tuple[str, Decimal] | None:
    """Return the base unit and the factor to multiply a receipt quantity by."""
    return _MEASURES.get(unit.strip().rstrip(".").upper())


def sale_unit(name: str, explicit=None) -> str | None:
    """The till's unit for quantity, independent of the contents of one pack."""
    unit = _SALE_UNITS.get(str(explicit or "").strip().upper().rstrip("."))
    if unit:
        return unit
    text = " ".join(name.upper().split())
    mark = re.search(r"[/\[(]\s*([^\W\d_]+)\.?\s*[\])]?(?:/[\w-]*)?$", text)
    if not mark:
        mark = re.search(r"(?<![\d.,]) (KG|КГ|LIT)$", text)
    if not mark:
        return None
    unit = _SALE_UNITS.get(mark[1])
    # A shop can print '100G/kg' on a chocolate bar. In that case /kg
    # alone is not sufficient evidence that the till weighed the sale.
    if unit == "kg" and labelled_in_grams(text):
        return None
    # Bottles can be printed as "Pepsi Max 1,5L/L". An explicit unit
    # supplied by the till still wins over the suffix (see above).
    if unit == "l" and package_size(text, "l"):
        return "pcs"
    return unit


def sale_quantity(value, name: str, explicit=None):
    """Split '0,138 kg' before applying the source's decimal formatting rules."""
    if isinstance(value, str):
        match = re.fullmatch(r"\s*([+-]?\d(?:[\d.,\s]*\d)?)\s*([^\W\d_]+\.?)\s*", value)
        if match and (suffix := sale_unit("", match[2])):
            declared = sale_unit("", explicit)
            if declared and declared != suffix and {declared, suffix} != {"kom", "pcs"}:
                return value, None
            return match[1], suffix
    return value, sale_unit(name, explicit)


def receipt_unit(name: str, unit: str | None) -> str | None:
    """Recover printed scale markers on older imports with a default pcs unit."""
    if not unit or unit.strip().lower() == "pcs":
        return sale_unit(name) or unit
    return sale_unit("", unit) or unit


def _partial(match: re.Match[str]) -> bool:
    """Reject a fragment of a longer expression such as 2x3x20g or 500+100g."""
    left = match.string[:match.start()]
    right = match.string[match.end():]
    return bool(re.search(r"(?<!\w)-$|\d\s*[XХ×*+/-]\s*$", left)
                or re.match(r"\s*[XХ×*+-]\s*\d", right)
                or (left.endswith("-") and re.match(r"-[A-Z]", right)))


def package_size(name: str, unit: str, *, allow_bare_count: bool = False) -> Decimal | None:
    """Return kg, litres or pieces per package only when the label is unambiguous."""
    name = name.upper()
    packs = list(_PACK.finditer(name))
    if len(packs) > 1:
        return None

    counts = set()
    if packs:
        pack, = packs
        before, size, measure, after = pack.groups()
        if (before and after) or _partial(pack):
            return None
        amount = Decimal(size.replace(",", "."))
        count = Decimal(before or after or 1)
        if not amount or not count:
            return None
        dimension, factor = _MEASURES[measure]
        if unit == dimension:
            return amount * factor * count
        if before or after:
            counts.add(count)
        # A weight in "T 8 G" must not double as a piece count.
        name = name[:pack.start()] + "#" + name[pack.end():]

    if unit != "pcs":
        return None
    for match in _PIECES.finditer(name):
        if _partial(match):
            return None
        extra, pieces = match.groups()
        counts.add(Decimal(extra or 0) + Decimal(pieces))
    if allow_bare_count:
        for ratio, marked in _BARE.findall(name):
            counts.add(Decimal(ratio or marked))
    if len(counts) == 1:
        return counts.pop() or None
    return None


def source_count(source: str) -> Decimal | None:
    """Recover '200 KOM/KOM' when normalization removed both unit suffixes."""
    source = source.upper().strip()
    if re.search(r"\d+\s*(?:KOM|КОМ)\.?\s*/(?:KOM|КОМ|PCS)(?:/\d+)?$", source):
        return package_size(source, "pcs")
    return None


def without_pack_measure(name: str, unit: str, size: Decimal) -> str:
    """Remove a confirmed single measure, retaining counts such as 2×500 ml."""
    name = name.upper()
    if unit not in {"kg", "l"} or package_size(name, unit) != size:
        return name
    match = _PACK.search(name)
    if match[1] or match[4]:
        return name
    return name[:match.start()] + " " + name[match.end():]
