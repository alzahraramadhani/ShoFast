"""Standardized error codes, domain exception, and FastAPI exception handlers."""

import logging
import uuid
from enum import StrEnum
from typing import Any

from fastapi import FastAPI, Request
from fastapi.encoders import jsonable_encoder
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

from app.logging_config import request_id_ctx

logger = logging.getLogger(__name__)


class ErrorCode(StrEnum):
    """Canonical error codes aligned with Docs/openapi.yaml."""

    UNAUTHORIZED = "UNAUTHORIZED"
    DEVICE_REVOKED = "DEVICE_REVOKED"
    FORBIDDEN_DEVICE_SCOPE = "FORBIDDEN_DEVICE_SCOPE"
    INVALID_MEDIA_SIGNATURE = "INVALID_MEDIA_SIGNATURE"
    MEDIA_SIGNATURE_EXPIRED = "MEDIA_SIGNATURE_EXPIRED"
    VALIDATION_ERROR = "VALIDATION_ERROR"
    INVALID_URL = "INVALID_URL"
    SSRF_BLOCKED = "SSRF_BLOCKED"
    PRODUCT_LIMIT_EXCEEDED = "PRODUCT_LIMIT_EXCEEDED"
    BATCH_LINE_LIMIT_EXCEEDED = "BATCH_LINE_LIMIT_EXCEEDED"
    WINDOW_INFEASIBLE = "WINDOW_INFEASIBLE"
    NOT_FOUND = "NOT_FOUND"
    TASK_ID_INVALID = "TASK_ID_INVALID"
    VERSION_CONFLICT = "VERSION_CONFLICT"
    CACHE_EXPIRED = "CACHE_EXPIRED"
    TIKTOK_FETCH_FAILED = "TIKTOK_FETCH_FAILED"
    FFMPEG_TIMEOUT = "FFMPEG_TIMEOUT"
    FFMPEG_FAILED = "FFMPEG_FAILED"
    AI_PROVIDER_ERROR = "AI_PROVIDER_ERROR"
    RATE_LIMITED = "RATE_LIMITED"
    INTERNAL_ERROR = "INTERNAL_ERROR"


class AppError(Exception):
    """Domain exception serialized into the standardized ErrorResponse envelope."""

    def __init__(
        self,
        code: ErrorCode,
        message: str,
        status_code: int = 400,
        details: dict[str, Any] | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        super().__init__(message)
        self.code = code
        self.message = message
        self.status_code = status_code
        self.details = details
        self.headers = headers


def _current_request_id(request: Request) -> str:
    req_id = getattr(request.state, "request_id", None) or request_id_ctx.get()
    return req_id or str(uuid.uuid4())


def build_error_payload(
    code: ErrorCode,
    message: str,
    details: dict[str, Any] | None,
    request_id: str,
) -> dict[str, Any]:
    """Build ErrorResponse JSON body matching Docs/openapi.yaml."""
    return {
        "error": {
            "code": code.value,
            "message": message,
            "details": details,
            "request_id": request_id,
        }
    }


def register_exception_handlers(app: FastAPI) -> None:
    """Register global FastAPI exception handlers returning ErrorResponse."""

    @app.exception_handler(AppError)
    async def handle_app_error(request: Request, exc: AppError) -> JSONResponse:
        return JSONResponse(
            status_code=exc.status_code,
            content=build_error_payload(
                code=exc.code,
                message=exc.message,
                details=exc.details,
                request_id=_current_request_id(request),
            ),
            headers=exc.headers,
        )

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(
        request: Request, exc: RequestValidationError
    ) -> JSONResponse:
        safe_errors = jsonable_encoder(exc.errors(), custom_encoder={BaseException: str})
        return JSONResponse(
            status_code=422,
            content=build_error_payload(
                code=ErrorCode.VALIDATION_ERROR,
                message="Request validation failed.",
                details={"errors": safe_errors},
                request_id=_current_request_id(request),
            ),
        )

    @app.exception_handler(StarletteHTTPException)
    async def handle_http_exception(
        request: Request, exc: StarletteHTTPException
    ) -> JSONResponse:
        status_map = {
            401: ErrorCode.UNAUTHORIZED,
            403: ErrorCode.FORBIDDEN_DEVICE_SCOPE,
            404: ErrorCode.NOT_FOUND,
            429: ErrorCode.RATE_LIMITED,
        }
        code = status_map.get(exc.status_code, ErrorCode.INTERNAL_ERROR)
        message = str(exc.detail) if exc.detail else "Request failed."
        return JSONResponse(
            status_code=exc.status_code,
            content=build_error_payload(
                code=code,
                message=message,
                details=None,
                request_id=_current_request_id(request),
            ),
        )

    @app.exception_handler(Exception)
    async def handle_unexpected_error(request: Request, exc: Exception) -> JSONResponse:
        req_id = _current_request_id(request)
        logger.exception("Unhandled server exception (request_id=%s)", req_id, exc_info=exc)
        return JSONResponse(
            status_code=500,
            content=build_error_payload(
                code=ErrorCode.INTERNAL_ERROR,
                message="An unexpected internal error occurred.",
                details=None,
                request_id=req_id,
            ),
        )
