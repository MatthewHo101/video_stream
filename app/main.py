from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import quote

from fastapi import FastAPI, HTTPException, Query, Request, Response
from fastapi.responses import FileResponse, JSONResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from app.config import Settings
from app.streaming import (
    NO_CACHE_HEADERS,
    build_stream_response,
    find_and_read_subtitle,
    list_directory,
    resolve_safe_path,
)
from app.thumbnails import ThumbnailService
from app.transcode import QUALITY_PRESETS, TranscodeService
from app.vault import (
    InvalidPasswordError,
    VaultConfigError,
    VaultError,
    VaultLockedError,
    VaultManager,
)

STATIC_DIR = Path(__file__).resolve().parent / "static"
APK_PATH = Path(__file__).resolve().parent.parent / "dist" / "VaultStream.apk"


class UnlockRequest(BaseModel):
    password: str


class StreamTokenRequest(BaseModel):
    path: str


def create_app(settings: Settings | None = None) -> FastAPI:
    """Create a FastAPI application wired to a VaultManager."""
    cfg = settings or Settings.from_env()
    vault = VaultManager(cfg)
    thumbs = ThumbnailService(
        ffmpeg_bin=cfg.ffmpeg_bin,
        max_bytes=cfg.thumbnail_cache_max_mb * 1024 * 1024,
    )
    transcoder = TranscodeService(
        ffmpeg_bin=cfg.ffmpeg_bin,
        ffprobe_bin=cfg.ffprobe_bin,
        max_cache_bytes=cfg.transcode_cache_max_mb * 1024 * 1024,
    )
    vault.register_on_lock(thumbs.clear_and_cancel)
    vault.register_on_lock(transcoder.clear_and_cancel)

    @asynccontextmanager
    async def lifespan(app_instance: FastAPI):
        stop_event = asyncio.Event()

        async def idle_loop() -> None:
            while not stop_event.is_set():
                try:
                    await asyncio.wait_for(stop_event.wait(), timeout=30.0)
                except asyncio.TimeoutError:
                    try:
                        await vault.check_idle_timeout()
                    except VaultError:
                        pass

        idle_task = asyncio.create_task(idle_loop())
        try:
            yield
        finally:
            stop_event.set()
            idle_task.cancel()
            try:
                await idle_task
            except asyncio.CancelledError:
                pass
            if cfg.lock_on_shutdown and vault.is_unlocked():
                try:
                    await vault.lock()
                except VaultError:
                    pass

    app = FastAPI(title="VaultStream", version="1.0.0", lifespan=lifespan)
    app.state.settings = cfg
    app.state.vault = vault
    app.state.thumbs = thumbs
    app.state.transcoder = transcoder

    def _require_unlocked() -> None:
        if not vault.is_unlocked():
            raise HTTPException(status_code=423, detail="Vault is locked")

    def _resolve_media_target(path: str, token: str | None) -> tuple[Path, str]:
        _require_unlocked()
        try:
            target = resolve_safe_path(cfg.mount_dir, path)
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        if not target.is_file():
            raise HTTPException(status_code=404, detail="File not found")
        rel = target.relative_to(cfg.mount_dir.resolve()).as_posix()
        if token is not None and not vault.verify_stream_token(rel, token):
            raise HTTPException(status_code=403, detail="Invalid or expired stream token")
        return target, rel

    @app.get("/api/health")
    async def health() -> dict[str, bool]:
        return {"ok": True}

    @app.get("/api/status")
    async def status() -> JSONResponse:
        data = vault.get_status()
        data["apk_available"] = APK_PATH.is_file()
        return JSONResponse(data, headers=NO_CACHE_HEADERS)

    @app.post("/api/unlock")
    async def unlock(body: UnlockRequest) -> JSONResponse:
        try:
            data = await vault.unlock(body.password)
            return JSONResponse(data, headers=NO_CACHE_HEADERS)
        except InvalidPasswordError as exc:
            raise HTTPException(status_code=401, detail=str(exc)) from exc
        except VaultConfigError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except VaultError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/api/lock")
    async def lock() -> JSONResponse:
        try:
            data = await vault.lock()
            return JSONResponse(data, headers=NO_CACHE_HEADERS)
        except VaultConfigError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except VaultError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/api/files")
    async def files(path: str = Query(default="")) -> JSONResponse:
        _require_unlocked()
        vault.touch()
        try:
            listing = list_directory(cfg.mount_dir, path)
            return JSONResponse(listing, headers=NO_CACHE_HEADERS)
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except NotADirectoryError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

    @app.post("/api/stream-token")
    async def create_stream_token(body: StreamTokenRequest) -> JSONResponse:
        _require_unlocked()
        try:
            target = resolve_safe_path(cfg.mount_dir, body.path)
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        if not target.is_file():
            raise HTTPException(status_code=404, detail="File not found")

        rel = target.relative_to(cfg.mount_dir.resolve()).as_posix()
        try:
            token = vault.create_stream_token(rel)
        except VaultLockedError as exc:
            raise HTTPException(status_code=423, detail=str(exc)) from exc

        url = f"/api/stream?path={quote(rel)}&token={quote(token)}"
        return JSONResponse({"token": token, "url": url}, headers=NO_CACHE_HEADERS)

    @app.api_route("/api/stream", methods=["GET", "HEAD"])
    async def stream_file(
        request: Request,
        path: str = Query(...),
        token: str | None = Query(default=None),
        download: bool = Query(default=False),
    ) -> Response:
        target, _ = _resolve_media_target(path, token)
        range_header = request.headers.get("range")
        head_only = request.method == "HEAD"
        return build_stream_response(
            vault=vault,
            target=target,
            range_header=range_header,
            head_only=head_only,
            download=download,
        )

    @app.get("/api/hls/playlist.m3u8")
    async def hls_playlist(
        path: str = Query(...),
        quality: str = Query(...),
        token: str | None = Query(default=None),
    ) -> Response:
        target, rel = _resolve_media_target(path, token)
        if quality not in QUALITY_PRESETS:
            raise HTTPException(status_code=400, detail="Unsupported quality preset")
        try:
            playlist = await transcoder.build_hls_playlist(target, rel, quality, token=token)
        except RuntimeError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        vault.touch()
        return Response(
            content=playlist,
            media_type="application/vnd.apple.mpegurl",
            headers=NO_CACHE_HEADERS,
        )

    @app.get("/api/hls/seg/{seg_index}.ts")
    async def hls_segment(
        seg_index: int,
        path: str = Query(...),
        quality: str = Query(...),
        token: str | None = Query(default=None),
    ) -> Response:
        target, rel = _resolve_media_target(path, token)
        if quality not in QUALITY_PRESETS or seg_index < 0:
            raise HTTPException(status_code=400, detail="Invalid quality or segment index")
        try:
            seg_bytes = await transcoder.get_hls_segment(target, rel, quality, seg_index)
        except RuntimeError as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc
        if seg_bytes is None:
            raise HTTPException(status_code=404, detail="Segment not found")
        vault.touch()
        return Response(content=seg_bytes, media_type="video/mp2t", headers=NO_CACHE_HEADERS)

    @app.get("/api/transcode")
    async def web_transcode(
        path: str = Query(...),
        quality: str = Query(...),
        start: float = Query(default=0.0, ge=0.0),
        token: str | None = Query(default=None),
    ) -> Response:
        target, _ = _resolve_media_target(path, token)
        if quality not in QUALITY_PRESETS:
            raise HTTPException(status_code=400, detail="Unsupported quality preset")
        return transcoder.build_web_transcode_response(
            vault=vault,
            target=target,
            quality=quality,
            start=start,
        )

    @app.get("/api/thumbnail")
    async def thumbnail(
        path: str = Query(...),
        w: int = Query(default=360, ge=120, le=640),
    ) -> Response:
        _require_unlocked()
        try:
            target = resolve_safe_path(cfg.mount_dir, path)
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        if not target.is_file():
            raise HTTPException(status_code=404, detail="File not found")

        from app.streaming import classify_extension

        category = classify_extension(target.suffix)
        if category not in {"video", "image"}:
            raise HTTPException(status_code=404, detail="No thumbnail for this file type")

        rel = target.relative_to(cfg.mount_dir.resolve()).as_posix()
        jpeg = await thumbs.get_thumbnail(target, rel, category, width=w)
        if jpeg is None:
            raise HTTPException(status_code=404, detail="Thumbnail unavailable")

        vault.touch()
        return Response(content=jpeg, media_type="image/jpeg", headers=NO_CACHE_HEADERS)

    @app.get("/api/subtitle")
    async def subtitle(path: str = Query(...)) -> Response:
        _require_unlocked()
        try:
            vtt = find_and_read_subtitle(cfg.mount_dir, path)
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        if vtt is None:
            raise HTTPException(status_code=404, detail="No subtitle found")
        return Response(
            content=vtt,
            media_type="text/vtt; charset=utf-8",
            headers=NO_CACHE_HEADERS,
        )

    app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")

    @app.get("/manifest.json")
    async def manifest() -> FileResponse:
        return FileResponse(STATIC_DIR / "manifest.json", media_type="application/manifest+json")

    @app.get("/sw.js")
    async def service_worker() -> FileResponse:
        return FileResponse(
            STATIC_DIR / "sw.js",
            media_type="application/javascript",
            headers=NO_CACHE_HEADERS,
        )

    @app.get("/download/VaultStream.apk")
    async def download_apk() -> FileResponse:
        if not APK_PATH.is_file():
            raise HTTPException(status_code=404, detail="Android APK has not been built yet")
        return FileResponse(
            APK_PATH,
            media_type="application/vnd.android.package-archive",
            filename="VaultStream.apk",
            headers=NO_CACHE_HEADERS,
        )

    @app.get("/")
    async def index() -> FileResponse:
        return FileResponse(STATIC_DIR / "index.html", media_type="text/html")

    return app


app = create_app()
