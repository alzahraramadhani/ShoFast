"""Tests for local thumbnail extraction and signed GET /api/v1/thumbnails/{task_id} endpoint."""

import asyncio
import shutil
import subprocess
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path

import pytest
from httpx import ASGITransport, AsyncClient

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.main import create_app
from app.middleware.auth import generate_device_token, hash_device_token
from app.services.ffmpeg_processor import build_thumbnail_command, extract_thumbnail
from app.services.media_signer import generate_task_id, sign_media_params


@pytest.fixture(autouse=True)
def _isolated_env(tmp_path, monkeypatch):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


def test_build_thumbnail_command_webp_and_jpeg(tmp_path: Path) -> None:
    vid = tmp_path / "sample.mp4"
    webp_out = tmp_path / "sample.webp"
    jpg_out = tmp_path / "sample.jpg"

    webp_cmd = build_thumbnail_command(vid, webp_out, seek_seconds=0.5, format_kind="webp")
    assert "-vframes" in webp_cmd
    assert "scale=480:-2" in webp_cmd
    assert "libwebp" in webp_cmd
    assert str(webp_out) == webp_cmd[-1]

    jpg_cmd = build_thumbnail_command(vid, jpg_out, seek_seconds=0.0, format_kind="jpeg")
    assert "-q:v" in jpg_cmd
    assert "4" in jpg_cmd
    assert str(jpg_out) == jpg_cmd[-1]


async def test_extract_thumbnail_webp_success_and_jpeg_fallback(
    tmp_path: Path, monkeypatch
) -> None:
    cache_dir = tmp_path / "cache"
    thumbs_dir = cache_dir / "thumbnails"
    cache_dir.mkdir(parents=True)
    vid = cache_dir / "sf_thumbtest1234567890.mp4"
    vid.write_bytes(b"video-bytes")
    tid = "sf_thumbtest1234567890"

    # 1. Direct WebP success
    class _WebpProc:
        def __init__(self, out: Path) -> None:
            self.returncode = 0
            self._out = out

        async def communicate(self) -> tuple[bytes, bytes]:
            self._out.write_bytes(b"RIFF....WEBP")
            return b"", b""

    async def _exec_webp(*cmd, **_kwargs):
        return _WebpProc(Path(cmd[-1]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _exec_webp)
    out_webp = await extract_thumbnail(vid, thumbs_dir, tid, allowed_dir=cache_dir)
    assert out_webp.name == f"{tid}.webp"
    assert out_webp.read_bytes() == b"RIFF....WEBP"

    # 2. WebP fails, JPEG fallback succeeds
    class _FallbackProc:
        def __init__(self, out: Path) -> None:
            self._out = out
            self.returncode = 0 if out.suffix == ".jpg" else 1

        async def communicate(self) -> tuple[bytes, bytes]:
            if self.returncode == 0:
                self._out.write_bytes(b"\xff\xd8\xff\xe0JPEG")
            return b"", b""

    async def _exec_fallback(*cmd, **_kwargs):
        return _FallbackProc(Path(cmd[-1]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _exec_fallback)
    tid2 = "sf_thumbjpegfallback123"
    out_jpg = await extract_thumbnail(vid, thumbs_dir, tid2, allowed_dir=cache_dir)
    assert out_jpg.name == f"{tid2}.jpg"
    assert out_jpg.read_bytes() == b"\xff\xd8\xff\xe0JPEG"


async def test_extract_thumbnail_rejects_traversal_task_id(tmp_path: Path) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    vid = cache_dir / "valid.mp4"
    vid.write_bytes(b"mp4")

    with pytest.raises(AppError) as exc_info:
        await extract_thumbnail(
            vid,
            cache_dir / "thumbnails",
            "../../etc/passwd",
            allowed_dir=cache_dir,
        )
    assert exc_info.value.code == ErrorCode.TASK_ID_INVALID
    assert exc_info.value.status_code == 400


async def test_get_thumbnail_endpoint_signed_url_bearer_and_security_guards(
    tmp_path: Path,
) -> None:
    thumbs_dir = tmp_path / "cache" / "thumbnails"
    thumbs_dir.mkdir(parents=True)

    tid_webp = generate_task_id()
    webp_bytes = b"RIFF-fake-webp-bytes"
    (thumbs_dir / f"{tid_webp}.webp").write_bytes(webp_bytes)

    tid_jpg = generate_task_id()
    jpg_bytes = b"\xff\xd8\xff\xe0fake-jpeg-bytes"
    (thumbs_dir / f"{tid_jpg}.jpg").write_bytes(jpg_bytes)

    tid_missing = generate_task_id()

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

    class _Result:
        def __init__(self, obj):
            self._obj = obj

        def scalar_one_or_none(self):
            return self._obj

    class _FakeDb:
        async def execute(self, stmt):
            params = stmt.compile().params
            token_hash = next(iter(params.values()), None)
            if token_hash == device.token_hash:
                return _Result(device)
            return _Result(None)

        async def commit(self) -> None:
            return None

    app = create_app()

    async def _override_db():
        yield _FakeDb()

    app.dependency_overrides[get_db] = _override_db

    now = int(time.time())
    exp_webp, sig_webp = sign_media_params(tid_webp, "thumbnail", ttl_seconds=120, now=now)
    exp_jpg, sig_jpg = sign_media_params(tid_jpg, "thumbnail", ttl_seconds=120, now=now)
    exp_missing, sig_missing = sign_media_params(
        tid_missing, "thumbnail", ttl_seconds=120, now=now
    )
    exp_cross, sig_cross = sign_media_params(tid_webp, "video", ttl_seconds=120, now=now)
    exp_old, sig_old = sign_media_params(tid_webp, "thumbnail", ttl_seconds=10, now=now - 100)

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        ok_webp = await client.get(
            f"/api/v1/thumbnails/{tid_webp}?exp={exp_webp}&sig={sig_webp}"
        )
        ok_jpg = await client.get(
            f"/api/v1/thumbnails/{tid_jpg}?exp={exp_jpg}&sig={sig_jpg}"
        )
        ok_bearer = await client.get(
            f"/api/v1/thumbnails/{tid_webp}",
            headers={"Authorization": f"Bearer {raw_token}"},
        )
        cross_kind = await client.get(
            f"/api/v1/thumbnails/{tid_webp}?exp={exp_cross}&sig={sig_cross}"
        )
        expired = await client.get(
            f"/api/v1/thumbnails/{tid_webp}?exp={exp_old}&sig={sig_old}"
        )
        no_auth = await client.get(f"/api/v1/thumbnails/{tid_webp}")
        bad_id = await client.get("/api/v1/thumbnails/short")
        missing = await client.get(
            f"/api/v1/thumbnails/{tid_missing}?exp={exp_missing}&sig={sig_missing}"
        )

    assert ok_webp.status_code == 200
    assert ok_webp.headers["content-type"].startswith("image/webp")
    assert ok_webp.headers["cache-control"] == "private, max-age=86400"
    assert ok_webp.content == webp_bytes

    assert ok_jpg.status_code == 200
    assert ok_jpg.headers["content-type"].startswith("image/jpeg")
    assert ok_jpg.content == jpg_bytes

    assert ok_bearer.status_code == 200
    assert ok_bearer.content == webp_bytes

    assert cross_kind.status_code == 401
    assert cross_kind.json()["error"]["code"] == "INVALID_MEDIA_SIGNATURE"

    assert expired.status_code == 401
    assert expired.json()["error"]["code"] == "MEDIA_SIGNATURE_EXPIRED"

    assert no_auth.status_code == 401
    assert no_auth.json()["error"]["code"] == "UNAUTHORIZED"

    assert bad_id.status_code == 400
    assert bad_id.json()["error"]["code"] == "TASK_ID_INVALID"

    assert missing.status_code == 404
    assert missing.json()["error"]["code"] == "NOT_FOUND"


async def test_live_ffmpeg_extract_thumbnail_from_synthetic_video(tmp_path: Path) -> None:
    if not shutil.which("ffmpeg"):
        pytest.skip("ffmpeg not installed locally; runs live in Docker and CI.")

    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    tid = generate_task_id()
    vid = cache_dir / f"{tid}.mp4"
    subprocess.run(
        [
            "ffmpeg",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=1.5:size=320x480:rate=30",
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
            str(vid),
        ],
        check=True,
        capture_output=True,
    )

    thumb = await extract_thumbnail(vid, cache_dir / "thumbnails", tid, allowed_dir=cache_dir)
    assert thumb.is_file()
    assert thumb.stat().st_size > 100
    assert thumb.suffix in {".webp", ".jpg"}
