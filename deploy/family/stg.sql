-- Apply as the owner of the existing receipt database after creating family_api.
BEGIN;
SET LOCAL lock_timeout = '3s';
CREATE TABLE IF NOT EXISTS stg.family_entries (
    member TEXT NOT NULL,
    receipt_id BIGINT UNIQUE REFERENCES stg.slipapp_receipts(id),
    input_id BIGINT UNIQUE REFERENCES stg.input_entries(id),
    request_id UUID UNIQUE,
    amount NUMERIC(14,2),
    CHECK ((receipt_id IS NULL) <> (input_id IS NULL))
);
GRANT USAGE ON SCHEMA stg TO family_api;
GRANT SELECT, INSERT ON stg.slipapp_receipts, stg.slipapp_items, stg.slipapp_imports,
    stg.slipapp_import_rows, stg.input_entries, stg.family_entries TO family_api;
GRANT USAGE ON SEQUENCE stg.slipapp_receipts_id_seq, stg.slipapp_items_id_seq,
    stg.slipapp_imports_id_seq, stg.input_entries_id_seq TO family_api;
COMMIT;
