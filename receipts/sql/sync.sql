-- One household, one opaque generation token. Change it in the transaction
-- publishing the data, including the second change when star becomes current.
CREATE TABLE IF NOT EXISTS stg.sync_state (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    revision uuid NOT NULL DEFAULT gen_random_uuid()
);
INSERT INTO stg.sync_state DEFAULT VALUES ON CONFLICT DO NOTHING;

CREATE TABLE IF NOT EXISTS stg.distinct_purchases (
    pair text PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS stg.photo_matches (
    photo_id uuid PRIMARY KEY,
    receipt_id bigint NOT NULL REFERENCES stg.receipts(id) ON DELETE CASCADE
);

CREATE OR REPLACE FUNCTION stg.notify_household() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
BEGIN
    UPDATE stg.sync_state SET revision = gen_random_uuid() WHERE singleton;
    RETURN NULL;
END
$$;
REVOKE ALL ON FUNCTION stg.notify_household() FROM PUBLIC;

CREATE OR REPLACE TRIGGER household_entries AFTER INSERT OR DELETE ON stg.family_entries
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_receipts AFTER DELETE ON stg.receipts
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_manual AFTER DELETE ON stg.input_entries
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_edits AFTER INSERT OR UPDATE OF processed_at ON stg.purchase_edits
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_reviews AFTER INSERT ON stg.distinct_purchases
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
CREATE OR REPLACE TRIGGER household_star AFTER INSERT ON star.f_purchase
    FOR EACH STATEMENT EXECUTE FUNCTION stg.notify_household();
