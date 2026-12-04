"""Pydantic v2 schemas for ShoFast REST API contracts."""

import uuid
from datetime import date, datetime, time
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

from app.db.models import BatchItemStatus, BatchStatus, LogStatus, QueueStatus


class DevicePairRequest(BaseModel):
    """Payload to pair a new Android executor device (e.g. Samsung A53/A54)."""

    device_name: str = Field(min_length=2, max_length=64)
    shopee_account_label: str = Field(default="", max_length=64)
    owner_display_name: str = Field(default="Owner", max_length=64)


class DeviceResponse(BaseModel):
    """Public paired device representation (never exposes token_hash)."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    owner_id: uuid.UUID
    device_name: str
    shopee_account_label: str
    is_active: bool
    last_seen_at: datetime | None = None
    created_at: datetime


class DeviceSettingsResponse(BaseModel):
    """Per-device anti-bot scheduling and retry configuration."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    device_id: uuid.UUID
    window_start_time: time
    window_end_time: time
    daily_video_quota: int
    min_cooldown_minutes: int
    auto_retry_max: int
    cleanup_after_post: bool
    default_ai_style: str
    updated_at: datetime


class DevicePairResponse(BaseModel):
    """Returned once on device pairing with plaintext 256-bit token."""

    device: DeviceResponse
    device_token: str
    settings: DeviceSettingsResponse


class DeviceListResponse(BaseModel):
    """List of paired devices belonging to the owner."""

    items: list[DeviceResponse]


class CurrentDeviceResponse(BaseModel):
    """Current authenticated device profile and its settings."""

    device: DeviceResponse
    settings: DeviceSettingsResponse


class DeviceSettingsUpdateRequest(BaseModel):
    """Partial update payload for device scheduling and anti-bot settings."""

    window_start_time: time | None = None
    window_end_time: time | None = None
    daily_video_quota: int | None = Field(default=None, ge=1, le=30)
    min_cooldown_minutes: int | None = Field(default=None, ge=15, le=720)
    auto_retry_max: int | None = Field(default=None, ge=0, le=5)
    cleanup_after_post: bool | None = None
    default_ai_style: str | None = Field(default=None, max_length=300)


class AutomationLogCreateRequest(BaseModel):
    """Idempotent log creation request from Android Room/Accessibility engine."""

    client_event_id: uuid.UUID
    queue_item_id: uuid.UUID | None = None
    step_name: str = Field(min_length=1, max_length=64)
    status: LogStatus
    message: str = Field(min_length=1, max_length=1000)
    debug_node_dump: str | None = Field(default=None, max_length=4096)


class AutomationLogResponse(BaseModel):
    """Automation log entry returned to HomeScreen and AllLogsSheet."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    client_event_id: uuid.UUID | None = None
    device_id: uuid.UUID | None = None
    queue_item_id: uuid.UUID | None = None
    step_name: str
    status: LogStatus
    message: str
    debug_node_dump: str | None = None
    is_read: bool
    acknowledged_at: datetime | None = None
    created_at: datetime


class AutomationLogListResponse(BaseModel):
    """List of automation logs with unread error count for notification bell."""

    items: list[AutomationLogResponse]
    unread_error_count: int


class LogAckReadRequest(BaseModel):
    """Optional list of specific log IDs to mark as read."""

    log_ids: list[uuid.UUID] | None = None


class LogAckReadResponse(BaseModel):
    """Count of newly acknowledged unread logs."""

    acknowledged_count: int


class TikTokFetchRequest(BaseModel):
    """Request to fetch and process a TikTok video without watermark."""

    tiktok_url: str = Field(min_length=10, max_length=500)
    target_device_id: uuid.UUID | None = None


class TikTokFetchResponse(BaseModel):
    """Metadata and signed media URLs returned after TikTok fetch/processing."""

    task_id: str
    tiktok_video_id: str
    author: str
    title: str
    duration_sec: int
    size_bytes: int
    resolution: str
    is_duplicate_warning: bool
    thumbnail_url: str
    download_url: str
    file_hash_sha256: str
    cache_expires_at: datetime


class ShopeeResolveRequest(BaseModel):
    """Request to safely resolve a Shopee shortlink or product URL."""

    shopee_url: str = Field(min_length=10, max_length=500)


class ResolvedProduct(BaseModel):
    """Publicly extracted Shopee product metadata (OpenGraph or slug fallback)."""

    shopee_url: str
    resolved_url: str
    shop_id: str
    item_id: str
    product_name: str = Field(max_length=250)
    price: int | None = Field(default=None, ge=0)
    original_price: int | None = Field(default=None, ge=0)
    commission_rate: float | None = Field(default=None, ge=0, le=100)
    thumbnail_url: str | None = None
    resolution_source: Literal["opengraph", "slug_fallback"]


class AiGenerateCaptionRequest(BaseModel):
    """Request payload for generating unique Shopee Video caption and hashtags."""

    keywords: str | None = Field(default=None, max_length=200)
    video_title: str = Field(min_length=1, max_length=300)
    product_names: list[str] = Field(min_length=1, max_length=6)
    style: str | None = Field(default=None, max_length=300)

    @field_validator("video_title")
    @classmethod
    def validate_video_title(cls, value: str) -> str:
        """Ensure video_title is non-empty after trimming whitespace."""
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("video_title must not be blank")
        return cleaned

    @field_validator("product_names")
    @classmethod
    def validate_product_names(cls, items: list[str]) -> list[str]:
        """Validate each product name length stays within 1..200 chars."""
        cleaned_items: list[str] = []
        for item in items:
            cleaned = item.strip()
            if not cleaned or len(cleaned) > 200:
                raise ValueError("Each product_names item must be between 1 and 200 characters")
            cleaned_items.append(cleaned)
        return cleaned_items


class AiGenerateCaptionResponse(BaseModel):
    """Strict structured response containing caption copy and 3..8 hashtags."""

    caption_text: str = Field(min_length=1, max_length=600)
    hashtags: list[str] = Field(min_length=3, max_length=8)


class QueueProductInput(BaseModel):
    """Affiliate product attached to a single queue item (1..6 per video)."""

    shopee_url: str = Field(min_length=1, max_length=500)
    resolved_url: str | None = Field(default=None, max_length=1000)
    shop_id: str | None = Field(default=None, max_length=64)
    item_id: str | None = Field(default=None, max_length=64)
    product_name: str = Field(min_length=1, max_length=250)
    price: int | None = Field(default=0, ge=0)
    original_price: int | None = Field(default=0, ge=0)
    commission_rate: float | None = Field(default=0.0, ge=0, le=100)
    thumbnail_url: str | None = Field(default=None, max_length=1000)

    @field_validator("product_name")
    @classmethod
    def validate_product_name(cls, value: str) -> str:
        """Ensure product_name is non-empty after stripping whitespace."""
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("product_name must not be blank")
        return cleaned


class QueueProductResponse(QueueProductInput):
    """Serialized affiliate product row belonging to a queue item."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    queue_item_id: uuid.UUID
    sort_order: int = Field(ge=1, le=6)
    created_at: datetime


class SingleQueueCreateRequest(BaseModel):
    """Request payload to schedule or immediately post a single video."""

    target_device_id: uuid.UUID
    tiktok_url: str = Field(min_length=10, max_length=500)
    tiktok_video_id: str | None = Field(default=None, max_length=64)
    tiktok_author: str | None = Field(default=None, max_length=120)
    video_title: str = Field(min_length=1, max_length=300)
    video_duration_sec: int = Field(default=0, ge=0)
    video_size_bytes: int = Field(default=0, ge=0)
    backend_task_id: str = Field(pattern=r"^[a-zA-Z0-9_-]{16,64}$")
    file_hash_sha256: str | None = Field(default=None, pattern=r"^[a-fA-F0-9]{64}$")
    caption_text: str = Field(default="", max_length=2200)
    hashtags: list[str] = Field(default_factory=list, max_length=15)
    is_immediate: bool = False
    scheduled_at: datetime | None = None
    products: list[QueueProductInput] = Field(min_length=1)

    @field_validator("video_title")
    @classmethod
    def validate_single_video_title(cls, value: str) -> str:
        """Reject whitespace-only video_title values."""
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("video_title must not be blank")
        return cleaned

    @field_validator("hashtags")
    @classmethod
    def validate_single_hashtags(cls, items: list[str]) -> list[str]:
        """Enforce OpenAPI maxLength=64 per hashtag item."""
        for tag in items:
            if len(tag) > 64:
                raise ValueError("Each hashtag must be at most 64 characters")
        return items


class QueueItemResponse(BaseModel):
    """Full queue item payload returned to Android Queue, Studio, and Home screens."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    sequence_number: int
    owner_id: uuid.UUID
    target_device_id: uuid.UUID
    batch_id: uuid.UUID | None = None
    tiktok_url: str
    tiktok_video_id: str | None = None
    tiktok_author: str | None = None
    video_title: str
    video_duration_sec: int
    video_size_bytes: int
    thumbnail_task_id: str | None = None
    thumbnail_url: str | None = None
    backend_task_id: str | None = None
    processed_download_url: str | None = None
    local_file_path: str | None = None
    file_hash_sha256: str | None = None
    caption_text: str
    hashtags: list[str]
    is_immediate: bool
    scheduled_at: datetime
    posted_at: datetime | None = None
    claim_expires_at: datetime | None = None
    cache_expires_at: datetime | None = None
    status: QueueStatus
    retry_count: int
    version: int
    error_message: str | None = None
    products: list[QueueProductResponse]
    created_at: datetime
    updated_at: datetime


class QueueTabCounts(BaseModel):
    """Per-tab counters displayed on QueueScreen."""

    scheduled: int
    processing: int
    completed: int
    failed: int


class QueueListResponse(BaseModel):
    """Paginated queue listing with tab counts and server timestamp for delta sync."""

    items: list[QueueItemResponse]
    total: int
    counts_by_tab: QueueTabCounts
    server_time: datetime


class QueueItemUpdateRequest(BaseModel):
    """Optimistically locked partial update for an existing queue item."""

    expected_version: int = Field(ge=1)
    target_device_id: uuid.UUID | None = None
    tiktok_url: str | None = Field(default=None, max_length=500)
    backend_task_id: str | None = Field(default=None, pattern=r"^[a-zA-Z0-9_-]{16,64}$")
    file_hash_sha256: str | None = Field(default=None, pattern=r"^[a-fA-F0-9]{64}$")
    video_title: str | None = Field(default=None, min_length=1, max_length=300)
    caption_text: str | None = Field(default=None, max_length=2200)
    hashtags: list[str] | None = Field(default=None, max_length=15)
    scheduled_at: datetime | None = None
    products: list[QueueProductInput] | None = Field(default=None, min_length=1)

    @field_validator("hashtags")
    @classmethod
    def validate_update_hashtags(cls, items: list[str] | None) -> list[str] | None:
        """Enforce OpenAPI maxLength=64 per hashtag item when provided."""
        if items is None:
            return None
        for tag in items:
            if len(tag) > 64:
                raise ValueError("Each hashtag must be at most 64 characters")
        return items


class QueueRescheduleRequest(BaseModel):
    """Explicit or auto-random reschedule payload (used by Overlay [Batal] & Queue menu)."""

    expected_version: int | None = Field(default=None, ge=1)
    scheduled_at: datetime | None = None


class QueueClaimRequest(BaseModel):
    """Optional lease duration for atomic device queue claim."""

    lease_seconds: int = Field(default=300, ge=60, le=900)


class QueueStatusUpdateRequest(BaseModel):
    """Optimistically locked state transition from the target Android executor."""

    status: QueueStatus
    expected_version: int = Field(ge=1)
    local_file_path: str | None = Field(default=None, max_length=500)
    posted_at: datetime | None = None
    scheduled_at: datetime | None = None
    retry_count: int | None = Field(default=None, ge=0, le=5)
    error_message: str | None = Field(default=None, max_length=1000)


class ProductivityTodayResponse(BaseModel):
    """Daily productivity summary computed strictly in Asia/Jakarta (WIB) timezone."""

    target_device_id: uuid.UUID
    date_wib: date
    posted_today: int
    pending_queue: int
    failed_count: int
    success_rate_percent: float
    affiliate_carts_tagged_today: int


class OfflineMutation(BaseModel):
    """Single offline Room PendingSync mutation replayed upon reconnection."""

    client_mutation_id: uuid.UUID
    mutation_type: Literal["queue_status_update", "queue_reschedule", "log_create"]
    queue_item_id: uuid.UUID | None = None
    expected_version: int | None = Field(default=None, ge=1)
    payload: dict[str, Any]
    occurred_at: datetime


class OfflineSyncBatchRequest(BaseModel):
    """Batch of up to 100 offline mutations from Android Room."""

    mutations: list[OfflineMutation] = Field(min_length=1, max_length=100)


class OfflineMutationResult(BaseModel):
    """Per-mutation outcome returned to Android Room sync engine."""

    client_mutation_id: uuid.UUID
    outcome: Literal["applied", "duplicate_ignored", "version_conflict", "error"]
    new_version: int | None = None
    server_error_code: str | None = None
    message: str | None = None


class OfflineSyncBatchResponse(BaseModel):
    """Response envelope for POST /api/v1/sync/offline-batch."""

    results: list[OfflineMutationResult]
    server_time: datetime


class BatchCreateRequest(BaseModel):
    """Request payload to start a crash-recoverable async batch ingestion job (1..50 lines)."""

    target_device_id: uuid.UUID
    raw_lines: list[str] = Field(min_length=1)
    daily_quota: int = Field(ge=1, le=30)
    window_start: str = Field(pattern=r"^([01]\d|2[0-3]):[0-5]\d(:[0-5]\d)?$")
    window_end: str = Field(pattern=r"^([01]\d|2[0-3]):[0-5]\d(:[0-5]\d)?$")
    min_cooldown_minutes: int = Field(default=45, ge=15, le=720)
    global_keywords: str | None = Field(default=None, max_length=200)


class BatchJobResponse(BaseModel):
    """Summary state of an asynchronous batch ingestion job."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    target_device_id: uuid.UUID
    total_items: int
    processed_items: int
    succeeded_items: int
    failed_items: int
    status: BatchStatus
    daily_quota: int
    window_start: time
    window_end: time
    min_cooldown_minutes: int
    global_keywords: str | None = None
    created_at: datetime
    updated_at: datetime


class BatchJobItemResponse(BaseModel):
    """Per-line status and error detail inside a batch ingestion job."""

    model_config = ConfigDict(from_attributes=True)

    id: uuid.UUID
    batch_id: uuid.UUID
    line_number: int
    raw_line: str
    status: BatchItemStatus
    queue_item_id: uuid.UUID | None = None
    error_message: str | None = None
    created_at: datetime
    updated_at: datetime


class BatchJobDetailResponse(BatchJobResponse):
    """Full batch job progress including per-line items."""

    items: list[BatchJobItemResponse]
