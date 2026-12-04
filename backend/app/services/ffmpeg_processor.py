"""Async zero-drift FFmpeg anti-duplicate pipeline with ffprobe and concurrency semaphore."""

import asyncio
import json
import logging
import random
from dataclasses import dataclass
from pathlib import Path
from typing import Literal
from weakref import WeakKeyDictionary

from app.config import get_settings
from app.errors import AppError, ErrorCode
from app.services.media_signer import validate_task_id
from app.services.tiktok_downloader import compute_file_sha256

ThumbnailFormat = Literal["webp", "jpeg"]

logger = logging.getLogger(__name__)

_semaphores: WeakKeyDictionary[asyncio.AbstractEventLoop, dict[int, asyncio.Semaphore]] = (
    WeakKeyDictionary()
)


@dataclass(frozen=True)
class MediaProbeResult:
    """Stream and duration metadata extracted via ffprobe."""

    has_video: bool
    has_audio: bool
    duration_sec: float
    width: int
    height: int
    pix_fmt: str


@dataclass(frozen=True)
class FFmpegProcessResult:
    """Output file metadata and cryptographic hash after anti-duplicate processing."""

    output_path: Path
    file_hash_sha256: str
    size_bytes: int
    duration_sec: int
    resolution: str
    has_audio: bool


def get_ffmpeg_semaphore(max_concurrent: int) -> asyncio.Semaphore:
    """Return an asyncio.Semaphore scoped to the currently running event loop."""
    loop = asyncio.get_running_loop()
    per_loop = _semaphores.setdefault(loop, {})
    if max_concurrent not in per_loop:
        per_loop[max_concurrent] = asyncio.Semaphore(max_concurrent)
    return per_loop[max_concurrent]


async def probe_media(
    input_path: Path,
    *,
    timeout_seconds: float = 20.0,
    max_duration_seconds: int = 600,
) -> MediaProbeResult:
    """Inspect media streams and duration with ffprobe before running FFmpeg."""
    cmd = [
        "ffprobe",
        "-v",
        "quiet",
        "-print_format",
        "json",
        "-show_streams",
        "-show_format",
        str(input_path),
    ]
    try:
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
    except FileNotFoundError as exc:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="ffprobe binary is unavailable.",
            status_code=502,
        ) from exc

    try:
        stdout_bytes, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout_seconds)
    except TimeoutError as exc:
        proc.kill()
        await proc.wait()
        raise AppError(
            code=ErrorCode.FFMPEG_TIMEOUT,
            message="ffprobe inspection timed out.",
            status_code=504,
        ) from exc

    if proc.returncode != 0:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="ffprobe failed to inspect media file.",
            status_code=502,
        )

    try:
        payload = json.loads(stdout_bytes.decode("utf-8", errors="ignore"))
    except json.JSONDecodeError as exc:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="ffprobe returned invalid metadata.",
            status_code=502,
        ) from exc

    streams = payload.get("streams") or []
    fmt = payload.get("format") or {}

    video_stream = next((s for s in streams if s.get("codec_type") == "video"), None)
    has_audio = any(s.get("codec_type") == "audio" for s in streams)
    if video_stream is None:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="Input media has no video stream.",
            status_code=502,
        )

    width = int(video_stream.get("width") or 0)
    height = int(video_stream.get("height") or 0)
    if width < 16 or height < 16:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="Video dimensions are invalid or too small.",
            status_code=502,
        )

    raw_dur = video_stream.get("duration") or fmt.get("duration") or 0
    try:
        duration_sec = float(raw_dur)
    except (TypeError, ValueError):
        duration_sec = 0.0

    if duration_sec > max_duration_seconds:
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="Video duration exceeds maximum allowed length.",
            status_code=502,
        )

    pix_fmt = str(video_stream.get("pix_fmt") or "unknown")
    return MediaProbeResult(
        has_video=True,
        has_audio=has_audio,
        duration_sec=max(0.0, duration_sec),
        width=width,
        height=height,
        pix_fmt=pix_fmt,
    )


def build_ffmpeg_command(
    input_path: Path,
    output_path: Path,
    *,
    has_audio: bool,
    rng: random.Random | None = None,
) -> list[str]:
    """Build zero-drift anti-duplicate FFmpeg arguments (metadata stripped, no atempo)."""
    r = rng or random.SystemRandom()
    gamma_shift = round(r.uniform(0.99, 1.02), 3)
    contrast_shift = round(r.uniform(0.99, 1.02), 3)
    crf_value = r.choice([21, 22, 23])
    volume_jitter = round(r.uniform(0.985, 1.015), 3)
    eq_gain = round(r.uniform(-0.4, 0.4), 2)

    vf_filter = (
        "crop=trunc(iw/2)*2-2:trunc(ih/2)*2-2:1:1,"
        "pad=trunc(iw/2)*2:trunc(ih/2)*2:1:1:color=black,"
        f"eq=gamma={gamma_shift}:contrast={contrast_shift},"
        "format=yuv420p"
    )

    cmd = [
        "ffmpeg",
        "-y",
        "-i",
        str(input_path),
        "-map_metadata",
        "-1",
        "-map_chapters",
        "-1",
        "-map",
        "0:v:0",
    ]
    if has_audio:
        cmd.extend(["-map", "0:a:0?"])

    cmd.extend(
        [
            "-vf",
            vf_filter,
            "-c:v",
            "libx264",
            "-preset",
            "fast",
            "-crf",
            str(crf_value),
            "-pix_fmt",
            "yuv420p",
            "-threads",
            "2",
        ]
    )

    if has_audio:
        # Zero-drift audio mutation: alter waveform fingerprint without changing duration.
        af_filter = f"volume={volume_jitter},equalizer=f=1000:t=q:w=1:g={eq_gain}"
        cmd.extend(["-af", af_filter, "-c:a", "aac", "-b:a", "128k"])

    cmd.extend(["-movflags", "+faststart", str(output_path)])
    return cmd


async def process_anti_duplicate(
    input_path: Path,
    output_path: Path,
    *,
    allowed_dir: Path | None = None,
    max_concurrent: int | None = None,
    timeout_seconds: float | None = None,
    max_duration_seconds: int = 600,
) -> FFmpegProcessResult:
    """Strip metadata and apply zero-drift micro-mutations with semaphore & timeout guards."""
    settings = get_settings()
    base_dir = (allowed_dir or Path(settings.temp_video_dir)).resolve()
    in_resolved = input_path.resolve()
    out_resolved = output_path.resolve()

    if not in_resolved.is_relative_to(base_dir) or not out_resolved.is_relative_to(base_dir):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Media paths must stay inside cache directory.",
            status_code=400,
        )

    if not in_resolved.is_file():
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="Input video file does not exist.",
            status_code=502,
        )

    probe = await probe_media(in_resolved, max_duration_seconds=max_duration_seconds)
    concurrency = max_concurrent if max_concurrent is not None else settings.max_concurrent_ffmpeg
    timeout = timeout_seconds if timeout_seconds is not None else settings.ffmpeg_timeout_seconds

    out_resolved.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = out_resolved.with_name(f"{out_resolved.stem}.tmp.mp4")
    tmp_out.unlink(missing_ok=True)

    cmd = build_ffmpeg_command(in_resolved, tmp_out, has_audio=probe.has_audio)

    try:
        async with get_ffmpeg_semaphore(concurrency):
            try:
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
            except FileNotFoundError as exc:
                raise AppError(
                    code=ErrorCode.FFMPEG_FAILED,
                    message="ffmpeg binary is unavailable.",
                    status_code=502,
                ) from exc

            try:
                _, stderr_bytes = await asyncio.wait_for(proc.communicate(), timeout=timeout)
            except TimeoutError as exc:
                proc.kill()
                await proc.wait()
                raise AppError(
                    code=ErrorCode.FFMPEG_TIMEOUT,
                    message="FFmpeg anti-duplicate processing timed out.",
                    status_code=504,
                ) from exc

            if proc.returncode != 0 or not tmp_out.is_file() or tmp_out.stat().st_size == 0:
                stderr_tail = stderr_bytes.decode("utf-8", errors="ignore").strip()[-400:]
                logger.warning("FFmpeg failed (rc=%s): %s", proc.returncode, stderr_tail)
                raise AppError(
                    code=ErrorCode.FFMPEG_FAILED,
                    message="FFmpeg anti-duplicate processing failed.",
                    status_code=502,
                )

            tmp_out.replace(out_resolved)
    finally:
        tmp_out.unlink(missing_ok=True)

    digest = compute_file_sha256(out_resolved)
    size_bytes = out_resolved.stat().st_size
    return FFmpegProcessResult(
        output_path=out_resolved,
        file_hash_sha256=digest,
        size_bytes=size_bytes,
        duration_sec=max(0, int(round(probe.duration_sec))),
        resolution=f"{probe.width}x{probe.height}",
        has_audio=probe.has_audio,
    )


def build_thumbnail_command(
    video_path: Path,
    thumb_path: Path,
    *,
    seek_seconds: float = 0.5,
    format_kind: ThumbnailFormat = "webp",
) -> list[str]:
    """Build FFmpeg single-frame thumbnail command (WebP primary, JPEG fallback)."""
    cmd = [
        "ffmpeg",
        "-y",
        "-ss",
        f"{seek_seconds:.2f}",
        "-i",
        str(video_path),
        "-vframes",
        "1",
        "-vf",
        "scale=480:-2",
    ]
    if format_kind == "webp":
        cmd.extend(["-c:v", "libwebp", "-quality", "80", str(thumb_path)])
    else:
        cmd.extend(["-q:v", "4", str(thumb_path)])
    return cmd


async def extract_thumbnail(
    video_path: Path,
    thumbnail_dir: Path,
    task_id: str,
    *,
    allowed_dir: Path | None = None,
    timeout_seconds: float = 20.0,
) -> Path:
    """Extract a lightweight local thumbnail (~25 KB) to avoid TikTok CDN URL expiry."""
    tid = validate_task_id(task_id)
    settings = get_settings()
    base_dir = (allowed_dir or Path(settings.temp_video_dir)).resolve()
    vid_resolved = video_path.resolve()
    thumbs_resolved = thumbnail_dir.resolve()

    if not vid_resolved.is_relative_to(base_dir) or not thumbs_resolved.is_relative_to(base_dir):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Thumbnail paths must stay inside cache directory.",
            status_code=400,
        )

    if not vid_resolved.is_file():
        raise AppError(
            code=ErrorCode.FFMPEG_FAILED,
            message="Source video file for thumbnail extraction does not exist.",
            status_code=502,
        )

    thumbs_resolved.mkdir(parents=True, exist_ok=True)
    attempts: list[tuple[ThumbnailFormat, float, str]] = [
        ("webp", 0.5, "webp"),
        ("webp", 0.0, "webp"),
        ("jpeg", 0.5, "jpg"),
        ("jpeg", 0.0, "jpg"),
    ]

    for fmt, seek_sec, ext in attempts:
        tmp_thumb = (thumbs_resolved / f"{tid}.tmp.{ext}").resolve()
        final_thumb = (thumbs_resolved / f"{tid}.{ext}").resolve()
        tmp_thumb.unlink(missing_ok=True)
        cmd = build_thumbnail_command(
            vid_resolved,
            tmp_thumb,
            seek_seconds=seek_sec,
            format_kind=fmt,
        )
        try:
            try:
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
            except FileNotFoundError as exc:
                raise AppError(
                    code=ErrorCode.FFMPEG_FAILED,
                    message="ffmpeg binary is unavailable.",
                    status_code=502,
                ) from exc

            try:
                await asyncio.wait_for(proc.communicate(), timeout=timeout_seconds)
            except TimeoutError as exc:
                proc.kill()
                await proc.wait()
                raise AppError(
                    code=ErrorCode.FFMPEG_TIMEOUT,
                    message="Thumbnail extraction timed out.",
                    status_code=504,
                ) from exc

            if proc.returncode == 0 and tmp_thumb.is_file() and tmp_thumb.stat().st_size > 0:
                tmp_thumb.replace(final_thumb)
                return final_thumb
        finally:
            tmp_thumb.unlink(missing_ok=True)

    raise AppError(
        code=ErrorCode.FFMPEG_FAILED,
        message="Failed to extract local video thumbnail.",
        status_code=502,
    )
