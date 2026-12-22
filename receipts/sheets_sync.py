"""One-way mirror of the star tables into a Google Sheets spreadsheet.

The warehouse stays the source of truth. Each sync rewrites the mirrored tabs in
a single ``spreadsheets.batchUpdate`` call (atomic in Google Sheets), so readers
never see a half-written or empty tab. Values are written as typed cells: strings
are never parsed as formulas, dates and timestamps are real (UTC) date cells.
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import date, datetime, timezone
from decimal import Decimal
import json
import logging
import os
from pathlib import Path
import re
import time
from typing import Any, Callable, Iterable, Protocol

logger = logging.getLogger(__name__)

SHEETS_SCOPE = "https://www.googleapis.com/auth/spreadsheets"
SHEETS_API = "https://sheets.googleapis.com/v4/spreadsheets"
DEFAULT_CREDENTIALS_FILE = "/run/secrets/google-service-account.json"
DEFAULT_TABLES = ("f_purchase", "d_product", "d_shop", "d_receipt")
SYNC_TAB = "_sync"
TABLE_ORDER = {
    "f_purchase": "purchase_date, source_type, id",
    "d_product": "id",
    "d_shop": "name_normalized",
    "d_receipt": "receipt_date, id",
}
_SHEETS_EPOCH = datetime(1899, 12, 30)
_DATE_FORMAT = {"type": "DATE", "pattern": "yyyy-mm-dd"}
_DATETIME_FORMAT = {"type": "DATE_TIME", "pattern": "yyyy-mm-dd hh:mm:ss"}
_MAX_BATCH_BYTES = 8_000_000
_MAX_ROWS_PER_REQUEST = 5_000
_RETRY_STATUSES = {429, 500, 502, 503, 504}


class SheetsSyncError(RuntimeError):
    pass


@dataclass(frozen=True)
class SheetsConfig:
    spreadsheet_id: str
    credentials_file: Path
    tables: tuple[str, ...] = DEFAULT_TABLES

    @classmethod
    def from_environment(cls) -> "SheetsConfig | None":
        spreadsheet_id = os.getenv("GOOGLE_SHEETS_SPREADSHEET_ID", "").strip()
        if not spreadsheet_id:
            return None
        tables_text = os.getenv("GOOGLE_SHEETS_TABLES", "").strip()
        tables = tuple(
            name.strip() for name in tables_text.split(",") if name.strip()
        ) if tables_text else DEFAULT_TABLES
        invalid = [name for name in tables if not re.fullmatch(r"[a-z_][a-z0-9_]*", name)]
        if invalid or SYNC_TAB in tables:
            raise SheetsSyncError(f"Invalid GOOGLE_SHEETS_TABLES entries: {', '.join(invalid or [SYNC_TAB])}")
        credentials_file = Path(
            os.getenv("GOOGLE_SERVICE_ACCOUNT_FILE", "").strip() or DEFAULT_CREDENTIALS_FILE
        )
        return cls(spreadsheet_id, credentials_file, tables)


@dataclass(frozen=True)
class TableSnapshot:
    name: str
    columns: tuple[str, ...]
    rows: list[tuple[Any, ...]]


class HttpSession(Protocol):
    def request(self, method: str, url: str, **kwargs: Any) -> Any: ...


def read_star_tables(database_url: str, tables: Iterable[str]) -> list[TableSnapshot]:
    """Read all mirrored tables from one consistent snapshot."""
    import psycopg
    from psycopg import sql

    snapshots: list[TableSnapshot] = []
    with psycopg.connect(database_url) as connection:
        connection.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY")
        connection.execute("SET LOCAL TIME ZONE 'UTC'")
        for table in tables:
            order_by = TABLE_ORDER.get(table, "1")
            query = sql.SQL("SELECT * FROM {}.{} ORDER BY {}").format(
                sql.Identifier("star"), sql.Identifier(table), sql.SQL(order_by)
            )
            try:
                cursor = connection.execute(query)
            except psycopg.errors.UndefinedTable as error:
                raise SheetsSyncError(f"star.{table} does not exist; initialize the database first") from error
            columns = tuple(column.name for column in cursor.description or ())
            snapshots.append(TableSnapshot(table, columns, cursor.fetchall()))
    return snapshots


def _serial(value: datetime | date) -> float:
    if isinstance(value, datetime):
        if value.tzinfo is not None:
            value = value.astimezone(timezone.utc).replace(tzinfo=None)
        return (value - _SHEETS_EPOCH).total_seconds() / 86400
    return float((value - _SHEETS_EPOCH.date()).days)


def cell(value: Any) -> dict[str, Any]:
    """Convert a database value into Sheets CellData without any string parsing."""
    if value is None:
        return {}
    if isinstance(value, bool):
        return {"userEnteredValue": {"boolValue": value}}
    if isinstance(value, (int, float, Decimal)):
        return {"userEnteredValue": {"numberValue": float(value)}}
    if isinstance(value, datetime):
        return {
            "userEnteredValue": {"numberValue": _serial(value)},
            "userEnteredFormat": {"numberFormat": _DATETIME_FORMAT},
        }
    if isinstance(value, date):
        return {
            "userEnteredValue": {"numberValue": _serial(value)},
            "userEnteredFormat": {"numberFormat": _DATE_FORMAT},
        }
    if isinstance(value, (dict, list)):
        value = json.dumps(value, ensure_ascii=False, default=str)
    return {"userEnteredValue": {"stringValue": str(value)}}


def _row(values: Iterable[Any]) -> dict[str, Any]:
    return {"values": [cell(value) for value in values]}


def _table_requests(sheet_id: int, columns: tuple[str, ...], rows: list[tuple[Any, ...]]) -> list[dict[str, Any]]:
    # Resize first: shrinking removes stale rows/columns from a previous, larger sync.
    # Keep at least one data row because Sheets refuses to freeze every row.
    requests: list[dict[str, Any]] = [{
        "updateSheetProperties": {
            "properties": {
                "sheetId": sheet_id,
                "gridProperties": {
                    "rowCount": max(len(rows) + 1, 2),
                    "columnCount": max(len(columns), 1),
                    "frozenRowCount": 1,
                },
            },
            "fields": "gridProperties.rowCount,gridProperties.columnCount,gridProperties.frozenRowCount",
        }
    }]
    all_rows = [_row(columns), *(_row(row) for row in rows)]
    if not rows:
        all_rows.append({"values": [{} for _ in columns]})
    for start in range(0, len(all_rows), _MAX_ROWS_PER_REQUEST):
        requests.append({
            "updateCells": {
                "start": {"sheetId": sheet_id, "rowIndex": start, "columnIndex": 0},
                "rows": all_rows[start:start + _MAX_ROWS_PER_REQUEST],
                # Clears values/number formats of cells we send as empty; other formatting stays.
                "fields": "userEnteredValue,userEnteredFormat.numberFormat",
            }
        })
    return requests


def build_requests(
    sheet_ids: dict[str, int],
    snapshots: list[TableSnapshot],
    synced_at: datetime,
) -> list[dict[str, Any]]:
    requests: list[dict[str, Any]] = []
    for snapshot in snapshots:
        requests.extend(_table_requests(sheet_ids[snapshot.name], snapshot.columns, snapshot.rows))
    summary: list[tuple[Any, ...]] = [
        ("synced_at_utc", synced_at),
        ("timezone", "All dates and timestamps are UTC."),
        ("note", "Generated from the star schema. Edits on mirrored tabs are overwritten."),
        *((f"rows.{snapshot.name}", len(snapshot.rows)) for snapshot in snapshots),
    ]
    requests.extend(_table_requests(sheet_ids[SYNC_TAB], ("key", "value"), summary))
    return requests


def _batches(requests: list[dict[str, Any]]) -> list[list[dict[str, Any]]]:
    """Group requests so each batchUpdate stays well under the API payload limit."""
    batches: list[list[dict[str, Any]]] = [[]]
    size = 0
    for request in requests:
        request_size = len(json.dumps(request, ensure_ascii=False).encode("utf-8"))
        if batches[-1] and size + request_size > _MAX_BATCH_BYTES:
            batches.append([])
            size = 0
        batches[-1].append(request)
        size += request_size
    return batches


class GoogleSheetsClient:
    def __init__(
        self,
        session: HttpSession,
        spreadsheet_id: str,
        sleep: Callable[[float], None] = time.sleep,
        attempts: int = 4,
    ) -> None:
        self.session = session
        self.spreadsheet_id = spreadsheet_id
        self._sleep = sleep
        self._attempts = attempts

    def _call(self, method: str, suffix: str, **kwargs: Any) -> dict[str, Any]:
        url = f"{SHEETS_API}/{self.spreadsheet_id}{suffix}"
        last_error = ""
        for attempt in range(self._attempts):
            try:
                response = self.session.request(method, url, timeout=60, **kwargs)
            except Exception as error:  # network errors from requests/urllib3
                last_error = f"{type(error).__name__}: {error}"
            else:
                if response.status_code < 400:
                    return response.json() if response.content else {}
                detail = response.text[:500]
                last_error = f"HTTP {response.status_code}: {detail}"
                if response.status_code not in _RETRY_STATUSES:
                    break
            if attempt + 1 < self._attempts:
                self._sleep(min(2 ** attempt, 30))
        raise SheetsSyncError(f"Google Sheets API {method} {suffix or '/'} failed: {last_error}")

    def sheet_ids(self) -> dict[str, int]:
        body = self._call("GET", "", params={"fields": "sheets.properties(sheetId,title)"})
        return {
            str(sheet["properties"]["title"]): int(sheet["properties"]["sheetId"])
            for sheet in body.get("sheets", [])
        }

    def batch_update(self, requests: list[dict[str, Any]]) -> dict[str, Any]:
        return self._call("POST", ":batchUpdate", json={"requests": requests})

    def ensure_tabs(self, titles: Iterable[str]) -> dict[str, int]:
        existing = self.sheet_ids()
        missing = [title for title in titles if title not in existing]
        if missing:
            reply = self.batch_update([{"addSheet": {"properties": {"title": title}}} for title in missing])
            for added in reply.get("replies", []):
                properties = added.get("addSheet", {}).get("properties", {})
                existing[str(properties["title"])] = int(properties["sheetId"])
        return existing


def authorized_session(credentials_file: Path) -> HttpSession:
    if not credentials_file.is_file():
        raise SheetsSyncError(
            f"Google service-account key not found at {credentials_file}; "
            "set GOOGLE_SERVICE_ACCOUNT_FILE or place the key in ./secrets"
        )
    from google.auth.transport.requests import AuthorizedSession
    from google.oauth2 import service_account

    credentials = service_account.Credentials.from_service_account_file(
        str(credentials_file), scopes=[SHEETS_SCOPE]
    )
    return AuthorizedSession(credentials)


def sync_star_to_sheets(
    database_url: str,
    config: SheetsConfig,
    session: HttpSession | None = None,
    now: datetime | None = None,
) -> dict[str, int]:
    """Mirror the configured star tables; returns the row count per table."""
    snapshots = read_star_tables(database_url, config.tables)
    client = GoogleSheetsClient(session or authorized_session(config.credentials_file), config.spreadsheet_id)
    sheet_ids = client.ensure_tabs([*config.tables, SYNC_TAB])
    requests = build_requests(sheet_ids, snapshots, now or datetime.now(timezone.utc))
    for batch in _batches(requests):
        client.batch_update(batch)
    counts = {snapshot.name: len(snapshot.rows) for snapshot in snapshots}
    logger.info("Synced star tables to Google Sheets: %s", counts)
    return counts
