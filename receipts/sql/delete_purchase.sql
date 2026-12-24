-- Removing the last purchase also removes its family_entries row. Keep the refresh
-- signal until the snapshot is published. Sheets retries have a separate marker.
CREATE TABLE IF NOT EXISTS stg.pending_deletions (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS meta.purchase_trash (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    deleted_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL DEFAULT now() + interval '720 hours',
    manual boolean NOT NULL,
    shop text,
    purchase_date date NOT NULL,
    amount numeric,
    currency text,
    snapshot jsonb NOT NULL
);

-- Avoid re-importing a deleted statement or push while it can still be restored.
-- Expose only the two opaque IDs, never the archived purchase details.
CREATE OR REPLACE VIEW stg.trashed_card_requests AS
SELECT (t.snapshot #>> path)::uuid AS request_id
FROM meta.purchase_trash t
CROSS JOIN (VALUES (ARRAY['entry','request_id']), (ARRAY['alias','request_id'])) AS ids(path)
WHERE t.manual AND t.expires_at > now() AND t.snapshot->'card' <> 'null'::jsonb;

-- Remember an explicit bank merge separately from automatic same-day matches.
ALTER TABLE stg.card_aliases ADD COLUMN IF NOT EXISTS reviewed boolean NOT NULL DEFAULT false;

-- The API may delete one purchase at a time, without general DELETE privileges.
CREATE OR REPLACE FUNCTION stg.delete_purchase(p_manual boolean, p_id bigint)
RETURNS boolean LANGUAGE plpgsql STRICT SECURITY DEFINER SET search_path = pg_catalog AS $$
BEGIN
    IF p_manual THEN
        PERFORM pg_advisory_xact_lock(7358102);
        INSERT INTO meta.purchase_trash(manual, shop, purchase_date, amount, currency, snapshot)
        SELECT true, e.merchant_name_source, e.purchase_date, e.cost, e.currency,
               jsonb_build_object('row', i, 'entry', f, 'card', c, 'alias', a,
                   'edits', (SELECT jsonb_agg(x) FROM stg.purchase_edits x WHERE x.input_id=p_id))
        FROM stg.input_entries i JOIN stg.effective_input_entries e USING (id)
        LEFT JOIN stg.family_entries f ON f.input_id=i.id
        LEFT JOIN stg.card_entries c ON c.input_id=i.id
        LEFT JOIN stg.card_aliases a ON a.input_id=i.id
        WHERE i.id=p_id;
        DELETE FROM stg.family_entries WHERE input_id = p_id;
        -- The card metadata and aliases cascade only from their own input row.
        DELETE FROM stg.input_entries WHERE id = p_id;
    ELSE
        PERFORM pg_advisory_xact_lock(7358101);
        INSERT INTO meta.purchase_trash(manual, shop, purchase_date, amount, currency, snapshot)
        SELECT false, e.merchant_name_source, e.purchase_date, e.gross_total, e.currency,
               jsonb_build_object('row', r, 'entry', f,
                   'items', (SELECT jsonb_agg(i) FROM stg.receipt_items i WHERE i.receipt_id=p_id),
                   'photos', (SELECT jsonb_agg(m) FROM stg.photo_matches m WHERE m.receipt_id=p_id),
                   'edits', (SELECT jsonb_agg(x) FROM stg.purchase_edits x WHERE x.receipt_id=p_id))
        FROM stg.receipts r JOIN stg.effective_receipts e USING (id)
        LEFT JOIN stg.family_entries f ON f.receipt_id=r.id
        WHERE r.id=p_id;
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

-- A new parent ID protects a restored purchase from a delayed offline delete.
-- Item IDs stay intact because the edit snapshots reference those IDs.
CREATE OR REPLACE FUNCTION stg.restore_purchase(p_trash bigint)
RETURNS date LANGUAGE plpgsql STRICT SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    t meta.purchase_trash%ROWTYPE;
    data jsonb;
    links jsonb;
    new_id bigint;
    req uuid;
BEGIN
    PERFORM pg_advisory_xact_lock(7358101);
    PERFORM pg_advisory_xact_lock(7358102);
    DELETE FROM meta.purchase_trash WHERE id=p_trash AND expires_at > now() RETURNING * INTO t;
    IF NOT FOUND THEN RETURN NULL; END IF;
    data := t.snapshot;
    req := (data #>> '{entry,request_id}')::uuid;
    IF t.manual THEN
        DELETE FROM stg.card_aliases WHERE request_id=req AND reviewed;
        IF EXISTS (SELECT FROM stg.card_aliases WHERE request_id=req)
            OR EXISTS (SELECT FROM stg.family_entries WHERE request_id=(data #>> '{alias,request_id}')::uuid)
        THEN RAISE unique_violation; END IF;
        new_id := nextval(pg_get_serial_sequence('stg.input_entries', 'id'));
        links := jsonb_build_object('input_id', new_id);
        INSERT INTO stg.input_entries SELECT * FROM jsonb_populate_record(NULL::stg.input_entries,
            data->'row' || jsonb_build_object('id', new_id));
        IF data->'card' <> 'null'::jsonb THEN
            INSERT INTO stg.card_entries SELECT * FROM jsonb_populate_record(NULL::stg.card_entries, data->'card' || links);
        END IF;
        IF data->'alias' <> 'null'::jsonb THEN
            INSERT INTO stg.card_aliases SELECT * FROM jsonb_populate_record(NULL::stg.card_aliases, data->'alias' || links);
        END IF;
    ELSE
        new_id := nextval(pg_get_serial_sequence('stg.receipts', 'id'));
        links := jsonb_build_object('receipt_id', new_id);
        INSERT INTO stg.receipts SELECT * FROM jsonb_populate_record(NULL::stg.receipts,
            data->'row' || jsonb_build_object('id', new_id));
        INSERT INTO stg.receipt_items SELECT (jsonb_populate_record(NULL::stg.receipt_items, x || links)).*
            FROM jsonb_array_elements(nullif(data->'items', 'null'::jsonb)) x;
        INSERT INTO stg.photo_matches SELECT (jsonb_populate_record(NULL::stg.photo_matches, x || links)).*
            FROM jsonb_array_elements(nullif(data->'photos', 'null'::jsonb)) x;
    END IF;
    INSERT INTO stg.purchase_edits SELECT (jsonb_populate_record(NULL::stg.purchase_edits, x || links)).*
        FROM jsonb_array_elements(nullif(data->'edits', 'null'::jsonb)) x;
    IF data->'entry' <> 'null'::jsonb THEN
        INSERT INTO stg.family_entries SELECT * FROM jsonb_populate_record(NULL::stg.family_entries,
            data->'entry' || links || '{"processed_at":null}'::jsonb);
    ELSE
        -- Older imports did not have a family_entries record.
        INSERT INTO stg.pending_deletions DEFAULT VALUES;
        UPDATE stg.sync_state SET revision=gen_random_uuid();
    END IF;
    RETURN t.purchase_date;
END
$$;
REVOKE ALL ON FUNCTION stg.restore_purchase(bigint) FROM PUBLIC;
