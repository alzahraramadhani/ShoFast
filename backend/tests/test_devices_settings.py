"""Tests for Device Pairing (A53/A54), Per-Device Settings, and Unread Logs."""

import os
import uuid
from datetime import UTC, datetime, time

import pytest
from httpx import ASGITransport, AsyncClient
from sqlalchemy import text

from app.config import get_settings
from app.db.models import Device, DeviceSettings
from app.db.session import check_database_ready, dispose_engine, get_db
from app.errors import AppError, ErrorCode
from app.main import create_app
from app.middleware.auth import get_current_device, hash_device_token
from app.middleware.security import reset_rate_limiter
from app.models.schemas import DeviceResponse
from app.routers.logs import MAX_NODE_DUMP_LEN, redact_node_dump
from app.routers.settings import validate_schedule_window_feasibility


@pytest.fixture(autouse=True)
async def _isolated_env(monkeypatch):
    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("ADMIN_BOOTSTRAP_KEY", "test-bootstrap-key-0123456789abcdef")
    monkeypatch.setenv("MEDIA_SIGNING_SECRET", "test-signing-secret-0123456789abcdef")
    get_settings.cache_clear()
    reset_rate_limiter()
    await dispose_engine()
    yield
    get_settings.cache_clear()
    reset_rate_limiter()
    await dispose_engine()


def test_window_feasibility_validation() -> None:
    validate_schedule_window_feasibility(
        time(9, 0), time(17, 0), daily_quota=5, min_cooldown_minutes=45
    )

    # Inverted window
    with pytest.raises(AppError) as inv_exc:
        validate_schedule_window_feasibility(time(17, 0), time(9, 0), 5, 45)
    assert inv_exc.value.code == ErrorCode.WINDOW_INFEASIBLE
    assert inv_exc.value.status_code == 422

    # Too narrow: 09:00-11:00 = 120m; (5-1)*45 = 180 >= 120
    with pytest.raises(AppError) as narrow_exc:
        validate_schedule_window_feasibility(time(9, 0), time(11, 0), 5, 45)
    assert narrow_exc.value.code == ErrorCode.WINDOW_INFEASIBLE
    assert narrow_exc.value.status_code == 422


def test_redact_node_dump_strips_pii_and_caps_length() -> None:
    assert redact_node_dump(None) is None
    raw = (
        "Node[Tambah Produk] user=seller.test@example.com "
        "saldo=Rp 1.250.000 phone=081234567890"
    )
    redacted = redact_node_dump(raw)
    assert redacted is not None
    assert "seller.test@example.com" not in redacted
    assert "1.250.000" not in redacted
    assert "081234567890" not in redacted
    assert "Tambah Produk" in redacted
    assert redacted.count("[REDACTED]") >= 3

    oversized = redact_node_dump("a" * 5000)
    assert oversized is not None
    assert len(oversized) == MAX_NODE_DUMP_LEN


def test_device_response_excludes_token_hash() -> None:
    now = datetime.now(UTC)
    device = Device(
        id=uuid.uuid4(),
        owner_id=uuid.uuid4(),
        device_name="Samsung A53",
        shopee_account_label="Akun 1",
        token_hash=hash_device_token("secret-token-value"),
        is_active=True,
        last_seen_at=None,
        created_at=now,
    )
    dumped = DeviceResponse.model_validate(device).model_dump()
    assert "token_hash" not in dumped
    assert dumped["device_name"] == "Samsung A53"


async def test_pair_endpoint_rejects_missing_bootstrap_key_and_invalid_body() -> None:
    app = create_app()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        unauth = await client.post("/api/v1/devices/pair", json={"device_name": "Samsung A53"})
        invalid = await client.post(
            "/api/v1/devices/pair",
            headers={"X-Admin-Bootstrap-Key": "test-bootstrap-key-0123456789abcdef"},
            json={"device_name": "A"},
        )

    assert unauth.status_code == 401
    assert unauth.json()["error"]["code"] == "UNAUTHORIZED"
    assert invalid.status_code == 422
    assert invalid.json()["error"]["code"] == "VALIDATION_ERROR"


async def test_settings_put_rejects_infeasible_window_and_cross_owner_scope() -> None:
    now = datetime.now(UTC)
    owner_a = uuid.uuid4()
    owner_b = uuid.uuid4()
    device_a = Device(
        id=uuid.uuid4(),
        owner_id=owner_a,
        device_name="Samsung A53",
        shopee_account_label="Akun A",
        token_hash="a" * 64,
        is_active=True,
        created_at=now,
    )
    device_b = Device(
        id=uuid.uuid4(),
        owner_id=owner_b,
        device_name="Other Device",
        shopee_account_label="Akun B",
        token_hash="b" * 64,
        is_active=True,
        created_at=now,
    )
    settings_a = DeviceSettings(
        id=uuid.uuid4(),
        device_id=device_a.id,
        window_start_time=time(9, 0),
        window_end_time=time(17, 0),
        daily_video_quota=5,
        min_cooldown_minutes=45,
        auto_retry_max=2,
        cleanup_after_post=True,
        default_ai_style="racun shopee",
        updated_at=now,
    )

    class _FakeResult:
        def __init__(self, obj):
            self._obj = obj

        def scalar_one_or_none(self):
            return self._obj

    class _FakeDb:
        async def execute(self, stmt):
            sql_txt = str(stmt)
            params = stmt.compile().params
            first_param = next(iter(params.values()), None)
            if "FROM public.devices" in sql_txt:
                if first_param == device_b.id:
                    return _FakeResult(device_b)
                return _FakeResult(device_a)
            return _FakeResult(settings_a)

        async def commit(self) -> None:
            return None

        async def refresh(self, _obj) -> None:
            return None

    app = create_app()

    async def _override_device() -> Device:
        return device_a

    async def _override_db():
        yield _FakeDb()

    app.dependency_overrides[get_current_device] = _override_device
    app.dependency_overrides[get_db] = _override_db

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        cross_owner = await client.get(f"/api/v1/settings?device_id={device_b.id}")
        infeasible = await client.put(
            "/api/v1/settings",
            json={
                "window_start_time": "09:00:00",
                "window_end_time": "10:00:00",
                "daily_video_quota": 5,
                "min_cooldown_minutes": 45,
            },
        )

    assert cross_owner.status_code == 403
    assert cross_owner.json()["error"]["code"] == "FORBIDDEN_DEVICE_SCOPE"
    assert infeasible.status_code == 422
    assert infeasible.json()["error"]["code"] == "WINDOW_INFEASIBLE"


def test_openapi_routes_registered_for_phase_1_4() -> None:
    paths = set(create_app().openapi()["paths"].keys())
    expected = {
        "/api/v1/devices/pair",
        "/api/v1/devices",
        "/api/v1/devices/me",
        "/api/v1/devices/{device_id}/revoke",
        "/api/v1/settings",
        "/api/v1/logs",
        "/api/v1/logs/ack-read",
    }
    assert expected.issubset(paths)


async def test_live_devices_settings_logs_e2e() -> None:
    if os.getenv("GITHUB_ACTIONS") != "true" and not await check_database_ready():
        await dispose_engine()
        pytest.skip("Live postgres:16-alpine not reachable locally.")

    app = create_app()
    bootstrap_headers = {"X-Admin-Bootstrap-Key": "test-bootstrap-key-0123456789abcdef"}
    owner_id: str | None = None

    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            # 1. Pair Samsung A53 & A54
            p_a53 = await client.post(
                "/api/v1/devices/pair",
                headers=bootstrap_headers,
                json={"device_name": "Samsung A53", "shopee_account_label": "Akun 1"},
            )
            assert p_a53.status_code == 201
            a53_data = p_a53.json()
            owner_id = a53_data["device"]["owner_id"]
            a53_token = a53_data["device_token"]
            a53_headers = {"Authorization": f"Bearer {a53_token}"}

            p_a54 = await client.post(
                "/api/v1/devices/pair",
                headers=bootstrap_headers,
                json={"device_name": "Samsung A54", "shopee_account_label": "Akun 2"},
            )
            assert p_a54.status_code == 201
            a54_data = p_a54.json()
            assert a54_data["device"]["owner_id"] == owner_id
            a54_id = a54_data["device"]["id"]
            a54_token = a54_data["device_token"]
            assert a53_token != a54_token
            a54_headers = {"Authorization": f"Bearer {a54_token}"}

            # 2. List devices without token_hash leak + check /me
            devs = await client.get("/api/v1/devices", headers=a53_headers)
            assert devs.status_code == 200
            assert len(devs.json()["items"]) >= 2
            assert all("token_hash" not in item for item in devs.json()["items"])

            me = await client.get("/api/v1/devices/me", headers=a53_headers)
            assert me.status_code == 200
            assert me.json()["device"]["device_name"] == "Samsung A53"

            # 3. Update A53 settings independently from A54
            upd = await client.put(
                "/api/v1/settings",
                headers=a53_headers,
                json={"daily_video_quota": 3, "min_cooldown_minutes": 60},
            )
            assert upd.status_code == 200
            assert upd.json()["daily_video_quota"] == 3

            a54_settings = await client.get("/api/v1/settings", headers=a54_headers)
            assert a54_settings.status_code == 200
            assert a54_settings.json()["daily_video_quota"] == 5

            bad_upd = await client.put(
                "/api/v1/settings",
                headers=a53_headers,
                json={"window_start_time": "09:00:00", "window_end_time": "09:30:00"},
            )
            assert bad_upd.status_code == 422
            assert bad_upd.json()["error"]["code"] == "WINDOW_INFEASIBLE"

            # 4. Idempotent PII-redacted log creation & device-scoped ack-read
            evt_id = str(uuid.uuid4())
            log_payload = {
                "client_event_id": evt_id,
                "step_name": "ATTACH_PRODUCTS",
                "status": "error",
                "message": "Produk tidak ditemukan",
                "debug_node_dump": "User test@example.com saldo Rp 90.000 telp 081299998888",
            }
            created_log = await client.post("/api/v1/logs", headers=a53_headers, json=log_payload)
            assert created_log.status_code == 201
            dup_log = await client.post("/api/v1/logs", headers=a53_headers, json=log_payload)
            assert dup_log.status_code == 200
            assert dup_log.json()["id"] == created_log.json()["id"]

            listed = await client.get("/api/v1/logs", headers=a53_headers)
            assert listed.status_code == 200
            assert listed.json()["unread_error_count"] == 1
            dump_txt = listed.json()["items"][0]["debug_node_dump"]
            assert "test@example.com" not in dump_txt
            assert "081299998888" not in dump_txt

            # A54 cannot ack A53's unread logs
            ack_other = await client.post("/api/v1/logs/ack-read", headers=a54_headers)
            assert ack_other.status_code == 200
            assert ack_other.json()["acknowledged_count"] == 0

            ack_own = await client.post("/api/v1/logs/ack-read", headers=a53_headers)
            assert ack_own.status_code == 200
            assert ack_own.json()["acknowledged_count"] == 1

            listed_after = await client.get("/api/v1/logs", headers=a53_headers)
            assert listed_after.json()["unread_error_count"] == 0

            # 5. Revoke A54 token; A53 remains valid
            rev = await client.post(f"/api/v1/devices/{a54_id}/revoke", headers=a53_headers)
            assert rev.status_code == 200
            assert rev.json()["is_active"] is False

            a54_after = await client.get("/api/v1/devices/me", headers=a54_headers)
            assert a54_after.status_code == 401
            assert a54_after.json()["error"]["code"] == "DEVICE_REVOKED"

            a53_after = await client.get("/api/v1/devices/me", headers=a53_headers)
            assert a53_after.status_code == 200
    finally:
        if owner_id is not None:
            async for s in get_db():
                await s.execute(
                    text("DELETE FROM public.owners WHERE id = :oid"),
                    {"oid": uuid.UUID(owner_id)},
                )
                await s.commit()
                break
        await dispose_engine()
