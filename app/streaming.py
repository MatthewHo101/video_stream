from __future__ import annotations

import asyncio
import mimetypes
import re
from pathlib import Path
from typing import AsyncIterator

from fastapi import Response
from fastapi.responses import StreamingResponse

from app.vault import VaultManager

CHUNK_SIZE = 256 * 1024  # 256 KB
TOUCH_INTERVAL_BYTES = 2 * 1024 * 1024  # 2 MB

VIDEO_EXTS = {".mp4", ".m4v", ".webm", ".mkv", ".mov", ".avi", ".ts", ".ogv", ".flv", ".wmv"}
AUDIO_EXTS = {".mp3", ".m4a", ".flac", ".ogg", ".wav", ".opus", ".aac"}
IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".svg"}
TEXT_EXTS = {".txt", ".md", ".json", ".log", ".srt", ".vtt", ".pdf"}

EXPLICIT_MIME_TYPES = {
    ".mp4": "video/mp4",
    ".m4v": "video/mp4",
    ".webm": "video/webm",
    ".mkv": "video/x-matroska",
    ".mov": "video/quicktime",
    ".avi": "video/x-msvideo",
    ".ts": "video/mp2t",
    ".ogv": "video/ogg",
    ".flv": "video/x-flv",
    ".wmv": "video/x-ms-wmv",
    ".mp3": "audio/mpeg",
    ".m4a": "audio/mp4",
    ".flac": "audio/flac",
    ".ogg": "audio/ogg",
    ".wav": "audio/wav",
    ".opus": "audio/opus",
    ".aac": "audio/aac",
    ".srt": "text/plain; charset=utf-8",
    ".vtt": "text/vtt; charset=utf-8",
    ".md": "text/markdown; charset=utf-8",
}

NO_CACHE_HEADERS = {
    "Cache-Control": "no-store, no-cache, must-revalidate",
    "Pragma": "no-cache",
}

_SRT_TIME_RE = re.compile(r"(\d{2}:\d{2}:\d{2}),(\d{3})")


def resolve_safe_path(mount_dir: Path, rel_path: str) -> Path:
    """Resolve a user-supplied relative path strictly inside mount_dir."""
    if "\x00" in rel_path:
        raise PermissionError("Invalid path")

    cleaned = rel_path.lstrip("/")
    mount_root = mount_dir.resolve()
    target = (mount_root / cleaned).resolve() if cleaned else mount_root

    if target != mount_root and not target.is_relative_to(mount_root):
        raise PermissionError("Path escapes vault mount directory")

    return target


def classify_extension(suffix: str) -> str:
    ext = suffix.lower()
    if ext in VIDEO_EXTS:
        return "video"
    if ext in AUDIO_EXTS:
        return "audio"
    if ext in IMAGE_EXTS:
        return "image"
    if ext in TEXT_EXTS:
        return "document"
    return "other"


def guess_mime_type(path: Path) -> str:
    ext = path.suffix.lower()
    if ext in EXPLICIT_MIME_TYPES:
        return EXPLICIT_MIME_TYPES[ext]
    guessed, _ = mimetypes.guess_type(path.name)
    return guessed or "application/octet-stream"


def list_directory(mount_dir: Path, rel_path: str = "") -> dict[str, object]:
    """Return sorted directory contents and breadcrumbs for rel_path."""
    mount_root = mount_dir.resolve()
    target = resolve_safe_path(mount_root, rel_path)
    if not target.exists():
        raise FileNotFoundError("Directory not found")
    if not target.is_dir():
        raise NotADirectoryError("Path is not a directory")

    norm_rel = "" if target == mount_root else target.relative_to(mount_root).as_posix()
    parent = ""
    if norm_rel:
        parent_path = target.parent
        parent = "" if parent_path == mount_root else parent_path.relative_to(mount_root).as_posix()

    breadcrumbs: list[dict[str, str]] = [{"name": "Vault", "path": ""}]
    if norm_rel:
        acc: list[str] = []
        for part in norm_rel.split("/"):
            acc.append(part)
            breadcrumbs.append({"name": part, "path": "/".join(acc)})

    entries = list(target.iterdir())
    names_in_dir = {entry.name for entry in entries}

    dirs: list[dict[str, object]] = []
    files: list[dict[str, object]] = []

    for entry in entries:
        if entry.name.startswith("."):
            continue
        item_rel = entry.relative_to(mount_root).as_posix()
        try:
            stat = entry.stat()
        except OSError:
            continue

        if entry.is_dir():
            dirs.append(
                {
                    "name": entry.name,
                    "path": item_rel,
                    "is_dir": True,
                    "category": "folder",
                    "size": 0,
                    "mtime": int(stat.st_mtime),
                    "mime_type": "inode/directory",
                    "has_subtitle": False,
                    "has_thumbnail": False,
                }
            )
        elif entry.is_file():
            category = classify_extension(entry.suffix)
            has_sub = False
            if category == "video":
                stem = entry.stem
                has_sub = f"{stem}.vtt" in names_in_dir or f"{stem}.srt" in names_in_dir
            files.append(
                {
                    "name": entry.name,
                    "path": item_rel,
                    "is_dir": False,
                    "category": category,
                    "size": stat.st_size,
                    "mtime": int(stat.st_mtime),
                    "mime_type": guess_mime_type(entry),
                    "has_subtitle": has_sub,
                    "has_thumbnail": category in {"video", "image"},
                }
            )

    dirs.sort(key=lambda item: str(item["name"]).lower())
    files.sort(key=lambda item: str(item["name"]).lower())

    return {
        "path": norm_rel,
        "parent": parent,
        "breadcrumbs": breadcrumbs,
        "items": dirs + files,
    }


def parse_range_header(range_header: str, file_size: int) -> tuple[int, int]:
    """Parse a single HTTP Range header into inclusive (start, end) byte offsets."""
    if file_size <= 0:
        raise ValueError("Cannot satisfy range on empty file")

    header = range_header.strip()
    if not header.lower().startswith("bytes="):
        raise ValueError("Unsupported range unit")

    spec = header[6:].strip()
    if "," in spec or "-" not in spec:
        raise ValueError("Multi-part or malformed byte range")

    start_str, end_str = spec.split("-", 1)
    start_str = start_str.strip()
    end_str = end_str.strip()

    if not start_str and not end_str:
        raise ValueError("Empty byte range")

    if not start_str:
        # Suffix range: bytes=-N (last N bytes)
        suffix_len = int(end_str)
        if suffix_len <= 0:
            raise ValueError("Suffix range must be positive")
        start = max(0, file_size - suffix_len)
        end = file_size - 1
        return start, end

    start = int(start_str)
    if start < 0 or start >= file_size:
        raise ValueError("Range start out of bounds")

    if not end_str:
        end = file_size - 1
    else:
        end = int(end_str)
        if end < start:
            raise ValueError("Range end precedes start")
        end = min(end, file_size - 1)

    return start, end


def find_and_read_subtitle(mount_dir: Path, video_rel_path: str) -> str | None:
    """Locate a sibling .vtt or .srt subtitle and return WebVTT text."""
    target = resolve_safe_path(mount_dir, video_rel_path)
    if not target.is_file():
        return None

    vtt_path = target.with_suffix(".vtt")
    if vtt_path.is_file():
        return vtt_path.read_text(encoding="utf-8", errors="replace")

    srt_path = target.with_suffix(".srt")
    if srt_path.is_file():
        raw = srt_path.read_text(encoding="utf-8-sig", errors="replace")
        converted = _SRT_TIME_RE.sub(r"\1.\2", raw.replace("\r\n", "\n"))
        return f"WEBVTT\n\n{converted}"

    return None


def build_stream_response(
    vault: VaultManager,
    target: Path,
    range_header: str | None,
    head_only: bool = False,
    download: bool = False,
) -> Response:
    """Build a Range-aware, lock-cancellable file stream response."""
    file_size = target.stat().st_size
    media_type = guess_mime_type(target)

    headers: dict[str, str] = {
        "Accept-Ranges": "bytes",
        **NO_CACHE_HEADERS,
    }
    if download:
        safe_name = target.name.replace('"', "_")
        headers["Content-Disposition"] = f'attachment; filename="{safe_name}"'

    status_code = 200
    start = 0
    end = max(0, file_size - 1)
    content_length = file_size

    if range_header:
        try:
            start, end = parse_range_header(range_header, file_size)
        except ValueError:
            return Response(
                status_code=416,
                headers={
                    "Content-Range": f"bytes */{file_size}",
                    **NO_CACHE_HEADERS,
                },
            )
        status_code = 206
        content_length = (end - start) + 1
        headers["Content-Range"] = f"bytes {start}-{end}/{file_size}"

    headers["Content-Length"] = str(content_length)

    if head_only or file_size == 0:
        vault.touch()
        return Response(status_code=status_code, media_type=media_type, headers=headers)

    async def stream_gen() -> AsyncIterator[bytes]:
        cancel_ev = vault.register_stream()
        fh = None
        bytes_since_touch = 0
        try:
            fh = await asyncio.to_thread(open, target, "rb")
            if start > 0:
                await asyncio.to_thread(fh.seek, start)
            remaining = content_length
            while remaining > 0 and not cancel_ev.is_set():
                to_read = min(CHUNK_SIZE, remaining)
                chunk = await asyncio.to_thread(fh.read, to_read)
                if not chunk:
                    break
                remaining -= len(chunk)
                bytes_since_touch += len(chunk)
                if bytes_since_touch >= TOUCH_INTERVAL_BYTES:
                    vault.touch()
                    bytes_since_touch = 0
                yield chunk
        finally:
            if fh is not None:
                await asyncio.to_thread(fh.close)
            vault.unregister_stream(cancel_ev)

    return StreamingResponse(
        stream_gen(),
        status_code=status_code,
        media_type=media_type,
        headers=headers,
    )
