"""Device Token SHA-256 authentication, bootstrap key check, and dual-mode media auth."""

import hashlib
import hmac
import secrets
from datetime import UTC, datetime
from typing import Annotated

from fastapi import Depends, Header
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.services.media_signer import (
    MediaKind,
    validate_task_id,
    verify_signed_media_params,
)

LAST_SEEN_THROTTLE_SECONDS = 60


def generate_device_token() -> str:
    """Generate a cryptographically random 256-bit hex Device Token."""
    return secrets.token_hex(32)


def hash_device_token(raw_token: str) -> str:
    """Compute SHA-256 hex digest of a Device Token (stored in devices.token_hash)."""
    return hashlib.sha256(raw_token.encode("utf-8")).hexdigest()


def verify_bootstrap_key(
    x_admin_bootstrap_key: Annotated[str | None, Header(alias="X-Admin-Bootstrap-Key")] = None,
) -> None:
    """Verify X-Admin-Bootstrap-Key in constant time for device pairing."""
    expected = get_settings().admin_bootstrap_key
    if not x_admin_bootstrap_key or not expected:
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Missing or invalid bootstrap key.",
            status_code=401,
        )
    if not hmac.compare_digest(x_admin_bootstrap_key, expected):
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Missing or invalid bootstrap key.",
            status_code=401,
        )


def _extract_bearer_token(authorization: str | None) -> str:
    if not authorization:
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Missing Authorization header.",
            status_code=401,
        )
    parts = authorization.split(" ", 1)
    if len(parts) != 2 or parts[0].lower() != "bearer":
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Invalid Authorization scheme.",
            status_code=401,
        )
    raw_token = parts[1].strip()
    if not (1 <= len(raw_token) <= 256):
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Invalid Bearer token format.",
            status_code=401,
        )
    return raw_token


async def authenticate_bearer_token(
    authorization: str | None,
    db: AsyncSession,
) -> Device:
    """Authenticate an Android device via SHA-256 hashed Bearer token."""
    raw_token = _extract_bearer_token(authorization)
    digest = hash_device_token(raw_token)

    result = await db.execute(select(Device).where(Device.token_hash == digest))
    device = result.scalar_one_or_none()

    if device is None or not hmac.compare_digest(device.token_hash, digest):
        raise AppError(
            code=ErrorCode.UNAUTHORIZED,
            message="Invalid device token.",
            status_code=401,
        )

    if not device.is_active:
        raise AppError(
            code=ErrorCode.DEVICE_REVOKED,
            message="Device token has been revoked.",
            status_code=401,
        )

    now = datetime.now(UTC)
    should_update = device.last_seen_at is None
    if device.last_seen_at is not None:
        last_seen = (
            device.last_seen_at.replace(tzinfo=UTC)
            if device.last_seen_at.tzinfo is None
            else device.last_seen_at
        )
        should_update = (now - last_seen).total_seconds() >= LAST_SEEN_THROTTLE_SECONDS

    if should_update:
        device.last_seen_at = now
        await db.commit()

    return device


async def get_current_device(
    db: Annotated[AsyncSession, Depends(get_db)],
    authorization: Annotated[str | None, Header(alias="Authorization")] = None,
) -> Device:
    """FastAPI dependency returning the authenticated active Device."""
    return await authenticate_bearer_token(authorization=authorization, db=db)


async def verify_media_access(
    task_id: str,
    media_kind: MediaKind,
    authorization: str | None,
    exp: int | None,
    sig: str | None,
    db: AsyncSession,
) -> None:
    """Authorize media downloads via Device Bearer token OR short-lived HMAC signature."""
    validate_task_id(task_id)
    if authorization:
        await authenticate_bearer_token(authorization=authorization, db=db)
        return
    if exp is not None or sig is not None:
        verify_signed_media_params(task_id=task_id, media_kind=media_kind, exp=exp, sig=sig)
        return
    raise AppError(
        code=ErrorCode.UNAUTHORIZED,
        message="Missing authentication credentials.",
        status_code=401,
    )
