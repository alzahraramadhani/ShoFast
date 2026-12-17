"""Async yt-dlp TikTok downloader with anti-SSRF guard and per-device duplicate check."""

import asyncio
import hashlib
import json
import logging
import sys
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import QueueItem, QueueStatus
from app.errors import AppError, ErrorCode
from app.services.media_signer import generate_task_id, validate_task_id
from app.services.url_validator import DnsResolver, validate_external_url

logger = logging.getLogger(__name__)

# TikTokIE ('TikTok') handles full video URLs; TikTokVMIE ('vm.tiktok') handles vt/vm shortlinks.
TIKTOK_ALLOWED_EXTRACTORS = "TikTok,vm.tiktok"


@dataclass(frozen=True)
class TikTokDownloadResult:
    """Metadata and local file path produced by yt-dlp."""

    task_id: str
    tiktok_video_id: str
    author: str
    title: str
    duration_sec: int
    size_bytes: int
    resolution: str
    raw_file_path: Path
    file_hash_sha256: str


def build_ytdlp_command(
    validated_url: str,
    output_path: Path,
    max_filesize_mb: int,
    proxy: str = "",
) -> list[str]:
    """Construct hardened yt-dlp CLI arguments without shell interpolation."""
    cmd = [
        sys.executable,
        "-m",
        "yt_dlp",
        "--no-config",
        "--no-exec",
        "--no-playlist",
        "--no-warnings",
        "--no-progress",
        "--use-extractors",
        TIKTOK_ALLOWED_EXTRACTORS,
        "--max-filesize",
        f"{max_filesize_mb}M",
        "--format",
        "b[ext=mp4][format_id!=download][vcodec!=none]/bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4][vcodec!=none]/bv*+ba/b[vcodec!=none]",
        "--merge-output-format",
        "mp4",
        "--print-json",
        "-o",
        str(output_path),
    ]
    cleaned_proxy = proxy.strip()
    if cleaned_proxy:
        cmd.extend(["--proxy", cleaned_proxy])
    cmd.extend(["--", validated_url])
    return cmd


def compute_file_sha256(path: Path) -> str:
    """Compute hex SHA-256 digest of a file using chunked reads."""
    sha256 = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            sha256.update(chunk)
    return sha256.hexdigest()


def parse_ytdlp_metadata(stdout_bytes: bytes) -> dict[str, Any]:
    """Extract the last valid JSON metadata object emitted by yt-dlp --print-json."""
    text = stdout_bytes.decode("utf-8", errors="ignore")
    for line in reversed(text.splitlines()):
        candidate = line.strip()
        if not candidate or not candidate.startswith("{"):
            continue
        try:
            parsed = json.loads(candidate)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict):
            return parsed
    return {}


def _cleanup_partial_files(base_dir: Path, task_id: str) -> None:
    for path in base_dir.glob(f"{task_id}.raw*"):
        if path.is_file():
            path.unlink(missing_ok=True)


def _normalize_author(raw_author: str | None) -> str:
    cleaned = (raw_author or "").strip()
    if not cleaned:
        return "@tiktok"
    return cleaned if cleaned.startswith("@") else f"@{cleaned}"


async def download_tiktok_video(
    tiktok_url: str,
    *,
    task_id: str | None = None,
    cache_dir: Path | None = None,
    timeout_seconds: int = 90,
    max_filesize_mb: int | None = None,
    proxy: str | None = None,
    resolver: DnsResolver | None = None,
) -> TikTokDownloadResult:
    """Validate TikTok URL against SSRF, download clean MP4 via async yt-dlp, and hash it."""
    validated_url = await validate_external_url(tiktok_url, platform="tiktok", resolver=resolver)

    settings = get_settings()
    tid = validate_task_id(task_id) if task_id is not None else generate_task_id()
    base_dir = (cache_dir or Path(settings.temp_video_dir)).resolve()
    base_dir.mkdir(parents=True, exist_ok=True)

    output_path = (base_dir / f"{tid}.raw.mp4").resolve()
    if not output_path.is_relative_to(base_dir):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Invalid output file path.",
            status_code=400,
        )

    size_limit_mb = (
        max_filesize_mb if max_filesize_mb is not None else settings.max_download_size_mb
    )
    proxy_url = settings.ytdlp_proxy if proxy is None else proxy
    cmd = build_ytdlp_command(
        validated_url=validated_url,
        output_path=output_path,
        max_filesize_mb=size_limit_mb,
        proxy=proxy_url,
    )

    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )

    try:
        stdout_bytes, stderr_bytes = await asyncio.wait_for(
            proc.communicate(),
            timeout=timeout_seconds,
        )
    except TimeoutError as exc:
        proc.kill()
        await proc.wait()
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="TikTok download timed out.",
            status_code=504,
        ) from exc

    if proc.returncode != 0:
        _cleanup_partial_files(base_dir, tid)
        stderr_tail = stderr_bytes.decode("utf-8", errors="ignore").strip()[-300:]
        logger.warning("yt-dlp failed for task %s (rc=%s): %s", tid, proc.returncode, stderr_tail)
        stderr_lower = stderr_tail.lower()
        if "/photo/" in stderr_lower:
            raise AppError(
                code=ErrorCode.TIKTOK_FETCH_FAILED,
                message="Tautan TikTok berupa foto/slideshow, bukan video.",
                status_code=422,
            )
        if "requested format is not available" in stderr_lower:
            raise AppError(
                code=ErrorCode.TIKTOK_FETCH_FAILED,
                message=(
                    "Stream video dibatasi TikTok (video Iklan/TikTok Shop hanya menyediakan "
                    "audio). Gunakan video review organik biasa."
                ),
                status_code=422,
            )
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="Failed to download TikTok video.",
            status_code=502,
        )

    if not output_path.is_file():
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="TikTok download produced no output file.",
            status_code=502,
        )

    size_bytes = output_path.stat().st_size
    max_bytes = size_limit_mb * 1024 * 1024
    if size_bytes <= 0 or size_bytes > max_bytes:
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="Downloaded TikTok file size is invalid or exceeds limit.",
            status_code=502,
        )

    meta = parse_ytdlp_metadata(stdout_bytes)
    video_id = str(meta.get("id") or "").strip()
    raw_author = meta.get("uploader") or meta.get("creator") or meta.get("channel")
    author = _normalize_author(str(raw_author) if raw_author else None)
    raw_title = str(meta.get("title") or meta.get("description") or "TikTok Video").strip()
    title = (raw_title or "TikTok Video")[:300]

    duration_raw = meta.get("duration")
    try:
        duration_sec = max(0, int(round(float(duration_raw)))) if duration_raw is not None else 0
    except (TypeError, ValueError):
        duration_sec = 0

    width = meta.get("width")
    height = meta.get("height")
    resolution = f"{width}x{height}" if width and height else "unknown"

    file_hash = compute_file_sha256(output_path)

    return TikTokDownloadResult(
        task_id=tid,
        tiktok_video_id=video_id,
        author=author,
        title=title,
        duration_sec=duration_sec,
        size_bytes=size_bytes,
        resolution=resolution,
        raw_file_path=output_path,
        file_hash_sha256=file_hash,
    )


async def check_duplicate_tiktok_video(
    db: AsyncSession,
    target_device_id: uuid.UUID,
    tiktok_video_id: str | None,
) -> bool:
    """Return True if tiktok_video_id is already queued/completed on target_device_id."""
    if not tiktok_video_id:
        return False

    stmt = (
        select(QueueItem.id)
        .where(
            QueueItem.target_device_id == target_device_id,
            QueueItem.tiktok_video_id == tiktok_video_id,
            QueueItem.status != QueueStatus.CANCELLED,
        )
        .limit(1)
    )
    existing_id = (await db.execute(stmt)).scalar_one_or_none()
    return existing_id is not None
