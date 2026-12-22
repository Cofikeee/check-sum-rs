-- Removing the last purchase also removes its family_entries row. Keep the refresh
-- signal separately until both analytics and the optional export have succeeded.
CREATE TABLE IF NOT EXISTS stg.pending_deletions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY
);

-- The API may delete one purchase at a time, without general DELETE privileges.
CREATE OR REPLACE FUNCTION stg.delete_purchase(p_manual boolean, p_id bigint)
RETURNS boolean LANGUAGE plpgsql STRICT SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    IF p_manual THEN
        PERFORM pg_advisory_xact_lock(7358102);
        DELETE FROM stg.family_entries WHERE input_id = p_id;
        -- The card metadata and aliases cascade only from their own input row.
        DELETE FROM stg.input_entries WHERE id = p_id;
    ELSE
        PERFORM pg_advisory_xact_lock(7358101);
        DELETE FROM stg.family_entries WHERE receipt_id = p_id;
        -- Receipt items cascade. A matching bank transaction remains independent.
        DELETE FROM stg.receipts WHERE id = p_id;
    END IF;
    IF NOT FOUND THEN
        RETURN false;
    END IF;
    INSERT INTO stg.pending_deletions DEFAULT VALUES;
    RETURN true;
END
$$;
REVOKE ALL ON FUNCTION stg.delete_purchase(boolean, bigint) FROM PUBLIC;
