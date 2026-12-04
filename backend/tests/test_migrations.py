"""Tests for SQLAlchemy 2.0 ORM models, Alembic SQL generation, and live PG constraints."""

import io
import os
import uuid
from contextlib import redirect_stdout
from datetime import UTC, datetime
from pathlib import Path

import pytest
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError

from alembic import command
from app.config import get_settings
from app.db.models import (
    AutomationLog,
    Base,
    BatchItemStatus,
    BatchStatus,
    Device,
    DeviceSettings,
    LogStatus,
    Owner,
    QueueItem,
    QueueItemProduct,
    QueueStatus,
)
from app.db.session import check_database_ready, dispose_engine, get_session_factory


def test_orm_metadata_contains_all_8_tables_and_hardened_columns() -> None:
    expected_tables = {
        "public.owners",
        "public.devices",
        "public.device_settings",
        "public.batch_jobs",
        "public.batch_job_items",
        "public.queue_items",
        "public.queue_item_products",
        "public.automation_logs",
    }
    assert set(Base.metadata.tables.keys()) == expected_tables

    q_cols = set(Base.metadata.tables["public.queue_items"].columns.keys())
    assert {
        "sequence_number",
        "target_device_id",
        "version",
        "claim_expires_at",
        "cache_expires_at",
    }.issubset(q_cols)

    l_cols = set(Base.metadata.tables["public.automation_logs"].columns.keys())
    assert {"client_event_id", "is_read", "acknowledged_at", "debug_node_dump"}.issubset(l_cols)

    d_cols = set(Base.metadata.tables["public.devices"].columns.keys())
    assert "token_hash" in d_cols

    product_constraints = {
        c.name for c in Base.metadata.tables["public.queue_item_products"].constraints
    }
    assert "uq_queue_item_products_order" in product_constraints

    batch_item_constraints = {
        c.name for c in Base.metadata.tables["public.batch_job_items"].constraints
    }
    assert "uq_batch_job_items_line" in batch_item_constraints


def test_orm_enums_match_openapi_contract() -> None:
    assert [e.value for e in QueueStatus] == [
        "scheduled",
        "downloading",
        "ready",
        "processing",
        "completed",
        "failed",
        "cancelled",
    ]
    assert [e.value for e in BatchStatus] == [
        "pending",
        "processing",
        "completed",
        "partial_failed",
        "failed",
    ]
    assert [e.value for e in BatchItemStatus] == [
        "pending",
        "processing",
        "succeeded",
        "failed",
    ]
    assert [e.value for e in LogStatus] == ["info", "success", "warning", "error"]


def test_alembic_offline_upgrade_and_downgrade_sql() -> None:
    backend_dir = Path(__file__).resolve().parents[1]

    up_buf = io.StringIO()
    up_cfg = Config(str(backend_dir / "alembic.ini"))
    up_cfg.set_main_option("script_location", str(backend_dir / "alembic"))
    with redirect_stdout(up_buf):
        command.upgrade(up_cfg, "head", sql=True)
    upgrade_sql = up_buf.getvalue()

    for tbl in (
        "owners",
        "devices",
        "device_settings",
        "batch_jobs",
        "queue_items",
        "batch_job_items",
        "queue_item_products",
        "automation_logs",
    ):
        assert f"CREATE TABLE public.{tbl}" in upgrade_sql

    for enum_name in ("queue_status", "batch_status", "batch_item_status", "log_status"):
        assert f"CREATE TYPE public.{enum_name}" in upgrade_sql

    assert "v_posting_productivity_today" in upgrade_sql
    assert "security_invoker = true" in upgrade_sql
    assert "AT TIME ZONE 'Asia/Jakarta'" in upgrade_sql
    assert "bump_queue_item_version" in upgrade_sql
    assert "uq_queue_item_products_order" in upgrade_sql
    assert "user_id IS NULL" not in upgrade_sql
    assert "supabase_realtime" not in upgrade_sql

    down_buf = io.StringIO()
    down_cfg = Config(str(backend_dir / "alembic.ini"))
    down_cfg.set_main_option("script_location", str(backend_dir / "alembic"))
    with redirect_stdout(down_buf):
        command.downgrade(down_cfg, "0001_initial_schema:base", sql=True)
    downgrade_sql = down_buf.getvalue()

    for tbl in (
        "automation_logs",
        "queue_item_products",
        "batch_job_items",
        "queue_items",
        "batch_jobs",
        "device_settings",
        "devices",
        "owners",
    ):
        assert f"DROP TABLE public.{tbl}" in downgrade_sql

    for enum_name in ("log_status", "batch_item_status", "batch_status", "queue_status"):
        assert f"DROP TYPE IF EXISTS public.{enum_name}" in downgrade_sql


async def test_live_postgres_constraints_triggers_and_view() -> None:
    get_settings.cache_clear()
    await dispose_engine()
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")
    session_factory = get_session_factory()
    owner_id: uuid.UUID | None = None

    try:
        async with session_factory() as session:
            owner = Owner(display_name="CI Owner")
            session.add(owner)
            await session.flush()
            owner_id = owner.id

            device = Device(
                owner_id=owner.id,
                device_name="Samsung A53",
                shopee_account_label="CI Account",
                token_hash=uuid.uuid4().hex * 2,
            )
            session.add(device)
            await session.flush()

            settings = DeviceSettings(device_id=device.id)
            session.add(settings)

            now = datetime.now(UTC)
            q_item = QueueItem(
                owner_id=owner.id,
                target_device_id=device.id,
                tiktok_url="https://vt.tiktok.com/test123/",
                video_title="Test Video",
                scheduled_at=now,
                posted_at=now,
                status=QueueStatus.COMPLETED,
            )
            session.add(q_item)
            await session.flush()

            assert q_item.version == 1
            assert q_item.sequence_number >= 1

            p1 = QueueItemProduct(
                queue_item_id=q_item.id,
                shopee_url="https://s.shopee.co.id/abc123",
                product_name="Produk Uji 1",
                sort_order=1,
            )
            session.add(p1)
            await session.commit()

            # Trigger test: updating QueueItem bumps version 1 -> 2
            q_item.caption_text = "Updated caption"
            await session.commit()
            await session.refresh(q_item)
            assert q_item.version == 2

            # Constraint test 1: duplicate sort_order rejected
            with pytest.raises(IntegrityError):
                async with session.begin_nested():
                    session.add(
                        QueueItemProduct(
                            queue_item_id=q_item.id,
                            shopee_url="https://s.shopee.co.id/dup",
                            product_name="Duplicate Order",
                            sort_order=1,
                        )
                    )
                    await session.flush()

            # Constraint test 2: sort_order > 6 rejected
            with pytest.raises(IntegrityError):
                async with session.begin_nested():
                    session.add(
                        QueueItemProduct(
                            queue_item_id=q_item.id,
                            shopee_url="https://s.shopee.co.id/seven",
                            product_name="Seventh Product",
                            sort_order=7,
                        )
                    )
                    await session.flush()

            # Constraint test 3: debug_node_dump > 4096 chars rejected
            with pytest.raises(IntegrityError):
                async with session.begin_nested():
                    session.add(
                        AutomationLog(
                            client_event_id=uuid.uuid4(),
                            device_id=device.id,
                            queue_item_id=q_item.id,
                            step_name="TEST",
                            status=LogStatus.ERROR,
                            message="Too long dump",
                            debug_node_dump="x" * 4097,
                        )
                    )
                    await session.flush()

            # View query test
            view_rows = (
                await session.execute(
                    text(
                        "SELECT posted_today, affiliate_carts_tagged_today "
                        "FROM public.v_posting_productivity_today "
                        "WHERE target_device_id = :did"
                    ),
                    {"did": device.id},
                )
            ).all()
            assert len(view_rows) == 1
            assert view_rows[0][0] == 1
            assert view_rows[0][1] == 1
    finally:
        if owner_id is not None:
            async with session_factory() as cleanup_session:
                await cleanup_session.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": owner_id},
                )
                await cleanup_session.commit()
        await dispose_engine()
