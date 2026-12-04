"""Async SQLAlchemy 2.0 engine and session management for Managed PostgreSQL."""

import asyncio
import logging
from collections.abc import AsyncIterator
from typing import Any
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from sqlalchemy import text
from sqlalchemy.ext.asyncio import (
    AsyncEngine,
    AsyncSession,
    async_sessionmaker,
    create_async_engine,
)

from app.config import get_settings

logger = logging.getLogger(__name__)

_engine: AsyncEngine | None = None
_session_factory: async_sessionmaker[AsyncSession] | None = None


def normalize_async_database_url(raw_url: str) -> tuple[str, dict[str, Any]]:
    """Normalize a PostgreSQL URL for asyncpg and translate sslmode parameters."""
    parsed = urlsplit(raw_url)
    scheme = parsed.scheme
    if scheme in ("postgres", "postgresql"):
        scheme = "postgresql+asyncpg"

    connect_args: dict[str, Any] = {}
    filtered_query: list[tuple[str, str]] = []

    for key, value in parse_qsl(parsed.query, keep_blank_values=True):
        lowered = key.lower()
        if lowered == "sslmode":
            if value.lower() in {"require", "verify-ca", "verify-full"}:
                connect_args["ssl"] = "require"
        elif lowered == "channel_binding":
            # asyncpg rejects channel_binding as a URL query parameter.
            continue
        else:
            filtered_query.append((key, value))

    normalized = urlunsplit(
        (
            scheme,
            parsed.netloc,
            parsed.path,
            urlencode(filtered_query),
            parsed.fragment,
        )
    )
    return normalized, connect_args


def get_engine() -> AsyncEngine:
    """Lazily construct and cache the async SQLAlchemy engine."""
    global _engine
    if _engine is None:
        settings = get_settings()
        db_url, connect_args = normalize_async_database_url(settings.database_url)
        _engine = create_async_engine(
            db_url,
            connect_args=connect_args,
            pool_pre_ping=settings.db_pool_pre_ping,
            pool_recycle=settings.db_pool_recycle,
            pool_size=settings.db_pool_size,
            max_overflow=settings.db_max_overflow,
        )
    return _engine


def get_session_factory() -> async_sessionmaker[AsyncSession]:
    """Return cached async_sessionmaker bound to the lazy engine."""
    global _session_factory
    if _session_factory is None:
        _session_factory = async_sessionmaker(
            bind=get_engine(),
            class_=AsyncSession,
            expire_on_commit=False,
        )
    return _session_factory


async def get_db() -> AsyncIterator[AsyncSession]:
    """FastAPI dependency yielding a scoped AsyncSession."""
    session_factory = get_session_factory()
    async with session_factory() as session:
        yield session


async def check_database_ready() -> bool:
    """Execute a lightweight SELECT 1 probe against PostgreSQL."""
    try:
        engine = get_engine()

        async def _probe() -> None:
            async with engine.connect() as conn:
                await conn.execute(text("SELECT 1"))

        await asyncio.wait_for(_probe(), timeout=5.0)
        return True
    except Exception:
        logger.warning("Database readiness check failed", exc_info=True)
        return False


async def dispose_engine() -> None:
    """Dispose cached async engine and reset factories (used on shutdown/tests)."""
    global _engine, _session_factory
    if _engine is not None:
        await _engine.dispose()
    _engine = None
    _session_factory = None
