"""Unit and router tests for async yt-dlp TikTok downloader and duplicate detection."""

import asyncio
import hashlib
import json
import uuid
from datetime import UTC, datetime
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
from httpx import ASGITransport, AsyncClient

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.main import create_app
from app.middleware.auth import get_current_device
from app.middleware.security import reset_rate_limiter
from app.routers import tiktok as tiktok_router
from app.services import tiktok_downloader
from app.services.media_signer import verify_signed_media_params
from app.services.tiktok_downloader import (
    TIKTOK_ALLOWED_EXTRACTORS,
    TikTokDownloadResult,
    _validate_public_https_media_url,
    build_ytdlp_command,
    check_duplicate_tiktok_video,
    download_tiktok_video,
)


async def _public_resolver(_hostname: str, _port: int) -> list[str]:
    return ["93.184.216.34"]


@pytest.fixture(autouse=True)
def _isolated_env(tmp_path, monkeypatch):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    reset_rate_limiter()
    yield
    get_settings.cache_clear()
    reset_rate_limiter()


def test_build_ytdlp_command_contains_security_flags_and_optional_proxy(tmp_path: Path) -> None:
    out_path = tmp_path / "sf_1234.raw.mp4"
    cmd_no_proxy = build_ytdlp_command(
        validated_url="https://vt.tiktok.com/ZS2x9qLM7/",
        output_path=out_path,
        max_filesize_mb=150,
    )
    assert "--no-config" in cmd_no_proxy
    assert "--no-exec" in cmd_no_proxy
    assert "--no-playlist" in cmd_no_proxy
    assert "--use-extractors" in cmd_no_proxy
    assert TIKTOK_ALLOWED_EXTRACTORS == "TikTok,vm.tiktok"
    idx = cmd_no_proxy.index("--use-extractors")
    assert cmd_no_proxy[idx + 1] == TIKTOK_ALLOWED_EXTRACTORS
    assert "--format" in cmd_no_proxy
    fmt_idx = cmd_no_proxy.index("--format")
    assert "format_id!=download" in cmd_no_proxy[fmt_idx + 1]
    assert "--max-filesize" in cmd_no_proxy
    assert "150M" in cmd_no_proxy
    assert "--proxy" not in cmd_no_proxy
    assert cmd_no_proxy[-2:] == ["--", "https://vt.tiktok.com/ZS2x9qLM7/"]

    cmd_with_proxy = build_ytdlp_command(
        validated_url="https://vt.tiktok.com/ZS2x9qLM7/",
        output_path=out_path,
        max_filesize_mb=100,
        proxy="http://127.0.0.1:8888",
    )
    p_idx = cmd_with_proxy.index("--proxy")
    assert cmd_with_proxy[p_idx + 1] == "http://127.0.0.1:8888"


async def test_download_blocks_ssrf_before_spawning_subprocess(tmp_path: Path, monkeypatch) -> None:
    called = False

    async def _fail_spawn(*_args, **_kwargs):
        nonlocal called
        called = True
        raise AssertionError("Subprocess must never be spawned for SSRF target")

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fail_spawn)

    with pytest.raises(AppError) as exc_info:
        await download_tiktok_video(
            "http://169.254.169.254/latest/meta-data/",
            cache_dir=tmp_path,
        )

    assert exc_info.value.code == ErrorCode.SSRF_BLOCKED
    assert called is False


async def test_download_tiktok_success_parses_metadata_and_sha256(
    tmp_path: Path, monkeypatch
) -> None:
    payload_bytes = b"fake-mp4-video-stream-bytes"
    expected_sha256 = hashlib.sha256(payload_bytes).hexdigest()

    class _FakeProc:
        def __init__(self, out_file: Path) -> None:
            self.returncode = 0
            self._out_file = out_file

        async def communicate(self) -> tuple[bytes, bytes]:
            self._out_file.write_bytes(payload_bytes)
            meta = json.dumps(
                {
                    "id": "7384910293847561",
                    "uploader": "glowup.skincare",
                    "title": "Viral Skincare Glowing Fast Review",
                    "duration": 31.7,
                    "width": 1080,
                    "height": 1920,
                }
            ).encode("utf-8")
            return meta + b"\n", b""

    async def _fake_exec(*cmd, **_kwargs):
        out_idx = list(cmd).index("-o") + 1
        return _FakeProc(Path(cmd[out_idx]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    res = await download_tiktok_video(
        "https://vt.tiktok.com/ZS2x9qLM7/",
        task_id="sf_0123456789abcdef0123456789abcdef",
        cache_dir=tmp_path,
        resolver=_public_resolver,
    )

    assert res.task_id == "sf_0123456789abcdef0123456789abcdef"
    assert res.tiktok_video_id == "7384910293847561"
    assert res.author == "@glowup.skincare"
    assert res.title == "Viral Skincare Glowing Fast Review"
    assert res.duration_sec == 32
    assert res.size_bytes == len(payload_bytes)
    assert res.resolution == "1080x1920"
    assert res.file_hash_sha256 == expected_sha256
    assert res.raw_file_path.is_file()


async def test_download_tiktok_timeout_kills_process_and_cleans_partials(
    tmp_path: Path, monkeypatch
) -> None:
    tid = "sf_11112222333344445555666677778888"

    class _HangingProc:
        def __init__(self, out_file: Path) -> None:
            self.returncode = None
            self.killed = False
            self._out_file = out_file

        async def communicate(self) -> tuple[bytes, bytes]:
            self._out_file.write_bytes(b"partial-chunk")
            await asyncio.sleep(5)
            return b"", b""

        def kill(self) -> None:
            self.killed = True

        async def wait(self) -> int:
            return -9

    created_proc: list[_HangingProc] = []

    async def _fake_exec(*cmd, **_kwargs):
        out_idx = list(cmd).index("-o") + 1
        proc = _HangingProc(Path(cmd[out_idx]))
        created_proc.append(proc)
        return proc

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    with pytest.raises(AppError) as exc_info:
        await download_tiktok_video(
            "https://vt.tiktok.com/ZS2x9qLM7/",
            task_id=tid,
            cache_dir=tmp_path,
            timeout_seconds=0.05,  # type: ignore[arg-type]
            resolver=_public_resolver,
        )

    assert exc_info.value.code == ErrorCode.TIKTOK_FETCH_FAILED
    assert exc_info.value.status_code == 504
    assert created_proc[0].killed is True
    assert list(tmp_path.glob(f"{tid}.raw*")) == []


async def test_download_tiktok_nonzero_exit_raises_502_and_cleans_partials(
    tmp_path: Path, monkeypatch
) -> None:
    tid = "sf_aaaabbbbccccddddeeeeffff00001111"

    class _FailProc:
        def __init__(self, out_file: Path) -> None:
            self.returncode = 1
            self._out_file = out_file

        async def communicate(self) -> tuple[bytes, bytes]:
            self._out_file.write_bytes(b"corrupt")
            return b"", b"ERROR: Private video"

    async def _fake_exec(*cmd, **_kwargs):
        out_idx = list(cmd).index("-o") + 1
        return _FailProc(Path(cmd[out_idx]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    with pytest.raises(AppError) as exc_info:
        await download_tiktok_video(
            "https://vt.tiktok.com/ZS2x9qLM7/",
            task_id=tid,
            cache_dir=tmp_path,
            resolver=_public_resolver,
        )

    assert exc_info.value.code == ErrorCode.TIKTOK_FETCH_FAILED
    assert exc_info.value.status_code == 502
    assert list(tmp_path.glob(f"{tid}.raw*")) == []


@pytest.mark.parametrize(
    ("stderr_bytes", "expected_snippet"),
    [
        (
            b"ERROR: Unsupported URL: https://www.tiktok.com/@user/photo/7687025050498632978",
            "foto/slideshow",
        ),
        (
            b"ERROR: [TikTok] 7699546827682532628: Requested format is not available.",
            "Iklan/TikTok Shop",
        ),
    ],
)
async def test_download_tiktok_photo_and_ad_format_errors_return_422(
    tmp_path: Path,
    monkeypatch,
    stderr_bytes: bytes,
    expected_snippet: str,
) -> None:
    tid = "sf_bbbbccccddddeeeeffff000011112222"

    class _FailProc:
        def __init__(self, out_file: Path) -> None:
            self.returncode = 1
            self._out_file = out_file

        async def communicate(self) -> tuple[bytes, bytes]:
            self._out_file.write_bytes(b"corrupt")
            return b"", stderr_bytes

    async def _fake_exec(*cmd, **_kwargs):
        out_idx = list(cmd).index("-o") + 1
        return _FailProc(Path(cmd[out_idx]))

    async def _no_fallback(*_args, **_kwargs):
        return None

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)
    monkeypatch.setattr(tiktok_downloader, "_download_via_tikwm_fallback", _no_fallback)

    with pytest.raises(AppError) as exc_info:
        await download_tiktok_video(
            "https://vt.tiktok.com/ZS2x9qLM7/",
            task_id=tid,
            cache_dir=tmp_path,
            resolver=_public_resolver,
        )

    assert exc_info.value.code == ErrorCode.TIKTOK_FETCH_FAILED
    assert exc_info.value.status_code == 422
    assert expected_snippet in exc_info.value.message
    assert list(tmp_path.glob(f"{tid}.raw*")) == []


async def test_download_tiktok_uses_tikwm_fallback_when_ytdlp_reports_format_unavailable(
    tmp_path: Path,
    monkeypatch,
) -> None:
    tid = "sf_ccccddddeeeeffff0000111122223333"
    out_file = tmp_path / f"{tid}.raw.mp4"
    expected_result = TikTokDownloadResult(
        task_id=tid,
        tiktok_video_id="7693221008311962900",
        author="@bluesmurph_id",
        title="Baju Polkadot Review",
        duration_sec=10,
        size_bytes=123456,
        resolution="unknown",
        raw_file_path=out_file,
        file_hash_sha256="a" * 64,
    )

    class _FailProc:
        def __init__(self, path: Path) -> None:
            self.returncode = 1
            self._path = path

        async def communicate(self) -> tuple[bytes, bytes]:
            self._path.write_bytes(b"corrupt")
            return b"", b"ERROR: [TikTok] 7693221008311962900: Requested format is not available."

    async def _fake_exec(*cmd, **_kwargs):
        out_idx = list(cmd).index("-o") + 1
        return _FailProc(Path(cmd[out_idx]))

    async def _fake_fallback(validated_url: str, **_kwargs):
        assert validated_url == "https://vt.tiktok.com/ZSGucbqm8/"
        out_file.write_bytes(b"clean-fallback-mp4")
        return expected_result

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)
    monkeypatch.setattr(tiktok_downloader, "_download_via_tikwm_fallback", _fake_fallback)

    result = await download_tiktok_video(
        "https://vt.tiktok.com/ZSGucbqm8/",
        task_id=tid,
        cache_dir=tmp_path,
        resolver=_public_resolver,
    )
    assert result == expected_result


async def test_validate_public_https_media_url_blocks_ssrf_and_foreign_hosts() -> None:
    ok = await _validate_public_https_media_url(
        "https://v16-notes.tiktokcdn-us.com/video.mp4",
        resolver=_public_resolver,
    )
    assert ok == "https://v16-notes.tiktokcdn-us.com/video.mp4"

    for bad_url in (
        "http://v16-notes.tiktokcdn-us.com/video.mp4",
        "https://evil.com/video.mp4",
        "https://user:pass@v16-notes.tiktokcdn-us.com/video.mp4",
    ):
        with pytest.raises(AppError) as exc_info:
            await _validate_public_https_media_url(bad_url, resolver=_public_resolver)
        assert exc_info.value.code == ErrorCode.SSRF_BLOCKED

    async def _private_resolver(_host: str, _port: int) -> list[str]:
        return ["169.254.169.254"]

    with pytest.raises(AppError) as exc_info:
        await _validate_public_https_media_url(
            "https://v16-notes.tiktokcdn-us.com/video.mp4",
            resolver=_private_resolver,
        )
    assert exc_info.value.code == ErrorCode.SSRF_BLOCKED


async def test_check_duplicate_tiktok_video_scoped_per_device() -> None:
    class _Result:
        def __init__(self, value):
            self._value = value

        def scalar_one_or_none(self):
            return self._value

    class _FakeDb:
        def __init__(self, existing_id):
            self.existing_id = existing_id
            self.executed = False

        async def execute(self, _stmt):
            self.executed = True
            return _Result(self.existing_id)

    dev_id = uuid.uuid4()
    db_none = _FakeDb(None)
    assert await check_duplicate_tiktok_video(db_none, dev_id, None) is False  # type: ignore[arg-type]
    assert db_none.executed is False

    assert await check_duplicate_tiktok_video(db_none, dev_id, "7384910293847561") is False  # type: ignore[arg-type]
    assert db_none.executed is True

    db_hit = _FakeDb(uuid.uuid4())
    assert await check_duplicate_tiktok_video(db_hit, dev_id, "7384910293847561") is True  # type: ignore[arg-type]


async def test_tiktok_fetch_endpoint_returns_signed_urls_and_duplicate_flag(
    tmp_path: Path, monkeypatch
) -> None:
    now = datetime.now(UTC)
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash="c" * 64,
        is_active=True,
        created_at=now,
    )
    tid = "sf_99998888777766665555444433332222"
    raw_file = tmp_path / "cache" / f"{tid}.raw.mp4"
    raw_file.parent.mkdir(parents=True, exist_ok=True)
    raw_bytes = b"clean-tiktok-mp4"
    raw_file.write_bytes(raw_bytes)
    digest = tiktok_downloader.compute_file_sha256(raw_file)

    async def _fake_download(url: str, **_kwargs) -> TikTokDownloadResult:
        assert url == "https://vt.tiktok.com/ZS2x9qLM7/"
        return TikTokDownloadResult(
            task_id=tid,
            tiktok_video_id="7384910293847561",
            author="@glowup.skincare",
            title="Serum Acne Review",
            duration_sec=28,
            size_bytes=len(raw_bytes),
            resolution="1080x1920",
            raw_file_path=raw_file,
            file_hash_sha256=digest,
        )

    async def _fake_finalize(
        raw_path: Path, final_mp4_path: Path, _task_id: str
    ) -> tuple[Path, str]:
        final_mp4_path.parent.mkdir(parents=True, exist_ok=True)
        raw_path.replace(final_mp4_path)
        return final_mp4_path, digest

    async def _fake_dup(*_args, **_kwargs) -> bool:
        return True

    monkeypatch.setattr(tiktok_router, "download_tiktok_video", _fake_download)
    monkeypatch.setattr(tiktok_router, "_finalize_media_artifact", _fake_finalize)
    monkeypatch.setattr(tiktok_router, "check_duplicate_tiktok_video", _fake_dup)

    app = create_app()

    async def _override_device() -> Device:
        return device

    class _FakeDb:
        pass

    async def _override_db():
        yield _FakeDb()

    app.dependency_overrides[get_current_device] = _override_device
    app.dependency_overrides[get_db] = _override_db

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.post(
            "/api/v1/tiktok/fetch",
            json={"tiktok_url": "https://vt.tiktok.com/ZS2x9qLM7/"},
        )

    assert resp.status_code == 200
    body = resp.json()
    assert body["task_id"] == tid
    assert body["is_duplicate_warning"] is True
    assert body["file_hash_sha256"] == digest
    assert (tmp_path / "cache" / f"{tid}.mp4").is_file()

    dl_qs = parse_qs(urlsplit(body["download_url"]).query)
    verify_signed_media_params(tid, "video", int(dl_qs["exp"][0]), dl_qs["sig"][0])

    th_qs = parse_qs(urlsplit(body["thumbnail_url"]).query)
    verify_signed_media_params(tid, "thumbnail", int(th_qs["exp"][0]), th_qs["sig"][0])
