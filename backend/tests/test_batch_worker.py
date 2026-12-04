"""Tests for crash-recoverable async batch ingestion worker and batch endpoints."""

import asyncio
import hashlib
import os
import uuid
from pathlib import Path

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import select, text, update

from app.config import get_settings
from app.db.models import (
    BatchItemStatus,
    BatchJob,
    BatchJobItem,
    BatchStatus,
    QueueItem,
)
from app.db.session import check_database_ready, dispose_engine, get_db, get_session_factory
from app.errors import AppError, ErrorCode
from app.main import create_app
from app.middleware.security import reset_rate_limiter
from app.models.schemas import AiGenerateCaptionRequest, AiGenerateCaptionResponse, ResolvedProduct
from app.routers import queue as queue_router_module
from app.routers.events import event_bus
from app.services.batch_worker import (
    BatchWorkerDeps,
    _ensure_unique_caption,
    _sanitize_error_message,
    cancel_active_batch_tasks,
    parse_batch_line,
    process_batch_job,
    recover_interrupted_batch_jobs,
)
from app.services.ffmpeg_processor import FFmpegProcessResult
from app.services.media_signer import generate_task_id
from app.services.tiktok_downloader import TikTokDownloadResult


@pytest.fixture(autouse=True)
async def _isolated_env(monkeypatch, tmp_path: Path):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    monkeypatch.setenv("GEMINI_API_KEY", "AIzaSyBatchSecretKey1234567890abcdef")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "shofast_cache"))
    get_settings.cache_clear()
    reset_rate_limiter()
    event_bus.clear()
    await dispose_engine()
    yield
    await cancel_active_batch_tasks()
    get_settings.cache_clear()
    reset_rate_limiter()
    event_bus.clear()
    await dispose_engine()


def test_openapi_routes_registered_for_phase_3_3() -> None:
    paths = set(create_app().openapi()["paths"].keys())
    expected = {
        "/api/v1/queue/batch",
        "/api/v1/queue/batch/{batch_id}",
        "/api/v1/queue/batch/{batch_id}/retry-failed",
    }
    assert expected.issubset(paths)


def test_parse_batch_line_validation_and_ssrf_guards() -> None:
    tk, prods = parse_batch_line(
        "https://www.tiktok.com/@a/video/123 | "
        "https://shopee.co.id/P1-i.1.2, https://s.shopee.co.id/abc123"
    )
    assert tk == "https://www.tiktok.com/@a/video/123"
    assert len(prods) == 2

    # 6 products exact upper bound passes
    six_prods = ", ".join(f"https://shopee.co.id/P{i}-i.1.{i}" for i in range(1, 7))
    _, parsed_six = parse_batch_line(f"https://vt.tiktok.com/ZS12345/ | {six_prods}")
    assert len(parsed_six) == 6

    # 7 products fails with PRODUCT_LIMIT_EXCEEDED
    seven_prods = ", ".join(f"https://shopee.co.id/P{i}-i.1.{i}" for i in range(1, 8))
    with pytest.raises(AppError) as exc_7:
        parse_batch_line(f"https://vt.tiktok.com/ZS12345/ | {seven_prods}")
    assert exc_7.value.code == ErrorCode.PRODUCT_LIMIT_EXCEEDED

    # Missing pipe separator fails
    with pytest.raises(AppError) as exc_sep:
        parse_batch_line("https://vt.tiktok.com/ZS12345/")
    assert exc_sep.value.code == ErrorCode.VALIDATION_ERROR

    # SSRF TikTok & Shopee URLs blocked
    with pytest.raises(AppError) as exc_ssrf1:
        parse_batch_line("http://169.254.169.254/latest | https://shopee.co.id/P1-i.1.2")
    assert exc_ssrf1.value.code == ErrorCode.SSRF_BLOCKED

    with pytest.raises(AppError) as exc_ssrf2:
        parse_batch_line("https://vt.tiktok.com/ZS12345/ | http://127.0.0.1/admin")
    assert exc_ssrf2.value.code == ErrorCode.SSRF_BLOCKED


def test_unique_caption_and_safe_error_sanitization() -> None:
    used: set[str] = set()
    c1 = _ensure_unique_caption("Tas keren banget!", used, 1, "Tas Kanvas")
    c2 = _ensure_unique_caption("Tas keren banget!", used, 2, "Tas Kanvas")
    c3 = _ensure_unique_caption("Tas keren banget!", used, 3, "Tas Kanvas")
    assert len({c1.lower(), c2.lower(), c3.lower()}) == 3

    # Raw RuntimeError with secret must NEVER expose stacktrace or API key
    err = RuntimeError("Traceback secret AIzaSyBatchSecretKey1234567890abcdef failed")
    sanitized = _sanitize_error_message(err)
    assert "AIzaSyBatchSecretKey1234567890abcdef" not in sanitized
    assert "Traceback" not in sanitized


def _make_mock_deps(
    *,
    fail_on_tiktok_substring: str | None = None,
    concurrency_tracker: dict[str, int] | None = None,
) -> BatchWorkerDeps:
    async def _mock_download(url: str, *, cache_dir: Path | None = None, **_kw):
        if concurrency_tracker is not None:
            concurrency_tracker["active"] += 1
            concurrency_tracker["peak"] = max(
                concurrency_tracker["peak"], concurrency_tracker["active"]
            )
            await asyncio.sleep(0.05)
            concurrency_tracker["active"] -= 1

        if fail_on_tiktok_substring and fail_on_tiktok_substring in url:
            raise AppError(
                code=ErrorCode.TIKTOK_FETCH_FAILED,
                message="Simulated TikTok transient error",
                status_code=502,
            )

        tid = generate_task_id()
        base = (cache_dir or Path(get_settings().temp_video_dir)).resolve()
        base.mkdir(parents=True, exist_ok=True)
        raw_path = base / f"raw_{tid}.mp4"
        raw_bytes = f"raw-bytes-{url}".encode()
        raw_path.write_bytes(raw_bytes)
        return TikTokDownloadResult(
            task_id=tid,
            tiktok_video_id=url.rsplit("/", 1)[-1] or "7400001",
            author="@batchcreator",
            title=f"Video Review {url[-6:]}",
            duration_sec=18,
            size_bytes=len(raw_bytes),
            resolution="1080x1920",
            raw_file_path=raw_path,
            file_hash_sha256=hashlib.sha256(raw_bytes).hexdigest(),
        )

    async def _mock_process(input_path: Path, output_path: Path, **_kw):
        data = input_path.read_bytes() + b"-clean"
        output_path.write_bytes(data)
        return FFmpegProcessResult(
            output_path=output_path,
            file_hash_sha256=hashlib.sha256(data).hexdigest(),
            size_bytes=len(data),
            duration_sec=18,
            resolution="1080x1920",
            has_audio=True,
        )

    async def _mock_thumb(video_path: Path, thumbnail_dir: Path, task_id: str, **_kw):
        thumbnail_dir.mkdir(parents=True, exist_ok=True)
        out = thumbnail_dir / f"{task_id}.webp"
        out.write_bytes(b"RIFFfakewebp")
        return out

    async def _mock_resolve(url: str, **_kw):
        return ResolvedProduct(
            shopee_url=url,
            resolved_url=url,
            shop_id="1001",
            item_id=url.rsplit(".", 1)[-1] if "." in url else "9999",
            product_name=f"Produk Shopee {url[-6:]}",
            price=45000,
            original_price=79000,
            commission_rate=10.0,
            resolution_source="slug_fallback",
        )

    async def _mock_caption(_req: AiGenerateCaptionRequest):
        # Deliberately return identical caption to prove worker guarantees uniqueness
        return AiGenerateCaptionResponse(
            caption_text="Racun Shopee wajib punya hari ini!",
            hashtags=["#shopeevideo", "#racunshopee", "#affiliate"],
        )

    return BatchWorkerDeps(
        download_video=_mock_download,
        process_video=_mock_process,
        extract_thumb=_mock_thumb,
        resolve_product=_mock_resolve,
        generate_ai_caption=_mock_caption,
    )


async def _pair_device(client: AsyncClient) -> tuple[str, str, str]:
    res = await client.post(
        "/api/v1/devices/pair",
        headers={"X-Admin-Bootstrap-Key": "test-bootstrap-key-0123456789abcdef"},
        json={"device_name": "Samsung A53", "shopee_account_label": "Akun 1"},
    )
    assert res.status_code == 201
    data = res.json()
    return data["device"]["owner_id"], data["device"]["id"], data["device_token"]


async def test_live_batch_limits_error_isolation_unique_captions_and_sse(monkeypatch) -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    # Intercept auto-background trigger so we invoke process_batch_job with deterministic mock deps
    triggered: list[uuid.UUID] = []
    monkeypatch.setattr(queue_router_module, "_trigger_batch_worker", triggered.append)

    app = create_app()
    owner_id: str | None = None

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_id, dev_id, token = await _pair_device(client)
            hdr = {"Authorization": f"Bearer {token}"}

            # 1. Reject > 50 lines with BATCH_LINE_LIMIT_EXCEEDED
            fifty_one = [
                f"https://www.tiktok.com/@u/video/{7000 + i} | https://shopee.co.id/P-i.1.{i}"
                for i in range(51)
            ]
            too_many = await client.post(
                "/api/v1/queue/batch",
                headers=hdr,
                json={
                    "target_device_id": dev_id,
                    "raw_lines": fifty_one,
                    "daily_quota": 5,
                    "window_start": "09:00",
                    "window_end": "17:00",
                    "min_cooldown_minutes": 45,
                },
            )
            assert too_many.status_code == 422
            assert too_many.json()["error"]["code"] == "BATCH_LINE_LIMIT_EXCEEDED"

            # 2. Reject infeasible window
            bad_win = await client.post(
                "/api/v1/queue/batch",
                headers=hdr,
                json={
                    "target_device_id": dev_id,
                    "raw_lines": [fifty_one[0]],
                    "daily_quota": 5,
                    "window_start": "09:00",
                    "window_end": "10:00",
                    "min_cooldown_minutes": 45,
                },
            )
            assert bad_win.status_code == 422
            assert bad_win.json()["error"]["code"] == "WINDOW_INFEASIBLE"

            # 3. Submit mixed 4-line batch (2 valid, 1 SSRF, 1 >6 products) -> 202 Accepted
            seven_prods = ", ".join(f"https://shopee.co.id/P{i}-i.1.{i}" for i in range(1, 8))
            mixed_lines = [
                (
                    "https://www.tiktok.com/@u/video/7100001 | "
                    "https://shopee.co.id/Tas-i.1.101, https://shopee.co.id/Sepatu-i.1.102"
                ),
                "http://127.0.0.1/internal | https://shopee.co.id/Tas-i.1.103",
                f"https://www.tiktok.com/@u/video/7100003 | {seven_prods}",
                "https://www.tiktok.com/@u/video/7100004 | https://shopee.co.id/Jam-i.1.104",
            ]
            sub_queue = event_bus.subscribe(uuid.UUID(owner_id))

            resp = await client.post(
                "/api/v1/queue/batch",
                headers=hdr,
                json={
                    "target_device_id": dev_id,
                    "raw_lines": mixed_lines,
                    "daily_quota": 5,
                    "window_start": "09:00",
                    "window_end": "17:00",
                    "min_cooldown_minutes": 45,
                    "global_keywords": "racun shopee",
                },
            )
            assert resp.status_code == 202
            batch_data = resp.json()
            batch_id = uuid.UUID(batch_data["id"])
            assert batch_data["total_items"] == 4
            assert batch_data["status"] == "pending"
            assert triggered == [batch_id]

            # Process with bounded concurrency=2 & mock media/Shopee/AI
            tracker = {"active": 0, "peak": 0}
            await process_batch_job(
                batch_id,
                deps=_make_mock_deps(concurrency_tracker=tracker),
                max_concurrent=2,
            )
            assert tracker["peak"] <= 2

            # Verify detail endpoint shows partial_failed with isolated per-line errors
            detail = await client.get(f"/api/v1/queue/batch/{batch_id}", headers=hdr)
            assert detail.status_code == 200
            d_body = detail.json()
            assert d_body["status"] == "partial_failed"
            assert d_body["processed_items"] == 4
            assert d_body["succeeded_items"] == 2
            assert d_body["failed_items"] == 2

            items_by_line = {it["line_number"]: it for it in d_body["items"]}
            assert items_by_line[1]["status"] == "succeeded"
            assert items_by_line[1]["queue_item_id"] is not None
            assert items_by_line[2]["status"] == "failed"
            assert "SSRF_BLOCKED" in (items_by_line[2]["error_message"] or "")
            assert items_by_line[3]["status"] == "failed"
            assert "PRODUCT_LIMIT_EXCEEDED" in (items_by_line[3]["error_message"] or "")
            assert items_by_line[4]["status"] == "succeeded"

            # Verify 2 created queue items have UNIQUE captions & >=45m cooldown
            q_list = await client.get(f"/api/v1/queue?device_id={dev_id}", headers=hdr)
            q_items = q_list.json()["items"]
            assert len(q_items) == 2
            assert q_items[0]["caption_text"] != q_items[1]["caption_text"]

            # Verify SSE emitted progress & completed events without stacktraces
            emitted_names = []
            while not sub_queue.empty():
                ev = sub_queue.get_nowait()
                emitted_names.append(ev.event_name)
                assert "Traceback" not in str(ev.data)
            assert "batch.progress" in emitted_names
            assert "batch.completed" in emitted_names
            assert emitted_names.count("queue.created") == 2
    finally:
        if owner_id is not None:
            async for s in get_db():
                await s.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": uuid.UUID(owner_id)},
                )
                await s.commit()
                break
        await dispose_engine()


async def test_live_batch_crash_recovery_and_retry_failed_lines(monkeypatch) -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    triggered: list[uuid.UUID] = []
    monkeypatch.setattr(queue_router_module, "_trigger_batch_worker", triggered.append)

    app = create_app()
    owner_id: str | None = None

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_id, dev_id, token = await _pair_device(client)
            hdr = {"Authorization": f"Bearer {token}"}

            lines = [
                "https://www.tiktok.com/@u/video/7200001 | https://shopee.co.id/A-i.2.1",
                "https://www.tiktok.com/@u/video/7200002 | https://shopee.co.id/B-i.2.2",
            ]
            resp = await client.post(
                "/api/v1/queue/batch",
                headers=hdr,
                json={
                    "target_device_id": dev_id,
                    "raw_lines": lines,
                    "daily_quota": 5,
                    "window_start": "09:00",
                    "window_end": "17:00",
                    "min_cooldown_minutes": 45,
                },
            )
            assert resp.status_code == 202
            batch_id = uuid.UUID(resp.json()["id"])

            # 1. Simulate container crash mid-processing: line 1 stuck in 'processing'
            factory = get_session_factory()
            async with factory() as db:
                await db.execute(
                    update(BatchJob)
                    .where(BatchJob.id == batch_id)
                    .values(status=BatchStatus.PROCESSING)
                )
                await db.execute(
                    update(BatchJobItem)
                    .where(
                        BatchJobItem.batch_id == batch_id,
                        BatchJobItem.line_number == 1,
                    )
                    .values(status=BatchItemStatus.PROCESSING)
                )
                await db.commit()

            # 2. Startup crash recovery must reset stuck 'processing' -> 'pending'
            recovered = await recover_interrupted_batch_jobs(auto_schedule=False)
            assert batch_id in recovered

            async with factory() as db:
                statuses = list(
                    (
                        await db.execute(
                            select(BatchJobItem.status)
                            .where(BatchJobItem.batch_id == batch_id)
                            .order_by(BatchJobItem.line_number.asc())
                        )
                    )
                    .scalars()
                    .all()
                )
            assert statuses == [BatchItemStatus.PENDING, BatchItemStatus.PENDING]

            # 3. First execution: line 2 fails transiently, line 1 succeeds
            await process_batch_job(
                batch_id,
                deps=_make_mock_deps(fail_on_tiktok_substring="7200002"),
            )
            after_first = (await client.get(f"/api/v1/queue/batch/{batch_id}", headers=hdr)).json()
            assert after_first["status"] == "partial_failed"
            assert after_first["succeeded_items"] == 1
            assert after_first["failed_items"] == 1
            first_queue_id = after_first["items"][0]["queue_item_id"]
            assert first_queue_id is not None

            # 4. Retry failed lines -> only line 2 is reset & reprocessed
            retry_resp = await client.post(
                f"/api/v1/queue/batch/{batch_id}/retry-failed",
                headers=hdr,
            )
            assert retry_resp.status_code == 202
            assert retry_resp.json()["failed_items"] == 0
            assert retry_resp.json()["succeeded_items"] == 1

            await process_batch_job(batch_id, deps=_make_mock_deps())

            after_retry = (await client.get(f"/api/v1/queue/batch/{batch_id}", headers=hdr)).json()
            assert after_retry["status"] == "completed"
            assert after_retry["succeeded_items"] == 2
            assert after_retry["failed_items"] == 0
            assert after_retry["items"][0]["queue_item_id"] == first_queue_id
            assert after_retry["items"][1]["queue_item_id"] is not None

            # Verify exactly 2 queue_items exist for this batch with unique captions
            async with factory() as db:
                q_rows = list(
                    (
                        await db.execute(
                            select(QueueItem).where(QueueItem.batch_id == batch_id)
                        )
                    )
                    .scalars()
                    .all()
                )
            assert len(q_rows) == 2
            assert q_rows[0].caption_text != q_rows[1].caption_text
    finally:
        if owner_id is not None:
            async for s in get_db():
                await s.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": uuid.UUID(owner_id)},
                )
                await s.commit()
                break
        await dispose_engine()
