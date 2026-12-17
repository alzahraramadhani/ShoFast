"""FastAPI application entrypoint, middleware, and health endpoints."""

import asyncio
import contextlib
import uuid
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.config import get_settings
from app.db.session import check_database_ready, dispose_engine
from app.errors import AppError, ErrorCode, register_exception_handlers
from app.logging_config import configure_logging, request_id_ctx
from app.middleware.security import SecurityHeadersMiddleware
from app.routers import ai, auth_devices, events, logs, media, queue, shopee, tiktok
from app.routers import settings as settings_router
from app.services.batch_worker import (
    cancel_active_batch_tasks,
    recover_interrupted_batch_jobs,
)
from app.services.media_cache import periodic_cache_cleanup_loop


class RequestIdMiddleware:
    """Pure ASGI middleware that propagates a valid X-Request-ID without buffering SSE."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        incoming_id: str | None = None
        for name, value in scope.get("headers", []):
            if name.lower() == b"x-request-id":
                candidate = value.decode("latin-1").strip()
                try:
                    incoming_id = str(uuid.UUID(candidate))
                except ValueError:
                    incoming_id = None
                break

        request_id = incoming_id or str(uuid.uuid4())
        scope.setdefault("state", {})["request_id"] = request_id
        token = request_id_ctx.set(request_id)

        async def send_with_request_id(message: Message) -> None:
            if message["type"] == "http.response.start":
                headers = list(message.get("headers", []))
                headers.append((b"x-request-id", request_id.encode("latin-1")))
                message["headers"] = headers
            await send(message)

        try:
            await self.app(scope, receive, send_with_request_id)
        finally:
            request_id_ctx.reset(token)


@asynccontextmanager
async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
    """Initialize logging, temp dir, and periodic TTL cache sweeper on startup."""
    settings = get_settings()
    configure_logging(settings.app_env)
    Path(settings.temp_video_dir).mkdir(parents=True, exist_ok=True)
    cleanup_task: asyncio.Task[None] | None = None
    if settings.app_env != "test":
        cleanup_task = asyncio.create_task(periodic_cache_cleanup_loop())
        with contextlib.suppress(Exception):
            await recover_interrupted_batch_jobs(auto_schedule=True)
    try:
        yield
    finally:
        await cancel_active_batch_tasks()
        if cleanup_task is not None:
            cleanup_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await cleanup_task
        await dispose_engine()


def create_app() -> FastAPI:
    """Build configured FastAPI application instance."""
    settings = get_settings()
    is_prod = settings.app_env == "production"
    application = FastAPI(
        title="ShoFast Single API",
        version="1.0.0",
        lifespan=lifespan,
        docs_url=None if is_prod else "/docs",
        redoc_url=None if is_prod else "/redoc",
        openapi_url=None if is_prod else "/openapi.json",
    )

    application.add_middleware(
        CORSMiddleware,
        allow_origins=settings.cors_origins_list,
        allow_credentials=False,
        allow_methods=["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"],
        allow_headers=[
            "Authorization",
            "Content-Type",
            "X-Admin-Bootstrap-Key",
            "X-Request-ID",
            "Last-Event-ID",
            "Range",
        ],
    )
    application.add_middleware(SecurityHeadersMiddleware)
    application.add_middleware(RequestIdMiddleware)
    register_exception_handlers(application)

    @application.get("/health", tags=["Health"])
    async def health_liveness() -> dict[str, str]:
        return {"status": "ok"}

    @application.get("/health/ready", tags=["Health"])
    async def health_readiness() -> dict[str, str]:
        if not await check_database_ready():
            raise AppError(
                code=ErrorCode.INTERNAL_ERROR,
                message="Database is unavailable.",
                status_code=503,
            )
        return {"status": "ok", "database": "ok"}

    application.include_router(auth_devices.router)
    application.include_router(settings_router.router)
    application.include_router(logs.router)
    application.include_router(tiktok.router)
    application.include_router(media.router)
    application.include_router(shopee.router)
    application.include_router(ai.router)
    application.include_router(queue.router)
    application.include_router(queue.analytics_router)
    application.include_router(queue.sync_router)
    application.include_router(events.router)

    return application


app = create_app()
