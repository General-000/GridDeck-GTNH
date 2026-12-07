import { matchesSearch } from './js/pinyin.js';
import {
  avatarColor,
  escHtml,
  fmtBytes,
  fmtCompact,
  fmtDuration,
  fmtFlow,
  fmtFluid,
  fmtNum,
} from './js/format.js';
import { renderSvgChart } from './js/charts.js';

const iconBlobUrls = new Map(); // key -> objectUrl
const iconPending = new Set();

const state = {
  authenticated: false,
  username: null,
  allowLocalNoAuth: false,
  authMode: 'code',
  bridges: [],
  selectedBridgeId: localStorage.getItem('gd_bridge_id') || '',
  overview: null,
  terminals: null,
  cpus: [],
  allEntries: [],
  interfacesReport: null,
  orders: [],
  history: [],
  topology: null,
  tab: 'storage',
  storage: {
    kind: 'all',
    filter: 'all',
    view: localStorage.getItem('gd_view_v3') || 'terminal',
    q: '',
    sort: 'count',
    order: 'desc',
    renderedKeys: [],
  },
  ifaceQuery: '',
  pinnedKeys: loadPinned(),
  recentOrders: loadRecentOrders(),
  craftModal: {
    entry: null,
    sim: null,
    tree: null,
    subtab: 'plan',
  },
  sse: null,
  fallbackTimer: null,
  pendingSync: false,
  hoveredEntry: null,
};

const $ = (id) => document.getElementById(id);

function loadPinned() {
  try {
    const raw = JSON.parse(localStorage.getItem('gd_pinned_keys') || '[]');
    return new Set(Array.isArray(raw) ? raw : []);
  } catch {
    return new Set();
  }
}

function savePinned() {
  localStorage.setItem('gd_pinned_keys', JSON.stringify(Array.from(state.pinnedKeys)));
}

function loadRecentOrders() {
  try {
    const raw = JSON.parse(localStorage.getItem('gd_recent_orders') || '[]');
    return Array.isArray(raw) ? raw.slice(0, 8) : [];
  } catch {
    return [];
  }
}

function pushRecentOrder(entry, amount) {
  const next = [
    { key: entry.key, displayName: entry.displayName, kind: entry.kind, regName: entry.regName, meta: entry.meta, amount },
    ...state.recentOrders.filter((r) => r.key !== entry.key),
  ].slice(0, 8);
  state.recentOrders = next;
  localStorage.setItem('gd_recent_orders', JSON.stringify(next));
  renderRecentOrders();
}

function toast(msg, type = 'info') {
  const el = document.createElement('div');
  el.className = `toast ${type}`;
  el.textContent = msg;
  $('toast-container').appendChild(el);
  setTimeout(() => el.remove(), 3200);
}

async function api(path, opts = {}) {
  const init = {
    method: opts.method || 'GET',
    headers: { Accept: 'application/json' },
    credentials: 'same-origin',
  };
  if (opts.body !== undefined) {
    init.headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(opts.body);
  }
  const res = await fetch(path, init);
  const data = await res.json().catch(() => ({ ok: false, error: `HTTP ${res.status}` }));
  if (res.status === 401) {
    showLogin();
    throw new Error(data.error || '请先登录');
  }
  if (!res.ok || data.ok === false) {
    throw new Error(data.error || `请求失败 (${res.status})`);
  }
  return data;
}

// Icon loader with persistent in-memory blob URL cache (zero flicker on updates)
function requestIcon(key, onReady) {
  if (!key) return;
  if (iconBlobUrls.has(key)) {
    onReady(iconBlobUrls.get(key));
    return;
  }
  if (iconPending.has(key)) return;
  iconPending.add(key);
  fetch(`/api/icons?key=${encodeURIComponent(key)}`, { credentials: 'same-origin' })
    .then((r) => {
      if (r.status === 200) {
        return r.blob().then((blob) => {
          const url = URL.createObjectURL(blob);
          iconBlobUrls.set(key, url);
          onReady(url);
        });
      }
      // Retry once after 2.5s if client is rendering it right now
      setTimeout(() => iconPending.delete(key), 2500);
    })
    .catch(() => {
      setTimeout(() => iconPending.delete(key), 5000);
    });
}

function iconBoxHtml(key, displayName, colorSeed) {
  const initials = (displayName || '?').trim().slice(0, 2).toUpperCase();
  const cached = key ? iconBlobUrls.get(key) : null;
  return `
    <div class="icon-box" style="${avatarColor(colorSeed || displayName)}">
      <span class="icon-fallback">${escHtml(initials)}</span>
      ${key ? `<img class="mc-icon ${cached ? '' : 'hidden'}" data-icon-key="${escHtml(key)}" ${cached ? `src="${cached}"` : ''} alt="" />` : ''}
    </div>
  `;
}

function hydrateIcons(rootEl) {
  if (!rootEl) return;
  rootEl.querySelectorAll('img[data-icon-key]').forEach((img) => {
    const key = img.dataset.iconKey;
    if (!key) return;
    if (iconBlobUrls.has(key)) {
      if (!img.src) img.src = iconBlobUrls.get(key);
      img.classList.remove('hidden');
      return;
    }
    requestIcon(key, (url) => {
      document.querySelectorAll(`img[data-icon-key="${CSS.escape(key)}"]`).forEach((el) => {
        el.src = url;
        el.classList.remove('hidden');
      });
    });
  });
}

// Floating Minecraft Tooltip
function showTooltip(ev, html) {
  const tt = $('mc-tooltip');
  tt.innerHTML = html;
  tt.classList.remove('hidden');
  moveTooltip(ev);
}

function moveTooltip(ev) {
  const tt = $('mc-tooltip');
  if (tt.classList.contains('hidden')) return;
  const pad = 14;
  let x = ev.clientX + pad;
  let y = ev.clientY + pad;
  const rect = tt.getBoundingClientRect();
  if (x + rect.width > window.innerWidth - 8) x = Math.max(8, ev.clientX - rect.width - pad);
  if (y + rect.height > window.innerHeight - 8) y = Math.max(8, ev.clientY - rect.height - pad);
  tt.style.left = `${x}px`;
  tt.style.top = `${y}px`;
}

function hideTooltip() {
  $('mc-tooltip').classList.add('hidden');
  state.hoveredEntry = null;
}

function entryTooltipHtml(e) {
  const isFluid = e.kind === 'fluid';
  const exactCount = isFluid ? fmtFluid(e.count) : fmtNum(e.count);
  const flowStr = fmtFlow(e.flowPerSec, isFluid);
  const flowHtml = flowStr
    ? `<div class="${e.flowPerSec > 0 ? 'tt-flow-pos' : 'tt-flow-neg'}">实时速率: ${escHtml(flowStr)}</div>`
    : '';
  const craftLine = e.craftable
    ? '<div class="tt-line" style="color:#22d3ee">✦ 可自动合成</div>'
    : '';
  const modLabel = isFluid ? 'Fluid' : (e.modId || 'minecraft');
  const idLabel = isFluid ? `fluid:${e.regName}` : `${e.regName}:${e.meta ?? 0}`;
  return `
    <div class="tt-name">${escHtml(e.displayName)}</div>
    <div class="tt-line">库存: ${escHtml(exactCount)}</div>
    ${flowHtml}
    ${craftLine}
    <div class="tt-mod">${escHtml(modLabel)} · ${escHtml(idLabel)}</div>
    <div class="tt-hint">${e.craftable ? '中键：下单合成 · ' : ''}右键：置顶 / 更多操作</div>
  `;
}

// Right-Click Context Menu
function hideContextMenu() {
  $('slot-ctx-menu').classList.add('hidden');
}

function showSlotContextMenu(ev, entry) {
  ev.preventDefault();
  hideTooltip();
  const menu = $('slot-ctx-menu');
  const pinned = state.pinnedKeys.has(entry.key);
  const items = [];
  if (entry.craftable) {
    items.push({ label: '⚙ 下单合成（中键快捷）', action: () => openCraftModal(entry) });
    items.push({ label: '🌲 查看递归材料树', action: () => openCraftModal(entry, null, 'tree') });
  }
  items.push({
    label: pinned ? '☆ 取消终端置顶' : '★ 置顶到终端顶部',
    action: () => {
      if (pinned) state.pinnedKeys.delete(entry.key);
      else state.pinnedKeys.add(entry.key);
      savePinned();
      renderStorageView(true);
    },
  });
  items.push({
    label: '📋 复制物品 ID',
    action: () => {
      const text = entry.kind === 'fluid' ? `fluid:${entry.regName}` : `${entry.regName}:${entry.meta ?? 0}`;
      navigator.clipboard?.writeText(text).then(() => toast(`已复制: ${text}`, 'success'));
    },
  });

  menu.innerHTML = items.map((it, i) => `<button class="ctx-item" data-ctx-idx="${i}">${escHtml(it.label)}</button>`).join('');
  menu.querySelectorAll('[data-ctx-idx]').forEach((btn) => {
    btn.addEventListener('click', () => {
      hideContextMenu();
      items[Number(btn.dataset.ctxIdx)].action();
    });
  });

  menu.classList.remove('hidden');
  const rect = menu.getBoundingClientRect();
  const x = Math.min(ev.clientX, window.innerWidth - rect.width - 8);
  const y = Math.min(ev.clientY, window.innerHeight - rect.height - 8);
  menu.style.left = `${Math.max(8, x)}px`;
  menu.style.top = `${Math.max(8, y)}px`;
}

// Auth & SSE Lifecycle
function showLogin() {
  state.authenticated = false;
  disconnectSse();
  $('app-view').classList.add('hidden');
  $('login-view').classList.remove('hidden');
  $('local-direct-wrap').classList.toggle('hidden', !state.allowLocalNoAuth);
}

function showApp() {
  state.authenticated = true;
  $('login-view').classList.add('hidden');
  $('app-view').classList.remove('hidden');
  $('user-badge').textContent = state.username || '玩家';
  syncViewButtons();
  renderRecentOrders();
  connectSse();
}

function connectSse() {
  disconnectSse();
  const pill = $('live-pill');
  pill.classList.remove('offline');
  $('live-text').textContent = 'SSE 实时推送中';

  try {
    const es = new EventSource('/api/events');
    state.sse = es;
    es.addEventListener('connected', () => {
      pill.classList.remove('offline');
      $('live-text').textContent = 'SSE 实时同步';
    });
    es.addEventListener('update', (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (!state.selectedBridgeId || msg.bridgeId === state.selectedBridgeId) {
          scheduleLiveSync();
        }
      } catch {
        scheduleLiveSync();
      }
    });
    es.onerror = () => {
      pill.classList.add('offline');
      $('live-text').textContent = '重连中...';
    };
  } catch {
    // fallback handled below
  }

  // Light fallback sync every 12s in case bridge list changes or SSE reconnects
  state.fallbackTimer = setInterval(() => {
    if (!document.hidden && state.authenticated) {
      refreshAll(true);
    }
  }, 12000);
}

function disconnectSse() {
  if (state.sse) {
    state.sse.close();
    state.sse = null;
  }
  if (state.fallbackTimer) {
    clearInterval(state.fallbackTimer);
    state.fallbackTimer = null;
  }
}

let syncDebounce = null;
function scheduleLiveSync() {
  if (syncDebounce) return;
  syncDebounce = setTimeout(async () => {
    syncDebounce = null;
    if (!state.authenticated || document.hidden) return;
    await Promise.all([loadOverview(), loadAllEntries()]);
    if (state.tab === 'trends') await loadHistory();
    $('live-pill').classList.remove('offline');
    $('live-text').textContent = 'SSE 实时同步 ' + new Date().toLocaleTimeString('zh-CN', { hour12: false });
  }, 180);
}

async function checkAuth() {
  try {
    const me = await fetch('/api/auth/me', { credentials: 'same-origin' }).then((r) => r.json());
    state.allowLocalNoAuth = !!me.allowLocalNoAuth;
    if (me.version) $('app-version').textContent = 'v' + me.version;
    if (me.authenticated) {
      state.username = me.username;
      showApp();
      await refreshAll();
    } else {
      showLogin();
    }
  } catch {
    showLogin();
  }
}

async function refreshAll(silent = false) {
  try {
    const res = await api('/api/bridges');
    state.bridges = res.bridges || [];
    renderBridgeSelect();

    if (state.bridges.length === 0) {
      $('empty-bridge').classList.remove('hidden');
      $('bridge-content').classList.add('hidden');
      return;
    }

    if (!state.bridges.some((b) => b.id === state.selectedBridgeId)) {
      state.selectedBridgeId = state.bridges[0].id;
      localStorage.setItem('gd_bridge_id', state.selectedBridgeId);
      $('bridge-select').value = state.selectedBridgeId;
    }

    $('empty-bridge').classList.add('hidden');
    $('bridge-content').classList.remove('hidden');

    const tasks = [loadOverview(), loadAllEntries()];
    if (state.tab === 'interfaces') tasks.push(loadInterfaces());
    if (state.tab === 'cpus') tasks.push(loadOrders());
    if (state.tab === 'trends') tasks.push(loadHistory());
    if (state.tab === 'topology' && !silent) tasks.push(loadTopology());
    await Promise.all(tasks);
  } catch (e) {
    if (!silent) toast(e.message, 'error');
  }
}

function renderBridgeSelect() {
  const sel = $('bridge-select');
  const prev = state.selectedBridgeId;
  sel.innerHTML = state.bridges.map((b) => {
    const dot = b.active ? '● ' : '○ ';
    return `<option value="${escHtml(b.id)}">${escHtml(dot + b.name)}</option>`;
  }).join('');
  if (prev && state.bridges.some((b) => b.id === prev)) {
    sel.value = prev;
  }
}

async function loadOverview() {
  if (!state.selectedBridgeId) return;
  const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/overview`);
  state.overview = data.summary;
  state.cpus = data.cpus || [];
  state.terminals = data.terminals || null;
  renderMetrics();
  renderTerminalsStrip();
  renderCpus();
}

async function loadAllEntries() {
  if (!state.selectedBridgeId) return;
  const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/storage?page=1&pageSize=2000`);
  state.allEntries = data.entries || [];
  renderStorageView(false);
}

async function loadInterfaces() {
  if (!state.selectedBridgeId) return;
  try {
    const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/interfaces`);
    state.interfacesReport = data;
    $('tab-iface-count').textContent = String(data.totalPatterns || 0);
    renderInterfaces();
  } catch (e) {
    toast(e.message, 'error');
  }
}

async function loadOrders() {
  if (!state.selectedBridgeId) return;
  try {
    const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/orders`);
    state.orders = data.orders || [];
    renderOrders();
  } catch {}
}

async function loadHistory() {
  if (!state.selectedBridgeId) return;
  const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/history`);
  state.history = data.points || [];
  renderCharts();
}

async function loadTopology() {
  if (!state.selectedBridgeId) return;
  try {
    const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/topology`);
    state.topology = data;
    renderTopology();
  } catch (e) {
    toast(e.message, 'error');
  }
}

function renderMetrics() {
  const s = state.overview;
  if (!s) return;

  const statusBadge = $('m-status-badge');
  if (s.active) {
    statusBadge.textContent = '在线';
    statusBadge.className = 'badge badge-green';
  } else {
    statusBadge.textContent = '离线 / 无频道';
    statusBadge.className = 'badge badge-red';
  }
  $('m-nodes').textContent = `${s.nodeCount} 节点`;
  $('m-coords').textContent = `维度 ${s.dim} · (${s.x}, ${s.y}, ${s.z})`;

  $('m-power-state').textContent = s.powered ? '供电正常' : '断电';
  $('m-power-state').className = s.powered ? 'badge badge-cyan' : 'badge badge-red';
  const shownPower = (s.powerUsage < 0.05 && s.idlePowerUsage > 0)
    ? `${s.idlePowerUsage.toFixed(1)} AE/t (静态)`
    : `${Math.round(s.powerUsage)} AE/t`;
  $('m-power-usage').textContent = shownPower;
  const pPct = s.maxStoredPower > 0 ? Math.min(100, (s.storedPower / s.maxStoredPower) * 100) : 0;
  $('m-power-bar').style.width = `${pPct.toFixed(1)}%`;
  $('m-power-sub').textContent = `储能 ${fmtNum(Math.round(s.storedPower))} / ${fmtNum(Math.round(s.maxStoredPower))} AE`;

  $('m-item-types').textContent = `种类 ${s.itemTypesUsed}/${s.itemTypesTotal}`;
  $('m-item-bytes').textContent = `${fmtBytes(s.itemBytesUsed)} / ${fmtBytes(s.itemBytesTotal)}`;
  const iPct = s.itemBytesTotal > 0 ? Math.min(100, (s.itemBytesUsed / s.itemBytesTotal) * 100) : 0;
  $('m-item-bar').style.width = `${iPct.toFixed(1)}%`;
  $('m-item-sub').textContent = `物品 ${s.itemEntriesCount} · 可合成样板 ${s.craftableCount}`;

  $('m-cpu-badge').textContent = s.cpuBusy > 0 ? `${s.cpuBusy} 运行中` : '全部空闲';
  $('m-cpu-badge').className = s.cpuBusy > 0 ? 'badge badge-amber' : 'badge badge-green';
  $('m-cpu-value').textContent = `${s.cpuBusy} / ${s.cpuTotal} CPU`;
  const fPct = s.fluidBytesTotal > 0 ? Math.min(100, (s.fluidBytesUsed / s.fluidBytesTotal) * 100) : 0;
  $('m-fluid-bar').style.width = `${fPct.toFixed(1)}%`;
  $('m-fluid-sub').textContent = `流体 ${fmtBytes(s.fluidBytesUsed)} / ${fmtBytes(s.fluidBytesTotal)} (${s.fluidEntriesCount} 种)`;

  $('tab-storage-count').textContent = String(s.itemEntriesCount + s.fluidEntriesCount);
  $('tab-cpu-count').textContent = String(s.cpuTotal);
}

function renderTerminalsStrip() {
  const t = state.terminals;
  const list = $('terminals-list');
  if (!t) {
    list.innerHTML = '<span class="muted small">扫描中...</span>';
    return;
  }

  const countByType = {};
  for (const item of (t.terminals || [])) {
    countByType[item.type] = (countByType[item.type] || 0) + 1;
  }

  const slots = [
    { key: 'crafting', label: 'ME 合成终端', mounted: t.hasCraftingTerminal, count: countByType.crafting || 0, onClick: () => { switchTab('storage'); setKindFilter('item'); } },
    { key: 'item', label: 'ME 物品终端', mounted: (countByType.item || 0) > 0, count: countByType.item || 0, onClick: () => { switchTab('storage'); setKindFilter('item'); } },
    { key: 'fluid', label: 'ME 流体终端', mounted: t.hasFluidTerminal, count: countByType.fluid || 0, onClick: () => { switchTab('storage'); setKindFilter('fluid'); } },
    { key: 'pattern', label: 'ME 样板终端', mounted: t.hasPatternTerminal, count: countByType.pattern || 0, onClick: () => switchTab('interfaces') },
    { key: 'interface', label: 'ME 接口终端', mounted: t.hasInterfaceTerminal, count: countByType.interface || 0, onClick: () => switchTab('interfaces') },
    { key: 'essentia', label: 'ME 源质终端', mounted: t.hasEssentiaTerminal, count: countByType.essentia || 0, onClick: () => toast('源质网络模块将在后续版本接入', 'info') },
    { key: 'wireless', label: '无线访问点', mounted: t.hasWireless, count: countByType.wireless || 0, onClick: () => switchTab('topology') },
  ];

  list.innerHTML = slots.map((s, idx) => `
    <button class="term-chip ${s.mounted ? 'mounted' : ''}" data-term-idx="${idx}" title="${s.mounted ? '已接入当前 AE 网络，点击跳转对应视图' : '当前 AE 网络未安装此终端（网页仍可直接访问基础视图）'}">
      <span class="tdot"></span>
      <span>${escHtml(s.label)}</span>
      ${s.count > 0 ? `<span class="mono">×${s.count}</span>` : '<span class="muted small">未装</span>'}
    </button>
  `).join('');

  list.querySelectorAll('[data-term-idx]').forEach((btn) => {
    btn.addEventListener('click', () => slots[Number(btn.dataset.termIdx)].onClick());
  });
}

function setKindFilter(kind) {
  state.storage.kind = kind;
  $('kind-group').querySelectorAll('.pill').forEach((b) => b.classList.toggle('active', b.dataset.kind === kind));
  renderStorageView(true);
}

function renderRecentOrders() {
  const bar = $('recent-orders-bar');
  const list = $('recent-orders-list');
  if (!state.recentOrders.length) {
    bar.classList.add('hidden');
    return;
  }
  bar.classList.remove('hidden');
  list.innerHTML = state.recentOrders.map((r, i) => `
    <button class="recent-chip" data-recent-idx="${i}">
      <span>${escHtml(r.displayName)}</span>
      <span class="muted mono">×${escHtml(r.kind === 'fluid' ? fmtFluid(r.amount) : fmtNum(r.amount))}</span>
    </button>
  `).join('');
  list.querySelectorAll('[data-recent-idx]').forEach((btn) => {
    btn.addEventListener('click', () => {
      const r = state.recentOrders[Number(btn.dataset.recentIdx)];
      if (r) openCraftModal(r, r.amount);
    });
  });
}

function syncViewButtons() {
  $('view-group').querySelectorAll('.pill').forEach((b) => {
    b.classList.toggle('active', b.dataset.view === state.storage.view);
  });
  const isTerm = state.storage.view === 'terminal';
  $('terminal-panel').classList.toggle('hidden', !isTerm);
  $('storage-table-card').classList.toggle('hidden', isTerm);
}

function getFilteredEntries() {
  const st = state.storage;
  const filtered = state.allEntries.filter((e) => {
    if (st.kind !== 'all' && e.kind !== st.kind) return false;
    if (st.filter === 'stored' && e.count <= 0) return false;
    if (st.filter === 'craftable' && !e.craftable) return false;
    if (st.filter === 'pinned' && !state.pinnedKeys.has(e.key)) return false;
    if (st.q && !matchesSearch(st.q, e.displayName, e.regName, e.modId)) return false;
    return true;
  });

  const asc = st.order === 'asc';
  filtered.sort((a, b) => {
    // Pinned items always float to the top
    const pa = state.pinnedKeys.has(a.key) ? 1 : 0;
    const pb = state.pinnedKeys.has(b.key) ? 1 : 0;
    if (pa !== pb) return pb - pa;

    let c = 0;
    if (st.sort === 'name') {
      c = (a.displayName || '').localeCompare(b.displayName || '', 'zh-CN');
    } else if (st.sort === 'flow') {
      c = Math.abs(a.flowPerSec || 0) - Math.abs(b.flowPerSec || 0);
    } else {
      c = (a.count || 0) - (b.count || 0);
    }
    if (c === 0) c = (a.displayName || '').localeCompare(b.displayName || '', 'zh-CN');
    return asc ? c : -c;
  });
  return filtered;
}

function renderStorageView(forceRebuild = false) {
  syncViewButtons();
  const entries = getFilteredEntries();
  $('storage-stat-line').textContent = `显示 ${entries.length} / ${state.allEntries.length} 项`;

  if (state.storage.view === 'terminal') {
    renderTerminalSlots(entries, forceRebuild);
  } else {
    renderStorageTable(entries);
  }

  // Refresh live tooltip content if user is hovering a slot
  if (state.hoveredEntry) {
    const updated = state.allEntries.find((e) => e.key === state.hoveredEntry.key);
    if (updated) {
      state.hoveredEntry = updated;
      const tt = $('mc-tooltip');
      if (!tt.classList.contains('hidden')) {
        tt.innerHTML = entryTooltipHtml(updated);
      }
    }
  }
}

function renderTerminalSlots(entries, forceRebuild) {
  const grid = $('terminal-grid');
  if (!entries.length) {
    state.storage.renderedKeys = [];
    grid.innerHTML = '<div class="muted center pad-lg" style="grid-column:1/-1">没有匹配的物品或流体</div>';
    return;
  }

  const nextKeys = entries.map((e) => e.key);
  const sameOrder = !forceRebuild
    && nextKeys.length === state.storage.renderedKeys.length
    && nextKeys.every((k, i) => k === state.storage.renderedKeys[i]);

  // Surgical in-place patch when slot order is unchanged (ZERO flicker / icon reload!)
  if (sameOrder) {
    const nodes = grid.children;
    for (let i = 0; i < entries.length; i++) {
      const e = entries[i];
      const slotEl = nodes[i];
      if (!slotEl) continue;
      slotEl._entry = e;
      const countEl = slotEl.querySelector('.ae-slot-count');
      const countText = (e.count <= 0 && e.craftable) ? '合成' : fmtCompact(e.count, e.kind === 'fluid');
      if (countEl && countEl.textContent !== countText) {
        countEl.textContent = countText;
        countEl.classList.toggle('craft-only', e.count <= 0 && e.craftable);
      }
      const flowEl = slotEl.querySelector('.ae-slot-flow');
      const hasPos = (e.flowPerSec || 0) >= 0.1;
      const hasNeg = (e.flowPerSec || 0) <= -0.1;
      if (flowEl) {
        flowEl.className = `ae-slot-flow ${hasPos ? 'pos' : (hasNeg ? 'neg' : 'hidden')}`;
      }
    }
    return;
  }

  state.storage.renderedKeys = nextKeys;
  const frag = document.createDocumentFragment();
  for (const e of entries) {
    const isFluid = e.kind === 'fluid';
    const isPinned = state.pinnedKeys.has(e.key);
    const cachedUrl = iconBlobUrls.get(e.key);
    const initials = (e.displayName || '?').trim().slice(0, 2).toUpperCase();
    const countText = (e.count <= 0 && e.craftable) ? '合成' : fmtCompact(e.count, isFluid);
    const hasPos = (e.flowPerSec || 0) >= 0.1;
    const hasNeg = (e.flowPerSec || 0) <= -0.1;

    const slot = document.createElement('div');
    slot.className = `ae-slot${isPinned ? ' pinned' : ''}${isFluid ? ' fluid-slot' : ''}`;
    slot._entry = e;
    slot.innerHTML = `
      <div class="ae-slot-fallback${cachedUrl ? ' hidden' : ''}" style="${avatarColor(e.regName)}">${escHtml(initials)}</div>
      <img class="ae-slot-icon${cachedUrl ? '' : ' hidden'}" data-slot-icon="${escHtml(e.key)}" ${cachedUrl ? `src="${cachedUrl}"` : ''} alt="" />
      ${isPinned ? '<span class="ae-slot-pin">★</span>' : ''}
      ${e.craftable ? '<span class="ae-slot-craft">+</span>' : ''}
      <span class="ae-slot-flow ${hasPos ? 'pos' : (hasNeg ? 'neg' : 'hidden')}"></span>
      <span class="ae-slot-count${e.count <= 0 && e.craftable ? ' craft-only' : ''}">${escHtml(countText)}</span>
    `;

    // Middle-click craft order (just like in-game AE2 ME Terminal!)
    slot.addEventListener('mousedown', (ev) => {
      if (ev.button === 1) {
        ev.preventDefault();
        const cur = slot._entry;
        if (cur.craftable) {
          openCraftModal(cur);
        } else {
          toast(`「${cur.displayName}」当前没有配置合成样板`, 'info');
        }
      }
    });
    slot.addEventListener('click', () => {
      const cur = slot._entry;
      if (cur.count <= 0 && cur.craftable) {
        openCraftModal(cur);
      }
    });
    slot.addEventListener('contextmenu', (ev) => showSlotContextMenu(ev, slot._entry));
    slot.addEventListener('mouseenter', (ev) => {
      state.hoveredEntry = slot._entry;
      showTooltip(ev, entryTooltipHtml(slot._entry));
    });
    slot.addEventListener('mousemove', moveTooltip);
    slot.addEventListener('mouseleave', hideTooltip);

    if (!cachedUrl) {
      requestIcon(e.key, (url) => {
        document.querySelectorAll(`img[data-slot-icon="${CSS.escape(e.key)}"]`).forEach((img) => {
          img.src = url;
          img.classList.remove('hidden');
          const fb = img.previousElementSibling;
          if (fb && fb.classList.contains('ae-slot-fallback')) fb.classList.add('hidden');
        });
      });
    }

    frag.appendChild(slot);
  }
  grid.innerHTML = '';
  grid.appendChild(frag);
}

function renderStorageTable(entries) {
  const tbody = $('storage-tbody');
  if (!entries.length) {
    tbody.innerHTML = '<tr><td colspan="5" class="muted center pad-lg">没有匹配条件的物品或流体</td></tr>';
    return;
  }
  const slice = entries.slice(0, 250);
  tbody.innerHTML = slice.map((e, i) => {
    const isFluid = e.kind === 'fluid';
    const countStr = isFluid ? fmtFluid(e.count) : fmtNum(e.count);
    const flowStr = fmtFlow(e.flowPerSec, isFluid);
    const flowCls = e.flowPerSec > 0 ? 'text-green' : (e.flowPerSec < 0 ? 'text-red' : 'muted');
    const typeBadge = isFluid
      ? '<span class="badge badge-cyan">流体</span>'
      : `<span class="badge badge-dim">${escHtml(e.modId || 'item')}</span>`;
    const craftBadge = e.craftable ? ' <span class="badge badge-indigo">可合成</span>' : '';
    const pinStar = state.pinnedKeys.has(e.key) ? '<span class="amber-text">★ </span>' : '';
    const actionBtn = e.craftable
      ? `<button class="btn btn-primary btn-sm" data-tbl-craft="${i}">下单</button>`
      : '<span class="muted small">--</span>';
    const subId = isFluid ? `fluid:${e.regName}` : `${e.regName}:${e.meta ?? 0}`;
    return `
      <tr data-tbl-row="${i}">
        <td>
          <div class="item-cell">
            ${iconBoxHtml(e.key, e.displayName, e.regName)}
            <div>
              <div class="item-name">${pinStar}${escHtml(e.displayName)}${craftBadge}</div>
              <div class="item-id">${escHtml(subId)}</div>
            </div>
          </div>
        </td>
        <td>${typeBadge}</td>
        <td class="num"><strong>${escHtml(countStr)}</strong></td>
        <td class="num ${flowCls}">${escHtml(flowStr || '-')}</td>
        <td class="actions-col">${actionBtn}</td>
      </tr>
    `;
  }).join('');
  hydrateIcons(tbody);
  tbody.querySelectorAll('[data-tbl-craft]').forEach((btn) => {
    btn.addEventListener('click', () => openCraftModal(slice[Number(btn.dataset.tblCraft)]));
  });
  tbody.querySelectorAll('[data-tbl-row]').forEach((row) => {
    row.addEventListener('mousedown', (ev) => {
      if (ev.button === 1) {
        ev.preventDefault();
        const e = slice[Number(row.dataset.tblRow)];
        if (e?.craftable) openCraftModal(e);
      }
    });
    row.addEventListener('contextmenu', (ev) => showSlotContextMenu(ev, slice[Number(row.dataset.tblRow)]));
  });
}

// ME Interface & Pattern Terminal View
function renderInterfaces() {
  const r = state.interfacesReport;
  const list = $('iface-list');
  if (!r) {
    list.innerHTML = '<div class="card pad-lg muted center">正在扫描网络中的 ME 接口与样板...</div>';
    return;
  }
  const q = state.ifaceQuery;
  const filtered = (r.interfaces || []).map((iface) => {
    const matchHost = matchesSearch(q, iface.name, `${iface.x},${iface.y},${iface.z}`);
    const pats = (iface.patterns || []).filter((p) =>
      matchHost || matchesSearch(q, p.outputName, ...(p.inputs || []))
    );
    if (!matchHost && pats.length === 0) return null;
    return { ...iface, shownPatterns: pats };
  }).filter(Boolean);

  $('iface-summary').textContent = `共 ${r.totalInterfaces} 台接口 · ${r.totalPatterns} 张样板`;
  if (!filtered.length) {
    list.innerHTML = '<div class="card pad-lg muted center">没有匹配的 ME 接口或样板</div>';
    return;
  }

  list.innerHTML = filtered.map((iface, idx) => {
    const patsHtml = iface.shownPatterns.length
      ? `<div class="iface-patterns">${iface.shownPatterns.map((p, pidx) => {
          const cachedUrl = p.outputKey ? iconBlobUrls.get(p.outputKey) : null;
          const initials = (p.outputName || '?').trim().slice(0, 2).toUpperCase();
          return `
            <div class="ae-slot" data-iface-idx="${idx}" data-pat-idx="${pidx}">
              <div class="ae-slot-fallback${cachedUrl ? ' hidden' : ''}" style="${avatarColor(p.outputKey || p.outputName)}">${escHtml(initials)}</div>
              ${p.outputKey ? `<img class="ae-slot-icon${cachedUrl ? '' : ' hidden'}" data-slot-icon="${escHtml(p.outputKey)}" ${cachedUrl ? `src="${cachedUrl}"` : ''} alt="" />` : ''}
              <span class="ae-slot-craft">+</span>
              <span class="ae-slot-count">×${escHtml(fmtCompact(p.outputCount, p.outputKind === 'fluid'))}</span>
            </div>
          `;
        }).join('')}</div>`
      : '<div class="iface-empty">当前接口内暂无样板</div>';

    return `
      <div class="card iface-card">
        <div class="iface-head">
          <div class="iface-title-wrap">
            ${iconBoxHtml(iface.iconKey, iface.name, iface.id)}
            <div>
              <div class="item-name">${escHtml(iface.name)}</div>
              <div class="item-id">维度 ${iface.dim} · (${iface.x}, ${iface.y}, ${iface.z}) · 优先级 ${iface.priority}</div>
            </div>
          </div>
          <span class="badge badge-cyan">样板 ${iface.usedSlots} / ${iface.totalSlots}</span>
        </div>
        ${patsHtml}
      </div>
    `;
  }).join('');

  hydrateIcons(list);
  list.querySelectorAll('[data-pat-idx]').forEach((slot) => {
    const iface = filtered[Number(slot.dataset.ifaceIdx)];
    const pat = iface.shownPatterns[Number(slot.dataset.patIdx)];
    const targetEntry = {
      key: pat.outputKey,
      displayName: pat.outputName,
      kind: pat.outputKind,
      regName: pat.outputKey || '',
      meta: 0,
      craftable: true,
    };
    const triggerCraft = () => {
      if (pat.outputKey) openCraftModal(targetEntry);
    };
    slot.addEventListener('mousedown', (ev) => {
      if (ev.button === 1) {
        ev.preventDefault();
        triggerCraft();
      }
    });
    slot.addEventListener('click', triggerCraft);
    slot.addEventListener('mouseenter', (ev) => {
      const inputsHtml = (pat.inputs || []).map((line) => `<div class="tt-line">· ${escHtml(line)}</div>`).join('');
      showTooltip(ev, `
        <div class="tt-name">${escHtml(pat.outputName)} × ${escHtml(fmtNum(pat.outputCount))}</div>
        <div class="tt-line" style="color:#a5b4fc">${pat.isCraftingTable ? '合成台样板' : '处理样板'} · 槽位 #${pat.slot + 1}</div>
        ${inputsHtml}
        <div class="tt-hint">点击或中键：直接下单合成</div>
      `);
    });
    slot.addEventListener('mousemove', moveTooltip);
    slot.addEventListener('mouseleave', hideTooltip);

    if (pat.outputKey && !iconBlobUrls.has(pat.outputKey)) {
      requestIcon(pat.outputKey, (url) => {
        document.querySelectorAll(`img[data-slot-icon="${CSS.escape(pat.outputKey)}"]`).forEach((img) => {
          img.src = url;
          img.classList.remove('hidden');
          const fb = img.previousElementSibling;
          if (fb && fb.classList.contains('ae-slot-fallback')) fb.classList.add('hidden');
        });
      });
    }
  });
}

function renderCpus() {
  const grid = $('cpu-grid');
  if (!state.cpus.length) {
    grid.innerHTML = '<div class="card pad-lg muted center">当前 AE 网络中没有检测到合成处理器 (CPU)</div>';
    return;
  }

  grid.innerHTML = state.cpus.map((cpu) => {
    let badge = '<span class="badge badge-green">空闲</span>';
    if (cpu.busy && cpu.suspended) badge = '<span class="badge badge-amber">已暂停</span>';
    else if (cpu.busy) badge = '<span class="badge badge-cyan">合成中</span>';

    let jobHtml = '<div class="muted small">当前空闲，等待新的合成任务</div>';
    if (cpu.busy) {
      const done = Math.max(0, (cpu.startCount || 0) - (cpu.remainingCount || 0));
      const pct = cpu.startCount > 0 ? Math.min(100, (done / cpu.startCount) * 100) : 0;
      const outCount = cpu.finalOutputKind === 'fluid'
        ? fmtFluid(cpu.finalOutputCount)
        : fmtNum(cpu.finalOutputCount);

      const activeChips = (cpu.activeTasks || []).map((t) =>
        `<span class="task-chip">制作中: ${escHtml(t.displayName)} ×${escHtml(t.kind === 'fluid' ? fmtFluid(t.count) : fmtNum(t.count))}</span>`
      ).join('');
      const pendingChips = (cpu.pendingTasks || []).map((t) =>
        `<span class="task-chip pending">等待: ${escHtml(t.displayName)} ×${escHtml(t.kind === 'fluid' ? fmtFluid(t.count) : fmtNum(t.count))}</span>`
      ).join('');

      jobHtml = `
        <div class="cpu-job-box">
          <div class="cpu-job-title">
            <span>${escHtml(cpu.finalOutputName || '合成任务')} × ${escHtml(outCount)}</span>
            <span class="muted small">${pct.toFixed(1)}% · ${fmtDuration(cpu.elapsedMs)}</span>
          </div>
          <div class="progress-bar"><div class="progress-fill ${cpu.suspended ? 'amber' : 'cyan'}" style="width:${pct.toFixed(1)}%"></div></div>
          <div class="muted small">剩余步骤: ${fmtNum(cpu.remainingCount)} / ${fmtNum(cpu.startCount)}${cpu.sourcePlayer ? ' · 下单人: ' + escHtml(cpu.sourcePlayer) : ''}</div>
          ${(activeChips || pendingChips) ? `<div class="task-chips">${activeChips}${pendingChips}</div>` : ''}
        </div>
      `;
    }

    const actionsHtml = cpu.busy && cpu.canCancel ? `
      <div class="cpu-actions">
        <button class="btn btn-ghost btn-sm" data-cpu-suspend="${cpu.index}">${cpu.suspended ? '继续任务' : '暂停任务'}</button>
        <button class="btn btn-danger btn-sm" data-cpu-cancel="${cpu.index}">取消任务</button>
      </div>
    ` : '';

    return `
      <div class="card cpu-card">
        <div class="cpu-head">
          <div>
            <div class="cpu-title">${escHtml(cpu.name)}</div>
            <div class="cpu-specs">
              <span>内存: ${fmtBytes(cpu.usedStorage)} / ${fmtBytes(cpu.availableStorage)}</span>
              <span>并行: ${cpu.coProcessors} 核</span>
            </div>
          </div>
          ${badge}
        </div>
        ${jobHtml}
        ${actionsHtml}
      </div>
    `;
  }).join('');

  grid.querySelectorAll('[data-cpu-cancel]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const idx = Number(btn.dataset.cpuCancel);
      if (!confirm('确认取消该 CPU 当前的合成任务？')) return;
      try {
        await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/cpus/${idx}/cancel`, { method: 'POST' });
        toast('已取消合成任务', 'success');
        await loadOverview();
      } catch (e) {
        toast(e.message, 'error');
      }
    });
  });

  grid.querySelectorAll('[data-cpu-suspend]').forEach((btn) => {
    btn.addEventListener('click', async () => {
      const idx = Number(btn.dataset.cpuSuspend);
      try {
        const r = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/cpus/${idx}/suspend`, { method: 'POST' });
        toast(r.suspended ? '已暂停合成任务' : '已恢复合成任务', 'success');
        await loadOverview();
      } catch (e) {
        toast(e.message, 'error');
      }
    });
  });
}

function renderOrders() {
  const tbody = $('orders-tbody');
  if (!state.orders.length) {
    tbody.innerHTML = '<tr><td colspan="5" class="muted center pad-lg">暂无远程下单记录</td></tr>';
    return;
  }
  tbody.innerHTML = state.orders.map((o) => `
    <tr>
      <td class="mono muted">${escHtml(new Date(o.ts).toLocaleString('zh-CN', { hour12: false }))}</td>
      <td><strong>${escHtml(o.displayName)}</strong></td>
      <td class="num">${escHtml(o.kind === 'fluid' ? fmtFluid(o.amount) : fmtNum(o.amount))}</td>
      <td>${escHtml(o.cpuName || '自动')}</td>
      <td class="muted">${escHtml(o.player || '-')}</td>
    </tr>
  `).join('');
}

function renderCharts() {
  const pts = state.history || [];
  const last = pts.length ? pts[pts.length - 1] : null;
  $('chart-power-cur').textContent = last ? `${Math.round(last.powerUsage)} AE/t` : '--';
  $('chart-item-cur').textContent = last ? fmtBytes(last.itemBytesUsed) : '--';
  $('chart-fluid-cur').textContent = last ? fmtBytes(last.fluidBytesUsed) : '--';
  $('chart-cpu-cur').textContent = last ? `${last.cpuBusy} 忙碌` : '--';

  renderSvgChart($('chart-power'), 'power', pts, (p) => p.powerUsage, '#22d3ee', (v) => `${Math.round(v)} AE`);
  renderSvgChart($('chart-item'), 'item', pts, (p) => p.itemBytesUsed, '#818cf8', fmtBytes);
  renderSvgChart($('chart-fluid'), 'fluid', pts, (p) => p.fluidBytesUsed, '#34d399', fmtBytes);
  renderSvgChart($('chart-cpu'), 'cpu', pts, (p) => p.cpuBusy, '#fbbf24', (v) => String(Math.round(v)));
}

function renderTopology() {
  const t = state.topology;
  if (!t) return;
  $('topo-stats').innerHTML = `
    <div class="topo-pill"><span class="muted">总节点</span><strong>${t.totalNodes}</strong></div>
    <div class="topo-pill"><span class="muted">在线</span><strong class="emerald-text">${t.activeNodes}</strong></div>
    <div class="topo-pill"><span class="muted">占频道设备</span><strong class="cyan-text">${t.channelRequiringNodes}</strong></div>
    <div class="topo-pill"><span class="muted">单线峰值频道</span><strong class="indigo-text">${t.maxLinkChannels}</strong></div>
    <div class="topo-pill"><span class="muted">缺频道告警</span><strong class="${t.missingChannelNodes > 0 ? 'text-red' : 'emerald-text'}">${t.missingChannelNodes}</strong></div>
    <div class="topo-pill"><span class="muted">总静态功耗</span><strong>${t.totalIdlePower} AE/t</strong></div>
  `;

  const issuesWrap = $('topo-issues-wrap');
  if (t.issues && t.issues.length > 0) {
    issuesWrap.classList.remove('hidden');
    $('topo-issues-list').innerHTML = t.issues.map((iss) => `
      <div class="issue-item">
        <div><strong>${escHtml(iss.name)}</strong> · <span class="text-red">${escHtml(iss.reason)}</span></div>
        <div class="muted mono">维度 ${iss.dim} · (${iss.x}, ${iss.y}, ${iss.z})</div>
      </div>
    `).join('');
  } else {
    issuesWrap.classList.add('hidden');
  }

  const tbody = $('topo-tbody');
  tbody.innerHTML = (t.devices || []).map((d) => `
    <tr>
      <td>
        <div class="item-cell">
          ${iconBoxHtml(d.iconKey, d.name, d.regName)}
          <div>
            <div class="item-name">${escHtml(d.name)}</div>
            <div class="item-id">${escHtml(d.regName)}</div>
          </div>
        </div>
      </td>
      <td class="num"><strong>${d.count}</strong></td>
      <td class="num">${d.channelUsers}</td>
      <td class="num ${d.offlineCount > 0 ? 'text-red' : 'muted'}">${d.offlineCount}</td>
      <td class="num">${d.totalIdlePower} AE/t</td>
    </tr>
  `).join('') || '<tr><td colspan="5" class="muted center pad-lg">未扫描到设备</td></tr>';
  hydrateIcons(tbody);
}

// Craft Modal
function openCraftModal(entry, presetAmount = null, initialSubtab = 'plan') {
  hideTooltip();
  hideContextMenu();
  state.craftModal.entry = entry;
  state.craftModal.sim = null;
  state.craftModal.tree = null;
  switchModalSubtab(initialSubtab);
  $('craft-modal-title').textContent = `下单合成：${entry.displayName}`;
  $('craft-modal-sub').textContent = entry.kind === 'fluid'
    ? `流体 (${entry.regName}) · 数量单位为 mB`
    : `物品 (${entry.regName}:${entry.meta ?? 0})`;
  $('craft-amount-label').textContent = entry.kind === 'fluid' ? '合成数量 (mB)' : '合成数量';
  $('craft-amount-input').value = presetAmount ? String(presetAmount) : (entry.kind === 'fluid' ? '1000' : '1');
  $('sim-loading').classList.add('hidden');
  $('sim-error').classList.add('hidden');
  $('sim-result').classList.add('hidden');
  $('tree-box').innerHTML = '<div class="muted center pad-lg">点击上方「计算合成计划」自动展开递归材料树</div>';
  $('btn-submit-craft').disabled = true;
  $('craft-modal').classList.remove('hidden');
  $('craft-amount-input').focus();
  $('craft-amount-input').select();
  if (presetAmount || initialSubtab === 'tree') {
    runSimulation();
  }
}

function closeCraftModal() {
  $('craft-modal').classList.add('hidden');
  state.craftModal.entry = null;
  state.craftModal.sim = null;
  state.craftModal.tree = null;
}

function switchModalSubtab(subtab) {
  state.craftModal.subtab = subtab;
  document.querySelectorAll('[data-modal-tab]').forEach((b) => {
    b.classList.toggle('active', b.dataset.modalTab === subtab);
  });
  $('modal-panel-plan').classList.toggle('hidden', subtab !== 'plan');
  $('modal-panel-tree').classList.toggle('hidden', subtab !== 'tree');
}

async function runSimulation() {
  const entry = state.craftModal.entry;
  if (!entry) return;
  const amount = Math.floor(Number($('craft-amount-input').value));
  if (!amount || amount <= 0) {
    toast('请输入大于 0 的合成数量', 'error');
    return;
  }
  const ignoreMissing = $('chk-ignore-missing').checked;
  const liteMode = $('chk-lite-mode').checked;

  $('sim-error').classList.add('hidden');
  $('sim-result').classList.add('hidden');
  $('sim-loading').classList.remove('hidden');
  $('btn-submit-craft').disabled = true;
  $('btn-run-sim').disabled = true;

  try {
    const [sim, tree] = await Promise.all([
      api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/craft/simulate`, {
        method: 'POST',
        body: { key: entry.key, amount, ignoreMissing, liteMode },
      }),
      api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/craft/tree?key=${encodeURIComponent(entry.key)}&amount=${amount}`)
        .catch(() => null),
    ]);
    state.craftModal.sim = sim;
    state.craftModal.tree = tree;
    renderSimResult(sim, ignoreMissing);
    renderCraftTree(tree);
  } catch (e) {
    $('sim-error').textContent = e.message;
    $('sim-error').classList.remove('hidden');
  } finally {
    $('sim-loading').classList.add('hidden');
    $('btn-run-sim').disabled = false;
  }
}

function renderSimResult(sim, ignoreMissing) {
  $('sim-result').classList.remove('hidden');
  $('sim-bytes').textContent = fmtBytes(sim.byteTotal);

  const hasMissing = sim.simulationMissing || (sim.missing && sim.missing.length > 0);
  const eligibleCpus = (sim.cpus || []).filter((c) => c.fits);

  const statusEl = $('sim-status');
  if (hasMissing && !ignoreMissing) {
    statusEl.textContent = '缺少材料（可勾选忽略缺料）';
    statusEl.className = 'text-red';
  } else if (hasMissing && ignoreMissing) {
    statusEl.textContent = '忽略缺料模式 · 可下单';
    statusEl.className = 'text-amber';
  } else if (!eligibleCpus.length) {
    statusEl.textContent = '暂无可用空闲 CPU';
    statusEl.className = 'text-amber';
  } else {
    statusEl.textContent = '材料齐全，可立即下单';
    statusEl.className = 'text-green';
  }

  const cpuSel = $('sim-cpu-select');
  const cpuOpts = ['<option value="">自动选择合适空闲 CPU</option>'];
  (sim.cpus || []).forEach((c) => {
    const label = `${c.name} (${fmtBytes(c.availableStorage)}, ${c.coProcessors}核)${c.busy ? ' [忙碌]' : (!c.fits ? ' [容量不足]' : '')}`;
    cpuOpts.push(`<option value="${c.index}" ${c.fits ? '' : 'disabled'}>${escHtml(label)}</option>`);
  });
  cpuSel.innerHTML = cpuOpts.join('');

  const planRows = (sim.plan || []).slice().sort((a, b) => (b.missing - a.missing) || (b.toCraft - a.toCraft));
  $('sim-plan-tbody').innerHTML = planRows.map((p) => {
    const fmt = p.kind === 'fluid' ? fmtFluid : fmtNum;
    return `
      <tr>
        <td>${escHtml(p.displayName)}</td>
        <td class="num">${p.stored > 0 ? escHtml(fmt(p.stored)) : '-'}</td>
        <td class="num">${p.toCraft > 0 ? escHtml(fmt(p.toCraft)) : '-'}</td>
        <td class="num ${p.missing > 0 ? 'text-red' : ''}">${p.missing > 0 ? escHtml(fmt(p.missing)) : '-'}</td>
      </tr>
    `;
  }).join('') || '<tr><td colspan="4" class="center muted">无材料明细</td></tr>';

  $('btn-submit-craft').disabled = (hasMissing && !ignoreMissing) || !sim.simId || !eligibleCpus.length;
}

function renderTreeNode(node, isRoot = false) {
  const fmt = node.kind === 'fluid' ? fmtFluid : fmtNum;
  const tag = node.cycle
    ? '<span class="badge badge-amber">循环</span>'
    : (node.hasPattern ? '<span class="badge badge-indigo">样板</span>' : '<span class="badge badge-dim">原料</span>');
  const missHtml = node.missing > 0
    ? `<span class="text-red">缺 ${escHtml(fmt(node.missing))}</span>`
    : '<span class="text-green">充足</span>';
  const childrenHtml = (node.children || []).map((c) => renderTreeNode(c, false)).join('');
  return `
    <div class="tree-node ${isRoot ? 'root' : ''}">
      <div class="tree-row">
        <div class="tree-left">${tag}<strong>${escHtml(node.displayName)}</strong></div>
        <div class="tree-nums">
          <span>需 ${escHtml(fmt(node.required))}</span>
          <span class="muted">存 ${escHtml(fmt(node.stored))}</span>
          ${missHtml}
        </div>
      </div>
      ${childrenHtml}
    </div>
  `;
}

function renderCraftTree(tree) {
  const box = $('tree-box');
  if (!tree || !tree.root) {
    box.innerHTML = '<div class="muted center pad-lg">未能展开材料树</div>';
    return;
  }
  const note = tree.truncated ? '<div class="muted small" style="margin-bottom:8px">注：配方层级较深，已按上限安全截断显示。</div>' : '';
  box.innerHTML = note + renderTreeNode(tree.root, true);
}

async function submitCraft() {
  const sim = state.craftModal.sim;
  const entry = state.craftModal.entry;
  if (!sim || !sim.simId) return;
  const rawCpu = $('sim-cpu-select').value;
  const cpuIndex = rawCpu === '' ? null : Number(rawCpu);
  $('btn-submit-craft').disabled = true;
  try {
    await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/craft/submit`, {
      method: 'POST',
      body: { simId: sim.simId, cpuIndex },
    });
    if (entry) pushRecentOrder(entry, sim.requestedAmount);
    toast(`已提交合成任务：${sim.displayName} × ${fmtNum(sim.requestedAmount)}`, 'success');
    closeCraftModal();
    switchTab('cpus');
    await Promise.all([loadOverview(), loadOrders()]);
  } catch (e) {
    toast(e.message, 'error');
    $('btn-submit-craft').disabled = false;
  }
}

function switchTab(tab) {
  state.tab = tab;
  hideTooltip();
  hideContextMenu();
  document.querySelectorAll('.nav-tab').forEach((b) => {
    b.classList.toggle('active', b.dataset.tab === tab);
  });
  document.querySelectorAll('.tab-panel').forEach((p) => {
    p.classList.toggle('hidden', p.id !== `tab-${tab}`);
  });
  if (tab === 'storage') renderStorageView(true);
  if (tab === 'interfaces') loadInterfaces();
  if (tab === 'cpus') loadOrders();
  if (tab === 'trends') loadHistory();
  if (tab === 'topology') loadTopology();
}

function bindEvents() {
  document.addEventListener('click', (ev) => {
    if (!ev.target.closest('#slot-ctx-menu')) hideContextMenu();
  });
  document.addEventListener('keydown', (ev) => {
    if (ev.key === 'Escape') {
      hideContextMenu();
      closeCraftModal();
    }
  });

  document.querySelectorAll('.auth-tab').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.authMode = btn.dataset.authMode;
      document.querySelectorAll('.auth-tab').forEach((b) => b.classList.toggle('active', b === btn));
      $('field-code').classList.toggle('hidden', state.authMode !== 'code');
      $('field-password').classList.toggle('hidden', state.authMode !== 'password');
    });
  });

  $('login-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    $('login-error').classList.add('hidden');
    const username = $('login-username').value.trim();
    const body = { username };
    if (state.authMode === 'code') body.code = $('login-code').value.trim();
    else body.password = $('login-password').value;

    try {
      const res = await api('/api/auth/login', { method: 'POST', body });
      state.username = res.username;
      showApp();
      await refreshAll();
      toast(`欢迎回来，${res.username}`, 'success');
    } catch (e) {
      $('login-error').textContent = e.message;
      $('login-error').classList.remove('hidden');
    }
  });

  $('btn-local-direct').addEventListener('click', async () => {
    try {
      const res = await api('/api/auth/login', { method: 'POST', body: { local: true } });
      state.username = res.username;
      showApp();
      await refreshAll();
    } catch (e) {
      $('login-error').textContent = e.message;
      $('login-error').classList.remove('hidden');
    }
  });

  $('btn-logout').addEventListener('click', async () => {
    await fetch('/api/auth/logout', { method: 'POST', credentials: 'same-origin' }).catch(() => {});
    showLogin();
  });

  $('bridge-select').addEventListener('change', (ev) => {
    state.selectedBridgeId = ev.target.value;
    localStorage.setItem('gd_bridge_id', state.selectedBridgeId);
    state.storage.renderedKeys = [];
    refreshAll();
  });

  $('btn-rename-bridge').addEventListener('click', async () => {
    if (!state.overview) return;
    const next = prompt('请输入该 AE 网络中枢的新名称：', state.overview.name);
    if (!next || !next.trim()) return;
    try {
      await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/rename`, {
        method: 'POST',
        body: { name: next.trim() },
      });
      toast('网络名称已更新', 'success');
      await refreshAll();
    } catch (e) {
      toast(e.message, 'error');
    }
  });

  $('btn-refresh').addEventListener('click', () => refreshAll());
  $('btn-reload-topo').addEventListener('click', () => loadTopology());
  $('btn-reload-ifaces').addEventListener('click', () => loadInterfaces());

  document.querySelectorAll('.nav-tab').forEach((btn) => {
    btn.addEventListener('click', () => switchTab(btn.dataset.tab));
  });

  $('storage-search').addEventListener('input', (ev) => {
    state.storage.q = ev.target.value;
    renderStorageView(true);
  });

  $('iface-search').addEventListener('input', (ev) => {
    state.ifaceQuery = ev.target.value;
    renderInterfaces();
  });

  $('kind-group').querySelectorAll('.pill').forEach((btn) => {
    btn.addEventListener('click', () => setKindFilter(btn.dataset.kind));
  });

  $('filter-group').querySelectorAll('.pill').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.storage.filter = btn.dataset.filter;
      $('filter-group').querySelectorAll('.pill').forEach((b) => b.classList.toggle('active', b === btn));
      renderStorageView(true);
    });
  });

  $('view-group').querySelectorAll('.pill').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.storage.view = btn.dataset.view;
      localStorage.setItem('gd_view_v3', state.storage.view);
      renderStorageView(true);
    });
  });

  $('storage-sort').addEventListener('change', (ev) => {
    const [sort, order] = ev.target.value.split(':');
    state.storage.sort = sort;
    state.storage.order = order;
    renderStorageView(true);
  });

  // Craft Modal
  $('btn-close-craft').addEventListener('click', closeCraftModal);
  $('btn-cancel-craft').addEventListener('click', closeCraftModal);
  $('craft-modal').addEventListener('click', (ev) => {
    if (ev.target === $('craft-modal')) closeCraftModal();
  });
  document.querySelectorAll('[data-modal-tab]').forEach((btn) => {
    btn.addEventListener('click', () => switchModalSubtab(btn.dataset.modalTab));
  });
  $('btn-run-sim').addEventListener('click', runSimulation);
  $('btn-submit-craft').addEventListener('click', submitCraft);
  $('craft-amount-input').addEventListener('keydown', (ev) => {
    if (ev.key === 'Enter') runSimulation();
  });
  $('craft-presets').querySelectorAll('.pill').forEach((btn) => {
    btn.addEventListener('click', () => {
      $('craft-amount-input').value = btn.dataset.amt;
      runSimulation();
    });
  });
}

bindEvents();
checkAuth();
