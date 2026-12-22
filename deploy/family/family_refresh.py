"""Drain committed Android entries through the Telegram bot's existing refresh queue."""
import asyncio
import logging

import psycopg

logger = logging.getLogger(__name__)


def pending_batch(dsn):
    with psycopg.connect(dsn, connect_timeout=5) as db:
        return db.execute("""
            SELECT receipt_id, input_id FROM stg.family_entries WHERE processed_at IS NULL
        """).fetchall()


def mark_processed(dsn, batch):
    # Entries arriving during classification must remain pending for the next run.
    with psycopg.connect(dsn, connect_timeout=5) as db:
        db.execute("""
            UPDATE stg.family_entries SET processed_at = now()
            WHERE processed_at IS NULL AND (receipt_id = ANY(%s) OR input_id = ANY(%s))
        """, ([r for r, _ in batch if r is not None], [i for _, i in batch if i is not None]))


async def refresh_once(dsn, queue):
    batch = await asyncio.to_thread(pending_batch, dsn)
    if not batch:
        return
    finished = asyncio.get_running_loop().create_future()

    async def completed(error):
        if not finished.done():
            finished.set_result(error)

    queue.request(completed)
    if await finished:
        # A failed Sheets write or classification must not permanently lose the request.
        raise RuntimeError("Shared warehouse refresh failed")
    await asyncio.to_thread(mark_processed, dsn, batch)
    logger.info("Family refresh completed for %d entries", len(batch))


async def monitor(dsn, queue):
    delay = 5
    while True:
        try:
            await refresh_once(dsn, queue)
            delay = 5
        except Exception:
            delay = min(delay * 3, 300)
            logger.exception("Family refresh pending, retrying in %ds", delay)
        await asyncio.sleep(delay)
