"""Signed media serving router (local thumbnails and video downloads)."""

from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends, Header, Query
from fastapi.responses import FileResponse
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import verify_media_access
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
