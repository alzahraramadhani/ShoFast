"""Initial ShoFast PostgreSQL 16+ schema (8 tables, triggers, indexes, WIB view).

Revision ID: 0001_initial_schema
Revises:
Create Date: 2026-12-04 20:20:00
"""

from collections.abc import Sequence

import sqlalchemy as sa
from sqlalchemy.dialects import postgresql

from alembic import op

revision: str = "0001_initial_schema"
down_revision: str | Sequence[str] | None = None
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.execute('CREATE EXTENSION IF NOT EXISTS "pgcrypto"')

    op.execute(
        """
        DO $$ BEGIN
            CREATE TYPE public.queue_status AS ENUM (
                'scheduled',
                'downloading',
                'ready',
                'processing',
                'completed',
                'failed',
                'cancelled'
            );
        EXCEPTION
            WHEN duplicate_object THEN null;
        END $$
        """
    )
    op.execute(
        """
        DO $$ BEGIN
            CREATE TYPE public.batch_status AS ENUM (
                'pending',
                'processing',
                'completed',
                'partial_failed',
                'failed'
            );
        EXCEPTION
            WHEN duplicate_object THEN null;
        END $$
        """
    )
    op.execute(
        """
        DO $$ BEGIN
            CREATE TYPE public.batch_item_status AS ENUM (
                'pending',
                'processing',
                'succeeded',
                'failed'
            );
        EXCEPTION
            WHEN duplicate_object THEN null;
        END $$
        """
    )
    op.execute(
        """
        DO $$ BEGIN
            CREATE TYPE public.log_status AS ENUM (
                'info',
                'success',
                'warning',
                'error'
            );
        EXCEPTION
            WHEN duplicate_object THEN null;
        END $$
        """
    )

    queue_status_enum = postgresql.ENUM(
        "scheduled",
        "downloading",
        "ready",
        "processing",
        "completed",
        "failed",
        "cancelled",
        name="queue_status",
        schema="public",
        create_type=False,
    )
    batch_status_enum = postgresql.ENUM(
        "pending",
        "processing",
        "completed",
        "partial_failed",
        "failed",
        name="batch_status",
        schema="public",
        create_type=False,
    )
    batch_item_status_enum = postgresql.ENUM(
        "pending",
        "processing",
        "succeeded",
        "failed",
        name="batch_item_status",
        schema="public",
        create_type=False,
    )
    log_status_enum = postgresql.ENUM(
        "info",
        "success",
        "warning",
        "error",
        name="log_status",
        schema="public",
        create_type=False,
    )

    op.create_table(
        "owners",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column("display_name", sa.Text(), nullable=False, server_default=sa.text("'Owner'")),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        schema="public",
    )

    op.create_table(
        "devices",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "owner_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.owners.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("device_name", sa.Text(), nullable=False),
        sa.Column(
            "shopee_account_label", sa.Text(), nullable=False, server_default=sa.text("''")
        ),
        sa.Column("token_hash", sa.Text(), nullable=False, unique=True),
        sa.Column("is_active", sa.Boolean(), nullable=False, server_default=sa.text("TRUE")),
        sa.Column("last_seen_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        schema="public",
    )

    op.create_table(
        "device_settings",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "device_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.devices.id", ondelete="CASCADE"),
            nullable=False,
            unique=True,
        ),
        sa.Column(
            "window_start_time",
            sa.Time(),
            nullable=False,
            server_default=sa.text("'09:00:00'"),
        ),
        sa.Column(
            "window_end_time",
            sa.Time(),
            nullable=False,
            server_default=sa.text("'17:00:00'"),
        ),
        sa.Column(
            "daily_video_quota",
            sa.Integer(),
            nullable=False,
            server_default=sa.text("5"),
        ),
        sa.Column(
            "min_cooldown_minutes",
            sa.Integer(),
            nullable=False,
            server_default=sa.text("45"),
        ),
        sa.Column(
            "auto_retry_max",
            sa.Integer(),
            nullable=False,
            server_default=sa.text("2"),
        ),
        sa.Column(
            "cleanup_after_post",
            sa.Boolean(),
            nullable=False,
            server_default=sa.text("TRUE"),
        ),
        sa.Column(
            "default_ai_style",
            sa.Text(),
            nullable=False,
            server_default=sa.text("'racun shopee, singkat, hook kuat, emoji secukupnya'"),
        ),
        sa.Column(
            "updated_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint("daily_video_quota BETWEEN 1 AND 30", name="daily_video_quota"),
        sa.CheckConstraint("min_cooldown_minutes BETWEEN 15 AND 720", name="min_cooldown_minutes"),
        sa.CheckConstraint("auto_retry_max BETWEEN 0 AND 5", name="auto_retry_max"),
        sa.CheckConstraint(
            "window_end_time > window_start_time", name="chk_device_settings_window"
        ),
        schema="public",
    )

    op.create_table(
        "batch_jobs",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "owner_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.owners.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column(
            "target_device_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.devices.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("total_items", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column("processed_items", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column("succeeded_items", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column("failed_items", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column(
            "status",
            batch_status_enum,
            nullable=False,
            server_default=sa.text("'pending'"),
        ),
        sa.Column("daily_quota", sa.Integer(), nullable=False),
        sa.Column("window_start", sa.Time(), nullable=False),
        sa.Column("window_end", sa.Time(), nullable=False),
        sa.Column(
            "min_cooldown_minutes", sa.Integer(), nullable=False, server_default=sa.text("45")
        ),
        sa.Column("global_keywords", sa.Text(), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.Column(
            "updated_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint("total_items BETWEEN 0 AND 50", name="total_items"),
        sa.CheckConstraint("daily_quota BETWEEN 1 AND 30", name="daily_quota"),
        sa.CheckConstraint("min_cooldown_minutes BETWEEN 15 AND 720", name="min_cooldown_minutes"),
        sa.CheckConstraint("window_end > window_start", name="chk_batch_jobs_window"),
        schema="public",
    )

    op.create_table(
        "queue_items",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "sequence_number",
            sa.BigInteger(),
            sa.Identity(always=True),
            nullable=False,
            unique=True,
        ),
        sa.Column(
            "owner_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.owners.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column(
            "target_device_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.devices.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column(
            "batch_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.batch_jobs.id", ondelete="SET NULL"),
            nullable=True,
        ),
        sa.Column("tiktok_url", sa.Text(), nullable=False),
        sa.Column("tiktok_video_id", sa.Text(), nullable=True),
        sa.Column("tiktok_author", sa.Text(), nullable=True),
        sa.Column("video_title", sa.Text(), nullable=False),
        sa.Column(
            "video_duration_sec", sa.Integer(), nullable=False, server_default=sa.text("0")
        ),
        sa.Column(
            "video_size_bytes", sa.BigInteger(), nullable=False, server_default=sa.text("0")
        ),
        sa.Column("thumbnail_task_id", sa.Text(), nullable=True),
        sa.Column("backend_task_id", sa.Text(), nullable=True),
        sa.Column("processed_download_url", sa.Text(), nullable=True),
        sa.Column("local_file_path", sa.Text(), nullable=True),
        sa.Column("file_hash_sha256", sa.Text(), nullable=True),
        sa.Column("caption_text", sa.Text(), nullable=False, server_default=sa.text("''")),
        sa.Column(
            "hashtags",
            postgresql.ARRAY(sa.Text()),
            nullable=False,
            server_default=sa.text("'{}'::text[]"),
        ),
        sa.Column("is_immediate", sa.Boolean(), nullable=False, server_default=sa.text("FALSE")),
        sa.Column("scheduled_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("posted_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column("claim_expires_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column("cache_expires_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column(
            "status",
            queue_status_enum,
            nullable=False,
            server_default=sa.text("'scheduled'"),
        ),
        sa.Column("retry_count", sa.Integer(), nullable=False, server_default=sa.text("0")),
        sa.Column("version", sa.Integer(), nullable=False, server_default=sa.text("1")),
        sa.Column("error_message", sa.Text(), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.Column(
            "updated_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint("video_duration_sec >= 0", name="video_duration_sec"),
        sa.CheckConstraint("video_size_bytes >= 0", name="video_size_bytes"),
        sa.CheckConstraint("retry_count >= 0", name="retry_count"),
        sa.CheckConstraint("version >= 1", name="version"),
        schema="public",
    )

    op.create_table(
        "batch_job_items",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "batch_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.batch_jobs.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("line_number", sa.Integer(), nullable=False),
        sa.Column("raw_line", sa.Text(), nullable=False),
        sa.Column(
            "status",
            batch_item_status_enum,
            nullable=False,
            server_default=sa.text("'pending'"),
        ),
        sa.Column(
            "queue_item_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.queue_items.id", ondelete="SET NULL"),
            nullable=True,
        ),
        sa.Column("error_message", sa.Text(), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.Column(
            "updated_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint("line_number >= 1", name="line_number"),
        sa.UniqueConstraint("batch_id", "line_number", name="uq_batch_job_items_line"),
        schema="public",
    )

    op.create_table(
        "queue_item_products",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column(
            "queue_item_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.queue_items.id", ondelete="CASCADE"),
            nullable=False,
        ),
        sa.Column("shopee_url", sa.Text(), nullable=False),
        sa.Column("resolved_url", sa.Text(), nullable=True),
        sa.Column("shop_id", sa.Text(), nullable=True),
        sa.Column("item_id", sa.Text(), nullable=True),
        sa.Column("product_name", sa.Text(), nullable=False),
        sa.Column("price", sa.BigInteger(), nullable=True, server_default=sa.text("0")),
        sa.Column("original_price", sa.BigInteger(), nullable=True, server_default=sa.text("0")),
        sa.Column(
            "commission_rate",
            sa.Numeric(5, 2),
            nullable=True,
            server_default=sa.text("0.00"),
        ),
        sa.Column("thumbnail_url", sa.Text(), nullable=True),
        sa.Column("sort_order", sa.Integer(), nullable=False, server_default=sa.text("1")),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint("sort_order BETWEEN 1 AND 6", name="sort_order"),
        sa.UniqueConstraint("queue_item_id", "sort_order", name="uq_queue_item_products_order"),
        schema="public",
    )

    op.create_table(
        "automation_logs",
        sa.Column(
            "id",
            postgresql.UUID(as_uuid=True),
            primary_key=True,
            server_default=sa.text("gen_random_uuid()"),
        ),
        sa.Column("client_event_id", postgresql.UUID(as_uuid=True), nullable=True, unique=True),
        sa.Column(
            "device_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.devices.id", ondelete="CASCADE"),
            nullable=True,
        ),
        sa.Column(
            "queue_item_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("public.queue_items.id", ondelete="CASCADE"),
            nullable=True,
        ),
        sa.Column("step_name", sa.Text(), nullable=False),
        sa.Column(
            "status",
            log_status_enum,
            nullable=False,
            server_default=sa.text("'info'"),
        ),
        sa.Column("message", sa.Text(), nullable=False),
        sa.Column("debug_node_dump", sa.Text(), nullable=True),
        sa.Column("is_read", sa.Boolean(), nullable=False, server_default=sa.text("FALSE")),
        sa.Column("acknowledged_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column(
            "created_at",
            sa.DateTime(timezone=True),
            nullable=False,
            server_default=sa.text("NOW()"),
        ),
        sa.CheckConstraint(
            "debug_node_dump IS NULL OR char_length(debug_node_dump) <= 4096",
            name="debug_node_dump_max_len",
        ),
        schema="public",
    )

    op.create_index(
        "idx_queue_items_device_status_schedule",
        "queue_items",
        ["target_device_id", "status", "scheduled_at"],
        schema="public",
    )
    op.create_index(
        "idx_queue_items_device_updated",
        "queue_items",
        ["target_device_id", sa.text("updated_at DESC")],
        schema="public",
    )
    op.create_index(
        "idx_queue_items_cache_expires",
        "queue_items",
        ["cache_expires_at"],
        schema="public",
        postgresql_where=sa.text("backend_task_id IS NOT NULL"),
    )
    op.create_index(
        "idx_queue_items_device_tiktok_id",
        "queue_items",
        ["target_device_id", "tiktok_video_id"],
        schema="public",
    )
    op.create_index(
        "idx_queue_items_scheduled_date",
        "queue_items",
        ["scheduled_at"],
        schema="public",
    )
    op.create_index(
        "idx_queue_item_products_parent",
        "queue_item_products",
        ["queue_item_id", "sort_order"],
        schema="public",
    )
    op.create_index(
        "idx_automation_logs_device_unread",
        "automation_logs",
        ["device_id", "is_read", sa.text("created_at DESC")],
        schema="public",
    )
    op.create_index(
        "idx_batch_job_items_batch_status",
        "batch_job_items",
        ["batch_id", "status", "line_number"],
        schema="public",
    )

    op.execute(
        """
        CREATE OR REPLACE FUNCTION public.set_updated_at()
        RETURNS TRIGGER AS $$
        BEGIN
            NEW.updated_at = NOW();
            RETURN NEW;
        END;
        $$ LANGUAGE plpgsql
        """
    )
    op.execute(
        """
        CREATE OR REPLACE FUNCTION public.bump_queue_item_version()
        RETURNS TRIGGER AS $$
        BEGIN
            NEW.version = OLD.version + 1;
            RETURN NEW;
        END;
        $$ LANGUAGE plpgsql
        """
    )

    op.execute(
        """
        CREATE TRIGGER trg_queue_items_updated_at
            BEFORE UPDATE ON public.queue_items
            FOR EACH ROW EXECUTE FUNCTION public.set_updated_at()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_queue_items_bump_version
            BEFORE UPDATE ON public.queue_items
            FOR EACH ROW EXECUTE FUNCTION public.bump_queue_item_version()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_device_settings_updated_at
            BEFORE UPDATE ON public.device_settings
            FOR EACH ROW EXECUTE FUNCTION public.set_updated_at()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_batch_jobs_updated_at
            BEFORE UPDATE ON public.batch_jobs
            FOR EACH ROW EXECUTE FUNCTION public.set_updated_at()
        """
    )
    op.execute(
        """
        CREATE TRIGGER trg_batch_job_items_updated_at
            BEFORE UPDATE ON public.batch_job_items
            FOR EACH ROW EXECUTE FUNCTION public.set_updated_at()
        """
    )

    op.execute(
        """
        CREATE OR REPLACE VIEW public.v_posting_productivity_today
        WITH (security_invoker = true) AS
        SELECT
            q.target_device_id,
            COUNT(*) FILTER (
                WHERE q.status = 'completed'
                  AND (q.posted_at AT TIME ZONE 'Asia/Jakarta')::date
                      = (NOW() AT TIME ZONE 'Asia/Jakarta')::date
            ) AS posted_today,
            COUNT(*) FILTER (
                WHERE q.status IN ('scheduled', 'downloading', 'ready')
            ) AS pending_queue,
            COUNT(*) FILTER (WHERE q.status = 'failed') AS failed_count,
            COALESCE(
                ROUND(
                    (COUNT(*) FILTER (WHERE q.status = 'completed')::NUMERIC /
                    NULLIF(COUNT(*) FILTER (WHERE q.status IN ('completed', 'failed')), 0)) * 100,
                    1
                ),
                100.0
            ) AS success_rate_percent,
            (
                SELECT COUNT(*)
                FROM public.queue_item_products p
                JOIN public.queue_items q2 ON q2.id = p.queue_item_id
                WHERE q2.target_device_id = q.target_device_id
                  AND q2.status = 'completed'
                  AND (q2.posted_at AT TIME ZONE 'Asia/Jakarta')::date
                      = (NOW() AT TIME ZONE 'Asia/Jakarta')::date
            ) AS affiliate_carts_tagged_today
        FROM public.queue_items q
        GROUP BY q.target_device_id
        """
    )


def downgrade() -> None:
    op.execute("DROP VIEW IF EXISTS public.v_posting_productivity_today")

    op.execute("DROP TRIGGER IF EXISTS trg_batch_job_items_updated_at ON public.batch_job_items")
    op.execute("DROP TRIGGER IF EXISTS trg_batch_jobs_updated_at ON public.batch_jobs")
    op.execute("DROP TRIGGER IF EXISTS trg_device_settings_updated_at ON public.device_settings")
    op.execute("DROP TRIGGER IF EXISTS trg_queue_items_bump_version ON public.queue_items")
    op.execute("DROP TRIGGER IF EXISTS trg_queue_items_updated_at ON public.queue_items")

    op.execute("DROP FUNCTION IF EXISTS public.bump_queue_item_version()")
    op.execute("DROP FUNCTION IF EXISTS public.set_updated_at()")

    op.drop_table("automation_logs", schema="public")
    op.drop_table("queue_item_products", schema="public")
    op.drop_table("batch_job_items", schema="public")
    op.drop_table("queue_items", schema="public")
    op.drop_table("batch_jobs", schema="public")
    op.drop_table("device_settings", schema="public")
    op.drop_table("devices", schema="public")
    op.drop_table("owners", schema="public")

    op.execute("DROP TYPE IF EXISTS public.log_status")
    op.execute("DROP TYPE IF EXISTS public.batch_item_status")
    op.execute("DROP TYPE IF EXISTS public.batch_status")
    op.execute("DROP TYPE IF EXISTS public.queue_status")
