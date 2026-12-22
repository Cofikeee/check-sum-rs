with trimmed as (
    select
        receipt.id::bigint as id,
        shop.id as shop_id,
        shop.name_normalized as shop_name,
        -- stg keeps the source timestamp text as-is; star dates are always UTC dates.
        (nullif(trim(receipt.receipt_datetime), '')::timestamptz at time zone 'UTC')::date as receipt_date,
        receipt.currency,
        nullif(trim(receipt.gross_total), '')::numeric::integer as total,
        nullif(trim(receipt.qr_url), '') as url,
        current_timestamp as updated_at
    from stg.receipts as receipt
    left join star.d_shop as shop
        on shop.name_normalized = {{ normalize_company_name('receipt.merchant_name_source') }}
)
select
    id,
    shop_id,
    shop_name,
    receipt_date,
    currency,
    total,
    url,
    updated_at
from trimmed
