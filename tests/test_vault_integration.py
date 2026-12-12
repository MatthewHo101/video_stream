from __future__ import annotations

import asyncio
import shutil
import subprocess
from pathlib import Path

import httpx
import pytest

from app.config import Settings, _detect_binary
from app.main import create_app


def _fusermount_cmd() -> str:
    return shutil.which("fusermount3") or shutil.which("fusermount") or "fusermount3"


def _unmount_if_mounted(mount_dir: Path) -> None:
    fusermount = _fusermount_cmd()
    subprocess.run([fusermount, "-u", str(mount_dir)], check=False, capture_output=True)
    subprocess.run([fusermount, "-uz", str(mount_dir)], check=False, capture_output=True)


def test_real_gocryptfs_unlock_stream_and_lock(tmp_path: Path) -> None:
    if shutil.which("gocryptfs") is None:
        pytest.skip("gocryptfs binary is not available")

    cipher_dir = tmp_path / "cipher"
    mount_dir = tmp_path / "mount"
    cipher_dir.mkdir()
    mount_dir.mkdir()

    password = "test-vault-password-123"
    video_bytes = bytes((i * 31) % 256 for i in range(512 * 1024))
    srt_text = "1\n00:00:00,500 --> 00:00:02,000\nEncrypted test subtitle\n"

    init_proc = subprocess.run(
        ["gocryptfs", "-init", "-q", str(cipher_dir)],
        input=f"{password}\n{password}\n",
        text=True,
        capture_output=True,
        check=True,
    )
    assert init_proc.returncode == 0

    try:
        # Seed encrypted vault with a subfolder, deterministic video file, and subtitle
        subprocess.run(
            ["gocryptfs", "-q", str(cipher_dir), str(mount_dir)],
            input=f"{password}\n",
            text=True,
            capture_output=True,
            check=True,
        )
        (mount_dir / "Movies").mkdir()
        (mount_dir / "Movies" / "sample.mp4").write_bytes(video_bytes)
        (mount_dir / "Movies" / "sample.srt").write_text(srt_text, encoding="utf-8")

        ffmpeg_bin = _detect_binary("ffmpeg")
        ffprobe_bin = _detect_binary("ffprobe")
        has_ffmpeg = shutil.which(ffmpeg_bin) is not None or Path(ffmpeg_bin).is_file()
        has_ffprobe = shutil.which(ffprobe_bin) is not None or Path(ffprobe_bin).is_file()
        if has_ffmpeg:
            subprocess.run(
                [
                    ffmpeg_bin,
                    "-y",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "testsrc=duration=1:size=320x180:rate=10",
                    "-pix_fmt",
                    "yuv420p",
                    str(mount_dir / "Movies" / "real_clip.mp4"),
                ],
                check=True,
                capture_output=True,
            )

        subprocess.run([_fusermount_cmd(), "-u", str(mount_dir)], check=True, capture_output=True)

        async def run_flow() -> None:
            settings = Settings(
                cipher_dir=cipher_dir,
                mount_dir=mount_dir,
                read_only=True,
                idle_timeout_minutes=15,
                lock_on_shutdown=True,
                ffmpeg_bin=ffmpeg_bin,
                ffprobe_bin=ffprobe_bin,
            )
            app = create_app(settings)
            transport = httpx.ASGITransport(app=app)

            async with httpx.AsyncClient(transport=transport, base_url="http://test") as client:
                # 1. Locked initially
                st = await client.get("/api/status")
                assert st.status_code == 200
                st_json = st.json()
                assert st_json["locked"] is True
                assert st_json["unlocked"] is False
                assert st_json["cipher_configured"] is True

                # 2. Wrong password returns 401
                bad = await client.post("/api/unlock", json={"password": "wrong-password"})
                assert bad.status_code == 401

                # 3. Correct password unlocks
                ok = await client.post("/api/unlock", json={"password": password})
                assert ok.status_code == 200
                ok_json = ok.json()
                assert ok_json["locked"] is False
                assert ok_json["unlocked"] is True

                # 4. Browse root and Movies subfolder
                root_res = await client.get("/api/files")
                assert root_res.status_code == 200
                assert [i["name"] for i in root_res.json()["items"]] == ["Movies"]

                sub_res = await client.get("/api/files", params={"path": "Movies"})
                assert sub_res.status_code == 200
                items = sub_res.json()["items"]
                video_item = next(i for i in items if i["name"] == "sample.mp4")
                assert video_item["has_subtitle"] is True
                assert video_item["size"] == len(video_bytes)

                # 5. Subtitle conversion SRT -> WebVTT
                sub_vtt = await client.get("/api/subtitle", params={"path": "Movies/sample.mp4"})
                assert sub_vtt.status_code == 200
                assert "WEBVTT" in sub_vtt.text
                assert "00:00:00.500 --> 00:00:02.000" in sub_vtt.text

                # 6. HEAD stream metadata
                head_res = await client.head("/api/stream", params={"path": "Movies/sample.mp4"})
                assert head_res.status_code == 200
                assert head_res.headers.get("accept-ranges") == "bytes"
                assert head_res.headers.get("content-length") == str(len(video_bytes))

                # 7. Byte-range streaming (206 Partial Content)
                range_res = await client.get(
                    "/api/stream",
                    params={"path": "Movies/sample.mp4"},
                    headers={"Range": "bytes=1024-2047"},
                )
                assert range_res.status_code == 206
                assert range_res.headers.get("content-range") == f"bytes 1024-2047/{len(video_bytes)}"
                assert "no-store" in range_res.headers.get("cache-control", "")
                assert range_res.content == video_bytes[1024:2048]

                # 8. Out-of-range returns 416
                oob_res = await client.get(
                    "/api/stream",
                    params={"path": "Movies/sample.mp4"},
                    headers={"Range": f"bytes={len(video_bytes) + 10}-"},
                )
                assert oob_res.status_code == 416

                # 9. Stream token works while unlocked, fails after lock
                tok_res = await client.post(
                    "/api/stream-token",
                    json={"path": "Movies/sample.mp4"},
                )
                assert tok_res.status_code == 200
                stream_url = tok_res.json()["url"]
                tok_stream = await client.get(stream_url, headers={"Range": "bytes=0-15"})
                assert tok_stream.status_code == 206
                assert tok_stream.content == video_bytes[:16]

                # 9b. Real video thumbnail generation + RAM cache + clear on lock
                if has_ffmpeg:
                    thumb_res = await client.get(
                        "/api/thumbnail",
                        params={"path": "Movies/real_clip.mp4", "w": 240},
                    )
                    assert thumb_res.status_code == 200
                    assert thumb_res.headers.get("content-type", "").startswith("image/jpeg")
                    assert "no-store" in thumb_res.headers.get("cache-control", "")
                    assert thumb_res.content.startswith(b"\xff\xd8")
                    assert app.state.thumbs.cache.size >= 1

                # 9c. Real HLS quality transcode + RAM segment cache
                if has_ffmpeg and has_ffprobe:
                    bad_q = await client.get(
                        "/api/hls/playlist.m3u8",
                        params={"path": "Movies/real_clip.mp4", "quality": "999p"},
                    )
                    assert bad_q.status_code == 400

                    pl_res = await client.get(
                        "/api/hls/playlist.m3u8",
                        params={"path": "Movies/real_clip.mp4", "quality": "360p"},
                    )
                    assert pl_res.status_code == 200
                    assert "#EXTM3U" in pl_res.text
                    assert "#EXT-X-PLAYLIST-TYPE:VOD" in pl_res.text
                    assert "/api/hls/seg/0.ts" in pl_res.text
                    assert "no-store" in pl_res.headers.get("cache-control", "")

                    seg_res = await client.get(
                        "/api/hls/seg/0.ts",
                        params={"path": "Movies/real_clip.mp4", "quality": "360p"},
                    )
                    assert seg_res.status_code == 200
                    assert seg_res.headers.get("content-type", "").startswith("video/mp2t")
                    assert seg_res.content.startswith(b"\x47")
                    assert app.state.transcoder._segment_cache.size >= 1

                # 10. Lock unmounts vault and denies access
                lock_res = await client.post("/api/lock")
                assert lock_res.status_code == 200
                assert lock_res.json()["locked"] is True
                assert app.state.thumbs.cache.size == 0
                assert app.state.transcoder._segment_cache.size == 0

                after_files = await client.get("/api/files")
                assert after_files.status_code == 423
                after_stream = await client.get(stream_url)
                assert after_stream.status_code == 423
                after_thumb = await client.get(
                    "/api/thumbnail",
                    params={"path": "Movies/real_clip.mp4"},
                )
                assert after_thumb.status_code == 423
                after_hls = await client.get(
                    "/api/hls/playlist.m3u8",
                    params={"path": "Movies/real_clip.mp4", "quality": "360p"},
                )
                assert after_hls.status_code == 423

        asyncio.run(run_flow())
    finally:
        _unmount_if_mounted(mount_dir)
