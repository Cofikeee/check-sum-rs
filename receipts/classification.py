"""Resolve new products from existing categories before contacting GPT."""
import logging
from collections import defaultdict
from difflib import SequenceMatcher

import httpx
from psycopg.rows import dict_row

from .category import CATEGORY_PAIRS, CategoryResult
from .normalize import _merchant_display, _name_without_code


def similar(shop, name, candidates):
    matches = []
    for (other_shop, other_name), category in candidates.items():
        if category.source in {"existing_similar", "unclassified", "fallback"}:
            continue
        if "OTHER" in (category.wide, category.narrow):
            continue
        score = SequenceMatcher(None, name, other_name).ratio()
        if score >= 0.92:
            matches.append(((score, bool(shop) and shop == other_shop), category))
    if not matches:
        return None
    best = max(rank for rank, _ in matches)
    tied = [c for rank, c in matches if rank == best]
    if len({(c.wide, c.narrow) for c in tied}) != 1:
        return None
    c = max(tied, key=lambda item: item.confidence)
    if best[0] == 1:
        return CategoryResult(c.wide, c.narrow, c.confidence, "existing_exact")
    return CategoryResult(c.wide, c.narrow, best[0], "existing_similar")


def classify(db, classifier) -> bool:
    """Persist available results. False schedules another attempt after a provider failure."""
    with db.cursor(row_factory=dict_row) as cur:
        products = cur.execute("""
            SELECT DISTINCT r.merchant_name_source AS shop, i.name_source AS name
            FROM stg.effective_receipt_items i JOIN stg.effective_receipts r ON r.id = i.receipt_id
            UNION SELECT merchant_name_source, product_name_source FROM stg.effective_input_entries
            ORDER BY 1, 2
        """).fetchall()
        # Use the category returned with the photo/text only for unseen products.
        hints = {}
        for row in cur.execute("""
            SELECT r.merchant_name_source AS shop, i.name_source AS name,
                   i.source_payload::jsonb ->> 'category_hint' AS hint
            FROM stg.effective_receipt_items i JOIN stg.effective_receipts r ON r.id = i.receipt_id
            WHERE r.qr_url IS NULL AND i.name_edit IS NULL AND i.source_payload LIKE '%"category_hint"%'
            ORDER BY i.id
        """):
            if row["hint"] in CATEGORY_PAIRS:
                hints[(_merchant_display(row["shop"]) or "", _name_without_code(row["name"]))] = row["hint"]
        overrides = {_name_without_code(r["name_normalized"]) for r in cur.execute(
            "SELECT name_normalized FROM meta.category_overrides")}
        fallbacks = {r["shop_name"].strip().upper() for r in cur.execute(
            "SELECT shop_name FROM meta.fallback_classification")}
        groups = defaultdict(list)
        for r in cur.execute("""
            SELECT * FROM meta.product_classification
            WHERE category_source <> 'openai_invalid_pair' ORDER BY updated_at
        """):
            key = (r["shop_name"].strip().upper(), _name_without_code(r["name_normalized"]))
            groups[key].append(CategoryResult(r["category_wide"], r["category_narrow"],
                                              r["category_confidence"], r["category_source"]))
    known = {key: rows[-1] for key, rows in groups.items()
             if len({(c.wide, c.narrow) for c in rows}) == 1}
    seen = set(known)
    available = True
    for product in products:
        shop = _merchant_display(product["shop"]) or ""
        name = _name_without_code(product["name"])
        key = (shop, name)
        if key in seen or name in overrides:
            continue
        seen.add(key)
        category = similar(shop, name, known)
        if not category:
            if shop in fallbacks:
                continue
            if key in hints:
                wide, narrow = hints[key].split("/")
                category = CategoryResult(wide, narrow, 0.0, "openai_chat")
            elif available:
                try:
                    category = classifier.classify(name, product["shop"])
                except (httpx.HTTPError, OSError, ValueError, RuntimeError, KeyError, TypeError, AttributeError) as exc:
                    logging.getLogger(__name__).warning("Category lookup failed (%s), will retry", type(exc).__name__)
                    available = False
                    continue
            else:
                continue
        if category.source == "unclassified":
            continue
        # Autocommit saves every paid result even if a later product or export fails.
        db.execute("""
            INSERT INTO meta.product_classification
                (shop_name, name_normalized, category_wide, category_narrow,
                 category_source, category_confidence, updated_at)
            VALUES (%s,%s,%s,%s,%s,%s,now())
            ON CONFLICT (shop_name, name_normalized) DO UPDATE SET
                category_wide = excluded.category_wide, category_narrow = excluded.category_narrow,
                category_source = excluded.category_source, category_confidence = excluded.category_confidence,
                updated_at = excluded.updated_at
            WHERE meta.product_classification.category_source = 'openai_invalid_pair'
        """, (shop, name, category.wide, category.narrow, category.source, category.confidence))
    return available
