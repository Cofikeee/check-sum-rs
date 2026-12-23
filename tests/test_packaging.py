from decimal import Decimal

import pytest

from receipts.packaging import measured_unit, package_size


@pytest.mark.parametrize("unit,base,factor", [
    ("kg", "kg", "1"), (" КГ. ", "kg", "1"),
    ("g", "kg", ".001"), ("GR", "kg", ".001"), ("гр.", "kg", ".001"),
    ("l", "l", "1"), ("Л", "l", "1"), ("litar", "l", "1"), ("LITRA", "l", "1"),
    ("dl", "l", ".1"), ("cl", "l", ".01"), ("ml", "l", ".001"), ("мл", "l", ".001"),
])
def test_measured_unit(unit, base, factor):
    result = measured_unit(unit)
    assert result == (base, Decimal(factor))
    assert isinstance(result[1], Decimal)


@pytest.mark.parametrize("unit", ["", "pcs", "kom", "шт.", "pack", "m", "unknown"])
def test_unmeasured_units(unit):
    assert measured_unit(unit) is None


@pytest.mark.parametrize("name,unit,expected", [
    ("MLEKO 2,8% 968ml", "l", ".968"),
    ("MLEKO 0.968LPCT", "l", ".968"),
    ("VODA 1,5l", "l", "1.5"),
    ("1LITAR", "l", "1"),
    ("СОК 1 ЛИТАР", "l", "1"),
    ("Молоко 6×250 мл", "l", "1.5"),
    ("330MLX2", "l", ".66"),
    ("SOK 3 * 25CL", "l", ".75"),
    ("JOGURT 2 DL", "l", ".2"),
    ("Сыр 0,25 кг", "kg", ".25"),
    ("KAFA 4X125GR", "kg", ".5"),
    ("3x20g", "kg", ".06"),
    ("20 г х 3", "kg", ".06"),
    ("20 гр. х 3", "kg", ".06"),
    ("3x20g", "pcs", "3"),
    ("20gx3", "pcs", "3"),
    ("6 × 250 мл", "pcs", "6"),
    ("330MLX2", "pcs", "2"),
    ("10KOM/P", "pcs", "10"),
    ("JAJA 10 PCS", "pcs", "10"),
    ("10 komada", "pcs", "10"),
    ("10 КОМ", "pcs", "10"),
    ("ЯЙЦА 10 шт.", "pcs", "10"),
    ("4+2 PCS", "pcs", "6"),
    ("4 + 2 kom", "pcs", "6"),
    ("3 PCS 3x20g", "pcs", "3"),
    ("KINDER COKOLADA T 8 100G", "kg", ".1"),
])
def test_package_size(name, unit, expected):
    result = package_size(name, unit)
    assert isinstance(result, Decimal)
    assert result == Decimal(expected)


@pytest.mark.parametrize("name,count", [
    ("30/1", 30),
    ("JAJA M 30/1", 30),
    ("JAJA S10", 10),
    ("JAJA BOGATA SELENOM NP10 1", 10),
    ("KINDER COKOLADA T 8 100G", 8),
])
def test_short_count_notation_requires_opt_in(name, count):
    assert package_size(name, "pcs") is None
    assert package_size(name, "pcs", allow_bare_count=True) == Decimal(count)


@pytest.mark.parametrize("name", [
    "", "MLEKO 2,8% M.M", "SVEŽE MLEKO 3,2%", "IMLEK", "2X1.5 TEGOVI",
    "30X50X10 CM", "KUH. UBRUS,DVOS.2X50LIS.", "100 LISTOVA", "1234567890123",
    "SOK 1L + 200ML", "SIR 100 G 150 G", "1L 1KG", "3x20g 60g", "0L", "0x20g",
    "3x0g", "20GX0", "2x3x20g", "2x20gx3", "20gx2x3", "1.5x20g", "20gx1.5",
    "500+100G", "100-200G", "1/2 L", "3×10 PCS", "4 + 2 + 1 PCS", "1PCS + 1PCS",
    "-1L", "SIR -20G", "-2 PCS",
])
def test_unusable_or_ambiguous_labels(name):
    for unit in ("kg", "l", "pcs"):
        assert package_size(name, unit, allow_bare_count=True) is None


@pytest.mark.parametrize("name", [
    "100G", "125 GR", "0.5 L", "T 8 G", "JAJA M", "JAJA 30", "M 3,2%", "T 8%",
    "123456", "ART10", "MODEL S10000", "12/1/2025", "0 PCS", "1.5 PCS", "0/1",
    "10 PCS 6 KOM", "3x20g 2 PCS", "NP10 30/1",
])
def test_no_guessing_piece_counts(name):
    assert package_size(name, "pcs", allow_bare_count=True) is None


@pytest.mark.parametrize("name,unit", [
    ("500 ML", "kg"), ("100G", "l"), ("10 PCS", "kg"), ("30/1", "l"),
    ("3x20g", "g"), ("6x250ml", "pack"),
])
def test_incompatible_target_unit(name, unit):
    assert package_size(name, unit, allow_bare_count=True) is None


@pytest.mark.parametrize("name,unit,amount", [
    ("FAIRY LEMON SRED.ZA SUD.900ML", "l", "0.9"),
    ("PARAD.SEC.SA CRN. BEL.LUK.400G", "kg", "0.4"),
    ("PIL.200G", "kg", "0.2"),
    ("ZEMIČKA 160GPP", "kg", "0.16"),
    ("BRIJ.4+2 PCS", "pcs", "6"),
    ("100KAPS.", "pcs", "100"),
    ("60 TABL.", "pcs", "60"),
    ("ADMT-11014GR-NL MAT", "kg", None),
    ("SOK .5L", "l", None),
    ("SOK 1.5x20g", "kg", None),
])
def test_receipt_abbreviations_and_model_codes(name, unit, amount):
    assert package_size(name, unit) == (Decimal(amount) if amount else None)


def test_labelled_bottle_with_litre_suffix_and_explicit_sale_units():
    from receipts.packaging import receipt_unit, sale_unit
    assert receipt_unit("Pepsi Max 1,5L/L", "pcs") == "pcs"
    assert sale_unit("Pepsi max 1.5l/l") == "pcs"
    assert sale_unit("Pepsi Max 1.5L/L", "l") == "l"
    assert sale_unit("Sok/L") == "l"
    assert sale_unit("BMB-95,271012450080 /LIT") == "l"
