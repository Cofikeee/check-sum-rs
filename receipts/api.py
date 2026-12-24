from __future__ import annotations

from datetime import date, datetime
from decimal import Decimal, InvalidOperation
import json
import os
import re
import secrets
from urllib.parse import parse_qs, urlsplit
from uuid import UUID

import psycopg
from fastapi import Depends, FastAPI, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field

from .bank import RateUnavailable, Statement, import_statement
from .chat import ChatMessage, respond
from .chat_purchase import BELGRADE, ChatPurchase
from .duplicates import Decision, resolve, review, warn_draft
from .edits import EditPurchase, edit_purchase
from .sync import manifest
from .catalogue import CatalogueEdits, ProductVisibility
from .prices import edit_catalogue, prices, set_visibility
from .updates import android_release, download_apk
from .usage import summary
from .family import FamilyLedger
from .family_backup import database_backup
from .input_parser import InputParseError, parse_input
from .verification import ReceiptVerificationClient, VerificationError, VerificationUnavailable


class Scan(BaseModel):
    url: str = Field(min_length=1, max_length=8192)


class DeletePurchase(BaseModel):
    id: int = Field(strict=True, gt=0, le=2**63 - 1)
    manual: bool = Field(strict=True)
    version: int | None = Field(default=None, strict=True, ge=0, lt=2**63)


class RestorePurchase(BaseModel):
    id: int = Field(strict=True, gt=0, lt=2**63)


class Purchase(BaseModel):
    purchased: date | None = None
    request_id: UUID
    text: str = Field(min_length=1, max_length=500)
    amount: Decimal = Field(gt=0, max_digits=14, decimal_places=2)


class RequestGuard:
    """Reject missing credentials before FastAPI buffers JSON, including streamed bodies."""

    def __init__(self, app, members):
        self.app = app
        self.members = members

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http":
            return await self.app(scope, receive, send)
        request = Request(scope)
        auth = request.headers.get("authorization", "").encode()
        for name, key in self.members.items():
            if secrets.compare_digest(auth, f"Bearer {key}".encode()):
                request.state.member = name
                break
        else:
            return await JSONResponse({"detail": "Проверь ключ доступа"}, status_code=401)(scope, receive, send)

        limit = {"/v1/chat/message": 3_000_000, "/v1/statement": 512_000}.get(scope["path"], 64_000)
        length = request.headers.get("content-length", "")
        if length.isdecimal() and (len(length) > 10 or int(length) > limit):
            return await JSONResponse({"detail": "Слишком большой запрос"}, status_code=413)(scope, receive, send)

        async def bounded_receive():
            nonlocal limit
            message = await receive()
            limit -= len(message.get("body", b""))
            if limit < 0:
                raise HTTPException(413, "Слишком большой запрос")
            return message

        await self.app(scope, bounded_receive, send)


def make_app(ledger: FamilyLedger, verifier: ReceiptVerificationClient, members: dict[str, str]):
    if not isinstance(members, dict) or not members or any(
        not name.strip() or not isinstance(token, str) or not re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", token)
        for name, token in members.items()
    ) or len(set(members.values())) != len(members):
        raise RuntimeError("Set FAMILY_KEYS to a JSON object with distinct random keys (32-128 characters)")
    if not verifier.allowed_hosts:
        raise RuntimeError("QR_ALLOWED_HOSTS must not be empty")

    def authenticate(request: Request, response: Response) -> str:
        response.headers["Cache-Control"] = "no-store"
        return request.state.member

    app = FastAPI(openapi_url=None)
    app.add_middleware(RequestGuard, members=members)

    def parse_month(month: str):
        try:
            start = date.fromisoformat(month + "-01")
            if start.strftime("%Y-%m") != month:
                raise ValueError
        except ValueError:
            raise HTTPException(400, "Укажи месяц в формате ГГГГ-ММ")
        return start

    @app.get("/v1/history")
    def history(month: str, member: str = Depends(authenticate)):
        return dict(ledger.history(parse_month(month)), member=member)

    @app.get("/v1/sync")
    def sync(since: str | None = None, member: str = Depends(authenticate)):
        return manifest(ledger, since)

    @app.get("/v1/prices")
    def price_report(month: str, compare: bool = False, include_hidden: bool = False,
                     member: str = Depends(authenticate)):
        return prices(ledger, parse_month(month), compare=compare, include_hidden=include_hidden)

    @app.post("/v1/prices/visibility")
    def price_visibility(body: ProductVisibility, member: str = Depends(authenticate)):
        return set_visibility(ledger, body)

    @app.post("/v1/prices/catalogue")
    def set_price_attributes(body: CatalogueEdits, member: str = Depends(authenticate)):
        return edit_catalogue(ledger, body)

    @app.get("/v1/duplicates")
    def duplicates(member: str = Depends(authenticate)):
        return review(ledger)

    @app.post("/v1/duplicates/resolve")
    def decide(body: Decision, member: str = Depends(authenticate)):
        return resolve(ledger, body)

    @app.post("/v1/purchases/edit")
    def edit(body: EditPurchase, member: str = Depends(authenticate)):
        return edit_purchase(ledger, member, body)

    @app.get("/v1/android")
    def release(member: str = Depends(authenticate)):
        return android_release()

    @app.get("/v1/android/apk")
    def apk(member: str = Depends(authenticate)):
        return download_apk()

    @app.get("/v1/usage")
    def usage(month: str, member: str = Depends(authenticate)):
        return summary(ledger.database_url, parse_month(month))

    @app.post("/v1/chat/message")
    def chat_message(body: ChatMessage, member: str = Depends(authenticate)):
        if body.photo_id and ledger.has_photo(body.photo_id):
            return {"reply": "Этот чек уже есть в истории. Повторно не добавляю.",
                    "duplicate": True, "draft": None, "usd": None}
        result = respond(ledger.database_url, body)
        if result["draft"]:
            notice = warn_draft(ledger, ChatPurchase.model_validate(result["draft"]))
            if notice:
                result["warning"] = notice
        return result

    @app.post("/v1/purchases/delete")
    def delete_purchase(body: DeletePurchase, member: str = Depends(authenticate)):
        return {"deleted": ledger.delete_purchase(manual=body.manual, purchase_id=body.id, version=body.version)}

    @app.get("/v1/trash")
    def trash(member: str = Depends(authenticate)):
        with ledger._connection() as db:
            rows = db.execute("""
                SELECT id, manual, shop, purchase_date AS date, amount::text, currency,
                       to_char(expires_at, 'DD.MM.YYYY HH24:MI') AS expires
                FROM meta.purchase_trash WHERE expires_at > now() ORDER BY deleted_at DESC, id DESC
            """).fetchall()
            return {"entries": rows}

    @app.post("/v1/trash/restore")
    def restore(body: RestorePurchase, member: str = Depends(authenticate)):
        try:
            with ledger._connection() as db:
                day = db.execute("SELECT stg.restore_purchase(%s) AS day", (body.id,)).fetchone()["day"]
                if day is None:
                    raise HTTPException(404, "Срок хранения истёк или запись уже восстановлена")
                return {"month": day.strftime("%Y-%m")}
        except psycopg.errors.UniqueViolation:
            raise HTTPException(409, "Эта покупка уже есть в истории. Дубль не добавлен")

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
        except VerificationUnavailable:
            raise HTTPException(503, "Сервис проверки временно недоступен. Повторим автоматически")
        except VerificationError:
            raise HTTPException(422, "Не удалось получить полный чек. Проверь ссылку или повтори позже")
        if (parsed.receipt_type or "").strip().casefold() in {
            "1", "2", "3", "training", "obuka", "обука", "proforma", "predračun", "predracun", "предрачун",
            "copy", "kopija", "копија",
        }:
            raise HTTPException(422, "Это учебный чек, предварительный расчёт или копия. Нужен чек продажи")
        parsed.qr_url = url
        return ledger.scan(parsed, member)

    @app.post("/v1/chat/purchases")
    def chat_purchase(body: ChatPurchase, member: str = Depends(authenticate)):
        try:
            receipt = body.receipt()
        except RateUnavailable:
            raise HTTPException(503, "Нет курса на дату покупки. Ничего не добавлено")
        except ValueError as error:
            raise HTTPException(400, str(error))
        return ledger.save_receipt(receipt, member, body.request_id)

    @app.post("/v1/manual")
    def manual(body: Purchase, member: str = Depends(authenticate)):
        try:
            draft = parse_input(body.text)
            if (not draft.quantity.is_finite() or not Decimal("0.0001") <= draft.quantity <= 1_000_000
                    or "\x00" in body.text):
                raise ValueError
        except (InputParseError, InvalidOperation, ValueError):
            raise HTTPException(400, "Проверь магазин, товар, единицу и количество")
        if body.purchased and not date(2000, 1, 1) <= body.purchased <= datetime.now(BELGRADE).date():
            raise HTTPException(400, "Проверь дату покупки")
        return ledger.manual(member, body.request_id, draft, body.amount, body.purchased)

    return app


def create_app():
    ledger = FamilyLedger(os.environ["DATABASE_URL"])
    hosts = os.getenv("QR_ALLOWED_HOSTS", "suf.purs.gov.rs,tap.suf.purs.gov.rs,*.suf.purs.gov.rs")
    verifier = ReceiptVerificationClient(hosts.split(","), float(os.getenv("QR_TIMEOUT_SECONDS", "20")),
                                         int(os.getenv("QR_MAX_RESPONSE_BYTES", "2000000")))
    app = make_app(ledger, verifier, json.loads(os.environ["FAMILY_KEYS"]))
    ledger.prepare()
    return app
