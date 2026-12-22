-- Run after stg.sql as the owner of the existing bot warehouse.
BEGIN;
SET LOCAL lock_timeout = '5s';
ALTER TABLE stg.family_entries ADD COLUMN IF NOT EXISTS processed_at timestamptz;
CREATE INDEX IF NOT EXISTS family_entries_pending ON stg.family_entries (processed_at)
    WHERE processed_at IS NULL;
GRANT USAGE ON SCHEMA star TO family_api;
GRANT SELECT ON star.f_purchase, star.d_slipapp_reciept TO family_api;
COMMIT;
