from __future__ import annotations

import asyncio
from collections import OrderedDict
from pathlib import Path
from typing import Any

CacheKey = tuple[Any, ...]


class ThumbnailCache:
    """Bounded in-memory LRU cache for JPEG thumbnails (never persisted to disk)."""

    def __init__(self, max_entries: int = 256, max_bytes: int = 32 * 1024 * 1024) -> None:
        self.max_entries = max(1, max_entries)
        self.max_bytes = max(1024, max_bytes)
        self._items: OrderedDict[CacheKey, bytes] = OrderedDict()
        self._current_bytes = 0

    @property
    def size(self) -> int:
        return len(self._items)

    def get(self, key: CacheKey) -> bytes | None:
        val = self._items.get(key)
        if val is not None:
            self._items.move_to_end(key)
        return val

    def put(self, key: CacheKey, data: bytes) -> None:
        if len(data) > self.max_bytes:
            return
        if key in self._items:
            old = self._items.pop(key)
            self._current_bytes -= len(old)

        while (
            len(self._items) >= self.max_entries
            or self._current_bytes + len(data) > self.max_bytes
        ) and self._items:
            _, evicted = self._items.popitem(last=False)
            self._current_bytes -= len(evicted)

        self._items[key] = data
        self._current_bytes += len(data)

    def clear(self) -> None:
        self._items.clear()
        self._current_bytes = 0


class ThumbnailService:
    """Generates RAM-only JPEG thumbnails via ffmpeg pipe:1 and clears state on lock."""

    def __init__(
        self,
        ffmpeg_bin: str = "ffmpeg",
        max_bytes: int = 32 * 1024 * 1024,
    ) -> None:
        self.ffmpeg_bin = ffmpeg_bin
        self.cache = ThumbnailCache(max_entries=256, max_bytes=max_bytes)
        self._sem = asyncio.Semaphore(2)
        self._inflight: dict[CacheKey, asyncio.Task[bytes | None]] = {}
        self._active_procs: set[asyncio.subprocess.Process] = set()

    def clear_and_cancel(self) -> None:
        """Immediately purge cached thumbnails and stop active ffmpeg processes."""
        self.cache.clear()
        for proc in list(self._active_procs):
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass

    async def get_thumbnail(
        self,
        target: Path,
        rel_path: str,
        category: str,
        width: int = 360,
    ) -> bytes | None:
        if category not in {"video", "image"}:
            return None
        if category == "image" and target.suffix.lower() == ".svg":
            return None

        clamped_width = max(120, min(640, width))
        try:
            st = target.stat()
        except OSError:
            return None

        key: CacheKey = (rel_path, st.st_mtime_ns, st.st_size, clamped_width)
        cached = self.cache.get(key)
        if cached is not None:
            return cached

        task = self._inflight.get(key)
        if task is None:
            task = asyncio.create_task(
                self._extract_and_cache(key, target, category, clamped_width)
            )
            self._inflight[key] = task

        try:
            return await task
        finally:
            if self._inflight.get(key) is task and task.done():
                self._inflight.pop(key, None)

    async def _extract_and_cache(
        self,
        key: CacheKey,
        target: Path,
        category: str,
        width: int,
    ) -> bytes | None:
        async with self._sem:
            cached = self.cache.get(key)
            if cached is not None:
                return cached

            if category == "video":
                jpeg = await self._run_ffmpeg(target, width, seek_seconds=5, timeout=12.0)
                if jpeg is None:
                    jpeg = await self._run_ffmpeg(target, width, seek_seconds=0, timeout=12.0)
            else:
                jpeg = await self._run_ffmpeg(target, width, seek_seconds=None, timeout=8.0)

            if jpeg is not None:
                self.cache.put(key, jpeg)
            return jpeg

    async def _run_ffmpeg(
        self,
        target: Path,
        width: int,
        seek_seconds: int | None,
        timeout: float,
    ) -> bytes | None:
        cmd = [self.ffmpeg_bin, "-hide_banner", "-loglevel", "error"]
        if seek_seconds is not None and seek_seconds > 0:
            cmd.extend(["-ss", str(seek_seconds)])
        cmd.extend(
            [
                "-i",
                str(target),
                "-frames:v",
                "1",
                "-vf",
                f"scale='min({width},iw)':-2",
                "-q:v",
                "5",
                "-f",
                "image2pipe",
                "-vcodec",
                "mjpeg",
                "pipe:1",
            ]
        )

        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
        except (FileNotFoundError, OSError):
            return None

        self._active_procs.add(proc)
        try:
            stdout_bytes, _ = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass
                await proc.wait()
            return None
        finally:
            self._active_procs.discard(proc)

        if proc.returncode != 0 or not stdout_bytes.startswith(b"\xff\xd8"):
            return None
        return stdout_bytes
