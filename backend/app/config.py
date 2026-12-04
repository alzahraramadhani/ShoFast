"""Application configuration loaded from environment variables and .env."""

from functools import lru_cache
from typing import Literal

from pydantic import Field, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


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
        """Reject weak or placeholder secrets when running in production."""
        if self.app_env == "production":
            for field_name in ("admin_bootstrap_key", "media_signing_secret"):
                val = getattr(self, field_name)
                if len(val) < 32 or val.startswith("change-me"):
                    raise ValueError(
                        f"{field_name} must be at least 32 characters and non-default in production"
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
