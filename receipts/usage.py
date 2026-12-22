"""Meter Responses API calls without retaining prompts, attachments or model output."""
from datetime import date
from decimal import Decimal

import psycopg
from psycopg.rows import dict_row

# USD per million standard tokens: uncached input, cached input, output.
# https://developers.openai.com/api/docs/pricing
PRICES = {
    "gpt-5.4-mini": ("0.75", "0.075", "4.50"),
    "gpt-4.1-mini": ("0.40", "0.10", "1.60"),
}


def estimate(model, inputs, cached, outputs):
    for name, prices in PRICES.items():
        if model == name or model.startswith(name + "-20"):
            regular, discount, generated = map(Decimal, prices)
            return ((inputs - cached) * regular + cached * discount + outputs * generated) / 1_000_000
    return None


def record_usage(dsn, body, purpose):
    usage = body.get("usage") or {}
    inputs, outputs = usage.get("input_tokens"), usage.get("output_tokens")
    cached = (usage.get("input_tokens_details") or {}).get("cached_tokens", 0)
    model = body.get("model", "unknown")
    cost = None
    if inputs is not None and outputs is not None:
        cost = estimate(model, inputs, cached, outputs)
    with psycopg.connect(dsn, connect_timeout=5) as db:
        db.execute("""
            INSERT INTO stg.ai_usage (response_id, purpose, model, input_tokens, cached_tokens,
                                      output_tokens, cost_usd)
            VALUES (%s, %s, %s, %s, %s, %s, %s) ON CONFLICT (response_id) DO NOTHING
        """, (body["id"], purpose, model, inputs, cached, outputs, cost))
    return cost


def summary(dsn, start: date):
    with psycopg.connect(dsn, row_factory=dict_row) as db:
        db.execute("SET LOCAL TIME ZONE 'Europe/Belgrade'")
        rows = db.execute("""
            SELECT purpose, count(*) AS calls, coalesce(sum(input_tokens),0) AS input_tokens,
                   coalesce(sum(cached_tokens),0) AS cached_tokens,
                   coalesce(sum(output_tokens),0) AS output_tokens,
                   coalesce(sum(cost_usd),0)::text AS usd,
                   count(*) FILTER (WHERE cost_usd IS NULL) AS unpriced
            FROM stg.ai_usage
            WHERE recorded_at >= %s AND recorded_at < %s::date + interval '1 month'
            GROUP BY purpose ORDER BY purpose
        """, (start, start)).fetchall()
        lifetime = db.execute("""
            SELECT min(recorded_at)::date AS since, coalesce(sum(cost_usd),0)::text AS usd,
                   count(*) FILTER (WHERE cost_usd IS NULL) AS unpriced FROM stg.ai_usage
        """).fetchone()
    return {"month": start.strftime("%Y-%m"), "groups": rows, "lifetime": lifetime,
            "usd": str(sum(Decimal(r["usd"]) for r in rows)),
            **{k: sum(r[k] for r in rows)
               for k in ("calls", "input_tokens", "cached_tokens", "output_tokens", "unpriced")}}
