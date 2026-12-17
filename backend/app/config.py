"""Application configuration loaded from environment variables and .env."""

import ipaddress
from functools import lru_cache
from typing import Literal
from urllib.parse import urlparse

from pydantic import Field, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict

_CGNAT_NETWORK = ipaddress.ip_network("100.64.0.0/10")


def _is_non_public_production_host(hostname: str) -> bool:
    """Return True if hostname is localhost, single-label, mDNS .local, or a non-public IP."""
    host = hostname.strip().lower().rstrip(".")
    if not host or host in {"localhost", "host.docker.internal"} or host.endswith(".local"):
        return True
    try:
        ip_obj = ipaddress.ip_address(host)
    except ValueError:
        return "." not in host
    if isinstance(ip_obj, ipaddress.IPv4Address) and ip_obj in _CGNAT_NETWORK:
        return True
    return (
        ip_obj.is_private
        or ip_obj.is_loopback
        or ip_obj.is_link_local
        or ip_obj.is_unspecified
        or ip_obj.is_reserved
        or ip_obj.is_multicast
    )


def _is_valid_production_forwarded_entry(entry: str) -> bool:
    """Return True if entry is an explicit IP or non-wildcard CIDR trusted proxy range."""
    if not entry or entry == "*":
        return False
    try:
        network = ipaddress.ip_network(entry, strict=False)
    except ValueError:
        return False
    return network.prefixlen > 0


class Settings(BaseSettings):
    """Typed runtime settings for ShoFast backend."""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    app_env: Literal["development", "test", "production"] = "development"
    base_public_url: str = "http://192.168.1.10:8000"
    cors_allow_origins: str = "http://localhost:3000,http://127.0.0.1:3000"
    forwarded_allow_ips: str = "127.0.0.1"

    database_url: str = "postgresql+asyncpg://shofast:shofast@localhost:5432/shofast"
    db_pool_pre_ping: bool = True
    db_pool_recycle: int = Field(default=300, ge=30, le=3600)
    db_pool_size: int = Field(default=5, ge=1, le=50)
    db_max_overflow: int = Field(default=10, ge=0, le=50)

    admin_bootstrap_key: str = "change-me-dev-bootstrap-key-min-32-chars"
    media_signing_secret: str = "change-me-dev-media-signing-secret-32-chars"
    media_url_ttl_seconds: int = Field(default=900, ge=60, le=3600)

    llm_provider: Literal["gemini", "openai", "groq"] = "gemini"
    gemini_api_key: str = ""
    gemini_model: str = "gemini-3.5-flash-lite"
    openai_api_key: str = ""
    groq_api_key: str = ""

    temp_video_dir: str = "/tmp/shofast_cache"
    video_cache_ttl_hours: int = Field(default=24, ge=1, le=720)
    max_concurrent_ffmpeg: int = Field(default=1, ge=1, le=4)
    ffmpeg_timeout_seconds: int = Field(default=120, ge=30, le=600)
    max_download_size_mb: int = Field(default=150, ge=10, le=500)
    ytdlp_proxy: str = ""

    @model_validator(mode="after")
    def validate_production_secrets(self) -> "Settings":
        """Reject weak secrets and insecure/default LAN BASE_PUBLIC_URL in production."""
        if self.app_env == "production":
            for field_name in ("admin_bootstrap_key", "media_signing_secret"):
                val = getattr(self, field_name)
                if len(val) < 32 or val.startswith("change-me"):
                    raise ValueError(
                        f"{field_name} must be at least 32 characters and non-default in production"
                    )

            parsed = urlparse(self.base_public_url.strip())
            if (
                parsed.scheme.lower() != "https"
                or not parsed.hostname
                or parsed.username is not None
                or parsed.password is not None
                or parsed.query
                or parsed.fragment
                or _is_non_public_production_host(parsed.hostname)
            ):
                raise ValueError(
                    "base_public_url must be a valid HTTPS public or Tailscale DNS URL in "
                    "production (default LAN HTTP URLs like http://192.168.1.10:8000 are rejected)"
                )

            forwarded_entries = [
                entry.strip()
                for entry in self.forwarded_allow_ips.split(",")
                if entry.strip()
            ]
            if not forwarded_entries or not all(
                _is_valid_production_forwarded_entry(entry) for entry in forwarded_entries
            ):
                raise ValueError(
                    "forwarded_allow_ips must contain only explicit IP/CIDR ranges "
                    "(never empty, '*', '0.0.0.0/0', '::/0', or invalid hosts) in production"
                )
        return self

    @property
    def cors_origins_list(self) -> list[str]:
        """Return non-empty trimmed CORS allowlist origins."""
        return [origin.strip() for origin in self.cors_allow_origins.split(",") if origin.strip()]


@lru_cache
def get_settings() -> Settings:
    """Return cached Settings instance."""
    return Settings()
