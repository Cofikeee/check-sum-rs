-- Each accepted edit is an immutable snapshot of the corrections accumulated
-- so far. The request also identifies the exact work waiting for publication.
-- Raw rows remain untouched for fiscal verification, deduplication and matching.
CREATE TABLE IF NOT EXISTS stg.purchase_edits (
    request_id uuid PRIMARY KEY,
    member text NOT NULL,
    request_hash bytea NOT NULL,
    receipt_id bigint REFERENCES stg.receipts(id) ON DELETE CASCADE,
    input_id bigint REFERENCES stg.input_entries(id) ON DELETE CASCADE,
    version bigint NOT NULL CHECK (version > 0),
    shop text,
    purchase_date date NOT NULL,
    amount numeric,
    items jsonb NOT NULL CHECK (jsonb_typeof(items) = 'object'),
    edited_at timestamptz NOT NULL DEFAULT now(),
    processed_at timestamptz,
    CHECK ((receipt_id IS NULL) <> (input_id IS NULL)),
    UNIQUE (receipt_id, version),
    UNIQUE (input_id, version)
);
CREATE INDEX IF NOT EXISTS purchase_edits_pending ON stg.purchase_edits (request_id)
    WHERE processed_at IS NULL;

CREATE OR REPLACE VIEW stg.effective_receipts AS
SELECT r.id, r.qr_url, r.fiscal_receipt_number, r.currency, r.payment_method, r.tax_total,
       r.receipt_datetime, r.first_seen_at,
       coalesce(e.shop, r.merchant_name_source) AS merchant_name_source,
       r.merchant_name_source AS shop_source, e.shop AS shop_edit,
       coalesce(e.purchase_date, (coalesce(nullif(r.receipt_datetime, ''), r.first_seen_at)
           ::timestamptz AT TIME ZONE 'Europe/Belgrade')::date) AS purchase_date,
       coalesce(e.amount, nullif(r.gross_total, '')::numeric) AS gross_total,
       r.gross_total AS amount_source, e.items AS item_edits,
       coalesce(e.version, 0) AS version,
       e.version IS NOT NULL AND e.processed_at IS NULL AS edit_pending
FROM stg.receipts r
LEFT JOIN LATERAL (
    SELECT * FROM stg.purchase_edits WHERE receipt_id = r.id ORDER BY version DESC LIMIT 1
) e ON true;

CREATE OR REPLACE VIEW stg.effective_receipt_items AS
SELECT i.id, i.receipt_id, i.position, i.quantity, i.unit, i.source_payload,
       coalesce(p.item ->> 'name', i.name_source) AS name_source,
       i.name_source AS original_name, p.item ->> 'name' AS name_edit,
       p.item ->> 'category' AS category_id,
       coalesce((p.item ->> 'amount')::numeric, nullif(i.line_total, '')::numeric) AS line_total,
       CASE WHEN p.item ? 'amount' THEN
           round((p.item ->> 'amount')::numeric / nullif(coalesce(nullif(trim(i.quantity), '')::numeric, 1), 0), 2)
           ELSE nullif(i.unit_price, '')::numeric END AS unit_price,
       i.line_total AS amount_source, i.unit_price AS price_source
FROM stg.receipt_items i
JOIN stg.effective_receipts r ON r.id = i.receipt_id
CROSS JOIN LATERAL (SELECT r.item_edits -> i.id::text AS item) p;

CREATE OR REPLACE VIEW stg.effective_input_entries AS
SELECT i.id, i.created_at, i.quantity, i.unit,
       coalesce(e.shop, i.merchant_name_source) AS merchant_name_source,
       i.merchant_name_source AS shop_source, e.shop AS shop_edit,
       coalesce(p.item ->> 'name', i.product_name_source) AS product_name_source,
       i.product_name_source AS original_name, p.item ->> 'name' AS name_edit,
       p.item ->> 'category' AS category_id,
       coalesce(e.purchase_date, i.purchase_date,
           (i.created_at::timestamptz AT TIME ZONE 'Europe/Belgrade')::date) AS purchase_date,
       i.purchase_date AS date_source,
       -- Edits use RSD, even for legacy inputs that still need EUR conversion.
       CASE WHEN e.amount IS NOT NULL THEN 'RSD' ELSE i.currency END AS currency,
       coalesce(e.amount, i.cost) AS cost,
       CASE WHEN e.amount IS NOT NULL THEN
           round(e.amount / nullif(coalesce(nullif(trim(i.quantity), '')::numeric, 1), 0), 2)
           ELSE i.unit_price END AS unit_price,
       i.cost AS amount_source, i.unit_price AS price_source, i.currency AS currency_source,
       e.amount AS amount_edit, e.items AS item_edits,
       coalesce(e.version, 0) AS version,
       e.version IS NOT NULL AND e.processed_at IS NULL AS edit_pending
FROM stg.input_entries i
LEFT JOIN LATERAL (
    SELECT * FROM stg.purchase_edits WHERE input_id = i.id ORDER BY version DESC LIMIT 1
) e ON true
CROSS JOIN LATERAL (SELECT e.items -> i.id::text AS item) p;
