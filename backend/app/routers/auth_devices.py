"""Device pairing, listing, profile, and token revocation endpoints."""

import uuid
from typing import Annotated

from fastapi import APIRouter, Depends, status
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.db.models import Device, DeviceSettings, Owner
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.middleware.auth import (
    generate_device_token,
    get_current_device,
    hash_device_token,
    verify_bootstrap_key,
)
from app.middleware.security import rate_limit
from app.models.schemas import (
    CurrentDeviceResponse,
    DeviceListResponse,
    DevicePairRequest,
    DevicePairResponse,
    DeviceResponse,
    DeviceSettingsResponse,
)
from app.routers.events import event_bus

router = APIRouter(prefix="/api/v1/devices", tags=["Devices"])


@router.post(
    "/pair",
    response_model=DevicePairResponse,
    status_code=status.HTTP_201_CREATED,
    dependencies=[Depends(verify_bootstrap_key), Depends(rate_limit("devices_pair", 10, 60))],
)
async def pair_device(
    body: DevicePairRequest,
    db: Annotated[AsyncSession, Depends(get_db)],
) -> DevicePairResponse:
    """Pair a new Android device (e.g., Samsung A53/A54) and return a one-time 256-bit token."""
    owner_result = await db.execute(select(Owner).order_by(Owner.created_at.asc()).limit(1))
    owner = owner_result.scalar_one_or_none()
    if owner is None:
        owner = Owner(display_name=body.owner_display_name)
        db.add(owner)
        await db.flush()

    raw_token = generate_device_token()
    device = Device(
        owner_id=owner.id,
        device_name=body.device_name,
        shopee_account_label=body.shopee_account_label,
        token_hash=hash_device_token(raw_token),
        is_active=True,
    )
    db.add(device)
    await db.flush()

    settings = DeviceSettings(device_id=device.id)
    db.add(settings)
    await db.commit()
    await db.refresh(device)
    await db.refresh(settings)

    event_bus.publish(
        owner.id,
        "device.updated",
        {"device_id": str(device.id), "is_active": device.is_active},
    )

    return DevicePairResponse(
        device=DeviceResponse.model_validate(device),
        device_token=raw_token,
        settings=DeviceSettingsResponse.model_validate(settings),
    )


@router.get("", response_model=DeviceListResponse)
async def list_devices(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> DeviceListResponse:
    """List all paired devices belonging to the authenticated device's owner."""
    result = await db.execute(
        select(Device)
        .where(Device.owner_id == current_device.owner_id)
        .order_by(Device.created_at.asc())
    )
    devices = list(result.scalars().all())
    return DeviceListResponse(items=[DeviceResponse.model_validate(d) for d in devices])


@router.get("/me", response_model=CurrentDeviceResponse)
async def get_current_device_profile(
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> CurrentDeviceResponse:
    """Return current authenticated device profile and its scheduling settings."""
    result = await db.execute(
        select(DeviceSettings).where(DeviceSettings.device_id == current_device.id)
    )
    settings = result.scalar_one_or_none()
    if settings is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Device settings not found.",
            status_code=404,
        )
    return CurrentDeviceResponse(
        device=DeviceResponse.model_validate(current_device),
        settings=DeviceSettingsResponse.model_validate(settings),
    )


@router.post("/{device_id}/revoke", response_model=DeviceResponse)
async def revoke_device(
    device_id: uuid.UUID,
    current_device: Annotated[Device, Depends(get_current_device)],
    db: Annotated[AsyncSession, Depends(get_db)],
) -> DeviceResponse:
    """Revoke a paired device token (sets is_active = False)."""
    result = await db.execute(select(Device).where(Device.id == device_id))
    target = result.scalar_one_or_none()
    if target is None:
        raise AppError(
            code=ErrorCode.NOT_FOUND,
            message="Device not found.",
            status_code=404,
        )
    if target.owner_id != current_device.owner_id:
        raise AppError(
            code=ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            message="Cannot revoke a device outside your owner scope.",
            status_code=403,
        )

    target.is_active = False
    await db.commit()
    await db.refresh(target)
    event_bus.publish(
        target.owner_id,
        "device.updated",
        {"device_id": str(target.id), "is_active": target.is_active},
    )
    return DeviceResponse.model_validate(target)
