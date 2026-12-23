"""Serve a signed family build. No arbitrary filenames or proxy redirects."""
from functools import lru_cache
from hashlib import file_digest
import json
from pathlib import Path
import re

from fastapi import HTTPException
from fastapi.responses import FileResponse

DIRECTORY = Path("/run/android-updates")
APK_TYPE = "application/vnd.android.package-archive"


@lru_cache(maxsize=2)
def _checked_release(path, modified, size, code, name, expected):
    with path.open("rb") as stream:
        digest = file_digest(stream, "sha256").hexdigest()
    if digest != expected or not 0 < size <= 128 * 1024 * 1024:
        raise ValueError
    return dict(code=code, name=name, size=size, sha256=digest)


def android_release():
    try:
        data = json.loads((DIRECTORY / "latest.json").read_text())
        code, name = data["code"], data["name"]
        if type(code) is not int or code <= 0 or not re.fullmatch(r"\d+(?:\.\d+){1,3}", name):
            raise ValueError
        path = DIRECTORY / f"{code}.apk"
        stat = path.stat()
        return _checked_release(path, stat.st_mtime_ns, stat.st_size, code, name, data["sha256"])
    except (OSError, KeyError, ValueError, TypeError):
        raise HTTPException(503, "Сборка пока недоступна. Попробуй позже.") from None


def download_apk():
    version = android_release()
    return FileResponse(DIRECTORY / f"{version['code']}.apk", media_type=APK_TYPE,
                        filename=f"receipts-{version['name']}.apk", headers={"Cache-Control": "private, no-store"})
