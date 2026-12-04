"""Crash-recoverable asynchronous batch ingestion worker with bounded concurrency."""

from __future__ import annotations

import asyncio
import contextlib
import logging
import uuid
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from decimal import Decimal
from pathlib import Path
from typing import Any

from sqlalchemy import func, select, update
from sqlalchemy.ext.asyncio import AsyncSession, async_sessionmaker

from app.config import get_settings
from app.db.models import (
    BatchItemStatus,
    BatchJob,
    BatchJobItem,
    BatchStatus,
    DeviceSettings,
    QueueItem,
    QueueItemProduct,
    QueueStatus,
)
from app.db.session import get_session_factory
from app.errors import AppError, ErrorCode
from app.models.schemas import AiGenerateCaptionRequest, AiGenerateCaptionResponse, ResolvedProduct
from app.routers.events import event_bus
from app.services.ai_caption import (
    MAX_CAPTION_LENGTH,
    build_fallback_caption,
    generate_caption,
    redact_secrets,
)
from app.services.ffmpeg_processor import (
    FFmpegProcessResult,
    extract_thumbnail,
    process_anti_duplicate,
)
from app.services.media_cache import compute_dynamic_cache_expiry
from app.services.media_signer import build_signed_media_url
from app.services.scheduler import generate_random_window_slots
from app.services.shopee_parser import resolve_shopee_product
from app.services.tiktok_downloader import TikTokDownloadResult, download_tiktok_video
from app.services.url_validator import validate_url_syntax_and_host

logger = logging.getLogger(__name__)

MAX_BATCH_LINES = 50
MAX_PRODUCTS_PER_LINE = 6
MAX_RAW_LINE_LENGTH = 2000
DEFAULT_BATCH_CONCURRENCY = 2
ACTIVE_SCHEDULE_STATUSES = (
    QueueStatus.SCHEDULED,
    QueueStatus.DOWNLOADING,
    QueueStatus.READY,
    QueueStatus.PROCESSING,
)

_active_batch_tasks: dict[uuid.UUID, asyncio.Task[None]] = {}
_device_schedule_locks: dict[uuid.UUID, asyncio.Lock] = {}


def _get_device_schedule_lock(device_id: uuid.UUID) -> asyncio.Lock:
    lock = _device_schedule_locks.get(device_id)
    if lock is None:
        lock = asyncio.Lock()
        _device_schedule_locks[device_id] = lock
    return lock


async def fetch_occupied_slots_for_device(
    db: AsyncSession,
    target_device_id: uuid.UUID,
    *,
    exclude_queue_id: uuid.UUID | None = None,
    now_utc: datetime | None = None,
) -> list[datetime]:
    """Return active scheduled_at + recent COMPLETED timestamps for quota/cooldown checks.

    Including recent COMPLETED posts (via COALESCE(posted_at, scheduled_at)) ensures
    that daily_video_quota and min_cooldown_minutes are never exceeded when videos
    have already been posted earlier on the same WIB calendar day.
    """
    current_utc = now_utc or datetime.now(UTC)
    completed_cutoff = current_utc - timedelta(days=2)

    active_stmt = select(QueueItem.scheduled_at).where(
        QueueItem.target_device_id == target_device_id,
        QueueItem.status.in_(ACTIVE_SCHEDULE_STATUSES),
    )
    completed_ts = func.coalesce(QueueItem.posted_at, QueueItem.scheduled_at)
    completed_stmt = select(completed_ts).where(
        QueueItem.target_device_id == target_device_id,
        QueueItem.status == QueueStatus.COMPLETED,
        completed_ts >= completed_cutoff,
    )
    if exclude_queue_id is not None:
        active_stmt = active_stmt.where(QueueItem.id != exclude_queue_id)
        completed_stmt = completed_stmt.where(QueueItem.id != exclude_queue_id)

    active_slots = list((await db.execute(active_stmt)).scalars().all())
    completed_slots = list((await db.execute(completed_stmt)).scalars().all())
    return active_slots + completed_slots


@dataclass(slots=True)
class BatchWorkerDeps:
    """Injectable async service dependencies for production execution and deterministic testing."""

    download_video: Callable[..., Awaitable[TikTokDownloadResult]] = download_tiktok_video
    process_video: Callable[..., Awaitable[FFmpegProcessResult]] = process_anti_duplicate
    extract_thumb: Callable[..., Awaitable[Any]] = extract_thumbnail
    resolve_product: Callable[..., Awaitable[ResolvedProduct]] = resolve_shopee_product
    generate_ai_caption: Callable[..., Awaitable[AiGenerateCaptionResponse]] = generate_caption


def parse_batch_line(raw_line: str) -> tuple[str, list[str]]:
    """Parse and SSRF-precheck 'Link TikTok | Link Shopee 1, Link Shopee 2, ...'."""
    cleaned = raw_line.strip()
    if not cleaned or len(cleaned) > MAX_RAW_LINE_LENGTH:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Format baris batch tidak valid atau melebihi batas panjang.",
            status_code=422,
        )
    if "|" not in cleaned:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Baris harus memakai pemisah '|' antara link TikTok dan link Shopee.",
            status_code=422,
        )

    tiktok_part, products_part = cleaned.split("|", 1)
    tiktok_url = tiktok_part.strip()
    product_urls = [p.strip() for p in products_part.split(",") if p.strip()]

    if len(product_urls) == 0:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Minimal 1 link produk Shopee wajib diisi pada setiap baris.",
            status_code=422,
        )
    if len(product_urls) > MAX_PRODUCTS_PER_LINE:
        raise AppError(
            code=ErrorCode.PRODUCT_LIMIT_EXCEEDED,
            message=f"Maksimal {MAX_PRODUCTS_PER_LINE} produk Shopee per video.",
            status_code=422,
            details={"max_products": MAX_PRODUCTS_PER_LINE, "received": len(product_urls)},
        )

    validated_tiktok, _, _ = validate_url_syntax_and_host(tiktok_url, "tiktok")
    validated_products: list[str] = []
    for purl in product_urls:
        v_url, _, _ = validate_url_syntax_and_host(purl, "shopee")
        validated_products.append(v_url)

    return validated_tiktok, validated_products


def _sanitize_error_message(exc: Exception) -> str:
    """Produce a safe, user-facing error message without stacktraces or API keys."""
    settings = get_settings()
    secrets_tuple = (
        settings.gemini_api_key,
        settings.openai_api_key,
        settings.groq_api_key,
        settings.admin_bootstrap_key,
        settings.media_signing_secret,
    )
    if isinstance(exc, AppError):
        raw = f"[{exc.code.value}] {exc.message}"
        return redact_secrets(raw, secrets_tuple)[:400]
    if isinstance(exc, ValueError):
        return redact_secrets(str(exc), secrets_tuple)[:400]
    return "Gagal memproses baris batch secara internal."


def _ensure_unique_caption(
    caption_text: str,
    used_captions: set[str],
    line_number: int,
    primary_product_name: str,
) -> str:
    """Guarantee every video inside a batch gets a distinct caption_text (anti-duplicate)."""
    base = caption_text.strip()
    norm = base.lower()
    if norm not in used_captions:
        used_captions.add(norm)
        return base

    variants = (
        f"Spill #{line_number}: {base}",
        f"{base} (Cek {primary_product_name[:40]} di keranjang oranye!)",
        f"Rekomendasi #{line_number} — {base}",
    )
    for variant in variants:
        trimmed = variant[:MAX_CAPTION_LENGTH].strip()
        if trimmed.lower() not in used_captions:
            used_captions.add(trimmed.lower())
            return trimmed

    fallback = f"[{line_number}] {base}"[:MAX_CAPTION_LENGTH].strip()
    used_captions.add(fallback.lower())
    return fallback


async def _refresh_batch_counters(
    db: AsyncSession,
    batch_id: uuid.UUID,
) -> tuple[BatchJob, bool]:
    """Recalculate batch_jobs counters & status directly from persisted batch_job_items."""
    batch = (
        await db.execute(select(BatchJob).where(BatchJob.id == batch_id).with_for_update())
    ).scalar_one_or_none()
    if batch is None:
        raise RuntimeError(f"BatchJob {batch_id} not found")

    counts_stmt = (
        select(BatchJobItem.status, func.count(BatchJobItem.id))
        .where(BatchJobItem.batch_id == batch_id)
        .group_by(BatchJobItem.status)
    )
    rows = (await db.execute(counts_stmt)).all()
    counts = {row[0]: int(row[1]) for row in rows}

    succeeded = counts.get(BatchItemStatus.SUCCEEDED, 0)
    failed = counts.get(BatchItemStatus.FAILED, 0)
    pending = counts.get(BatchItemStatus.PENDING, 0)
    processing = counts.get(BatchItemStatus.PROCESSING, 0)
    processed = succeeded + failed

    batch.succeeded_items = succeeded
    batch.failed_items = failed
    batch.processed_items = processed
    batch.updated_at = datetime.now(UTC)

    is_done = pending == 0 and processing == 0
    if is_done:
        if failed == 0 and succeeded > 0:
            batch.status = BatchStatus.COMPLETED
        elif succeeded == 0:
            batch.status = BatchStatus.FAILED
        else:
            batch.status = BatchStatus.PARTIAL_FAILED
    else:
        batch.status = BatchStatus.PROCESSING

    await db.commit()
    return batch, is_done


async def _process_single_batch_item(
    *,
    batch_id: uuid.UUID,
    item_id: uuid.UUID,
    owner_id: uuid.UUID,
    target_device_id: uuid.UUID,
    daily_quota: int,
    window_start: Any,
    window_end: Any,
    min_cooldown_minutes: int,
    global_keywords: str | None,
    default_ai_style: str,
    used_captions: set[str],
    caption_lock: asyncio.Lock,
    semaphore: asyncio.Semaphore,
    session_factory: async_sessionmaker[AsyncSession],
    deps: BatchWorkerDeps,
) -> None:
    async with semaphore:
        async with session_factory() as db:
            item = (
                await db.execute(
                    select(BatchJobItem).where(BatchJobItem.id == item_id).with_for_update()
                )
            ).scalar_one_or_none()
            if item is None or item.status != BatchItemStatus.PENDING:
                return
            line_number = item.line_number
            raw_line = item.raw_line
            item.status = BatchItemStatus.PROCESSING
            item.error_message = None
            item.updated_at = datetime.now(UTC)
            await db.commit()

        raw_file_to_cleanup: Path | None = None
        created_mp4_path: Path | None = None
        created_thumb_path: Path | None = None
        try:
            tiktok_url, product_urls = parse_batch_line(raw_line)

            # Resolve all 1..6 Shopee product links via SSRF-safe parser
            resolved_products: list[ResolvedProduct] = []
            for purl in product_urls:
                resolved_products.append(await deps.resolve_product(purl))

            # Download TikTok video (SSRF-checked) & run zero-drift FFmpeg anti-duplicate
            settings = get_settings()
            cache_dir = Path(settings.temp_video_dir).resolve()
            cache_dir.mkdir(parents=True, exist_ok=True)
            downloaded = await deps.download_video(tiktok_url, cache_dir=cache_dir)
            raw_file_to_cleanup = downloaded.raw_file_path
            final_mp4_path = (cache_dir / f"{downloaded.task_id}.mp4").resolve()
            try:
                processed = await deps.process_video(
                    input_path=downloaded.raw_file_path,
                    output_path=final_mp4_path,
                )
                created_mp4_path = processed.output_path
                thumb_res = await deps.extract_thumb(
                    video_path=processed.output_path,
                    thumbnail_dir=cache_dir / "thumbnails",
                    task_id=downloaded.task_id,
                )
                if isinstance(thumb_res, Path):
                    created_thumb_path = thumb_res
                elif hasattr(thumb_res, "thumbnail_path") and isinstance(
                    thumb_res.thumbnail_path, Path
                ):
                    created_thumb_path = thumb_res.thumbnail_path
            finally:
                if raw_file_to_cleanup is not None:
                    raw_file_to_cleanup.unlink(missing_ok=True)
                    raw_file_to_cleanup = None

            # Normalize upstream metadata to AiGenerateCaptionRequest schema bounds
            safe_title = (downloaded.title or "").strip()[:300] or "Video Shopee Affiliate"
            product_names = [
                (p.product_name.strip()[:200] or "Produk Shopee") for p in resolved_products
            ]
            suffix = f" (variasi unik #{line_number})"
            style_budget = max(0, 300 - len(suffix))
            base_style = (default_ai_style or "").strip()[:style_budget]
            style_hint = f"{base_style}{suffix}".strip()[:300]
            caption_req = AiGenerateCaptionRequest(
                keywords=global_keywords[:200] if global_keywords else None,
                video_title=safe_title,
                product_names=product_names,
                style=style_hint,
            )
            try:
                ai_resp = await deps.generate_ai_caption(caption_req)
            except AppError as ai_exc:
                logger.warning(
                    "Batch %s line %d AI caption fallback (%s)",
                    batch_id,
                    line_number,
                    ai_exc.code.value,
                )
                ai_resp = build_fallback_caption(caption_req)

            async with caption_lock:
                unique_caption = _ensure_unique_caption(
                    ai_resp.caption_text,
                    used_captions,
                    line_number,
                    product_names[0],
                )

            # Atomically reserve next per-device WIB random slot and persist QueueItem
            device_lock = _get_device_schedule_lock(target_device_id)
            async with device_lock:
                async with session_factory() as db:
                    now_utc = datetime.now(UTC)
                    existing_slots = await fetch_occupied_slots_for_device(
                        db,
                        target_device_id,
                        now_utc=now_utc,
                    )
                    slot = generate_random_window_slots(
                        item_count=1,
                        daily_quota=daily_quota,
                        window_start=window_start,
                        window_end=window_end,
                        existing_scheduled_timestamps=existing_slots,
                        min_cooldown_minutes=min_cooldown_minutes,
                    )[0]

                    signed_download = build_signed_media_url(
                        settings.base_public_url, downloaded.task_id, "video"
                    )
                    queue_item = QueueItem(
                        owner_id=owner_id,
                        target_device_id=target_device_id,
                        batch_id=batch_id,
                        tiktok_url=tiktok_url,
                        tiktok_video_id=downloaded.tiktok_video_id,
                        tiktok_author=downloaded.author,
                        video_title=safe_title,
                        video_duration_sec=downloaded.duration_sec,
                        video_size_bytes=processed.size_bytes,
                        thumbnail_task_id=downloaded.task_id,
                        backend_task_id=downloaded.task_id,
                        processed_download_url=signed_download,
                        file_hash_sha256=processed.file_hash_sha256,
                        caption_text=unique_caption,
                        hashtags=ai_resp.hashtags,
                        is_immediate=False,
                        scheduled_at=slot,
                        cache_expires_at=compute_dynamic_cache_expiry(slot, now=now_utc),
                        status=QueueStatus.SCHEDULED,
                    )
                    db.add(queue_item)
                    await db.flush()

                    for sort_idx, prod in enumerate(resolved_products, start=1):
                        db.add(
                            QueueItemProduct(
                                queue_item_id=queue_item.id,
                                shopee_url=prod.shopee_url,
                                resolved_url=prod.resolved_url,
                                shop_id=prod.shop_id,
                                item_id=prod.item_id,
                                product_name=prod.product_name,
                                price=prod.price if prod.price is not None else 0,
                                original_price=(
                                    prod.original_price if prod.original_price is not None else 0
                                ),
                                commission_rate=(
                                    Decimal(str(round(prod.commission_rate, 2)))
                                    if prod.commission_rate is not None
                                    else Decimal("0.00")
                                ),
                                thumbnail_url=prod.thumbnail_url,
                                sort_order=sort_idx,
                            )
                        )

                    await db.execute(
                        update(BatchJobItem)
                        .where(BatchJobItem.id == item_id)
                        .values(
                            status=BatchItemStatus.SUCCEEDED,
                            queue_item_id=queue_item.id,
                            error_message=None,
                            updated_at=now_utc,
                        )
                    )
                    await db.commit()
                    created_queue_id = queue_item.id
                    created_mp4_path = None
                    created_thumb_path = None

            event_bus.publish(
                owner_id,
                "queue.created",
                {
                    "queue_item_id": str(created_queue_id),
                    "target_device_id": str(target_device_id),
                    "status": QueueStatus.SCHEDULED.value,
                },
            )
        except Exception as exc:
            for orphan in (raw_file_to_cleanup, created_mp4_path, created_thumb_path):
                if orphan is not None:
                    orphan.unlink(missing_ok=True)
            safe_error = _sanitize_error_message(exc)
            logger.warning(
                "Batch %s line %d failed safely: %s",
                batch_id,
                line_number,
                safe_error,
            )
            async with session_factory() as db:
                await db.execute(
                    update(BatchJobItem)
                    .where(BatchJobItem.id == item_id)
                    .values(
                        status=BatchItemStatus.FAILED,
                        error_message=safe_error,
                        updated_at=datetime.now(UTC),
                    )
                )
                await db.commit()
        except BaseException:
            for orphan in (raw_file_to_cleanup, created_mp4_path, created_thumb_path):
                if orphan is not None:
                    orphan.unlink(missing_ok=True)
            raise

        async with session_factory() as db:
            batch_snapshot, _ = await _refresh_batch_counters(db, batch_id)
            event_bus.publish(
                owner_id,
                "batch.progress",
                {
                    "batch_id": str(batch_snapshot.id),
                    "processed_items": batch_snapshot.processed_items,
                    "succeeded_items": batch_snapshot.succeeded_items,
                    "failed_items": batch_snapshot.failed_items,
                    "status": batch_snapshot.status.value,
                },
            )


async def process_batch_job(
    batch_id: uuid.UUID,
    *,
    session_factory: async_sessionmaker[AsyncSession] | None = None,
    deps: BatchWorkerDeps | None = None,
    max_concurrent: int = DEFAULT_BATCH_CONCURRENCY,
) -> BatchJob | None:
    """Process all pending items in batch_id with bounded concurrency and per-line isolation."""
    factory = session_factory or get_session_factory()
    active_deps = deps or BatchWorkerDeps()

    async with factory() as db:
        batch = (
            await db.execute(select(BatchJob).where(BatchJob.id == batch_id))
        ).scalar_one_or_none()
        if batch is None:
            return None

        settings_row = (
            await db.execute(
                select(DeviceSettings).where(DeviceSettings.device_id == batch.target_device_id)
            )
        ).scalar_one_or_none()
        default_ai_style = (
            settings_row.default_ai_style
            if settings_row is not None
            else "racun shopee, singkat, hook kuat, emoji secukupnya"
        )

        # Seed used_captions from already-created queue_items in this batch (for retry uniqueness)
        existing_captions = list(
            (
                await db.execute(
                    select(QueueItem.caption_text).where(QueueItem.batch_id == batch_id)
                )
            )
            .scalars()
            .all()
        )
        pending_items = list(
            (
                await db.execute(
                    select(BatchJobItem.id)
                    .where(
                        BatchJobItem.batch_id == batch_id,
                        BatchJobItem.status == BatchItemStatus.PENDING,
                    )
                    .order_by(BatchJobItem.line_number.asc())
                )
            )
            .scalars()
            .all()
        )

        owner_id = batch.owner_id
        target_device_id = batch.target_device_id
        daily_quota = batch.daily_quota
        window_start = batch.window_start
        window_end = batch.window_end
        min_cooldown_minutes = batch.min_cooldown_minutes
        global_keywords = batch.global_keywords

        if pending_items and batch.status == BatchStatus.PENDING:
            batch.status = BatchStatus.PROCESSING
            batch.updated_at = datetime.now(UTC)
            await db.commit()

    used_captions = {cap.strip().lower() for cap in existing_captions if cap and cap.strip()}
    caption_lock = asyncio.Lock()
    semaphore = asyncio.Semaphore(max(1, max_concurrent))

    while pending_items:
        tasks = [
            asyncio.create_task(
                _process_single_batch_item(
                    batch_id=batch_id,
                    item_id=item_id,
                    owner_id=owner_id,
                    target_device_id=target_device_id,
                    daily_quota=daily_quota,
                    window_start=window_start,
                    window_end=window_end,
                    min_cooldown_minutes=min_cooldown_minutes,
                    global_keywords=global_keywords,
                    default_ai_style=default_ai_style,
                    used_captions=used_captions,
                    caption_lock=caption_lock,
                    semaphore=semaphore,
                    session_factory=factory,
                    deps=active_deps,
                )
            )
            for item_id in pending_items
        ]
        await asyncio.gather(*tasks)

        async with factory() as db:
            pending_items = list(
                (
                    await db.execute(
                        select(BatchJobItem.id)
                        .where(
                            BatchJobItem.batch_id == batch_id,
                            BatchJobItem.status == BatchItemStatus.PENDING,
                        )
                        .order_by(BatchJobItem.line_number.asc())
                    )
                )
                .scalars()
                .all()
            )

    async with factory() as db:
        final_batch, is_done = await _refresh_batch_counters(db, batch_id)
        if is_done:
            event_bus.publish(
                owner_id,
                "batch.completed",
                {
                    "batch_id": str(final_batch.id),
                    "total_items": final_batch.total_items,
                    "succeeded_items": final_batch.succeeded_items,
                    "failed_items": final_batch.failed_items,
                    "status": final_batch.status.value,
                },
            )
        return final_batch


def schedule_batch_processing(
    batch_id: uuid.UUID,
    *,
    session_factory: async_sessionmaker[AsyncSession] | None = None,
    deps: BatchWorkerDeps | None = None,
    max_concurrent: int = DEFAULT_BATCH_CONCURRENCY,
) -> asyncio.Task[None]:
    """Schedule background processing for batch_id (idempotent if already running)."""
    existing = _active_batch_tasks.get(batch_id)
    if existing is not None and not existing.done():
        return existing

    async def _runner() -> None:
        try:
            await process_batch_job(
                batch_id,
                session_factory=session_factory,
                deps=deps,
                max_concurrent=max_concurrent,
            )
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.exception("Unhandled error inside batch worker for batch_id=%s", batch_id)
        finally:
            _active_batch_tasks.pop(batch_id, None)

    task = asyncio.create_task(_runner(), name=f"batch-worker-{batch_id}")
    _active_batch_tasks[batch_id] = task
    return task


async def recover_interrupted_batch_jobs(
    *,
    session_factory: async_sessionmaker[AsyncSession] | None = None,
    deps: BatchWorkerDeps | None = None,
    auto_schedule: bool = True,
) -> list[uuid.UUID]:
    """Reset stuck 'processing' batch items to 'pending' on startup and resume unfinished jobs."""
    factory = session_factory or get_session_factory()
    async with factory() as db:
        reset_res = await db.execute(
            update(BatchJobItem)
            .where(BatchJobItem.status == BatchItemStatus.PROCESSING)
            .values(status=BatchItemStatus.PENDING, updated_at=datetime.now(UTC))
        )
        recovered_items = int(reset_res.rowcount or 0)

        unfinished_stmt = (
            select(BatchJob.id)
            .join(BatchJobItem, BatchJobItem.batch_id == BatchJob.id)
            .where(BatchJobItem.status == BatchItemStatus.PENDING)
            .distinct()
        )
        unfinished_batch_ids = list((await db.execute(unfinished_stmt)).scalars().all())
        await db.commit()

    if recovered_items > 0 or unfinished_batch_ids:
        logger.info(
            "Batch recovery reset %d stuck item(s) across %d unfinished batch(es)",
            recovered_items,
            len(unfinished_batch_ids),
        )

    if auto_schedule:
        for bid in unfinished_batch_ids:
            schedule_batch_processing(bid, session_factory=factory, deps=deps)

    return unfinished_batch_ids


async def cancel_active_batch_tasks() -> None:
    """Cancel and await all running background batch worker tasks during shutdown."""
    tasks = list(_active_batch_tasks.values())
    _active_batch_tasks.clear()
    for task in tasks:
        task.cancel()
    for task in tasks:
        with contextlib.suppress(asyncio.CancelledError):
            await task
