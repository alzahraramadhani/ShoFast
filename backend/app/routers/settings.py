"""Per-device scheduling and anti-bot settings endpoints."""

import uuid
from datetime import time
from typing import Annotated

from fastapi import APIRouter, Depends, Query
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import Device, DeviceSettings
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import get_current_device
from app.models.schemas import DeviceSettingsResponse, DeviceSettingsUpdateRequest

router = APIRouter(prefix="/api/v1/settings", tags=["Settings"])


def validate_schedule_window_feasibility(
    window_start: time,
    window_end: time,
    daily_quota: int,
    min_cooldown_minutes: int,
) -> None:
    """Ensure active window is valid and wide enough for daily_quota with min cooldown."""
    if window_end <= window_start:
        raise AppError(
            code=ErrorCode.WINDOW_INFEASIBLE,
            message="window_end_time must be strictly greater than window_start_time.",
            status_code=422,
        )

    start_sec = window_start.hour * 3600 + window_start.minute * 60 + window_start.second
    end_sec = window_end.hour * 3600 + window_end.minute * 60 + window_end.second
    total_minutes = (end_sec - start_sec) // 60
    required_minutes = (daily_quota - 1) * min_cooldown_minutes
    if required_minutes >= total_minutes:
        raise AppError(
            code=ErrorCode.WINDOW_INFEASIBLE,
            message=(
                f"Active window ({total_minutes}m) is too narrow for "
                f"{daily_quota} videos/day with {min_cooldown_minutes}m cooldown."
            ),
            status_code=422,
            details={
                "total_window_minutes": total_minutes,
                "required_minimum_minutes": required_minutes + 1,
            },
        )


async def resolve_target_device(
    db: AsyncSession,
    current_device: Device,
    device_id: uuid.UUID | None,
) -> Device:
    """Resolve optional device_id within current_device's owner scope."""
    if device_id is None or device_id == current_device.id:
        return current_device

    result = await db.execute(select(Device).where(Device.id == device_id))
    target = result.scalar_one_or_none()
    if target is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Target device not found.",
            status_code=404,
        )
    if target.owner_id != current_device.owner_id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Target device belongs to another owner.",
            status_code=403,
        )
    return target


async def _get_settings_or_404(db: AsyncSession, device_id: uuid.UUID) -> DeviceSettings:
    result = await db.execute(
        select(DeviceSettings).where(DeviceSettings.device_id == device_id)
    )
    settings = result.scalar_one_or_none()
    if settings is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Device settings not found.",
            status_code=404,
        )
    return settings


@router.get("", response_model=DeviceSettingsResponse)
async def get_device_settings(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    device_id: Annotated[uuid.UUID | None, Query()] = None,
) -> DeviceSettingsResponse:
    """Retrieve anti-bot scheduling settings for the target or current device."""
    target = await resolve_target_device(db, current_device, device_id)
    settings = await _get_settings_or_404(db, target.id)
    return DeviceSettingsResponse.model_validate(settings)


@router.put("", response_model=DeviceSettingsResponse)
async def update_device_settings(
    body: DeviceSettingsUpdateRequest,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
    device_id: Annotated[uuid.UUID | None, Query()] = None,
) -> DeviceSettingsResponse:
    """Update anti-bot scheduling settings for the target or current device."""
    target = await resolve_target_device(db, current_device, device_id)
    settings = await _get_settings_or_404(db, target.id)

    eff_start = (
        body.window_start_time if body.window_start_time is not None else settings.window_start_time
    )
    eff_end = (
        body.window_end_time if body.window_end_time is not None else settings.window_end_time
    )
    eff_quota = (
        body.daily_video_quota if body.daily_video_quota is not None else settings.daily_video_quota
    )
    eff_cooldown = (
        body.min_cooldown_minutes
        if body.min_cooldown_minutes is not None
        else settings.min_cooldown_minutes
    )

    validate_schedule_window_feasibility(
        window_start=eff_start,
        window_end=eff_end,
        daily_quota=eff_quota,
        min_cooldown_minutes=eff_cooldown,
    )

    for field_name in (
        "window_start_time",
        "window_end_time",
        "daily_video_quota",
        "min_cooldown_minutes",
        "auto_retry_max",
        "cleanup_after_post",
        "default_ai_style",
    ):
        value = getattr(body, field_name)
        if value is not None:
            setattr(settings, field_name, value)

    await db.commit()
    await db.refresh(settings)
    return DeviceSettingsResponse.model_validate(settings)
