from decimal import Decimal

import pytest

from receipts.category import CategoryResult
from receipts.classification import similar
from receipts.input_parser import InputParseError, parse_input
from receipts.sheets_sync import cell


def test_input_parser_pipe_and_free_text():
    assert parse_input("Lidl | Mleko | l | 2") == parse_input("Mleko | l | 2", "Lidl")
    draft = parse_input("shop: Lidl, apples 1.5 kg")
    assert draft.merchant_name_source == "Lidl"
    assert draft.product_name_source == "apples"
    assert draft.quantity == Decimal("1.5")
    assert draft.unit == "kg"
    with pytest.raises(InputParseError):
        parse_input("Mleko", "Lidl")


def test_similar_skips_ambiguous_matches_and_does_not_chain_guesses():
    milk = CategoryResult("FOOD", "DAIRY", 0.96, "openai")
    other = CategoryResult("FOOD", "DESSERTS", 0.95, "openai")
    candidates = {("A", "MLEKO"): milk, ("B", "MLEKO"): other}
    assert similar("C", "MLEKO", candidates) is None
    assert similar("A", "MLEKO", candidates).narrow == "DAIRY"
    guess = similar("C", "MLEKO 1 LITAR", {("A", "MLEKO 1 LITRA"): milk})
    assert guess.source == "existing_similar"
    assert similar("D", "MLEKO 1 LITAR", {("C", "MLEKO 1 LITAR"): guess}) is None


def test_sheet_treats_product_names_as_plain_text():
    assert cell("=1+2")["userEnteredValue"] == {"stringValue": "=1+2"}
