import re


def _natural_product_source(value: str) -> str:
    return re.sub(
        r"\s*/(KOM|КОМ|PCS|KG|КГ|G|Г|L|Л|LIT|SET|M)/[0-9]+\s*$",
        "", value, flags=re.IGNORECASE,
    )


def _trim_product_metadata(value: str) -> str:
    """Clean receipt metadata without removing quantities such as '1000 ostrva'."""
    cleaned = re.sub(r">>[^<]+<<", "", value)
    cleaned = re.sub(
        r"^\s*(?:(?:\[[0-9]+\]|[0-9]{5,}\s*-?)\s*)+", "", cleaned
    )
    cleaned = re.sub(r"\s*/[0-9]{5,}\s*$", "", cleaned)
    cleaned = re.sub(
        r"(?:(?:\s*(?:/|\[|\()\s*(?:KOM|КОМ|COM|PCS|KG|КГ|G|Г|L|Л|LIT|SET|M)\.?\s*(?:\]|\))?)|(?:\s+(?:KOM|КОМ|COM)\.?))+$",
        "", cleaned, flags=re.IGNORECASE,
    )
    cleaned = re.sub(r"\s+(KOM|КОМ|COM)\.?(?=\s+\d)", "", cleaned, flags=re.IGNORECASE)
    cleaned = re.sub(r"\s*-\s*[0-9]{13}\s*$", "", cleaned)
    cleaned = re.sub(r"([0-9])\s*(KOM|КОМ)\.?($|\s)", r"\1 PCS\3", cleaned, flags=re.IGNORECASE)
    return " ".join(cleaned.upper().split())


def _name_without_code(value: str) -> str:
    return _trim_product_metadata(_natural_product_source(value))


def _merchant_display(value: str | None) -> str | None:
    """Strip standalone shop suffixes while preserving embedded name fragments."""
    if not value:
        return None
    cleaned = re.sub(
        r"(?<!\w)(?:D\s*\.?\s*O\s*\.?\s*O\s*\.?|Д\s*\.?\s*О\s*\.?\s*О\s*\.?|NOVI\s+SAD|BEOGRAD|SERBIA|SRBIJA|RS|NS)(?!\w)",
        " ",
        value,
        flags=re.IGNORECASE,
    )
    cleaned = re.sub(r"[,.;:/()_-]+", " ", cleaned)
    cleaned = re.sub(r"\s+", " ", cleaned).strip()
    return cleaned.upper() or None
