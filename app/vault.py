from __future__ import annotations

import asyncio
import hashlib
import hmac
import os
import secrets
import time
from pathlib import Path
from typing import Callable

from app.config import Settings


class VaultError(Exception):
    """Base exception for vault mount/unmount failures."""


class VaultLockedError(VaultError):
    """Raised when an operation requires an unlocked vault."""


class VaultConfigError(VaultError):
    """Raised when the encrypted cipher directory is missing or uninitialized."""


class InvalidPasswordError(VaultError):
    """Raised when gocryptfs rejects the provided password."""


def _unescape_proc_mount_field(raw: str) -> str:
    """Decode octal escapes (e.g. \\040 for space) used in /proc/mounts."""
    out: list[str] = []
    i = 0
    length = len(raw)
    while i < length:
        if raw[i] == "\\" and i + 3 < length and all(c in "01234567" for c in raw[i + 1 : i + 4]):
            out.append(chr(int(raw[i + 1 : i + 4], 8)))
            i += 4
        else:
            out.append(raw[i])
            i += 1
    return "".join(out)


class VaultManager:
    """Manages server-side gocryptfs mounting, unmounting, and stream tokens."""

    def __init__(self, settings: Settings) -> None:
        self.settings = settings
        self._lock = asyncio.Lock()
        self._active_streams: set[asyncio.Event] = set()
        self._session_secret: bytes | None = None
        self._unlocked_at: float | None = None
        self._last_activity_at: float | None = None
        self._on_lock_callbacks: list[Callable[[], None]] = []

    def register_on_lock(self, callback: Callable[[], None]) -> None:
        self._on_lock_callbacks.append(callback)

    def _run_on_lock_callbacks(self) -> None:
        for cb in self._on_lock_callbacks:
            try:
                cb()
            except Exception:
                pass

    def is_cipher_configured(self) -> bool:
        return (self.settings.cipher_dir / "gocryptfs.conf").is_file()

    def is_unlocked(self) -> bool:
        """Return True if mount_dir is currently mounted via gocryptfs/fuse."""
        mount_resolved = str(self.settings.mount_dir.resolve())
        proc_mounts = Path("/proc/mounts")
        mounted = False

        if proc_mounts.is_file():
            try:
                content = proc_mounts.read_text(encoding="utf-8", errors="replace")
                for line in content.splitlines():
                    parts = line.split()
                    if len(parts) < 3:
                        continue
                    mountpoint = _unescape_proc_mount_field(parts[1])
                    fstype = parts[2].lower()
                    if mountpoint == mount_resolved and ("gocryptfs" in fstype or "fuse" in fstype):
                        mounted = True
                        break
            except OSError:
                mounted = os.path.ismount(mount_resolved)
        else:
            mounted = os.path.ismount(mount_resolved)

        if not mounted:
            was_active = self._session_secret is not None or self._unlocked_at is not None
            self._session_secret = None
            self._unlocked_at = None
            self._last_activity_at = None
            if was_active:
                self._run_on_lock_callbacks()

        return mounted

    def get_status(self) -> dict[str, object]:
        unlocked = self.is_unlocked()
        return {
            "locked": not unlocked,
            "unlocked": unlocked,
            "unlocked_at": self._unlocked_at,
            "last_activity_at": self._last_activity_at,
            "idle_timeout_minutes": self.settings.idle_timeout_minutes,
            "active_streams": len(self._active_streams),
            "read_only": self.settings.read_only,
            "cipher_configured": self.is_cipher_configured(),
        }

    def touch(self) -> None:
        self._last_activity_at = time.time()

    def register_stream(self) -> asyncio.Event:
        ev = asyncio.Event()
        self._active_streams.add(ev)
        self.touch()
        return ev

    def unregister_stream(self, ev: asyncio.Event) -> None:
        self._active_streams.discard(ev)
        self.touch()

    def create_stream_token(self, rel_path: str) -> str:
        if not self.is_unlocked():
            raise VaultLockedError("Vault is locked")
        if self._session_secret is None:
            self._session_secret = secrets.token_bytes(32)
        exp = int(time.time()) + self.settings.stream_token_ttl_seconds
        payload = f"{rel_path}|{exp}".encode("utf-8")
        sig = hmac.new(self._session_secret, payload, hashlib.sha256).hexdigest()
        return f"{exp}.{sig}"

    def verify_stream_token(self, rel_path: str, token: str) -> bool:
        if not self.is_unlocked() or self._session_secret is None:
            return False
        if "." not in token:
            return False
        exp_str, sig = token.split(".", 1)
        try:
            exp = int(exp_str)
        except ValueError:
            return False
        if exp < int(time.time()):
            return False
        payload = f"{rel_path}|{exp}".encode("utf-8")
        expected = hmac.new(self._session_secret, payload, hashlib.sha256).hexdigest()
        return hmac.compare_digest(sig, expected)

    async def unlock(self, password: str) -> dict[str, object]:
        if not password:
            raise InvalidPasswordError("Password is required")

        async with self._lock:
            if not self.settings.cipher_dir.is_dir() or not self.is_cipher_configured():
                raise VaultConfigError(
                    f"Encrypted vault not initialized at '{self.settings.cipher_dir}'. "
                    f"Run: gocryptfs -init {self.settings.cipher_dir}"
                )

            self.settings.mount_dir.mkdir(parents=True, exist_ok=True)

            if self.is_unlocked():
                if self._session_secret is None:
                    self._session_secret = secrets.token_bytes(32)
                if self._unlocked_at is None:
                    self._unlocked_at = time.time()
                self.touch()
                return self.get_status()

            cmd = [self.settings.gocryptfs_bin, "-q"]
            if self.settings.read_only:
                cmd.append("-ro")
            if self.settings.idle_timeout_minutes > 0:
                cmd.extend(["-idle", f"{self.settings.idle_timeout_minutes}m"])
            if self.settings.allow_other:
                cmd.append("-allow_other")
            cmd.extend([str(self.settings.cipher_dir), str(self.settings.mount_dir)])

            try:
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
            except FileNotFoundError as exc:
                raise VaultConfigError(
                    f"gocryptfs binary not found ('{self.settings.gocryptfs_bin}')"
                ) from exc

            _, stderr_bytes = await proc.communicate(input=(password + "\n").encode("utf-8"))

            if proc.returncode == 12:
                raise InvalidPasswordError("Incorrect vault password")

            if proc.returncode != 0:
                err_msg = stderr_bytes.decode("utf-8", errors="replace").strip()
                raise VaultError(err_msg or f"gocryptfs failed with exit code {proc.returncode}")

            if not self.is_unlocked():
                raise VaultError("gocryptfs exited cleanly but mount point is not active")

            now = time.time()
            self._session_secret = secrets.token_bytes(32)
            self._unlocked_at = now
            self._last_activity_at = now
            return self.get_status()

    async def _run_fusermount(self, lazy: bool = False) -> tuple[int, str]:
        flags = "-uz" if lazy else "-u"
        try:
            proc = await asyncio.create_subprocess_exec(
                self.settings.fusermount_bin,
                flags,
                str(self.settings.mount_dir),
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
        except FileNotFoundError as exc:
            raise VaultConfigError(
                f"fusermount binary not found ('{self.settings.fusermount_bin}')"
            ) from exc

        _, stderr_bytes = await proc.communicate()
        return proc.returncode or 0, stderr_bytes.decode("utf-8", errors="replace").strip()

    async def lock(self) -> dict[str, object]:
        async with self._lock:
            self._session_secret = None
            self._run_on_lock_callbacks()
            for ev in list(self._active_streams):
                ev.set()

            deadline = time.monotonic() + 1.0
            while self._active_streams and time.monotonic() < deadline:
                await asyncio.sleep(0.05)

            if self.is_unlocked():
                rc, err = await self._run_fusermount(lazy=False)
                if rc != 0:
                    await asyncio.sleep(0.2)
                    rc, err = await self._run_fusermount(lazy=False)
                if rc != 0:
                    rc, err = await self._run_fusermount(lazy=True)
                if rc != 0 or self.is_unlocked():
                    raise VaultError(err or "Failed to unmount vault cleanly")

            self._unlocked_at = None
            self._last_activity_at = None
            return self.get_status()

    async def check_idle_timeout(self) -> None:
        if self.settings.idle_timeout_minutes <= 0:
            return
        if not self.is_unlocked():
            return
        if self._active_streams:
            return
        if self._last_activity_at is None:
            return
        elapsed = time.time() - self._last_activity_at
        if elapsed >= self.settings.idle_timeout_minutes * 60:
            await self.lock()
