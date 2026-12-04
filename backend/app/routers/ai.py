"""AI caption generation router."""

from typing import Annotated

from fastapi import APIRouter, Depends

from app.db.models import Device
from app.middleware.auth import get_current_device
from app.middleware.security import rate_limit
from app.models.schemas import AiGenerateCaptionRequest, AiGenerateCaptionResponse
from app.services.ai_caption import generate_caption

router = APIRouter(prefix="/api/v1/ai", tags=["AI"])


@router.post(
    "/generate-caption",
    response_model=AiGenerateCaptionResponse,
    dependencies=[Depends(rate_limit("ai_caption", 20, 60))],
)
async def generate_caption_endpoint(
    body: AiGenerateCaptionRequest,
    _current_device: Annotated[Device, Depends(get_current_device)],
) -> AiGenerateCaptionResponse:
    """Generate unique Shopee Video affiliate copy and hashtags via configured LLM provider."""
    return await generate_caption(body)
