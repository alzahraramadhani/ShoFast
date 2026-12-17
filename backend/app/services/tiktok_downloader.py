"""Async yt-dlp TikTok downloader with anti-SSRF guard and per-device duplicate check."""

import asyncio
import hashlib
import json
import logging
import sys
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import urljoin, urlsplit

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import QueueItem, QueueStatus
from app.errors import AppError, ErrorCode
from app.services.media_signer import generate_task_id, validate_task_id
from app.services.url_validator import (
    MAX_REDIRECT_HOPS,
    MAX_URL_LENGTH,
    DnsResolver,
    default_dns_resolver,
    is_public_ip,
    validate_external_url,
)

logger = logging.getLogger(__name__)

# TikTokIE ('TikTok') handles full video URLs; TikTokVMIE ('vm.tiktok') handles vt/vm shortlinks.
TIKTOK_ALLOWED_EXTRACTORS = "TikTok,vm.tiktok"
TIKWM_API_URL = "https://www.tikwm.com/api/"
TIKTOK_MEDIA_CDN_SUFFIXES = (
    "tiktokcdn.com",
    "tiktokcdn-us.com",
    "tiktokcdn-eu.com",
    "tiktokcdn-in.com",
    "tiktokv.com",
    "muscdn.com",
    "byteoversea.com",
    "tikwm.com",
)
_FALLBACK_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
)


@dataclass(frozen=True)
class TikTokDownloadResult:
    """Metadata and local file path produced by yt-dlp."""

    task_id: str
    tiktok_video_id: str
    author: str
    title: str
    duration_sec: int
    size_bytes: int
    resolution: str
    raw_file_path: Path
    file_hash_sha256: str


def build_ytdlp_command(
    validated_url: str,
    output_path: Path,
    max_filesize_mb: int,
    proxy: str = "",
) -> list[str]:
    """Construct hardened yt-dlp CLI arguments without shell interpolation."""
    cmd = [
        sys.executable,
        "-m",
        "yt_dlp",
        "--no-config",
        "--no-exec",
        "--no-playlist",
        "--no-warnings",
        "--no-progress",
        "--use-extractors",
        TIKTOK_ALLOWED_EXTRACTORS,
        "--max-filesize",
        f"{max_filesize_mb}M",
        "--format",
        "b[ext=mp4][format_id!=download][vcodec!=none]/bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4][vcodec!=none]/bv*+ba/b[vcodec!=none]",
        "--merge-output-format",
        "mp4",
        "--print-json",
        "-o",
        str(output_path),
    ]
    cleaned_proxy = proxy.strip()
    if cleaned_proxy:
        cmd.extend(["--proxy", cleaned_proxy])
    cmd.extend(["--", validated_url])
    return cmd


def compute_file_sha256(path: Path) -> str:
    """Compute hex SHA-256 digest of a file using chunked reads."""
    sha256 = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(65536), b""):
            sha256.update(chunk)
    return sha256.hexdigest()


def parse_ytdlp_metadata(stdout_bytes: bytes) -> dict[str, Any]:
    """Extract the last valid JSON metadata object emitted by yt-dlp --print-json."""
    text = stdout_bytes.decode("utf-8", errors="ignore")
    for line in reversed(text.splitlines()):
        candidate = line.strip()
        if not candidate or not candidate.startswith("{"):
            continue
        try:
            parsed = json.loads(candidate)
        except json.JSONDecodeError:
            continue
        if isinstance(parsed, dict):
            return parsed
    return {}


def _cleanup_partial_files(base_dir: Path, task_id: str) -> None:
    for path in base_dir.glob(f"{task_id}.raw*"):
        if path.is_file():
            path.unlink(missing_ok=True)


def _normalize_author(raw_author: str | None) -> str:
    cleaned = (raw_author or "").strip()
    if not cleaned:
        return "@tiktok"
    return cleaned if cleaned.startswith("@") else f"@{cleaned}"


def _is_allowed_media_cdn_host(host: str) -> bool:
    normalized = host.strip().lower().rstrip(".")
    return any(
        normalized == suffix or normalized.endswith(f".{suffix}")
        for suffix in TIKTOK_MEDIA_CDN_SUFFIXES
    )


async def _validate_public_https_media_url(
    raw_url: str,
    *,
    resolver: DnsResolver | None = None,
) -> str:
    """Validate media CDN URL and every redirect hop against SSRF and foreign hosts."""
    url = raw_url.strip()
    if (
        not url
        or len(url) > MAX_URL_LENGTH
        or any(ord(ch) < 32 or ord(ch) == 127 for ch in url)
        or "\\" in url
    ):
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Invalid media URL format.",
            status_code=400,
        )

    parsed = urlsplit(url)
    if parsed.scheme.lower() != "https":
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Only HTTPS media URLs are permitted.",
            status_code=400,
        )
    if parsed.username is not None or parsed.password is not None:
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Media URL userinfo credentials are not permitted.",
            status_code=400,
        )

    try:
        port = parsed.port
    except ValueError as exc:
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Invalid media URL port.",
            status_code=400,
        ) from exc

    if port not in (None, 443):
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Only standard HTTPS port 443 is permitted for media URLs.",
            status_code=400,
        )

    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not host or not _is_allowed_media_cdn_host(host):
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Media CDN hostname is not on the TikTok/TikWM allowlist.",
            status_code=400,
        )

    resolve_fn = resolver or default_dns_resolver
    ips = await resolve_fn(host, 443)
    for ip_str in ips:
        if not is_public_ip(ip_str):
            raise AppError(
                code=ErrorCode.SSRF_BLOCKED,
                message="Private or loopback IP address is blocked for media download.",
                status_code=400,
            )

    return url


async def _stream_validated_media_candidate(
    client: httpx.AsyncClient,
    initial_url: str,
    *,
    output_path: Path,
    max_bytes: int,
    resolver: DnsResolver | None,
) -> bool:
    """Download a candidate media URL following validated public HTTPS redirects only."""
    current_url = await _validate_public_https_media_url(initial_url, resolver=resolver)
    for _ in range(MAX_REDIRECT_HOPS + 1):
        async with client.stream(
            "GET",
            current_url,
            headers={"User-Agent": _FALLBACK_USER_AGENT},
        ) as response:
            if response.status_code in {301, 302, 303, 307, 308}:
                location = response.headers.get("location", "").strip()
                if not location:
                    return False
                current_url = await _validate_public_https_media_url(
                    urljoin(current_url, location),
                    resolver=resolver,
                )
                continue

            if response.status_code != 200:
                return False

            written = 0
            with output_path.open("wb") as fh:
                async for chunk in response.aiter_bytes(chunk_size=65536):
                    if not chunk:
                        continue
                    written += len(chunk)
                    if written > max_bytes:
                        output_path.unlink(missing_ok=True)
                        raise AppError(
                            code=ErrorCode.TIKTOK_FETCH_FAILED,
                            message="Downloaded TikTok file size is invalid or exceeds limit.",
                            status_code=502,
                        )
                    fh.write(chunk)

            return written > 0

    return False


async def _download_via_tikwm_fallback(
    validated_url: str,
    *,
    task_id: str,
    output_path: Path,
    max_bytes: int,
    timeout_seconds: float,
    proxy_url: str,
    resolver: DnsResolver | None,
) -> TikTokDownloadResult | None:
    """Fallback no-watermark resolver for TikTok Shop/isECVideo posts lacking web playAddr."""
    cleaned_proxy = proxy_url.strip() or None
    client_timeout = httpx.Timeout(min(float(timeout_seconds), 45.0))

    try:
        async with httpx.AsyncClient(
            follow_redirects=False,
            timeout=client_timeout,
            proxy=cleaned_proxy,
        ) as client:
            api_resp = await client.post(
                TIKWM_API_URL,
                data={"url": validated_url, "hd": "1"},
                headers={"User-Agent": _FALLBACK_USER_AGENT},
            )
            if api_resp.status_code != 200:
                logger.warning(
                    "TikWM fallback HTTP %s for task %s", api_resp.status_code, task_id
                )
                return None

            payload = api_resp.json()
            data = payload.get("data") if isinstance(payload, dict) else None
            if (
                not isinstance(payload, dict)
                or payload.get("code") != 0
                or not isinstance(data, dict)
            ):
                logger.warning("TikWM fallback rejected URL for task %s", task_id)
                return None

            duration_sec = max(0, int(round(float(data.get("duration") or 0))))
            if data.get("images") and duration_sec == 0:
                raise AppError(
                    code=ErrorCode.TIKTOK_FETCH_FAILED,
                    message="Tautan TikTok berupa foto/slideshow, bukan video.",
                    status_code=422,
                )

            candidates = [
                u.strip()
                for u in (data.get("hdplay"), data.get("play"))
                if isinstance(u, str) and u.strip()
            ]
            if not candidates:
                return None

            for candidate_url in candidates:
                _cleanup_partial_files(output_path.parent, task_id)
                try:
                    downloaded = await _stream_validated_media_candidate(
                        client,
                        candidate_url,
                        output_path=output_path,
                        max_bytes=max_bytes,
                        resolver=resolver,
                    )
                except AppError as exc:
                    _cleanup_partial_files(output_path.parent, task_id)
                    if exc.code == ErrorCode.SSRF_BLOCKED or exc.status_code == 422:
                        raise
                    if exc.message == "Downloaded TikTok file size is invalid or exceeds limit.":
                        raise
                    continue
                except httpx.HTTPError:
                    _cleanup_partial_files(output_path.parent, task_id)
                    continue

                if downloaded and output_path.is_file():
                    size_bytes = output_path.stat().st_size
                    if size_bytes <= 0 or size_bytes > max_bytes:
                        _cleanup_partial_files(output_path.parent, task_id)
                        raise AppError(
                            code=ErrorCode.TIKTOK_FETCH_FAILED,
                            message="Downloaded TikTok file size is invalid or exceeds limit.",
                            status_code=502,
                        )

                    author_obj = data.get("author")
                    raw_author = (
                        author_obj.get("unique_id") if isinstance(author_obj, dict) else None
                    )
                    title_raw = str(data.get("title") or "TikTok Video").strip()
                    return TikTokDownloadResult(
                        task_id=task_id,
                        tiktok_video_id=str(data.get("id") or "").strip(),
                        author=_normalize_author(str(raw_author) if raw_author else None),
                        title=(title_raw or "TikTok Video")[:300],
                        duration_sec=duration_sec,
                        size_bytes=size_bytes,
                        resolution="unknown",
                        raw_file_path=output_path,
                        file_hash_sha256=compute_file_sha256(output_path),
                    )
    except AppError:
        raise
    except Exception as exc:
        logger.warning("TikWM fallback unexpected error for task %s: %s", task_id, exc)
        _cleanup_partial_files(output_path.parent, task_id)
        return None

    _cleanup_partial_files(output_path.parent, task_id)
    return None


async def download_tiktok_video(
    tiktok_url: str,
    *,
    task_id: str | None = None,
    cache_dir: Path | None = None,
    timeout_seconds: int = 90,
    max_filesize_mb: int | None = None,
    proxy: str | None = None,
    resolver: DnsResolver | None = None,
) -> TikTokDownloadResult:
    """Validate TikTok URL against SSRF, download clean MP4 via async yt-dlp, and hash it."""
    validated_url = await validate_external_url(tiktok_url, platform="tiktok", resolver=resolver)

    settings = get_settings()
    tid = validate_task_id(task_id) if task_id is not None else generate_task_id()
    base_dir = (cache_dir or Path(settings.temp_video_dir)).resolve()
    base_dir.mkdir(parents=True, exist_ok=True)

    output_path = (base_dir / f"{tid}.raw.mp4").resolve()
    if not output_path.is_relative_to(base_dir):
        raise AppError(
            code=ErrorCode.TASK_ID_INVALID,
            message="Invalid output file path.",
            status_code=400,
        )

    size_limit_mb = (
        max_filesize_mb if max_filesize_mb is not None else settings.max_download_size_mb
    )
    proxy_url = settings.ytdlp_proxy if proxy is None else proxy
    cmd = build_ytdlp_command(
        validated_url=validated_url,
        output_path=output_path,
        max_filesize_mb=size_limit_mb,
        proxy=proxy_url,
    )

    proc = await asyncio.create_subprocess_exec(
        *cmd,
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )

    try:
        stdout_bytes, stderr_bytes = await asyncio.wait_for(
            proc.communicate(),
            timeout=timeout_seconds,
        )
    except TimeoutError as exc:
        proc.kill()
        await proc.wait()
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="TikTok download timed out.",
            status_code=504,
        ) from exc

    if proc.returncode != 0:
        _cleanup_partial_files(base_dir, tid)
        stderr_tail = stderr_bytes.decode("utf-8", errors="ignore").strip()[-300:]
        logger.warning("yt-dlp failed for task %s (rc=%s): %s", tid, proc.returncode, stderr_tail)
        stderr_lower = stderr_tail.lower()
        if "/photo/" in stderr_lower:
            raise AppError(
                code=ErrorCode.TIKTOK_FETCH_FAILED,
                message="Tautan TikTok berupa foto/slideshow, bukan video.",
                status_code=422,
            )
        if "requested format is not available" in stderr_lower:
            fallback_res = await _download_via_tikwm_fallback(
                validated_url,
                task_id=tid,
                output_path=output_path,
                max_bytes=size_limit_mb * 1024 * 1024,
                timeout_seconds=timeout_seconds,
                proxy_url=proxy_url,
                resolver=resolver,
            )
            if fallback_res is not None:
                return fallback_res
            raise AppError(
                code=ErrorCode.TIKTOK_FETCH_FAILED,
                message=(
                    "Stream video dibatasi TikTok (video Iklan/TikTok Shop hanya menyediakan "
                    "audio). Gunakan video review organik biasa."
                ),
                status_code=422,
            )
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="Failed to download TikTok video.",
            status_code=502,
        )

    if not output_path.is_file():
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="TikTok download produced no output file.",
            status_code=502,
        )

    size_bytes = output_path.stat().st_size
    max_bytes = size_limit_mb * 1024 * 1024
    if size_bytes <= 0 or size_bytes > max_bytes:
        _cleanup_partial_files(base_dir, tid)
        raise AppError(
            code=ErrorCode.TIKTOK_FETCH_FAILED,
            message="Downloaded TikTok file size is invalid or exceeds limit.",
            status_code=502,
        )

    meta = parse_ytdlp_metadata(stdout_bytes)
    video_id = str(meta.get("id") or "").strip()
    raw_author = meta.get("uploader") or meta.get("creator") or meta.get("channel")
    author = _normalize_author(str(raw_author) if raw_author else None)
    raw_title = str(meta.get("title") or meta.get("description") or "TikTok Video").strip()
    title = (raw_title or "TikTok Video")[:300]

    duration_raw = meta.get("duration")
    try:
        duration_sec = max(0, int(round(float(duration_raw)))) if duration_raw is not None else 0
    except (TypeError, ValueError):
        duration_sec = 0

    width = meta.get("width")
    height = meta.get("height")
    resolution = f"{width}x{height}" if width and height else "unknown"

    file_hash = compute_file_sha256(output_path)

    return TikTokDownloadResult(
        task_id=tid,
        tiktok_video_id=video_id,
        author=author,
        title=title,
        duration_sec=duration_sec,
        size_bytes=size_bytes,
        resolution=resolution,
        raw_file_path=output_path,
        file_hash_sha256=file_hash,
    )


async def check_duplicate_tiktok_video(
    db: AsyncSession,
    target_device_id: uuid.UUID,
    tiktok_video_id: str | None,
) -> bool:
    """Return True if tiktok_video_id is already queued/completed on target_device_id."""
    if not tiktok_video_id:
        return False

    stmt = (
        select(QueueItem.id)
        .where(
            QueueItem.target_device_id == target_device_id,
            QueueItem.tiktok_video_id == tiktok_video_id,
            QueueItem.status != QueueStatus.CANCELLED,
        )
        .limit(1)
    )
    existing_id = (await db.execute(stmt)).scalar_one_or_none()
    return existing_id is not None
