-- Recognition is shared across shops. User decisions belong to the exact
-- shelf label, shop and sales unit, even if the star snapshot is rebuilt.
CREATE TABLE IF NOT EXISTS meta.price_labels (
    name_normalized text PRIMARY KEY,
    kind text,
    brand text,
    variant text,
    unit text CHECK (unit IN ('kg','l','pcs')),
    size numeric(12,6),
    classified_at timestamptz NOT NULL DEFAULT now()
);

-- Even an inconclusive review is final for this label. Bump the version
-- only when the review changes the data an editor may have opened.
ALTER TABLE meta.price_labels ADD COLUMN IF NOT EXISTS reviewed_at timestamptz;
ALTER TABLE meta.price_labels ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 1;

CREATE TABLE IF NOT EXISTS meta.price_settings (
    product_key text PRIMARY KEY,
    version bigint NOT NULL CHECK (version >= 2),
    kind text,
    brand text,
    variant text,
    group_name text,
    unit text CHECK (unit IN ('kg','l','pcs')),
    size numeric(12,6),
    updated_at timestamptz NOT NULL DEFAULT now()
);

ALTER TABLE meta.price_labels DROP CONSTRAINT IF EXISTS price_labels_check;
ALTER TABLE meta.price_labels ADD CONSTRAINT price_labels_check
    CHECK (size IS NULL OR (size > 0 AND size <= 100000 AND unit IS NOT NULL
                           AND (unit <> 'pcs' OR size = trunc(size))));

ALTER TABLE meta.price_settings DROP CONSTRAINT IF EXISTS price_settings_check;
ALTER TABLE meta.price_settings ADD CONSTRAINT price_settings_check
    CHECK (size IS NULL OR (size > 0 AND size <= 100000 AND unit IS NOT NULL
                           AND (unit <> 'pcs' OR size = trunc(size))));

-- A newly recognised produce type or a manual opt-out can change the displayed
-- unit of a historical line. Notify phones in the same transaction.
CREATE OR REPLACE TRIGGER household_price_settings
    AFTER INSERT OR UPDATE OF unit, size, kind ON meta.price_settings
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_price_labels
    AFTER INSERT OR UPDATE OF unit, size, kind ON meta.price_labels
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();

-- Hiding an unresolved variant must not turn a classifier result into a
-- permanent manual override. Recognition and regular comparisons keep running.
CREATE TABLE IF NOT EXISTS meta.price_hidden (
    product_key text PRIMARY KEY,
    hidden_at timestamptz NOT NULL DEFAULT now()
);
