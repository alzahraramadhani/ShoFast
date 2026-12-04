"""Shopee public product URL resolver router."""

from typing import Annotated

from fastapi import APIRouter, Depends

from app.db.models import Device
from app.middleware.auth import get_current_device
from app.middleware.security import rate_limit
from app.models.schemas import ResolvedProduct, ShopeeResolveRequest
from app.services.shopee_parser import resolve_shopee_product

router = APIRouter(prefix="/api/v1/shopee", tags=["Shopee"])


@router.post(
    "/resolve-product",
    response_model=ResolvedProduct,
    dependencies=[Depends(rate_limit("shopee_resolve", 30, 60))],
)
async def resolve_product_endpoint(
    body: ShopeeResolveRequest,
    _current_device: Annotated[Device, Depends(get_current_device)],
) -> ResolvedProduct:
    """Safely resolve a Shopee shortlink or canonical URL without touching private Shopee APIs."""
    return await resolve_shopee_product(body.shopee_url)
