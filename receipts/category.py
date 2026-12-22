from __future__ import annotations

from dataclasses import dataclass
import json
import os
from typing import Protocol

from .usage import record_usage


@dataclass(frozen=True)
class CategoryResult:
    wide: str
    narrow: str
    confidence: float
    source: str


class CategoryClassifier(Protocol):
    def classify(self, product_name: str, merchant_name: str | None = None) -> CategoryResult: ...


WIDE_CATEGORY_LABELS = (
    "BEVERAGES",
    "CLOTHING",
    "DIGITAL SERVICES",
    "ELECTRONICS",
    "FOOD",
    "FOOD SERVICE",
    "HOME",
    "HOME IMPROVEMENT",
    "HOUSEHOLD",
    "OFFICE",
    "OTHER",
    "PERSONAL CARE",
    "SPORTS",
    "TRANSPORT",
    "TRAVEL",
)

NARROW_CATEGORY_LABELS = (
    "ALCOHOL",
    "APPLIANCES",
    "BAKERY",
    "BATHROOM ACCESSORIES",
    "CLEANING",
    "CLOTHING AND ACCESSORIES",
    "COFFEE AND TEA",
    "CONDIMENTS",
    "DAIRY",
    "DESSERTS",
    "EGGS",
    "FISH",
    "FITNESS EQUIPMENT",
    "FUEL",
    "FLOWERS AND PLANTS",
    "FOOD DELIVERY",
    "FOOTWEAR",
    "FRUIT",
    "FURNITURE",
    "GRAINS AND PASTA",
    "HAIR CARE",
    "HOME ACCESSORIES",
    "HOME TEXTILES",
    "KITCHENWARE",
    "LAUNDRY",
    "LEGUMES",
    "MEAT",
    "NUTS AND SEEDS",
    "ORAL CARE",
    "OTHER",
    "PANTRY",
    "PAPER GOODS",
    "PREPARED FOOD",
    "PUBLIC TRANSPORT",
    "RIDE HAILING",
    "SHAVING",
    "SKIN AND BODY CARE",
    "SOFT DRINKS",
    "STATIONERY",
    "SUBSCRIPTION",
    "SWEETS AND SNACKS",
    "TOOLS AND SUPPLIES",
    "TRAVEL SERVICES",
    "VEGETABLES",
    "WATER",
)

_NARROW_CATEGORY_PARENTS = {
    "ALCOHOL": {"BEVERAGES"},
    "APPLIANCES": {"ELECTRONICS", "HOME"},
    "BAKERY": {"FOOD"},
    "BATHROOM ACCESSORIES": {"HOME", "HOME IMPROVEMENT"},
    "CLEANING": {"HOUSEHOLD"},
    "CLOTHING AND ACCESSORIES": {"CLOTHING"},
    "COFFEE AND TEA": {"BEVERAGES"},
    "CONDIMENTS": {"FOOD"},
    "DAIRY": {"FOOD"},
    "DESSERTS": {"FOOD"},
    "EGGS": {"FOOD"},
    "FISH": {"FOOD"},
    "FITNESS EQUIPMENT": {"SPORTS"},
    "FUEL": {"TRANSPORT"},
    "FLOWERS AND PLANTS": {"HOME"},
    "FOOD DELIVERY": {"FOOD SERVICE"},
    "FOOTWEAR": {"CLOTHING"},
    "FRUIT": {"FOOD"},
    "FURNITURE": {"HOME"},
    "GRAINS AND PASTA": {"FOOD"},
    "HAIR CARE": {"PERSONAL CARE"},
    "HOME ACCESSORIES": {"HOME"},
    "HOME TEXTILES": {"HOME"},
    "KITCHENWARE": {"HOME"},
    "LAUNDRY": {"HOUSEHOLD"},
    "LEGUMES": {"FOOD"},
    "MEAT": {"FOOD"},
    "NUTS AND SEEDS": {"FOOD"},
    "ORAL CARE": {"PERSONAL CARE"},
    "OTHER": {"OTHER"},
    "PANTRY": {"FOOD"},
    "PAPER GOODS": {"HOUSEHOLD", "OFFICE"},
    "PREPARED FOOD": {"FOOD", "FOOD SERVICE"},
    "PUBLIC TRANSPORT": {"TRANSPORT"},
    "RIDE HAILING": {"TRANSPORT"},
    "SHAVING": {"PERSONAL CARE"},
    "SKIN AND BODY CARE": {"PERSONAL CARE"},
    "SOFT DRINKS": {"BEVERAGES"},
    "STATIONERY": {"OFFICE"},
    "SUBSCRIPTION": {"DIGITAL SERVICES"},
    "SWEETS AND SNACKS": {"FOOD"},
    "TOOLS AND SUPPLIES": {"HOME IMPROVEMENT", "HOUSEHOLD", "OFFICE"},
    "TRAVEL SERVICES": {"TRAVEL"},
    "VEGETABLES": {"FOOD"},
    "WATER": {"BEVERAGES"},
}


CATEGORY_PAIRS = tuple(f"{wide}/{narrow}" for narrow, parents in _NARROW_CATEGORY_PARENTS.items()
                       for wide in sorted(parents))


def category_pair_is_valid(wide: str, narrow: str) -> bool:
    return wide in _NARROW_CATEGORY_PARENTS.get(narrow, set())


class OpenAICategoryClassifier:
    """Optional AI classifier; database matches and shop fallbacks run first."""

    def __init__(self, api_key: str, model: str = "gpt-4.1-mini", *, dsn=None) -> None:
        self.dsn = dsn
        self.api_key = api_key
        self.model = model

    def classify(self, product_name: str, merchant_name: str | None = None) -> CategoryResult:
        import httpx

        prompt = (
            "Classify this Serbian receipt product or service using the exact uppercase labels. "
            f"Wide labels: {', '.join(WIDE_CATEGORY_LABELS)}. "
            f"Narrow labels: {', '.join(NARROW_CATEGORY_LABELS)}. "
            "The narrow category must belong to its wide category. Valid pairs: "
            + "; ".join(
                f"{wide} > {narrow}"
                for narrow, wides in _NARROW_CATEGORY_PARENTS.items()
                for wide in sorted(wides)
            )
            + ". "
            "Choose the best-fitting pair; if uncertain or no label fits, use OTHER for both. "
            "Classify the purchase, not its producer or merchant.\n"
            f"Merchant: {merchant_name or 'unknown'}\nProduct: {product_name}"
        )
        for attempt in range(2):
            response = httpx.post(
                "https://api.openai.com/v1/responses",
                headers={"Authorization": f"Bearer {self.api_key}"},
                json={
                    "model": self.model,
                    "store": False,
                    "input": prompt,
                    "text": {
                        "format": {
                            "type": "json_schema",
                            "name": "product_category",
                            "strict": True,
                            "schema": {
                                "type": "object",
                                "properties": {
                                    "wide": {"type": "string", "enum": WIDE_CATEGORY_LABELS},
                                    "narrow": {"type": "string", "enum": NARROW_CATEGORY_LABELS},
                                    "confidence": {"type": "number"},
                                },
                                "required": ["wide", "narrow", "confidence"],
                                "additionalProperties": False,
                            },
                        }
                    }
                },
                timeout=30,
            )
            response.raise_for_status()
            body = response.json()
            if self.dsn:
                record_usage(self.dsn, body, "category")
            output = body.get("output_text") or ""
            if not output:
                for item in body.get("output", []):
                    for content in item.get("content", []):
                        if content.get("type") in {"output_text", "text"}:
                            output += content.get("text", "")
            if not output.strip():
                raise ValueError("OpenAI category response contained no structured output")
            try:
                data = json.loads(output)
            except json.JSONDecodeError as error:
                raise ValueError("OpenAI category response was not valid JSON") from error
            if not isinstance(data, dict):
                raise ValueError("OpenAI category response must be a JSON object")

            wide = " ".join(str(data.get("wide", "OTHER")).replace("_", " ").upper().split())
            narrow = " ".join(str(data.get("narrow", "OTHER")).replace("_", " ").upper().split())
            if wide not in WIDE_CATEGORY_LABELS or narrow not in NARROW_CATEGORY_LABELS:
                raise ValueError("OpenAI category response used a label outside the taxonomy")
            if category_pair_is_valid(wide, narrow):
                confidence = max(0.0, min(1.0, float(data.get("confidence", 0.0))))
                return CategoryResult(wide, narrow, confidence, "openai")
            if attempt == 0:
                prompt += (
                    f"\nYour previous pair {wide} > {narrow} is invalid. "
                    "Return a valid wide/narrow pair from the taxonomy."
                )
        return CategoryResult("OTHER", "OTHER", 0.0, "openai_invalid_pair")


class CachingCategoryClassifier:
    """Avoid duplicate API calls for repeated canonical products in one process."""

    def __init__(self, delegate: CategoryClassifier) -> None:
        self.delegate = delegate
        self.cache: dict[tuple[str, str], CategoryResult] = {}

    def classify(self, product_name: str, merchant_name: str | None = None) -> CategoryResult:
        key = (product_name.casefold(), (merchant_name or "").casefold())
        if key not in self.cache:
            self.cache[key] = self.delegate.classify(product_name, merchant_name)
        return self.cache[key]


class UnclassifiedCategoryClassifier:
    """Leave unmatched products as OTHER when no AI credential is configured."""

    def classify(self, product_name: str, merchant_name: str | None = None) -> CategoryResult:
        return CategoryResult("OTHER", "OTHER", 0.0, "unclassified")


def classifier_from_environment() -> CategoryClassifier:
    key = os.getenv("CATEGORY_OPENAI_API_KEY", "").strip()
    if key:
        delegate: CategoryClassifier = OpenAICategoryClassifier(
            key, os.getenv("CATEGORY_OPENAI_MODEL", "gpt-4.1-mini"), dsn=os.getenv("DATABASE_URL")
        )
    else:
        delegate = UnclassifiedCategoryClassifier()
    return CachingCategoryClassifier(delegate)
