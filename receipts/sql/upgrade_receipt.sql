-- Only an unverified chat receipt with this fiscal number can be upgraded.
-- Keep its parent ID, family attribution, photo links and edit history.
CREATE OR REPLACE FUNCTION stg.upgrade_receipt(p_id bigint, p_doc jsonb)
RETURNS void LANGUAGE plpgsql STRICT SECURITY DEFINER SET search_path = pg_catalog AS $$
DECLARE
    r stg.receipts%ROWTYPE;
BEGIN
    PERFORM pg_advisory_xact_lock(7358101);
    r := jsonb_populate_record(NULL::stg.receipts, p_doc);
    UPDATE stg.receipts AS old SET
        qr_url=r.qr_url, merchant_name_source=r.merchant_name_source, merchant_tax_id=r.merchant_tax_id,
        merchant_location_name=r.merchant_location_name, merchant_administrative_unit=r.merchant_administrative_unit,
        merchant_city=r.merchant_city, merchant_address=r.merchant_address, merchant_cashier=r.merchant_cashier,
        buyer=r.buyer, receipt_datetime=r.receipt_datetime, currency=r.currency, gross_total=r.gross_total,
        tax_total=r.tax_total, payment_method=r.payment_method, fiscal_esir=r.fiscal_esir,
        receipt_type=r.receipt_type, transaction_type=r.transaction_type, payment_details=r.payment_details,
        tax_details=r.tax_details, raw_text=r.raw_text, source_payload=p_doc::text, last_seen_at=now()
    WHERE old.id=p_id AND old.qr_url IS NULL AND r.qr_url IS NOT NULL
      AND old.fiscal_receipt_number=r.fiscal_receipt_number
      AND EXISTS (SELECT FROM stg.family_entries f WHERE f.receipt_id=p_id AND f.request_id IS NOT NULL);
    IF NOT FOUND THEN RAISE EXCEPTION 'No matching chat receipt'; END IF;
    DELETE FROM stg.receipt_items WHERE receipt_id=p_id;
END
$$;
REVOKE ALL ON FUNCTION stg.upgrade_receipt(bigint,jsonb) FROM PUBLIC;
