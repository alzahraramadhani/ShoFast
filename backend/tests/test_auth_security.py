"""Security tests for Device Token auth, HMAC media signing, headers, and rate limiting."""

import time
import uuid
from datetime import UTC, datetime, timedelta
from typing import Annotated

import pytest
from fastapi import Depends
from fastapi.responses import Response
from httpx import ASGITransport, AsyncClient

from app.config import get_settings
from app.db.models import Device
from app.db.session import get_db
from app.main import create_app
from app.middleware.auth import (
    generate_device_token,
    get_current_device,
    hash_device_token,
    verify_bootstrap_key,
    verify_media_access,
)
from app.middleware.security import (
    SlidingWindowRateLimiter,
    rate_limit,
    reset_rate_limiter,
)
from app.services.media_signer import (
    build_signed_media_url,
    generate_task_id,
    sign_media_params,
    validate_task_id,
    verify_signed_media_params,
)


class _ScalarResult:
    def __init__(self, value):
        self._value = value

    def scalar_one_or_none(self):
        return self._value


class _FakeAsyncSession:
    def __init__(self, devices: list[Device]):
        self._by_hash = {d.token_hash: d for d in devices}
        self.commits = 0

    async def execute(self, statement):
        params = statement.compile().params
        token_hash = next(iter(params.values()), None)
        return _ScalarResult(self._by_hash.get(token_hash))

    async def commit(self) -> None:
        self.commits += 1


@pytest.fixture(autouse=True)
def _isolated_security_env(monkeypatch):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    reset_rate_limiter()
    yield
    get_settings.cache_clear()
    reset_rate_limiter()


def test_device_token_generation_and_hashing() -> None:
    t1 = generate_device_token()
    t2 = generate_device_token()
    assert len(t1) == 64
    assert len(t2) == 64
    assert t1 != t2
    digest = hash_device_token(t1)
    assert len(digest) == 64
    assert digest != t1
    assert digest == hash_device_token(t1)


async def test_bootstrap_key_verification() -> None:
    app = create_app()

    @app.post("/_test/pair", dependencies=[Depends(verify_bootstrap_key)])
    async def _pair() -> dict[str, str]:
        return {"paired": "ok"}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        missing = await client.post("/_test/pair")
        wrong = await client.post(
            "/_test/pair",
            headers={"X-Admin-Bootstrap-Key": "wrong-bootstrap-key-0000000000000"},
        )
        ok = await client.post(
            "/_test/pair",
            headers={"X-Admin-Bootstrap-Key": "test-bootstrap-key-0123456789abcdef"},
        )

    assert missing.status_code == 401
    assert missing.json()["error"]["code"] == "UNAUTHORIZED"
    assert wrong.status_code == 401
    assert wrong.json()["error"]["code"] == "UNAUTHORIZED"
    assert ok.status_code == 200
    assert ok.json() == {"paired": "ok"}


async def test_device_bearer_auth_active_unknown_and_revoked() -> None:
    raw_active = generate_device_token()
    raw_revoked = generate_device_token()
    active_device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash=hash_device_token(raw_active),
        is_active=True,
        last_seen_at=None,
    )
    revoked_device = Device(
        id=uuid.uuid4(),
        owner_id=active_device.owner_id,
        device_name="Samsung A54",
        shopee_account_label="Akun 2",
        token_hash=hash_device_token(raw_revoked),
        is_active=False,
        last_seen_at=datetime.now(UTC) - timedelta(hours=1),
    )
    fake_db = _FakeAsyncSession([active_device, revoked_device])

    app = create_app()

    async def _override_db():
        yield fake_db

    app.dependency_overrides[get_db] = _override_db

    @app.get("/_test/me")
    async def _me(
        device: Annotated[Device, Depends(get_current_device)],
    ) -> dict[str, str]:
        return {"device_id": str(device.id)}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        missing = await client.get("/_test/me")
        bad_scheme = await client.get("/_test/me", headers={"Authorization": "Basic abc"})
        unknown = await client.get("/_test/me", headers={"Authorization": "Bearer unknown-token"})
        revoked = await client.get(
            "/_test/me", headers={"Authorization": f"Bearer {raw_revoked}"}
        )
        ok_first = await client.get(
            "/_test/me", headers={"Authorization": f"Bearer {raw_active}"}
        )
        ok_second = await client.get(
            "/_test/me", headers={"Authorization": f"Bearer {raw_active}"}
        )

    assert missing.status_code == 401
    assert missing.json()["error"]["code"] == "UNAUTHORIZED"
    assert bad_scheme.status_code == 401
    assert unknown.status_code == 401
    assert revoked.status_code == 401
    assert revoked.json()["error"]["code"] == "DEVICE_REVOKED"
    assert ok_first.status_code == 200
    assert ok_first.json()["device_id"] == str(active_device.id)
    assert ok_second.status_code == 200
    assert active_device.last_seen_at is not None
    # Throttled: 2nd call within 60s does not issue an extra DB commit
    assert fake_db.commits == 1


async def test_media_signer_and_dual_mode_access() -> None:
    task_id = generate_task_id()
    assert validate_task_id(task_id) == task_id

    for bad_id in ("../../etc/passwd", "short", "bad/slash_1234567890", "x" * 65):
        with pytest.raises(Exception) as exc_info:
            validate_task_id(bad_id)
        assert exc_info.value.code.value == "TASK_ID_INVALID"
        assert exc_info.value.status_code == 400

    now = int(time.time())
    exp, sig = sign_media_params(task_id=task_id, media_kind="video", ttl_seconds=60, now=now)
    verify_signed_media_params(task_id=task_id, media_kind="video", exp=exp, sig=sig, now=now + 10)

    # Cross-kind replay blocked
    with pytest.raises(Exception) as cross_exc:
        verify_signed_media_params(
            task_id=task_id, media_kind="thumbnail", exp=exp, sig=sig, now=now
        )
    assert cross_exc.value.code.value == "INVALID_MEDIA_SIGNATURE"

    # Expired blocked
    with pytest.raises(Exception) as exp_exc:
        verify_signed_media_params(
            task_id=task_id, media_kind="video", exp=exp, sig=sig, now=exp + 1
        )
    assert exp_exc.value.code.value == "MEDIA_SIGNATURE_EXPIRED"

    # Tampered blocked
    tampered_sig = ("0" if sig[0] != "0" else "1") + sig[1:]
    with pytest.raises(Exception) as tamp_exc:
        verify_signed_media_params(
            task_id=task_id, media_kind="video", exp=exp, sig=tampered_sig, now=now
        )
    assert tamp_exc.value.code.value == "INVALID_MEDIA_SIGNATURE"

    url = build_signed_media_url("http://192.168.1.10:8000", task_id, "thumbnail")
    assert f"/api/v1/thumbnails/{task_id}?exp=" in url

    raw_token = generate_device_token()
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash=hash_device_token(raw_token),
        is_active=True,
    )
    fake_db = _FakeAsyncSession([device])

    # Dual mode: Bearer works, signed query works, missing both rejected
    await verify_media_access(
        task_id=task_id,
        media_kind="video",
        authorization=f"Bearer {raw_token}",
        exp=None,
        sig=None,
        db=fake_db,  # type: ignore[arg-type]
    )
    await verify_media_access(
        task_id=task_id,
        media_kind="video",
        authorization=None,
        exp=exp,
        sig=sig,
        db=fake_db,  # type: ignore[arg-type]
    )
    with pytest.raises(Exception) as unauth_exc:
        await verify_media_access(
            task_id=task_id,
            media_kind="video",
            authorization=None,
            exp=None,
            sig=None,
            db=fake_db,  # type: ignore[arg-type]
        )
    assert unauth_exc.value.code.value == "UNAUTHORIZED"


async def test_security_headers_middleware_dev_and_prod(monkeypatch) -> None:
    app = create_app()

    @app.get("/_test/cached")
    async def _cached() -> Response:
        return Response(
            content=b"ok",
            headers={"Cache-Control": "public, max-age=3600"},
        )

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        r1 = await client.get("/health")
        r2 = await client.get("/_test/cached")

    assert r1.headers["X-Content-Type-Options"] == "nosniff"
    assert r1.headers["X-Frame-Options"] == "DENY"
    assert r1.headers["Referrer-Policy"] == "no-referrer"
    assert r1.headers["Cache-Control"] == "no-store"
    assert "Strict-Transport-Security" not in r1.headers
    assert r2.headers["Cache-Control"] == "public, max-age=3600"

    monkeypatch.setenv("APP_ENV", "production")
    monkeypatch.setenv("BASE_PUBLIC_URL", "https://api.shofast.example")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "prod-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "prod-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    prod_app = create_app()
    async with AsyncClient(transport=ASGITransport(app=prod_app), base_url="http://test") as client:
        r3 = await client.get("/health")
    assert r3.headers["Strict-Transport-Security"] == "max-age=31536000; includeSubDomains"


async def test_devices_pair_rate_limit_runs_before_bootstrap_auth() -> None:
    """Brute-forcing /api/v1/devices/pair with invalid keys must hit 429 after 10 attempts."""
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        for _ in range(10):
            resp = await client.post(
                "/api/v1/devices/pair",
                headers={"X-Admin-Bootstrap-Key": "wrong-bootstrap-key-attempt-00000"},
                json={"device_name": "Samsung A53"},
            )
            assert resp.status_code == 401
            assert resp.json()["error"]["code"] == "UNAUTHORIZED"

        throttled = await client.post(
            "/api/v1/devices/pair",
            headers={"X-Admin-Bootstrap-Key": "wrong-bootstrap-key-attempt-00000"},
            json={"device_name": "Samsung A53"},
        )
    assert throttled.status_code == 429
    assert throttled.json()["error"]["code"] == "RATE_LIMITED"
    assert int(throttled.headers["Retry-After"]) >= 1


async def test_sliding_window_rate_limiter_and_dependency() -> None:
    limiter = SlidingWindowRateLimiter(max_keys=3)
    assert limiter.check("pair", "1.1.1.1", max_requests=2, window_seconds=10, now=100.0) == (
        True,
        0,
    )
    assert limiter.check("pair", "1.1.1.1", max_requests=2, window_seconds=10, now=101.0) == (
        True,
        0,
    )
    allowed, retry_after = limiter.check(
        "pair", "1.1.1.1", max_requests=2, window_seconds=10, now=102.0
    )
    assert allowed is False
    assert retry_after == 8
    # Allowed again after window slides past 110.0
    assert limiter.check("pair", "1.1.1.1", max_requests=2, window_seconds=10, now=111.0) == (
        True,
        0,
    )

    app = create_app()

    @app.get("/_test/limited", dependencies=[Depends(rate_limit("test_bucket", 2, 60))])
    async def _limited() -> dict[str, str]:
        return {"ok": "yes"}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        a = await client.get("/_test/limited")
        b = await client.get("/_test/limited")
        c = await client.get("/_test/limited")

    assert a.status_code == 200
    assert b.status_code == 200
    assert c.status_code == 429
    assert c.json()["error"]["code"] == "RATE_LIMITED"
    assert int(c.headers["Retry-After"]) >= 1
