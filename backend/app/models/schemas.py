"""Pydantic v2 schemas for Device Pairing, Settings, and Automation Logs."""

import uuid
from datetime import datetime, time
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

from app.db.models import LogStatus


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
