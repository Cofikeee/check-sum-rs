"""One consistent pg_dump snapshot, with no database credentials in process arguments."""
import hashlib
import os
import subprocess
import tempfile
import threading

from fastapi import HTTPException
from fastapi.responses import FileResponse
from psycopg.conninfo import conninfo_to_dict
from starlette.background import BackgroundTask

_LOCK = threading.BoundedSemaphore(1)


def database_backup() -> FileResponse:
    dsn = os.getenv("FAMILY_BACKUP_DATABASE_URL")
    if not dsn:
        raise HTTPException(503, "Резервное копирование ещё не настроено")
    if not _LOCK.acquire(blocking=False):
        raise HTTPException(409, "Копия уже создаётся. Повторите чуть позже")
    folder = None
    try:
        folder = tempfile.TemporaryDirectory(prefix="family-dump-")
        path = os.path.join(folder.name, "receipts.dump")
        settings = conninfo_to_dict(dsn)
        env = {"PATH": os.defpath + ":/usr/local/bin", "PGCONNECT_TIMEOUT": "8"}
        for key in ("host", "port", "dbname", "user", "password", "sslmode"):
            if key in settings:
                env["PGDATABASE" if key == "dbname" else "PG" + key.upper()] = settings[key]
        subprocess.run(["pg_dump", "--format=custom", "--no-password", "--lock-wait-timeout=10s",
                        "--file", path], check=True, timeout=120, env=env,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        subprocess.run(["pg_restore", "--list", path], check=True, timeout=20, env=env,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        with open(path, "rb") as f:
            checksum = hashlib.file_digest(f, "sha256").hexdigest()
        return FileResponse(path, media_type="application/octet-stream", filename="receipts.dump",
                            headers={"Cache-Control": "no-store", "X-Backup-SHA256": checksum},
                            background=BackgroundTask(folder.cleanup))
    except (OSError, ValueError, subprocess.SubprocessError):
        if folder:
            folder.cleanup()
        raise HTTPException(503, "Не удалось создать полную копию базы") from None
    finally:
        _LOCK.release()
