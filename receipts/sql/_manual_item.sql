{% set prepared_clean_name = canonical_product_key_name('prepared.name_source') %}

with prepared as (
    select
        input_entry.id::bigint as id,
        'manual'::text as source_type,
        shop.id as shop_id,
        shop.name_normalized as shop_name,
        coalesce(
            input_entry.purchase_date::date,
            (nullif(trim(input_entry.created_at), '')::timestamptz at time zone 'UTC')::date
        ) as purchase_date,
        upper(coalesce(input_entry.currency, 'RSD')) as source_currency,
        nullif(trim(input_entry.unit_price::text), '')::numeric as source_unit_price,
        nullif(trim(input_entry.cost::text), '')::numeric as source_cost,
        input_entry.product_name_source as name_source,
        {{ natural_product_source('input_entry.product_name_source') }} as natural_name_source,
        coalesce(nullif(trim(input_entry.quantity), '')::numeric, 1::numeric) as quantity,
        coalesce(nullif(trim(input_entry.unit), ''), 'pcs') as unit,
        nullif(trim(input_entry.created_at), '')::timestamptz as created_at
    from (
        select raw.*
        from stg.input_entries as raw
        where not exists (
            select 1 from stg.card_matches as matched where matched.input_id = raw.id
        )
    ) as input_entry
    left join star.d_shop as shop
        on shop.name_normalized = {{ normalize_company_name('input_entry.merchant_name_source') }}
),
with_product as (
    select
        prepared.*,
        product.id as product_id,
        {{ trim_product_metadata('prepared.natural_name_source') }} as fallback_name_normalized,
        product.name_normalized as product_name_normalized,
        coalesce(product.category_wide, 'OTHER') as category_wide,
        coalesce(product.category_narrow, 'OTHER') as category_narrow,
        coalesce(product.category_source, 'unclassified') as category_source,
        coalesce(product.category_confidence, 0.0)::double precision as category_confidence,
        'RSD'::text as currency,
        case when prepared.source_currency = 'EUR'
             then prepared.source_cost * fx.eur_rsd_rate_minus_3
             else prepared.source_cost end as line_total,
        case when prepared.source_currency = 'EUR'
             then prepared.source_unit_price * fx.eur_rsd_rate_minus_3
             else prepared.source_unit_price end as unit_price
    from prepared
    left join star.d_product as product
        on product.product_key = {{ sha256_hex("coalesce(prepared.shop_id, '') || '|' || " ~ prepared_clean_name) }}
    left join lateral (
        select rates.eur_rsd_rate_minus_3
        from stg.eur_rsd_exchange_rates as rates
        where rates.rate_date <= prepared.purchase_date
        order by rates.rate_date desc
        limit 1
    ) as fx on true
),
trimmed as (
    select
        id,
        source_type,
        shop_name,
        purchase_date,
        currency,
        product_id,
        name_source,
        coalesce(product_name_normalized, fallback_name_normalized) as name_normalized,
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
    shop_name,
    purchase_date,
    currency,
    product_id,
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
