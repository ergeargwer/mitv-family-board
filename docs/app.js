(() => {
  'use strict';

  const STORAGE_KEYS = {
    CONFIG: 'mitv_board_gh_config_v1',
    LOCAL_DATA: 'mitv_board_local_data_v1',
  };

  const MAX_IMAGE_DIM = 1280;
  const JPEG_QUALITY = 0.82;
  const MAX_MESSAGES = 80;

  let config = loadConfig();
  let boardData = { version: 1, updatedAt: '', messages: [] };
  let remoteFileSha = null;
  let pendingImage = null; // { dataUrl, base64, origSize, compressedSize, ext }

  // DOM
  const modeBadge = document.getElementById('modeBadge');
  const refreshBtn = document.getElementById('refreshBtn');
  const settingsBtn = document.getElementById('settingsBtn');
  const messageForm = document.getElementById('messageForm');
  const messageInput = document.getElementById('messageInput');
  const charCount = document.getElementById('charCount');
  const dropZone = document.getElementById('dropZone');
  const imageInput = document.getElementById('imageInput');
  const imagePreviewBox = document.getElementById('imagePreviewBox');
  const imagePreview = document.getElementById('imagePreview');
  const imageSizeInfo = document.getElementById('imageSizeInfo');
  const removeImageBtn = document.getElementById('removeImageBtn');
  const pinCheckbox = document.getElementById('pinCheckbox');
  const submitBtn = document.getElementById('submitBtn');
  const messageCount = document.getElementById('messageCount');
  const lastUpdated = document.getElementById('lastUpdated');
  const statusBanner = document.getElementById('statusBanner');
  const messageList = document.getElementById('messageList');

  const settingsModal = document.getElementById('settingsModal');
  const settingsForm = document.getElementById('settingsForm');
  const ghOwner = document.getElementById('ghOwner');
  const ghRepo = document.getElementById('ghRepo');
  const ghBranch = document.getElementById('ghBranch');
  const ghToken = document.getElementById('ghToken');
  const clearSettingsBtn = document.getElementById('clearSettingsBtn');

  const tvPreviewBtn = document.getElementById('tvPreviewBtn');
  const tvPreviewModal = document.getElementById('tvPreviewModal');
  const tvClock = document.getElementById('tvClock');
  const tvDate = document.getElementById('tvDate');
  const tvPreviewCards = document.getElementById('tvPreviewCards');

  const lightbox = document.getElementById('lightbox');
  const lightboxImg = document.getElementById('lightboxImg');
  const lightboxCaption = document.getElementById('lightboxCaption');
  const toastEl = document.getElementById('toast');

  // --- Utilities ---
  function utf8ToBase64(str) {
    const bytes = new TextEncoder().encode(str);
    let binary = '';
    const chunkSize = 0x8000;
    for (let i = 0; i < bytes.length; i += chunkSize) {
      binary += String.fromCharCode(...bytes.subarray(i, i + chunkSize));
    }
    return btoa(binary);
  }

  function base64ToUtf8(b64) {
    const clean = b64.replace(/\s/g, '');
    const binary = atob(clean);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return new TextDecoder().decode(bytes);
  }

  function formatBytes(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }

  function formatDateTime(iso) {
    if (!iso) return '';
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    const weekdays = ['日', '一', '二', '三', '四', '五', '六'];
    const pad = (n) => String(n).padStart(2, '0');
    return `${d.getMonth() + 1}/${d.getDate()} (週${weekdays[d.getDay()]}) ${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  let toastTimer = null;
  function showToast(msg) {
    toastEl.textContent = msg;
    toastEl.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.add('hidden'), 2600);
  }

  function setStatus(msg, isError = false) {
    if (!msg) {
      statusBanner.classList.add('hidden');
      return;
    }
    statusBanner.textContent = msg;
    statusBanner.classList.toggle('error', isError);
    statusBanner.classList.remove('hidden');
  }

  // --- Config ---
  function detectGitHubPagesInfo() {
    const host = window.location.hostname || '';
    if (host.endsWith('.github.io')) {
      const owner = host.replace('.github.io', '');
      const parts = window.location.pathname.split('/').filter(Boolean);
      const repo = parts[0] || 'mitv-family-board';
      return { owner, repo, branch: 'main', token: '' };
    }
    return null;
  }

  // 連結即權限：家人連結 #t=<token> 開啟一次即自動儲存並清除網址列 token，免手動填寫
  function importTokenFromHash() {
    try {
      const m = window.location.hash.match(/[#&]t=([^&]+)/);
      if (!m) return null;
      const token = decodeURIComponent(m[1]).trim();
      history.replaceState(null, '', window.location.pathname + window.location.search);
      if (!token) return null;
      const base = detectGitHubPagesInfo() || { owner: 'ergeargwer', repo: 'mitv-family-board', branch: 'main' };
      const cfg = { ...base, token };
      localStorage.setItem(STORAGE_KEYS.CONFIG, JSON.stringify(cfg));
      return cfg;
    } catch { return null; }
  }

  function loadConfig() {
    const fromHash = importTokenFromHash();
    if (fromHash) return fromHash;
    try {
      const raw = localStorage.getItem(STORAGE_KEYS.CONFIG);
      if (raw) {
        const parsed = JSON.parse(raw);
        if (parsed && parsed.owner && parsed.repo) {
          return {
            owner: parsed.owner.trim(),
            repo: parsed.repo.trim(),
            branch: (parsed.branch || 'main').trim(),
            token: (parsed.token || '').trim(),
          };
        }
      }
    } catch {}
    return detectGitHubPagesInfo();
  }

  function saveConfig(newCfg) {
    config = newCfg;
    if (newCfg) {
      localStorage.setItem(STORAGE_KEYS.CONFIG, JSON.stringify(newCfg));
    } else {
      localStorage.removeItem(STORAGE_KEYS.CONFIG);
    }
    updateModeBadge();
  }

  function isGitHubWritable() {
    return Boolean(config && config.owner && config.repo && config.token);
  }

  function isGitHubReadable() {
    return Boolean(config && config.owner && config.repo);
  }

  function updateModeBadge() {
    if (isGitHubWritable()) {
      modeBadge.textContent = '☁️ 已連線 GitHub';
      modeBadge.className = 'badge badge-github';
    } else if (isGitHubReadable()) {
      modeBadge.textContent = '👁️ 唯讀（請用家人連結開啟）';
      modeBadge.className = 'badge badge-readonly';
    } else {
      modeBadge.textContent = '🧪 本機預覽';
      modeBadge.className = 'badge badge-local';
    }
  }

  // --- Image Resolution ---
  function resolveImageUrl(imagePath) {
    if (!imagePath) return '';
    if (imagePath.startsWith('data:') || imagePath.startsWith('http://') || imagePath.startsWith('https://')) {
      return imagePath;
    }
    if (isGitHubReadable()) {
      return `https://raw.githubusercontent.com/${encodeURIComponent(config.owner)}/${encodeURIComponent(config.repo)}/${encodeURIComponent(config.branch)}/docs/${imagePath}`;
    }
    return imagePath;
  }

  // --- GitHub API ---
  async function ghRequest(path, options = {}) {
    const url = `https://api.github.com/repos/${encodeURIComponent(config.owner)}/${encodeURIComponent(config.repo)}/contents/${path}`;
    const headers = {
      Accept: 'application/vnd.github+json',
      ...(options.headers || {}),
    };
    if (config.token) {
      headers.Authorization = `Bearer ${config.token}`;
    }
    const res = await fetch(url, { ...options, headers });
    if (!res.ok) {
      const errBody = await res.json().catch(() => ({}));
      const detail = errBody.message || `HTTP ${res.status}`;
      throw new Error(`GitHub 同步失敗：${detail}`);
    }
    return res.json();
  }

  async function fetchRemoteBoard() {
    const data = await ghRequest(`docs/messages.json?ref=${encodeURIComponent(config.branch)}&_=${Date.now()}`);
    remoteFileSha = data.sha;
    return JSON.parse(base64ToUtf8(data.content));
  }

  async function saveRemoteBoard(nextData, commitMsg) {
    const payload = {
      message: commitMsg,
      content: utf8ToBase64(JSON.stringify(nextData, null, 2) + '\n'),
      branch: config.branch,
    };
    if (remoteFileSha) {
      payload.sha = remoteFileSha;
    }
    const res = await ghRequest('docs/messages.json', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    });
    remoteFileSha = res.content.sha;
  }

  async function uploadRemoteImage(filename, base64Content) {
    const relPath = `images/${filename}`;
    await ghRequest(`docs/${relPath}`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        message: `Add message image ${filename}`,
        content: base64Content,
        branch: config.branch,
      }),
    });
    return relPath;
  }

  // --- Load & Render ---
  async function loadBoard() {
    setStatus('正在載入留言...');
    try {
      if (isGitHubReadable()) {
        boardData = await fetchRemoteBoard();
        setStatus(isGitHubWritable() ? '' : '目前為唯讀檢視模式，請用家人專屬連結開啟一次即可留言（免填 Token）。');
      } else {
        const cached = localStorage.getItem(STORAGE_KEYS.LOCAL_DATA);
        if (cached) {
          boardData = JSON.parse(cached);
        } else {
          const res = await fetch(`messages.json?t=${Date.now()}`);
          boardData = res.ok
            ? await res.json()
            : { version: 1, updatedAt: new Date().toISOString(), messages: [] };
          localStorage.setItem(STORAGE_KEYS.LOCAL_DATA, JSON.stringify(boardData));
        }
        setStatus('本機預覽模式：點右上角 ⚙️ 設定 GitHub 後即可同步至電視。');
      }
      renderMessages();
    } catch (err) {
      console.error(err);
      setStatus(err.message || '載入失敗，請檢查網路或 GitHub 設定。', true);
    }
  }

  function sortMessages(messages) {
    return [...messages].sort((a, b) => {
      if (Boolean(a.pinned) !== Boolean(b.pinned)) return a.pinned ? -1 : 1;
      return new Date(b.createdAt).getTime() - new Date(a.createdAt).getTime();
    });
  }

  function renderMessages() {
    const list = sortMessages(boardData.messages || []);
    messageCount.textContent = String(list.length);
    lastUpdated.textContent = boardData.updatedAt
      ? `更新：${formatDateTime(boardData.updatedAt)}`
      : '尚無留言';

    messageList.innerHTML = '';
    if (list.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'empty-state';
      empty.textContent = '目前還沒有留言，在上方輸入訊息即可發佈到電視。';
      messageList.appendChild(empty);
      return;
    }

    for (const msg of list) {
      const card = document.createElement('article');
      card.className = `message-card${msg.pinned ? ' pinned' : ''}`;

      const top = document.createElement('div');
      top.className = 'msg-top';

      const meta = document.createElement('div');
      meta.className = 'msg-meta';

      if (msg.pinned) {
        const pinTag = document.createElement('span');
        pinTag.className = 'pin-tag';
        pinTag.textContent = '📌 置頂';
        meta.appendChild(pinTag);
      }

      const timeEl = document.createElement('span');
      timeEl.className = 'msg-time';
      timeEl.textContent = formatDateTime(msg.createdAt);
      meta.appendChild(timeEl);

      const actions = document.createElement('div');
      actions.className = 'msg-actions';

      const pinBtn = document.createElement('button');
      pinBtn.type = 'button';
      pinBtn.className = 'btn btn-ghost btn-sm';
      pinBtn.textContent = msg.pinned ? '取消置頂' : '置頂';
      pinBtn.addEventListener('click', () => togglePin(msg.id));

      const delBtn = document.createElement('button');
      delBtn.type = 'button';
      delBtn.className = 'btn btn-danger-ghost btn-sm';
      delBtn.textContent = '刪除';
      delBtn.addEventListener('click', () => deleteMessage(msg.id));

      actions.append(pinBtn, delBtn);
      top.append(meta, actions);
      card.appendChild(top);

      if (msg.text) {
        const body = document.createElement('p');
        body.className = 'msg-text';
        body.textContent = msg.text;
        card.appendChild(body);
      }

      if (msg.image) {
        const imgWrap = document.createElement('div');
        imgWrap.className = 'msg-image-wrap';
        const img = document.createElement('img');
        const resolved = resolveImageUrl(msg.image);
        img.src = resolved;
        img.alt = '留言圖片';
        img.loading = 'lazy';
        imgWrap.addEventListener('click', () => openLightbox(resolved, msg.text || ''));
        imgWrap.appendChild(img);
        card.appendChild(imgWrap);
      }

      messageList.appendChild(card);
    }
  }

  // --- Mutations ---
  async function persistChange(updater, commitMsg) {
    if (isGitHubReadable() && !isGitHubWritable()) {
      showToast('請用家人專屬連結開啟一次即可留言');
      openModal('settingsModal');
      return false;
    }

    if (isGitHubWritable()) {
      boardData = await fetchRemoteBoard();
    }

    const nextMessages = updater([...(boardData.messages || [])]).slice(0, MAX_MESSAGES);
    const nextData = {
      version: 1,
      updatedAt: new Date().toISOString(),
      messages: nextMessages,
    };

    if (isGitHubWritable()) {
      await saveRemoteBoard(nextData, commitMsg);
    } else {
      localStorage.setItem(STORAGE_KEYS.LOCAL_DATA, JSON.stringify(nextData));
    }

    boardData = nextData;
    renderMessages();
    return true;
  }

  async function togglePin(id) {
    try {
      const ok = await persistChange(
        (list) => list.map((m) => (m.id === id ? { ...m, pinned: !m.pinned } : m)),
        `Toggle pin ${id}`
      );
      if (ok) showToast('已更新置頂狀態');
    } catch (err) {
      showToast(err.message);
    }
  }

  async function deleteMessage(id) {
    if (!window.confirm('確定要刪除這則留言嗎？')) return;
    try {
      const ok = await persistChange(
        (list) => list.filter((m) => m.id !== id),
        `Delete message ${id}`
      );
      if (ok) showToast('已刪除留言');
    } catch (err) {
      showToast(err.message);
    }
  }

  // --- Image Compression (iPhone photo friendly) ---
  function compressImage(file) {
    return new Promise((resolve, reject) => {
      const url = URL.createObjectURL(file);
      const img = new Image();
      img.onerror = () => {
        URL.revokeObjectURL(url);
        reject(new Error('不支援的圖片格式'));
      };
      img.onload = () => {
        URL.revokeObjectURL(url);
        let { width, height } = img;
        if (width > MAX_IMAGE_DIM || height > MAX_IMAGE_DIM) {
          if (width >= height) {
            height = Math.round((height * MAX_IMAGE_DIM) / width);
            width = MAX_IMAGE_DIM;
          } else {
            width = Math.round((width * MAX_IMAGE_DIM) / height);
            height = MAX_IMAGE_DIM;
          }
        }
        const canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        const ctx = canvas.getContext('2d');
        ctx.fillStyle = '#ffffff';
        ctx.fillRect(0, 0, width, height);
        ctx.drawImage(img, 0, 0, width, height);

        const dataUrl = canvas.toDataURL('image/jpeg', JPEG_QUALITY);
        const base64 = dataUrl.split(',')[1];
        const compressedSize = Math.round((base64.length * 3) / 4);
        resolve({
          dataUrl,
          base64,
          origSize: file.size,
          compressedSize,
          ext: 'jpg',
        });
      };
      img.src = url;
    });
  }

  async function handleImageFile(file) {
    if (!file || !file.type.startsWith('image/')) {
      showToast('請選擇圖片檔案');
      return;
    }
    try {
      pendingImage = await compressImage(file);
      imagePreview.src = pendingImage.dataUrl;
      imageSizeInfo.textContent = `已壓縮：${formatBytes(pendingImage.origSize)} → ${formatBytes(pendingImage.compressedSize)}`;
      imagePreviewBox.classList.remove('hidden');
      dropZone.classList.add('hidden');
    } catch (err) {
      showToast(err.message);
    }
  }

  function clearPendingImage() {
    pendingImage = null;
    imageInput.value = '';
    imagePreview.src = '';
    imagePreviewBox.classList.add('hidden');
    dropZone.classList.remove('hidden');
  }

  function updateCharCount() {
    charCount.textContent = `${messageInput.value.length} / ${messageInput.maxLength}`;
  }

  // --- Modals ---
  function openModal(id) {
    document.getElementById(id).classList.remove('hidden');
  }

  function closeModal(id) {
    document.getElementById(id).classList.add('hidden');
  }

  function openLightbox(src, caption) {
    lightboxImg.src = src;
    lightboxCaption.textContent = caption;
    openModal('lightbox');
  }

  function renderTvPreview() {
    const now = new Date();
    const pad = (n) => String(n).padStart(2, '0');
    const weekdays = ['日', '一', '二', '三', '四', '五', '六'];
    tvClock.textContent = `${pad(now.getHours())}:${pad(now.getMinutes())}`;
    tvDate.textContent = `${now.getFullYear()}/${pad(now.getMonth() + 1)}/${pad(now.getDate())} 星期${weekdays[now.getDay()]}`;

    tvPreviewCards.innerHTML = '';
    const top3 = sortMessages(boardData.messages || []).slice(0, 3);
    if (top3.length === 0) {
      const empty = document.createElement('div');
      empty.className = 'tv-msg-card';
      empty.textContent = '目前沒有留言';
      tvPreviewCards.appendChild(empty);
      return;
    }

    for (const msg of top3) {
      const card = document.createElement('div');
      card.className = `tv-msg-card${msg.pinned ? ' pinned' : ''}`;

      const head = document.createElement('div');
      head.className = 'tv-msg-head';
      head.textContent = `${msg.pinned ? '📌 ' : ''}${formatDateTime(msg.createdAt)}`;

      const body = document.createElement('div');
      body.className = 'tv-msg-body';
      body.textContent = msg.text || '';

      card.append(head, body);
      if (msg.image) {
        const img = document.createElement('img');
        img.src = resolveImageUrl(msg.image);
        img.alt = '';
        card.appendChild(img);
      }
      tvPreviewCards.appendChild(card);
    }
  }

  // --- Event Listeners ---
  messageInput.addEventListener('input', updateCharCount);

  imageInput.addEventListener('change', (e) => {
    if (e.target.files && e.target.files[0]) {
      handleImageFile(e.target.files[0]);
    }
  });

  dropZone.addEventListener('dragover', (e) => {
    e.preventDefault();
    dropZone.classList.add('dragover');
  });
  dropZone.addEventListener('dragleave', () => dropZone.classList.remove('dragover'));
  dropZone.addEventListener('drop', (e) => {
    e.preventDefault();
    dropZone.classList.remove('dragover');
    if (e.dataTransfer.files && e.dataTransfer.files[0]) {
      handleImageFile(e.dataTransfer.files[0]);
    }
  });

  removeImageBtn.addEventListener('click', clearPendingImage);

  messageForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    const text = messageInput.value.trim();

    if (!text && !pendingImage) {
      showToast('請輸入留言或選擇照片');
      messageInput.focus();
      return;
    }

    submitBtn.disabled = true;
    submitBtn.textContent = '發佈中...';

    try {
      let imageField = '';
      if (pendingImage) {
        if (isGitHubWritable()) {
          const filename = `${Date.now()}_${Math.random().toString(36).slice(2, 7)}.${pendingImage.ext}`;
          imageField = await uploadRemoteImage(filename, pendingImage.base64);
        } else {
          imageField = pendingImage.dataUrl;
        }
      }

      const newMsg = {
        id: `msg_${Date.now()}_${Math.random().toString(36).slice(2, 6)}`,
        text,
        image: imageField,
        createdAt: new Date().toISOString(),
        pinned: pinCheckbox.checked,
      };

      const ok = await persistChange(
        (list) => [newMsg, ...list],
        `New message ${newMsg.id}`
      );

      if (ok) {
        messageInput.value = '';
        pinCheckbox.checked = false;
        clearPendingImage();
        updateCharCount();
        showToast(isGitHubWritable() ? '✅ 已發佈至 GitHub！' : '✅ 已發佈至本機預覽');
      }
    } catch (err) {
      console.error(err);
      showToast(err.message || '發佈失敗');
    } finally {
      submitBtn.disabled = false;
      submitBtn.textContent = '發佈到阿嬤留言板';
    }
  });

  refreshBtn.addEventListener('click', () => loadBoard());

  settingsBtn.addEventListener('click', () => {
    ghOwner.value = config?.owner || '';
    ghRepo.value = config?.repo || 'mitv-family-board';
    ghBranch.value = config?.branch || 'main';
    ghToken.value = config?.token || '';
    openModal('settingsModal');
  });

  settingsForm.addEventListener('submit', (e) => {
    e.preventDefault();
    const owner = ghOwner.value.trim();
    const repo = ghRepo.value.trim() || 'mitv-family-board';
    const branch = ghBranch.value.trim() || 'main';
    const token = ghToken.value.trim();

    if (!owner) {
      showToast('請填寫 GitHub 帳號');
      return;
    }

    saveConfig({ owner, repo, branch, token });
    closeModal('settingsModal');
    loadBoard();
    showToast('設定已儲存');
  });

  clearSettingsBtn.addEventListener('click', () => {
    saveConfig(null);
    remoteFileSha = null;
    closeModal('settingsModal');
    loadBoard();
    showToast('已切回本機預覽');
  });

  tvPreviewBtn.addEventListener('click', () => {
    renderTvPreview();
    openModal('tvPreviewModal');
  });

  document.addEventListener('click', (e) => {
    const closeTarget = e.target.closest('[data-close]');
    if (closeTarget) {
      closeModal(closeTarget.dataset.close);
    }
  });

  document.addEventListener('keydown', (e) => {
    if (e.key === 'Escape') {
      ['settingsModal', 'tvPreviewModal', 'lightbox'].forEach(closeModal);
    }
  });

  // --- Init ---
  updateCharCount();
  updateModeBadge();
  loadBoard();
})();
