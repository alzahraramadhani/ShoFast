"""Tests for SSRF-safe Shopee URL resolver, OpenGraph parser, 403 slug fallback, and anti-bot."""

import uuid
from datetime import UTC, datetime
from pathlib import Path

import httpx
import pytest
from httpx import ASGITransport, AsyncClient

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.errors import AppError, ErrorCode
from app.main import create_app
from app.middleware.auth import generate_device_token, hash_device_token
from app.services.shopee_parser import (
    extract_ids_and_slug_from_url,
    parse_public_opengraph,
    resolve_shopee_product,
)


@pytest.fixture(autouse=True)
def _isolated_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    yield
    get_settings.cache_clear()


async def _public_dns(_host: str, _port: int) -> list[str]:
    return ["104.18.20.30"]


def test_extract_ids_and_slug_from_url_formats() -> None:
    canonical = (
        "https://shopee.co.id/Skintific-5X-Ceramide-Barrier-Repair-Gel-30g-i.123456.987654321"
    )
    assert extract_ids_and_slug_from_url(canonical) == (
        "123456",
        "987654321",
        "Skintific 5X Ceramide Barrier Repair Gel 30g",
    )

    encoded = "https://shopee.co.id/Sepatu%20Lari%20Pria_Murah-i.555.777?sp_atk=abc"
    assert extract_ids_and_slug_from_url(encoded) == ("555", "777", "Sepatu Lari Pria Murah")

    assert extract_ids_and_slug_from_url("https://shopee.co.id/product/111/222") == (
        "111",
        "222",
        "Produk Shopee 222",
    )
    assert extract_ids_and_slug_from_url("https://shopee.co.id/universal-link/product/33/44") == (
        "33",
        "44",
        "Produk Shopee 44",
    )
    assert extract_ids_and_slug_from_url("https://s.shopee.co.id/abc123") == (
        "",
        "",
        "Produk Shopee",
    )


def test_parse_public_opengraph_extracts_fields_and_strips_suffix() -> None:
    html_doc = """
    <html>
      <head>
        <meta property="og:title" content="Skintific 5X Ceramide 30g | Shopee Indonesia" />
        <meta property="og:image" content="https://down-id.img.susercontent.com/file/img123" />
        <meta property="product:price:amount" content="139000.00" />
      </head>
    </html>
    """
    parsed = parse_public_opengraph(html_doc)
    assert parsed["title"] == "Skintific 5X Ceramide 30g"
    assert parsed["thumbnail_url"] == "https://down-id.img.susercontent.com/file/img123"
    assert parsed["price"] == 139000

    wall_html = "<html><head><title>Login | Shopee Indonesia</title></head></html>"
    wall_parsed = parse_public_opengraph(wall_html)
    assert wall_parsed["title"] == ""


async def test_resolve_canonical_opengraph_200() -> None:
    url = "https://shopee.co.id/Skintific-5X-Ceramide-Gel-i.12345.67890"
    html_body = (
        '<html><head><meta property="og:title" content="Skintific 5X Ceramide Gel - Shopee" />'
        '<meta property="og:image" content="https://down-id.img.susercontent.com/file/abc" />'
        '<meta property="product:price:amount" content="129000" /></head></html>'
    )

    def _handler(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text=html_body)

    async with httpx.AsyncClient(transport=httpx.MockTransport(_handler)) as client:
        resolved = await resolve_shopee_product(url, client=client, resolver=_public_dns)

    assert resolved.shopee_url == url
    assert resolved.resolved_url == url
    assert resolved.shop_id == "12345"
    assert resolved.item_id == "67890"
    assert resolved.product_name == "Skintific 5X Ceramide Gel"
    assert resolved.price == 129000
    assert resolved.commission_rate is None
    assert resolved.thumbnail_url == "https://down-id.img.susercontent.com/file/abc"
    assert resolved.resolution_source == "opengraph"


async def test_resolve_shortlink_redirect_with_http_403_falls_back_to_slug() -> None:
    short_url = "https://s.shopee.co.id/8fXyZ123"
    canonical = "https://shopee.co.id/Kaos-Polos-Cotton-Combed-30s-i.445566.77889900"

    def _handler(request: httpx.Request) -> httpx.Response:
        if str(request.url) == short_url:
            return httpx.Response(302, headers={"Location": canonical})
        return httpx.Response(403, text="Forbidden by anti-bot WAF")

    async with httpx.AsyncClient(transport=httpx.MockTransport(_handler)) as client:
        resolved = await resolve_shopee_product(short_url, client=client, resolver=_public_dns)

    assert resolved.shopee_url == short_url
    assert resolved.resolved_url == canonical
    assert resolved.shop_id == "445566"
    assert resolved.item_id == "77889900"
    assert resolved.product_name == "Kaos Polos Cotton Combed 30s"
    assert resolved.resolution_source == "slug_fallback"
    assert resolved.price is None


async def test_resolve_network_timeout_falls_back_cleanly() -> None:
    url = "https://shopee.co.id/Tas-Selempang-Mini-i.1122.3344"

    def _handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectTimeout("timed out", request=request)

    async with httpx.AsyncClient(transport=httpx.MockTransport(_handler)) as client:
        resolved = await resolve_shopee_product(url, client=client, resolver=_public_dns)

    assert resolved.shop_id == "1122"
    assert resolved.item_id == "3344"
    assert resolved.product_name == "Tas Selempang Mini"
    assert resolved.resolution_source == "slug_fallback"


async def test_resolve_blocks_ssrf_and_unsafe_redirect_hops() -> None:
    with pytest.raises(AppError) as bad_host:
        await resolve_shopee_product(
            "https://evil-shopee.example.com/item-i.1.2",
            resolver=_public_dns,
        )
    assert bad_host.value.code == ErrorCode.INVALID_URL
    assert bad_host.value.status_code == 400

    short_url = "https://s.shopee.co.id/ssrfhop"

    def _redirect_private(_request: httpx.Request) -> httpx.Response:
        return httpx.Response(302, headers={"Location": "http://127.0.0.1/latest/meta-data"})

    async with httpx.AsyncClient(transport=httpx.MockTransport(_redirect_private)) as client:
        with pytest.raises(AppError) as ssrf_hop:
            await resolve_shopee_product(short_url, client=client, resolver=_public_dns)
    assert ssrf_hop.value.code == ErrorCode.SSRF_BLOCKED
    assert ssrf_hop.value.status_code == 400


async def test_resolve_product_endpoint_auth_and_403_resilience(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    raw_token = generate_device_token()
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash=hash_device_token(raw_token),
        is_active=True,
        created_at=datetime.now(UTC),
    )

    class _Result:
        def __init__(self, obj):
            self._obj = obj

        def scalar_one_or_none(self):
            return self._obj

    class _FakeDb:
        async def execute(self, stmt):
            params = stmt.compile().params
            first = next(iter(params.values()), None)
            if first == device.token_hash:
                return _Result(device)
            return _Result(None)

        async def commit(self) -> None:
            return None

    async def _fake_resolve(url: str):
        return await resolve_shopee_product(
            url,
            client=httpx.AsyncClient(
                transport=httpx.MockTransport(
                    lambda req: httpx.Response(403, text="Forbidden")
                )
            ),
            resolver=_public_dns,
        )

    monkeypatch.setattr("app.routers.shopee.resolve_shopee_product", _fake_resolve)

    app = create_app()

    async def _override_db():
        yield _FakeDb()

    app.dependency_overrides[get_db] = _override_db

    target = "https://shopee.co.id/Mouse-Wireless-Silent-i.9090.1010"
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        unauth = await client.post("/api/v1/shopee/resolve-product", json={"shopee_url": target})
        assert unauth.status_code == 401

        ok = await client.post(
            "/api/v1/shopee/resolve-product",
            headers={"Authorization": f"Bearer {raw_token}"},
            json={"shopee_url": target},
        )
        assert ok.status_code == 200
        body = ok.json()
        assert body["shop_id"] == "9090"
        assert body["item_id"] == "1010"
        assert body["product_name"] == "Mouse Wireless Silent"
        assert body["resolution_source"] == "slug_fallback"


def test_no_shopee_private_api_or_cookie_usage() -> None:
    backend_root = Path(__file__).resolve().parents[1]
    targets = (
        backend_root / "app" / "services" / "shopee_parser.py",
        backend_root / "app" / "routers" / "shopee.py",
    )
    forbidden_terms = (
        "/api/v4",
        "af-ac-enc-dat",
        "x-sap-ri",
        "cookie",
        "user-agent",
        "commission_report",
        "seller.shopee",
    )
    for file_path in targets:
        source = file_path.read_text(encoding="utf-8").lower()
        for term in forbidden_terms:
            assert term not in source, f"Forbidden anti-bot term {term!r} found in {file_path}"
