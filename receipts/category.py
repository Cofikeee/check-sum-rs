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
    "FEMININE HYGIENE": {"PERSONAL CARE"},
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
    "MEDICINE": {"HEALTH"},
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


class OpenAICategoryClassifier:
    """Optional AI classifier; database matches and shop fallbacks run first."""

    def __init__(self, api_key: str, model: str = "gpt-4.1-mini", *, dsn=None) -> None:
        self.dsn = dsn
        self.api_key = api_key
        self.model = model

    def classify(self, product_name: str, merchant_name: str | None = None) -> CategoryResult:
        import httpx

        prompt = (
            "Classify this Serbian receipt product or service using one allowed category pair. "
            "If uncertain or no label fits, use OTHER/OTHER. "
            "Classify the purchase, not its producer or merchant.\n"
            f"Merchant: {merchant_name or 'unknown'}\nProduct: {product_name}"
        )
        for _ in range(2):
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
                                    "category": {"type": "string", "enum": CATEGORY_PAIRS},
                                    "confidence": {"type": "number"},
                                },
                                "required": ["category", "confidence"],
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

            pair = data.get("category")
            if pair in CATEGORY_PAIRS:
                wide, narrow = pair.split("/")
                confidence = max(0.0, min(1.0, float(data.get("confidence", 0.0))))
                return CategoryResult(wide, narrow, confidence, "openai")
            prompt += "\nReturn one valid category pair from the supplied list."
        raise ValueError("Invalid category pair")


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
