"""Tests for FastAPI scaffold, health endpoints, error envelope, and DB config."""

import os
import uuid

import pytest
from httpx import ASGITransport, AsyncClient
from pydantic import ValidationError

from app import main as main_module
from app.config import Settings, get_settings
from app.db.session import check_database_ready, dispose_engine, normalize_async_database_url
from app.main import create_app


@pytest.fixture(autouse=True)
async def _reset_state(tmp_path, monkeypatch):
    """Isolate TEMP_VIDEO_DIR and clear cached settings/engine around each test."""
    monkeypatch.setenv("TEMP_VIDEO_DIR", str(tmp_path / "cache"))
    get_settings.cache_clear()
    await dispose_engine()
    yield
    get_settings.cache_clear()
    await dispose_engine()


async def test_health_liveness_returns_ok_and_request_id() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.get("/health")

    assert resp.status_code == 200
    assert resp.json() == {"status": "ok"}
    req_id = resp.headers.get("X-Request-ID")
    assert req_id is not None
    uuid.UUID(req_id)


async def test_health_ready_ok_when_db_healthy(monkeypatch) -> None:
    async def _ok() -> bool:
        return True

    monkeypatch.setattr(main_module, "check_database_ready", _ok)
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.get("/health/ready")

    assert resp.status_code == 200
    assert resp.json() == {"status": "ok", "database": "ok"}


async def test_health_ready_503_sanitized_when_db_down(monkeypatch) -> None:
    async def _down() -> bool:
        return False

    monkeypatch.setattr(main_module, "check_database_ready", _down)
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.get("/health/ready")

    assert resp.status_code == 503
    body = resp.json()
    assert body["error"]["code"] == "INTERNAL_ERROR"
    uuid.UUID(body["error"]["request_id"])
    lowered = resp.text.lower()
    assert "postgresql" not in lowered
    assert "password" not in lowered
    assert "database_url" not in lowered


async def test_unknown_route_returns_standardized_error_envelope() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        resp = await client.get("/api/v1/does-not-exist")

    assert resp.status_code == 404
    body = resp.json()
    assert body["error"]["code"] == "NOT_FOUND"
    uuid.UUID(body["error"]["request_id"])


def test_normalize_async_database_url_neon_sslmode() -> None:
    scheme = "postgresql"
    creds = "testuser:testpass"
    host_path = "ep-cool.us-east-2.aws.neon.tech/neondb"
    raw = f"{scheme}://{creds}@{host_path}?sslmode=require&channel_binding=require"
    url, connect_args = normalize_async_database_url(raw)
    assert url == f"postgresql+asyncpg://{creds}@{host_path}"
    assert connect_args == {"ssl": "require"}


def test_normalize_async_database_url_local_postgres() -> None:
    raw = "postgresql+asyncpg://shofast:shofast@localhost:5432/shofast"
    url, connect_args = normalize_async_database_url(raw)
    assert url == raw
    assert connect_args == {}


def test_production_settings_reject_weak_secrets() -> None:
    with pytest.raises(ValidationError):
        Settings(
            app_env="production",
            base_public_url="https://api.shofast.example",
            admin_bootstrap_key="short",
            media_signing_secret="short",
        )

    valid = Settings(
        app_env="production",
        base_public_url="https://api.shofast.example",
        admin_bootstrap_key="a" * 32,
        media_signing_secret="b" * 32,
    )
    assert valid.app_env == "production"

    tailscale_https = Settings(
        app_env="production",
        base_public_url="https://shofast-pc.tail1234.ts.net",
        admin_bootstrap_key="a" * 32,
        media_signing_secret="b" * 32,
    )
    assert tailscale_https.base_public_url == "https://shofast-pc.tail1234.ts.net"


@pytest.mark.parametrize(
    "bad_url",
    [
        "http://192.168.1.10:8000",
        "http://api.shofast.example",
        "https://192.168.1.10:8000",
        "https://127.0.0.1:8000",
        "https://localhost:8000",
        "https://10.0.0.5:8000",
        "https://100.88.12.5:8000",
        "https://shofast-pc.local:8000",
        "https://api",
        "https://api.shofast.example?foo=bar",
        "https://api.shofast.example#frag",
        "https://user:pass@api.shofast.example",
        "",
    ],
)
def test_production_settings_reject_default_or_insecure_public_url(bad_url: str) -> None:
    with pytest.raises(ValidationError, match="base_public_url"):
        Settings(
            app_env="production",
            base_public_url=bad_url,
            admin_bootstrap_key="a" * 32,
            media_signing_secret="b" * 32,
        )


def test_production_settings_reject_default_lan_url_when_omitted() -> None:
    with pytest.raises(ValidationError, match="base_public_url"):
        Settings(
            app_env="production",
            admin_bootstrap_key="a" * 32,
            media_signing_secret="b" * 32,
        )


@pytest.mark.parametrize(
    "bad_forwarded",
    [
        "",
        "   ",
        "*",
        "127.0.0.1,*",
        "0.0.0.0/0",
        "::/0",
        "172.28.0.0/24,0.0.0.0/0",
        "not-an-ip",
    ],
)
def test_production_settings_reject_wildcard_or_invalid_forwarded_allow_ips(
    bad_forwarded: str,
) -> None:
    with pytest.raises(ValidationError, match="forwarded_allow_ips"):
        Settings(
            app_env="production",
            base_public_url="https://api.shofast.example",
            admin_bootstrap_key="a" * 32,
            media_signing_secret="b" * 32,
            forwarded_allow_ips=bad_forwarded,
        )


def test_production_settings_accept_scoped_forwarded_allow_ips() -> None:
    scoped = Settings(
        app_env="production",
        base_public_url="https://api.shofast.example",
        admin_bootstrap_key="a" * 32,
        media_signing_secret="b" * 32,
        forwarded_allow_ips="172.28.0.0/24,127.0.0.1",
    )
    assert scoped.forwarded_allow_ips == "172.28.0.0/24,127.0.0.1"


async def test_openapi_docs_disabled_in_production_and_enabled_in_dev(monkeypatch) -> None:
    monkeypatch.setenv("APP_ENV", "development")
    get_settings.cache_clear()
    dev_app = create_app()
    async with AsyncClient(transport=ASGITransport(app=dev_app), base_url="http://test") as client:
        assert (await client.get("/docs")).status_code == 200
        assert (await client.get("/redoc")).status_code == 200
        assert (await client.get("/openapi.json")).status_code == 200

    monkeypatch.setenv("APP_ENV", "production")
    monkeypatch.setenv("BASE_PUBLIC_URL", "https://api.shofast.example")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "prod-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "prod-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    prod_app = create_app()
    async with AsyncClient(transport=ASGITransport(app=prod_app), base_url="http://test") as client:
        assert (await client.get("/docs")).status_code == 404
        assert (await client.get("/redoc")).status_code == 404
        assert (await client.get("/openapi.json")).status_code == 404


async def test_live_postgres_readiness_when_available() -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        pytest.skip("Live postgres:16-alpine not reachable locally.")
    assert await check_database_ready() is True
