"""Unit, concurrency, timeout, and live synthetic-video tests for ffmpeg_processor."""

import asyncio
import json
import random
import shutil
import subprocess
from pathlib import Path

import pytest

from app.config import get_settings
from app.errors import AppError, ErrorCode
from app.services.ffmpeg_processor import (
    MediaProbeResult,
    build_ffmpeg_command,
    probe_media,
    process_anti_duplicate,
)


@pytest.fixture(autouse=True)
def _isolated_env(tmp_path, monkeypatch):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("MAX_CONCURRENT_FFMPEG", "1")
    monkeypatch.setenv("FFMPEG_TIMEOUT_SECONDS", "30")
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


def test_build_ffmpeg_command_strips_metadata_and_avoids_atempo(tmp_path: Path) -> None:
    inp = tmp_path / "in.raw.mp4"
    out = tmp_path / "out.tmp.mp4"

    cmd_audio = build_ffmpeg_command(inp, out, has_audio=True, rng=random.Random(42))
    joined_audio = " ".join(cmd_audio)
    assert "-map_metadata -1" in joined_audio
    assert "-map_chapters -1" in joined_audio
    assert "-pix_fmt yuv420p" in joined_audio
    assert "atempo" not in joined_audio
    assert "volume=" in joined_audio
    assert "equalizer=" in joined_audio
    assert "-map 0:a:0?" in joined_audio

    cmd_silent = build_ffmpeg_command(inp, out, has_audio=False, rng=random.Random(42))
    joined_silent = " ".join(cmd_silent)
    assert "-map 0:a:0?" not in joined_silent
    assert "-af" not in cmd_silent
    assert "atempo" not in joined_silent


async def test_probe_media_parses_streams_and_rejects_invalid_inputs(
    tmp_path: Path, monkeypatch
) -> None:
    sample = tmp_path / "video.mp4"
    sample.write_bytes(b"mp4")

    def _make_exec(payload: dict):
        class _Proc:
            returncode = 0

            async def communicate(self) -> tuple[bytes, bytes]:
                return json.dumps(payload).encode("utf-8"), b""

        async def _exec(*_cmd, **_kwargs):
            return _Proc()

        return _exec

    # 1. Valid video + audio
    monkeypatch.setattr(
        asyncio,
        "create_subprocess_exec",
        _make_exec(
            {
                "streams": [
                    {
                        "codec_type": "video",
                        "width": 1080,
                        "height": 1920,
                        "pix_fmt": "yuv420p",
                        "duration": "15.2",
                    },
                    {"codec_type": "audio", "codec_name": "aac"},
                ],
                "format": {"duration": "15.2"},
            }
        ),
    )
    res_av = await probe_media(sample)
    assert res_av.has_video is True
    assert res_av.has_audio is True
    assert res_av.width == 1080
    assert res_av.height == 1920

    # 2. Valid silent video
    monkeypatch.setattr(
        asyncio,
        "create_subprocess_exec",
        _make_exec(
            {
                "streams": [
                    {"codec_type": "video", "width": 720, "height": 1280, "duration": "10.0"}
                ]
            }
        ),
    )
    res_silent = await probe_media(sample)
    assert res_silent.has_audio is False

    # 3. Audio-only rejected
    monkeypatch.setattr(
        asyncio,
        "create_subprocess_exec",
        _make_exec({"streams": [{"codec_type": "audio"}]}),
    )
    with pytest.raises(AppError) as no_vid:
        await probe_media(sample)
    assert no_vid.value.code == ErrorCode.FFMPEG_FAILED
    assert no_vid.value.status_code == 502

    # 4. Oversized duration > 600s rejected
    monkeypatch.setattr(
        asyncio,
        "create_subprocess_exec",
        _make_exec(
            {
                "streams": [
                    {"codec_type": "video", "width": 1080, "height": 1920, "duration": "605.0"}
                ]
            }
        ),
    )
    with pytest.raises(AppError) as too_long:
        await probe_media(sample)
    assert too_long.value.code == ErrorCode.FFMPEG_FAILED


async def test_process_anti_duplicate_enforces_semaphore_concurrency(
    tmp_path: Path, monkeypatch
) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()

    async def _fake_probe(_path: Path, **_kwargs) -> MediaProbeResult:
        return MediaProbeResult(True, True, 5.0, 1080, 1920, "yuv420p")

    monkeypatch.setattr("app.services.ffmpeg_processor.probe_media", _fake_probe)

    active = 0
    peak = 0

    class _FakeFFmpegProc:
        def __init__(self, tmp_out: Path) -> None:
            self.returncode = 0
            self._tmp_out = tmp_out

        async def communicate(self) -> tuple[bytes, bytes]:
            nonlocal active, peak
            active += 1
            peak = max(peak, active)
            await asyncio.sleep(0.05)
            self._tmp_out.write_bytes(b"processed-mp4-" + self._tmp_out.name.encode("utf-8"))
            active -= 1
            return b"", b""

    async def _fake_exec(*cmd, **_kwargs):
        return _FakeFFmpegProc(Path(cmd[-1]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    tasks = []
    for idx in range(3):
        inp = cache_dir / f"sf_{idx}.raw.mp4"
        inp.write_bytes(b"raw")
        out = cache_dir / f"sf_{idx}.mp4"
        tasks.append(
            process_anti_duplicate(inp, out, allowed_dir=cache_dir, max_concurrent=1)
        )

    results = await asyncio.gather(*tasks)
    assert peak == 1
    assert all(r.output_path.is_file() for r in results)


async def test_process_anti_duplicate_timeout_kills_process_and_cleans_temp(
    tmp_path: Path, monkeypatch
) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    inp = cache_dir / "sf_timeout.raw.mp4"
    inp.write_bytes(b"raw")
    out = cache_dir / "sf_timeout.mp4"

    async def _fake_probe(_path: Path, **_kwargs) -> MediaProbeResult:
        return MediaProbeResult(True, True, 5.0, 1080, 1920, "yuv420p")

    monkeypatch.setattr("app.services.ffmpeg_processor.probe_media", _fake_probe)

    created: list[object] = []

    class _HangProc:
        def __init__(self, tmp_out: Path) -> None:
            self.returncode = None
            self.killed = False
            self._tmp_out = tmp_out

        async def communicate(self) -> tuple[bytes, bytes]:
            self._tmp_out.write_bytes(b"partial")
            await asyncio.sleep(5)
            return b"", b""

        def kill(self) -> None:
            self.killed = True

        async def wait(self) -> int:
            return -9

    async def _fake_exec(*cmd, **_kwargs):
        proc = _HangProc(Path(cmd[-1]))
        created.append(proc)
        return proc

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    with pytest.raises(AppError) as exc_info:
        await process_anti_duplicate(
            inp, out, allowed_dir=cache_dir, max_concurrent=1, timeout_seconds=0.05
        )

    assert exc_info.value.code == ErrorCode.FFMPEG_TIMEOUT
    assert exc_info.value.status_code == 504
    assert created[0].killed is True  # type: ignore[attr-defined]
    assert list(cache_dir.glob("*.tmp.mp4")) == []
    assert not out.exists()


async def test_process_anti_duplicate_nonzero_exit_raises_502_and_cleans_temp(
    tmp_path: Path, monkeypatch
) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    inp = cache_dir / "sf_fail.raw.mp4"
    inp.write_bytes(b"raw")
    out = cache_dir / "sf_fail.mp4"

    async def _fake_probe(_path: Path, **_kwargs) -> MediaProbeResult:
        return MediaProbeResult(True, True, 5.0, 1080, 1920, "yuv420p")

    monkeypatch.setattr("app.services.ffmpeg_processor.probe_media", _fake_probe)

    class _FailProc:
        def __init__(self, tmp_out: Path) -> None:
            self.returncode = 1
            self._tmp_out = tmp_out

        async def communicate(self) -> tuple[bytes, bytes]:
            self._tmp_out.write_bytes(b"broken")
            return b"", b"Conversion failed"

    async def _fake_exec(*cmd, **_kwargs):
        return _FailProc(Path(cmd[-1]))

    monkeypatch.setattr(asyncio, "create_subprocess_exec", _fake_exec)

    with pytest.raises(AppError) as exc_info:
        await process_anti_duplicate(inp, out, allowed_dir=cache_dir, max_concurrent=1)

    assert exc_info.value.code == ErrorCode.FFMPEG_FAILED
    assert exc_info.value.status_code == 502
    assert list(cache_dir.glob("*.tmp.mp4")) == []
    assert not out.exists()


async def test_process_anti_duplicate_rejects_path_outside_allowed_dir(tmp_path: Path) -> None:
    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    outside = tmp_path / "outside.raw.mp4"
    outside.write_bytes(b"raw")

    with pytest.raises(AppError) as exc_info:
        await process_anti_duplicate(
            outside,
            cache_dir / "out.mp4",
            allowed_dir=cache_dir,
        )
    assert exc_info.value.code == ErrorCode.TASK_ID_INVALID
    assert exc_info.value.status_code == 400


def _ffprobe_json(path: Path) -> dict:
    proc = subprocess.run(
        [
            "ffprobe",
            "-v",
            "quiet",
            "-print_format",
            "json",
            "-show_streams",
            "-show_format",
            str(path),
        ],
        check=True,
        capture_output=True,
    )
    return json.loads(proc.stdout.decode("utf-8"))


async def test_live_ffmpeg_synthetic_video_with_audio_zero_drift_and_unique_hashes(
    tmp_path: Path,
) -> None:
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        pytest.skip("ffmpeg/ffprobe not installed locally; runs live in Docker and CI.")

    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    raw = cache_dir / "synthetic_tiktok.raw.mp4"

    subprocess.run(
        [
            "ffmpeg",
            "-y",
            "-f",
            "lavfi",
            "-i",
            "testsrc=duration=2:size=320x480:rate=30",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-metadata",
            "comment=TikTokWatermarkFingerprint",
            "-metadata",
            "artist=@tiktok_creator",
            "-c:v",
            "libx264",
            "-pix_fmt",
            "yuv420p",
            "-c:a",
            "aac",
            str(raw),
        ],
        check=True,
        capture_output=True,
    )

    out1 = cache_dir / "out1.mp4"
    out2 = cache_dir / "out2.mp4"
    res1 = await process_anti_duplicate(raw, out1, allowed_dir=cache_dir)
    res2 = await process_anti_duplicate(raw, out2, allowed_dir=cache_dir)

    assert res1.has_audio is True
    assert res1.file_hash_sha256 != res2.file_hash_sha256

    meta1 = _ffprobe_json(out1)
    tags = meta1.get("format", {}).get("tags", {})
    assert "comment" not in tags
    assert "artist" not in tags

    v_stream = next(s for s in meta1["streams"] if s["codec_type"] == "video")
    a_stream = next(s for s in meta1["streams"] if s["codec_type"] == "audio")
    assert v_stream["pix_fmt"] == "yuv420p"
    assert abs(float(v_stream["duration"]) - float(a_stream["duration"])) < 0.05


async def test_live_ffmpeg_synthetic_silent_video_without_audio(tmp_path: Path) -> None:
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        pytest.skip("ffmpeg/ffprobe not installed locally; runs live in Docker and CI.")

    cache_dir = tmp_path / "cache"
    cache_dir.mkdir()
    raw = cache_dir / "silent.raw.mp4"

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
            str(raw),
        ],
        check=True,
        capture_output=True,
    )

    out = cache_dir / "silent_out.mp4"
    res = await process_anti_duplicate(raw, out, allowed_dir=cache_dir)
    assert res.has_audio is False
    assert out.is_file()
