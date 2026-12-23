CREATE TABLE IF NOT EXISTS stg.ai_usage (
    response_id text PRIMARY KEY,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    purpose text NOT NULL,
    model text NOT NULL,
    input_tokens bigint CHECK (input_tokens >= 0),
    cached_tokens bigint CHECK (cached_tokens BETWEEN 0 AND input_tokens),
    output_tokens bigint CHECK (output_tokens >= 0),
    cost_usd numeric(20,10) CHECK (cost_usd >= 0)
);
CREATE INDEX IF NOT EXISTS ai_usage_time ON stg.ai_usage(recorded_at);

-- Upgrade the original three-purpose constraint without dropping metered calls.
ALTER TABLE stg.ai_usage DROP CONSTRAINT IF EXISTS ai_usage_purpose_check;
ALTER TABLE stg.ai_usage ADD CONSTRAINT ai_usage_purpose_check
    CHECK (purpose IN ('text', 'photo', 'category', 'catalogue'));
