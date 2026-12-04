"""SQLAlchemy 2.0 async ORM models for ShoFast PostgreSQL 16+ schema."""

import uuid
from datetime import datetime, time
from decimal import Decimal
from enum import StrEnum

from sqlalchemy import (
    BigInteger,
    Boolean,
    CheckConstraint,
    DateTime,
    ForeignKey,
    Identity,
    Index,
    Integer,
    MetaData,
    Numeric,
    Text,
    Time,
    UniqueConstraint,
    func,
    text,
)
from sqlalchemy.dialects import postgresql
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, relationship

NAMING_CONVENTION = {
    "ix": "ix_%(column_0_label)s",
    "uq": "uq_%(table_name)s_%(column_0_name)s",
    "ck": "ck_%(table_name)s_%(constraint_name)s",
    "fk": "fk_%(table_name)s_%(column_0_name)s_%(referred_table_name)s",
    "pk": "pk_%(table_name)s",
}


class Base(DeclarativeBase):
    """Declarative base with deterministic constraint naming."""

    metadata = MetaData(naming_convention=NAMING_CONVENTION, schema="public")


class QueueStatus(StrEnum):
    """Execution lifecycle states for queue_items."""

    SCHEDULED = "scheduled"
    DOWNLOADING = "downloading"
    READY = "ready"
    PROCESSING = "processing"
    COMPLETED = "completed"
    FAILED = "failed"
    CANCELLED = "cancelled"


class BatchStatus(StrEnum):
    """Aggregate states for batch_jobs."""

    PENDING = "pending"
    PROCESSING = "processing"
    COMPLETED = "completed"
    PARTIAL_FAILED = "partial_failed"
    FAILED = "failed"


class BatchItemStatus(StrEnum):
    """Per-line processing states for batch_job_items."""

    PENDING = "pending"
    PROCESSING = "processing"
    SUCCEEDED = "succeeded"
    FAILED = "failed"


class LogStatus(StrEnum):
    """Severity levels for automation_logs."""

    INFO = "info"
    SUCCESS = "success"
    WARNING = "warning"
    ERROR = "error"


def _pg_enum(enum_cls: type[StrEnum], name: str) -> postgresql.ENUM:
    """Bind StrEnum values (snake_case) to PostgreSQL ENUM without auto-DDL side effects."""
    return postgresql.ENUM(
        enum_cls,
        name=name,
        schema="public",
        create_type=False,
        values_callable=lambda cls: [member.value for member in cls],
    )


class Owner(Base):
    """Account owner table enabling future multi-user expansion without bloat."""

    __tablename__ = "owners"

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    display_name: Mapped[str] = mapped_column(
        Text,
        nullable=False,
        default="Owner",
        server_default=text("'Owner'"),
    )
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.now(),
    )

    devices: Mapped[list["Device"]] = relationship(
        back_populates="owner",
        cascade="all, delete-orphan",
    )


class Device(Base):
    """Paired Android executor device (e.g., Samsung A53 / A54)."""

    __tablename__ = "devices"

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    owner_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.owners.id", ondelete="CASCADE"),
        nullable=False,
    )
    device_name: Mapped[str] = mapped_column(Text, nullable=False)
    shopee_account_label: Mapped[str] = mapped_column(
        Text,
        nullable=False,
        default="",
        server_default=text("''"),
    )
    token_hash: Mapped[str] = mapped_column(Text, nullable=False, unique=True)
    is_active: Mapped[bool] = mapped_column(
        Boolean,
        nullable=False,
        default=True,
        server_default=text("TRUE"),
    )
    last_seen_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.now(),
    )

    owner: Mapped["Owner"] = relationship(back_populates="devices")
    settings: Mapped["DeviceSettings | None"] = relationship(
        back_populates="device",
        cascade="all, delete-orphan",
        uselist=False,
    )


class DeviceSettings(Base):
    """Per-device anti-bot scheduling and retry configuration."""

    __tablename__ = "device_settings"
    __table_args__ = (
        CheckConstraint("daily_video_quota BETWEEN 1 AND 30", name="daily_video_quota"),
        CheckConstraint("min_cooldown_minutes BETWEEN 15 AND 720", name="min_cooldown_minutes"),
        CheckConstraint("auto_retry_max BETWEEN 0 AND 5", name="auto_retry_max"),
        CheckConstraint("window_end_time > window_start_time", name="chk_device_settings_window"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    device_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.devices.id", ondelete="CASCADE"),
        nullable=False,
        unique=True,
    )
    window_start_time: Mapped[time] = mapped_column(
        Time,
        nullable=False,
        default=time(9, 0, 0),
        server_default=text("'09:00:00'"),
    )
    window_end_time: Mapped[time] = mapped_column(
        Time,
        nullable=False,
        default=time(17, 0, 0),
        server_default=text("'17:00:00'"),
    )
    daily_video_quota: Mapped[int] = mapped_column(
        Integer,
        nullable=False,
        default=5,
        server_default=text("5"),
    )
    min_cooldown_minutes: Mapped[int] = mapped_column(
        Integer,
        nullable=False,
        default=45,
        server_default=text("45"),
    )
    auto_retry_max: Mapped[int] = mapped_column(
        Integer,
        nullable=False,
        default=2,
        server_default=text("2"),
    )
    cleanup_after_post: Mapped[bool] = mapped_column(
        Boolean,
        nullable=False,
        default=True,
        server_default=text("TRUE"),
    )
    default_ai_style: Mapped[str] = mapped_column(
        Text,
        nullable=False,
        default="racun shopee, singkat, hook kuat, emoji secukupnya",
        server_default=text("'racun shopee, singkat, hook kuat, emoji secukupnya'"),
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True),
        nullable=False,
        server_default=func.now(),
    )

    device: Mapped["Device"] = relationship(back_populates="settings")


class BatchJob(Base):
    """Batch ingestion header scoped to a single target device."""

    __tablename__ = "batch_jobs"
    __table_args__ = (
        CheckConstraint("total_items BETWEEN 0 AND 50", name="total_items"),
        CheckConstraint("daily_quota BETWEEN 1 AND 30", name="daily_quota"),
        CheckConstraint("min_cooldown_minutes BETWEEN 15 AND 720", name="min_cooldown_minutes"),
        CheckConstraint("window_end > window_start", name="chk_batch_jobs_window"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    owner_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.owners.id", ondelete="CASCADE"),
        nullable=False,
    )
    target_device_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.devices.id", ondelete="CASCADE"),
        nullable=False,
    )
    total_items: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    processed_items: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    succeeded_items: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    failed_items: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    status: Mapped[BatchStatus] = mapped_column(
        _pg_enum(BatchStatus, "batch_status"),
        nullable=False,
        default=BatchStatus.PENDING,
        server_default=text("'pending'"),
    )
    daily_quota: Mapped[int] = mapped_column(Integer, nullable=False)
    window_start: Mapped[time] = mapped_column(Time, nullable=False)
    window_end: Mapped[time] = mapped_column(Time, nullable=False)
    min_cooldown_minutes: Mapped[int] = mapped_column(
        Integer, nullable=False, default=45, server_default=text("45")
    )
    global_keywords: Mapped[str | None] = mapped_column(Text, nullable=True)
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )

    items: Mapped[list["BatchJobItem"]] = relationship(
        back_populates="batch",
        cascade="all, delete-orphan",
        order_by="BatchJobItem.line_number",
    )


class QueueItem(Base):
    """Main scheduled/ready/completed video upload queue item."""

    __tablename__ = "queue_items"
    __table_args__ = (
        CheckConstraint("video_duration_sec >= 0", name="video_duration_sec"),
        CheckConstraint("video_size_bytes >= 0", name="video_size_bytes"),
        CheckConstraint("retry_count >= 0", name="retry_count"),
        CheckConstraint("version >= 1", name="version"),
        Index(
            "idx_queue_items_device_status_schedule",
            "target_device_id",
            "status",
            "scheduled_at",
        ),
        Index("idx_queue_items_device_updated", "target_device_id", "updated_at"),
        Index(
            "idx_queue_items_cache_expires",
            "cache_expires_at",
            postgresql_where=text("backend_task_id IS NOT NULL"),
        ),
        Index("idx_queue_items_device_tiktok_id", "target_device_id", "tiktok_video_id"),
        Index("idx_queue_items_scheduled_date", "scheduled_at"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    sequence_number: Mapped[int] = mapped_column(
        BigInteger,
        Identity(always=True),
        unique=True,
        nullable=False,
    )
    owner_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.owners.id", ondelete="CASCADE"),
        nullable=False,
    )
    target_device_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.devices.id", ondelete="CASCADE"),
        nullable=False,
    )
    batch_id: Mapped[uuid.UUID | None] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.batch_jobs.id", ondelete="SET NULL"),
        nullable=True,
    )

    tiktok_url: Mapped[str] = mapped_column(Text, nullable=False)
    tiktok_video_id: Mapped[str | None] = mapped_column(Text, nullable=True)
    tiktok_author: Mapped[str | None] = mapped_column(Text, nullable=True)
    video_title: Mapped[str] = mapped_column(Text, nullable=False)
    video_duration_sec: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    video_size_bytes: Mapped[int] = mapped_column(
        BigInteger, nullable=False, default=0, server_default=text("0")
    )
    thumbnail_task_id: Mapped[str | None] = mapped_column(Text, nullable=True)

    backend_task_id: Mapped[str | None] = mapped_column(Text, nullable=True)
    processed_download_url: Mapped[str | None] = mapped_column(Text, nullable=True)
    local_file_path: Mapped[str | None] = mapped_column(Text, nullable=True)
    file_hash_sha256: Mapped[str | None] = mapped_column(Text, nullable=True)

    caption_text: Mapped[str] = mapped_column(
        Text, nullable=False, default="", server_default=text("''")
    )
    hashtags: Mapped[list[str]] = mapped_column(
        postgresql.ARRAY(Text),
        nullable=False,
        default=list,
        server_default=text("'{}'::text[]"),
    )

    is_immediate: Mapped[bool] = mapped_column(
        Boolean, nullable=False, default=False, server_default=text("FALSE")
    )
    scheduled_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)
    posted_at: Mapped[datetime | None] = mapped_column(DateTime(timezone=True), nullable=True)
    claim_expires_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True
    )
    cache_expires_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True
    )
    status: Mapped[QueueStatus] = mapped_column(
        _pg_enum(QueueStatus, "queue_status"),
        nullable=False,
        default=QueueStatus.SCHEDULED,
        server_default=text("'scheduled'"),
    )
    retry_count: Mapped[int] = mapped_column(
        Integer, nullable=False, default=0, server_default=text("0")
    )
    version: Mapped[int] = mapped_column(
        Integer, nullable=False, default=1, server_default=text("1")
    )
    error_message: Mapped[str | None] = mapped_column(Text, nullable=True)

    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )

    products: Mapped[list["QueueItemProduct"]] = relationship(
        back_populates="queue_item",
        cascade="all, delete-orphan",
        order_by="QueueItemProduct.sort_order",
    )


class BatchJobItem(Base):
    """Per-line crash-recoverable ingestion tracking inside a BatchJob."""

    __tablename__ = "batch_job_items"
    __table_args__ = (
        CheckConstraint("line_number >= 1", name="line_number"),
        UniqueConstraint("batch_id", "line_number", name="uq_batch_job_items_line"),
        Index("idx_batch_job_items_batch_status", "batch_id", "status", "line_number"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    batch_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.batch_jobs.id", ondelete="CASCADE"),
        nullable=False,
    )
    line_number: Mapped[int] = mapped_column(Integer, nullable=False)
    raw_line: Mapped[str] = mapped_column(Text, nullable=False)
    status: Mapped[BatchItemStatus] = mapped_column(
        _pg_enum(BatchItemStatus, "batch_item_status"),
        nullable=False,
        default=BatchItemStatus.PENDING,
        server_default=text("'pending'"),
    )
    queue_item_id: Mapped[uuid.UUID | None] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.queue_items.id", ondelete="SET NULL"),
        nullable=True,
    )
    error_message: Mapped[str | None] = mapped_column(Text, nullable=True)
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
    updated_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )

    batch: Mapped["BatchJob"] = relationship(back_populates="items")


class QueueItemProduct(Base):
    """Shopee affiliate product tagged onto a QueueItem (strictly 1..6)."""

    __tablename__ = "queue_item_products"
    __table_args__ = (
        CheckConstraint("sort_order BETWEEN 1 AND 6", name="sort_order"),
        UniqueConstraint("queue_item_id", "sort_order", name="uq_queue_item_products_order"),
        Index("idx_queue_item_products_parent", "queue_item_id", "sort_order"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    queue_item_id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.queue_items.id", ondelete="CASCADE"),
        nullable=False,
    )
    shopee_url: Mapped[str] = mapped_column(Text, nullable=False)
    resolved_url: Mapped[str | None] = mapped_column(Text, nullable=True)
    shop_id: Mapped[str | None] = mapped_column(Text, nullable=True)
    item_id: Mapped[str | None] = mapped_column(Text, nullable=True)
    product_name: Mapped[str] = mapped_column(Text, nullable=False)
    price: Mapped[int | None] = mapped_column(
        BigInteger, nullable=True, default=0, server_default=text("0")
    )
    original_price: Mapped[int | None] = mapped_column(
        BigInteger, nullable=True, default=0, server_default=text("0")
    )
    commission_rate: Mapped[Decimal | None] = mapped_column(
        Numeric(5, 2), nullable=True, default=Decimal("0.00"), server_default=text("0.00")
    )
    thumbnail_url: Mapped[str | None] = mapped_column(Text, nullable=True)
    sort_order: Mapped[int] = mapped_column(
        Integer, nullable=False, default=1, server_default=text("1")
    )
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )

    queue_item: Mapped["QueueItem"] = relationship(back_populates="products")


class AutomationLog(Base):
    """Idempotent execution & activity log entries with PII-redacted node dumps."""

    __tablename__ = "automation_logs"
    __table_args__ = (
        CheckConstraint(
            "debug_node_dump IS NULL OR char_length(debug_node_dump) <= 4096",
            name="debug_node_dump_max_len",
        ),
        Index("idx_automation_logs_device_unread", "device_id", "is_read", "created_at"),
    )

    id: Mapped[uuid.UUID] = mapped_column(
        postgresql.UUID(as_uuid=True),
        primary_key=True,
        server_default=text("gen_random_uuid()"),
    )
    client_event_id: Mapped[uuid.UUID | None] = mapped_column(
        postgresql.UUID(as_uuid=True),
        nullable=True,
        unique=True,
    )
    device_id: Mapped[uuid.UUID | None] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.devices.id", ondelete="CASCADE"),
        nullable=True,
    )
    queue_item_id: Mapped[uuid.UUID | None] = mapped_column(
        postgresql.UUID(as_uuid=True),
        ForeignKey("public.queue_items.id", ondelete="CASCADE"),
        nullable=True,
    )
    step_name: Mapped[str] = mapped_column(Text, nullable=False)
    status: Mapped[LogStatus] = mapped_column(
        _pg_enum(LogStatus, "log_status"),
        nullable=False,
        default=LogStatus.INFO,
        server_default=text("'info'"),
    )
    message: Mapped[str] = mapped_column(Text, nullable=False)
    debug_node_dump: Mapped[str | None] = mapped_column(Text, nullable=True)
    is_read: Mapped[bool] = mapped_column(
        Boolean, nullable=False, default=False, server_default=text("FALSE")
    )
    acknowledged_at: Mapped[datetime | None] = mapped_column(
        DateTime(timezone=True), nullable=True
    )
    created_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), nullable=False, server_default=func.now()
    )
