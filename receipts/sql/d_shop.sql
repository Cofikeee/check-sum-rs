with shop_sources as (
    select merchant_name_source as name_source
    from stg.effective_receipts
    where nullif(trim(merchant_name_source), '') is not null

    union all

    select merchant_name_source as name_source
    from stg.effective_input_entries
    where nullif(trim(merchant_name_source), '') is not null
),
normalized as (
    select
        name_source,
        {{ normalize_company_name('name_source') }} as shop_name
    from shop_sources
),
deduplicated as (
    select
        *,
        row_number() over (
            partition by shop_name
            order by name_source
        ) as row_number
    from normalized
),
trimmed as (
    select
        {{ sha256_hex('shop_name') }} as id,
        name_source,
        shop_name as name_normalized,
        current_timestamp as updated_at
    from deduplicated
    where row_number = 1
      and nullif(shop_name, '') is not null
)
select
    id,
    name_source,
    name_normalized,
    updated_at
from trimmed
