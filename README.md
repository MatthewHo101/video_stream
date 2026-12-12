# VaultStream

A lightweight server-side `gocryptfs` vault controller and HTTP Range video streaming Progressive Web App (PWA) for **Windows** and **Android**.

- **One-tap Unlock:** Enter your vault passphrase in the browser; the server pipes it via `stdin` to `gocryptfs` and mounts the decrypted view.
- **Browse & Stream:** Navigate folders, preview documents/images/audio, and stream videos with `206 Partial Content` byte-range seeking and automatic `.srt` / `.vtt` subtitle loading.
- **External Player Support:** Launch streams directly in **VLC** or Android media players (`intent://` / `vlc://`) using short-lived HMAC stream URLs for codecs browsers don't decode natively (e.g., MKV, HEVC, DTS).
- **One-tap Lock:** Immediately cancels active stream file handles, clears session tokens, and unmounts the FUSE mount via `fusermount3 -u` (with `-uz` fallback).
- **Zero-Cache Streaming:** API and media responses include `Cache-Control: no-store`, and the PWA service worker never caches `/api/*`.

---

## Architecture

```
Windows / Android Browser (PWA)
   │
   ├── POST /api/unlock   ──► pipes passphrase via stdin ──► gocryptfs -ro -idle 30m <cipher> <mount>
   ├── GET  /api/files    ──► reads directory tree from <mount>
   ├── GET  /api/stream   ──► HTTP Range (206) streaming directly from <mount>
   └── POST /api/lock     ──► cancels active streams & runs fusermount3 -u <mount>
```

---

## Quick Start (Linux Server)

### 1. Prerequisites
- Linux host with `/dev/fuse`
- `gocryptfs` and `fuse3` (`fusermount3`)
- Python 3.11+

```bash
sudo apt update && sudo apt install -y gocryptfs fuse3 python3-venv
```

### 2. Initialize a `gocryptfs` Vault (if you don't already have one)

```bash
mkdir -p vault_cipher vault_mount
gocryptfs -init vault_cipher
```

To add videos into your encrypted vault, temporarily mount it, copy files in, and unmount:

```bash
gocryptfs vault_cipher vault_mount
cp /path/to/videos/* vault_mount/
fusermount3 -u vault_mount
```

### 3. Configure & Run

```bash
cp .env.example .env
# Edit .env if your vault_cipher / vault_mount paths are elsewhere

python3 -m venv .venv
.venv/bin/pip install -r requirements.txt
.venv/bin/uvicorn app.main:app --host 0.0.0.0 --port 8080
```

---

## Using on Windows & Android

### Windows
1. Open `http://<your-server-ip>:8080` (or your Tailscale/HTTPS URL) in Edge or Chrome.
2. Click the **Install app** icon in the address bar to install **VaultStream** as a desktop app.
3. Click **Unlock Vault**, enter your passphrase, and click any video to stream. For MKV/HEVC files, click **Open in VLC** or **Copy Stream URL** and paste into VLC/mpv.

### Android (PWA)
1. Open the server URL in Chrome on Android.
2. Tap **⋮ → Add to Home screen** (Install app) to use VaultStream full-screen.
3. For MP4/WebM files, play directly in the app. For MKV/HEVC/AC3/DTS files, tap **Open in Android Player** or **Open in VLC** to hand the stream directly to VLC or MX Player.

---

## Android Native App (APK)

The `android/` directory contains a native Kotlin Android client powered by **Media3 ExoPlayer** and **Biometric/PIN** passphrase storage (`AndroidKeyStore`).

### Build Locally with Docker
```bash
docker build -f android/Dockerfile.build -t vaultstream-android-builder android
docker run --rm \
  -v "$PWD/android:/workspace" \
  -v vaultstream-gradle-cache:/root/.gradle \
  vaultstream-android-builder \
  gradle assembleDebug --no-daemon --max-workers=2

mkdir -p dist
cp android/app/build/outputs/apk/debug/app-debug.apk dist/VaultStream.apk
```
Once `dist/VaultStream.apk` exists on the server, open `http://<server-ip>:8080/download/VaultStream.apk` (or tap **Download Android App (.apk)** on the VaultStream lock screen) on your phone to install it.

### Build on GitHub Actions
Pushing changes under `android/` triggers [.github/workflows/android-apk.yml](.github/workflows/android-apk.yml), which builds and uploads `VaultStream-debug-apk` as a workflow artifact.

---

## Docker (Optional)

```bash
mkdir -p vault_cipher vault_mount
# Ensure vault_cipher is initialized with `gocryptfs -init vault_cipher`
docker compose up -d --build
```

---

## Security Recommendations

- **Run behind a private VPN or HTTPS:** Use **Tailscale** or **WireGuard** (or a TLS reverse proxy like Caddy/Nginx) so your vault passphrase and video streams are encrypted in transit.
- **Keep `VAULT_READ_ONLY=true`:** Prevents accidental deletion or modification from clients while unlocked.
- **Keep `VAULT_IDLE_TIMEOUT_MINUTES=30`:** Automatically locks the vault if you forget to click **Lock Vault** after finishing.
