from __future__ import annotations

import os
import shutil
from dataclasses import dataclass
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parent.parent


def load_dotenv(env_path: Path | None = None) -> None:
    """Populate unset environment variables from a .env file if present."""
    path = env_path or (PROJECT_ROOT / ".env")
    if not path.is_file():
        return

    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        key = key.strip()
        value = value.strip()
        if len(value) >= 2 and value[0] == value[-1] and value[0] in {"'", '"'}:
            value = value[1:-1]
        if key and key not in os.environ:
            os.environ[key] = value


def _parse_bool(value: str | None, default: bool) -> bool:
    if value is None:
        return default
    normalized = value.strip().lower()
    if normalized in {"1", "true", "yes", "on"}:
        return True
    if normalized in {"0", "false", "no", "off"}:
        return False
    return default


def _parse_int(value: str | None, default: int) -> int:
    if value is None or not value.strip():
        return default
    return int(value.strip())


def _resolve_path(raw: str | None, default_rel: str) -> Path:
    path = Path(raw.strip()) if raw and raw.strip() else (PROJECT_ROOT / default_rel)
    if not path.is_absolute():
        path = PROJECT_ROOT / path
    return path


def _detect_fusermount() -> str:
    return shutil.which("fusermount3") or shutil.which("fusermount") or "fusermount3"


def _detect_binary(name: str) -> str:
    found = shutil.which(name)
    if found:
        return found
    local_bin = Path.home() / ".local" / "bin" / name
    if local_bin.is_file() and os.access(local_bin, os.X_OK):
        return str(local_bin)
    return name


@dataclass(frozen=True)
class Settings:
    """Runtime configuration for the vault and streaming server."""

    cipher_dir: Path
    mount_dir: Path
    read_only: bool = True
    idle_timeout_minutes: int = 30
    lock_on_shutdown: bool = True
    allow_other: bool = False
    gocryptfs_bin: str = "gocryptfs"
    fusermount_bin: str = "fusermount3"
    ffmpeg_bin: str = "ffmpeg"
    ffprobe_bin: str = "ffprobe"
    thumbnail_cache_max_mb: int = 32
    transcode_cache_max_mb: int = 48
    host: str = "0.0.0.0"
    port: int = 8080
    stream_token_ttl_seconds: int = 3600

    @classmethod
    def from_env(cls, env_path: Path | None = None) -> "Settings":
        load_dotenv(env_path)
        return cls(
            cipher_dir=_resolve_path(os.getenv("VAULT_CIPHER_DIR"), "vault_cipher"),
            mount_dir=_resolve_path(os.getenv("VAULT_MOUNT_DIR"), "vault_mount"),
            read_only=_parse_bool(os.getenv("VAULT_READ_ONLY"), True),
            idle_timeout_minutes=max(0, _parse_int(os.getenv("VAULT_IDLE_TIMEOUT_MINUTES"), 30)),
            lock_on_shutdown=_parse_bool(os.getenv("VAULT_LOCK_ON_SHUTDOWN"), True),
            allow_other=_parse_bool(os.getenv("VAULT_ALLOW_OTHER"), False),
            gocryptfs_bin=os.getenv("GOCRYPTFS_BIN", "gocryptfs").strip() or "gocryptfs",
            fusermount_bin=os.getenv("FUSERMOUNT_BIN", "").strip() or _detect_fusermount(),
            ffmpeg_bin=os.getenv("FFMPEG_BIN", "").strip() or _detect_binary("ffmpeg"),
            ffprobe_bin=os.getenv("FFPROBE_BIN", "").strip() or _detect_binary("ffprobe"),
            thumbnail_cache_max_mb=max(1, _parse_int(os.getenv("THUMBNAIL_CACHE_MAX_MB"), 32)),
            transcode_cache_max_mb=max(4, _parse_int(os.getenv("TRANSCODE_CACHE_MAX_MB"), 48)),
            host=os.getenv("HOST", "0.0.0.0").strip() or "0.0.0.0",
            port=_parse_int(os.getenv("PORT"), 8080),
            stream_token_ttl_seconds=max(60, _parse_int(os.getenv("STREAM_TOKEN_TTL_SECONDS"), 3600)),
        )
