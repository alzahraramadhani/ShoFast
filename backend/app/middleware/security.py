"""Security response headers middleware (pure ASGI) and sliding-window rate limiter."""

import math
import time
from collections import deque
from collections.abc import Awaitable, Callable

from fastapi import Request
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.config import get_settings
from app.errors import AppError, ErrorCode


class SecurityHeadersMiddleware:
    """Pure ASGI middleware adding defensive HTTP headers without buffering SSE."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        is_prod = get_settings().app_env == "production"

        async def send_with_security_headers(message: Message) -> None:
            if message["type"] == "http.response.start":
                headers = list(message.get("headers", []))
                existing_names = {name.lower() for name, _ in headers}

                defaults: list[tuple[bytes, bytes]] = [
                    (b"x-content-type-options", b"nosniff"),
                    (b"x-frame-options", b"DENY"),
                    (b"referrer-policy", b"no-referrer"),
                ]
                if b"cache-control" not in existing_names:
                    defaults.append((b"cache-control", b"no-store"))
                if is_prod and b"strict-transport-security" not in existing_names:
                    defaults.append(
                        (b"strict-transport-security", b"max-age=31536000; includeSubDomains")
                    )

                for header_name, header_value in defaults:
                    if header_name not in existing_names:
                        headers.append((header_name, header_value))
                message["headers"] = headers
            await send(message)

        await self.app(scope, receive, send_with_security_headers)


class SlidingWindowRateLimiter:
    """Memory-bounded sliding-window rate limiter keyed by (bucket, client_key)."""

    def __init__(self, max_keys: int = 10_000) -> None:
        self.max_keys = max_keys
        self._windows: dict[tuple[str, str], deque[float]] = {}

    def check(
        self,
        bucket: str,
        key: str,
        max_requests: int,
        window_seconds: int,
        now: float | None = None,
    ) -> tuple[bool, int]:
        """Record request if allowed; return (allowed, retry_after_seconds)."""
        current = time.monotonic() if now is None else now
        cutoff = current - window_seconds
        full_key = (bucket, key)

        entries = self._windows.get(full_key)
        if entries is None:
            if len(self._windows) >= self.max_keys:
                self._evict_oldest_or_expired(cutoff)
            entries = deque()
            self._windows[full_key] = entries

        while entries and entries[0] <= cutoff:
            entries.popleft()

        if len(entries) >= max_requests:
            retry_after = max(1, math.ceil(entries[0] + window_seconds - current))
            return False, retry_after

        entries.append(current)
        return True, 0

    def _evict_oldest_or_expired(self, cutoff: float) -> None:
        empty_keys = [
            k for k, dq in self._windows.items() if not dq or dq[-1] <= cutoff
        ]
        for k in empty_keys:
            self._windows.pop(k, None)
        if len(self._windows) >= self.max_keys:
            oldest_key = next(iter(self._windows))
            self._windows.pop(oldest_key, None)

    def reset(self) -> None:
        """Clear all tracked rate-limit buckets."""
        self._windows.clear()


_rate_limiter = SlidingWindowRateLimiter()


def get_rate_limiter() -> SlidingWindowRateLimiter:
    """Return process-wide SlidingWindowRateLimiter singleton."""
    return _rate_limiter


def reset_rate_limiter() -> None:
    """Reset process-wide rate limiter state (intended for tests)."""
    _rate_limiter.reset()


def rate_limit(
    bucket: str,
    max_requests: int,
    window_seconds: int,
) -> Callable[[Request], Awaitable[None]]:
    """FastAPI dependency enforcing sliding-window rate limits per client IP."""

    async def _enforce(request: Request) -> None:
        client_host = request.client.host if request.client else "unknown"
        allowed, retry_after = _rate_limiter.check(
            bucket=bucket,
            key=client_host,
            max_requests=max_requests,
            window_seconds=window_seconds,
        )
        if not allowed:
            raise AppError(
                code=ErrorCode.RATE_LIMITED,
                message="Too many requests. Please slow down.",
                status_code=429,
                details={"retry_after_seconds": retry_after},
                headers={"Retry-After": str(retry_after)},
            )

    return _enforce
