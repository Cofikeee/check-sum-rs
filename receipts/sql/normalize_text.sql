{% macro ascii_spaces(expression) -%}
{#- Python's str.split()/\s treat these as whitespace; Postgres [[:space:]] does not.
    Map them to ASCII spaces first so SQL keys match the Python classifier keys. -#}
regexp_replace({{ expression }}, '[\u001c-\u001f\u0085   -     　]', ' ', 'g')
{%- endmacro %}

{% macro normalize_text(expression) -%}
upper(
    trim(
        regexp_replace(
            regexp_replace({{ ascii_spaces("coalesce(" ~ expression ~ ", '')") }}, '>>[^<]+<<', '', 'g'),
            '[[:space:]]+', ' ', 'g'
        )
    )
)
{%- endmacro %}

{% macro sha256_hex(expression) -%}
encode(digest(convert_to(coalesce({{ expression }}, ''), 'UTF8'), 'sha256'), 'hex')
{%- endmacro %}

{% macro trim_product_metadata(expression) -%}
upper(
    trim(
        regexp_replace(
            regexp_replace(
                regexp_replace(
                    regexp_replace(
                        regexp_replace(
                            regexp_replace(
                                regexp_replace(
                                    regexp_replace(
                                        {{ ascii_spaces("coalesce(" ~ expression ~ ", '')") }},
                                        '>>[^<]+<<', '', 'g'
                                    ),
                                    '^[[:space:]]*((\[[0-9]+\]|[0-9]{5,}[[:space:]]*-?)[[:space:]]*)+', '', 'g'
                                ),
                                '[[:space:]]*/[0-9]{5,}[[:space:]]*$', '', 'g'
                            ),
                            '(([[:space:]]*(/|\[|\()[[:space:]]*(KOM|КОМ|COM|PCS|KG|КГ|G|Г|L|Л|LIT|SET|M)[.]?[[:space:]]*(\]|\))?)|([[:space:]]+(KOM|КОМ|COM)[.]?))+$', '', 'gi'
                        ),
                        '[[:space:]]+(KOM|КОМ|COM)[.]?([[:space:]]+[0-9])', '\2', 'gi'
                    ),
                    '[[:space:]]*-[[:space:]]*[0-9]{13}[[:space:]]*$', '', 'g'
                ),
                '([0-9])[[:space:]]*(KOM|КОМ)[.]?([[:space:]]|$)', '\1 PCS\3', 'gi'
            ),
            '[[:space:]]+', ' ', 'g'
        )
    )
)
{%- endmacro %}

{% macro natural_product_source(expression) -%}
regexp_replace({{ ascii_spaces("coalesce(" ~ expression ~ ", '')") }}, '[[:space:]]*/(KOM|КОМ|PCS|KG|КГ|G|Г|L|Л|LIT|SET|M)/[0-9]+[[:space:]]*$', '', 'gi')
{%- endmacro %}

{% macro canonical_product_key_name(expression) -%}
{{ trim_product_metadata(natural_product_source(expression)) }}
{%- endmacro %}

{% macro normalize_company_name(expression) -%}
{# Keep location/company tokens only removable when they are separate words. #}
trim(
    regexp_replace(
            regexp_replace(
                regexp_replace(
                    upper({{ ascii_spaces("coalesce(" ~ expression ~ ", '')") }}),
                '(?<![[:alnum:]_])(D[.]?[[:space:]]*O[.]?[[:space:]]*O[.]?|Д[.]?[[:space:]]*О[.]?[[:space:]]*О[.]?|NOVI[[:space:]]+SAD|BEOGRAD|SERBIA|SRBIJA|RS|NS)(?![[:alnum:]_])',
                ' ', 'gi'
            ),
            '[,.;:/()_-]+', ' ', 'g'
        ),
        '[[:space:]]+', ' ', 'g'
    )
)
{%- endmacro %}
