"""TaxCore JSON and 40-column journal formats."""
from __future__ import annotations

from datetime import datetime, timezone
from decimal import Decimal
import json
import re
from typing import Any

from .models import ParsedReceipt, ReceiptItemDraft
from .packaging import sale_quantity, sale_unit


class FiscalReceiptError(ValueError):
    """The portal response is incomplete or inconsistent."""


def is_refund(value: Any) -> bool:
    return str(value).strip().casefold() in {"1", "refund", "refundacija", "рефундација"}


def _datetime(value: str | None) -> datetime | None:
    if not value:
        return None
    parsed = datetime.fromisoformat(str(value).strip().replace("Z", "+00:00"))
    return parsed if parsed.tzinfo is not None else parsed.replace(tzinfo=timezone.utc)


def _receipt_decimal(value: Any) -> Decimal | None:
    if value is None or value == "":
        return None
    if isinstance(value, str):
        value = value.strip().replace(" ", "")
        if "," in value and "." in value:
            value = value.replace(".", "").replace(",", ".") if value.rfind(",") > value.rfind(".") else value.replace(",", "")
        elif "," in value:
            value = value.replace(",", ".")
    result = Decimal(str(value))
    if not result.is_finite():
        raise FiscalReceiptError("Invalid receipt amount")
    return result


def _fiscal_label(value: Any, labels: dict[int, str]) -> str | None:
    if value is None:
        return None
    try:
        return labels.get(int(value), str(value))
    except (TypeError, ValueError):
        return str(value)


def _tax_total_from_journal(journal: str) -> Decimal | None:
    match = re.search(
        r"(?:Total\s+Tax|Укупан\s+(?:износ\s+)?порез[а]?|Ukupan\s+porez)\s*:\s*([\d., ]+)",
        journal,
        re.IGNORECASE,
    )
    return _receipt_decimal(match.group(1)) if match else None


_JOURNAL_AMOUNT = r"-?\d{1,3}(?:\.\d{3})*,\d{2}"
_JOURNAL_QUANTITY = r"-?\d{1,3}(?:\.\d{3})*(?:,\d+)?"
_JOURNAL_VALUES_LINE = re.compile(
    rf"^\s*(?P<price>{_JOURNAL_AMOUNT})\s+(?P<quantity>{_JOURNAL_QUANTITY})\s+(?P<total>{_JOURNAL_AMOUNT})\s*$"
)
_JOURNAL_TAX_LABEL = re.compile(r"\s*\((?P<label>[^()\s]{1,3})\)\s*$")


def parse_journal_items(journal: str) -> list[ReceiptItemDraft]:
    """Read line items from the printed fiscal journal (TaxCore 40-column layout).

    Item names wrap at the column width without a separator, so wrapped lines are
    concatenated as-is; the next "price quantity total" line closes the item.
    """
    lines = journal.splitlines()
    start = next(
        (index for index, line in enumerate(lines) if line.strip().casefold() in {"артикли", "artikli"}),
        None,
    )
    if start is None:
        return []
    items: list[ReceiptItemDraft] = []
    name_parts: list[str] = []
    for line in lines[start + 1:]:
        stripped = line.strip()
        if not stripped or set(stripped) == {"="}:
            continue
        if stripped.casefold().startswith(("назив", "naziv")) and not name_parts:
            continue
        if set(stripped) == {"-"} or stripped.casefold().startswith(("укупан износ", "ukupan iznos")):
            break
        values = _JOURNAL_VALUES_LINE.match(line)
        if values is None:
            name_parts.append(line)
            continue
        if not name_parts:
            raise FiscalReceiptError("The fiscal journal has an item amount without a name.")
        name = "".join(name_parts).strip()
        name_parts = []
        tax_symbol = None
        label = _JOURNAL_TAX_LABEL.search(name)
        if label is not None:
            tax_symbol = label.group("label")
            name = name[:label.start()].rstrip()
        items.append(ReceiptItemDraft(
            position=len(items) + 1,
            name_source=name,
            quantity=_receipt_decimal(values.group("quantity")),
            unit=sale_unit(name),
            unit_price=_receipt_decimal(values.group("price")),
            line_total=_receipt_decimal(values.group("total")),
            tax_symbol=tax_symbol,
        ))
    if name_parts:
        raise FiscalReceiptError("The fiscal journal ends inside an item.")
    return items


def parse_taxcore(payload: dict[str, Any], url: str | None) -> ParsedReceipt:
    if payload.get("isValid") is False:
        raise FiscalReceiptError("The fiscal portal marked this receipt as invalid.")

    request = payload.get("invoiceRequest")
    result = payload.get("invoiceResult")
    if not isinstance(request, dict) or not isinstance(result, dict):
        raise FiscalReceiptError("The fiscal portal response is missing receipt data.")

    fiscal_number = str(result.get("invoiceNumber") or "").strip()
    if not fiscal_number:
        raise FiscalReceiptError("The fiscal portal response is missing the receipt number.")

    journal = str(payload.get("journal") or "")
    payment_labels = {
        0: "Other",
        1: "Cash",
        2: "Card",
        3: "Check",
        4: "Wire transfer",
        5: "Voucher",
        6: "Mobile money",
    }
    payment_details: list[dict[str, str | None]] = []
    for payment in request.get("payments") or []:
        if not isinstance(payment, dict):
            continue
        payment_type = payment.get("paymentType")
        payment_name = _fiscal_label(payment_type, payment_labels)
        payment_details.append({
            "name": payment_name,
            "code": str(payment_type) if payment_type is not None else None,
            "amount": str(payment.get("amount")) if payment.get("amount") is not None else None,
        })

    items: list[ReceiptItemDraft] = []
    for item in request.get("items") or []:
        if not isinstance(item, dict):
            continue
        position = len(items) + 1
        name = str(item.get("name") or "").strip() or f"Item {position}"
        quantity_text, unit = sale_quantity(item.get("quantity"), name, item.get("unitOfMeasure")
                                           or item.get("measurementUnit") or item.get("unit") or item.get("uom"))
        quantity = _receipt_decimal(quantity_text)
        unit_price = _receipt_decimal(item.get("unitPrice"))
        # TaxCore names the line amount totalAmount; keep totalPrice for older payloads.
        line_total = _receipt_decimal(
            item.get("totalAmount") if item.get("totalAmount") is not None else item.get("totalPrice")
        )
        if line_total is None and quantity is not None and unit_price is not None:
            line_total = (quantity * unit_price).quantize(Decimal("0.01"))
        labels = item.get("labels")
        items.append(ReceiptItemDraft(
            position=position,
            name_source=name,
            quantity=quantity,
            unit=unit,
            unit_price=unit_price,
            line_total=line_total,
            tax_symbol=str(labels[0]) if isinstance(labels, list) and labels else None,
        ))
    gross_total = _receipt_decimal(result.get("totalAmount"))
    if not items:
        # The verification JSON does not always include structured items; the printed
        # journal always does. Accept it only when it reconciles with the receipt total.
        items = parse_journal_items(journal)
        journal_total = sum((item.line_total or Decimal("0") for item in items), Decimal("0"))
        refund = is_refund(request.get("transactionType"))
        if (items and gross_total is not None and journal_total != gross_total
                and not (refund and journal_total == -gross_total)):
            raise FiscalReceiptError(
                f"The receipt items ({journal_total}) do not add up to the receipt total ({gross_total}); "
                "the receipt was not saved."
            )
    if not items:
        raise FiscalReceiptError("The fiscal portal returned no line items; the receipt was not saved.")

    buyer_value = request.get("buyer")
    buyer = (
        json.dumps(buyer_value, ensure_ascii=False, sort_keys=True)
        if isinstance(buyer_value, (dict, list))
        else str(buyer_value).strip() if buyer_value is not None else None
    )
    return ParsedReceipt(
        merchant_name_source=str(request.get("businessName") or "").strip() or None,
        receipt_datetime=_datetime(result.get("sdcTime") or request.get("posTime")),
        currency="RSD",
        gross_total=gross_total,
        tax_total=_tax_total_from_journal(journal),
        payment_method="; ".join(
            detail["name"] for detail in payment_details if detail["name"]
        ) or None,
        fiscal_receipt_number=fiscal_number,
        items=items,
        raw_text=journal,
        qr_url=url,
        merchant_tax_id=str(request.get("taxId") or "").strip() or None,
        merchant_location_name=str(request.get("locationName") or "").strip() or None,
        merchant_administrative_unit=str(request.get("administrativeUnit") or "").strip() or None,
        merchant_city=str(request.get("city") or "").strip() or None,
        merchant_address=str(request.get("address") or "").strip() or None,
        merchant_cashier=str(request.get("cashier") or "").strip() or None,
        buyer=buyer,
        fiscal_esir=str(request.get("requestedBy") or "").strip() or None,
        receipt_type=_fiscal_label(request.get("invoiceType"), {
            0: "Normal", 1: "Proforma", 2: "Copy", 3: "Training", 4: "Advance",
        }),
        transaction_type=_fiscal_label(request.get("transactionType"), {0: "Sale", 1: "Refund"}),
        payment_details=payment_details,
    )
