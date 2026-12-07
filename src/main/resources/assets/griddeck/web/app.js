(() => {
  const state = {
    authenticated: false,
    username: null,
    allowLocalNoAuth: false,
    authMode: 'code',
    bridges: [],
    selectedBridgeId: localStorage.getItem('gd_bridge_id') || '',
    overview: null,
    cpus: [],
    tab: 'storage',
    storage: {
      kind: 'all',
      filter: 'all',
      q: '',
      sort: 'count',
      order: 'desc',
      page: 1,
      pageSize: 60,
      total: 0,
      entries: [],
    },
    craftModal: {
      entry: null,
      sim: null,
    },
    pollTimer: null,
    searchDebounce: null,
  };

  const $ = (id) => document.getElementById(id);

  function toast(msg, type = 'info') {
    const el = document.createElement('div');
    el.className = `toast ${type}`;
    el.textContent = msg;
    $('toast-container').appendChild(el);
    setTimeout(() => el.remove(), 3500);
  }

  async function api(path, opts = {}) {
    const init = {
      method: opts.method || 'GET',
      headers: { 'Accept': 'application/json' },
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

  function fmtNum(n) {
    if (n === null || n === undefined) return '0';
    const abs = Math.abs(n);
    if (abs >= 1e9) return (n / 1e9).toFixed(2) + 'B';
    if (abs >= 1e6) return (n / 1e6).toFixed(2) + 'M';
    if (abs >= 1e4) return (n / 1e3).toFixed(1) + 'K';
    return Number(n).toLocaleString('en-US');
  }

  function fmtFluid(mb) {
    if (!mb) return '0 mB';
    if (mb >= 1e9) return (mb / 1e9).toFixed(2) + ' MB';
    if (mb >= 1e6) return (mb / 1e6).toFixed(2) + ' kB';
    if (mb >= 1000) return (mb / 1000).toFixed(mb % 1000 === 0 ? 0 : 2) + ' B';
    return `${mb} mB`;
  }

  function fmtBytes(b) {
    if (!b) return '0 B';
    if (b >= 1024 * 1024 * 1024) return (b / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
    if (b >= 1024 * 1024) return (b / (1024 * 1024)).toFixed(2) + ' MB';
    if (b >= 1024) return (b / 1024).toFixed(1) + ' KB';
    return `${b} B`;
  }

  function fmtDuration(ms) {
    if (!ms || ms < 0) return '0s';
    const sec = Math.floor(ms / 1000);
    if (sec < 60) return `${sec}s`;
    const m = Math.floor(sec / 60);
    const s = sec % 60;
    if (m < 60) return `${m}m ${s}s`;
    const h = Math.floor(m / 60);
    return `${h}h ${m % 60}m`;
  }

  function avatarColor(str) {
    let h = 0;
    for (let i = 0; i < (str || '').length; i++) {
      h = (h * 31 + str.charCodeAt(i)) >>> 0;
    }
    const hue = h % 360;
    return `background: hsla(${hue}, 65%, 45%, 0.22); color: hsl(${hue}, 85%, 74%);`;
  }

  function escHtml(s) {
    return String(s ?? '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function showLogin() {
    state.authenticated = false;
    stopPolling();
    $('app-view').classList.add('hidden');
    $('login-view').classList.remove('hidden');
    if (state.allowLocalNoAuth) {
      $('local-direct-wrap').classList.remove('hidden');
    } else {
      $('local-direct-wrap').classList.add('hidden');
    }
  }

  function showApp() {
    state.authenticated = true;
    $('login-view').classList.add('hidden');
    $('app-view').classList.remove('hidden');
    $('user-badge').textContent = state.username || '玩家';
    startPolling();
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
    } catch (e) {
      showLogin();
    }
  }

  function startPolling() {
    stopPolling();
    state.pollTimer = setInterval(() => {
      if (!document.hidden && state.authenticated) {
        refreshAll(true);
      }
    }, 2500);
  }

  function stopPolling() {
    if (state.pollTimer) {
      clearInterval(state.pollTimer);
      state.pollTimer = null;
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

      await Promise.all([loadOverview(), loadStorage()]);
      $('live-text').textContent = '实时同步 ' + new Date().toLocaleTimeString('zh-CN', { hour12: false });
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
    renderMetrics();
    renderCpus();
  }

  async function loadStorage() {
    if (!state.selectedBridgeId) return;
    const st = state.storage;
    const qs = new URLSearchParams({
      kind: st.kind,
      filter: st.filter,
      q: st.q,
      sort: st.sort,
      order: st.order,
      page: String(st.page),
      pageSize: String(st.pageSize),
    });
    const data = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/storage?${qs}`);
    st.total = data.total || 0;
    st.entries = data.entries || [];
    renderStorage();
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
    $('m-power-usage').textContent = `${Math.round(s.powerUsage)} AE/t`;
    const pPct = s.maxStoredPower > 0 ? Math.min(100, (s.storedPower / s.maxStoredPower) * 100) : 0;
    $('m-power-bar').style.width = `${pPct.toFixed(1)}%`;
    $('m-power-sub').textContent = `储能 ${fmtNum(Math.round(s.storedPower))} / ${fmtNum(Math.round(s.maxStoredPower))} AE`;

    $('m-item-types').textContent = `种类 ${s.itemTypesUsed}/${s.itemTypesTotal}`;
    $('m-item-bytes').textContent = `${fmtBytes(s.itemBytesUsed)} / ${fmtBytes(s.itemBytesTotal)}`;
    const iPct = s.itemBytesTotal > 0 ? Math.min(100, (s.itemBytesUsed / s.itemBytesTotal) * 100) : 0;
    $('m-item-bar').style.width = `${iPct.toFixed(1)}%`;
    $('m-item-sub').textContent = `物品条目 ${s.itemEntriesCount} · 可合成样板 ${s.craftableCount}`;

    $('m-cpu-badge').textContent = s.cpuBusy > 0 ? `${s.cpuBusy} 运行中` : '全部空闲';
    $('m-cpu-badge').className = s.cpuBusy > 0 ? 'badge badge-amber' : 'badge badge-green';
    $('m-cpu-value').textContent = `${s.cpuBusy} / ${s.cpuTotal} CPU`;
    const fPct = s.fluidBytesTotal > 0 ? Math.min(100, (s.fluidBytesUsed / s.fluidBytesTotal) * 100) : 0;
    $('m-fluid-bar').style.width = `${fPct.toFixed(1)}%`;
    $('m-fluid-sub').textContent = `流体 ${fmtBytes(s.fluidBytesUsed)} / ${fmtBytes(s.fluidBytesTotal)} (${s.fluidEntriesCount} 种)`;

    $('tab-storage-count').textContent = String(s.itemEntriesCount + s.fluidEntriesCount);
    $('tab-cpu-count').textContent = String(s.cpuTotal);
  }

  function renderStorage() {
    const st = state.storage;
    const tbody = $('storage-tbody');
    if (!st.entries.length) {
      tbody.innerHTML = '<tr><td colspan="4" class="muted center pad-lg">没有匹配条件的物品或流体</td></tr>';
    } else {
      tbody.innerHTML = st.entries.map((e, i) => {
        const isFluid = e.kind === 'fluid';
        const initials = (e.displayName || '?').trim().slice(0, 2).toUpperCase();
        const countStr = isFluid ? fmtFluid(e.count) : fmtNum(e.count);
        const typeBadge = isFluid
          ? '<span class="badge badge-cyan">流体</span>'
          : `<span class="badge badge-dim">${escHtml(e.modId || 'item')}</span>`;
        const craftBadge = e.craftable ? ' <span class="badge badge-indigo">可合成</span>' : '';
        const actionBtn = e.craftable
          ? `<button class="btn btn-primary btn-sm" data-craft-idx="${i}">下单合成</button>`
          : '<span class="muted small">无样板</span>';
        const subId = e.kind === 'item' ? `${e.regName}:${e.meta}` : `fluid:${e.regName}`;
        return `
          <tr>
            <td>
              <div class="item-cell">
                <div class="item-avatar" style="${avatarColor(e.regName)}">${escHtml(initials)}</div>
                <div>
                  <div class="item-name">${escHtml(e.displayName)}${craftBadge}</div>
                  <div class="item-id">${escHtml(subId)}</div>
                </div>
              </div>
            </td>
            <td>${typeBadge}</td>
            <td class="num"><strong>${escHtml(countStr)}</strong></td>
            <td class="actions-col">${actionBtn}</td>
          </tr>
        `;
      }).join('');

      tbody.querySelectorAll('[data-craft-idx]').forEach((btn) => {
        btn.addEventListener('click', () => {
          const entry = st.entries[Number(btn.dataset.craftIdx)];
          if (entry) openCraftModal(entry);
        });
      });
    }

    const totalPages = Math.max(1, Math.ceil(st.total / st.pageSize));
    $('page-info').textContent = `共 ${st.total} 条 · 第 ${st.page} / ${totalPages} 页`;
    $('btn-prev-page').disabled = st.page <= 1;
    $('btn-next-page').disabled = st.page >= totalPages;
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

  // Craft Modal
  function openCraftModal(entry) {
    state.craftModal.entry = entry;
    state.craftModal.sim = null;
    $('craft-modal-title').textContent = `下单合成：${entry.displayName}`;
    $('craft-modal-sub').textContent = entry.kind === 'fluid'
      ? `流体 (${entry.regName}) · 数量单位为 mB`
      : `物品 (${entry.regName}:${entry.meta})`;
    $('craft-amount-label').textContent = entry.kind === 'fluid' ? '合成数量 (mB)' : '合成数量';
    $('craft-amount-input').value = entry.kind === 'fluid' ? '1000' : '1';
    $('sim-loading').classList.add('hidden');
    $('sim-error').classList.add('hidden');
    $('sim-result').classList.add('hidden');
    $('btn-submit-craft').disabled = true;
    $('craft-modal').classList.remove('hidden');
    $('craft-amount-input').focus();
  }

  function closeCraftModal() {
    $('craft-modal').classList.add('hidden');
    state.craftModal.entry = null;
    state.craftModal.sim = null;
  }

  async function runSimulation() {
    const entry = state.craftModal.entry;
    if (!entry) return;
    const amount = Math.floor(Number($('craft-amount-input').value));
    if (!amount || amount <= 0) {
      toast('请输入大于 0 的合成数量', 'error');
      return;
    }

    $('sim-error').classList.add('hidden');
    $('sim-result').classList.add('hidden');
    $('sim-loading').classList.remove('hidden');
    $('btn-submit-craft').disabled = true;
    $('btn-run-sim').disabled = true;

    try {
      const sim = await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/craft/simulate`, {
        method: 'POST',
        body: { key: entry.key, amount },
      });
      state.craftModal.sim = sim;
      renderSimResult(sim);
    } catch (e) {
      $('sim-error').textContent = e.message;
      $('sim-error').classList.remove('hidden');
    } finally {
      $('sim-loading').classList.add('hidden');
      $('btn-run-sim').disabled = false;
    }
  }

  function renderSimResult(sim) {
    $('sim-result').classList.remove('hidden');
    $('sim-bytes').textContent = fmtBytes(sim.byteTotal);

    const hasMissing = sim.simulationMissing || (sim.missing && sim.missing.length > 0);
    const eligibleCpus = (sim.cpus || []).filter((c) => c.fits);

    const statusEl = $('sim-status');
    if (hasMissing) {
      statusEl.textContent = '缺少材料，无法下单';
      statusEl.className = 'text-red';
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

    $('btn-submit-craft').disabled = hasMissing || !sim.simId || !eligibleCpus.length;
  }

  async function submitCraft() {
    const sim = state.craftModal.sim;
    if (!sim || !sim.simId) return;
    const rawCpu = $('sim-cpu-select').value;
    const cpuIndex = rawCpu === '' ? null : Number(rawCpu);
    $('btn-submit-craft').disabled = true;
    try {
      await api(`/api/bridges/${encodeURIComponent(state.selectedBridgeId)}/craft/submit`, {
        method: 'POST',
        body: { simId: sim.simId, cpuIndex },
      });
      toast(`已提交合成任务：${sim.displayName} × ${fmtNum(sim.requestedAmount)}`, 'success');
      closeCraftModal();
      switchTab('cpus');
      await loadOverview();
    } catch (e) {
      toast(e.message, 'error');
      $('btn-submit-craft').disabled = false;
    }
  }

  function switchTab(tab) {
    state.tab = tab;
    document.querySelectorAll('.nav-tab').forEach((b) => {
      b.classList.toggle('active', b.dataset.tab === tab);
    });
    document.querySelectorAll('.tab-panel').forEach((p) => {
      p.classList.toggle('hidden', p.id !== `tab-${tab}`);
    });
  }

  function bindEvents() {
    // Auth mode tabs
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
      state.storage.page = 1;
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

    document.querySelectorAll('.nav-tab').forEach((btn) => {
      btn.addEventListener('click', () => switchTab(btn.dataset.tab));
    });

    $('storage-search').addEventListener('input', (ev) => {
      clearTimeout(state.searchDebounce);
      state.searchDebounce = setTimeout(() => {
        state.storage.q = ev.target.value;
        state.storage.page = 1;
        loadStorage();
      }, 180);
    });

    $('kind-group').querySelectorAll('.pill').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.storage.kind = btn.dataset.kind;
        state.storage.page = 1;
        $('kind-group').querySelectorAll('.pill').forEach((b) => b.classList.toggle('active', b === btn));
        loadStorage();
      });
    });

    $('filter-group').querySelectorAll('.pill').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.storage.filter = btn.dataset.filter;
        state.storage.page = 1;
        $('filter-group').querySelectorAll('.pill').forEach((b) => b.classList.toggle('active', b === btn));
        loadStorage();
      });
    });

    $('storage-sort').addEventListener('change', (ev) => {
      const [sort, order] = ev.target.value.split(':');
      state.storage.sort = sort;
      state.storage.order = order;
      state.storage.page = 1;
      loadStorage();
    });

    $('btn-prev-page').addEventListener('click', () => {
      if (state.storage.page > 1) {
        state.storage.page--;
        loadStorage();
      }
    });

    $('btn-next-page').addEventListener('click', () => {
      state.storage.page++;
      loadStorage();
    });

    // Craft Modal events
    $('btn-close-craft').addEventListener('click', closeCraftModal);
    $('btn-cancel-craft').addEventListener('click', closeCraftModal);
    $('craft-modal').addEventListener('click', (ev) => {
      if (ev.target === $('craft-modal')) closeCraftModal();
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
})();
