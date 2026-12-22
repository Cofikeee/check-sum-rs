"""Patch the server-only dbt model from the root of the deployed bot project."""
from pathlib import Path


def patch(project: Path) -> None:
    model, = (project / "dbt/models").rglob("_tg_item.sql")
    text = model.read_text()
    if "stg.card_matches" in text:
        return
    line = "    from {{ source('stg', 'input_entries') }} as input_entry"
    if text.count(line) != 1:
        raise SystemExit("Unexpected _tg_item.sql input, aborting")
    replacement = """    from (
        select raw.*
        from {{ source('stg', 'input_entries') }} as raw
        where not exists (
            select 1 from stg.card_matches as matched where matched.input_id = raw.id
        )
    ) as input_entry"""
    model.write_text(text.replace(line, replacement))


if __name__ == "__main__":
    patch(Path.cwd())
