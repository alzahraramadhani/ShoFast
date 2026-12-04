"""Single Queue CRUD, Atomic Device Claim, Reschedule/Retry, WIB Analytics, and Offline Sync."""

from __future__ import annotations

import logging
import uuid
from datetime import UTC, datetime, time, timedelta
from decimal import Decimal
from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends, Query, Response, status
from sqlalchemy import and_, case, delete, func, or_, select
from sqlalchemy.ext.asyncio import AsyncSession
from sqlalchemy.orm import selectinload

from app.config import get_settings
from app.db.models import (
    AutomationLog,
    BatchItemStatus,
    BatchJob,
    BatchJobItem,
    BatchStatus,
    Device,
    DeviceSettings,
    LogStatus,
    QueueItem,
    QueueItemProduct,
    QueueStatus,
)
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import get_current_device
from app.models.schemas import (
    BatchCreateRequest,
    BatchJobDetailResponse,
    BatchJobItemResponse,
    BatchJobResponse,
    OfflineMutationResult,
    OfflineSyncBatchRequest,
    OfflineSyncBatchResponse,
    ProductivityTodayResponse,
    QueueClaimRequest,
    QueueItemResponse,
    QueueItemUpdateRequest,
    QueueListResponse,
    QueueProductInput,
    QueueProductResponse,
    QueueRescheduleRequest,
    QueueStatusUpdateRequest,
    QueueTabCounts,
    SingleQueueCreateRequest,
)
from app.routers.events import event_bus
from app.routers.logs import redact_node_dump
from app.routers.settings import resolve_target_device
from app.services.batch_worker import (
    MAX_BATCH_LINES,
    fetch_occupied_slots_for_device,
    schedule_batch_processing,
)
from app.services.media_cache import compute_dynamic_cache_expiry, delete_cached_video
from app.services.media_signer import build_signed_media_url
from app.services.scheduler import (
    WIB,
    generate_random_window_slots,
    to_wib,
    validate_window_parameters,
)
from app.services.url_validator import validate_url_syntax_and_host

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/v1/queue", tags=["Queue"])
analytics_router = APIRouter(prefix="/api/v1/analytics", tags=["Analytics"])
sync_router = APIRouter(prefix="/api/v1/sync", tags=["Sync"])

MAX_PRODUCTS_PER_VIDEO = 6
ACTIVE_SCHEDULE_STATUSES = (
    QueueStatus.SCHEDULED,
    QueueStatus.DOWNLOADING,
    QueueStatus.READY,
    QueueStatus.PROCESSING,
)


def _validate_products(products: list[QueueProductInput]) -> None:
    if len(products) == 0:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="At least 1 affiliate product is required.",
            status_code=422,
        )
    if len(products) > MAX_PRODUCTS_PER_VIDEO:
        raise AppError(
            code=ErrorCode.PRODUCT_LIMIT_EXCEEDED,
            message=f"Maximum {MAX_PRODUCTS_PER_VIDEO} affiliate products are allowed per video.",
            status_code=422,
            details={"max_products": MAX_PRODUCTS_PER_VIDEO, "received": len(products)},
        )
    for product in products:
        validate_url_syntax_and_host(product.shopee_url, "shopee")


def serialize_queue_item(item: QueueItem) -> QueueItemResponse:
    """Convert ORM QueueItem (with loaded products) into OpenAPI QueueItemResponse."""
    settings = get_settings()
    thumb_url: str | None = None
    if item.thumbnail_task_id:
        thumb_url = build_signed_media_url(
            settings.base_public_url, item.thumbnail_task_id, "thumbnail"
        )

    download_url = item.processed_download_url
    if item.backend_task_id:
        download_url = build_signed_media_url(
            settings.base_public_url, item.backend_task_id, "video"
        )

    sorted_products = sorted(item.products, key=lambda p: p.sort_order)
    product_responses = [
        QueueProductResponse(
            id=p.id,
            queue_item_id=p.queue_item_id,
            shopee_url=p.shopee_url,
            resolved_url=p.resolved_url,
            shop_id=p.shop_id,
            item_id=p.item_id,
            product_name=p.product_name,
            price=p.price,
            original_price=p.original_price,
            commission_rate=float(p.commission_rate) if p.commission_rate is not None else 0.0,
            thumbnail_url=p.thumbnail_url,
            sort_order=p.sort_order,
            created_at=p.created_at,
        )
        for p in sorted_products
    ]

    return QueueItemResponse(
        id=item.id,
        sequence_number=item.sequence_number,
        owner_id=item.owner_id,
        target_device_id=item.target_device_id,
        batch_id=item.batch_id,
        tiktok_url=item.tiktok_url,
        tiktok_video_id=item.tiktok_video_id,
        tiktok_author=item.tiktok_author,
        video_title=item.video_title,
        video_duration_sec=item.video_duration_sec,
        video_size_bytes=item.video_size_bytes,
        thumbnail_task_id=item.thumbnail_task_id,
        thumbnail_url=thumb_url,
        backend_task_id=item.backend_task_id,
        processed_download_url=download_url,
        local_file_path=item.local_file_path,
        file_hash_sha256=item.file_hash_sha256,
        caption_text=item.caption_text,
        hashtags=list(item.hashtags or []),
        is_immediate=item.is_immediate,
        scheduled_at=item.scheduled_at,
        posted_at=item.posted_at,
        claim_expires_at=item.claim_expires_at,
        cache_expires_at=item.cache_expires_at,
        status=item.status,
        retry_count=item.retry_count,
        version=item.version,
        error_message=item.error_message,
        products=product_responses,
        created_at=item.created_at,
        updated_at=item.updated_at,
    )


async def _load_queue_item(
    db: AsyncSession,
    queue_id: uuid.UUID,
    *,
    for_update: bool = False,
) -> QueueItem:
    stmt = (
        select(QueueItem)
        .options(selectinload(QueueItem.products))
        .where(QueueItem.id == queue_id)
        .execution_options(populate_existing=True)
    )
    if for_update:
        stmt = stmt.with_for_update()
    item = (await db.execute(stmt)).scalar_one_or_none()
    if item is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Queue item not found.",
            status_code=404,
        )
    return item


def _assert_owner_scope(item: QueueItem, current_device: Device) -> None:
    if item.owner_id != current_device.owner_id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Queue item belongs to another owner.",
            status_code=403,
        )


def _assert_target_device_scope(item: QueueItem, current_device: Device) -> None:
    if item.target_device_id != current_device.id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Only the assigned target device may update execution status.",
            status_code=403,
        )


def _assert_expected_version(item: QueueItem, expected_version: int) -> None:
    if item.version != expected_version:
        raise AppError(
            code=ErrorCode.VERSION_CONFLICT,
            message="Queue item version has changed on the server.",
            status_code=409,
            details={
                "expected_version": expected_version,
                "actual_version": item.version,
            },
        )


async def _purge_unused_cache_files(
    db: AsyncSession,
    *,
    task_id: str | None,
    exclude_queue_id: uuid.UUID | None = None,
    purge_thumbnail: bool = False,
) -> None:
    if not task_id:
        return
    stmt = select(func.count()).select_from(QueueItem).where(
        or_(QueueItem.backend_task_id == task_id, QueueItem.thumbnail_task_id == task_id)
    )
    if exclude_queue_id is not None:
        stmt = stmt.where(QueueItem.id != exclude_queue_id)
    remaining_refs = int((await db.execute(stmt)).scalar_one() or 0)
    if remaining_refs > 0:
        return

    base_dir = Path(get_settings().temp_video_dir).resolve()
    try:
        delete_cached_video(task_id, base_dir)
    except AppError:
        return
    if purge_thumbnail:
        thumb_dir = (base_dir / "thumbnails").resolve()
        for ext in (".webp", ".jpg"):
            candidate = (thumb_dir / f"{task_id}{ext}").resolve()
            if candidate.is_relative_to(thumb_dir):
                candidate.unlink(missing_ok=True)


async def _compute_next_random_slot_for_device(
    db: AsyncSession,
    *,
    target_device_id: uuid.UUID,
    exclude_queue_id: uuid.UUID | None = None,
    now_wib: datetime | None = None,
) -> datetime:
    settings_row = (
        await db.execute(
            select(DeviceSettings).where(DeviceSettings.device_id == target_device_id)
        )
    ).scalar_one_or_none()
    if settings_row is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Device settings not found for target device.",
            status_code=404,
        )

    now_utc = to_wib(now_wib).astimezone(UTC) if now_wib is not None else datetime.now(UTC)
    existing_timestamps = await fetch_occupied_slots_for_device(
        db,
        target_device_id,
        exclude_queue_id=exclude_queue_id,
        now_utc=now_utc,
    )

    try:
        slots = generate_random_window_slots(
            item_count=1,
            daily_quota=settings_row.daily_video_quota,
            window_start=settings_row.window_start_time,
            window_end=settings_row.window_end_time,
            existing_scheduled_timestamps=existing_timestamps,
            min_cooldown_minutes=settings_row.min_cooldown_minutes,
            now_wib=now_wib,
        )
    except ValueError as exc:
        raise AppError(
            code=ErrorCode.WINDOW_INFEASIBLE,
            message=str(exc),
            status_code=422,
        ) from exc
    except RuntimeError as exc:
        raise AppError(
            code=ErrorCode.WINDOW_INFEASIBLE,
            message=str(exc),
            status_code=422,
        ) from exc
    return slots[0]


def _build_product_rows(
    queue_item_id: uuid.UUID,
    products: list[QueueProductInput],
) -> list[QueueItemProduct]:
    rows: list[QueueItemProduct] = []
    for idx, prod in enumerate(products, start=1):
        rows.append(
            QueueItemProduct(
                queue_item_id=queue_item_id,
                shopee_url=prod.shopee_url.strip(),
                resolved_url=prod.resolved_url,
                shop_id=prod.shop_id,
                item_id=prod.item_id,
                product_name=prod.product_name,
                price=prod.price if prod.price is not None else 0,
                original_price=prod.original_price if prod.original_price is not None else 0,
                commission_rate=(
                    Decimal(str(round(prod.commission_rate, 2)))
                    if prod.commission_rate is not None
                    else Decimal("0.00")
                ),
                thumbnail_url=prod.thumbnail_url,
                sort_order=idx,
            )
        )
    return rows


@router.post(
    "/single",
    response_model=QueueItemResponse,
    status_code=status.HTTP_201_CREATED,
)
async def create_single_queue_item(
    body: SingleQueueCreateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> QueueItemResponse:
    """Create a single scheduled or immediate queue item with 1..6 affiliate products."""
    target_device = await resolve_target_device(db, current_device, body.target_device_id)
    validate_url_syntax_and_host(body.tiktok_url, "tiktok")
    _validate_products(body.products)

    now_utc = datetime.now(UTC)
    if body.is_immediate:
        effective_scheduled_at = (
            body.scheduled_at.astimezone(UTC)
            if body.scheduled_at is not None and body.scheduled_at.tzinfo is not None
            else (to_wib(body.scheduled_at) if body.scheduled_at is not None else now_utc)
        )
    else:
        if body.scheduled_at is None:
            raise AppError(
                code=ErrorCode.VALIDATION_ERROR,
                message="scheduled_at is required when is_immediate is false.",
                status_code=422,
            )
        effective_scheduled_at = to_wib(body.scheduled_at)

    settings = get_settings()
    cache_expires_at = compute_dynamic_cache_expiry(effective_scheduled_at, now=now_utc)
    signed_download = build_signed_media_url(
        settings.base_public_url, body.backend_task_id, "video"
    )

    item = QueueItem(
        owner_id=current_device.owner_id,
        target_device_id=target_device.id,
        tiktok_url=body.tiktok_url.strip(),
        tiktok_video_id=body.tiktok_video_id,
        tiktok_author=body.tiktok_author,
        video_title=body.video_title.strip(),
        video_duration_sec=body.video_duration_sec,
        video_size_bytes=body.video_size_bytes,
        thumbnail_task_id=body.backend_task_id,
        backend_task_id=body.backend_task_id,
        processed_download_url=signed_download,
        file_hash_sha256=body.file_hash_sha256,
        caption_text=body.caption_text,
        hashtags=body.hashtags,
        is_immediate=body.is_immediate,
        scheduled_at=effective_scheduled_at,
        cache_expires_at=cache_expires_at,
        status=QueueStatus.SCHEDULED,
    )
    db.add(item)
    await db.flush()

    for product_row in _build_product_rows(item.id, body.products):
        db.add(product_row)

    await db.commit()
    loaded = await _load_queue_item(db, item.id)

    event_bus.publish(
        current_device.owner_id,
        "queue.created",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
        },
    )
    return serialize_queue_item(loaded)


@router.post(
    "/claim-next",
    response_model=QueueItemResponse,
    responses={204: {"description": "No claimable due item for this device"}},
)
async def claim_next_queue_item(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    body: QueueClaimRequest | None = None,
) -> QueueItemResponse | Response:
    """Atomically claim next due item strictly for current_device via FOR UPDATE SKIP LOCKED."""
    lease_seconds = body.lease_seconds if body is not None else 300
    now_utc = datetime.now(UTC)

    claimable_cond = or_(
        and_(
            QueueItem.status.in_((QueueStatus.READY, QueueStatus.SCHEDULED)),
            or_(QueueItem.is_immediate.is_(True), QueueItem.scheduled_at <= now_utc),
        ),
        and_(
            QueueItem.status == QueueStatus.PROCESSING,
            QueueItem.claim_expires_at.is_not(None),
            QueueItem.claim_expires_at <= now_utc,
        ),
    )

    stmt = (
        select(QueueItem)
        .where(
            QueueItem.target_device_id == current_device.id,
            claimable_cond,
        )
        .order_by(
            QueueItem.is_immediate.desc(),
            QueueItem.scheduled_at.asc(),
            QueueItem.created_at.asc(),
        )
        .with_for_update(skip_locked=True)
        .limit(1)
    )
    item = (await db.execute(stmt)).scalar_one_or_none()
    if item is None:
        return Response(status_code=status.HTTP_204_NO_CONTENT)

    item.status = QueueStatus.PROCESSING
    item.claim_expires_at = now_utc + timedelta(seconds=lease_seconds)
    item.updated_at = now_utc
    await db.commit()

    loaded = await _load_queue_item(db, item.id)
    event_bus.publish(
        current_device.owner_id,
        "queue.updated",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
            "version": loaded.version,
        },
    )
    return serialize_queue_item(loaded)


@router.get("", response_model=QueueListResponse)
async def list_queue_items(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    device_id: Annotated[uuid.UUID | None, Query()] = None,
    status_filter: Annotated[str | None, Query(alias="status")] = None,
    updated_since: Annotated[datetime | None, Query()] = None,
    limit: Annotated[int, Query(ge=1, le=100)] = 50,
    offset: Annotated[int, Query(ge=0)] = 0,
) -> QueueListResponse:
    """List queue items with optional device filter, status filter, and updated_since delta sync."""
    base_conditions = [QueueItem.owner_id == current_device.owner_id]
    if device_id is not None:
        target_device = await resolve_target_device(db, current_device, device_id)
        base_conditions.append(QueueItem.target_device_id == target_device.id)

    parsed_statuses: list[QueueStatus] = []
    if status_filter:
        for raw_token in status_filter.split(","):
            token = raw_token.strip()
            if not token:
                continue
            try:
                parsed_statuses.append(QueueStatus(token))
            except ValueError as exc:
                raise AppError(
                    code=ErrorCode.VALIDATION_ERROR,
                    message=f"Invalid queue status filter '{token}'.",
                    status_code=422,
                ) from exc

    filter_conditions = list(base_conditions)
    if parsed_statuses:
        filter_conditions.append(QueueItem.status.in_(parsed_statuses))
    if updated_since is not None:
        since_aware = (
            updated_since.replace(tzinfo=UTC) if updated_since.tzinfo is None else updated_since
        )
        filter_conditions.append(QueueItem.updated_at >= since_aware)

    total = int(
        (
            await db.execute(select(func.count()).select_from(QueueItem).where(*filter_conditions))
        ).scalar_one()
        or 0
    )

    items_stmt = (
        select(QueueItem)
        .options(selectinload(QueueItem.products))
        .where(*filter_conditions)
        .order_by(QueueItem.scheduled_at.asc(), QueueItem.created_at.asc())
        .limit(limit)
        .offset(offset)
    )
    items = list((await db.execute(items_stmt)).scalars().all())

    counts_stmt = select(
        func.coalesce(
            func.sum(
                case(
                    (
                        QueueItem.status.in_(
                            (QueueStatus.SCHEDULED, QueueStatus.DOWNLOADING, QueueStatus.READY)
                        ),
                        1,
                    ),
                    else_=0,
                )
            ),
            0,
        ).label("scheduled"),
        func.coalesce(
            func.sum(case((QueueItem.status == QueueStatus.PROCESSING, 1), else_=0)),
            0,
        ).label("processing"),
        func.coalesce(
            func.sum(case((QueueItem.status == QueueStatus.COMPLETED, 1), else_=0)),
            0,
        ).label("completed"),
        func.coalesce(
            func.sum(
                case(
                    (QueueItem.status.in_((QueueStatus.FAILED, QueueStatus.CANCELLED)), 1),
                    else_=0,
                )
            ),
            0,
        ).label("failed"),
    ).where(*base_conditions)
    counts_row = (await db.execute(counts_stmt)).one()

    return QueueListResponse(
        items=[serialize_queue_item(it) for it in items],
        total=total,
        counts_by_tab=QueueTabCounts(
            scheduled=int(counts_row.scheduled or 0),
            processing=int(counts_row.processing or 0),
            completed=int(counts_row.completed or 0),
            failed=int(counts_row.failed or 0),
        ),
        server_time=datetime.now(UTC),
    )


def _trigger_batch_worker(batch_id: uuid.UUID) -> None:
    """Spawn async background ingestion worker for batch_id (patchable in unit tests)."""
    schedule_batch_processing(batch_id)


def _parse_hhmm(raw: str) -> time:
    parts = [int(p) for p in raw.split(":")]
    if len(parts) == 2:
        return time(parts[0], parts[1], 0)
    return time(parts[0], parts[1], parts[2])


@router.post(
    "/batch",
    response_model=BatchJobResponse,
    status_code=status.HTTP_202_ACCEPTED,
    tags=["Batch"],
)
async def create_batch_job(
    body: BatchCreateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> BatchJobResponse:
    """Persist crash-recoverable batch lines and enqueue async processing (202 Accepted)."""
    if len(body.raw_lines) > MAX_BATCH_LINES:
        raise AppError(
            code=ErrorCode.BATCH_LINE_LIMIT_EXCEEDED,
            message=f"Maximum {MAX_BATCH_LINES} lines are allowed per batch job.",
            status_code=422,
            details={"max_lines": MAX_BATCH_LINES, "received": len(body.raw_lines)},
        )

    target_device = await resolve_target_device(db, current_device, body.target_device_id)
    win_start = _parse_hhmm(body.window_start)
    win_end = _parse_hhmm(body.window_end)
    try:
        validate_window_parameters(
            daily_quota=body.daily_quota,
            window_start=win_start,
            window_end=win_end,
            min_cooldown_minutes=body.min_cooldown_minutes,
        )
    except ValueError as exc:
        raise AppError(
            code=ErrorCode.WINDOW_INFEASIBLE,
            message=str(exc),
            status_code=422,
        ) from exc

    batch = BatchJob(
        owner_id=current_device.owner_id,
        target_device_id=target_device.id,
        total_items=len(body.raw_lines),
        processed_items=0,
        succeeded_items=0,
        failed_items=0,
        status=BatchStatus.PENDING,
        daily_quota=body.daily_quota,
        window_start=win_start,
        window_end=win_end,
        min_cooldown_minutes=body.min_cooldown_minutes,
        global_keywords=body.global_keywords,
    )
    db.add(batch)
    await db.flush()

    for line_no, raw_line in enumerate(body.raw_lines, start=1):
        db.add(
            BatchJobItem(
                batch_id=batch.id,
                line_number=line_no,
                raw_line=raw_line.strip(),
                status=BatchItemStatus.PENDING,
            )
        )

    await db.commit()
    await db.refresh(batch)

    _trigger_batch_worker(batch.id)
    return BatchJobResponse.model_validate(batch)


@router.get(
    "/batch/{batch_id}",
    response_model=BatchJobDetailResponse,
    tags=["Batch"],
)
async def get_batch_job(
    batch_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> BatchJobDetailResponse:
    """Return batch job progress summary and per-line item results."""
    stmt = (
        select(BatchJob)
        .options(selectinload(BatchJob.items))
        .where(BatchJob.id == batch_id)
        .execution_options(populate_existing=True)
    )
    batch = (await db.execute(stmt)).scalar_one_or_none()
    if batch is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Batch job not found.",
            status_code=404,
        )
    if batch.owner_id != current_device.owner_id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Batch job belongs to another owner.",
            status_code=403,
        )

    sorted_items = sorted(batch.items, key=lambda it: it.line_number)
    return BatchJobDetailResponse(
        id=batch.id,
        target_device_id=batch.target_device_id,
        total_items=batch.total_items,
        processed_items=batch.processed_items,
        succeeded_items=batch.succeeded_items,
        failed_items=batch.failed_items,
        status=batch.status,
        daily_quota=batch.daily_quota,
        window_start=batch.window_start,
        window_end=batch.window_end,
        min_cooldown_minutes=batch.min_cooldown_minutes,
        global_keywords=batch.global_keywords,
        created_at=batch.created_at,
        updated_at=batch.updated_at,
        items=[BatchJobItemResponse.model_validate(it) for it in sorted_items],
    )


@router.post(
    "/batch/{batch_id}/retry-failed",
    response_model=BatchJobResponse,
    status_code=status.HTTP_202_ACCEPTED,
    tags=["Batch"],
)
async def retry_failed_batch_lines(
    batch_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> BatchJobResponse:
    """Reset only failed lines in an existing batch job and re-enqueue async processing."""
    batch = (
        await db.execute(select(BatchJob).where(BatchJob.id == batch_id).with_for_update())
    ).scalar_one_or_none()
    if batch is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Batch job not found.",
            status_code=404,
        )
    if batch.owner_id != current_device.owner_id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Batch job belongs to another owner.",
            status_code=403,
        )

    active_items_count = int(
        (
            await db.execute(
                select(func.count())
                .select_from(BatchJobItem)
                .where(
                    BatchJobItem.batch_id == batch_id,
                    BatchJobItem.status.in_(
                        (BatchItemStatus.PENDING, BatchItemStatus.PROCESSING)
                    ),
                )
            )
        ).scalar_one()
        or 0
    )
    if active_items_count > 0 or batch.status in (BatchStatus.PENDING, BatchStatus.PROCESSING):
        raise AppError(
            code=ErrorCode.VERSION_CONFLICT,
            message=(
                "Batch job is still in progress; wait until completion before retrying."
            ),
            status_code=409,
        )

    now_utc = datetime.now(UTC)
    failed_items = list(
        (
            await db.execute(
                select(BatchJobItem).where(
                    BatchJobItem.batch_id == batch_id,
                    BatchJobItem.status == BatchItemStatus.FAILED,
                )
            )
        )
        .scalars()
        .all()
    )

    if failed_items:
        for item in failed_items:
            item.status = BatchItemStatus.PENDING
            item.error_message = None
            item.updated_at = now_utc

        succeeded_count = int(
            (
                await db.execute(
                    select(func.count())
                    .select_from(BatchJobItem)
                    .where(
                        BatchJobItem.batch_id == batch_id,
                        BatchJobItem.status == BatchItemStatus.SUCCEEDED,
                    )
                )
            ).scalar_one()
            or 0
        )
        batch.succeeded_items = succeeded_count
        batch.failed_items = 0
        batch.processed_items = succeeded_count
        batch.status = BatchStatus.PROCESSING
        batch.updated_at = now_utc
        await db.commit()
        await db.refresh(batch)
        _trigger_batch_worker(batch.id)
    else:
        await db.commit()

    return BatchJobResponse.model_validate(batch)


@router.get("/{queue_id}", response_model=QueueItemResponse)
async def get_queue_item(
    queue_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> QueueItemResponse:
    """Fetch a single queue item and its 1..6 affiliate products."""
    item = await _load_queue_item(db, queue_id)
    _assert_owner_scope(item, current_device)
    return serialize_queue_item(item)


@router.patch("/{queue_id}", response_model=QueueItemResponse)
async def update_queue_item(
    queue_id: uuid.UUID,
    body: QueueItemUpdateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> QueueItemResponse:
    """Edit queue item fields with optimistic locking and MP4/TTL cache consistency."""
    item = await _load_queue_item(db, queue_id, for_update=True)
    _assert_owner_scope(item, current_device)
    _assert_expected_version(item, body.expected_version)

    if body.products is not None:
        _validate_products(body.products)

    old_task_id = item.backend_task_id
    media_invalidated = False

    if body.target_device_id is not None and body.target_device_id != item.target_device_id:
        new_target = await resolve_target_device(db, current_device, body.target_device_id)
        item.target_device_id = new_target.id
        media_invalidated = True

    tiktok_url_changed = False
    if body.tiktok_url is not None and body.tiktok_url.strip() != item.tiktok_url:
        validate_url_syntax_and_host(body.tiktok_url, "tiktok")
        item.tiktok_url = body.tiktok_url.strip()
        tiktok_url_changed = True
        media_invalidated = True

    if body.backend_task_id is not None and body.backend_task_id != item.backend_task_id:
        item.backend_task_id = body.backend_task_id
        item.thumbnail_task_id = body.backend_task_id
        item.processed_download_url = build_signed_media_url(
            get_settings().base_public_url, body.backend_task_id, "video"
        )
        media_invalidated = True
    elif tiktok_url_changed and body.backend_task_id is None:
        # New TikTok URL supplied without a freshly fetched task_id: clear stale media links
        # so Android never downloads the old video's MP4 for the updated TikTok URL.
        item.backend_task_id = None
        item.thumbnail_task_id = None
        item.processed_download_url = None
        item.tiktok_video_id = None
        if body.file_hash_sha256 is None:
            item.file_hash_sha256 = None

    if body.file_hash_sha256 is not None:
        item.file_hash_sha256 = body.file_hash_sha256

    if body.video_title is not None:
        cleaned_title = body.video_title.strip()
        if not cleaned_title:
            raise AppError(
                code=ErrorCode.VALIDATION_ERROR,
                message="video_title must not be blank.",
                status_code=422,
            )
        item.video_title = cleaned_title

    if body.caption_text is not None:
        item.caption_text = body.caption_text

    if body.hashtags is not None:
        item.hashtags = body.hashtags

    if body.scheduled_at is not None:
        item.scheduled_at = to_wib(body.scheduled_at)
        item.is_immediate = False
        item.cache_expires_at = compute_dynamic_cache_expiry(item.scheduled_at)

    if media_invalidated:
        item.local_file_path = None
        if item.status in (QueueStatus.READY, QueueStatus.DOWNLOADING):
            item.status = QueueStatus.SCHEDULED
        item.cache_expires_at = compute_dynamic_cache_expiry(item.scheduled_at)

    if body.products is not None:
        with db.no_autoflush:
            await db.execute(
                delete(QueueItemProduct).where(QueueItemProduct.queue_item_id == item.id)
            )
        for prod_row in _build_product_rows(item.id, body.products):
            db.add(prod_row)

    # Touch queue_items once so PostgreSQL trg_queue_items_bump_version increments version by +1
    item.updated_at = datetime.now(UTC)
    await db.commit()

    if old_task_id and old_task_id != item.backend_task_id:
        await _purge_unused_cache_files(
            db,
            task_id=old_task_id,
            exclude_queue_id=item.id,
            purge_thumbnail=False,
        )

    loaded = await _load_queue_item(db, item.id)
    event_bus.publish(
        current_device.owner_id,
        "queue.updated",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
            "version": loaded.version,
        },
    )
    return serialize_queue_item(loaded)


@router.delete("/{queue_id}", status_code=status.HTTP_204_NO_CONTENT)
async def delete_queue_item(
    queue_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> Response:
    """Delete a queue item and clean up its temporary server cache if unreferenced."""
    item = await _load_queue_item(db, queue_id, for_update=True)
    _assert_owner_scope(item, current_device)

    task_id = item.backend_task_id
    target_device_id = item.target_device_id
    owner_id = item.owner_id

    await db.delete(item)
    await db.commit()

    await _purge_unused_cache_files(db, task_id=task_id, purge_thumbnail=True)

    event_bus.publish(
        owner_id,
        "queue.deleted",
        {
            "queue_item_id": str(queue_id),
            "target_device_id": str(target_device_id),
        },
    )
    return Response(status_code=status.HTTP_204_NO_CONTENT)


@router.post("/{queue_id}/reschedule", response_model=QueueItemResponse)
async def reschedule_queue_item(
    queue_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    body: QueueRescheduleRequest | None = None,
) -> QueueItemResponse:
    """Reschedule item explicitly or via Stratified Random Windowing (Overlay [Batal])."""
    item = await _load_queue_item(db, queue_id, for_update=True)
    _assert_owner_scope(item, current_device)

    if item.status == QueueStatus.COMPLETED:
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Completed queue items cannot be rescheduled.",
            status_code=422,
        )

    if body is not None and body.expected_version is not None:
        _assert_expected_version(item, body.expected_version)

    if body is not None and body.scheduled_at is not None:
        new_slot = to_wib(body.scheduled_at)
    else:
        new_slot = await _compute_next_random_slot_for_device(
            db,
            target_device_id=item.target_device_id,
            exclude_queue_id=item.id,
        )

    item.scheduled_at = new_slot
    item.is_immediate = False
    item.claim_expires_at = None
    item.error_message = None
    item.cache_expires_at = compute_dynamic_cache_expiry(new_slot)
    # Keep pre-downloaded local_file_path intact (Overlay [Batal] preserves MP4)
    item.status = QueueStatus.READY if item.local_file_path else QueueStatus.SCHEDULED
    item.updated_at = datetime.now(UTC)
    await db.commit()

    loaded = await _load_queue_item(db, item.id)
    event_bus.publish(
        current_device.owner_id,
        "queue.updated",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
            "version": loaded.version,
        },
    )
    return serialize_queue_item(loaded)


@router.post("/{queue_id}/retry", response_model=QueueItemResponse)
async def retry_queue_item(
    queue_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> QueueItemResponse:
    """Manually reset a failed or cancelled queue item back into active queue."""
    item = await _load_queue_item(db, queue_id, for_update=True)
    _assert_owner_scope(item, current_device)

    if item.status not in (QueueStatus.FAILED, QueueStatus.CANCELLED):
        raise AppError(
            code=ErrorCode.VALIDATION_ERROR,
            message="Only failed or cancelled queue items can be retried.",
            status_code=422,
            details={"current_status": item.status.value},
        )

    now_utc = datetime.now(UTC)
    if item.scheduled_at < now_utc:
        item.scheduled_at = now_utc
    item.status = QueueStatus.READY if item.local_file_path else QueueStatus.SCHEDULED
    item.retry_count = 0
    item.error_message = None
    item.claim_expires_at = None
    item.cache_expires_at = compute_dynamic_cache_expiry(item.scheduled_at, now=now_utc)
    item.updated_at = now_utc
    await db.commit()

    loaded = await _load_queue_item(db, item.id)
    event_bus.publish(
        current_device.owner_id,
        "queue.updated",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
            "version": loaded.version,
        },
    )
    return serialize_queue_item(loaded)


@router.patch("/{queue_id}/status", response_model=QueueItemResponse)
async def update_queue_item_status(
    queue_id: uuid.UUID,
    body: QueueStatusUpdateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> QueueItemResponse:
    """Transition execution state with strict target_device_id isolation & optimistic locking."""
    item = await _load_queue_item(db, queue_id, for_update=True)
    _assert_owner_scope(item, current_device)
    _assert_target_device_scope(item, current_device)
    _assert_expected_version(item, body.expected_version)

    now_utc = datetime.now(UTC)
    fields_set = body.model_fields_set

    item.status = body.status
    if "local_file_path" in fields_set:
        item.local_file_path = body.local_file_path
    if "retry_count" in fields_set and body.retry_count is not None:
        item.retry_count = body.retry_count
    if "error_message" in fields_set:
        item.error_message = body.error_message

    if body.status == QueueStatus.COMPLETED:
        item.posted_at = (
            to_wib(body.posted_at) if body.posted_at is not None else now_utc
        )
        item.claim_expires_at = None
        if "error_message" not in fields_set:
            item.error_message = None
    elif body.status == QueueStatus.PROCESSING:
        if item.claim_expires_at is None or item.claim_expires_at <= now_utc:
            item.claim_expires_at = now_utc + timedelta(seconds=300)
    elif body.status in (QueueStatus.FAILED, QueueStatus.CANCELLED):
        item.claim_expires_at = None
    elif body.status in (QueueStatus.SCHEDULED, QueueStatus.READY, QueueStatus.DOWNLOADING):
        item.claim_expires_at = None
        if body.scheduled_at is not None:
            item.scheduled_at = to_wib(body.scheduled_at)
            item.cache_expires_at = compute_dynamic_cache_expiry(item.scheduled_at, now=now_utc)

    item.updated_at = now_utc
    await db.commit()

    loaded = await _load_queue_item(db, item.id)
    event_bus.publish(
        current_device.owner_id,
        "queue.updated",
        {
            "queue_item_id": str(loaded.id),
            "target_device_id": str(loaded.target_device_id),
            "status": loaded.status.value,
            "version": loaded.version,
        },
    )
    return serialize_queue_item(loaded)


async def compute_today_productivity(
    db: AsyncSession,
    target_device_id: uuid.UUID,
    *,
    now_wib: datetime | None = None,
) -> ProductivityTodayResponse:
    """Compute daily posting productivity strictly in Asia/Jakarta (WIB) calendar date."""
    current_wib = to_wib(now_wib) if now_wib is not None else datetime.now(WIB)
    today_wib = current_wib.date()
    day_start_wib = datetime.combine(today_wib, time(0, 0, 0), tzinfo=WIB)
    day_end_wib = day_start_wib + timedelta(days=1)

    is_posted_today = and_(
        QueueItem.status == QueueStatus.COMPLETED,
        QueueItem.posted_at.is_not(None),
        QueueItem.posted_at >= day_start_wib,
        QueueItem.posted_at < day_end_wib,
    )

    stats_stmt = select(
        func.coalesce(func.sum(case((is_posted_today, 1), else_=0)), 0).label("posted_today"),
        func.coalesce(
            func.sum(
                case(
                    (
                        QueueItem.status.in_(
                            (QueueStatus.SCHEDULED, QueueStatus.DOWNLOADING, QueueStatus.READY)
                        ),
                        1,
                    ),
                    else_=0,
                )
            ),
            0,
        ).label("pending_queue"),
        func.coalesce(
            func.sum(case((QueueItem.status == QueueStatus.FAILED, 1), else_=0)),
            0,
        ).label("failed_count"),
        func.coalesce(
            func.sum(case((QueueItem.status == QueueStatus.COMPLETED, 1), else_=0)),
            0,
        ).label("completed_total"),
    ).where(QueueItem.target_device_id == target_device_id)
    stats_row = (await db.execute(stats_stmt)).one()

    posted_today = int(stats_row.posted_today or 0)
    pending_queue = int(stats_row.pending_queue or 0)
    failed_count = int(stats_row.failed_count or 0)
    completed_total = int(stats_row.completed_total or 0)

    denom = completed_total + failed_count
    success_rate = round((completed_total / denom) * 100.0, 1) if denom > 0 else 100.0

    carts_stmt = (
        select(func.count(QueueItemProduct.id))
        .select_from(QueueItemProduct)
        .join(QueueItem, QueueItem.id == QueueItemProduct.queue_item_id)
        .where(
            QueueItem.target_device_id == target_device_id,
            is_posted_today,
        )
    )
    carts_today = int((await db.execute(carts_stmt)).scalar_one() or 0)

    return ProductivityTodayResponse(
        target_device_id=target_device_id,
        date_wib=today_wib,
        posted_today=posted_today,
        pending_queue=pending_queue,
        failed_count=failed_count,
        success_rate_percent=success_rate,
        affiliate_carts_tagged_today=carts_today,
    )


@analytics_router.get("/today", response_model=ProductivityTodayResponse)
async def get_today_analytics(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    device_id: Annotated[uuid.UUID | None, Query()] = None,
) -> ProductivityTodayResponse:
    """Return authenticated daily posting productivity strictly in Asia/Jakarta (WIB)."""
    target_device = await resolve_target_device(db, current_device, device_id)
    return await compute_today_productivity(db, target_device.id)


@sync_router.post("/offline-batch", response_model=OfflineSyncBatchResponse)
async def sync_offline_batch(
    body: OfflineSyncBatchRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> OfflineSyncBatchResponse:
    """Idempotently replay Android Room PendingSync mutations after PC/VPS reconnects."""
    results: list[OfflineMutationResult] = []
    now_utc = datetime.now(UTC)
    current_device_id = current_device.id
    current_owner_id = current_device.owner_id

    for mutation in body.mutations:
        try:
            if mutation.mutation_type == "log_create":
                payload = mutation.payload
                raw_event_id = payload.get("client_event_id") or str(mutation.client_mutation_id)
                client_event_id = uuid.UUID(str(raw_event_id))
                existing_log = (
                    await db.execute(
                        select(AutomationLog).where(
                            AutomationLog.client_event_id == client_event_id
                        )
                    )
                ).scalar_one_or_none()
                if existing_log is not None:
                    if existing_log.device_id != current_device_id:
                        raise AppError(
                            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
                            message="client_event_id belongs to another device.",
                            status_code=403,
                        )
                    results.append(
                        OfflineMutationResult(
                            client_mutation_id=mutation.client_mutation_id,
                            outcome="duplicate_ignored",
                            message="Log already recorded.",
                        )
                    )
                    continue

                if mutation.queue_item_id is not None:
                    linked_item = await _load_queue_item(db, mutation.queue_item_id)
                    if linked_item.owner_id != current_owner_id:
                        raise AppError(
                            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
                            message="Queue item belongs to another owner.",
                            status_code=403,
                        )

                log_entry = AutomationLog(
                    client_event_id=client_event_id,
                    device_id=current_device_id,
                    queue_item_id=mutation.queue_item_id,
                    step_name=str(payload.get("step_name", "OFFLINE_SYNC"))[:64],
                    status=LogStatus(str(payload.get("status", "info"))),
                    message=str(payload.get("message", ""))[:1000] or "Offline event",
                    debug_node_dump=redact_node_dump(payload.get("debug_node_dump")),
                )
                db.add(log_entry)
                await db.commit()
                await db.refresh(log_entry)
                event_bus.publish(
                    current_owner_id,
                    "log.created",
                    {
                        "log_id": str(log_entry.id),
                        "device_id": str(current_device_id),
                        "status": log_entry.status.value,
                        "step_name": log_entry.step_name,
                    },
                )
                results.append(
                    OfflineMutationResult(
                        client_mutation_id=mutation.client_mutation_id,
                        outcome="applied",
                    )
                )
                continue

            if mutation.queue_item_id is None:
                results.append(
                    OfflineMutationResult(
                        client_mutation_id=mutation.client_mutation_id,
                        outcome="error",
                        server_error_code=ErrorCode.VALIDATION_ERROR.value,
                        message="queue_item_id is required.",
                    )
                )
                continue

            item = await _load_queue_item(db, mutation.queue_item_id, for_update=True)
            if item.owner_id != current_owner_id:
                raise AppError(
                    code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
                    message="Queue item belongs to another owner.",
                    status_code=403,
                )
            if item.target_device_id != current_device_id:
                raise AppError(
                    code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
                    message="Only the assigned target device may update execution status.",
                    status_code=403,
                )

            if mutation.expected_version is not None and item.version != mutation.expected_version:
                actual_ver = item.version
                await db.rollback()
                results.append(
                    OfflineMutationResult(
                        client_mutation_id=mutation.client_mutation_id,
                        outcome="version_conflict",
                        new_version=actual_ver,
                        server_error_code=ErrorCode.VERSION_CONFLICT.value,
                        message="Stale item version.",
                    )
                )
                continue

            if mutation.mutation_type == "queue_status_update":
                new_status = QueueStatus(str(mutation.payload["status"]))
                item.status = new_status
                if "local_file_path" in mutation.payload:
                    item.local_file_path = mutation.payload["local_file_path"]
                if (
                    "retry_count" in mutation.payload
                    and mutation.payload["retry_count"] is not None
                ):
                    retry_val = int(mutation.payload["retry_count"])
                    if not (0 <= retry_val <= 5):
                        raise AppError(
                            code=ErrorCode.VALIDATION_ERROR,
                            message="retry_count must be between 0 and 5.",
                            status_code=422,
                        )
                    item.retry_count = retry_val
                if "error_message" in mutation.payload:
                    item.error_message = mutation.payload["error_message"]
                if new_status == QueueStatus.COMPLETED:
                    raw_posted = mutation.payload.get("posted_at")
                    item.posted_at = (
                        to_wib(datetime.fromisoformat(raw_posted))
                        if isinstance(raw_posted, str)
                        else to_wib(mutation.occurred_at)
                    )
                    item.claim_expires_at = None
                elif new_status == QueueStatus.PROCESSING:
                    if item.claim_expires_at is None or item.claim_expires_at <= now_utc:
                        item.claim_expires_at = now_utc + timedelta(seconds=300)
                elif new_status in (QueueStatus.FAILED, QueueStatus.CANCELLED):
                    item.claim_expires_at = None
                elif new_status in (
                    QueueStatus.SCHEDULED,
                    QueueStatus.READY,
                    QueueStatus.DOWNLOADING,
                ):
                    item.claim_expires_at = None
                    raw_sched_update = mutation.payload.get("scheduled_at")
                    if isinstance(raw_sched_update, str):
                        item.scheduled_at = to_wib(datetime.fromisoformat(raw_sched_update))
                        item.cache_expires_at = compute_dynamic_cache_expiry(
                            item.scheduled_at, now=now_utc
                        )
                item.updated_at = now_utc
                await db.commit()
                await db.refresh(item)
                event_bus.publish(
                    current_owner_id,
                    "queue.updated",
                    {
                        "queue_item_id": str(item.id),
                        "target_device_id": str(item.target_device_id),
                        "status": item.status.value,
                        "version": item.version,
                    },
                )
                results.append(
                    OfflineMutationResult(
                        client_mutation_id=mutation.client_mutation_id,
                        outcome="applied",
                        new_version=item.version,
                    )
                )
            elif mutation.mutation_type == "queue_reschedule":
                if item.status == QueueStatus.COMPLETED:
                    raise AppError(
                        code=ErrorCode.VALIDATION_ERROR,
                        message="Completed queue items cannot be rescheduled.",
                        status_code=422,
                    )
                raw_sched = mutation.payload.get("scheduled_at")
                if isinstance(raw_sched, str):
                    new_slot = to_wib(datetime.fromisoformat(raw_sched))
                else:
                    new_slot = await _compute_next_random_slot_for_device(
                        db,
                        target_device_id=item.target_device_id,
                        exclude_queue_id=item.id,
                    )
                item.scheduled_at = new_slot
                item.is_immediate = False
                item.claim_expires_at = None
                item.cache_expires_at = compute_dynamic_cache_expiry(new_slot, now=now_utc)
                item.status = (
                    QueueStatus.READY if item.local_file_path else QueueStatus.SCHEDULED
                )
                item.updated_at = now_utc
                await db.commit()
                await db.refresh(item)
                event_bus.publish(
                    current_owner_id,
                    "queue.updated",
                    {
                        "queue_item_id": str(item.id),
                        "target_device_id": str(item.target_device_id),
                        "status": item.status.value,
                        "version": item.version,
                    },
                )
                results.append(
                    OfflineMutationResult(
                        client_mutation_id=mutation.client_mutation_id,
                        outcome="applied",
                        new_version=item.version,
                    )
                )
        except AppError as exc:
            await db.rollback()
            results.append(
                OfflineMutationResult(
                    client_mutation_id=mutation.client_mutation_id,
                    outcome="error",
                    server_error_code=exc.code.value,
                    message=exc.message,
                )
            )
        except Exception as exc:
            await db.rollback()
            logger.warning("Offline mutation %s failed: %s", mutation.client_mutation_id, exc)
            results.append(
                OfflineMutationResult(
                    client_mutation_id=mutation.client_mutation_id,
                    outcome="error",
                    server_error_code=ErrorCode.VALIDATION_ERROR.value,
                    message="Failed to apply offline mutation.",
                )
            )

    return OfflineSyncBatchResponse(results=results, server_time=datetime.now(UTC))
