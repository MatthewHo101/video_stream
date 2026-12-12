(() => {
  const statusBadge = document.getElementById("status-badge");
  const metaInfo = document.getElementById("meta-info");
  const topLockBtn = document.getElementById("top-lock-btn");
  const lockedView = document.getElementById("locked-view");
  const unlockedView = document.getElementById("unlocked-view");
  const setupHint = document.getElementById("setup-hint");
  const unlockError = document.getElementById("unlock-error");
  const unlockForm = document.getElementById("unlock-form");
  const passwordInput = document.getElementById("password-input");
  const togglePwBtn = document.getElementById("toggle-pw-btn");
  const unlockSubmitBtn = document.getElementById("unlock-submit-btn");
  const apkDownloadLink = document.getElementById("apk-download-link");

  const breadcrumbsEl = document.getElementById("breadcrumbs");
  const searchInput = document.getElementById("search-input");
  const refreshBtn = document.getElementById("refresh-btn");
  const browserError = document.getElementById("browser-error");
  const fileListEl = document.getElementById("file-list");
  const emptyStateEl = document.getElementById("empty-state");

  const viewerModal = document.getElementById("viewer-modal");
  const modalBackdrop = document.getElementById("modal-backdrop");
  const closeModalBtn = document.getElementById("close-modal-btn");
  const viewerTitle = document.getElementById("viewer-title");
  const viewerStage = document.getElementById("viewer-stage");
  const qualitySelect = document.getElementById("quality-select");
  const skipSettingBtn = document.getElementById("skip-setting-btn");
  const androidPlayerBtn = document.getElementById("android-player-btn");
  const vlcPlayerBtn = document.getElementById("vlc-player-btn");
  const copyUrlBtn = document.getElementById("copy-url-btn");
  const downloadBtn = document.getElementById("download-btn");
  const viewerHint = document.getElementById("viewer-hint");
  const viewModeSelect = document.getElementById("view-mode-select");

  const VIEW_MODE_KEY = "vaultstream_view_mode";
  const SKIP_SECONDS_KEY = "vaultstream_skip_seconds";
  const QUALITY_KEY = "vaultstream_playback_quality";
  const VALID_VIEW_MODES = ["list", "icons", "grid2", "grid3", "grid4", "large"];
  const VALID_QUALITIES = ["original", "720p", "480p", "360p"];

  let currentPath = "";
  let currentItems = [];
  let currentStreamUrl = "";
  let currentOpenedItem = null;
  let wasUnlocked = null;
  let activeVideoEl = null;
  let skipToastTimer = null;

  let storedView = localStorage.getItem(VIEW_MODE_KEY) || "grid2";
  if (storedView === "grid") storedView = "grid2";
  let viewMode = VALID_VIEW_MODES.includes(storedView) ? storedView : "grid2";

  let skipSeconds = parseInt(localStorage.getItem(SKIP_SECONDS_KEY) || "10", 10);
  if (!Number.isFinite(skipSeconds) || skipSeconds < 1 || skipSeconds > 300) skipSeconds = 10;

  let playbackQuality = localStorage.getItem(QUALITY_KEY) || "original";
  if (!VALID_QUALITIES.includes(playbackQuality)) playbackQuality = "original";

  const ICONS = {
    folder: "📁",
    video: "🎬",
    audio: "🎵",
    image: "🖼️",
    document: "📄",
    other: "📦"
  };

  function formatBytes(bytes) {
    if (!bytes) return "0 B";
    const units = ["B", "KB", "MB", "GB", "TB"];
    let idx = 0;
    let val = bytes;
    while (val >= 1024 && idx < units.length - 1) {
      val /= 1024;
      idx += 1;
    }
    return `${val.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
  }

  function showError(el, msg) {
    if (!msg) {
      el.textContent = "";
      el.classList.add("hidden");
      return;
    }
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  function stopAndCloseViewer() {
    const mediaEls = viewerStage.querySelectorAll("video, audio");
    mediaEls.forEach((media) => {
      try {
        media.pause();
        media.removeAttribute("src");
        media.load();
      } catch (_) {}
    });
    viewerStage.innerHTML = "";
    activeVideoEl = null;
    currentOpenedItem = null;
    if (skipToastTimer) {
      clearTimeout(skipToastTimer);
      skipToastTimer = null;
    }
    currentStreamUrl = "";
    qualitySelect.classList.add("hidden");
    skipSettingBtn.classList.add("hidden");
    androidPlayerBtn.classList.add("hidden");
    vlcPlayerBtn.classList.add("hidden");
    viewerHint.textContent = "";
    viewerModal.classList.add("hidden");
  }

  function applyViewMode(mode) {
    const normalized = mode === "grid" ? "grid2" : mode;
    viewMode = VALID_VIEW_MODES.includes(normalized) ? normalized : "grid2";
    localStorage.setItem(VIEW_MODE_KEY, viewMode);
    fileListEl.classList.remove(
      "view-list",
      "view-icons",
      "view-grid2",
      "view-grid3",
      "view-grid4",
      "view-large"
    );
    fileListEl.classList.add(`view-${viewMode}`);
    if (viewModeSelect) {
      viewModeSelect.value = viewMode;
    }
  }

  function updateSkipSettingLabel() {
    skipSettingBtn.textContent = `Skip: ${skipSeconds}s`;
  }

  function showSkipToast(side, label) {
    const existing = viewerStage.querySelector(".skip-toast");
    if (existing) existing.remove();
    const toast = document.createElement("div");
    toast.className = `skip-toast ${side}`;
    toast.textContent = label;
    viewerStage.appendChild(toast);
    if (skipToastTimer) clearTimeout(skipToastTimer);
    skipToastTimer = setTimeout(() => {
      toast.remove();
      skipToastTimer = null;
    }, 650);
  }

  function seekActiveVideo(deltaSeconds) {
    if (!activeVideoEl) return;
    const duration = Number.isFinite(activeVideoEl.duration) ? activeVideoEl.duration : Infinity;
    const next = Math.max(0, Math.min(duration, (activeVideoEl.currentTime || 0) + deltaSeconds));
    activeVideoEl.currentTime = next;
    const side = deltaSeconds < 0 ? "left" : "right";
    const text = deltaSeconds < 0 ? `« ${deltaSeconds}s` : `+${deltaSeconds}s »`;
    showSkipToast(side, text);
  }

  function clearBrowserState() {
    stopAndCloseViewer();
    currentItems = [];
    currentPath = "";
    fileListEl.innerHTML = "";
    breadcrumbsEl.innerHTML = "";
    searchInput.value = "";
    showError(browserError, "");
  }

  function applyVaultStatus(status) {
    const unlocked = Boolean(status.unlocked);
    const timeoutText = status.idle_timeout_minutes > 0
      ? `auto-lock ${status.idle_timeout_minutes}m`
      : "no auto-lock";
    const modeText = status.read_only ? "read-only" : "read-write";
    metaInfo.textContent = `gocryptfs · ${modeText} · ${timeoutText}`;

    setupHint.classList.toggle("hidden", Boolean(status.cipher_configured));
    if (apkDownloadLink) {
      apkDownloadLink.classList.toggle("hidden", !Boolean(status.apk_available));
    }

    if (unlocked) {
      statusBadge.textContent = "Unlocked";
      statusBadge.className = "badge badge-unlocked";
      topLockBtn.classList.remove("hidden");
      lockedView.classList.add("hidden");
      unlockedView.classList.remove("hidden");
      if (wasUnlocked !== true) {
        loadFiles(currentPath);
      }
    } else {
      statusBadge.textContent = "Locked";
      statusBadge.className = "badge badge-locked";
      topLockBtn.classList.add("hidden");
      unlockedView.classList.add("hidden");
      lockedView.classList.remove("hidden");
      if (wasUnlocked === true) {
        clearBrowserState();
      }
    }
    wasUnlocked = unlocked;
  }

  async function fetchStatus() {
    try {
      const res = await fetch("/api/status", { cache: "no-store" });
      if (!res.ok) return;
      const status = await res.json();
      applyVaultStatus(status);
    } catch (_) {}
  }

  async function loadFiles(path = "") {
    showError(browserError, "");
    try {
      const res = await fetch(`/api/files?path=${encodeURIComponent(path)}`, {
        cache: "no-store"
      });
      if (res.status === 423) {
        await fetchStatus();
        return;
      }
      if (!res.ok) {
        const err = await res.json().catch(() => ({}));
        showError(browserError, err.detail || `Failed to list files (${res.status})`);
        return;
      }
      const data = await res.json();
      currentPath = data.path;
      currentItems = data.items || [];
      renderBreadcrumbs(data.breadcrumbs || []);
      renderFiles();
    } catch (err) {
      showError(browserError, err.message || "Network error loading files");
    }
  }

  function renderBreadcrumbs(crumbs) {
    breadcrumbsEl.innerHTML = "";
    crumbs.forEach((crumb, idx) => {
      if (idx > 0) {
        const sep = document.createElement("span");
        sep.className = "crumb-sep";
        sep.textContent = "/";
        breadcrumbsEl.appendChild(sep);
      }
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "crumb-btn";
      btn.textContent = crumb.name;
      btn.addEventListener("click", () => loadFiles(crumb.path));
      breadcrumbsEl.appendChild(btn);
    });
  }

  function renderFiles() {
    const query = searchInput.value.trim().toLowerCase();
    const filtered = query
      ? currentItems.filter((item) => item.name.toLowerCase().includes(query))
      : currentItems;

    fileListEl.innerHTML = "";
    emptyStateEl.classList.toggle("hidden", filtered.length > 0);

    filtered.forEach((item) => {
      const btn = document.createElement("button");
      btn.type = "button";
      btn.className = "file-card";

      const thumbWrap = document.createElement("div");
      thumbWrap.className = "file-thumb-wrap";

      const fallback = document.createElement("div");
      fallback.className = "file-thumb-fallback";
      fallback.textContent = ICONS[item.category] || ICONS.other;
      thumbWrap.appendChild(fallback);

      if (item.has_thumbnail) {
        const thumbWidth = viewMode === "large"
          ? 560
          : (viewMode === "icons" || viewMode === "grid4" ? 180 : (viewMode === "grid3" ? 240 : 360));
        const img = document.createElement("img");
        img.className = "file-thumb";
        img.loading = "lazy";
        img.alt = "";
        img.src = `/api/thumbnail?path=${encodeURIComponent(item.path)}&w=${thumbWidth}`;
        img.addEventListener("load", () => {
          fallback.classList.add("hidden");
        });
        img.addEventListener("error", () => {
          img.remove();
          fallback.classList.remove("hidden");
        });
        thumbWrap.appendChild(img);
      }

      const meta = document.createElement("div");
      meta.className = "file-meta";

      const name = document.createElement("div");
      name.className = "file-name";
      name.textContent = item.name;
      name.title = item.name;

      const info = document.createElement("div");
      info.className = "file-info";
      info.textContent = item.is_dir
        ? "Folder"
        : `${item.category.toUpperCase()} · ${formatBytes(item.size)}${item.has_subtitle ? " · CC" : ""}`;

      meta.appendChild(name);
      meta.appendChild(info);
      btn.appendChild(thumbWrap);
      btn.appendChild(meta);

      btn.addEventListener("click", () => {
        if (item.is_dir) {
          loadFiles(item.path);
        } else {
          openItem(item);
        }
      });

      fileListEl.appendChild(btn);
    });
  }

  async function buildStreamUrls(itemPath) {
    const fallbackPath = `/api/stream?path=${encodeURIComponent(itemPath)}`;
    try {
      const res = await fetch("/api/stream-token", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ path: itemPath })
      });
      if (res.ok) {
        const data = await res.json();
        return new URL(data.url, window.location.origin).href;
      }
    } catch (_) {}
    return new URL(fallbackPath, window.location.origin).href;
  }

  function videoUrlForQuality(itemPath, directUrl, quality, startSeconds = 0) {
    if (quality === "original") return directUrl;
    const base = `/api/transcode?path=${encodeURIComponent(itemPath)}&quality=${encodeURIComponent(quality)}`;
    const withStart = startSeconds > 0 ? `${base}&start=${startSeconds.toFixed(1)}` : base;
    return new URL(withStart, window.location.origin).href;
  }

  function applyVideoSource(video, item, directUrl, quality, resumeAt = 0, autoPlay = false) {
    const srcUrl = videoUrlForQuality(item.path, directUrl, quality, quality === "original" ? 0 : resumeAt);
    currentStreamUrl = srcUrl;
    video.src = srcUrl;
    if (quality === "original" && resumeAt > 0) {
      video.addEventListener(
        "loadedmetadata",
        () => {
          try {
            video.currentTime = resumeAt;
          } catch (_) {}
          if (autoPlay) video.play().catch(() => {});
        },
        { once: true }
      );
    } else if (autoPlay) {
      video.play().catch(() => {});
    }
  }

  async function openItem(item) {
    stopAndCloseViewer();
    currentOpenedItem = item;
    viewerTitle.textContent = item.name;
    viewerModal.classList.remove("hidden");

    const absoluteStreamUrl = await buildStreamUrls(item.path);
    currentStreamUrl = absoluteStreamUrl;
    const downloadUrl = `/api/stream?path=${encodeURIComponent(item.path)}&download=1`;
    downloadBtn.href = downloadUrl;
    downloadBtn.setAttribute("download", item.name);

    if (item.category === "video") {
      const video = document.createElement("video");
      video.controls = true;
      video.playsInline = true;
      video.preload = "metadata";
      video.dataset.directUrl = absoluteStreamUrl;

      if (item.has_subtitle) {
        const track = document.createElement("track");
        track.kind = "subtitles";
        track.label = "Subtitles";
        track.srclang = "en";
        track.default = true;
        track.src = `/api/subtitle?path=${encodeURIComponent(item.path)}`;
        video.appendChild(track);
      }

      applyVideoSource(video, item, absoluteStreamUrl, playbackQuality, 0, false);

      viewerStage.appendChild(video);
      activeVideoEl = video;
      qualitySelect.value = playbackQuality;
      qualitySelect.classList.remove("hidden");
      updateSkipSettingLabel();
      skipSettingBtn.classList.remove("hidden");

      let lastTapTime = 0;
      let lastTapSide = "";
      video.addEventListener("touchend", (event) => {
        if (event.changedTouches.length !== 1) return;
        const rect = video.getBoundingClientRect();
        const x = event.changedTouches[0].clientX - rect.left;
        const side = x < rect.width * 0.4 ? "left" : (x > rect.width * 0.6 ? "right" : "");
        const now = Date.now();
        if (side && side === lastTapSide && now - lastTapTime < 320) {
          event.preventDefault();
          seekActiveVideo(side === "left" ? -skipSeconds : skipSeconds);
          lastTapTime = 0;
          lastTapSide = "";
        } else {
          lastTapTime = now;
          lastTapSide = side;
        }
      });

      video.addEventListener("dblclick", (event) => {
        const rect = video.getBoundingClientRect();
        const x = event.clientX - rect.left;
        if (x < rect.width * 0.4) {
          event.preventDefault();
          seekActiveVideo(-skipSeconds);
        } else if (x > rect.width * 0.6) {
          event.preventDefault();
          seekActiveVideo(skipSeconds);
        }
      });

      const urlObj = new URL(absoluteStreamUrl);
      const scheme = urlObj.protocol.replace(":", "");
      const intentUrl = `intent://${urlObj.host}${urlObj.pathname}${urlObj.search}#Intent;scheme=${scheme};type=${item.mime_type || "video/*"};end`;
      androidPlayerBtn.href = intentUrl;
      androidPlayerBtn.classList.remove("hidden");

      vlcPlayerBtn.href = `vlc://${absoluteStreamUrl}`;
      vlcPlayerBtn.classList.remove("hidden");

      viewerHint.textContent =
        `Double-tap left/right (or use Arrow keys) to skip ${skipSeconds}s. For MKV/HEVC/DTS, tap Open in Android Player or VLC.`;
    } else if (item.category === "audio") {
      const audio = document.createElement("audio");
      audio.controls = true;
      audio.src = absoluteStreamUrl;
      viewerStage.appendChild(audio);
    } else if (item.category === "image") {
      const img = document.createElement("img");
      img.src = absoluteStreamUrl;
      img.alt = item.name;
      viewerStage.appendChild(img);
    } else if (item.name.toLowerCase().endsWith(".pdf")) {
      const frame = document.createElement("iframe");
      frame.src = absoluteStreamUrl;
      viewerStage.appendChild(frame);
    } else if (item.category === "document" && item.size <= 1024 * 1024) {
      const pre = document.createElement("pre");
      pre.textContent = "Loading...";
      viewerStage.appendChild(pre);
      try {
        const res = await fetch(absoluteStreamUrl, { cache: "no-store" });
        pre.textContent = await res.text();
      } catch (err) {
        pre.textContent = `Failed to load file: ${err.message}`;
      }
    } else {
      const msg = document.createElement("p");
      msg.className = "muted";
      msg.style.padding = "2rem";
      msg.textContent = "Inline preview is unavailable for this file type. Use Download or Copy Stream URL.";
      viewerStage.appendChild(msg);
    }
  }

  unlockForm.addEventListener("submit", async (event) => {
    event.preventDefault();
    showError(unlockError, "");
    const password = passwordInput.value;
    if (!password) return;

    unlockSubmitBtn.disabled = true;
    unlockSubmitBtn.textContent = "Unlocking...";
    try {
      const res = await fetch("/api/unlock", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ password })
      });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        showError(unlockError, data.detail || `Unlock failed (${res.status})`);
        return;
      }
      passwordInput.value = "";
      applyVaultStatus(data);
    } catch (err) {
      showError(unlockError, err.message || "Network error during unlock");
    } finally {
      unlockSubmitBtn.disabled = false;
      unlockSubmitBtn.textContent = "Unlock Vault";
    }
  });

  togglePwBtn.addEventListener("click", () => {
    const hidden = passwordInput.type === "password";
    passwordInput.type = hidden ? "text" : "password";
    togglePwBtn.textContent = hidden ? "Hide" : "Show";
  });

  topLockBtn.addEventListener("click", async () => {
    topLockBtn.disabled = true;
    topLockBtn.textContent = "Locking...";
    stopAndCloseViewer();
    try {
      const res = await fetch("/api/lock", { method: "POST" });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) {
        showError(browserError, data.detail || `Lock failed (${res.status})`);
        return;
      }
      clearBrowserState();
      applyVaultStatus(data);
    } catch (err) {
      showError(browserError, err.message || "Network error during lock");
    } finally {
      topLockBtn.disabled = false;
      topLockBtn.textContent = "Lock Vault";
    }
  });

  searchInput.addEventListener("input", renderFiles);
  refreshBtn.addEventListener("click", () => loadFiles(currentPath));
  closeModalBtn.addEventListener("click", stopAndCloseViewer);
  modalBackdrop.addEventListener("click", stopAndCloseViewer);

  document.addEventListener("keydown", (event) => {
    if (viewerModal.classList.contains("hidden")) return;
    if (event.key === "Escape") {
      stopAndCloseViewer();
    } else if (activeVideoEl && event.key === "ArrowLeft") {
      event.preventDefault();
      seekActiveVideo(-skipSeconds);
    } else if (activeVideoEl && event.key === "ArrowRight") {
      event.preventDefault();
      seekActiveVideo(skipSeconds);
    }
  });

  if (viewModeSelect) {
    viewModeSelect.addEventListener("change", () => {
      applyViewMode(viewModeSelect.value);
      renderFiles();
    });
  }

  qualitySelect.addEventListener("change", () => {
    const nextQuality = VALID_QUALITIES.includes(qualitySelect.value) ? qualitySelect.value : "original";
    playbackQuality = nextQuality;
    localStorage.setItem(QUALITY_KEY, playbackQuality);
    if (activeVideoEl && currentOpenedItem) {
      const resumeAt = activeVideoEl.currentTime || 0;
      const wasPlaying = !activeVideoEl.paused;
      const directUrl = activeVideoEl.dataset.directUrl || currentStreamUrl;
      applyVideoSource(activeVideoEl, currentOpenedItem, directUrl, playbackQuality, resumeAt, wasPlaying);
    }
  });

  skipSettingBtn.addEventListener("click", () => {
    const raw = window.prompt("Double-tap skip duration in seconds (1 - 300):", String(skipSeconds));
    if (raw === null) return;
    const parsed = parseInt(raw.trim(), 10);
    if (!Number.isFinite(parsed) || parsed < 1 || parsed > 300) {
      window.alert("Please enter a number between 1 and 300 seconds.");
      return;
    }
    skipSeconds = parsed;
    localStorage.setItem(SKIP_SECONDS_KEY, String(skipSeconds));
    updateSkipSettingLabel();
    if (activeVideoEl) {
      viewerHint.textContent =
        `Double-tap left/right (or use Arrow keys) to skip ${skipSeconds}s. For MKV/HEVC/DTS, tap Open in Android Player or VLC.`;
    }
  });

  copyUrlBtn.addEventListener("click", async () => {
    if (!currentStreamUrl) return;
    try {
      await navigator.clipboard.writeText(currentStreamUrl);
      const prev = copyUrlBtn.textContent;
      copyUrlBtn.textContent = "Copied!";
      setTimeout(() => {
        copyUrlBtn.textContent = prev;
      }, 1500);
    } catch (_) {
      viewerHint.textContent = `Stream URL: ${currentStreamUrl}`;
    }
  });

  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("/sw.js").catch(() => {});
  }

  applyViewMode(viewMode);
  fetchStatus();
  setInterval(fetchStatus, 30000);
})();
