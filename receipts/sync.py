"""A cheap change check for active clients and a manifest for offline history."""
from .category import CATEGORY_PAIRS
from .family_analytics import LABELS


def revision(db):
    return db.execute("SELECT revision::text FROM stg.sync_state").fetchone()["revision"]


def _category(key):
    group, kind = (LABELS.get(code, "Прочее") for code in key.split("/"))
    prefix = "Продукты › Напитки" if group == "Напитки" else group
    return dict(id=key, category_wide=group, category_narrow=kind,
                label=prefix if group == kind else f"{prefix} › {kind}")


CATEGORIES = sorted(map(_category, CATEGORY_PAIRS), key=lambda row: row["label"])


def manifest(ledger, since=None):
    with ledger._connection() as db:
        db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        current = revision(db)
        if since == current:
            return {"revision": current}
        rows = db.execute("""
            SELECT DISTINCT to_char(purchase_date, 'YYYY-MM') AS month
            FROM (
                SELECT purchase_date FROM effective_receipts
                UNION ALL SELECT purchase_date FROM effective_input_entries
            ) days WHERE purchase_date IS NOT NULL ORDER BY month DESC
        """)
        return {"revision": current, "months": [row["month"] for row in rows], "categories": CATEGORIES}
