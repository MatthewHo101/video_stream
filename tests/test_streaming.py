from __future__ import annotations

import asyncio
from pathlib import Path

import httpx
import pytest

from app.config import Settings
from app.main import create_app
from app.streaming import (
    find_and_read_subtitle,
    list_directory,
    parse_range_header,
    resolve_safe_path,
)


def test_resolve_safe_path_rejects_traversal_and_symlinks(tmp_path: Path) -> None:
    mount_dir = tmp_path / "mount"
    mount_dir.mkdir()
    outside = tmp_path / "secret.txt"
    outside.write_text("top-secret", encoding="utf-8")

    with pytest.raises(PermissionError):
        resolve_safe_path(mount_dir, "../secret.txt")

    with pytest.raises(PermissionError):
        resolve_safe_path(mount_dir, "sub/../../secret.txt")

    with pytest.raises(PermissionError):
        resolve_safe_path(mount_dir, "bad\x00path.mp4")

    link_path = mount_dir / "escape.txt"
    link_path.symlink_to(outside)
    with pytest.raises(PermissionError):
        resolve_safe_path(mount_dir, "escape.txt")

    ok = resolve_safe_path(mount_dir, "/movies/clip.mp4")
    assert ok == (mount_dir / "movies" / "clip.mp4").resolve()


def test_list_directory_sorting_and_subtitles(tmp_path: Path) -> None:
    mount_dir = tmp_path / "mount"
    mount_dir.mkdir()
    (mount_dir / "zeta").mkdir()
    (mount_dir / "Alpha").mkdir()
    (mount_dir / "movie.mp4").write_bytes(b"video-bytes")
    (mount_dir / "movie.srt").write_text(
        "1\n00:00:01,000 --> 00:00:02,500\nHello world\n",
        encoding="utf-8",
    )
    (mount_dir / "audio.mp3").write_bytes(b"mp3")
    (mount_dir / ".hidden").write_bytes(b"skip")

    listing = list_directory(mount_dir, "")
    names = [item["name"] for item in listing["items"]]
    assert names == ["Alpha", "zeta", "audio.mp3", "movie.mp4", "movie.srt"]

    movie_item = next(item for item in listing["items"] if item["name"] == "movie.mp4")
    assert movie_item["category"] == "video"
    assert movie_item["has_subtitle"] is True
    assert movie_item["has_thumbnail"] is True
    assert movie_item["mime_type"] == "video/mp4"

    vtt = find_and_read_subtitle(mount_dir, "movie.mp4")
    assert vtt is not None
    assert vtt.startswith("WEBVTT\n\n")
    assert "00:00:01.000 --> 00:00:02.500" in vtt


def test_parse_range_header_variants() -> None:
    assert parse_range_header("bytes=0-99", 1000) == (0, 99)
    assert parse_range_header("bytes=500-", 1000) == (500, 999)
    assert parse_range_header("bytes=-200", 1000) == (800, 999)
    assert parse_range_header("bytes=900-5000", 1000) == (900, 999)

    for bad in [
        "items=0-10",
        "bytes=0-10, 20-30",
        "bytes=-",
        "bytes=-0",
        "bytes=1000-1005",
        "bytes=50-10",
    ]:
        with pytest.raises(ValueError):
            parse_range_header(bad, 1000)


def test_locked_endpoints_return_423(tmp_path: Path) -> None:
    async def run() -> None:
        settings = Settings(
            cipher_dir=tmp_path / "cipher",
            mount_dir=tmp_path / "mount",
            lock_on_shutdown=False,
        )
        app = create_app(settings)
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            res_files = await client.get("/api/files")
            assert res_files.status_code == 423

            res_stream = await client.get("/api/stream", params={"path": "video.mp4"})
            assert res_stream.status_code == 423

            res_token = await client.post("/api/stream-token", json={"path": "video.mp4"})
            assert res_token.status_code == 423

            res_sub = await client.get("/api/subtitle", params={"path": "video.mp4"})
            assert res_sub.status_code == 423

            res_thumb = await client.get("/api/thumbnail", params={"path": "video.mp4"})
            assert res_thumb.status_code == 423

            res_hls = await client.get("/api/hls/playlist.m3u8", params={"path": "video.mp4", "quality": "360p"})
            assert res_hls.status_code == 423

            res_seg = await client.get("/api/hls/seg/0.ts", params={"path": "video.mp4", "quality": "360p"})
            assert res_seg.status_code == 423

            res_tc = await client.get("/api/transcode", params={"path": "video.mp4", "quality": "360p"})
            assert res_tc.status_code == 423

    asyncio.run(run())


def test_thumbnail_cache_lru_and_clear() -> None:
    from app.thumbnails import ThumbnailCache

    cache = ThumbnailCache(max_entries=2, max_bytes=2048)
    k1 = ("a.mp4", 1, 10, 360)
    k2 = ("b.mp4", 1, 10, 360)
    k3 = ("c.mp4", 1, 10, 360)

    cache.put(k1, b"x" * 900)
    cache.put(k2, b"y" * 900)
    assert cache.get(k1) is not None
    cache.put(k3, b"z" * 900)  # evicts k2 (LRU)
    assert cache.get(k2) is None
    assert cache.get(k1) is not None
    assert cache.get(k3) is not None

    cache.clear()
    assert cache.size == 0


def test_apk_download_endpoint_and_status_flag(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    import app.main as main_mod

    fake_apk = tmp_path / "VaultStream.apk"
    monkeypatch.setattr(main_mod, "APK_PATH", fake_apk)

    async def run() -> None:
        settings = Settings(
            cipher_dir=tmp_path / "cipher",
            mount_dir=tmp_path / "mount",
            lock_on_shutdown=False,
        )
        app = create_app(settings)
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
            st_missing = await client.get("/api/status")
            assert st_missing.status_code == 200
            assert st_missing.json()["apk_available"] is False

            dl_missing = await client.get("/download/VaultStream.apk")
            assert dl_missing.status_code == 404

            fake_apk.write_bytes(b"PK\x03\x04fake-apk")

            st_present = await client.get("/api/status")
            assert st_present.status_code == 200
            assert st_present.json()["apk_available"] is True

            dl_present = await client.get("/download/VaultStream.apk")
            assert dl_present.status_code == 200
            assert dl_present.content == b"PK\x03\x04fake-apk"

    asyncio.run(run())
