-- Consider only exact amounts. Prefer the same merchant and purchase date.
-- Reserve each receipt and each card operation once, including identical back-to-back payments.
CREATE OR REPLACE FUNCTION stg.matched_card_rows()
RETURNS TABLE (input_id bigint, receipt_id bigint)
LANGUAGE plpgsql STABLE SET search_path = pg_catalog AS $$
DECLARE
    pair record;
    used_cards bigint[] := '{}';
    used_receipts bigint[] := '{}';
BEGIN
    FOR pair IN
        WITH purchases AS (
            SELECT i.id, i.purchase_date AS day, i.cost AS amount,
                   stg.card_shop_key(i.merchant_name_source) AS shop
            FROM stg.card_entries c JOIN stg.input_entries i ON i.id = c.input_id
        ), receipts AS (
            SELECT r.id, (r.receipt_datetime::timestamptz AT TIME ZONE 'Europe/Belgrade')::date AS day,
                   nullif(r.gross_total::text,'')::numeric AS amount,
                   stg.card_shop_key(r.merchant_name_source) AS shop,
                   lower(coalesce(r.payment_method,'')) AS payment
            FROM stg.receipts r
        ), candidates AS (
            SELECT i.id AS cid, r.id AS rid, abs(i.day - r.day) AS days, r.payment,
                   (length(i.shop) >= 3 AND length(r.shop) >= 3 AND
                    (starts_with(i.shop, r.shop) OR starts_with(r.shop, i.shop)
                     OR left(i.shop, 5) = left(r.shop, 5))) AS same_shop,
                   count(*) FILTER (WHERE i.day = r.day) OVER (PARTITION BY i.id) AS receipt_count,
                   count(*) FILTER (WHERE i.day = r.day) OVER (PARTITION BY r.id) AS bank_count
            FROM purchases i JOIN receipts r ON i.amount = r.amount AND abs(i.day - r.day) <= 1
            WHERE r.payment !~ '\m(cash\M|gotovin|готовин|налич)'
               OR r.payment IN ('non-cash', 'non-cash payment')
        )
        SELECT * FROM candidates
        WHERE same_shop OR (days = 0 AND receipt_count = 1 AND bank_count = 1
                             AND payment ~ 'card|kartic|картиц|картой')
        ORDER BY same_shop DESC, days, cid, rid
    LOOP
        IF NOT (pair.cid = ANY(used_cards) OR pair.rid = ANY(used_receipts)) THEN
            used_cards := array_append(used_cards, pair.cid);
            used_receipts := array_append(used_receipts, pair.rid);
            input_id := pair.cid;
            receipt_id := pair.rid;
            RETURN NEXT;
        END IF;
    END LOOP;
END
$$;
CREATE OR REPLACE VIEW stg.card_matches AS SELECT * FROM stg.matched_card_rows();
