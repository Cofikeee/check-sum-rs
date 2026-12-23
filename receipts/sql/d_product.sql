with receipt_items as (
    select
        receipt.shop_id,
        receipt.shop_name,
        item.name_source,
        item.unit,
        item.id as source_item_id
    from stg.effective_receipt_items as item
    join star.d_receipt as receipt
        on receipt.id = item.receipt_id
),
manual_items as (
    select
        shop.id as shop_id,
        shop.name_normalized as shop_name,
        input_entry.product_name_source as name_source,
        input_entry.unit,
        null::bigint as source_item_id
    from stg.effective_input_entries as input_entry
    left join star.d_shop as shop
        on shop.name_normalized = {{ normalize_company_name('input_entry.merchant_name_source') }}
),
all_items as (
    select * from receipt_items
    union all
    select * from manual_items
),
category_overrides as (
    select
        {{ trim_product_metadata(natural_product_source('name_normalized')) }} as canonical_name,
        category_wide,
        category_narrow,
        row_number() over (
            partition by {{ trim_product_metadata(natural_product_source('name_normalized')) }}
            order by updated_at desc, name_normalized
        ) as row_number
    from meta.category_overrides
),
product_classifications as (
    select
        upper(trim(coalesce(shop_name, ''))) as canonical_shop,
        {{ trim_product_metadata(natural_product_source('name_normalized')) }} as canonical_name,
        category_wide,
        category_narrow,
        category_source,
        category_confidence,
        row_number() over (
            partition by upper(trim(coalesce(shop_name, ''))),
                         {{ trim_product_metadata(natural_product_source('name_normalized')) }}
            order by updated_at desc, category_source
        ) as row_number
    from meta.product_classification
    where name_normalized is not null
),
product_classification_counts as (
    select
        upper(trim(coalesce(shop_name, ''))) as canonical_shop,
        {{ trim_product_metadata(natural_product_source('name_normalized')) }} as canonical_name
    from meta.product_classification
    where name_normalized is not null
    group by
        upper(trim(coalesce(shop_name, ''))),
        {{ trim_product_metadata(natural_product_source('name_normalized')) }}
    having count(distinct (upper(trim(category_wide)), upper(trim(category_narrow)))) = 1
),
fallback_classifications as (
    select
        lower(trim(shop_name)) as canonical_shop,
        min(upper(trim(category_wide))) as category_wide,
        min(upper(trim(category_narrow))) as category_narrow
    from meta.fallback_classification
    where nullif(trim(shop_name), '') is not null
    group by lower(trim(shop_name))
    having count(distinct (upper(trim(category_wide)), upper(trim(category_narrow)))) = 1
),
cleaned as (
    select
        all_items.*,
        {{ canonical_product_key_name('all_items.name_source') }} as clean_name_source,
        {{ natural_product_source('all_items.name_source') }} as natural_name_source
    from all_items
),
deduplicated as (
    select
        *,
        row_number() over (
            partition by coalesce(shop_id, ''), clean_name_source
            order by coalesce(source_item_id, 9223372036854775807)
        ) as row_number
    from cleaned
),
prepared as (
    select
        {{ sha256_hex("coalesce(shop_id, '') || '|' || clean_name_source") }} as product_key,
        deduplicated.shop_id,
        deduplicated.shop_name,
        deduplicated.name_source as name_source,
        {{ trim_product_metadata('natural_name_source') }} as name_normalized,
        upper(coalesce(category_override.category_wide, category_classification.category_wide, fallback_classification.category_wide, 'OTHER')) as category_wide,
        upper(coalesce(category_override.category_narrow, category_classification.category_narrow, fallback_classification.category_narrow, 'OTHER')) as category_narrow,
        case when category_override.canonical_name is not null then 'manual'
             when category_classification.canonical_name is not null then category_classification.category_source
             when fallback_classification.canonical_shop is not null then 'fallback'
             else 'unclassified' end as category_source,
        case when category_override.canonical_name is not null then 1.0
             when category_classification.canonical_name is not null then category_classification.category_confidence
             when fallback_classification.canonical_shop is not null then 1.0
             else 0.0 end::double precision as category_confidence,
        current_timestamp as updated_at
    from deduplicated
    left join category_overrides as category_override
        on category_override.canonical_name = {{ trim_product_metadata(natural_product_source('deduplicated.natural_name_source')) }}
       and category_override.row_number = 1
    left join product_classification_counts as category_classification_key
        on category_classification_key.canonical_shop = upper(trim(coalesce(deduplicated.shop_name, '')))
       and category_classification_key.canonical_name = {{ trim_product_metadata(natural_product_source('deduplicated.natural_name_source')) }}
    left join product_classifications as category_classification
        on category_classification.canonical_shop = upper(trim(coalesce(deduplicated.shop_name, '')))
       and category_classification.canonical_name = {{ trim_product_metadata(natural_product_source('deduplicated.natural_name_source')) }}
       and category_classification.row_number = 1
       and category_classification_key.canonical_name is not null
    left join fallback_classifications as fallback_classification
        on fallback_classification.canonical_shop = lower(trim(deduplicated.shop_name))
    where deduplicated.row_number = 1
),
product_id_candidates as (
    select product_key, id, 0 as mapping_priority
    from star.d_product_id_map
    union all
    select new_product_key as product_key, id, 1 as mapping_priority
    from star.d_product_key_aliases
),
product_ids as (
    select
        product_key,
        id,
        row_number() over (
            partition by product_key
            order by mapping_priority, id
        ) as mapping_order
    from product_id_candidates
),
numbered as (
    select
        case
            when id_map.id is null then nextval('star.d_product_id_seq')
            else id_map.id
        end::bigint as id,
        prepared.product_key,
        prepared.shop_name,
        prepared.name_source,
        prepared.name_normalized,
        prepared.category_wide,
        prepared.category_narrow,
        prepared.category_source,
        prepared.category_confidence,
        prepared.updated_at
    from prepared
    left join product_ids as id_map
        on id_map.product_key = prepared.product_key
       and id_map.mapping_order = 1
),
trimmed as (
    select
        id,
        product_key,
        shop_name,
        name_source,
        name_normalized,
        category_wide,
        category_narrow,
        category_source,
        category_confidence,
        updated_at
    from numbered
)
select
    id,
    product_key,
    shop_name,
    name_source,
    name_normalized,
    category_wide,
    category_narrow,
    category_source,
    category_confidence,
    updated_at
from trimmed
