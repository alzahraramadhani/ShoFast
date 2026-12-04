"""Domain allowlist and anti-SSRF URL/redirect validator for external TikTok and Shopee links."""

import asyncio
import ipaddress
import socket
from collections.abc import Awaitable, Callable
from typing import Literal
from urllib.parse import urljoin, urlsplit

import httpx

from app.errors import AppError, ErrorCode

UrlPlatform = Literal["tiktok", "shopee"]

MAX_URL_LENGTH = 2048
MAX_REDIRECT_HOPS = 5
ALLOWED_PORTS = frozenset({80, 443})

TIKTOK_ALLOWED_HOSTS = frozenset(
    {
        "tiktok.com",
        "www.tiktok.com",
        "m.tiktok.com",
        "vt.tiktok.com",
        "vm.tiktok.com",
    }
)
SHOPEE_ALLOWED_HOSTS = frozenset(
    {
        "shopee.co.id",
        "www.shopee.co.id",
        "s.shopee.co.id",
        "shp.ee",
        "id.shp.ee",
    }
)
PLATFORM_ALLOWLISTS: dict[UrlPlatform, frozenset[str]] = {
    "tiktok": TIKTOK_ALLOWED_HOSTS,
    "shopee": SHOPEE_ALLOWED_HOSTS,
}

DnsResolver = Callable[[str, int], Awaitable[list[str]]]


def is_public_ip(ip_str: str) -> bool:
    """Return True only if ip_str is a publicly routable IPv4/IPv6 address."""
    ip = ipaddress.ip_address(ip_str)
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return bool(
        ip.is_global
        and not (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
        )
    )


async def default_dns_resolver(hostname: str, port: int) -> list[str]:
    """Resolve hostname to unique IP strings via asyncio getaddrinfo."""
    loop = asyncio.get_running_loop()
    try:
        infos = await loop.getaddrinfo(hostname, port, type=socket.SOCK_STREAM)
    except OSError as exc:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Could not resolve hostname.",
            status_code=400,
        ) from exc

    ips = list(dict.fromkeys(info[4][0] for info in infos if info[4]))
    if not ips:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Could not resolve hostname.",
            status_code=400,
        )
    return ips


def validate_url_syntax_and_host(raw_url: str, platform: UrlPlatform) -> tuple[str, str, int]:
    """Validate URL syntax, scheme, userinfo, port, and strict platform domain allowlist."""
    url = raw_url.strip()
    if (
        not url
        or len(url) > MAX_URL_LENGTH
        or any(ord(ch) < 32 or ord(ch) == 127 for ch in url)
        or "\\" in url
    ):
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Invalid external URL format.",
            status_code=400,
        )

    parsed = urlsplit(url)
    scheme = parsed.scheme.lower()
    if scheme not in {"http", "https"}:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Only HTTP/HTTPS URLs are permitted.",
            status_code=400,
        )

    if parsed.username is not None or parsed.password is not None:
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="URL userinfo credentials are not permitted.",
            status_code=400,
        )

    try:
        port = parsed.port
    except ValueError as exc:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Invalid URL port.",
            status_code=400,
        ) from exc

    if port is not None and port not in ALLOWED_PORTS:
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Non-standard URL ports are not permitted.",
            status_code=400,
        )

    hostname = (parsed.hostname or "").lower().rstrip(".")
    if not hostname:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="URL hostname is missing.",
            status_code=400,
        )

    if hostname == "localhost" or hostname.endswith(".localhost"):
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Localhost targets are blocked.",
            status_code=400,
        )

    try:
        ipaddress.ip_address(hostname)
    except ValueError:
        pass
    else:
        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Raw IP URL targets are blocked.",
            status_code=400,
        )

    allowed_hosts = PLATFORM_ALLOWLISTS[platform]
    if hostname not in allowed_hosts:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message=f"Domain '{hostname}' is not in the {platform} allowlist.",
            status_code=400,
        )

    effective_port = port if port is not None else (443 if scheme == "https" else 80)
    return url, hostname, effective_port


async def validate_external_url(
    raw_url: str,
    platform: UrlPlatform,
    resolver: DnsResolver | None = None,
) -> str:
    """Validate URL allowlist and verify every resolved DNS IP is publicly routable."""
    url, hostname, port = validate_url_syntax_and_host(raw_url, platform)
    resolve_fn = resolver or default_dns_resolver
    ips = await resolve_fn(hostname, port)
    if not ips:
        raise AppError(
            code=ErrorCode.INVALID_URL,
            message="Could not resolve hostname.",
            status_code=400,
        )

    for ip_str in ips:
        try:
            public = is_public_ip(ip_str)
        except ValueError as exc:
            raise AppError(
                code=ErrorCode.SSRF_BLOCKED,
                message="Invalid resolved IP address.",
                status_code=400,
            ) from exc
        if not public:
            raise AppError(
                code=ErrorCode.SSRF_BLOCKED,
                message="Resolved IP address is non-public and blocked against SSRF.",
                status_code=400,
            )

    return url


async def fetch_with_safe_redirects(
    raw_url: str,
    platform: UrlPlatform,
    *,
    method: Literal["GET", "HEAD"] = "GET",
    headers: dict[str, str] | None = None,
    timeout_seconds: float = 15.0,
    max_redirects: int = MAX_REDIRECT_HOPS,
    client: httpx.AsyncClient | None = None,
    resolver: DnsResolver | None = None,
) -> tuple[str, httpx.Response]:
    """Follow HTTP redirects manually, validating every hop against SSRF before connecting."""
    current_url = raw_url

    async def _run(active_client: httpx.AsyncClient) -> tuple[str, httpx.Response]:
        nonlocal current_url
        for hop in range(max_redirects + 1):
            validated_url = await validate_external_url(
                current_url,
                platform=platform,
                resolver=resolver,
            )
            response = await active_client.request(
                method,
                validated_url,
                headers=headers,
                follow_redirects=False,
            )
            if response.status_code in {301, 302, 303, 307, 308}:
                location = response.headers.get("location")
                if location:
                    if hop >= max_redirects:
                        raise AppError(
                            code=ErrorCode.SSRF_BLOCKED,
                            message="Too many redirects.",
                            status_code=400,
                        )
                    current_url = urljoin(validated_url, location)
                    continue
            return validated_url, response

        raise AppError(
            code=ErrorCode.SSRF_BLOCKED,
            message="Too many redirects.",
            status_code=400,
        )

    if client is not None:
        return await _run(client)

    async with httpx.AsyncClient(follow_redirects=False, timeout=timeout_seconds) as managed:
        return await _run(managed)
