"""TikTok video fetch router."""

from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.middleware.auth import get_current_device
from app.middleware.security import rate_limit
from app.models.schemas import TikTokFetchRequest, TikTokFetchResponse
from app.routers.settings import resolve_target_device
from app.services.ffmpeg_processor import extract_thumbnail, process_anti_duplicate
from app.services.media_signer import build_signed_media_url
from app.services.tiktok_downloader import (
    check_duplicate_tiktok_video,
    download_tiktok_video,
)

router = APIRouter(prefix="/api/v1/tiktok", tags=["Media"])


async def _finalize_media_artifact(
    raw_path: Path, final_mp4_path: Path, task_id: str
) -> tuple[Path, str]:
    """Run FFmpeg anti-duplicate pipeline, extract local thumbnail, and clean up raw file."""
    try:
        processed = await process_anti_duplicate(
            input_path=raw_path,
            output_path=final_mp4_path,
        )
        await extract_thumbnail(
            video_path=processed.output_path,
            thumbnail_dir=final_mp4_path.parent / "thumbnails",
            task_id=task_id,
        )
        return processed.output_path, processed.file_hash_sha256
    finally:
        raw_path.unlink(missing_ok=True)


@router.post(
    "/fetch",
    response_model=TikTokFetchResponse,
    dependencies=[Depends(rate_limit("tiktok_fetch", 20, 60))],
)
async def fetch_tiktok_video(
    body: TikTokFetchRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> TikTokFetchResponse:
    """Download a clean TikTok MP4, check per-device duplicates, and return signed media URLs."""
    target_device = await resolve_target_device(db, current_device, body.target_device_id)
    settings = get_settings()

    downloaded = await download_tiktok_video(body.tiktok_url)
    base_dir = Path(settings.temp_video_dir).resolve()
    final_mp4_path = (base_dir / f"{downloaded.task_id}.mp4").resolve()
    final_path, final_hash = await _finalize_media_artifact(
        downloaded.raw_file_path,
        final_mp4_path,
        downloaded.task_id,
    )

    is_duplicate = await check_duplicate_tiktok_video(
        db=db,
        target_device_id=target_device.id,
        tiktok_video_id=downloaded.tiktok_video_id,
    )

    cache_expires_at = datetime.now(UTC) + timedelta(hours=settings.video_cache_ttl_hours)
    return TikTokFetchResponse(
        task_id=downloaded.task_id,
        tiktok_video_id=downloaded.tiktok_video_id,
        author=downloaded.author,
        title=downloaded.title,
        duration_sec=downloaded.duration_sec,
        size_bytes=final_path.stat().st_size,
        resolution=downloaded.resolution,
        is_duplicate_warning=is_duplicate,
        thumbnail_url=build_signed_media_url(
            settings.base_public_url, downloaded.task_id, "thumbnail"
        ),
        download_url=build_signed_media_url(
            settings.base_public_url, downloaded.task_id, "video"
        ),
        file_hash_sha256=final_hash,
        cache_expires_at=cache_expires_at,
    )
