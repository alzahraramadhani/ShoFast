"""Signed media serving router (local thumbnails and video downloads)."""

from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends, Header, Query, Response
from fastapi.responses import FileResponse, StreamingResponse
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import get_current_device, verify_media_access
from app.services.media_cache import (
    delete_cached_video,
    iter_file_range,
    lazy_refetch_video_if_missing,
    parse_http_range_header,
    resolve_video_path,
)
from app.services.media_signer import validate_task_id

router = APIRouter(prefix="/api/v1", tags=["Media"])


def resolve_thumbnail_path(task_id: str, base_dir: Path) -> tuple[Path, str] | None:
    """Resolve a cached local thumbnail (.webp or .jpg) inside TEMP_VIDEO_DIR/thumbnails."""
    tid = validate_task_id(task_id)
    thumbs_dir = (base_dir / "thumbnails").resolve()
    candidates = (
        (f"{tid}.webp", "image/webp"),
        (f"{tid}.jpg", "image/jpeg"),
    )
    for filename, media_type in candidates:
        candidate = (thumbs_dir / filename).resolve()
        if not candidate.is_relative_to(thumbs_dir):
            raise AppError(
                code=ErrorCode.TASK_ID_INVALID,
                message="Invalid thumbnail path.",
                status_code=400,
            )
        if candidate.is_file():
            return candidate, media_type
    return None


@router.get("/thumbnails/{task_id}")
async def get_thumbnail(
    task_id: str,
    db: Annotated[AsyncSession, Depends(get_db)],
    authorization: Annotated[str | None, Header(alias="Authorization")] = None,
    exp: Annotated[int | None, Query()] = None,
    sig: Annotated[str | None, Query()] = None,
) -> FileResponse:
    """Serve cached local WebP/JPEG thumbnail protected by Bearer token or signed URL."""
    await verify_media_access(
        task_id=task_id,
        media_kind="thumbnail",
        authorization=authorization,
        exp=exp,
        sig=sig,
        db=db,
    )
    base_dir = Path(get_settings().temp_video_dir).resolve()
    resolved = resolve_thumbnail_path(task_id, base_dir)
    if resolved is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Thumbnail not found.",
            status_code=404,
        )
    thumb_path, media_type = resolved
    return FileResponse(
        path=thumb_path,
        media_type=media_type,
        headers={"Cache-Control": "private, max-age=86400"},
    )


@router.get("/videos/download/{task_id}")
async def download_video(
    task_id: str,
    db: Annotated[AsyncSession, Depends(get_db)],
    authorization: Annotated[str | None, Header(alias="Authorization")] = None,
    range_header: Annotated[str | None, Header(alias="Range")] = None,
    exp: Annotated[int | None, Query()] = None,
    sig: Annotated[str | None, Query()] = None,
) -> StreamingResponse:
    """Stream processed MP4 with HTTP Range support and lazy on-demand cache re-fetch."""
    await verify_media_access(
        task_id=task_id,
        media_kind="video",
        authorization=authorization,
        exp=exp,
        sig=sig,
        db=db,
    )
    tid = validate_task_id(task_id)
    base_dir = Path(get_settings().temp_video_dir).resolve()
    video_path = resolve_video_path(tid, base_dir)
    if video_path is None:
        video_path = await lazy_refetch_video_if_missing(tid, base_dir, db)
    if video_path is None or not video_path.is_file():
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Processed video cache not found.",
            status_code=404,
        )

    file_size = video_path.stat().st_size
    base_headers = {
        "Accept-Ranges": "bytes",
        "Cache-Control": "private, no-store",
        "Content-Disposition": f'inline; filename="{tid}.mp4"',
    }

    if range_header is not None:
        start, end = parse_http_range_header(range_header, file_size)
        chunk_length = (end - start) + 1
        return StreamingResponse(
            iter_file_range(video_path, start, end),
            status_code=206,
            media_type="video/mp4",
            headers={
                **base_headers,
                "Content-Range": f"bytes {start}-{end}/{file_size}",
                "Content-Length": str(chunk_length),
            },
        )

    if file_size == 0:
        return StreamingResponse(
            iter(()),
            status_code=200,
            media_type="video/mp4",
            headers={**base_headers, "Content-Length": "0"},
        )

    return StreamingResponse(
        iter_file_range(video_path, 0, file_size - 1),
        status_code=200,
        media_type="video/mp4",
        headers={**base_headers, "Content-Length": str(file_size)},
    )


@router.delete("/videos/cache/{task_id}", status_code=204)
async def purge_video_cache(
    task_id: str,
    _current_device: Annotated[Device, Depends(get_current_device)],
) -> Response:
    """Delete cached MP4 after mobile SHA-256 verification while preserving thumbnails."""
    base_dir = Path(get_settings().temp_video_dir).resolve()
    delete_cached_video(task_id, base_dir)
    return Response(status_code=204)
