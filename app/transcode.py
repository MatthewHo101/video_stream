from __future__ import annotations

import asyncio
import math
from pathlib import Path
from typing import AsyncIterator
from urllib.parse import quote

from fastapi.responses import StreamingResponse

from app.streaming import CHUNK_SIZE, NO_CACHE_HEADERS
from app.thumbnails import ThumbnailCache
from app.vault import VaultManager

HLS_SEGMENT_SECONDS = 6

QUALITY_PRESETS: dict[str, dict[str, object]] = {
    "720p": {
        "label": "720p",
        "height": 720,
        "crf": 24,
        "maxrate": "2000k",
        "bufsize": "4000k",
        "audio_bitrate": "128k",
    },
    "480p": {
        "label": "480p",
        "height": 480,
        "crf": 26,
        "maxrate": "900k",
        "bufsize": "1800k",
        "audio_bitrate": "96k",
    },
    "360p": {
        "label": "360p",
        "height": 360,
        "crf": 28,
        "maxrate": "450k",
        "bufsize": "900k",
        "audio_bitrate": "64k",
    },
}


class TranscodeService:
    """RAM-only server-side transcoding for data-saving HLS and Web MP4 streams."""

    def __init__(
        self,
        ffmpeg_bin: str = "ffmpeg",
        ffprobe_bin: str = "ffprobe",
        max_cache_bytes: int = 48 * 1024 * 1024,
    ) -> None:
        self.ffmpeg_bin = ffmpeg_bin
        self.ffprobe_bin = ffprobe_bin
        self._duration_cache: dict[tuple[str, int, int], float] = {}
        self._segment_cache = ThumbnailCache(max_entries=128, max_bytes=max_cache_bytes)
        self._sem = asyncio.Semaphore(2)
        self._active_procs: set[asyncio.subprocess.Process] = set()
        self._inflight: dict[tuple[str, int, int, str, int], asyncio.Task[bytes | None]] = {}

    def clear_and_cancel(self) -> None:
        """Purge all cached segments/durations from RAM and terminate active transcoders."""
        self._duration_cache.clear()
        self._segment_cache.clear()
        for proc in list(self._active_procs):
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass

    async def probe_duration(self, target: Path, rel_path: str) -> float:
        st = target.stat()
        key = (rel_path, st.st_mtime_ns, st.st_size)
        cached = self._duration_cache.get(key)
        if cached is not None:
            return cached

        cmd = [
            self.ffprobe_bin,
            "-v",
            "error",
            "-show_entries",
            "format=duration",
            "-of",
            "default=noprint_wrappers=1:nokey=1",
            str(target),
        ]
        try:
            proc = await asyncio.create_subprocess_exec(
                *cmd,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
        except (FileNotFoundError, OSError) as exc:
            raise RuntimeError(f"ffprobe unavailable: {exc}") from exc

        self._active_procs.add(proc)
        try:
            stdout_bytes, _ = await asyncio.wait_for(proc.communicate(), timeout=10.0)
        except asyncio.TimeoutError as exc:
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass
                await proc.wait()
            raise RuntimeError("ffprobe timed out") from exc
        finally:
            self._active_procs.discard(proc)

        if proc.returncode != 0:
            raise RuntimeError("ffprobe failed to inspect video duration")

        try:
            duration = float(stdout_bytes.decode("utf-8", errors="replace").strip())
        except ValueError as exc:
            raise RuntimeError("Invalid duration from ffprobe") from exc

        if duration <= 0.0 or not math.isfinite(duration):
            raise RuntimeError("Video reports non-positive duration")

        if len(self._duration_cache) >= 512:
            self._duration_cache.clear()
        self._duration_cache[key] = duration
        return duration

    async def build_hls_playlist(
        self,
        target: Path,
        rel_path: str,
        quality: str,
        token: str | None = None,
    ) -> str:
        if quality not in QUALITY_PRESETS:
            raise ValueError(f"Unsupported quality preset: {quality}")

        duration = await self.probe_duration(target, rel_path)
        segment_count = max(1, math.ceil(duration / HLS_SEGMENT_SECONDS))
        token_qs = f"&token={quote(token)}" if token else ""
        encoded_path = quote(rel_path)

        lines = [
            "#EXTM3U",
            "#EXT-X-VERSION:3",
            f"#EXT-X-TARGETDURATION:{HLS_SEGMENT_SECONDS + 1}",
            "#EXT-X-MEDIA-SEQUENCE:0",
            "#EXT-X-PLAYLIST-TYPE:VOD",
        ]

        for idx in range(segment_count):
            start = idx * HLS_SEGMENT_SECONDS
            seg_dur = min(float(HLS_SEGMENT_SECONDS), max(0.5, duration - start))
            lines.append(f"#EXTINF:{seg_dur:.3f},")
            lines.append(
                f"/api/hls/seg/{idx}.ts?path={encoded_path}&quality={quote(quality)}{token_qs}"
            )

        lines.append("#EXT-X-ENDLIST")
        return "\n".join(lines) + "\n"

    async def get_hls_segment(
        self,
        target: Path,
        rel_path: str,
        quality: str,
        seg_index: int,
    ) -> bytes | None:
        if quality not in QUALITY_PRESETS or seg_index < 0:
            raise ValueError("Invalid quality or segment index")

        st = target.stat()
        key = (rel_path, st.st_mtime_ns, st.st_size, quality, seg_index)
        cached = self._segment_cache.get(key)
        if cached is not None:
            return cached

        task = self._inflight.get(key)
        if task is None:
            task = asyncio.create_task(
                self._transcode_hls_segment(key, target, rel_path, quality, seg_index)
            )
            self._inflight[key] = task

        try:
            return await task
        finally:
            if self._inflight.get(key) is task and task.done():
                self._inflight.pop(key, None)

    async def _transcode_hls_segment(
        self,
        key: tuple[str, int, int, str, int],
        target: Path,
        rel_path: str,
        quality: str,
        seg_index: int,
    ) -> bytes | None:
        preset = QUALITY_PRESETS[quality]
        duration = await self.probe_duration(target, rel_path)
        start = seg_index * HLS_SEGMENT_SECONDS
        if start >= duration:
            return None

        seg_dur = min(float(HLS_SEGMENT_SECONDS), max(0.5, duration - start))

        async with self._sem:
            cached = self._segment_cache.get(key)
            if cached is not None:
                return cached

            cmd = [
                self.ffmpeg_bin,
                "-hide_banner",
                "-loglevel",
                "error",
                "-ss",
                f"{start:.3f}",
                "-i",
                str(target),
                "-t",
                f"{seg_dur:.3f}",
                "-map",
                "0:v:0",
                "-map",
                "0:a:0?",
                "-vf",
                f"scale=-2:'min({preset['height']},ih)'",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-crf",
                str(preset["crf"]),
                "-maxrate",
                str(preset["maxrate"]),
                "-bufsize",
                str(preset["bufsize"]),
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                "aac",
                "-b:a",
                str(preset["audio_bitrate"]),
                "-ac",
                "2",
                "-f",
                "mpegts",
                "-muxdelay",
                "0",
                "-output_ts_offset",
                f"{start:.3f}",
                "pipe:1",
            ]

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
                stdout_bytes, _ = await asyncio.wait_for(proc.communicate(), timeout=25.0)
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

            if proc.returncode != 0 or not stdout_bytes.startswith(b"\x47"):
                return None

            self._segment_cache.put(key, stdout_bytes)
            return stdout_bytes

    def build_web_transcode_response(
        self,
        vault: VaultManager,
        target: Path,
        quality: str,
        start: float = 0.0,
    ) -> StreamingResponse:
        if quality not in QUALITY_PRESETS:
            raise ValueError(f"Unsupported quality preset: {quality}")

        preset = QUALITY_PRESETS[quality]
        seek_start = max(0.0, start)

        async def stream_gen() -> AsyncIterator[bytes]:
            cancel_ev = vault.register_stream()
            proc: asyncio.subprocess.Process | None = None
            try:
                cmd = [self.ffmpeg_bin, "-hide_banner", "-loglevel", "error"]
                if seek_start > 0.0:
                    cmd.extend(["-ss", f"{seek_start:.3f}"])
                cmd.extend(
                    [
                        "-i",
                        str(target),
                        "-map",
                        "0:v:0",
                        "-map",
                        "0:a:0?",
                        "-vf",
                        f"scale=-2:'min({preset['height']},ih)'",
                        "-c:v",
                        "libx264",
                        "-preset",
                        "veryfast",
                        "-crf",
                        str(preset["crf"]),
                        "-maxrate",
                        str(preset["maxrate"]),
                        "-bufsize",
                        str(preset["bufsize"]),
                        "-pix_fmt",
                        "yuv420p",
                        "-c:a",
                        "aac",
                        "-b:a",
                        str(preset["audio_bitrate"]),
                        "-ac",
                        "2",
                        "-movflags",
                        "frag_keyframe+empty_moov+default_base_moof",
                        "-f",
                        "mp4",
                        "pipe:1",
                    ]
                )
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                self._active_procs.add(proc)
                assert proc.stdout is not None
                bytes_since_touch = 0
                while not cancel_ev.is_set():
                    chunk = await proc.stdout.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    bytes_since_touch += len(chunk)
                    if bytes_since_touch >= 1024 * 1024:
                        vault.touch()
                        bytes_since_touch = 0
                    yield chunk
            finally:
                if proc is not None:
                    self._active_procs.discard(proc)
                    if proc.returncode is None:
                        try:
                            proc.kill()
                        except ProcessLookupError:
                            pass
                        await proc.wait()
                vault.unregister_stream(cancel_ev)

        return StreamingResponse(
            stream_gen(),
            status_code=200,
            media_type="video/mp4",
            headers=NO_CACHE_HEADERS,
        )
