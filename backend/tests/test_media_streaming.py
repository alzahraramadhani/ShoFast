"""Tests for HTTP Range streaming, cache delete, dynamic TTL, and lazy re-fetch."""

import os
import time
import uuid
from datetime import UTC, datetime, timedelta
from pathlib import Path
from types import SimpleNamespace

import pytest
from httpx import ASGITransport, AsyncClient

from app.config import get_settings
from app.db.models import Device, QueueStatus
from app.db.session import get_db
from app.errors import AppError
from app.main import create_app
from app.middleware.auth import generate_device_token, hash_device_token
from app.services.ffmpeg_processor import FFmpegProcessResult
from app.services.media_cache import (
    cleanup_expired_cache_files,
    compute_dynamic_cache_expiry,
    parse_http_range_header,
)
from app.services.media_signer import generate_task_id, sign_media_params
from app.services.tiktok_downloader import TikTokDownloadResult


@pytest.fixture(autouse=True)
def _isolated_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


def test_compute_dynamic_cache_expiry_respects_max_rule() -> None:
    now = datetime(2026, 6, 1, 10, 0, tzinfo=UTC)

    near_schedule = now + timedelta(hours=3)
    assert compute_dynamic_cache_expiry(near_schedule, now=now, default_ttl_hours=24) == (
        now + timedelta(hours=24)
    )

    far_schedule = now + timedelta(hours=48)
    assert compute_dynamic_cache_expiry(far_schedule, now=now, default_ttl_hours=24) == (
        far_schedule + timedelta(hours=6)
    )

    assert compute_dynamic_cache_expiry(None, now=now, default_ttl_hours=24) == (
        now + timedelta(hours=24)
    )


def test_parse_http_range_header_valid_and_invalid() -> None:
    assert parse_http_range_header("bytes=0-1023", 4096) == (0, 1023)
    assert parse_http_range_header("bytes=1024-", 4096) == (1024, 4095)
    assert parse_http_range_header("bytes=-256", 4096) == (3840, 4095)
    assert parse_http_range_header("bytes=4000-9999", 4096) == (4000, 4095)

    invalid_headers = (
        "items=0-10",
        "bytes=0-10,20-30",
        "bytes=5000-",
        "bytes=200-100",
        "bytes=-0",
    )
    for bad_header in invalid_headers:
        with pytest.raises(AppError) as exc_info:
            parse_http_range_header(bad_header, 4096)
        assert exc_info.value.status_code == 416
        assert exc_info.value.headers == {"Content-Range": "bytes */4096"}


async def test_video_range_streaming_auth_and_cache_delete(tmp_path: Path) -> None:
    cache_dir = tmp_path / "cache"
    thumbs_dir = cache_dir / "thumbnails"
    thumbs_dir.mkdir(parents=True)

    tid = generate_task_id()
    payload = bytes((i % 251) for i in range(4096))
    mp4_path = cache_dir / f"{tid}.mp4"
    mp4_path.write_bytes(payload)

    thumb_path = thumbs_dir / f"{tid}.webp"
    thumb_path.write_bytes(b"RIFF-keep-thumbnail")

    tid_missing = generate_task_id()

    raw_token = generate_device_token()
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A54",
        shopee_account_label="Akun 2",
        token_hash=hash_device_token(raw_token),
        is_active=True,
        created_at=datetime.now(UTC),
    )

    class _Result:
        def __init__(self, obj):
            self._obj = obj

        def scalar_one_or_none(self):
            return self._obj

    class _FakeDb:
        async def execute(self, stmt):
            params = stmt.compile().params
            first_param = next(iter(params.values()), None)
            if first_param == device.token_hash:
                return _Result(device)
            return _Result(None)

        async def commit(self) -> None:
            return None

    app = create_app()

    async def _override_db():
        yield _FakeDb()

    app.dependency_overrides[get_db] = _override_db

    now = int(time.time())
    exp_ok, sig_ok = sign_media_params(tid, "video", ttl_seconds=120, now=now)
    exp_miss, sig_miss = sign_media_params(tid_missing, "video", ttl_seconds=120, now=now)
    exp_thumb, sig_thumb = sign_media_params(tid, "thumbnail", ttl_seconds=120, now=now)
    exp_old, sig_old = sign_media_params(tid, "video", ttl_seconds=10, now=now - 60)

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        full_resp = await client.get(f"/api/v1/videos/download/{tid}?exp={exp_ok}&sig={sig_ok}")
        assert full_resp.status_code == 200
        assert full_resp.headers["accept-ranges"] == "bytes"
        assert full_resp.headers["content-length"] == "4096"
        assert full_resp.content == payload

        part_resp = await client.get(
            f"/api/v1/videos/download/{tid}",
            headers={
                "Authorization": f"Bearer {raw_token}",
                "Range": "bytes=0-1023",
            },
        )
        assert part_resp.status_code == 206
        assert part_resp.headers["content-range"] == "bytes 0-1023/4096"
        assert part_resp.headers["content-length"] == "1024"
        assert part_resp.content == payload[:1024]

        suffix_resp = await client.get(
            f"/api/v1/videos/download/{tid}?exp={exp_ok}&sig={sig_ok}",
            headers={"Range": "bytes=-128"},
        )
        assert suffix_resp.status_code == 206
        assert suffix_resp.headers["content-range"] == "bytes 3968-4095/4096"
        assert suffix_resp.content == payload[-128:]

        bad_range = await client.get(
            f"/api/v1/videos/download/{tid}?exp={exp_ok}&sig={sig_ok}",
            headers={"Range": "bytes=99999-"},
        )
        assert bad_range.status_code == 416
        assert bad_range.headers["content-range"] == "bytes */4096"

        traversal = await client.get("/api/v1/videos/download/../../etc/passwd")
        assert traversal.status_code in (400, 404)

        bad_task = await client.get(
            f"/api/v1/videos/download/not_valid?exp={exp_ok}&sig={sig_ok}"
        )
        assert bad_task.status_code == 400

        expired = await client.get(f"/api/v1/videos/download/{tid}?exp={exp_old}&sig={sig_old}")
        assert expired.status_code == 401

        cross_kind = await client.get(
            f"/api/v1/videos/download/{tid}?exp={exp_thumb}&sig={sig_thumb}"
        )
        assert cross_kind.status_code == 401

        missing_resp = await client.get(
            f"/api/v1/videos/download/{tid_missing}?exp={exp_miss}&sig={sig_miss}"
        )
        assert missing_resp.status_code == 404

        del_unauth = await client.delete(f"/api/v1/videos/cache/{tid}?exp={exp_ok}&sig={sig_ok}")
        assert del_unauth.status_code == 401

        del_bad_id = await client.delete(
            "/api/v1/videos/cache/bad_id",
            headers={"Authorization": f"Bearer {raw_token}"},
        )
        assert del_bad_id.status_code == 400

        del_ok = await client.delete(
            f"/api/v1/videos/cache/{tid}",
            headers={"Authorization": f"Bearer {raw_token}"},
        )
        assert del_ok.status_code == 204
        assert not mp4_path.exists()
        assert thumb_path.is_file()

        del_idempotent = await client.delete(
            f"/api/v1/videos/cache/{tid}",
            headers={"Authorization": f"Bearer {raw_token}"},
        )
        assert del_idempotent.status_code == 204


async def test_lazy_refetch_when_cache_missing_for_queued_item(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir(parents=True)
    tid = generate_task_id()

    raw_token = generate_device_token()
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash=hash_device_token(raw_token),
        is_active=True,
        created_at=datetime.now(UTC),
    )
    queue_item = SimpleNamespace(
        backend_task_id=tid,
        tiktok_url="https://www.tiktok.com/@shop/video/7123456789012345678",
        scheduled_at=datetime.now(UTC) + timedelta(hours=30),
        file_hash_sha256="0" * 64,
        video_size_bytes=0,
        cache_expires_at=datetime.now(UTC) - timedelta(hours=1),
        created_at=datetime.now(UTC) - timedelta(hours=2),
    )

    class _Result:
        def __init__(self, obj):
            self._obj = obj

        def scalar_one_or_none(self):
            return self._obj

    class _FakeDb:
        committed = False

        async def execute(self, stmt):
            params = stmt.compile().params
            values = set(params.values())
            if device.token_hash in values:
                return _Result(device)
            if tid in values:
                return _Result(queue_item)
            return _Result(None)

        async def commit(self) -> None:
            self.committed = True

    fake_db = _FakeDb()
    refetched_bytes = b"MP4-REFETCHED-STREAM-PAYLOAD"

    async def _fake_download(
        tiktok_url: str,
        *,
        task_id: str | None = None,
        cache_dir: Path | None = None,
    ):
        assert tiktok_url == queue_item.tiktok_url
        raw = (cache_dir or tmp_path) / f"raw_{task_id}.mp4"
        raw.write_bytes(b"raw")
        return TikTokDownloadResult(
            task_id=task_id or tid,
            tiktok_video_id="7123456789012345678",
            author="shop",
            title="Video",
            duration_sec=10,
            size_bytes=len(refetched_bytes),
            resolution="720x1280",
            raw_file_path=raw,
            file_hash_sha256="a" * 64,
        )

    async def _fake_ffmpeg(input_path: Path, output_path: Path):
        output_path.write_bytes(refetched_bytes)
        return FFmpegProcessResult(
            output_path=output_path,
            file_hash_sha256="b" * 64,
            size_bytes=len(refetched_bytes),
            duration_sec=10,
            resolution="720x1280",
            has_audio=True,
        )

    async def _fake_thumb(video_path: Path, thumbnail_dir: Path, task_id: str):
        thumbnail_dir.mkdir(parents=True, exist_ok=True)
        out = thumbnail_dir / f"{task_id}.webp"
        out.write_bytes(b"RIFF")
        return out

    monkeypatch.setattr("app.services.media_cache.download_tiktok_video", _fake_download)
    monkeypatch.setattr("app.services.media_cache.process_anti_duplicate", _fake_ffmpeg)
    monkeypatch.setattr("app.services.media_cache.extract_thumbnail", _fake_thumb)

    app = create_app()

    async def _override_db():
        yield fake_db

    app.dependency_overrides[get_db] = _override_db

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.get(
            f"/api/v1/videos/download/{tid}",
            headers={"Authorization": f"Bearer {raw_token}"},
        )
        assert resp.status_code == 200
        assert resp.content == refetched_bytes
        assert fake_db.committed is True
        assert queue_item.file_hash_sha256 == "b" * 64
        assert queue_item.video_size_bytes == len(refetched_bytes)
        assert (cache_dir / "thumbnails" / f"{tid}.webp").is_file()


async def test_cleanup_expired_cache_files_keeps_active_scheduled_items(tmp_path: Path) -> None:
    cache_dir = tmp_path / "cache"
    thumbs_dir = cache_dir / "thumbnails"
    thumbs_dir.mkdir(parents=True)

    now = datetime(2026, 6, 1, 12, 0, tzinfo=UTC)
    expired_tid = generate_task_id()
    active_tid = generate_task_id()

    expired_mp4 = cache_dir / f"{expired_tid}.mp4"
    active_mp4 = cache_dir / f"{active_tid}.mp4"
    stale_raw = cache_dir / f"raw_{expired_tid}.mp4"
    keep_thumb = thumbs_dir / f"{expired_tid}.webp"

    for p in (expired_mp4, active_mp4, stale_raw, keep_thumb):
        p.write_bytes(b"data")

    old_ts = (now - timedelta(hours=30)).timestamp()
    for p in (expired_mp4, active_mp4, stale_raw, keep_thumb):
        os.utime(p, (old_ts, old_ts))

    active_item = SimpleNamespace(
        backend_task_id=active_tid,
        status=QueueStatus.SCHEDULED,
        scheduled_at=now + timedelta(hours=12),
        cache_expires_at=now + timedelta(hours=18),
        created_at=now - timedelta(hours=30),
    )

    class _Scalars:
        def __init__(self, items):
            self._items = items

        def all(self):
            return self._items

    class _Result:
        def __init__(self, items):
            self._items = items

        def scalars(self):
            return _Scalars(self._items)

    class _FakeDb:
        async def execute(self, _stmt):
            return _Result([active_item])

    removed = await cleanup_expired_cache_files(
        cache_dir,
        db=_FakeDb(),
        now=now,
        default_ttl_hours=24,
    )
    assert removed == 2
    assert not expired_mp4.exists()
    assert not stale_raw.exists()
    assert active_mp4.is_file()
    assert keep_thumb.is_file()
