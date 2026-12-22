{% set canonical_clean_name = canonical_product_key_name('canonical_items.name_source') %}

with canonical_items as (
    select
        item.id::bigint as id,
        'receipt'::text as source_type,
        receipt.id::bigint as receipt_id,
        receipt.shop_id,
        receipt.shop_name,
        receipt.receipt_date as purchase_date,
        receipt.currency,
        item.position,
        item.name_source,
        {{ natural_product_source('item.name_source') }} as natural_name_source,
        nullif(trim(item.quantity), '')::numeric as quantity,
        item.unit,
        nullif(trim(item.unit_price), '')::numeric as unit_price,
        nullif(trim(item.line_total), '')::numeric as line_total,
        current_timestamp as created_at
    from stg.receipt_items as item
    join star.d_receipt as receipt
        on receipt.id = item.receipt_id
    where nullif(trim(item.line_total), '')::numeric is distinct from 0
),
with_product as (
    select
        canonical_items.*,
        product.id as product_id,
        product.name_normalized,
        product.category_wide,
        product.category_narrow,
        product.category_source,
        product.category_confidence
    from canonical_items
    left join star.d_product as product
        on product.product_key = {{ sha256_hex("coalesce(canonical_items.shop_id, '') || '|' || " ~ canonical_clean_name) }}
),
trimmed as (
    select
        id,
        source_type,
        receipt_id,
        shop_id,
        shop_name,
        purchase_date,
        currency,
        product_id,
        position,
        name_source,
        name_normalized,
        quantity,
        unit,
        unit_price,
        line_total,
        category_wide,
        category_narrow,
        category_source,
        category_confidence,
        created_at
    from with_product
)
select
    id,
    source_type,
    receipt_id,
    shop_id,
    shop_name,
    purchase_date,
    currency,
    product_id,
    position,
    name_source,
    name_normalized,
    quantity,
    unit,
    unit_price,
    line_total,
    category_wide,
    category_narrow,
    category_source,
    category_confidence,
    created_at
from trimmed
