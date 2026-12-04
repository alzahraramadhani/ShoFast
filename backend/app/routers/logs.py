"""Automation logs listing, idempotent creation, PII redaction, and unread ack endpoints."""

import re
import uuid
from datetime import UTC, datetime
from typing import Annotated

from fastapi import APIRouter, Depends, Query
from fastapi.responses import JSONResponse
from sqlalchemy import func, select, update
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import AutomationLog, Device, LogStatus
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import get_current_device
from app.models.schemas import (
    AutomationLogCreateRequest,
    AutomationLogListResponse,
    AutomationLogResponse,
    LogAckReadRequest,
    LogAckReadResponse,
)
from app.routers.events import event_bus
from app.routers.settings import resolve_target_device

router = APIRouter(prefix="/api/v1/logs", tags=["Logs"])

_EMAIL_RE = re.compile(r"[\w.+-]+@[\w-]+\.[\w.-]+")
_CURRENCY_RE = re.compile(r"Rp\.?\s?\d[\d.,]*", re.IGNORECASE)
_LONG_DIGITS_RE = re.compile(r"\b\d{6,}\b")
MAX_NODE_DUMP_LEN = 4096


def redact_node_dump(raw: str | None) -> str | None:
    """Strip emails, Indonesian currency amounts, and >=6-digit numbers from node dumps."""
    if raw is None:
        return None
    redacted = _EMAIL_RE.sub("[REDACTED]", raw)
    redacted = _CURRENCY_RE.sub("[REDACTED]", redacted)
    redacted = _LONG_DIGITS_RE.sub("[REDACTED]", redacted)
    return redacted[:MAX_NODE_DUMP_LEN]


@router.get("", response_model=AutomationLogListResponse)
async def list_automation_logs(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    device_id: Annotated[uuid.UUID | None, Query()] = None,
    queue_item_id: Annotated[uuid.UUID | None, Query()] = None,
    unread_only: Annotated[bool, Query()] = False,
    limit: Annotated[int, Query(ge=1, le=100)] = 30,
) -> AutomationLogListResponse:
    """List automation logs and compute unread error badge count for the target device."""
    target = await resolve_target_device(db, current_device, device_id)

    stmt = select(AutomationLog).where(AutomationLog.device_id == target.id)
    if queue_item_id is not None:
        stmt = stmt.where(AutomationLog.queue_item_id == queue_item_id)
    if unread_only:
        stmt = stmt.where(AutomationLog.is_read.is_(False))
    stmt = stmt.order_by(AutomationLog.created_at.desc()).limit(limit)

    logs_result = await db.execute(stmt)
    logs = list(logs_result.scalars().all())

    unread_stmt = select(func.count()).select_from(AutomationLog).where(
        AutomationLog.device_id == target.id,
        AutomationLog.is_read.is_(False),
        AutomationLog.status == LogStatus.ERROR,
    )
    unread_count = int((await db.execute(unread_stmt)).scalar_one() or 0)

    return AutomationLogListResponse(
        items=[AutomationLogResponse.model_validate(item) for item in logs],
        unread_error_count=unread_count,
    )


@router.post(
    "",
    response_model=AutomationLogResponse,
    responses={
        200: {"model": AutomationLogResponse, "description": "Idempotent duplicate recorded"},
        201: {"model": AutomationLogResponse, "description": "Log created"},
    },
)
async def create_automation_log(
    body: AutomationLogCreateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> JSONResponse:
    """Idempotently record a PII-redacted automation log entry for the current device."""
    existing_result = await db.execute(
        select(AutomationLog).where(AutomationLog.client_event_id == body.client_event_id)
    )
    existing = existing_result.scalar_one_or_none()
    if existing is not None:
        if existing.device_id != current_device.id:
            raise AppError(
                code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
                message="client_event_id belongs to another device.",
                status_code=403,
            )
        payload = AutomationLogResponse.model_validate(existing).model_dump(mode="json")
        return JSONResponse(status_code=200, content=payload)

    entry = AutomationLog(
        client_event_id=body.client_event_id,
        device_id=current_device.id,
        queue_item_id=body.queue_item_id,
        step_name=body.step_name,
        status=body.status,
        message=body.message,
        debug_node_dump=redact_node_dump(body.debug_node_dump),
    )
    db.add(entry)
    await db.commit()
    await db.refresh(entry)

    event_bus.publish(
        current_device.owner_id,
        "log.created",
        {
            "log_id": str(entry.id),
            "device_id": str(current_device.id),
            "status": entry.status.value,
            "step_name": entry.step_name,
        },
    )

    payload = AutomationLogResponse.model_validate(entry).model_dump(mode="json")
    return JSONResponse(status_code=201, content=payload)


@router.post("/ack-read", response_model=LogAckReadResponse)
async def acknowledge_logs_read(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    body: LogAckReadRequest | None = None,
) -> LogAckReadResponse:
    """Mark unread logs strictly belonging to the authenticated device as read."""
    if body is not None and body.log_ids is not None and len(body.log_ids) == 0:
        return LogAckReadResponse(acknowledged_count=0)

    stmt = (
        update(AutomationLog)
        .where(
            AutomationLog.device_id == current_device.id,
            AutomationLog.is_read.is_(False),
        )
        .values(is_read=True, acknowledged_at=datetime.now(UTC))
    )
    if body is not None and body.log_ids:
        stmt = stmt.where(AutomationLog.id.in_(body.log_ids))

    result = await db.execute(stmt)
    await db.commit()
    return LogAckReadResponse(acknowledged_count=int(result.rowcount or 0))
