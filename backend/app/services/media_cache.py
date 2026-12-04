"""Video cache lifecycle: dynamic TTL calculation, cleanup, Range parsing, and lazy re-fetch."""

import asyncio
import logging
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from pathlib import Path

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import QueueItem, QueueStatus
from app.db.session import get_session_factory
from app.errors import AppError, ErrorCode
from app.services.ffmpeg_processor import extract_thumbnail, process_anti_duplicate
from app.services.media_signer import validate_task_id
from app.services.tiktok_downloader import download_tiktok_video

logger = logging.getLogger(__name__)

DEFAULT_CHUNK_SIZE = 65536
CLEANUP_INTERVAL_SECONDS = 1800
ACTIVE_CACHE_STATUSES = frozenset(
    {
        QueueStatus.SCHEDULED,
        QueueStatus.DOWNLOADING,
        QueueStatus.READY,
        QueueStatus.PROCESSING,
        QueueStatus.FAILED,
    }
)


def _as_utc(value: datetime) -> datetime:
    if value.tzinfo is None:
        return value.replace(tzinfo=UTC)
    return value.astimezone(UTC)


def compute_dynamic_cache_expiry(
    scheduled_at: datetime | None = None,
    *,
    now: datetime | None = None,
    default_ttl_hours: int | None = None,
) -> datetime:
    """Compute cache TTL as max(now + 24h, scheduled_at + 6h) in UTC."""
    settings = get_settings()
    current_now = _as_utc(now or datetime.now(UTC))
    ttl_hours = (
        default_ttl_hours if default_ttl_hours is not None else settings.video_cache_ttl_hours
    )
    base_expiry = current_now + timedelta(hours=ttl_hours)
    if scheduled_at is None:
        return base_expiry
    schedule_expiry = _as_utc(scheduled_at) + timedelta(hours=6)
    return max(base_expiry, schedule_expiry)


def _safe_mp4_path(task_id: str, base_dir: Path) -> Path:
    tid = validate_task_id(task_id)
    resolved_base = base_dir.resolve()
    candidate = (resolved_base / f"{tid}.mp4").resolve()
    if not candidate.is_relative_to(resolved_base):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Invalid media task_id path.",
            status_code=400,
        )
    return candidate


def resolve_video_path(task_id: str, base_dir: Path) -> Path | None:
    """Resolve an existing processed MP4 file inside TEMP_VIDEO_DIR safely."""
    candidate = _safe_mp4_path(task_id, base_dir)
    if candidate.is_file():
        return candidate
    return None


def delete_cached_video(task_id: str, base_dir: Path) -> bool:
    """Delete cached MP4 for task_id while leaving cached thumbnails untouched."""
    candidate = _safe_mp4_path(task_id, base_dir)
    if candidate.is_file():
        candidate.unlink(missing_ok=True)
        return True
    return False


def parse_http_range_header(range_header: str, file_size: int) -> tuple[int, int]:
    """Parse single HTTP Range: bytes=<start>-<end> header or raise 416 AppError."""
    content_range_unsatisfiable = {"Content-Range": f"bytes */{file_size}"}
    if file_size <= 0:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Requested range is not satisfiable for an empty file.",
            status_code=416,
            headers=content_range_unsatisfiable,
        )

    cleaned = range_header.strip()
    if not cleaned.lower().startswith("bytes="):
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Only bytes Range unit is supported.",
            status_code=416,
            headers=content_range_unsatisfiable,
        )

    spec = cleaned[6:].strip()
    if not spec or "," in spec or "-" not in spec:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Malformed or multi-part Range header.",
            status_code=416,
            headers=content_range_unsatisfiable,
        )

    start_str, end_str = spec.split("-", 1)
    start_str = start_str.strip()
    end_str = end_str.strip()

    try:
        if not start_str and end_str:
            suffix_length = int(end_str)
            if suffix_length <= 0:
                raise ValueError("Suffix length must be positive")
            start = max(file_size - suffix_length, 0)
            end = file_size - 1
            return start, end

        if not start_str:
            raise ValueError("Missing range start")

        start = int(start_str)
        if start < 0 or start >= file_size:
            raise ValueError("Start out of bounds")

        end = file_size - 1 if not end_str else min(int(end_str), file_size - 1)
        if end < start:
            raise ValueError("End before start")
    except ValueError as exc:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Requested byte range is invalid or out of bounds.",
            status_code=416,
            headers=content_range_unsatisfiable,
        ) from exc

    return start, end


def iter_file_range(
    path: Path,
    start: int,
    end: int,
    chunk_size: int = DEFAULT_CHUNK_SIZE,
) -> Iterator[bytes]:
    """Yield inclusive byte range [start, end] from disk in bounded chunks."""
    remaining = (end - start) + 1
    with path.open("rb") as fh:
        fh.seek(start)
        while remaining > 0:
            chunk = fh.read(min(chunk_size, remaining))
            if not chunk:
                break
            remaining -= len(chunk)
            yield chunk


def _effective_queue_expiry(item: QueueItem, default_ttl_hours: int) -> datetime | None:
    if item.status not in ACTIVE_CACHE_STATUSES:
        if item.cache_expires_at is None:
            return None
        return _as_utc(item.cache_expires_at)

    candidates: list[datetime] = []
    if item.cache_expires_at is not None:
        candidates.append(_as_utc(item.cache_expires_at))
    if item.scheduled_at is not None:
        candidates.append(_as_utc(item.scheduled_at) + timedelta(hours=6))
    if item.created_at is not None:
        candidates.append(_as_utc(item.created_at) + timedelta(hours=default_ttl_hours))
    return max(candidates) if candidates else None


async def cleanup_expired_cache_files(
    base_dir: Path,
    *,
    db: AsyncSession | None = None,
    now: datetime | None = None,
    default_ttl_hours: int | None = None,
) -> int:
    """Remove expired MP4 cache files while preserving active scheduled items and thumbnails."""
    resolved_base = base_dir.resolve()
    if not resolved_base.is_dir():
        return 0

    settings = get_settings()
    current_now = _as_utc(now or datetime.now(UTC))
    ttl_hours = (
        default_ttl_hours if default_ttl_hours is not None else settings.video_cache_ttl_hours
    )

    queue_expiries: dict[str, datetime] = {}
    if db is not None:
        stmt = select(QueueItem).where(QueueItem.backend_task_id.is_not(None))
        rows = (await db.execute(stmt)).scalars().all()
        for item in rows:
            tid = item.backend_task_id
            if not tid:
                continue
            item_expiry = _effective_queue_expiry(item, ttl_hours)
            if item_expiry is None:
                continue
            existing = queue_expiries.get(tid)
            if existing is None or item_expiry > existing:
                queue_expiries[tid] = item_expiry

    removed_count = 0
    for entry in resolved_base.iterdir():
        if not entry.is_file():
            continue
        name = entry.name
        if name.startswith("raw_") or name.endswith(".part"):
            mtime = datetime.fromtimestamp(entry.stat().st_mtime, tz=UTC)
            if current_now - mtime >= timedelta(hours=1):
                entry.unlink(missing_ok=True)
                removed_count += 1
            continue

        if entry.suffix.lower() != ".mp4":
            continue

        tid = entry.stem
        expiry = queue_expiries.get(tid)
        if expiry is None:
            mtime = datetime.fromtimestamp(entry.stat().st_mtime, tz=UTC)
            expiry = mtime + timedelta(hours=ttl_hours)

        if expiry <= current_now:
            entry.unlink(missing_ok=True)
            removed_count += 1

    return removed_count


async def lazy_refetch_video_if_missing(
    task_id: str,
    base_dir: Path,
    db: AsyncSession,
) -> Path | None:
    """Re-download and re-process MP4 on demand when cache expired before mobile download."""
    tid = validate_task_id(task_id)
    stmt = (
        select(QueueItem)
        .where(QueueItem.backend_task_id == tid)
        .order_by(QueueItem.created_at.desc())
        .limit(1)
    )
    queue_item = (await db.execute(stmt)).scalar_one_or_none()
    if queue_item is None:
        return None

    logger.info("Cache miss for scheduled task_id=%s; triggering lazy re-fetch", tid)
    resolved_base = base_dir.resolve()
    resolved_base.mkdir(parents=True, exist_ok=True)
    downloaded = await download_tiktok_video(
        queue_item.tiktok_url,
        task_id=tid,
        cache_dir=resolved_base,
    )
    final_mp4_path = _safe_mp4_path(tid, resolved_base)
    try:
        processed = await process_anti_duplicate(
            input_path=downloaded.raw_file_path,
            output_path=final_mp4_path,
        )
        thumb_dir = resolved_base / "thumbnails"
        if not ((thumb_dir / f"{tid}.webp").is_file() or (thumb_dir / f"{tid}.jpg").is_file()):
            await extract_thumbnail(
                video_path=processed.output_path,
                thumbnail_dir=thumb_dir,
                task_id=tid,
            )
    finally:
        downloaded.raw_file_path.unlink(missing_ok=True)

    queue_item.file_hash_sha256 = processed.file_hash_sha256
    queue_item.video_size_bytes = processed.size_bytes
    queue_item.cache_expires_at = compute_dynamic_cache_expiry(queue_item.scheduled_at)
    await db.commit()
    return processed.output_path


async def run_cache_cleanup_once() -> int:
    """Run one cache cleanup pass using a fresh async DB session."""
    settings = get_settings()
    base_dir = Path(settings.temp_video_dir).resolve()
    factory = get_session_factory()
    async with factory() as session:
        return await cleanup_expired_cache_files(base_dir, db=session)


async def periodic_cache_cleanup_loop(
    interval_seconds: int = CLEANUP_INTERVAL_SECONDS,
) -> None:
    """Background loop periodically sweeping expired cached MP4 artifacts."""
    while True:
        try:
            removed = await run_cache_cleanup_once()
            if removed > 0:
                logger.info("Swept %d expired temporary cache file(s)", removed)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Periodic video cache cleanup iteration failed")
        await asyncio.sleep(interval_seconds)
