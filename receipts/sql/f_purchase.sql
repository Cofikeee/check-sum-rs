with trimmed as (
    select
        id,
        source_type,
        receipt_id,
        shop_id,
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
    from star._receipt_item

    union all

    select
        item.id,
        item.source_type,
        null::bigint as receipt_id,
        shop.id as shop_id,
        item.shop_name,
        item.purchase_date,
        item.currency,
        product_id,
        item.name_source,
        item.name_normalized,
        quantity,
        unit,
        item.unit_price,
        item.line_total,
        category_wide,
        category_narrow,
        category_source,
        category_confidence,
        created_at
    from star._manual_item as item
    left join star.d_shop as shop on shop.name_normalized = item.shop_name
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
    name_source,
    name_normalized,
    quantity,
    case
        when lower(nullif(trim(unit), '')) = 'kom' then 'pcs'
        else coalesce(nullif(trim(unit), ''), 'pcs')
    end as unit,
    round(unit_price)::INT as unit_price,
    round(line_total)::INT as line_total,
    category_wide,
    category_narrow,
    category_source,
    category_confidence,
    created_at
from trimmed
