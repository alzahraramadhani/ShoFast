"""Tests for Queue CRUD, Atomic Claim, Reschedule/Retry, WIB Analytics, SSE, and Offline Sync."""

import asyncio
import json
import os
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import text

from app.config import get_settings
from app.db.session import check_database_ready, dispose_engine, get_db
from app.main import create_app
from app.middleware.security import reset_rate_limiter
from app.routers import events as events_module
from app.routers.events import SseEventBus, _sse_event_generator, event_bus
from app.routers.queue import compute_today_productivity
from app.services.media_signer import generate_task_id
from app.services.scheduler import WIB


@pytest.fixture(autouse=True)
async def _isolated_env(monkeypatch, tmp_path: Path):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "shofast_cache"))
    get_settings.cache_clear()
    reset_rate_limiter()
    event_bus.clear()
    await dispose_engine()
    yield
    get_settings.cache_clear()
    reset_rate_limiter()
    event_bus.clear()
    await dispose_engine()


def _sample_product(idx: int = 1) -> dict:
    return {
        "shopee_url": f"https://shopee.co.id/Produk-Test-{idx}-i.12345.{67890 + idx}",
        "resolved_url": f"https://shopee.co.id/Produk-Test-{idx}-i.12345.{67890 + idx}",
        "shop_id": "12345",
        "item_id": str(67890 + idx),
        "product_name": f"Produk Affiliate {idx}",
        "price": 59000 + idx * 1000,
        "original_price": 99000,
        "commission_rate": 8.5,
    }


def _single_payload(
    target_device_id: str,
    *,
    task_id: str | None = None,
    products: list[dict] | None = None,
    is_immediate: bool = False,
    scheduled_at: str | None = None,
) -> dict:
    sched = scheduled_at or (datetime.now(WIB) + timedelta(hours=3)).isoformat()
    return {
        "target_device_id": target_device_id,
        "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000000000001",
        "tiktok_video_id": "7400000000000000001",
        "tiktok_author": "@creator",
        "video_title": "Review Produk Viral Shopee",
        "video_duration_sec": 24,
        "video_size_bytes": 4_200_000,
        "backend_task_id": task_id or generate_task_id(),
        "file_hash_sha256": "a" * 64,
        "caption_text": "Cek keranjang oranye sekarang!",
        "hashtags": ["#shopeevideo", "#racunshopee", "#affiliate"],
        "is_immediate": is_immediate,
        "scheduled_at": None if is_immediate else sched,
        "products": products if products is not None else [_sample_product(1)],
    }


def test_openapi_routes_registered_for_phase_3_2() -> None:
    paths = set(create_app().openapi()["paths"].keys())
    expected = {
        "/api/v1/queue/single",
        "/api/v1/queue",
        "/api/v1/queue/{queue_id}",
        "/api/v1/queue/{queue_id}/reschedule",
        "/api/v1/queue/{queue_id}/retry",
        "/api/v1/queue/claim-next",
        "/api/v1/queue/{queue_id}/status",
        "/api/v1/analytics/today",
        "/api/v1/sync/offline-batch",
        "/api/v1/events/stream",
    }
    assert expected.issubset(paths)


async def test_sse_event_bus_framing_replay_isolation_and_keepalive() -> None:
    bus = SseEventBus()
    owner_a = uuid.uuid4()
    owner_b = uuid.uuid4()

    e1 = bus.publish(owner_a, "queue.created", {"queue_item_id": "q1", "status": "scheduled"})
    e2 = bus.publish(owner_a, "queue.updated", {"queue_item_id": "q1", "status": "ready"})
    bus.publish(owner_b, "queue.created", {"queue_item_id": "q_other", "status": "scheduled"})

    frame = e1.format_frame()
    assert f"id: {e1.event_id}\n" in frame
    assert "event: queue.created\n" in frame
    data_line = [ln for ln in frame.splitlines() if ln.startswith("data: ")][0]
    assert json.loads(data_line[6:]) == {"queue_item_id": "q1", "status": "scheduled"}

    replayed = bus.replay_since(owner_a, e1.event_id)
    assert [ev.event_id for ev in replayed] == [e2.event_id]
    assert bus.replay_since(owner_b, e1.event_id) == []

    # Verify generator emits retry directive, replay frame, and keepalive comment
    owner_live = uuid.uuid4()
    ev_first = event_bus.publish(owner_live, "queue.created", {"queue_item_id": "init"})
    ev_missed = event_bus.publish(owner_live, "queue.updated", {"queue_item_id": "init", "v": 2})

    class _FakeRequest:
        def __init__(self) -> None:
            self.checks = 0

        async def is_disconnected(self) -> bool:
            self.checks += 1
            return self.checks > 2

    gen = _sse_event_generator(
        request=_FakeRequest(),  # type: ignore[arg-type]
        owner_id=owner_live,
        last_event_id=ev_first.event_id,
        keepalive_seconds=0.02,
    )
    chunks = [chunk async for chunk in gen]
    assert chunks[0] == f"retry: {events_module.RETRY_MS}\n\n"
    assert ev_missed.event_id in chunks[1]
    assert ": keepalive\n\n" in chunks


async def test_sse_stream_rejects_query_token_and_missing_auth_header() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        res_query = await client.get("/api/v1/events/stream?token=some-raw-token")
        res_empty = await client.get("/api/v1/events/stream")

    assert res_query.status_code == 401
    assert res_query.json()["error"]["code"] == "UNAUTHORIZED"
    assert res_empty.status_code == 401


async def _pair_two_devices(client: AsyncClient) -> tuple[str, dict, dict]:
    bootstrap = {"X-Admin-Bootstrap-Key": "test-bootstrap-key-0123456789abcdef"}
    r_a53 = await client.post(
        "/api/v1/devices/pair",
        headers=bootstrap,
        json={"device_name": "Samsung A53", "shopee_account_label": "Akun 1"},
    )
    assert r_a53.status_code == 201
    a53 = r_a53.json()
    r_a54 = await client.post(
        "/api/v1/devices/pair",
        headers=bootstrap,
        json={"device_name": "Samsung A54", "shopee_account_label": "Akun 2"},
    )
    assert r_a54.status_code == 201
    a54 = r_a54.json()
    return a53["device"]["owner_id"], a53, a54


async def test_live_queue_crud_product_limits_and_cache_invalidation(tmp_path: Path) -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    app = create_app()
    owner_id: str | None = None
    cache_dir = tmp_path / "shofast_cache"
    cache_dir.mkdir(parents=True, exist_ok=True)
    (cache_dir / "thumbnails").mkdir(parents=True, exist_ok=True)

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_id, a53, a54 = await _pair_two_devices(client)
            a53_id = a53["device"]["id"]
            a54_id = a54["device"]["id"]
            a53_hdr = {"Authorization": f"Bearer {a53['device_token']}"}
            a54_hdr = {"Authorization": f"Bearer {a54['device_token']}"}

            # 1. Enforce 1..6 product limits
            zero_prod = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id, products=[]),
            )
            assert zero_prod.status_code == 422

            seven_prods = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id, products=[_sample_product(i) for i in range(1, 8)]),
            )
            assert seven_prods.status_code == 422
            assert seven_prods.json()["error"]["code"] == "PRODUCT_LIMIT_EXCEEDED"

            # Reject SSRF/disallowed domain
            bad_url = _single_payload(a53_id)
            bad_url["tiktok_url"] = "http://127.0.0.1/secret.mp4"
            ssrf_res = await client.post("/api/v1/queue/single", headers=a53_hdr, json=bad_url)
            assert ssrf_res.status_code == 400

            # 2. Create valid item with 6 products + disk cache files
            task1 = generate_task_id()
            (cache_dir / f"{task1}.mp4").write_bytes(b"fake-mp4-1")
            (cache_dir / "thumbnails" / f"{task1}.webp").write_bytes(b"fake-webp-1")

            created = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(
                    a53_id,
                    task_id=task1,
                    products=[_sample_product(i) for i in range(1, 7)],
                ),
            )
            assert created.status_code == 201
            item = created.json()
            assert item["version"] == 1
            assert len(item["products"]) == 6
            assert [p["sort_order"] for p in item["products"]] == [1, 2, 3, 4, 5, 6]
            assert "sig=" in item["thumbnail_url"]
            assert "sig=" in item["processed_download_url"]
            queue_id = item["id"]

            # 3. Mark item READY with local_file_path on A53
            to_ready = await client.patch(
                f"/api/v1/queue/{queue_id}/status",
                headers=a53_hdr,
                json={
                    "status": "ready",
                    "expected_version": 1,
                    "local_file_path": "/Android/data/com.shofast/staging/v1.mp4",
                },
            )
            assert to_ready.status_code == 200
            assert to_ready.json()["version"] == 2
            assert to_ready.json()["status"] == "ready"

            # 4. Cross-device status update by A54 must be blocked (403 FORBIDDEN_DEVICE_SCOPE)
            cross_status = await client.patch(
                f"/api/v1/queue/{queue_id}/status",
                headers=a54_hdr,
                json={"status": "processing", "expected_version": 2},
            )
            assert cross_status.status_code == 403
            assert cross_status.json()["error"]["code"] == "FORBIDDEN_DEVICE_SCOPE"

            # 5. Optimistic lock conflict on PATCH with stale version
            stale_patch = await client.patch(
                f"/api/v1/queue/{queue_id}",
                headers=a53_hdr,
                json={"expected_version": 1, "caption_text": "stale"},
            )
            assert stale_patch.status_code == 409
            assert stale_patch.json()["error"]["code"] == "VERSION_CONFLICT"
            assert stale_patch.json()["error"]["details"]["actual_version"] == 2

            # 6. Edit tiktok_url + backend_task_id + scheduled_at + products -> resets MP4 status
            task2 = generate_task_id()
            (cache_dir / f"{task2}.mp4").write_bytes(b"fake-mp4-2")
            (cache_dir / "thumbnails" / f"{task2}.webp").write_bytes(b"fake-webp-2")
            future_sched = datetime.now(WIB) + timedelta(days=3)

            patched = await client.patch(
                f"/api/v1/queue/{queue_id}",
                headers=a53_hdr,
                json={
                    "expected_version": 2,
                    "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000000000002",
                    "backend_task_id": task2,
                    "scheduled_at": future_sched.isoformat(),
                    "products": [_sample_product(10), _sample_product(11)],
                },
            )
            assert patched.status_code == 200
            p_body = patched.json()
            assert p_body["version"] == 3
            assert p_body["status"] == "scheduled"
            assert p_body["local_file_path"] is None
            assert len(p_body["products"]) == 2
            assert not (cache_dir / f"{task1}.mp4").exists()
            assert (cache_dir / f"{task2}.mp4").exists()

            # 7. GET /api/v1/queue filter & delta updated_since
            listed = await client.get(
                f"/api/v1/queue?device_id={a53_id}&status=scheduled,ready",
                headers=a53_hdr,
            )
            assert listed.status_code == 200
            assert listed.json()["total"] == 1
            assert listed.json()["counts_by_tab"]["scheduled"] == 1

            # A54 has 0 items
            listed_a54 = await client.get(f"/api/v1/queue?device_id={a54_id}", headers=a54_hdr)
            assert listed_a54.json()["total"] == 0

            # 8. DELETE removes item & purges remaining cache files
            deleted = await client.delete(f"/api/v1/queue/{queue_id}", headers=a53_hdr)
            assert deleted.status_code == 204
            assert not (cache_dir / f"{task2}.mp4").exists()
            assert not (cache_dir / "thumbnails" / f"{task2}.webp").exists()

            not_found = await client.get(f"/api/v1/queue/{queue_id}", headers=a53_hdr)
            assert not_found.status_code == 404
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


async def test_live_atomic_claim_reschedule_cancel_retry_and_offline_sync() -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    app = create_app()
    owner_id: str | None = None

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_id, a53, a54 = await _pair_two_devices(client)
            a53_id = a53["device"]["id"]
            a53_hdr = {"Authorization": f"Bearer {a53['device_token']}"}
            a54_hdr = {"Authorization": f"Bearer {a54['device_token']}"}

            # Create 1 due immediate item for A53
            created = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id, is_immediate=True),
            )
            assert created.status_code == 201
            q_id = created.json()["id"]

            # A54 must NOT be able to claim A53's item
            a54_claim = await client.post("/api/v1/queue/claim-next", headers=a54_hdr)
            assert a54_claim.status_code == 204

            # Concurrent A53 claims: SELECT FOR UPDATE SKIP LOCKED ensures exactly 1 wins
            c1, c2 = await asyncio.gather(
                client.post(
                    "/api/v1/queue/claim-next",
                    headers=a53_hdr,
                    json={"lease_seconds": 120},
                ),
                client.post(
                    "/api/v1/queue/claim-next",
                    headers=a53_hdr,
                    json={"lease_seconds": 120},
                ),
            )
            codes = sorted([c1.status_code, c2.status_code])
            assert codes == [200, 204]
            winner = c1 if c1.status_code == 200 else c2
            claimed = winner.json()
            assert claimed["id"] == q_id
            assert claimed["status"] == "processing"
            assert claimed["claim_expires_at"] is not None
            current_ver = claimed["version"]

            # Simulate Overlay [Batal]: first record local_file_path, then auto-reschedule
            mark_ready = await client.patch(
                f"/api/v1/queue/{q_id}/status",
                headers=a53_hdr,
                json={
                    "status": "ready",
                    "expected_version": current_ver,
                    "local_file_path": "/staging/a53_keep_me.mp4",
                },
            )
            assert mark_ready.status_code == 200
            current_ver = mark_ready.json()["version"]

            resched = await client.post(
                f"/api/v1/queue/{q_id}/reschedule",
                headers=a53_hdr,
                json={"expected_version": current_ver},
            )
            assert resched.status_code == 200
            resched_body = resched.json()
            assert resched_body["status"] == "ready"  # MP4 kept!
            assert resched_body["local_file_path"] == "/staging/a53_keep_me.mp4"
            assert resched_body["is_immediate"] is False
            new_slot_wib = datetime.fromisoformat(resched_body["scheduled_at"]).astimezone(WIB)
            assert 9 <= new_slot_wib.hour <= 17
            current_ver = resched_body["version"]

            # Manual cancel -> counts under failed tab -> retry restores to ready
            cancelled = await client.patch(
                f"/api/v1/queue/{q_id}/status",
                headers=a53_hdr,
                json={"status": "cancelled", "expected_version": current_ver},
            )
            assert cancelled.status_code == 200
            assert cancelled.json()["status"] == "cancelled"

            listed_tabs = await client.get(f"/api/v1/queue?device_id={a53_id}", headers=a53_hdr)
            assert listed_tabs.json()["counts_by_tab"]["failed"] == 1

            retried = await client.post(f"/api/v1/queue/{q_id}/retry", headers=a53_hdr)
            assert retried.status_code == 200
            assert retried.json()["status"] == "ready"
            current_ver = retried.json()["version"]

            # Offline sync batch replay: applied + duplicate log + version conflict
            log_evt = str(uuid.uuid4())
            sync_res = await client.post(
                "/api/v1/sync/offline-batch",
                headers=a53_hdr,
                json={
                    "mutations": [
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "log_create",
                            "queue_item_id": q_id,
                            "payload": {
                                "client_event_id": log_evt,
                                "step_name": "OFFLINE_POST",
                                "status": "info",
                                "message": "Executed while PC offline",
                            },
                            "occurred_at": datetime.now(UTC).isoformat(),
                        },
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "log_create",
                            "queue_item_id": q_id,
                            "payload": {
                                "client_event_id": log_evt,
                                "step_name": "OFFLINE_POST",
                                "status": "info",
                                "message": "Duplicate replay",
                            },
                            "occurred_at": datetime.now(UTC).isoformat(),
                        },
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "queue_status_update",
                            "queue_item_id": q_id,
                            "expected_version": 999,
                            "payload": {"status": "completed"},
                            "occurred_at": datetime.now(UTC).isoformat(),
                        },
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "queue_status_update",
                            "queue_item_id": q_id,
                            "expected_version": current_ver,
                            "payload": {"status": "completed"},
                            "occurred_at": datetime.now(UTC).isoformat(),
                        },
                    ]
                },
            )
            assert sync_res.status_code == 200
            outcomes = [r["outcome"] for r in sync_res.json()["results"]]
            assert outcomes == ["applied", "duplicate_ignored", "version_conflict", "applied"]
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


async def test_live_wib_analytics_accuracy_across_midnight_boundary() -> None:
    """Verify WIB analytics at 23:55 WIB vs 00:05 WIB (closing 00:00-06:59 UTC date bug)."""
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    app = create_app()
    owner_id: str | None = None

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_id, a53, a54 = await _pair_two_devices(client)
            a53_id = a53["device"]["id"]
            a54_id = a54["device"]["id"]
            a53_hdr = {"Authorization": f"Bearer {a53['device_token']}"}
            a54_hdr = {"Authorization": f"Bearer {a54['device_token']}"}

            # Item 1 (A53): posted at 2026-12-05 23:55 WIB (== 2026-12-05 16:55 UTC), 2 products
            r1 = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(
                    a53_id, products=[_sample_product(1), _sample_product(2)]
                ),
            )
            assert r1.status_code == 201
            q1 = r1.json()["id"]
            await client.patch(
                f"/api/v1/queue/{q1}/status",
                headers=a53_hdr,
                json={
                    "status": "completed",
                    "expected_version": 1,
                    "posted_at": datetime(2026, 12, 5, 23, 55, 0, tzinfo=WIB).isoformat(),
                },
            )

            # Item 2 (A53): posted at 2026-12-06 00:05 WIB (== 2026-12-05 17:05 UTC!), 3 products
            r2 = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(
                    a53_id,
                    products=[_sample_product(1), _sample_product(2), _sample_product(3)],
                ),
            )
            assert r2.status_code == 201
            q2 = r2.json()["id"]
            await client.patch(
                f"/api/v1/queue/{q2}/status",
                headers=a53_hdr,
                json={
                    "status": "completed",
                    "expected_version": 1,
                    "posted_at": datetime(2026, 12, 6, 0, 5, 0, tzinfo=WIB).isoformat(),
                },
            )

            # Item 3 (A53): failed, Item 4 (A53): pending scheduled
            r3 = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id),
            )
            await client.patch(
                f"/api/v1/queue/{r3.json()['id']}/status",
                headers=a53_hdr,
                json={"status": "failed", "expected_version": 1, "error_message": "Timeout"},
            )
            await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id),
            )

            # Verify exact WIB boundary split via service layer
            async for db_sess in get_db():
                stats_dec5 = await compute_today_productivity(
                    db_sess,
                    uuid.UUID(a53_id),
                    now_wib=datetime(2026, 12, 5, 23, 59, 0, tzinfo=WIB),
                )
                stats_dec6 = await compute_today_productivity(
                    db_sess,
                    uuid.UUID(a53_id),
                    now_wib=datetime(2026, 12, 6, 0, 10, 0, tzinfo=WIB),
                )
                break

            assert str(stats_dec5.date_wib) == "2026-12-05"
            assert stats_dec5.posted_today == 1
            assert stats_dec5.affiliate_carts_tagged_today == 2
            assert stats_dec5.pending_queue == 1
            assert stats_dec5.failed_count == 1
            assert stats_dec5.success_rate_percent == 66.7  # 2 completed / (2 + 1 failed)

            # 00:10 WIB on Dec 6 (still Dec 5 in UTC!) must ONLY count the 00:05 WIB item!
            assert str(stats_dec6.date_wib) == "2026-12-06"
            assert stats_dec6.posted_today == 1
            assert stats_dec6.affiliate_carts_tagged_today == 3
            assert stats_dec6.pending_queue == 1
            assert stats_dec6.failed_count == 1

            # Endpoint check & A54 isolation (A54 has 0 items)
            ep_a54 = await client.get("/api/v1/analytics/today", headers=a54_hdr)
            assert ep_a54.status_code == 200
            assert ep_a54.json()["target_device_id"] == a54_id
            assert ep_a54.json()["posted_today"] == 0
            assert ep_a54.json()["success_rate_percent"] == 100.0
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


async def test_sse_replay_deduplicates_concurrent_publish() -> None:
    """Verify Bug 8 fix: publishing between retry yield and loop never delivers duplicate frame."""
    owner_id = uuid.uuid4()
    ev1 = event_bus.publish(owner_id, "queue.created", {"seq": 1})
    ev2 = event_bus.publish(owner_id, "queue.updated", {"seq": 2})

    class _FakeReq:
        def __init__(self) -> None:
            self.checks = 0

        async def is_disconnected(self) -> bool:
            self.checks += 1
            return self.checks > 2

    gen = _sse_event_generator(
        request=_FakeReq(),  # type: ignore[arg-type]
        owner_id=owner_id,
        last_event_id=ev1.event_id,
        keepalive_seconds=0.02,
    )
    first_chunk = await anext(gen)
    assert first_chunk == f"retry: {events_module.RETRY_MS}\n\n"
    # Publish a live event after first yield while replay has not been consumed yet
    ev3 = event_bus.publish(owner_id, "queue.updated", {"seq": 3})

    rest = [chunk async for chunk in gen]
    joined = "".join(rest)
    assert joined.count(ev2.event_id) == 1
    assert joined.count(ev3.event_id) == 1


async def test_live_stale_lease_reclaim_state_guards_url_invalidation_and_cross_owner(
    tmp_path: Path,
) -> None:
    """Verify stale claim lease recovery, state guards, URL media invalidation, & cross-owner."""
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    from app.db.models import Device, DeviceSettings, Owner
    from app.middleware.auth import generate_device_token, hash_device_token

    app = create_app()
    owner_a_id: str | None = None
    owner_b_uuid: uuid.UUID | None = None
    cache_dir = (tmp_path / "shofast_cache").resolve()
    cache_dir.mkdir(parents=True, exist_ok=True)

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            owner_a_id, a53, a54 = await _pair_two_devices(client)
            a53_id = a53["device"]["id"]
            a53_hdr = {"Authorization": f"Bearer {a53['device_token']}"}
            a54_hdr = {"Authorization": f"Bearer {a54['device_token']}"}

            # Create a completely separate Owner B + Device B directly in PostgreSQL
            raw_b_token = generate_device_token()
            async for db_sess in get_db():
                owner_b = Owner(display_name="Owner B")
                db_sess.add(owner_b)
                await db_sess.flush()
                owner_b_uuid = owner_b.id
                dev_b = Device(
                    owner_id=owner_b.id,
                    device_name="Samsung B99",
                    shopee_account_label="Akun B",
                    token_hash=hash_device_token(raw_b_token),
                    is_active=True,
                )
                db_sess.add(dev_b)
                await db_sess.flush()
                db_sess.add(DeviceSettings(device_id=dev_b.id))
                await db_sess.commit()
                break
            b_hdr = {"Authorization": f"Bearer {raw_b_token}"}

            # 1. Blank video_title & >64-char hashtag rejected with 422
            blank_title = _single_payload(a53_id)
            blank_title["video_title"] = "    "
            assert (
                await client.post("/api/v1/queue/single", headers=a53_hdr, json=blank_title)
            ).status_code == 422

            long_tag = _single_payload(a53_id)
            long_tag["hashtags"] = ["#" + "x" * 70]
            assert (
                await client.post("/api/v1/queue/single", headers=a53_hdr, json=long_tag)
            ).status_code == 422

            # 2. Create immediate item with cached MP4
            old_tid = generate_task_id()
            (cache_dir / f"{old_tid}.mp4").write_bytes(b"old-video-bytes")
            created = await client.post(
                "/api/v1/queue/single",
                headers=a53_hdr,
                json=_single_payload(a53_id, task_id=old_tid, is_immediate=True),
            )
            assert created.status_code == 201
            q_id = created.json()["id"]

            # 3. PATCH tiktok_url WITHOUT new backend_task_id must clear stale media & purge old MP4
            url_only_patch = await client.patch(
                f"/api/v1/queue/{q_id}",
                headers=a53_hdr,
                json={
                    "expected_version": 1,
                    "tiktok_url": "https://www.tiktok.com/@creator/video/7400000000000099999",
                },
            )
            assert url_only_patch.status_code == 200
            patched = url_only_patch.json()
            assert patched["backend_task_id"] is None
            assert patched["thumbnail_task_id"] is None
            assert patched["processed_download_url"] is None
            assert patched["file_hash_sha256"] is None
            assert patched["tiktok_video_id"] is None
            assert not (cache_dir / f"{old_tid}.mp4").exists()

            # 4. Retry on a SCHEDULED item must be rejected (only failed/cancelled allowed)
            bad_retry = await client.post(f"/api/v1/queue/{q_id}/retry", headers=a53_hdr)
            assert bad_retry.status_code == 422
            assert bad_retry.json()["error"]["code"] == "VALIDATION_ERROR"

            # 5. Claim item -> expire lease in DB -> A54 still blocked, A53 reclaims atomically!
            claimed = await client.post("/api/v1/queue/claim-next", headers=a53_hdr)
            assert claimed.status_code == 200
            assert claimed.json()["id"] == q_id
            assert claimed.json()["status"] == "processing"

            # Second claim before lease expiry returns 204
            second_claim = await client.post("/api/v1/queue/claim-next", headers=a53_hdr)
            assert second_claim.status_code == 204

            # Force claim_expires_at into the past to simulate crashed Android executor
            async for db_sess in get_db():
                await db_sess.execute(
                    text(
                        "UPDATE public.queue_items "
                        "SET claim_expires_at = NOW() - INTERVAL '2 minutes' "
                        "WHERE id = :qid"
                    ),
                    {"qid": uuid.UUID(q_id)},
                )
                await db_sess.commit()
                break

            # A54 STILL cannot reclaim A53's expired lease
            a54_reclaim = await client.post("/api/v1/queue/claim-next", headers=a54_hdr)
            assert a54_reclaim.status_code == 204
            # A53 atomically reclaims its expired lease
            reclaimed = await client.post("/api/v1/queue/claim-next", headers=a53_hdr)
            assert reclaimed.status_code == 200
            assert reclaimed.json()["id"] == q_id
            ver = reclaimed.json()["version"]

            # 6. Mark COMPLETED -> /reschedule and /retry MUST reject to prevent duplicate posts!
            done = await client.patch(
                f"/api/v1/queue/{q_id}/status",
                headers=a53_hdr,
                json={"status": "completed", "expected_version": ver},
            )
            assert done.status_code == 200
            done_ver = done.json()["version"]

            resched_completed = await client.post(
                f"/api/v1/queue/{q_id}/reschedule",
                headers=a53_hdr,
                json={"expected_version": done_ver},
            )
            assert resched_completed.status_code == 422
            retry_completed = await client.post(f"/api/v1/queue/{q_id}/retry", headers=a53_hdr)
            assert retry_completed.status_code == 422

            # 7. Cross-owner isolation: Owner B must receive 403 on ALL Owner A resources
            assert (await client.get(f"/api/v1/queue/{q_id}", headers=b_hdr)).status_code == 403
            assert (
                await client.patch(
                    f"/api/v1/queue/{q_id}",
                    headers=b_hdr,
                    json={"expected_version": done_ver, "caption_text": "hijack"},
                )
            ).status_code == 403
            assert (
                await client.delete(f"/api/v1/queue/{q_id}", headers=b_hdr)
            ).status_code == 403
            assert (
                await client.post(f"/api/v1/queue/{q_id}/reschedule", headers=b_hdr)
            ).status_code == 403
            assert (
                await client.post(f"/api/v1/queue/{q_id}/retry", headers=b_hdr)
            ).status_code == 403
            assert (
                await client.patch(
                    f"/api/v1/queue/{q_id}/status",
                    headers=b_hdr,
                    json={"status": "failed", "expected_version": done_ver},
                )
            ).status_code == 403
            assert (
                await client.get(f"/api/v1/analytics/today?device_id={a53_id}", headers=b_hdr)
            ).status_code == 403

            # Owner B cannot attach offline log_create to Owner A's queue_item_id
            sub_a = event_bus.subscribe(uuid.UUID(owner_a_id))
            b_sync = await client.post(
                "/api/v1/sync/offline-batch",
                headers=b_hdr,
                json={
                    "mutations": [
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "log_create",
                            "queue_item_id": q_id,
                            "payload": {
                                "step_name": "SPOOF",
                                "status": "error",
                                "message": "Cross-owner probe",
                            },
                            "occurred_at": datetime.now(UTC).isoformat(),
                        }
                    ]
                },
            )
            assert b_sync.status_code == 200
            b_res = b_sync.json()["results"][0]
            assert b_res["outcome"] == "error"
            assert b_res["server_error_code"] == "FORBIDDEN_DEVICE_SCOPE"
            assert sub_a.empty()

            # Owner A's own offline log_create DOES publish log.created SSE event
            a_sync = await client.post(
                "/api/v1/sync/offline-batch",
                headers=a53_hdr,
                json={
                    "mutations": [
                        {
                            "client_mutation_id": str(uuid.uuid4()),
                            "mutation_type": "log_create",
                            "queue_item_id": q_id,
                            "payload": {
                                "step_name": "OFFLINE_DONE",
                                "status": "success",
                                "message": "Synced offline log",
                            },
                            "occurred_at": datetime.now(UTC).isoformat(),
                        }
                    ]
                },
            )
            assert a_sync.status_code == 200
            assert a_sync.json()["results"][0]["outcome"] == "applied"
            sse_ev = sub_a.get_nowait()
            assert sse_ev.event_name == "log.created"
            assert sse_ev.data["step_name"] == "OFFLINE_DONE"
    finally:
        async for s in get_db():
            if owner_a_id is not None:
                await s.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": uuid.UUID(owner_a_id)},
                )
            if owner_b_uuid is not None:
                await s.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": owner_b_uuid},
                )
            await s.commit()
            break
        await dispose_engine()
