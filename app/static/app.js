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
  const androidPlayerBtn = document.getElementById("android-player-btn");
  const vlcPlayerBtn = document.getElementById("vlc-player-btn");
  const copyUrlBtn = document.getElementById("copy-url-btn");
  const downloadBtn = document.getElementById("download-btn");
  const viewerHint = document.getElementById("viewer-hint");

  let currentPath = "";
  let currentItems = [];
  let currentStreamUrl = "";
  let wasUnlocked = null;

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
    currentStreamUrl = "";
    androidPlayerBtn.classList.add("hidden");
    vlcPlayerBtn.classList.add("hidden");
    viewerHint.textContent = "";
    viewerModal.classList.add("hidden");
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

      const icon = document.createElement("div");
      icon.className = "file-icon";
      icon.textContent = ICONS[item.category] || ICONS.other;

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
      btn.appendChild(icon);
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

  async function openItem(item) {
    stopAndCloseViewer();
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
      video.src = absoluteStreamUrl;

      if (item.has_subtitle) {
        const track = document.createElement("track");
        track.kind = "subtitles";
        track.label = "Subtitles";
        track.srclang = "en";
        track.default = true;
        track.src = `/api/subtitle?path=${encodeURIComponent(item.path)}`;
        video.appendChild(track);
      }

      viewerStage.appendChild(video);

      const urlObj = new URL(absoluteStreamUrl);
      const scheme = urlObj.protocol.replace(":", "");
      const intentUrl = `intent://${urlObj.host}${urlObj.pathname}${urlObj.search}#Intent;scheme=${scheme};type=${item.mime_type || "video/*"};end`;
      androidPlayerBtn.href = intentUrl;
      androidPlayerBtn.classList.remove("hidden");

      vlcPlayerBtn.href = `vlc://${absoluteStreamUrl}`;
      vlcPlayerBtn.classList.remove("hidden");

      viewerHint.textContent =
        "Tip: For MKV, HEVC, or DTS files that browsers cannot decode natively, tap Open in Android Player or Open in VLC.";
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
    if (event.key === "Escape" && !viewerModal.classList.contains("hidden")) {
      stopAndCloseViewer();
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

  fetchStatus();
  setInterval(fetchStatus, 30000);
})();
