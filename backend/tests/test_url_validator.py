"""Adversarial SSRF and domain allowlist tests for url_validator."""

import httpx
import pytest

from app.errors import AppError, ErrorCode
from app.services.url_validator import (
    fetch_with_safe_redirects,
    is_public_ip,
    validate_external_url,
)


async def _public_resolver(_hostname: str, _port: int) -> list[str]:
    return ["93.184.216.34"]


async def test_valid_tiktok_and_shopee_urls_pass() -> None:
    tiktok_urls = [
        "https://vt.tiktok.com/ZS2x9qLM7/",
        "https://vm.tiktok.com/ZM6abc123/",
        "https://www.tiktok.com/@user/video/7384910293847561",
        "https://m.tiktok.com/v/7384910293847561.html",
        "http://vt.tiktok.com/ZS2x9qLM7/",
    ]
    shopee_urls = [
        "https://shopee.co.id/Serum-Acne-i.123.456",
        "https://www.shopee.co.id/product/123/456",
        "https://s.shopee.co.id/7zX9abc123",
        "https://shp.ee/abcdef",
        "https://id.shp.ee/abcdef",
    ]

    for url in tiktok_urls:
        assert await validate_external_url(url, "tiktok", resolver=_public_resolver) == url
    for url in shopee_urls:
        assert await validate_external_url(url, "shopee", resolver=_public_resolver) == url


@pytest.mark.parametrize(
    "bad_url",
    [
        "",
        "   ",
        "file:///etc/passwd",
        "ftp://vt.tiktok.com/video",
        "gopher://127.0.0.1:6379/_INFO",
        "javascript:alert(1)",
        "https://vt.tiktok.com/abc\r\nHost: evil.com",
        "https://vt.tiktok.com\\@evil.com",
        "https://vt.tiktok.com/" + ("a" * 2050),
    ],
)
async def test_rejects_non_http_schemes_and_control_chars(bad_url: str) -> None:
    with pytest.raises(AppError) as exc_info:
        await validate_external_url(bad_url, "tiktok", resolver=_public_resolver)
    assert exc_info.value.code == ErrorCode.INVALID_URL
    assert exc_info.value.status_code == 400


@pytest.mark.parametrize(
    "bad_url",
    [
        "https://tiktok.com@127.0.0.1/",
        "https://vt.tiktok.com:pass@evil.com/video",
        "https://tiktok.com:8080/video",
        "https://shopee.co.id:5432/product",
    ],
)
async def test_rejects_userinfo_spoofing_and_nonstandard_ports(bad_url: str) -> None:
    with pytest.raises(AppError) as exc_info:
        await validate_external_url(bad_url, "tiktok", resolver=_public_resolver)
    assert exc_info.value.code == ErrorCode.SSRF_BLOCKED
    assert exc_info.value.status_code == 400


@pytest.mark.parametrize(
    ("platform", "bad_url", "expected_code"),
    [
        ("tiktok", "https://eviltiktok.com/video", ErrorCode.INVALID_URL),
        ("tiktok", "https://tiktok.com.evil.com/video", ErrorCode.INVALID_URL),
        ("tiktok", "https://shopee.co.id/item", ErrorCode.INVALID_URL),
        ("shopee", "https://vt.tiktok.com/abc", ErrorCode.INVALID_URL),
        ("tiktok", "http://127.0.0.1/", ErrorCode.SSRF_BLOCKED),
        ("shopee", "http://169.254.169.254/latest/meta-data/", ErrorCode.SSRF_BLOCKED),
        ("tiktok", "http://[::1]/", ErrorCode.SSRF_BLOCKED),
        ("shopee", "http://localhost/", ErrorCode.SSRF_BLOCKED),
        ("shopee", "http://api.localhost/", ErrorCode.SSRF_BLOCKED),
    ],
)
async def test_rejects_domain_spoofing_ip_literals_and_cross_platform(
    platform: str, bad_url: str, expected_code: ErrorCode
) -> None:
    with pytest.raises(AppError) as exc_info:
        await validate_external_url(bad_url, platform, resolver=_public_resolver)  # type: ignore[arg-type]
    assert exc_info.value.code == expected_code


@pytest.mark.parametrize(
    "resolved_ips",
    [
        ["127.0.0.1"],
        ["10.0.0.1"],
        ["172.16.0.1"],
        ["192.168.1.10"],
        ["169.254.169.254"],
        ["100.64.0.5"],
        ["0.0.0.0"],
        ["::1"],
        ["fc00::1"],
        ["fe80::1"],
        ["::ffff:127.0.0.1"],
        ["::ffff:169.254.169.254"],
        ["93.184.216.34", "10.0.0.5"],
    ],
)
async def test_blocks_all_non_public_resolved_ips_including_mapped_ipv6(
    resolved_ips: list[str],
) -> None:
    assert all(not is_public_ip(ip) for ip in resolved_ips if ip != "93.184.216.34")

    async def _evil_resolver(_hostname: str, _port: int) -> list[str]:
        return resolved_ips

    with pytest.raises(AppError) as exc_info:
        await validate_external_url(
            "https://vt.tiktok.com/ZS2x9qLM7/",
            "tiktok",
            resolver=_evil_resolver,
        )
    assert exc_info.value.code == ErrorCode.SSRF_BLOCKED
    assert exc_info.value.status_code == 400


async def test_safe_redirect_follower_valid_chain() -> None:
    seen: list[str] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        if request.url.host == "s.shopee.co.id":
            return httpx.Response(
                302,
                headers={
                    "Location": "https://shopee.co.id/Serum-Acne-i.123456.789012345"
                },
            )
        return httpx.Response(200, text="<html><title>Serum Acne</title></html>")

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_handler), follow_redirects=False
    ) as client:
        final_url, response = await fetch_with_safe_redirects(
            "https://s.shopee.co.id/7zX9abc123",
            platform="shopee",
            client=client,
            resolver=_public_resolver,
        )

    assert final_url == "https://shopee.co.id/Serum-Acne-i.123456.789012345"
    assert response.status_code == 200
    assert seen == [
        "https://s.shopee.co.id/7zX9abc123",
        "https://shopee.co.id/Serum-Acne-i.123456.789012345",
    ]


async def test_safe_redirect_follower_blocks_ssrf_hop_before_request() -> None:
    seen: list[str] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        return httpx.Response(
            302,
            headers={"Location": "http://169.254.169.254/latest/meta-data/"},
        )

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_handler), follow_redirects=False
    ) as client:
        with pytest.raises(AppError) as exc_info:
            await fetch_with_safe_redirects(
                "https://s.shopee.co.id/7zX9abc123",
                platform="shopee",
                client=client,
                resolver=_public_resolver,
            )

    assert exc_info.value.code == ErrorCode.SSRF_BLOCKED
    assert seen == ["https://s.shopee.co.id/7zX9abc123"]


async def test_safe_redirect_follower_blocks_evil_domain_and_redirect_loop() -> None:
    def _evil_domain_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(302, headers={"Location": "https://evil.example.com/steal"})

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_evil_domain_handler), follow_redirects=False
    ) as client:
        with pytest.raises(AppError) as exc_info:
            await fetch_with_safe_redirects(
                "https://s.shopee.co.id/7zX9abc123",
                platform="shopee",
                client=client,
                resolver=_public_resolver,
            )
        assert exc_info.value.code == ErrorCode.INVALID_URL

    def _loop_handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(302, headers={"Location": "https://s.shopee.co.id/loop"})

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(_loop_handler), follow_redirects=False
    ) as client:
        with pytest.raises(AppError) as loop_exc:
            await fetch_with_safe_redirects(
                "https://s.shopee.co.id/loop",
                platform="shopee",
                max_redirects=3,
                client=client,
                resolver=_public_resolver,
            )
        assert loop_exc.value.code == ErrorCode.SSRF_BLOCKED
