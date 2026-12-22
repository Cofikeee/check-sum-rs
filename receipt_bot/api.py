from __future__ import annotations

from datetime import date
from decimal import Decimal, InvalidOperation
import json
import os
import re
import secrets
from urllib.parse import parse_qs, urlsplit
from uuid import UUID

from fastapi import Depends, FastAPI, Header, HTTPException, Response
from pydantic import BaseModel, Field

from .bank import RateUnavailable, Statement, import_statement
from .family import FamilyLedger
from .family_backup import database_backup
from .input_parser import InputParseError, parse_input
from .verification import ReceiptVerificationClient, VerificationError


class Scan(BaseModel):
    url: str = Field(min_length=1, max_length=8192)


class Purchase(BaseModel):
    request_id: UUID
    text: str = Field(min_length=1, max_length=500)
    amount: Decimal = Field(gt=0, max_digits=14, decimal_places=2)


def make_app(ledger: FamilyLedger, verifier: ReceiptVerificationClient, members: dict[str, str]):
    if not isinstance(members, dict) or not members or any(
        not name.strip() or not isinstance(token, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", token)
        for name, token in members.items()
    ) or len(set(members.values())) != len(members):
        raise RuntimeError("Set FAMILY_KEYS to a JSON object with distinct random keys (32-128 characters)")
    if not verifier.allowed_hosts:
        raise RuntimeError("QR_ALLOWED_HOSTS must not be empty")

    def authenticate(response: Response, authorization: str = Header(default="")) -> str:
        response.headers["Cache-Control"] = "no-store"
        for name, key in members.items():
            if secrets.compare_digest(authorization.encode(), f"Bearer {key}".encode()):
                return name
        raise HTTPException(401, "Проверьте ключ доступа")

    app = FastAPI(openapi_url=None)

    @app.get("/v1/history")
    def history(month: str, member: str = Depends(authenticate)):
        try:
            start = date.fromisoformat(month + "-01")
            if start.strftime("%Y-%m") != month:
                raise ValueError
        except ValueError:
            raise HTTPException(400, "Укажите месяц в формате ГГГГ-ММ")
        return dict(ledger.history(start), member=member)

    @app.post("/v1/statement")
    def statement(body: Statement, member: str = Depends(authenticate)):
        try:
            return import_statement(ledger, member, body)
        except RateUnavailable:
            raise HTTPException(503, "Нет курса на дату покупки. Ничего не добавлено")
        except ValueError as error:
            raise HTTPException(400, str(error))

    @app.get("/v1/backup")
    def backup(member: str = Depends(authenticate)):
        return database_backup()

    @app.get("/v1/suggestions")
    def suggestions(member: str = Depends(authenticate)):
        return {"items": ledger.suggestions()}

    @app.post("/v1/scan")
    def scan(body: Scan, member: str = Depends(authenticate)):
        url = body.url.strip()
        try:
            parts = urlsplit(url)
            if (parts.scheme != "https" or not parts.hostname or parts.username is not None
                    or parts.port not in (None, 443) or "\\" in url or parts.fragment
                    or parts.path.rstrip("/") != "/v" or not parse_qs(parts.query).get("vl")
                    or not any(verifier._host_matches(parts.hostname, h) for h in verifier.allowed_hosts)):
                raise ValueError
        except ValueError:
            raise HTTPException(400, "Нужен QR-код сербского фискального чека")
        existing = ledger.find(url)
        if existing:
            return dict(existing, duplicate=True)
        try:
            parsed, _ = verifier.fetch(url)
        except VerificationError:
            raise HTTPException(422, "Не удалось получить полный чек. Проверьте ссылку или повторите позже")
        parsed.qr_url = url
        return ledger.scan(parsed, member)

    @app.post("/v1/manual")
    def manual(body: Purchase, member: str = Depends(authenticate)):
        try:
            draft = parse_input(body.text)
            if not draft.quantity.is_finite() or draft.quantity > 1_000_000 or "\x00" in body.text:
                raise ValueError
        except (InputParseError, InvalidOperation, ValueError):
            raise HTTPException(400, "Проверьте магазин, товар, единицу и количество")
        return ledger.manual(member, body.request_id, body.text, draft, body.amount)

    return app


def create_app():
    ledger = FamilyLedger(os.environ["DATABASE_URL"], schema=os.getenv("FAMILY_SCHEMA", "bronze"))
    hosts = os.getenv("QR_ALLOWED_HOSTS", "suf.purs.gov.rs,tap.suf.purs.gov.rs,*.suf.purs.gov.rs")
    verifier = ReceiptVerificationClient(hosts.split(","), float(os.getenv("QR_TIMEOUT_SECONDS", "20")),
                                         int(os.getenv("QR_MAX_RESPONSE_BYTES", "2000000")))
    app = make_app(ledger, verifier, json.loads(os.environ["FAMILY_KEYS"]))
    ledger.prepare()
    return app
