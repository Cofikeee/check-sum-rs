"""Consume committed purchases and retry unfinished batches after a failure or restart."""
import argparse
import logging
import os
import threading
import time

import psycopg

from .category import classifier_from_environment
from .classification import classify
from .database import rebuild
from .price_recognition import run_catalogue
from .sheets_sync import SheetsConfig, sync_star_to_sheets

log = logging.getLogger(__name__)


def refresh(dsn, classifier, sheets=None, *, force=False):
    with psycopg.connect(dsn, autocommit=True, connect_timeout=5) as db:
        if not db.execute("SELECT pg_try_advisory_lock(7358103)").fetchone()[0]:
            return False
        batch = db.execute("""
            SELECT receipt_id, input_id FROM stg.family_entries WHERE processed_at IS NULL
        """).fetchall()
        deletions = db.execute("SELECT id FROM stg.pending_deletions").fetchall()
        edits = db.execute("SELECT request_id FROM stg.purchase_edits WHERE processed_at IS NULL").fetchall()
        if not batch and not edits and not deletions and not force:
            return False
        if batch or edits or force:
            classify(db, classifier)
        with db.transaction():
            db.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
            rebuild(db)
        if sheets:
            sync_star_to_sheets(dsn, sheets)
        # A purchase arriving during export belongs to the next batch.
        db.execute("""
            UPDATE stg.family_entries SET processed_at = now()
            WHERE processed_at IS NULL AND (receipt_id = ANY(%s) OR input_id = ANY(%s))
        """, ([r for r, _ in batch if r is not None], [i for _, i in batch if i is not None]))
        if edits:
            db.execute("""
                UPDATE stg.purchase_edits SET processed_at = now() WHERE request_id = ANY(%s)
            """, ([row[0] for row in edits],))
        if deletions:
            db.execute("DELETE FROM stg.pending_deletions WHERE id = ANY(%s)",
                       ([row[0] for row in deletions],))
        log.info("Processed %d purchases, %d edits and %d deletions", len(batch), len(edits), len(deletions))
        return True


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--once", action="store_true", help="rebuild and export even without new purchases")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO)
    logging.getLogger("httpx").setLevel(logging.WARNING)
    dsn = os.environ["DATABASE_URL"]
    sheets = SheetsConfig.from_environment()
    if not args.once and os.getenv("CATEGORY_OPENAI_API_KEY", "").strip():
        threading.Thread(target=run_catalogue, args=(dsn,), name="price-catalogue", daemon=True).start()
    delay = 5
    while True:
        try:
            done = refresh(dsn, classifier_from_environment(), sheets, force=args.once)
            if args.once:
                if not done:
                    raise SystemExit("Another refresh is running")
                return
            delay = 5
        except Exception as exc:
            if args.once:
                raise
            delay = min(delay * 3, 300)
            log.error("Refresh failed (%s), retrying in %ds", type(exc).__name__, delay)
        time.sleep(delay)


if __name__ == "__main__":
    main()
