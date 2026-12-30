(() => {
  'use strict';

  const $ = (sel) => document.querySelector(sel);
  const $$ = (sel) => Array.from(document.querySelectorAll(sel));

  const state = {
    view: 'home',
    library: { favorites: [], history: [], settings: {} },
    home: { feed: 'recommend', offset: 0, seen: [], hasMore: false, loading: false },
    discover: { genre: 'short_play', options: {}, offset: 0, seen: [], hasMore: false, loading: false },
    rank: { board: 'all', page: 1, totalPages: 1 },
    calendar: { genre: 'short_play', recent14: false, offset: 0, seen: [], hasMore: false },
    search: { query: '', offset: 0, hasMore: false },
    libTab: 'favorites',
    player: {
      open: false,
      detail: null,
      epIndex: 0,
      epRangeStart: 0,
      requestToken: 0,
      danmakuEnabled: true,
      danmakuItems: [],
      danmakuFetchedUntil: -1,
      danmakuFetching: false,
      danmakuActive: [],
      danmakuShownIds: new Set(),
      lastDanmakuTimeMs: 0,
      commentsCursor: '',
      reviewsOffset: 0,
      holdRightTimer: null,
      holdSpeedActive: false,
      savedSpeedBeforeHold: 1,
      lastProgressSaveAt: 0,
      wheelLockUntil: 0,
    },
  };

  async function apiGet(url) {
    const res = await fetch(url);
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || `请求失败 (${res.status})`);
    return data;
  }

  async function apiPost(url, body = {}) {
    const res = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    const data = await res.json();
    if (!res.ok) throw new Error(data.error || `请求失败 (${res.status})`);
    return data;
  }

  let toastTimer = null;
  function toast(msg) {
    const el = $('#toast');
    el.textContent = msg;
    el.classList.remove('hidden');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => el.classList.add('hidden'), 2400);
  }

  function formatTime(sec) {
    if (!isFinite(sec) || sec < 0) return '00:00';
    const m = Math.floor(sec / 60);
    const s = Math.floor(sec % 60);
    return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
  }

  function esc(str) {
    return String(str ?? '').replace(/[&<>"']/g, (c) => ({
      '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
    }[c]));
  }

  // Heartbeat so backend exits cleanly when all windows close
  function startHeartbeat() {
    const ping = () => fetch('/api/heartbeat').catch(() => {});
    ping();
    setInterval(ping, 1500);
  }

  // Theme
  function applyTheme(theme) {
    const t = theme === 'light' ? 'light' : 'dark';
    document.documentElement.setAttribute('data-theme', t);
    $('#theme-toggle').textContent = t === 'dark' ? '☀️ 暖白' : '🌙 暗场';
  }

  // Library & Settings
  async function loadLibrary() {
    try {
      state.library = await apiGet('/api/library');
      const s = state.library.settings || {};
      applyTheme(s.theme || 'dark');
      $('#ctrl-quality').value = s.quality || 'auto';
      $('#ctrl-speed').value = String(s.speed || 1);
      $('#ctrl-autonext').checked = s.autoPlayNext !== false;
      state.player.danmakuEnabled = s.danmakuEnabled !== false;
      updateDanmakuButton();
      renderContinueWatching();
      if (state.view === 'library') renderLibraryView();
    } catch (e) {
      console.error(e);
    }
  }

  async function saveSetting(patch) {
    state.library.settings = { ...(state.library.settings || {}), ...patch };
    try {
      await apiPost('/api/settings', patch);
    } catch (_) {}
  }

  function isFavorited(seriesId) {
    return (state.library.favorites || []).some((f) => f.id === seriesId);
  }

  function renderContinueWatching() {
    const hist = (state.library.history || []).slice(0, 4);
    const sec = $('#continue-section');
    const list = $('#continue-list');
    if (!hist.length) {
      sec.classList.add('hidden');
      return;
    }
    sec.classList.remove('hidden');
    list.innerHTML = hist.map((h) => {
      const pct = h.durationMs > 0 ? Math.min(100, Math.round((h.positionMs / h.durationMs) * 100)) : 0;
      return `
        <div class="continue-card" data-sid="${esc(h.seriesId)}" data-ep="${h.episodeIndex || 1}" data-pos="${h.positionMs || 0}">
          <img src="${esc(h.cover)}" alt="" loading="lazy" />
          <div class="continue-info">
            <div class="continue-title">${esc(h.title)}</div>
            <div class="continue-sub">第 ${h.episodeIndex || 1} 集 · ${formatTime((h.positionMs || 0) / 1000)}</div>
            <div class="mini-bar"><div style="width:${pct}%"></div></div>
          </div>
        </div>`;
    }).join('');
    list.querySelectorAll('.continue-card').forEach((el) => {
      el.addEventListener('click', () => {
        openDrama(el.dataset.sid, Number(el.dataset.ep), Number(el.dataset.pos));
      });
    });
  }

  function renderCardHtml(c) {
    const epBadge = c.episodeCount > 0 ? `全 ${c.episodeCount} 集` : (c.studio || '短剧');
    return `
      <div class="drama-card" data-sid="${esc(c.id)}">
        <div class="poster-wrap">
          <img src="${esc(c.cover)}" alt="${esc(c.title)}" loading="lazy" />
          <span class="poster-badge">${esc(epBadge)}</span>
          <div class="poster-play-hover"><div class="play-pill">▶</div></div>
        </div>
        <div class="card-body">
          <div class="card-title">${esc(c.title)}</div>
          <div class="card-meta">${esc(c.summary || c.studio || '点击开始追剧')}</div>
        </div>
      </div>`;
  }

  function bindCardClicks(container) {
    container.querySelectorAll('.drama-card').forEach((el) => {
      el.addEventListener('click', () => {
        const sid = el.dataset.sid;
        const hist = (state.library.history || []).find((h) => h.seriesId === sid);
        openDrama(sid, hist ? hist.episodeIndex : 1, hist ? hist.positionMs : 0);
      });
    });
  }

  // Switch Navigation View
  function switchView(view) {
    state.view = view;
    $$('.nav-item').forEach((b) => b.classList.toggle('active', b.dataset.view === view));
    $$('.view').forEach((v) => v.classList.toggle('active', v.id === `view-${view}`));
    if (view === 'discover' && !$('#filter-panel').children.length) loadDiscoverFilters();
    if (view === 'rank' && !$('#rank-list').children.length) loadRank();
    if (view === 'calendar' && !$('#calendar-grid').children.length) loadCalendar(true);
    if (view === 'library') renderLibraryView();
    if (view === 'downloads') refreshDownloads();
  }

  // Home
  async function loadHome(reset = false) {
    if (state.home.loading) return;
    state.home.loading = true;
    if (reset) {
      state.home.offset = 0;
      state.home.seen = [];
      $('#home-grid').innerHTML = '';
    }
    $('#home-status').textContent = '正在加载推荐...';
    $('#home-more').classList.add('hidden');
    try {
      const qs = new URLSearchParams({
        feed: state.home.feed,
        offset: String(state.home.offset),
        seen: state.home.seen.slice(-120).join(','),
      });
      const data = await apiGet(`/api/discover?${qs}`);
      const items = data.items || [];
      items.forEach((c) => state.home.seen.push(c.id));
      state.home.offset = data.nextOffset || state.home.offset + items.length;
      state.home.hasMore = !!data.hasMore;
      const grid = $('#home-grid');
      grid.insertAdjacentHTML('beforeend', items.map(renderCardHtml).join(''));
      bindCardClicks(grid);
      $('#home-status').textContent = items.length ? '' : '暂时没有更多内容';
      $('#home-more').classList.toggle('hidden', !state.home.hasMore);
    } catch (e) {
      $('#home-status').textContent = e.message;
    } finally {
      state.home.loading = false;
    }
  }

  // Discover
  async function loadDiscoverFilters() {
    $('#filter-panel').innerHTML = '<div class="muted small-text">正在加载筛选项...</div>';
    try {
      const data = await apiGet(`/api/filters?genre=${encodeURIComponent(state.discover.genre)}`);
      const groups = data.groups || [];
      $('#filter-panel').innerHTML = groups.map((g) => `
        <div class="filter-row" data-key="${esc(g.key)}">
          <div class="filter-label">${esc(g.label)}</div>
          <div class="filter-opts">
            ${g.options.map((o) => {
              const active = (state.discover.options[g.key] || '') === o.id ? 'active' : '';
              return `<button class="filter-opt ${active}" data-key="${esc(g.key)}" data-id="${esc(o.id)}">${esc(o.label)}</button>`;
            }).join('')}
          </div>
        </div>`).join('');
      $('#filter-panel').querySelectorAll('.filter-opt').forEach((btn) => {
        btn.addEventListener('click', () => {
          const k = btn.dataset.key;
          state.discover.options[k] = btn.dataset.id;
          btn.parentElement.querySelectorAll('.filter-opt').forEach((b) => b.classList.remove('active'));
          btn.classList.add('active');
          loadDiscover(true);
        });
      });
    } catch (e) {
      $('#filter-panel').innerHTML = `<div class="muted small-text">${esc(e.message)}</div>`;
    }
    loadDiscover(true);
  }

  async function loadDiscover(reset = false) {
    if (state.discover.loading) return;
    state.discover.loading = true;
    if (reset) {
      state.discover.offset = 0;
      state.discover.seen = [];
      $('#discover-grid').innerHTML = '';
    }
    $('#discover-status').textContent = '正在加载...';
    $('#discover-more').classList.add('hidden');
    try {
      const qs = new URLSearchParams({
        genre: state.discover.genre,
        offset: String(state.discover.offset),
        seen: state.discover.seen.slice(-120).join(','),
        ...state.discover.options,
      });
      const data = await apiGet(`/api/browse?${qs}`);
      const items = data.items || [];
      items.forEach((c) => state.discover.seen.push(c.id));
      state.discover.offset = data.nextOffset || state.discover.offset + items.length;
      state.discover.hasMore = !!data.hasMore;
      const grid = $('#discover-grid');
      grid.insertAdjacentHTML('beforeend', items.map(renderCardHtml).join(''));
      bindCardClicks(grid);
      $('#discover-status').textContent = items.length ? '' : '没有符合条件的剧集';
      $('#discover-more').classList.toggle('hidden', !state.discover.hasMore);
    } catch (e) {
      $('#discover-status').textContent = e.message;
    } finally {
      state.discover.loading = false;
    }
  }

  // Rank
  async function loadRank() {
    $('#rank-list').innerHTML = '';
    $('#rank-status').textContent = '正在加载榜单...';
    try {
      const data = await apiGet(`/api/rank?board=${encodeURIComponent(state.rank.board)}&page=${state.rank.page}`);
      state.rank.totalPages = data.totalPages || 1;
      $('#rank-page-label').textContent = `第 ${state.rank.page} / ${state.rank.totalPages} 页`;
      $('#rank-prev').disabled = state.rank.page <= 1;
      $('#rank-next').disabled = state.rank.page >= state.rank.totalPages;
      const items = data.items || [];
      $('#rank-list').innerHTML = items.map((item) => {
        const cls = item.rank === 1 ? 'top1' : item.rank === 2 ? 'top2' : item.rank === 3 ? 'top3' : '';
        const score = item.score ? `★ ${item.score}` : '';
        return `
          <div class="rank-item" data-sid="${esc(item.id)}">
            <div class="rank-num ${cls}">${item.rank || '-'}</div>
            <img src="${esc(item.cover)}" alt="" loading="lazy" />
            <div class="rank-info">
              <div class="rank-title">${esc(item.title)}</div>
              <div class="rank-desc">${esc(item.summary || '')}</div>
              <div class="rank-sub">
                <span>${esc(item.heat || '')}</span>
                <span>${item.episodeCount ? `全 ${item.episodeCount} 集` : ''}</span>
                <span>${esc(score)}</span>
              </div>
            </div>
          </div>`;
      }).join('');
      $('#rank-list').querySelectorAll('.rank-item').forEach((el) => {
        el.addEventListener('click', () => openDrama(el.dataset.sid));
      });
      $('#rank-status').textContent = items.length ? '' : '暂无榜单数据';
    } catch (e) {
      $('#rank-status').textContent = e.message;
    }
  }

  // Calendar
  async function loadCalendar(reset = false) {
    if (reset) {
      state.calendar.offset = 0;
      state.calendar.seen = [];
      $('#calendar-grid').innerHTML = '';
    }
    $('#calendar-status').textContent = '正在加载上新日历...';
    $('#calendar-more').classList.add('hidden');
    try {
      const qs = new URLSearchParams({
        genre: state.calendar.genre,
        recent14: String(state.calendar.recent14),
        offset: String(state.calendar.offset),
        seen: state.calendar.seen.slice(-120).join(','),
      });
      const data = await apiGet(`/api/calendar?${qs}`);
      const items = data.items || [];
      items.forEach((c) => state.calendar.seen.push(c.id));
      state.calendar.offset = data.nextOffset || state.calendar.offset + items.length;
      state.calendar.hasMore = !!data.hasMore;
      const grid = $('#calendar-grid');
      grid.insertAdjacentHTML('beforeend', items.map(renderCardHtml).join(''));
      bindCardClicks(grid);
      $('#calendar-status').textContent = items.length ? '' : '暂无上新剧集';
      $('#calendar-more').classList.toggle('hidden', !state.calendar.hasMore);
    } catch (e) {
      $('#calendar-status').textContent = e.message;
    }
  }

  // Search
  async function runSearch(query, reset = true) {
    const q = query.trim();
    if (!q) return;
    state.search.query = q;
    $('#search-input').value = q;
    $('#search-suggestions').classList.add('hidden');
    switchView('search');
    $('#search-title').textContent = `搜索：“${q}”`;
    if (reset) {
      state.search.offset = 0;
      $('#search-grid').innerHTML = '';
    }
    $('#search-status').textContent = '正在搜索...';
    $('#search-more').classList.add('hidden');
    try {
      const data = await apiGet(`/api/search?q=${encodeURIComponent(q)}&offset=${state.search.offset}`);
      const items = data.items || [];
      state.search.offset = data.nextOffset || state.search.offset + items.length;
      state.search.hasMore = !!data.hasMore;
      const grid = $('#search-grid');
      grid.insertAdjacentHTML('beforeend', items.map(renderCardHtml).join(''));
      bindCardClicks(grid);
      $('#search-status').textContent = grid.children.length ? '' : '未找到相关剧集，换个关键词试试';
      $('#search-more').classList.toggle('hidden', !state.search.hasMore);
    } catch (e) {
      $('#search-status').textContent = e.message;
    }
  }

  // Library view
  function renderLibraryView() {
    const isFav = state.libTab === 'favorites';
    $('#library-favorites').classList.toggle('hidden', !isFav);
    $('#library-history').classList.toggle('hidden', isFav);
    $('#btn-clear-history').classList.toggle('hidden', isFav || !(state.library.history || []).length);

    if (isFav) {
      const favs = state.library.favorites || [];
      $('#library-empty').classList.toggle('hidden', favs.length > 0);
      $('#library-favorites').innerHTML = favs.map(renderCardHtml).join('');
      bindCardClicks($('#library-favorites'));
    } else {
      const hist = state.library.history || [];
      $('#library-empty').classList.toggle('hidden', hist.length > 0);
      $('#library-history').innerHTML = hist.map((h) => `
        <div class="history-row" data-sid="${esc(h.seriesId)}" data-ep="${h.episodeIndex || 1}" data-pos="${h.positionMs || 0}">
          <img src="${esc(h.cover)}" alt="" />
          <div class="dl-info">
            <div class="dl-title">${esc(h.title)}</div>
            <div class="dl-sub">看到第 ${h.episodeIndex || 1} 集 · ${formatTime((h.positionMs || 0) / 1000)}${h.episodeCount ? ` / 全 ${h.episodeCount} 集` : ''}</div>
          </div>
          <button class="ghost-btn small btn-rm-hist" data-sid="${esc(h.seriesId)}">删除</button>
        </div>`).join('');
      $('#library-history').querySelectorAll('.history-row').forEach((row) => {
        row.addEventListener('click', (e) => {
          if (e.target.classList.contains('btn-rm-hist')) return;
          openDrama(row.dataset.sid, Number(row.dataset.ep), Number(row.dataset.pos));
        });
      });
      $('#library-history').querySelectorAll('.btn-rm-hist').forEach((btn) => {
        btn.addEventListener('click', async (e) => {
          e.stopPropagation();
          await apiPost('/api/library/history/remove', { seriesId: btn.dataset.sid });
          await loadLibrary();
        });
      });
    }
  }

  // Downloads
  async function refreshDownloads() {
    try {
      const data = await apiGet('/api/download');
      $('#download-dir-label').textContent = `保存位置：${data.downloadDir || ''}`;
      const items = data.items || [];
      const running = items.filter((i) => i.state === 'running' || i.state === 'queued').length;
      const badge = $('#nav-dl-badge');
      badge.textContent = String(running);
      badge.classList.toggle('hidden', running === 0);

      $('#downloads-empty').classList.toggle('hidden', items.length > 0);
      $('#downloads-list').innerHTML = items.map((d) => {
        const pct = d.total > 0 ? Math.min(100, Math.round((d.done / d.total) * 100)) : (d.state === 'completed' ? 100 : 0);
        const sub = d.state === 'failed'
          ? `失败：${d.error}`
          : d.state === 'completed'
            ? `已完成 · ${(d.total / 1048576).toFixed(1)} MB`
            : `${d.stage}${d.total > 0 ? ` (${pct}%)` : ''}`;
        return `
          <div class="dl-row">
            <div class="dl-info">
              <div class="dl-title">${esc(d.seriesTitle)} · 第 ${d.episodeIndex} 集</div>
              <div class="dl-sub">${esc(sub)}</div>
              <div class="mini-bar"><div style="width:${pct}%"></div></div>
            </div>
            ${d.state === 'completed' ? `<button class="ghost-btn small btn-locate-dl" data-path="${esc(d.filePath)}">定位文件</button>` : ''}
          </div>`;
      }).join('');
      $('#downloads-list').querySelectorAll('.btn-locate-dl').forEach((btn) => {
        btn.addEventListener('click', () => apiPost('/api/download/open-folder', { path: btn.dataset.path }));
      });
    } catch (_) {}
  }

  // ==================== Player & Danmaku ====================
  const video = $('#video-el');
  const dmCanvas = $('#danmaku-canvas');
  const dmCtx = dmCanvas.getContext('2d');

  async function openDrama(seriesId, targetEpisodeIndex = 1, resumeMs = 0) {
    $('#player-overlay').classList.remove('hidden');
    state.player.open = true;
    showPlayerLoading('正在加载剧集目录...');
    try {
      const detail = await apiGet(`/api/detail?id=${encodeURIComponent(seriesId)}`);
      state.player.detail = detail;
      renderDrawerDetail(detail);
      let idx = detail.episodes.findIndex((e) => e.index === targetEpisodeIndex);
      if (idx < 0) idx = 0;
      playEpisodeIndex(idx, resumeMs);
      loadRelated(seriesId);
      loadReviews(seriesId, true);
    } catch (e) {
      showPlayerError(e.message);
    }
  }

  function renderDrawerDetail(detail) {
    $('#player-series-title').textContent = detail.title;
    $('#drawer-title').textContent = detail.title;
    $('#drawer-cover').src = detail.cover || '';
    $('#drawer-summary').textContent = detail.summary || '暂无简介';
    $('#player-backdrop').style.backgroundImage = detail.cover ? `url("${detail.cover}")` : 'none';

    const badges = [];
    if (detail.score) badges.push(`★ ${detail.score}分`);
    if (detail.heatText) badges.push(detail.heatText);
    if (detail.status) badges.push(detail.status);
    (detail.tags || []).slice(0, 4).forEach((t) => badges.push(t));
    $('#drawer-badges').innerHTML = badges.map((b) => `<span class="mini-tag">${esc(b)}</span>`).join('');

    const cast = detail.cast || [];
    $('#cast-section').classList.toggle('hidden', cast.length === 0);
    $('#cast-list').innerHTML = cast.map((c) => `
      <div class="cast-chip">
        ${c.avatar ? `<img src="${esc(c.avatar)}" alt="" />` : ''}
        <span>${esc(c.name)}${c.role ? ` · ${esc(c.role)}` : ''}</span>
      </div>`).join('');

    updateFavoriteBtn();
    renderEpisodeRanges(detail.episodes.length, 0);
  }

  function updateFavoriteBtn() {
    const d = state.player.detail;
    if (!d) return;
    const fav = isFavorited(d.id);
    const btn = $('#player-fav-btn');
    btn.textContent = fav ? '★ 已追剧' : '☆ 追剧';
    btn.classList.toggle('active', fav);
  }

  function renderEpisodeRanges(total, activeIdx) {
    const chunk = 30;
    const rangeStart = Math.floor(activeIdx / chunk) * chunk;
    state.player.epRangeStart = rangeStart;
    const rangesEl = $('#ep-ranges');
    if (total <= chunk) {
      rangesEl.innerHTML = '';
    } else {
      const buttons = [];
      for (let s = 0; s < total; s += chunk) {
        const e = Math.min(total, s + chunk);
        buttons.push(`<button class="ep-range-btn ${s === rangeStart ? 'active' : ''}" data-start="${s}">${s + 1}-${e}</button>`);
      }
      rangesEl.innerHTML = buttons.join('');
      rangesEl.querySelectorAll('.ep-range-btn').forEach((b) => {
        b.addEventListener('click', () => renderEpisodeGrid(Number(b.dataset.start)));
      });
    }
    renderEpisodeGrid(rangeStart);
  }

  function renderEpisodeGrid(start) {
    const detail = state.player.detail;
    if (!detail) return;
    state.player.epRangeStart = start;
    $('#ep-ranges').querySelectorAll('.ep-range-btn').forEach((b) => {
      b.classList.toggle('active', Number(b.dataset.start) === start);
    });
    const slice = detail.episodes.slice(start, start + 30);
    $('#ep-grid').innerHTML = slice.map((ep, offset) => {
      const idx = start + offset;
      return `<button class="ep-btn ${idx === state.player.epIndex ? 'active' : ''}" data-idx="${idx}">${ep.index || idx + 1}</button>`;
    }).join('');
    $('#ep-grid').querySelectorAll('.ep-btn').forEach((b) => {
      b.addEventListener('click', () => playEpisodeIndex(Number(b.dataset.idx), 0));
    });
  }

  async function playEpisodeIndex(idx, resumeMs = 0, forceRefresh = false) {
    const detail = state.player.detail;
    if (!detail || idx < 0 || idx >= detail.episodes.length) return;
    saveCurrentProgress(true);
    state.player.epIndex = idx;
    const ep = detail.episodes[idx];
    const nextEp = detail.episodes[idx + 1];
    const token = ++state.player.requestToken;

    $('#player-ep-subtitle').textContent = `第 ${ep.index || idx + 1} 集${ep.title ? ` · ${ep.title}` : ''}`;
    renderEpisodeRanges(detail.episodes.length, idx);
    resetDanmaku();
    loadComments(detail.id, ep.id, true);

    video.pause();
    video.removeAttribute('src');
    video.load();
    showPlayerLoading(`正在准备第 ${ep.index || idx + 1} 集片源...`);

    try {
      const quality = $('#ctrl-quality').value || 'auto';
      const prepared = await apiPost('/api/prepare', {
        seriesId: detail.id,
        episodeId: ep.id,
        albumId: ep.albumId || '',
        quality,
        nextEpisodeId: nextEp ? nextEp.id : '',
        force: forceRefresh,
      });
      if (token !== state.player.requestToken || !state.player.open) return;

      if (prepared.qualityLabel) {
        $('#player-ep-subtitle').textContent = `第 ${ep.index || idx + 1} 集 · ${prepared.qualityLabel}`;
      }
      video.src = prepared.streamUrl;
      video.playbackRate = Number($('#ctrl-speed').value) || 1;
      video.onloadedmetadata = () => {
        if (token !== state.player.requestToken) return;
        if (resumeMs > 1000 && video.duration && resumeMs / 1000 < video.duration - 2) {
          video.currentTime = resumeMs / 1000;
        }
        hidePlayerStates();
        video.play().catch(() => {});
        fetchDanmakuWindow(0);
      };
      video.onerror = () => {
        if (token !== state.player.requestToken) return;
        showPlayerError('当前视频解码或播放中断，点击重试将刷新清晰度/线路。');
      };
    } catch (e) {
      if (token !== state.player.requestToken) return;
      showPlayerError(e.message || '准备播放失败，请重试。');
    }
  }

  function showPlayerLoading(text) {
    $('#player-loading-text').textContent = text;
    $('#player-loading').classList.remove('hidden');
    $('#player-error').classList.add('hidden');
  }

  function showPlayerError(text) {
    $('#player-error-text').textContent = text;
    $('#player-error').classList.remove('hidden');
    $('#player-loading').classList.add('hidden');
  }

  function hidePlayerStates() {
    $('#player-loading').classList.add('hidden');
    $('#player-error').classList.add('hidden');
  }

  function saveCurrentProgress(force = false) {
    const detail = state.player.detail;
    if (!detail || !state.player.open) return;
    const now = Date.now();
    if (!force && now - state.player.lastProgressSaveAt < 5000) return;
    const ep = detail.episodes[state.player.epIndex];
    if (!ep) return;
    state.player.lastProgressSaveAt = now;
    const posMs = Math.floor((video.currentTime || 0) * 1000);
    const durMs = Math.floor((video.duration || 0) * 1000);
    apiPost('/api/library/progress', {
      seriesId: detail.id,
      title: detail.title,
      cover: detail.cover,
      episodeCount: detail.episodes.length,
      episodeId: ep.id,
      episodeIndex: ep.index || state.player.epIndex + 1,
      positionMs: posMs,
      durationMs: durMs,
    }).then(() => loadLibrary()).catch(() => {});
  }

  function closePlayer() {
    saveCurrentProgress(true);
    state.player.open = false;
    state.player.requestToken++;
    video.pause();
    video.removeAttribute('src');
    video.load();
    resetDanmaku();
    $('#player-overlay').classList.add('hidden');
    if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  }

  // Comments / Reviews / Related
  async function loadComments(seriesId, episodeId, reset = false) {
    if (reset) {
      state.player.commentsCursor = '';
      $('#comments-list').innerHTML = '<div class="status-tip">加载评论中...</div>';
      $('#comments-more').classList.add('hidden');
    }
    try {
      const qs = new URLSearchParams({ seriesId, episodeId, cursor: state.player.commentsCursor });
      const data = await apiGet(`/api/comments?${qs}`);
      const items = data.items || [];
      state.player.commentsCursor = data.nextCursor || '';
      const list = $('#comments-list');
      if (reset) list.innerHTML = '';
      list.insertAdjacentHTML('beforeend', items.map((c) => `
        <div class="comment-card">
          <div class="comment-head">
            <span class="comment-author">${esc(c.author)}</span>
            <span>👍 ${c.likes || 0}</span>
          </div>
          <div class="comment-text">${esc(c.text)}</div>
        </div>`).join(''));
      if (!list.children.length) list.innerHTML = '<div class="status-tip">本集暂无评论</div>';
      $('#comments-more').classList.toggle('hidden', !state.player.commentsCursor);
    } catch (e) {
      if (reset) $('#comments-list').innerHTML = `<div class="status-tip">${esc(e.message)}</div>`;
    }
  }

  async function loadReviews(seriesId, reset = false) {
    if (reset) {
      state.player.reviewsOffset = 0;
      $('#reviews-list').innerHTML = '<div class="status-tip">加载剧评中...</div>';
      $('#reviews-more').classList.add('hidden');
    }
    try {
      const data = await apiGet(`/api/reviews?seriesId=${encodeURIComponent(seriesId)}&offset=${state.player.reviewsOffset}`);
      const items = data.items || [];
      state.player.reviewsOffset = data.nextOffset || state.player.reviewsOffset + items.length;
      const list = $('#reviews-list');
      if (reset) list.innerHTML = '';
      list.insertAdjacentHTML('beforeend', items.map((r) => `
        <div class="comment-card">
          <div class="comment-head">
            <span class="comment-author">${esc(r.author)}${r.score ? ` · ★ ${r.score}` : ''}</span>
            <span>👍 ${r.likes || 0}</span>
          </div>
          <div class="comment-text">${esc(r.text)}</div>
        </div>`).join(''));
      if (!list.children.length) list.innerHTML = '<div class="status-tip">暂无剧评</div>';
      $('#reviews-more').classList.toggle('hidden', !data.hasMore);
    } catch (e) {
      if (reset) $('#reviews-list').innerHTML = `<div class="status-tip">${esc(e.message)}</div>`;
    }
  }

  async function loadRelated(seriesId) {
    $('#related-list').innerHTML = '<div class="status-tip">加载中...</div>';
    try {
      const data = await apiGet(`/api/related?id=${encodeURIComponent(seriesId)}`);
      const items = data.items || [];
      if (!items.length) {
        $('#related-list').innerHTML = '<div class="status-tip">暂无相关作品</div>';
        return;
      }
      $('#related-list').innerHTML = items.map((w) => `
        <div class="related-item" data-sid="${esc(w.id)}" data-upcoming="${w.upcoming ? '1' : '0'}">
          <img src="${esc(w.cover)}" alt="" />
          <div class="dl-info">
            <div class="dl-title">${esc(w.title)}</div>
            <div class="dl-sub">${esc(w.tag || (w.upcoming ? (w.releaseText || '待上线') : `全 ${w.episodeCount} 集`))}</div>
          </div>
        </div>`).join('');
      $('#related-list').querySelectorAll('.related-item').forEach((el) => {
        el.addEventListener('click', () => {
          if (el.dataset.upcoming === '1') { toast('该作品尚未上线'); return; }
          openDrama(el.dataset.sid);
        });
      });
    } catch (_) {
      $('#related-list').innerHTML = '<div class="status-tip">暂无相关作品</div>';
    }
  }

  // Danmaku Engine
  function resetDanmaku() {
    state.player.danmakuItems = [];
    state.player.danmakuFetchedUntil = -1;
    state.player.danmakuFetching = false;
    state.player.danmakuActive = [];
    state.player.danmakuShownIds.clear();
    state.player.lastDanmakuTimeMs = 0;
    dmCtx.clearRect(0, 0, dmCanvas.width, dmCanvas.height);
  }

  function updateDanmakuButton() {
    const btn = $('#ctrl-danmaku');
    btn.classList.toggle('active', state.player.danmakuEnabled);
    btn.textContent = state.player.danmakuEnabled ? '弹幕 开' : '弹幕 关';
  }

  async function fetchDanmakuWindow(startMs) {
    const detail = state.player.detail;
    if (!detail || !state.player.danmakuEnabled || state.player.danmakuFetching) return;
    const ep = detail.episodes[state.player.epIndex];
    if (!ep) return;
    const token = state.player.requestToken;
    state.player.danmakuFetching = true;
    try {
      const durMs = Math.max(60000, Math.floor((video.duration || 120) * 1000));
      const qs = new URLSearchParams({
        seriesId: detail.id,
        episodeId: ep.id,
        durationMs: String(durMs),
        startMs: String(Math.floor(startMs)),
      });
      const data = await apiGet(`/api/danmaku?${qs}`);
      if (token !== state.player.requestToken) return;
      const incoming = data.items || [];
      const existingIds = new Set(state.player.danmakuItems.map((d) => d.id));
      for (const item of incoming) {
        if (!existingIds.has(item.id)) state.player.danmakuItems.push(item);
      }
      state.player.danmakuItems.sort((a, b) => a.offsetMs - b.offsetMs);
      state.player.danmakuFetchedUntil = Math.max(state.player.danmakuFetchedUntil, data.nextStartMs || startMs + 30000);
    } catch (_) {
      state.player.danmakuFetchedUntil = Math.max(state.player.danmakuFetchedUntil, startMs + 30000);
    } finally {
      state.player.danmakuFetching = false;
    }
  }

  let lastAnimTs = 0;
  function renderDanmakuLoop(ts) {
    requestAnimationFrame(renderDanmakuLoop);
    if (!state.player.open) return;
    const rect = dmCanvas.getBoundingClientRect();
    if (rect.width > 0 && rect.height > 0 && (dmCanvas.width !== Math.floor(rect.width) || dmCanvas.height !== Math.floor(rect.height))) {
      dmCanvas.width = Math.floor(rect.width);
      dmCanvas.height = Math.floor(rect.height);
    }
    const dt = lastAnimTs ? Math.min(0.05, (ts - lastAnimTs) / 1000) : 0.016;
    lastAnimTs = ts;
    dmCtx.clearRect(0, 0, dmCanvas.width, dmCanvas.height);
    if (!state.player.danmakuEnabled || video.paused || !video.duration) return;

    const nowMs = video.currentTime * 1000;
    if (nowMs + 8000 >= state.player.danmakuFetchedUntil && nowMs < video.duration * 1000) {
      fetchDanmakuWindow(Math.max(0, state.player.danmakuFetchedUntil < 0 ? nowMs : state.player.danmakuFetchedUntil));
    }
    if (Math.abs(nowMs - state.player.lastDanmakuTimeMs) > 2500) {
      state.player.danmakuActive = [];
      state.player.danmakuShownIds.clear();
    }
    state.player.lastDanmakuTimeMs = nowMs;

    const tracks = Math.max(4, Math.min(10, Math.floor((dmCanvas.height * 0.55) / 34)));
    dmCtx.font = '600 18px "Microsoft YaHei UI", "PingFang SC", sans-serif';
    dmCtx.textBaseline = 'top';

    for (const d of state.player.danmakuItems) {
      if (d.offsetMs > nowMs + 100) break;
      if (d.offsetMs >= nowMs - 800 && !state.player.danmakuShownIds.has(d.id)) {
        state.player.danmakuShownIds.add(d.id);
        const w = dmCtx.measureText(d.text).width;
        const speed = (dmCanvas.width + w) / 7.5;
        let lane = 0;
        for (let l = 0; l < tracks; l++) {
          const blocking = state.player.danmakuActive.some((a) => a.lane === l && a.x + a.w > dmCanvas.width - 36);
          if (!blocking) { lane = l; break; }
          lane = (l + 1) % tracks;
        }
        state.player.danmakuActive.push({ text: d.text, x: dmCanvas.width + 10, y: 18 + lane * 34, w, speed, lane });
      }
    }

    const alpha = state.library.settings?.danmakuOpacity ?? 0.85;
    dmCtx.globalAlpha = alpha;
    dmCtx.lineWidth = 3;
    dmCtx.strokeStyle = 'rgba(0,0,0,0.72)';
    dmCtx.fillStyle = '#ffffff';
    const rate = video.playbackRate || 1;
    const nextActive = [];
    for (const a of state.player.danmakuActive) {
      a.x -= a.speed * dt * Math.min(rate, 2);
      if (a.x + a.w > -20) {
        dmCtx.strokeText(a.text, a.x, a.y);
        dmCtx.fillText(a.text, a.x, a.y);
        nextActive.push(a);
      }
    }
    state.player.danmakuActive = nextActive;
    dmCtx.globalAlpha = 1;
  }

  // ==================== Event Wiring ====================
  function bindEvents() {
    $$('.nav-item').forEach((btn) => btn.addEventListener('click', () => switchView(btn.dataset.view)));

    $('#theme-toggle').addEventListener('click', () => {
      const cur = document.documentElement.getAttribute('data-theme');
      const next = cur === 'dark' ? 'light' : 'dark';
      applyTheme(next);
      saveSetting({ theme: next });
    });

    // Home tabs
    $('#home-tabs').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#home-tabs').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.home.feed = p.dataset.feed;
        loadHome(true);
      });
    });
    $('#home-refresh').addEventListener('click', () => loadHome(true));
    $('#home-more').addEventListener('click', () => loadHome(false));
    $('#btn-all-history').addEventListener('click', () => {
      state.libTab = 'history';
      $$('#library-tabs .pill').forEach((b) => b.classList.toggle('active', b.dataset.tab === 'history'));
      switchView('library');
    });

    // Discover tabs
    $('#discover-genres').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#discover-genres').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.discover.genre = p.dataset.genre;
        state.discover.options = {};
        loadDiscoverFilters();
      });
    });
    $('#discover-more').addEventListener('click', () => loadDiscover(false));

    // Rank tabs
    $('#rank-boards').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#rank-boards').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.rank.board = p.dataset.board;
        state.rank.page = 1;
        loadRank();
      });
    });
    $('#rank-prev').addEventListener('click', () => { if (state.rank.page > 1) { state.rank.page--; loadRank(); } });
    $('#rank-next').addEventListener('click', () => { if (state.rank.page < state.rank.totalPages) { state.rank.page++; loadRank(); } });

    // Calendar tabs
    $('#cal-genres').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#cal-genres').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.calendar.genre = p.dataset.genre;
        loadCalendar(true);
      });
    });
    $('#cal-range').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#cal-range').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.calendar.recent14 = p.dataset.recent === 'true';
        loadCalendar(true);
      });
    });
    $('#calendar-more').addEventListener('click', () => loadCalendar(false));

    // Search
    let sugTimer = null;
    $('#search-input').addEventListener('input', (e) => {
      const val = e.target.value.trim();
      $('#search-clear').classList.toggle('hidden', !val);
      clearTimeout(sugTimer);
      if (!val) { $('#search-suggestions').classList.add('hidden'); return; }
      sugTimer = setTimeout(async () => {
        try {
          const data = await apiGet(`/api/suggestions?q=${encodeURIComponent(val)}`);
          const items = (data.items || []).slice(0, 8);
          const box = $('#search-suggestions');
          if (!items.length) { box.classList.add('hidden'); return; }
          box.innerHTML = items.map((s) => `<div class="suggestion-item">${esc(s)}</div>`).join('');
          box.classList.remove('hidden');
          box.querySelectorAll('.suggestion-item').forEach((it) => {
            it.addEventListener('click', () => runSearch(it.textContent));
          });
        } catch (_) {}
      }, 240);
    });
    $('#search-input').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') runSearch($('#search-input').value);
    });
    $('#search-btn').addEventListener('click', () => runSearch($('#search-input').value));
    $('#search-clear').addEventListener('click', () => {
      $('#search-input').value = '';
      $('#search-clear').classList.add('hidden');
      $('#search-suggestions').classList.add('hidden');
    });
    $('#search-more').addEventListener('click', () => runSearch(state.search.query, false));
    document.addEventListener('click', (e) => {
      if (!e.target.closest('.search-box')) $('#search-suggestions').classList.add('hidden');
    });

    // Library
    $('#library-tabs').querySelectorAll('.pill').forEach((p) => {
      p.addEventListener('click', () => {
        $('#library-tabs').querySelectorAll('.pill').forEach((b) => b.classList.remove('active'));
        p.classList.add('active');
        state.libTab = p.dataset.tab;
        renderLibraryView();
      });
    });
    $('#btn-clear-history').addEventListener('click', async () => {
      await apiPost('/api/library/history/clear');
      await loadLibrary();
      toast('已清空观看历史');
    });

    // Downloads
    $('#btn-open-dl-dir').addEventListener('click', () => apiPost('/api/download/open-folder', {}));
    setInterval(() => { if (state.view === 'downloads' || !$('#nav-dl-badge').classList.contains('hidden')) refreshDownloads(); }, 2500);

    // Player controls
    $('#player-close').addEventListener('click', closePlayer);
    $('#player-retry').addEventListener('click', () => playEpisodeIndex(state.player.epIndex, Math.floor((video.currentTime || 0) * 1000), true));
    $('#player-drawer-toggle').addEventListener('click', () => $('#player-drawer').classList.toggle('collapsed'));

    $('#player-fav-btn').addEventListener('click', async () => {
      const d = state.player.detail;
      if (!d) return;
      const res = await apiPost('/api/library/favorite', {
        id: d.id, title: d.title, cover: d.cover, episodeCount: d.episodes.length, summary: d.summary, studio: d.studio,
      });
      state.library.favorites = res.favorites || [];
      updateFavoriteBtn();
      toast(res.favorited ? '已加入追剧' : '已取消追剧');
    });

    $('#player-dl-btn').addEventListener('click', async () => {
      const d = state.player.detail;
      if (!d) return;
      const ep = d.episodes[state.player.epIndex];
      if (!ep) return;
      try {
        await apiPost('/api/download', {
          seriesId: d.id,
          seriesTitle: d.title,
          episodeId: ep.id,
          episodeIndex: ep.index || state.player.epIndex + 1,
          quality: $('#ctrl-quality').value || 'auto',
          albumId: ep.albumId || '',
        });
        toast(`已开始下载第 ${ep.index || state.player.epIndex + 1} 集 MP4`);
        refreshDownloads();
      } catch (e) {
        toast(e.message);
      }
    });

    $('#ctrl-play').addEventListener('click', () => video.paused ? video.play() : video.pause());
    $('#video-viewport').addEventListener('click', (e) => {
      if (e.target === video || e.target === dmCanvas) video.paused ? video.play() : video.pause();
    });
    $('#ctrl-prev').addEventListener('click', () => {
      if (state.player.epIndex > 0) playEpisodeIndex(state.player.epIndex - 1, 0);
      else toast('已经是第 1 集了');
    });
    $('#ctrl-next').addEventListener('click', () => {
      const d = state.player.detail;
      if (d && state.player.epIndex + 1 < d.episodes.length) playEpisodeIndex(state.player.epIndex + 1, 0);
      else toast('已经是最后一集了');
    });

    $('#ctrl-danmaku').addEventListener('click', () => {
      state.player.danmakuEnabled = !state.player.danmakuEnabled;
      updateDanmakuButton();
      saveSetting({ danmakuEnabled: state.player.danmakuEnabled });
      if (state.player.danmakuEnabled) fetchDanmakuWindow((video.currentTime || 0) * 1000);
    });
    $('#ctrl-quality').addEventListener('change', () => {
      saveSetting({ quality: $('#ctrl-quality').value });
      playEpisodeIndex(state.player.epIndex, Math.floor((video.currentTime || 0) * 1000), true);
    });
    $('#ctrl-speed').addEventListener('change', () => {
      const spd = Number($('#ctrl-speed').value) || 1;
      video.playbackRate = spd;
      saveSetting({ speed: spd });
    });
    $('#ctrl-autonext').addEventListener('change', () => {
      saveSetting({ autoPlayNext: $('#ctrl-autonext').checked });
    });
    $('#ctrl-mute').addEventListener('click', () => {
      video.muted = !video.muted;
      $('#ctrl-mute').textContent = video.muted ? '🔇' : '🔊';
    });
    $('#ctrl-volume').addEventListener('input', (e) => {
      video.volume = Number(e.target.value);
      video.muted = video.volume === 0;
      $('#ctrl-mute').textContent = video.muted ? '🔇' : '🔊';
    });
    $('#ctrl-pip').addEventListener('click', () => {
      if (document.pictureInPictureElement) document.exitPictureInPicture().catch(() => {});
      else if (video.requestPictureInPicture) video.requestPictureInPicture().catch(() => toast('暂不支持画中画'));
    });
    $('#ctrl-fullscreen').addEventListener('click', () => {
      if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
      else $('#player-stage').requestFullscreen?.().catch(() => {});
    });

    // Video events
    video.addEventListener('play', () => { $('#ctrl-play').textContent = '⏸'; });
    video.addEventListener('pause', () => { $('#ctrl-play').textContent = '▶'; saveCurrentProgress(true); });
    video.addEventListener('timeupdate', () => {
      const cur = video.currentTime || 0;
      const dur = video.duration || 0;
      $('#ctrl-time').textContent = `${formatTime(cur)} / ${formatTime(dur)}`;
      if (dur > 0) {
        const pct = (cur / dur) * 100;
        $('#progress-played').style.width = `${pct}%`;
        $('#seek-slider').value = String(Math.round(pct * 10));
        if (video.buffered.length) {
          const bufEnd = video.buffered.end(video.buffered.length - 1);
          $('#progress-buffered').style.width = `${Math.min(100, (bufEnd / dur) * 100)}%`;
        }
      }
      saveCurrentProgress(false);
    });
    video.addEventListener('ended', () => {
      saveCurrentProgress(true);
      const d = state.player.detail;
      if ($('#ctrl-autonext').checked && d && state.player.epIndex + 1 < d.episodes.length) {
        playEpisodeIndex(state.player.epIndex + 1, 0);
      }
    });
    $('#seek-slider').addEventListener('input', (e) => {
      if (video.duration > 0) video.currentTime = (Number(e.target.value) / 1000) * video.duration;
    });

    // Drawer tabs
    $$('.drawer-tab').forEach((tab) => {
      tab.addEventListener('click', () => {
        $$('.drawer-tab').forEach((b) => b.classList.remove('active'));
        $$('.dtab-pane').forEach((p) => p.classList.remove('active'));
        tab.classList.add('active');
        $(`#dtab-${tab.dataset.dtab}`).classList.add('active');
      });
    });
    $('#comments-more').addEventListener('click', () => {
      const d = state.player.detail;
      const ep = d?.episodes[state.player.epIndex];
      if (d && ep) loadComments(d.id, ep.id, false);
    });
    $('#reviews-more').addEventListener('click', () => {
      if (state.player.detail) loadReviews(state.player.detail.id, false);
    });

    // Mouse wheel episode switch on video viewport
    $('#video-viewport').addEventListener('wheel', (e) => {
      if (!state.player.open) return;
      e.preventDefault();
      const now = Date.now();
      if (now < state.player.wheelLockUntil) return;
      if (Math.abs(e.deltaY) < 25) return;
      state.player.wheelLockUntil = now + 520;
      const d = state.player.detail;
      if (!d) return;
      if (e.deltaY > 0 && state.player.epIndex + 1 < d.episodes.length) {
        playEpisodeIndex(state.player.epIndex + 1, 0);
      } else if (e.deltaY < 0 && state.player.epIndex > 0) {
        playEpisodeIndex(state.player.epIndex - 1, 0);
      }
    }, { passive: false });

    // Keyboard shortcuts
    document.addEventListener('keydown', (e) => {
      if (!state.player.open) return;
      if (['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName)) return;
      if (e.code === 'Space') {
        e.preventDefault();
        video.paused ? video.play() : video.pause();
      } else if (e.key === 'Escape') {
        closePlayer();
      } else if (e.key === 'ArrowUp') {
        e.preventDefault();
        if (state.player.epIndex > 0) playEpisodeIndex(state.player.epIndex - 1, 0);
      } else if (e.key === 'ArrowDown') {
        e.preventDefault();
        const d = state.player.detail;
        if (d && state.player.epIndex + 1 < d.episodes.length) playEpisodeIndex(state.player.epIndex + 1, 0);
      } else if (e.key === 'ArrowLeft') {
        e.preventDefault();
        video.currentTime = Math.max(0, (video.currentTime || 0) - 5);
      } else if (e.key === 'ArrowRight') {
        e.preventDefault();
        if (!e.repeat && !state.player.holdRightTimer) {
          state.player.holdRightTimer = setTimeout(() => {
            state.player.holdSpeedActive = true;
            state.player.savedSpeedBeforeHold = video.playbackRate || 1;
            video.playbackRate = Math.max(2, state.player.savedSpeedBeforeHold);
            $('#speed-hold-hud').classList.remove('hidden');
          }, 260);
        }
      } else if (e.key.toLowerCase() === 'd') {
        $('#ctrl-danmaku').click();
      } else if (e.key.toLowerCase() === 'm') {
        $('#ctrl-mute').click();
      } else if (e.key.toLowerCase() === 'f') {
        $('#ctrl-fullscreen').click();
      }
    });

    document.addEventListener('keyup', (e) => {
      if (e.key === 'ArrowRight') {
        if (state.player.holdRightTimer) {
          clearTimeout(state.player.holdRightTimer);
          state.player.holdRightTimer = null;
        }
        if (state.player.holdSpeedActive) {
          state.player.holdSpeedActive = false;
          video.playbackRate = state.player.savedSpeedBeforeHold || 1;
          $('#speed-hold-hud').classList.add('hidden');
        } else if (state.player.open && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName)) {
          video.currentTime = Math.min(video.duration || 0, (video.currentTime || 0) + 5);
        }
      }
    });
  }

  // Boot
  startHeartbeat();
  bindEvents();
  loadLibrary();
  loadHome(true);
  refreshDownloads();
  requestAnimationFrame(renderDanmakuLoop);
})();
