import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { labelExtName, labelExtState, labelNetStatus, labelRole, labelTier, t } from '../../core/i18n';
import { NetworkDirectoryItem } from '../../core/protocol';
import { Icon } from '../../shell/icons';

type AdminTab =
  | 'status'
  | 'refresh'
  | 'service'
  | 'diagnostics'
  | 'profiler'
  | 'qq'
  | 'console'
  | 'networks'
  | 'resources';

interface ExtDiag {
  id: string;
  name: string;
  version: string;
  minCoreApi: number;
  state: string;
  reason: string;
  runtimeOverride: boolean;
  requires: string[];
  recentFailures: number;
  autoRetries: number;
  quota: Record<string, unknown>;
  recentErrors: string[];
  registeredBlocks?: string[];
}

interface StageRow {
  stage: string;
  lastMs: number;
  avgMs: number;
  maxMs: number;
  msptSharePct: number;
  totalCount: number;
}

interface DiagPayload {
  tps: number;
  mspt: number;
  queueDepth: number;
  tasksThisTick: number;
  activeNetworks: number;
  snapshotCacheEntries: number;
  uptimeSeconds: number;
  configSummary: Record<string, unknown>;
  tickStages: StageRow[];
  snapshotStages: StageRow[];
  networkHealth: NetworkDirectoryItem[];
}

interface ProfilerReport {
  id: string;
  startedAt: number;
  finishedAt: number;
  durationSec: number;
  intervalMs: number;
  totalSamples: number;
  targetThread: string;
  avgTps: number;
  avgMspt: number;
  categories?: Record<string, number>;
  hotspots?: Array<{ method: string; category: string; totalPct: number; selfPct: number; samples: number }>;
  suggestions?: string[];
}

interface ProfilerStatus {
  builtinReady: boolean;
  opisDetected: boolean;
  running: boolean;
  activeRun?: { id: string; durationSec: number; elapsedSec: number; remainingSec: number; samples: number; targetThread: string };
  history: ProfilerReport[];
  latest?: ProfilerReport;
  jvm?: { heapUsedMb: number; heapMaxMb: number; threadCount: number; availableProcessors: number };
}

interface ConsolePreset {
  id: string;
  label: string;
  command: string;
  note: string;
  dangerous: boolean;
}

interface ConsoleAudit {
  ts: number;
  operator: string;
  command: string;
  dangerous: boolean;
  ok: boolean;
  durationMs: number;
  outputPreview: string;
}

interface PlayerInfo {
  name: string;
  uuid: string;
  online: boolean;
  dim: number;
  ping: number;
}

const ADMIN_TABS: Array<{ id: AdminTab; icon: string; i18nKey: string }> = [
  { id: 'status', icon: 'admin', i18nKey: 'admin.tab.status' },
  { id: 'refresh', icon: 'refresh', i18nKey: 'admin.tab.refresh' },
  { id: 'service', icon: 'settings', i18nKey: 'admin.tab.service' },
  { id: 'diagnostics', icon: 'activity', i18nKey: 'admin.tab.diagnostics' },
  { id: 'profiler', icon: 'dashboard', i18nKey: 'admin.tab.profiler' },
  { id: 'qq', icon: 'chat', i18nKey: 'admin.tab.qq' },
  { id: 'console', icon: 'terminal', i18nKey: 'admin.tab.console' },
  { id: 'networks', icon: 'users', i18nKey: 'admin.tab.networks' },
  { id: 'resources', icon: 'globe', i18nKey: 'admin.tab.resources' }
];

function msBadgeClass(ms: number): string {
  if (ms >= 8.0) return 'gd-pill pill-err';
  if (ms >= 2.5) return 'gd-pill pill-warn';
  return 'gd-pill pill-ok';
}

function shareBadgeClass(pct: number): string {
  if (pct >= 15.0) return 'gd-pill pill-err';
  if (pct >= 5.0) return 'gd-pill pill-warn';
  return 'gd-pill pill-ok';
}

function fmtTime(ts: number): string {
  if (!ts) return '—';
  const d = new Date(ts);
  return d.toTimeString().slice(0, 8);
}

export default function AdminConsolePanel({ lang, routeHint, onNavigate }: PanelProps) {
  const isEn = lang === 'en';
  const [tab, setTab] = useState<AdminTab>(() => (routeHint?.adminTab as AdminTab) || 'diagnostics');
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState('');

  // Tab states
  const [statusData, setStatusData] = useState<Record<string, unknown> | null>(null);
  const [diag, setDiag] = useState<DiagPayload | null>(null);
  const [refreshResults, setRefreshResults] = useState<Array<{ ext: string; ok: boolean; elapsedMs: number; data: unknown }>>([]);
  const [serviceData, setServiceData] = useState<Record<string, unknown> | null>(null);
  const [profiler, setProfiler] = useState<ProfilerStatus | null>(null);
  const [selectedReport, setSelectedReport] = useState<ProfilerReport | null>(null);
  const [profDur, setProfDur] = useState(15);
  const [profInterval, setProfInterval] = useState(20);
  const [cmpBase, setCmpBase] = useState('');
  const [cmpTarget, setCmpTarget] = useState('');
  const [cmpResult, setCmpResult] = useState<Record<string, unknown> | null>(null);

  const [qqData, setQqData] = useState<Record<string, unknown> | null>(null);

  // Console state
  const [cmdInput, setCmdInput] = useState('');
  const [cmdOutput, setCmdOutput] = useState<string[]>([]);
  const [confirmCmd, setConfirmCmd] = useState<string | null>(null);
  const [presets, setPresets] = useState<ConsolePreset[]>([]);
  const [audit, setAudit] = useState<ConsoleAudit[]>([]);
  const [players, setPlayers] = useState<PlayerInfo[]>([]);
  const [playerFilter, setPlayerFilter] = useState<'all' | 'online' | 'offline'>('all');
  const [newPresetLabel, setNewPresetLabel] = useState('');
  const [newPresetCmd, setNewPresetCmd] = useState('');

  // Networks & Resources state
  const [networks, setNetworks] = useState<NetworkDirectoryItem[]>([]);
  const [editNetId, setEditNetId] = useState<string | null>(null);
  const [editAlias, setEditAlias] = useState('');
  const [editOwner, setEditOwner] = useState('');
  const [editGuests, setEditGuests] = useState('');
  const [resStats, setResStats] = useState<Record<string, unknown> | null>(null);

  // Token issue inside Service tab
  const [tkRole, setTkRole] = useState<'OWNER' | 'GUEST'>('GUEST');
  const [tkGuest, setTkGuest] = useState('');
  const [tkLabel, setTkLabel] = useState('');
  const [issuedTk, setIssuedTk] = useState('');

  useEffect(() => {
    if (routeHint?.adminTab && ADMIN_TABS.some((x) => x.id === routeHint.adminTab)) {
      setTab(routeHint.adminTab as AdminTab);
    }
  }, [routeHint?.adminTab]);

  async function loadTab(activeTab: AdminTab) {
    setBusy(true);
    setNotice('');
    try {
      if (activeTab === 'status') {
        const res = await socket.request('platform.status');
        setStatusData((res.payload as Record<string, unknown>) || null);
      } else if (activeTab === 'diagnostics') {
        const res = await socket.request('platform.diagnostics');
        setDiag((res.payload as DiagPayload) || null);
      } else if (activeTab === 'service') {
        const res = await socket.request('platform.service.config.get');
        setServiceData((res.payload as Record<string, unknown>) || null);
      } else if (activeTab === 'profiler') {
        const res = await socket.request('platform.profiler.status');
        const st = (res.payload as ProfilerStatus) || null;
        setProfiler(st);
        if (st?.latest && !selectedReport) setSelectedReport(st.latest);
      } else if (activeTab === 'qq') {
        const res = await socket.request('platform.qq.status');
        setQqData((res.payload as Record<string, unknown>) || null);
      } else if (activeTab === 'console') {
        const [pRes, plRes] = await Promise.all([
          socket.request('platform.console.presets.list'),
          socket.request('platform.console.players', { payload: { filter: playerFilter } })
        ]);
        const pp = (pRes.payload || {}) as { presets?: ConsolePreset[]; audit?: ConsoleAudit[] };
        setPresets(pp.presets || []);
        setAudit(pp.audit || []);
        setPlayers(((plRes.payload || {}) as { players?: PlayerInfo[] }).players || []);
      } else if (activeTab === 'networks') {
        const res = await socket.request('platform.diagnostics');
        const dp = (res.payload || {}) as { networkHealth?: NetworkDirectoryItem[] };
        setNetworks(dp.networkHealth || []);
      } else if (activeTab === 'resources') {
        const res = await socket.request('platform.resources.stats');
        setResStats((res.payload as Record<string, unknown>) || null);
      }
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  useEffect(() => {
    loadTab(tab);
    if (tab === 'diagnostics' || tab === 'profiler') {
      const iv = window.setInterval(() => loadTab(tab), tab === 'profiler' ? 2000 : 3000);
      return () => window.clearInterval(iv);
    }
  }, [tab]);

  useEffect(() => {
    if (tab !== 'console') return;
    socket.request('platform.console.players', { payload: { filter: playerFilter } })
      .then((r) => setPlayers(((r.payload || {}) as { players?: PlayerInfo[] }).players || []))
      .catch(() => {});
  }, [playerFilter]);

  async function extAction(type: string, payload: Record<string, unknown> = {}) {
    setBusy(true);
    try {
      const res = await socket.request(type, { payload });
      const p = (res.payload || {}) as { message?: string };
      if (p.message) setNotice(p.message);
      await loadTab('status');
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function triggerOpsRefresh(ext?: string) {
    setBusy(true);
    setNotice('');
    try {
      const res = await socket.request('platform.ops.refresh', { payload: ext ? { ext } : {} });
      const p = (res.payload || {}) as { refreshed?: Array<{ ext: string; ok: boolean; elapsedMs: number; data: unknown }> };
      setRefreshResults(p.refreshed || []);
      setNotice(isEn ? 'Forced snapshot refresh complete.' : '已完成服务端快照强制刷新。');
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function saveOpsSetting(patch: Record<string, unknown>) {
    setBusy(true);
    try {
      const res = await socket.request('platform.service.config.set', { payload: patch });
      const p = (res.payload || {}) as { message?: string };
      if (p.message) setNotice(p.message);
      await loadTab('service');
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function runConsoleCommand(raw: string, confirmed: boolean) {
    if (!raw.trim()) return;
    setBusy(true);
    setNotice('');
    try {
      const res = await socket.request('platform.console.exec', {
        payload: { command: raw.trim(), confirmed }
      });
      const p = (res.payload || {}) as {
        requiresConfirmation?: boolean;
        command?: string;
        lines?: string[];
        durationMs?: number;
        audit?: ConsoleAudit[];
      };
      if (p.requiresConfirmation) {
        setConfirmCmd(p.command || raw.trim());
        return;
      }
      setConfirmCmd(null);
      setCmdOutput([
        `> /${p.command || raw.trim()} (${p.durationMs ?? 0}ms)`,
        ...(p.lines && p.lines.length > 0 ? p.lines : ['(命令已执行，无文本输出)'])
      ]);
      if (p.audit) setAudit(p.audit);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function saveNewPreset() {
    if (!newPresetLabel.trim() || !newPresetCmd.trim()) return;
    const res = await socket.request('platform.console.presets.save', {
      payload: { label: newPresetLabel.trim(), command: newPresetCmd.trim(), note: '' }
    });
    const p = (res.payload || {}) as { presets?: ConsolePreset[] };
    if (p.presets) setPresets(p.presets);
    setNewPresetLabel('');
    setNewPresetCmd('');
  }

  async function deletePreset(id: string) {
    const res = await socket.request('platform.console.presets.delete', { payload: { id } });
    const p = (res.payload || {}) as { presets?: ConsolePreset[] };
    if (p.presets) setPresets(p.presets);
  }

  async function startProfiler() {
    setBusy(true);
    setNotice('');
    try {
      const res = await socket.request('platform.profiler.start', {
        payload: { durationSec: profDur, intervalMs: profInterval }
      });
      setProfiler((res.payload as ProfilerStatus) || null);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function stopProfiler() {
    setBusy(true);
    try {
      const res = await socket.request('platform.profiler.stop');
      const st = (res.payload as ProfilerStatus) || null;
      setProfiler(st);
      if (st?.latest) setSelectedReport(st.latest);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function viewReport(id: string) {
    const res = await socket.request('platform.profiler.report', { payload: { id } });
    const p = (res.payload || {}) as { report?: ProfilerReport };
    if (p.report) setSelectedReport(p.report);
  }

  async function runCompare() {
    if (!cmpBase || !cmpTarget) return;
    const res = await socket.request('platform.profiler.compare', {
      payload: { baseId: cmpBase, targetId: cmpTarget }
    });
    const p = (res.payload || {}) as { comparison?: Record<string, unknown> };
    setCmpResult(p.comparison || null);
  }

  async function saveNetworkEdit() {
    if (!editNetId) return;
    const guests = editGuests.split(',').map((s) => s.trim()).filter(Boolean);
    const res = await socket.request('platform.networks.update', {
      payload: { networkId: editNetId, alias: editAlias, owner: editOwner, allowedGuests: guests }
    });
    const p = (res.payload || {}) as { networks?: NetworkDirectoryItem[] };
    if (p.networks) setNetworks(p.networks);
    setEditNetId(null);
    setNotice(isEn ? 'Network ACL updated.' : '玩家网络别名与访客 ACL 已保存。');
  }

  async function clearResource(target: 'icons' | 'names') {
    setBusy(true);
    try {
      const res = await socket.request('platform.resources.clear', { payload: { target } });
      const p = (res.payload || {}) as { removed?: number; assets?: Record<string, unknown> };
      setNotice(`已清理 ${target === 'icons' ? '图标' : '本地化名称'} 缓存：${p.removed ?? 0} 条`);
      if (p.assets) setResStats((prev) => ({ ...(prev || {}), assets: p.assets }));
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  function stateBadge(state: string) {
    if (state === 'ENABLED' || state === 'healthy' || state === 'ok' || state === 'online') return 'badge b-ok';
    if (state === 'DEGRADED' || state === 'WAITING_DEP' || state === 'degraded' || state === 'unknown') return 'badge b-warn';
    if (state === 'TRIPPED' || state === 'FAULTED' || state === 'REJECTED' || state === 'failed' || state === 'error') return 'badge b-err';
    return 'badge';
  }

  const opsCfg = ((serviceData?.opsConfig || diag?.configSummary || {}) as Record<string, unknown>);
  const exts = ((statusData?.extensions || []) as ExtDiag[]);

  return (
    <div>
      {/* Header Banner matching Cyber-Industrial style */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span>{t(lang, 'admin.title')}</span>
            <span class="gd-live-dot" />
          </div>
          <div class="muted">{t(lang, 'admin.subtitle')}</div>
        </div>
        <button class="btn" disabled={busy} onClick={() => loadTab(tab)}>
          <Icon name="refresh" size={14} /> {isEn ? 'Refresh' : '刷新'}
        </button>
      </div>

      {/* 9-Tab Navigation Strip */}
      <div class="gd-tabbar">
        {ADMIN_TABS.map((tb) => (
          <button
            key={tb.id}
            class={`gd-tab ${tab === tb.id ? 'active' : ''}`}
            onClick={() => setTab(tb.id)}
          >
            <Icon name={tb.icon} size={14} />
            <span>{t(lang, tb.i18nKey)}</span>
          </button>
        ))}
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:10px 14px;display:flex;justify-content:space-between;align-items:center">
          <span style="color:var(--cyan)">{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>×</button>
        </div>
      )}

      {/* TAB 1: 状态 */}
      {tab === 'status' && (
        <div>
          {statusData && (
            <div class="gd-kpi-grid gd-kpi-6" style="margin-bottom:14px">
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">TPS</div>
                <div class="gd-kpi-big">{Number(statusData.tps ?? 20).toFixed(1)}</div>
              </div>
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">MSPT</div>
                <div class="gd-kpi-big">{Number(statusData.mspt ?? 0).toFixed(1)}</div>
              </div>
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">{isEn ? 'JVM Heap' : 'JVM 堆内存'}</div>
                <div class="gd-kpi-big" style="font-size:1.43rem">
                  {String(statusData.heapUsedMb)}/{String(statusData.heapMaxMb)}M
                </div>
              </div>
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">{isEn ? 'Sessions' : '在线会话'}</div>
                <div class="gd-kpi-big">{String(statusData.activeSessions ?? 0)}</div>
              </div>
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">{isEn ? 'Subscriptions' : '活跃订阅'}</div>
                <div class="gd-kpi-big">{String(statusData.totalSubscriptions ?? 0)}</div>
              </div>
              <div class="gd-kpi-card">
                <div class="gd-kpi-label">{isEn ? 'Tasks' : '调度任务'}</div>
                <div class="gd-kpi-big">{Number(statusData.sliceJobs ?? 0) + Number(statusData.asyncTasks ?? 0)}</div>
              </div>
            </div>
          )}

          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Extensions & Circuit Breakers' : '已发现扩展与熔断稳定性监控'}</h3>
              <button class="btn" disabled={busy} onClick={() => extAction('platform.ext.reload')}>
                {isEn ? 'Re-check WAITING_DEP' : '重检等待依赖扩展'}
              </button>
            </div>
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Extension' : '扩展'}</th>
                  <th>{isEn ? 'State' : '状态'}</th>
                  <th>{isEn ? 'Faults / Quota' : '故障 / 配额'}</th>
                  <th>{isEn ? 'Retained Blocks' : '保留方块'}</th>
                  <th>{isEn ? 'Actions' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {exts.map((e) => (
                  <tr key={e.id}>
                    <td>
                      <strong>{labelExtName(lang, e.id, e.name)}</strong> <code>{e.id}</code> v{e.version}
                      {e.runtimeOverride && <span class="badge b-warn" style="margin-left:6px">{isEn ? 'Runtime Override' : '运行时覆盖'}</span>}
                      {e.reason && <div class="muted">{e.reason}</div>}
                    </td>
                    <td><span class={stateBadge(e.state)}>{labelExtState(lang, e.state)}</span></td>
                    <td class="muted">
                      异常: {e.recentFailures} · 重试: {e.autoRetries} · 任务: {String(e.quota?.scheduledTasks ?? 0)} · 看门狗: {String(e.quota?.watchdogAlerts ?? 0)}
                      {e.recentErrors.length > 0 && (
                        <div style="color:var(--red);margin-top:3px">{e.recentErrors[e.recentErrors.length - 1]}</div>
                      )}
                    </td>
                    <td class="muted">{(e.registeredBlocks || []).join(', ') || '—'}</td>
                    <td>
                      <div class="row">
                        <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.enable', { id: e.id, persist: false })}>启用</button>
                        <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.disable', { id: e.id, persist: false })}>关闭</button>
                        <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.reset', { id: e.id })}>重置</button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* TAB 2: 运维刷新 */}
      {tab === 'refresh' && (
        <div class="card">
          <h3>{isEn ? 'Forced Snapshot Refresh' : '运维强制快照重采'}</h3>
          <p class="muted">
            {isEn
              ? 'Dispatches ops.refresh.v1 through ContractBus to active extensions without touching Core boundaries.'
              : '通过 ContractBus 向各活跃扩展派发 ops.refresh.v1 契约，强制重采 AE / RTS / 载具快照并更新性能探针。'}
          </p>
          <div class="row" style="margin-bottom:14px">
            <button class="btn primary" disabled={busy} onClick={() => triggerOpsRefresh()}>
              {isEn ? 'Force Refresh All Extensions' : '一键刷新全部扩展快照'}
            </button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('ae')}>仅刷新 AE</button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('gt')}>仅刷新 GT</button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('recipe')}>重建配方</button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('quest')}>刷新任务书</button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('rts')}>仅刷新 RTS</button>
            <button class="btn" disabled={busy} onClick={() => triggerOpsRefresh('vehicle')}>仅刷新载具</button>
          </div>
          {refreshResults.length > 0 && (
            <table>
              <thead>
                <tr>
                  <th>扩展</th>
                  <th>状态</th>
                  <th>耗时</th>
                  <th>返回摘要</th>
                </tr>
              </thead>
              <tbody>
                {refreshResults.map((r) => (
                  <tr key={r.ext}>
                    <td>
                      <strong>{labelExtName(lang, r.ext)}</strong>{' '}
                      <code class="muted">{r.ext}</code>
                    </td>
                    <td><span class={`badge ${r.ok ? 'b-ok' : 'b-err'}`}>{r.ok ? (isEn ? 'OK' : '成功') : (isEn ? 'FAIL' : '失败')}</span></td>
                    <td><span class={msBadgeClass(r.elapsedMs)}>{r.elapsedMs.toFixed(2)} ms</span></td>
                    <td><code>{JSON.stringify(r.data)}</code></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}

      {/* TAB 3: 服务 */}
      {tab === 'service' && (
        <div>
          <div class="card">
            <h3>{isEn ? 'Web Service & Runtime Ops Settings' : '服务参数与热更新配置'}</h3>
            <div class="row" style="margin-bottom:12px">
              <span class="badge b-info">监听: {String(opsCfg.bindHost || '127.0.0.1')}:{String(opsCfg.port || 8090)}</span>
              <span class="badge">Tick 预算: {String(opsCfg.maxTickBudgetMs ?? 2.0)}ms</span>
              <span class="badge">单扩展配额: {String(opsCfg.defaultExtTickQuotaMs ?? 1.0)}ms</span>
              <span class="badge">{isEn ? 'Max Tier' : '最高档位'}: {labelTier(lang, String(opsCfg.maxTier || 'L3'))}</span>
            </div>
            <div class="row" style="gap:16px">
              <label class="rts-check">
                <input
                  type="checkbox"
                  checked={Boolean(opsCfg.enablePerfLog)}
                  onChange={(e) => saveOpsSetting({ enablePerfLog: (e.target as HTMLInputElement).checked })}
                />
                <span>开启性能摘要落盘 (<code>logs/griddeck/perf-diagnostics.log</code>)</span>
              </label>
              <label class="rts-check">
                <input
                  type="checkbox"
                  checked={opsCfg.serverConsoleEnabled !== false}
                  onChange={(e) => saveOpsSetting({ serverConsoleEnabled: (e.target as HTMLInputElement).checked })}
                />
                <span>启用 OP 网页服务端后台命令</span>
              </label>
            </div>
          </div>

          <div class="card">
            <h3>{isEn ? 'Global Access Token Management' : '全局访问令牌签发与撤销（OP 视图）'}</h3>
            <div class="row" style="margin-bottom:10px">
              <select value={tkRole} onChange={(e) => setTkRole((e.target as HTMLSelectElement).value as 'OWNER' | 'GUEST')}>
                <option value="GUEST">{isEn ? 'Guest Read-Only Token' : '访客只读令牌'}</option>
                <option value="OWNER">{isEn ? 'Owner Full Token' : '主人完全令牌'}</option>
              </select>
              {tkRole === 'GUEST' && (
                <input type="text" placeholder="访客名" value={tkGuest} onInput={(e) => setTkGuest((e.target as HTMLInputElement).value)} />
              )}
              <input type="text" placeholder="备注标签" value={tkLabel} onInput={(e) => setTkLabel((e.target as HTMLInputElement).value)} />
              <button
                class="btn primary"
                onClick={async () => {
                  const res = await socket.request('platform.tokens.issue', {
                    payload: { role: tkRole, guestName: tkGuest, label: tkLabel, ttlHours: 0 }
                  });
                  const p = (res.payload || {}) as { issued?: { token?: string } };
                  if (p.issued?.token) setIssuedTk(p.issued.token);
                  await loadTab('service');
                }}
              >
                签发令牌
              </button>
            </div>
            {issuedTk && (
              <pre style="color:var(--green);margin-bottom:10px">新令牌（仅显示一次）: {issuedTk}</pre>
            )}
            <table>
              <thead>
                <tr><th>ID</th><th>角色</th><th>用户 / 归属</th><th>摘要</th><th>操作</th></tr>
              </thead>
              <tbody>
                {((serviceData?.tokens as Array<Record<string, unknown>>) || []).map((tk) => (
                  <tr key={String(tk.id)}>
                    <td><code>{String(tk.id)}</code></td>
                    <td><span class={`badge ${tk.role === 'GUEST' ? 'b-warn' : 'b-info'}`}>{labelRole(lang, String(tk.role))}</span></td>
                    <td>{String(tk.username)} <span class="muted">({String(tk.ownerName)})</span></td>
                    <td><code>{String(tk.preview)}</code></td>
                    <td>
                      <button
                        class="btn danger btn-xs"
                        onClick={async () => {
                          await socket.request('platform.tokens.revoke', { payload: { id: tk.id } });
                          await loadTab('service');
                        }}
                      >
                        撤销
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* TAB 4: 性能诊断 (Matching Screenshot 1!) */}
      {tab === 'diagnostics' && (
        <div>
          <div class="muted" style="margin-bottom:10px;font-size:0.92rem">
            ⓘ 只读诊断，不会额外扫描世界或 AE 网络。在「服务」页开启 <code>enablePerfLog</code> 可将摘要持续写入 <code>logs/griddeck/perf-diagnostics.log</code>。
          </div>

          <div class="gd-kpi-grid gd-kpi-6" style="margin-bottom:12px">
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">TPS</div>
              <div class="gd-kpi-big">{diag ? diag.tps.toFixed(1) : '20.0'}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">MSPT</div>
              <div class="gd-kpi-big">{diag ? diag.mspt.toFixed(1) : '0.0'}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Task Queue' : '任务队列'}</div>
              <div class="gd-kpi-big">{diag?.queueDepth ?? 0}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Tasks / Tick' : '本 tick 任务'}</div>
              <div class="gd-kpi-big">{diag?.tasksThisTick ?? 0}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Active Networks' : '活跃网络'}</div>
              <div class="gd-kpi-big">{diag?.activeNetworks ?? 0}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Cache Entries' : '快照缓存条目'}</div>
              <div class="gd-kpi-big">{diag?.snapshotCacheEntries ?? 0}</div>
            </div>
          </div>

          <div class="card" style="padding:12px 16px">
            <div class="gd-section-sub">相关配置</div>
            <code class="muted" style="font-size:0.92rem">
              {isEn
                ? `tickBudget=${String(opsCfg.maxTickBudgetMs ?? 2.0)}ms · extQuota=${String(opsCfg.defaultExtTickQuotaMs ?? 1.0)}ms · maxTier=${labelTier(lang, String(opsCfg.maxTier ?? 'L3'))} · maxNetworks=${String(opsCfg.maxNetworksDisplayed ?? 16)} · perfLog=${opsCfg.enablePerfLog ? 'on' : 'off'}`
                : `Tick 预算=${String(opsCfg.maxTickBudgetMs ?? 2.0)}ms · 单扩展配额=${String(opsCfg.defaultExtTickQuotaMs ?? 1.0)}ms · 最高档位=${labelTier(lang, String(opsCfg.maxTier ?? 'L3'))} · 最大网络数=${String(opsCfg.maxNetworksDisplayed ?? 16)} · 性能日志=${opsCfg.enablePerfLog ? '开启' : '关闭'}`}
            </code>
          </div>

          <div class="card">
            <h3>{isEn ? 'Tick Phase Timings' : 'Tick 阶段耗时'}</h3>
            <table>
              <thead>
                <tr>
                  <th>阶段</th>
                  <th>最近 ms</th>
                  <th>平均 ms</th>
                  <th>最大 ms</th>
                  <th>MSPT 占比</th>
                  <th>累计次数</th>
                </tr>
              </thead>
              <tbody>
                {(diag?.tickStages || []).map((row) => (
                  <tr key={row.stage}>
                    <td><code>{row.stage}</code></td>
                    <td><span class={msBadgeClass(row.lastMs)}>{row.lastMs.toFixed(2)} ms</span></td>
                    <td class="mono-sm">{row.avgMs.toFixed(2)}</td>
                    <td class="mono-sm">{row.maxMs.toFixed(2)}</td>
                    <td><span class={shareBadgeClass(row.msptSharePct)}>{row.msptSharePct.toFixed(1)}%</span></td>
                    <td class="mono-sm">{row.totalCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          <div class="card">
            <h3>{isEn ? 'Snapshot Collector Timings' : '快照采集耗时'}</h3>
            {(diag?.snapshotStages || []).length === 0 ? (
              <div class="muted">尚未产生扩展快照采集记录（打开 AE / RTS / 载具面板或点击「运维刷新」后自动记录）。</div>
            ) : (
              <table>
                <thead>
                  <tr>
                    <th>阶段</th>
                    <th>最近 ms</th>
                    <th>平均 ms</th>
                    <th>最大 ms</th>
                    <th>累计次数</th>
                  </tr>
                </thead>
                <tbody>
                  {(diag?.snapshotStages || []).map((row) => (
                    <tr key={row.stage}>
                      <td><code>{row.stage}</code></td>
                      <td><span class={msBadgeClass(row.lastMs)}>{row.lastMs.toFixed(2)} ms</span></td>
                      <td class="mono-sm">{row.avgMs.toFixed(2)}</td>
                      <td class="mono-sm">{row.maxMs.toFixed(2)}</td>
                      <td class="mono-sm">{row.totalCount}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>

          <div class="card">
            <h3>{isEn ? 'Network Health Diagnostics' : '网络健康诊断（保守语义）'}</h3>
            {(diag?.networkHealth || []).length === 0 ? (
              <div class="muted">当前未检测到已上报的活跃网络。</div>
            ) : (
              <table>
                <thead>
                  <tr>
                    <th>网络名称 / ID</th>
                    <th>来源扩展</th>
                    <th>健康状态</th>
                    <th>样本新鲜度</th>
                    <th>诊断证据</th>
                  </tr>
                </thead>
                <tbody>
                  {(diag?.networkHealth || []).map((nh) => (
                    <tr key={nh.networkId}>
                      <td>
                        <strong>{nh.name}</strong>
                        <div class="muted" style="font-size:0.85rem"><code>{nh.networkId}</code></div>
                      </td>
                      <td>{isEn ? <code>{nh.sourceExt}</code> : <span>{labelExtName(lang, nh.sourceExt)}</span>}</td>
                      <td><span class={stateBadge(nh.status)}>{labelNetStatus(lang, nh.status)}</span></td>
                      <td class="mono-sm">{Math.round((nh.sampleAgeMs || 0) / 1000)}{isEn ? 's' : ' 秒'} {nh.stale ? (isEn ? '(stale)' : '(过期)') : ''}</td>
                      <td><code style="font-size:0.85rem">{JSON.stringify(nh.evidence || {})}</code></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </div>
        </div>
      )}

      {/* TAB 5: 内置 JVM 热点性能分析 */}
      {tab === 'profiler' && (
        <div>
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Server Thread Hotspot Profiler' : '内置 JVM 主线程热点采样器'}</h3>
              <div class="row">
                <span class="badge b-ok">内置 JVM 采样器 · 就绪</span>
                <span class={`badge ${profiler?.opisDetected ? 'b-info' : ''}`}>GTNH Opis {profiler?.opisDetected ? '已检测' : '未加载'}</span>
              </div>
            </div>
            <div class="row">
              <label class="muted">{isEn ? 'Duration' : '采样时长'}</label>
              <select value={profDur} onChange={(e) => setProfDur(parseInt((e.target as HTMLSelectElement).value, 10))}>
                <option value={10}>{isEn ? '10s' : '10 秒'}</option>
                <option value={15}>{isEn ? '15s' : '15 秒'}</option>
                <option value={30}>{isEn ? '30s' : '30 秒'}</option>
                <option value={60}>{isEn ? '60s' : '60 秒'}</option>
              </select>
              <label class="muted">{isEn ? 'Interval' : '采样间隔'}</label>
              <select value={profInterval} onChange={(e) => setProfInterval(parseInt((e.target as HTMLSelectElement).value, 10))}>
                <option value={10}>{isEn ? '10ms' : '10 毫秒'}</option>
                <option value={20}>{isEn ? '20ms' : '20 毫秒'}</option>
                <option value={50}>{isEn ? '50ms' : '50 毫秒'}</option>
              </select>
              {!profiler?.running ? (
                <button class="btn primary" disabled={busy} onClick={startProfiler}>开始采样</button>
              ) : (
                <button class="btn danger" disabled={busy} onClick={stopProfiler}>
                  停止采样 ({profiler.activeRun?.elapsedSec ?? 0}s / {profiler.activeRun?.durationSec ?? profDur}s · {profiler.activeRun?.samples ?? 0} 帧)
                </button>
              )}
            </div>
          </div>

          {selectedReport && (
            <div class="card">
              <div class="row" style="justify-content:space-between;margin-bottom:10px">
                <h3 style="margin:0">
                  采样报告 <code>{selectedReport.id}</code> · {selectedReport.totalSamples} 帧 · 平均 TPS {selectedReport.avgTps} / MSPT {selectedReport.avgMspt}ms
                </h3>
                <div class="row" style="gap:8px">
                  <span class="muted">线程: {selectedReport.targetThread}</span>
                  <button
                    class="btn btn-xs primary"
                    onClick={() => {
                      const topHotspots = (selectedReport.hotspots || [])
                        .slice(0, 5)
                        .map((h) => `${h.method} (${h.totalPct}%)`)
                        .join('; ');
                      const catSummary = Object.entries(selectedReport.categories || {})
                        .map(([k, v]) => `${k}:${v}%`)
                        .join(', ');
                      const prompt = isEn
                        ? `Analyze this GTNH 2.9.0 JVM hotspot report (TPS ${selectedReport.avgTps}, MSPT ${selectedReport.avgMspt}ms, categories: ${catSummary}, top hotspots: ${topHotspots || 'none'}) and suggest concrete lag-reduction steps.`
                        : `请结合本次 GTNH 2.9.0 主线程热点采样报告进行瓶颈解读并给出优化建议：平均 TPS ${selectedReport.avgTps}，MSPT ${selectedReport.avgMspt}ms；分类占比：${catSummary || '无'}；Top 热点：${topHotspots || '无'}。`;
                      try {
                        sessionStorage.setItem('griddeck_ai_prompt', prompt);
                      } catch {
                        // ignore
                      }
                      onNavigate?.('ai');
                    }}
                  >
                    🤖 {isEn ? 'AI Bottleneck Analysis' : 'AI 瓶颈解读'}
                  </button>
                </div>
              </div>

              {selectedReport.suggestions && selectedReport.suggestions.length > 0 && (
                <div class="rts-note-box" style="margin-bottom:12px">
                  <div style="font-weight:600;color:var(--cyan);margin-bottom:4px">智能诊断建议</div>
                  {selectedReport.suggestions.map((s, idx) => (
                    <div key={idx} style="font-size:0.95rem;margin:2px 0">• {s}</div>
                  ))}
                </div>
              )}

              {selectedReport.categories && (
                <div style="margin-bottom:14px">
                  <div class="gd-section-sub">影响分类占比</div>
                  <div style="display:flex;flex-direction:column;gap:6px">
                    {Object.entries(selectedReport.categories).map(([cat, pct]) => (
                      <div key={cat} class="row" style="gap:10px">
                        <span style="width:150px;font-size:0.92rem">{cat}</span>
                        <div class="ae-progress-track" style="flex:1">
                          <div class="ae-progress-fill" style={`width:${Math.min(100, pct)}%`} />
                        </div>
                        <span class="mono-sm" style="width:52px;text-align:right">{pct.toFixed(1)}%</span>
                      </div>
                    ))}
                  </div>
                </div>
              )}

              <div class="gd-section-sub">Top 热点方法</div>
              <table>
                <thead>
                  <tr><th>方法栈帧</th><th>分类</th><th>总占比</th><th>自身占比</th><th>命中次数</th></tr>
                </thead>
                <tbody>
                  {(selectedReport.hotspots || []).slice(0, 25).map((h) => (
                    <tr key={h.method}>
                      <td><code style="font-size:0.88rem">{h.method}</code></td>
                      <td><span class="badge">{h.category}</span></td>
                      <td><span class={shareBadgeClass(h.totalPct)}>{h.totalPct.toFixed(1)}%</span></td>
                      <td class="mono-sm">{h.selfPct.toFixed(1)}%</td>
                      <td class="mono-sm">{h.samples}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          {(profiler?.history || []).length > 0 && (
            <div class="card">
              <h3>历史采样记录与双次对比</h3>
              <div class="row" style="margin-bottom:10px">
                <select value={cmpBase} onChange={(e) => setCmpBase((e.target as HTMLSelectElement).value)}>
                  <option value="">选择基线报告…</option>
                  {profiler!.history.map((h) => (
                    <option key={h.id} value={h.id}>{h.id} ({fmtTime(h.startedAt)} · MSPT {h.avgMspt}ms)</option>
                  ))}
                </select>
                <span class="muted">对比</span>
                <select value={cmpTarget} onChange={(e) => setCmpTarget((e.target as HTMLSelectElement).value)}>
                  <option value="">选择目标报告…</option>
                  {profiler!.history.map((h) => (
                    <option key={h.id} value={h.id}>{h.id} ({fmtTime(h.startedAt)} · MSPT {h.avgMspt}ms)</option>
                  ))}
                </select>
                <button class="btn primary" disabled={!cmpBase || !cmpTarget} onClick={runCompare}>对比两次采样</button>
              </div>
              <div class="row" style="gap:6px;margin-bottom:10px">
                {profiler!.history.map((h) => (
                  <button key={h.id} class={`btn btn-xs ${selectedReport?.id === h.id ? 'active' : ''}`} onClick={() => viewReport(h.id)}>
                    {h.id} · {h.totalSamples}帧 · {h.avgMspt}ms
                  </button>
                ))}
              </div>
              {cmpResult && (
                <table>
                  <thead>
                    <tr><th>方法</th><th>分类</th><th>基线 %</th><th>目标 %</th><th>变化</th></tr>
                  </thead>
                  <tbody>
                    {((cmpResult.diffs as Array<{ method: string; category: string; basePct: number; targetPct: number; deltaPct: number }>) || []).map((d) => (
                      <tr key={d.method}>
                        <td><code style="font-size:0.88rem">{d.method}</code></td>
                        <td>{d.category}</td>
                        <td class="mono-sm">{d.basePct}%</td>
                        <td class="mono-sm">{d.targetPct}%</td>
                        <td>
                          <span class={`gd-pill ${d.deltaPct > 1 ? 'pill-err' : d.deltaPct < -1 ? 'pill-ok' : 'pill-warn'}`}>
                            {d.deltaPct >= 0 ? `+${d.deltaPct}%` : `${d.deltaPct}%`}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </div>
          )}
        </div>
      )}

      {/* TAB 6: QQ 群机器人 (Reserved SPI Slot) */}
      {tab === 'qq' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <h3 style="margin:0">QQ 群机器人（SPI 扩展位已预留）</h3>
            <span class="badge b-info">
              {(() => {
                const st = String(qqData?.state || 'RESERVED');
                if (isEn) return st;
                return st.toUpperCase() === 'RESERVED' ? '已预留' : labelNetStatus(lang, st);
              })()}
            </span>
          </div>
          <p>{String(qqData?.message || 'QQ 群机器人扩展位已就绪。')}</p>
          <div class="row">
            <span class="badge b-ok">AES-256-GCM 密钥库: 就绪</span>
            <span class="badge">预留协议: QQ 开放平台官方 WS 网关</span>
            <span class="badge">预留协议: OneBot v11 (NapCat / Lagrange)</span>
          </div>
        </div>
      )}

      {/* TAB 7: 服务端后台 */}
      {tab === 'console' && (
        <div>
          <div class="card">
            <h3>{isEn ? 'OP Server Command Console' : '服务端后台命令执行器（OP 专享）'}</h3>
            <div class="row" style="margin-bottom:10px">
              <input
                type="text"
                style="flex:1;min-width:260px"
                placeholder="输入服务端命令，例如 forge tps 或 list（无需前导斜杠）"
                value={cmdInput}
                onInput={(e) => setCmdInput((e.target as HTMLInputElement).value)}
                onKeyDown={(e) => { if (e.key === 'Enter') runConsoleCommand(cmdInput, false); }}
              />
              <button class="btn primary" disabled={busy || !cmdInput.trim()} onClick={() => runConsoleCommand(cmdInput, false)}>
                执行命令
              </button>
            </div>
            {cmdOutput.length > 0 && (
              <pre style="max-height:200px;overflow:auto;color:#bbf7d0">{cmdOutput.join('\n')}</pre>
            )}
          </div>

          <div class="gd-settings-grid">
            <div class="card">
              <h3>共享常用命令模板</h3>
              <div style="display:flex;flex-direction:column;gap:6px;margin-bottom:10px">
                {presets.map((p) => (
                  <div key={p.id} class="gd-list-row">
                    <div onClick={() => setCmdInput(p.command)} style="cursor:pointer;flex:1">
                      <strong>{p.label}</strong>{' '}
                      {p.dangerous && <span class="badge b-err">高危</span>}
                      <div class="muted"><code>/{p.command}</code></div>
                    </div>
                    <div class="row">
                      <button class="btn btn-xs" onClick={() => runConsoleCommand(p.command, false)}>执行</button>
                      <button class="btn btn-xs danger" onClick={() => deletePreset(p.id)}>删</button>
                    </div>
                  </div>
                ))}
              </div>
              <div class="row">
                <input type="text" placeholder="模板名称" value={newPresetLabel} onInput={(e) => setNewPresetLabel((e.target as HTMLInputElement).value)} />
                <input type="text" placeholder="命令内容" value={newPresetCmd} onInput={(e) => setNewPresetCmd((e.target as HTMLInputElement).value)} />
                <button class="btn" onClick={saveNewPreset}>保存模板</button>
              </div>
            </div>

            <div class="card">
              <div class="row" style="justify-content:space-between;margin-bottom:8px">
                <h3 style="margin:0">玩家快捷插入（名 / UUID）</h3>
                <div class="row">
                  {(['all', 'online', 'offline'] as const).map((f) => (
                    <button key={f} class={`btn btn-xs ${playerFilter === f ? 'active' : ''}`} onClick={() => setPlayerFilter(f)}>
                      {f === 'all' ? '全部' : f === 'online' ? '在线' : '离线'}
                    </button>
                  ))}
                </div>
              </div>
              {players.length === 0 ? (
                <div class="muted">当前筛选下无玩家记录。</div>
              ) : (
                <div style="display:flex;flex-direction:column;gap:5px;max-height:240px;overflow:auto">
                  {players.map((pl) => (
                    <div key={pl.name} class="gd-list-row">
                      <div>
                        <span class={`badge ${pl.online ? 'b-ok' : ''}`} style="margin-right:6px">{pl.online ? '在线' : '离线'}</span>
                        <strong>{pl.name}</strong>
                      </div>
                      <div class="row">
                        <button class="btn btn-xs" onClick={() => setCmdInput((v) => `${v}${v ? ' ' : ''}${pl.name}`)}>+ 玩家名</button>
                        {pl.uuid && (
                          <button class="btn btn-xs" onClick={() => setCmdInput((v) => `${v}${v ? ' ' : ''}${pl.uuid}`)}>+ UUID</button>
                        )}
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          </div>

          <div class="card">
            <h3>有界执行审计日志（最近 {audit.length} 条）</h3>
            <table>
              <thead>
                <tr><th>时间</th><th>操作者</th><th>命令</th><th>耗时</th><th>输出摘要</th></tr>
              </thead>
              <tbody>
                {audit.slice(0, 30).map((a, i) => (
                  <tr key={`${a.ts}-${i}`}>
                    <td class="mono-sm">{fmtTime(a.ts)}</td>
                    <td>{a.operator}</td>
                    <td><code>/{a.command}</code> {a.dangerous && <span class="badge b-err">高危</span>}</td>
                    <td class="mono-sm">{a.durationMs}ms</td>
                    <td class="muted">{a.outputPreview}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>

          {confirmCmd && (
            <div class="ae-modal-backdrop">
              <div class="ae-modal" style="max-width:480px;border-color:var(--red)">
                <h3 style="color:var(--red);margin-top:0">高危命令二次确认</h3>
                <p>你即将以服务端 OP 身份执行高危命令：</p>
                <pre style="color:var(--amber)">/{confirmCmd}</pre>
                <div class="row" style="justify-content:flex-end;margin-top:14px">
                  <button class="btn" onClick={() => setConfirmCmd(null)}>取消</button>
                  <button class="btn danger" onClick={() => runConsoleCommand(confirmCmd, true)}>确认执行</button>
                </div>
              </div>
            </div>
          )}
        </div>
      )}

      {/* TAB 8: 玩家网络 */}
      {tab === 'networks' && (
        <div class="card">
          <h3>玩家网络与访客 ACL 管理</h3>
          {networks.length === 0 ? (
            <div class="muted">暂无已注册网络（放置 AE 中枢方块或访问一次 AE 面板后自动注册）。</div>
          ) : (
            <table>
              <thead>
                <tr><th>名称 / ID</th><th>归属玩家</th><th>状态</th><th>访客白名单</th><th>操作</th></tr>
              </thead>
              <tbody>
                {networks.map((n) => (
                  <tr key={n.networkId}>
                    <td>
                      <strong>{n.name}</strong>
                      <div class="muted" style="font-size:0.85rem"><code>{n.networkId}</code> ({isEn ? n.sourceExt : labelExtName(lang, n.sourceExt)})</div>
                    </td>
                    <td>{n.owner || <span class="muted">公共/未指定</span>}</td>
                    <td><span class={stateBadge(n.status)}>{labelNetStatus(lang, n.status)}</span></td>
                    <td>{(n.allowedGuests || []).join(', ') || '—'}</td>
                    <td>
                      <button
                        class="btn btn-xs"
                        onClick={() => {
                          setEditNetId(n.networkId);
                          setEditAlias(n.name);
                          setEditOwner(n.owner || '');
                          setEditGuests((n.allowedGuests || []).join(', '));
                        }}
                      >
                        编辑 ACL
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {editNetId && (
            <div class="card" style="margin-top:12px;border-color:var(--cyan)">
              <h4>编辑网络 <code>{editNetId}</code></h4>
              <div class="row">
                <input type="text" placeholder="显示别名" value={editAlias} onInput={(e) => setEditAlias((e.target as HTMLInputElement).value)} />
                <input type="text" placeholder="主人玩家名" value={editOwner} onInput={(e) => setEditOwner((e.target as HTMLInputElement).value)} />
                <input type="text" style="min-width:220px" placeholder="允许访客（逗号分隔，* 表示全部）" value={editGuests} onInput={(e) => setEditGuests((e.target as HTMLInputElement).value)} />
                <button class="btn primary" onClick={saveNetworkEdit}>保存</button>
                <button class="btn" onClick={() => setEditNetId(null)}>取消</button>
              </div>
            </div>
          )}
        </div>
      )}

      {/* TAB 9: 资源 */}
      {tab === 'resources' && (
        <div class="card">
          <h3>资源与缓存中心（图标 / 名称 / 配方 / 地图）</h3>
          {resStats && (
            <div>
              {(() => {
                const a = (resStats.assets || {}) as Record<string, unknown>;
                return (
                  <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
                    <div class="gd-kpi-card">
                      <div class="gd-kpi-label">内存图标缓存</div>
                      <div class="gd-kpi-big">{String(a.memoryIcons ?? 0)}</div>
                    </div>
                    <div class="gd-kpi-card">
                      <div class="gd-kpi-label">磁盘图标 PNG</div>
                      <div class="gd-kpi-big">{String(a.diskIcons ?? 0)}</div>
                    </div>
                    <div class="gd-kpi-card">
                      <div class="gd-kpi-label">图标磁盘占用</div>
                      <div class="gd-kpi-big" style="font-size:1.57rem">{(Number(a.diskBytes ?? 0) / 1024).toFixed(1)} KB</div>
                    </div>
                    <div class="gd-kpi-card">
                      <div class="gd-kpi-label">本地化名称条目</div>
                      <div class="gd-kpi-big">{String(a.localizedNames ?? 0)}</div>
                    </div>
                  </div>
                );
              })()}
              <div class="row" style="margin-bottom:12px">
                <button class="btn danger" disabled={busy} onClick={() => clearResource('icons')}>清空图标缓存</button>
                <button class="btn danger" disabled={busy} onClick={() => clearResource('names')}>清空本地化名称缓存</button>
                <span class="badge b-info">加密密钥保险库条目: {String(resStats.secretsCount ?? 0)}</span>
              </div>
              <div class="muted">
                • 配方库缓存：Wave 3 落地（IndexedDB 分块同步 + GT5U/NEI 服务端落盘）<br />
                • 世界地图切片缓存：Wave 2 落地（AE 透视层 + 3D RTS 沙盘联动）
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
