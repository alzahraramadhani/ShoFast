"""Task ID generation/validation and short-lived HMAC signed media URL service."""

import hashlib
import hmac
import re
import time
import uuid
from typing import Literal

from app.config import get_settings
from app.errors import AppError, ErrorCode

TASK_ID_PATTERN = re.compile(r"^[a-zA-Z0-9_-]{16,64}$")
HEX64_PATTERN = re.compile(r"^[a-fA-F0-9]{64}$")

MediaKind = Literal["video", "thumbnail"]


def generate_task_id() -> str:
    """Generate a high-entropy (>=128-bit) task identifier safe against guessing and CWE-22."""
    return f"sf_{uuid.uuid4().hex}"


def validate_task_id(task_id: str) -> str:
    """Enforce strict task_id allowlist regex to prevent path traversal (CWE-22)."""
    if not TASK_ID_PATTERN.fullmatch(task_id):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Invalid task_id format.",
            status_code=400,
        )
    return task_id


def _compute_media_signature(
    task_id: str, media_kind: MediaKind, exp: int, secret: str
) -> str:
    payload = f"{media_kind}:{task_id}:{exp}".encode()
    return hmac.new(secret.encode("utf-8"), payload, hashlib.sha256).hexdigest()


def sign_media_params(
    task_id: str,
    media_kind: MediaKind,
    ttl_seconds: int | None = None,
    now: int | None = None,
) -> tuple[int, str]:
    """Produce (exp, sig) HMAC parameters scoped by media_kind and task_id."""
    validate_task_id(task_id)
    settings = get_settings()
    current_ts = int(time.time()) if now is None else now
    ttl = ttl_seconds if ttl_seconds is not None else settings.media_url_ttl_seconds
    exp = current_ts + ttl
    sig = _compute_media_signature(task_id, media_kind, exp, settings.media_signing_secret)
    return exp, sig


def build_signed_media_url(
    base_url: str,
    task_id: str,
    media_kind: MediaKind,
    ttl_seconds: int | None = None,
) -> str:
    """Build full short-lived signed URL for ExoPlayer video or Coil thumbnail loading."""
    exp, sig = sign_media_params(task_id=task_id, media_kind=media_kind, ttl_seconds=ttl_seconds)
    clean_base = base_url.rstrip("/")
    route = "videos/download" if media_kind == "video" else "thumbnails"
    return f"{clean_base}/api/v1/{route}/{task_id}?exp={exp}&sig={sig}"


def verify_signed_media_params(
    task_id: str,
    media_kind: MediaKind,
    exp: int | None,
    sig: str | None,
    now: int | None = None,
) -> None:
    """Verify signed media query parameters using constant-time HMAC comparison."""
    validate_task_id(task_id)
    if exp is None or sig is None or not HEX64_PATTERN.fullmatch(sig):
        raise AppError(
            code=ErrorCode.INVALID_MEDIA_SIGNATURE,
            message="Invalid media URL signature.",
            status_code=401,
        )

    current_ts = int(time.time()) if now is None else now
    if exp < current_ts:
        raise AppError(
            code=ErrorCode.MEDIA_SIGNATURE_EXPIRED,
            message="Media URL signature has expired.",
            status_code=401,
        )

    settings = get_settings()
    expected = _compute_media_signature(task_id, media_kind, exp, settings.media_signing_secret)
    if not hmac.compare_digest(expected, sig.lower()):
        raise AppError(
            code=ErrorCode.INVALID_MEDIA_SIGNATURE,
            message="Invalid media URL signature.",
            status_code=401,
        )
