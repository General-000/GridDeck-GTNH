import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatBytes, formatDateTime, formatTime } from '../../core/format';
import { labelExtName, labelExtState, labelNetStatus, labelRole, labelTier, t, tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { NetworkDirectoryItem } from '../../core/protocol';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';
import { DhOpsTab } from '../addons/DhOpsTab';

type AdminTab =
  | 'status'
  | 'refresh'
  | 'service'
  | 'diagnostics'
  | 'profiler'
  | 'qq'
  | 'console'
  | 'networks'
  | 'resources'
  | 'dh';

interface ExtDiag {
  id: string;
  name: string;
  version: string;
  minCoreApi: number;
  state: string;
  reason: string;
  sourceJar?: string;
  runtimeOverride: boolean;
  requires: string[];
  requiredMods?: string[];
  missingMods?: string[];
  recentFailures: number;
  autoRetries: number;
  quota: Record<string, unknown>;
  recentErrors: string[];
  registeredBlocks?: string[];
}

interface DiscoveryFailureRow {
  providerClass: string;
  sourceLocation: string;
  errorType: string;
  message: string;
  recordedAt: number;
}

interface StageRow {
  stage: string;
  lastMs: number;
  avgMs: number;
  maxMs: number;
  msptSharePct: number;
  totalCount: number;
}

type ScanCadence = '1s' | '5s' | 'paused';

interface ExtMsptRow {
  extId: string;
  extName: string;
  lastMs: number;
  avgMs: number;
  maxMs: number;
  quotaMs: number;
  executions: number;
  overBudgetCount: number;
  state: string;
}

interface BridgeHealthRow {
  extId: string;
  bridge: string;
  status: 'ACTIVE' | 'FALLBACK' | 'FAILED' | 'SKIPPED' | string;
  detectedVersion: string;
  detail: string;
  updatedAt: number;
}

interface AuditEntry {
  ts: number;
  category: string;
  actor: string;
  ip?: string;
  action: string;
  target: string;
  details: string;
  ok: boolean;
}

interface AuditRecentPayload {
  entries: AuditEntry[];
  filePath: string;
  totalBytes: number;
}

interface DiagPayload {
  tps: number;
  mspt: number;
  queueDepth: number;
  tasksThisTick: number;
  activeNetworks: number;
  snapshotCacheEntries: number;
  uptimeSeconds: number;
  config?: Record<string, unknown>;
  configSummary?: Record<string, unknown>;
  opsConfig?: Record<string, unknown>;
  tickStages: StageRow[];
  snapshotStages: StageRow[];
  networkHealth: NetworkDirectoryItem[];
  extMsptBill?: ExtMsptRow[];
  bridgeHealth?: BridgeHealthRow[];
  discoveryFailures?: DiscoveryFailureRow[];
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

const AUDIT_CATEGORIES: Array<{ id: string; zh: string; en: string }> = [
  { id: 'all', zh: '全部', en: 'All' },
  { id: 'auth', zh: '登录鉴权', en: 'Auth' },
  { id: 'ae', zh: 'AE 物流', en: 'AE Logistics' },
  { id: 'quest', zh: '任务书', en: 'Questbook' },
  { id: 'ai', zh: 'AI 写操作', en: 'AI Writes' },
  { id: 'admin', zh: '运维管理', en: 'Admin Ops' },
  { id: 'console', zh: '控制台', en: 'Console' }
];

const SCAN_CADENCE_OPTIONS: Array<{ id: ScanCadence; zh: string; en: string }> = [
  { id: '1s', zh: '极速 1 秒', en: 'Fast 1s' },
  { id: '5s', zh: '标准 5 秒', en: 'Standard 5s' },
  { id: 'paused', zh: '节能暂停', en: 'Paused' }
];

function isUnknownActionError(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err || '');
  return (
    msg.includes('[NOT_FOUND]') ||
    msg.includes('Unknown platform admin action') ||
    msg.includes('Unknown message type')
  );
}

async function requestAdminAction(
  primary: string,
  fallback: string,
  extra: Record<string, unknown> = {}
): Promise<Record<string, unknown>> {
  try {
    return await socket.request(primary, extra);
  } catch (e) {
    if (isUnknownActionError(e)) {
      return await socket.request(fallback, extra);
    }
    throw e;
  }
}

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

function bridgeStatusInfo(isEn: boolean, status: string): { cls: string; label: string } {
  const s = String(status || '').toUpperCase();
  if (s === 'ACTIVE') return { cls: 'badge b-ok', label: isEn ? 'Active' : '正常' };
  if (s === 'FALLBACK') return { cls: 'badge b-warn', label: isEn ? 'Fallback' : '降级回退' };
  if (s === 'FAILED') return { cls: 'badge b-err', label: isEn ? 'Failed' : '失败' };
  if (s === 'SKIPPED') return { cls: 'badge', label: isEn ? 'Skipped' : '已跳过' };
  return { cls: 'badge', label: status || '—' };
}

function cadenceLabel(isEn: boolean, cadence: string): string {
  const found = SCAN_CADENCE_OPTIONS.find((c) => c.id === cadence);
  if (found) return isEn ? found.en : found.zh;
  return isEn ? 'Standard 5s' : '标准 5 秒';
}

function labelAuditCategory(isEn: boolean, category: string): string {
  const key = String(category || '').toLowerCase();
  const found = AUDIT_CATEGORIES.find((c) => c.id === key);
  if (found) return isEn ? found.en : found.zh;
  const extraZh: Record<string, string> = {
    gt: '格雷科技',
    rts: '指挥沙盘',
    vehicle: '载具编队',
    social: '聊天协同',
    alerts: '告警规则',
    planner: '计划器',
    recipe: '配方库',
    monitor: '监视器'
  };
  if (isEn) return category || 'other';
  return extraZh[key] || category || '其他';
}

function auditCategoryBadge(category: string): string {
  const key = String(category || '').toLowerCase();
  if (key === 'auth' || key === 'ae') return 'badge b-info';
  if (key === 'quest') return 'badge b-ok';
  if (key === 'ai' || key === 'console') return 'badge b-warn';
  return 'badge';
}

export default function AdminConsolePanel({ hello, lang, browsingMode, routeHint, onNavigate, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const hasDhOps = (hello?.capabilities || []).includes('ext.dh.ops');
  const visibleAdminTabs = hasDhOps
    ? [...ADMIN_TABS, { id: 'dh' as AdminTab, icon: 'dh', i18nKey: 'admin.tab.dh' }]
    : ADMIN_TABS;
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
  const [pendingConfirm, setPendingConfirm] = useState<{ command: string; confirmToken?: string } | null>(null);
  const [presets, setPresets] = useState<ConsolePreset[]>([]);
  const [audit, setAudit] = useState<ConsoleAudit[]>([]);
  const [players, setPlayers] = useState<PlayerInfo[]>([]);
  const [playerFilter, setPlayerFilter] = useState<'all' | 'online' | 'offline'>('all');
  const [newPresetLabel, setNewPresetLabel] = useState('');
  const [newPresetCmd, setNewPresetCmd] = useState('');

  // Persistent audit.jsonl viewer state
  const [auditCategory, setAuditCategory] = useState<string>('all');
  const [auditLimit, setAuditLimit] = useState<number>(100);
  const [persistentAudit, setPersistentAudit] = useState<AuditRecentPayload | null>(null);
  const [auditLoading, setAuditLoading] = useState(false);
  const [auditErr, setAuditErr] = useState('');

  // Diagnostics cadence & budget editor state (defaults aligned with CoreConfig: 1.0ms / 0.5ms)
  const [budgetInput, setBudgetInput] = useState('1.0');
  const [quotaInput, setQuotaInput] = useState('0.5');
  const [budgetDirty, setBudgetDirty] = useState(false);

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
    if (routeHint?.adminTab && visibleAdminTabs.some((x) => x.id === routeHint.adminTab)) {
      setTab(routeHint.adminTab as AdminTab);
    }
  }, [routeHint?.adminTab, hasDhOps]);

  async function loadPersistentAudit(category = auditCategory, limit = auditLimit) {
    setAuditLoading(true);
    setAuditErr('');
    try {
      const payload: Record<string, unknown> = { limit };
      if (category && category !== 'all') {
        payload.category = category;
      }
      const res = await socket.request('platform.audit.recent', { payload });
      const p = (res.payload || {}) as Partial<AuditRecentPayload>;
      setPersistentAudit({
        entries: Array.isArray(p.entries) ? p.entries : [],
        filePath: typeof p.filePath === 'string' && p.filePath ? p.filePath : 'logs/griddeck/audit.jsonl',
        totalBytes: typeof p.totalBytes === 'number' ? p.totalBytes : 0
      });
    } catch (e) {
      setAuditErr((e as Error).message);
    } finally {
      setAuditLoading(false);
    }
  }

  async function loadTab(activeTab: AdminTab, silent = false) {
    if (!silent) {
      setBusy(true);
      setNotice('');
    }
    try {
      if (activeTab === 'status') {
        const [stRes, dgRes] = await Promise.all([
          socket.request('platform.status'),
          requestAdminAction('platform.admin.diagnostics', 'platform.diagnostics').catch(() => null)
        ]);
        setStatusData((stRes.payload as Record<string, unknown>) || null);
        if (dgRes?.payload) {
          setDiag(dgRes.payload as DiagPayload);
        }
      } else if (activeTab === 'diagnostics') {
        const res = await requestAdminAction('platform.admin.diagnostics', 'platform.diagnostics');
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
        void loadPersistentAudit(auditCategory, auditLimit);
      } else if (activeTab === 'networks') {
        const res = await requestAdminAction('platform.admin.diagnostics', 'platform.diagnostics');
        const dp = (res.payload || {}) as { networkHealth?: NetworkDirectoryItem[] };
        setNetworks(dp.networkHealth || []);
      } else if (activeTab === 'resources') {
        const res = await socket.request('platform.resources.stats');
        setResStats((res.payload as Record<string, unknown>) || null);
      }
    } catch (e) {
      if (!silent) setNotice((e as Error).message);
    } finally {
      if (!silent) setBusy(false);
    }
  }

  useEffect(() => {
    void loadTab(tab);
  }, [tab]);

  usePolling(
    () => loadTab(tab, true),
    tab === 'profiler' ? 2000 : 3000,
    { enabled: tab === 'diagnostics' || tab === 'profiler', immediate: false, socket }
  );

  useEffect(() => {
    if (tab !== 'console') return;
    socket.request('platform.console.players', { payload: { filter: playerFilter } })
      .then((r) => setPlayers(((r.payload || {}) as { players?: PlayerInfo[] }).players || []))
      .catch(() => {});
  }, [playerFilter]);

  useEffect(() => {
    if (tab !== 'console') return;
    void loadPersistentAudit(auditCategory, auditLimit);
  }, [auditCategory, auditLimit]);

  useEffect(() => {
    if (budgetDirty) return;
    const cfg = (diag?.config ||
      diag?.configSummary ||
      diag?.opsConfig ||
      serviceData?.opsConfig ||
      statusData?.opsConfig ||
      {}) as Record<string, unknown>;
    if (typeof cfg.maxTickBudgetMs === 'number' && Number.isFinite(cfg.maxTickBudgetMs)) {
      setBudgetInput(String(cfg.maxTickBudgetMs));
    }
    if (typeof cfg.defaultExtTickQuotaMs === 'number' && Number.isFinite(cfg.defaultExtTickQuotaMs)) {
      setQuotaInput(String(cfg.defaultExtTickQuotaMs));
    }
  }, [diag, serviceData, statusData, budgetDirty]);

  async function extAction(
    type: string,
    payload: Record<string, unknown> = {},
    reloadTarget: AdminTab = 'status'
  ) {
    setBusy(true);
    try {
      const res = await socket.request(type, { payload });
      const p = (res.payload || {}) as { message?: string };
      await loadTab(reloadTarget, true);
      if (p.message) setNotice(p.message);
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
      const p = asRec(res.payload);
      const refreshed = asArr(p.refreshed).map((raw) => {
        const r = asRec(raw);
        return {
          ext: asStr(r.ext),
          ok: asBool(r.ok, false),
          elapsedMs: asNum(r.elapsedMs, 0),
          data: r.data
        };
      });
      setRefreshResults(refreshed);
      setNotice(tr(lang, '已完成服务端快照强制刷新。', 'Forced snapshot refresh complete.'));
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function reloadLiveConfig() {
    setBusy(true);
    setNotice('');
    try {
      const res = await socket.request('platform.config.reload', { payload: {} });
      const p = asRec(res.payload);
      const changed = asArr(p.reloadedKeys ?? p.changed).map((k) => asStr(k)).filter(Boolean);
      const msg = asStr(
        p.message,
        changed.length > 0
          ? tr(lang, `已热重载安全配置项：${changed.join(', ')}`, `Live-reloaded safe config keys: ${changed.join(', ')}`)
          : tr(lang, '已完成 griddeck.cfg 安全配置项热重载。', 'Live-reloaded safe keys from griddeck.cfg.')
      );
      setBudgetDirty(false);
      await loadTab(tab, true);
      setNotice(msg);
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function saveOpsSetting(patch: Record<string, unknown>, reloadTarget: AdminTab = 'service') {
    setBusy(true);
    try {
      const res = await requestAdminAction(
        'platform.admin.config.update',
        'platform.service.config.set',
        { payload: patch }
      );
      const p = asRec(res.payload);
      setBudgetDirty(false);
      await loadTab(reloadTarget, true);
      setNotice(asStr(p.message, tr(lang, '配置已保存并生效。', 'Configuration saved.')));
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  async function runConsoleCommand(raw: string, confirmed: boolean, confirmToken?: string) {
    if (!raw.trim()) return;
    setBusy(true);
    setNotice('');
    try {
      const payload: Record<string, unknown> = { command: raw.trim(), confirmed };
      if (confirmToken) {
        payload.confirmToken = confirmToken;
      }
      const res = await socket.request('platform.console.exec', { payload });
      const p = asRec(res.payload);
      if (asBool(p.requiresConfirmation)) {
        const tok = asStr(p.confirmToken, '').trim();
        setPendingConfirm({
          command: asStr(p.command, raw.trim()),
          confirmToken: tok || undefined
        });
        return;
      }
      setPendingConfirm(null);
      const lines = asArr(p.lines).map((l) => asStr(l));
      setCmdOutput([
        `> /${asStr(p.command, raw.trim())} (${asNum(p.durationMs, 0)}ms)`,
        ...(lines.length > 0 ? lines : [tr(lang, '(命令已执行，无文本输出)', '(Command executed with no output)')])
      ]);
      if (Array.isArray(p.audit)) {
        setAudit(p.audit as ConsoleAudit[]);
      }
      void loadPersistentAudit(auditCategory, auditLimit);
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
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

  const diagCfg = (diag?.config || diag?.configSummary || diag?.opsConfig || {}) as Record<string, unknown>;
  const statusCfg = (statusData?.config || statusData?.opsConfig || {}) as Record<string, unknown>;
  const serviceCfg = (serviceData?.opsConfig || {}) as Record<string, unknown>;
  const opsCfg: Record<string, unknown> =
    tab === 'service'
      ? { ...diagCfg, ...statusCfg, ...serviceCfg }
      : tab === 'diagnostics'
        ? { ...serviceCfg, ...statusCfg, ...diagCfg }
        : { ...serviceCfg, ...diagCfg, ...statusCfg };
  const exts = ((statusData?.extensions || []) as ExtDiag[]);
  const bridgeHealth = ((statusData?.bridgeHealth || diag?.bridgeHealth || []) as BridgeHealthRow[]);
  const discoveryFailures = ((statusData?.discoveryFailures || diag?.discoveryFailures || []) as DiscoveryFailureRow[]);
  const extMsptBill = ((diag?.extMsptBill || statusData?.extMsptBill || []) as ExtMsptRow[]);
  const currentCadence = String(opsCfg.scanCadence || '5s') as ScanCadence;
  const serverOnlyMode = Boolean(opsCfg.serverOnlyMode);
  const publicHostsStr = String(opsCfg.publicHosts ?? '').trim();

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

      {/* Admin Tab Navigation Strip (9 core tabs + dynamic DH Ops tab when Distant Horizons is installed) */}
      <div class="gd-tabbar">
        {visibleAdminTabs.map((tb) => (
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

          {/* Server Runtime & Deployment Info Card */}
          <div class="card" style="padding:12px 16px">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <div class="gd-section-sub" style="margin:0">
                {isEn ? 'Server Runtime & Deployment Profile' : '服务端运行模式与部署信息'}
              </div>
              <span class="muted mono-sm" style="font-size:0.86rem">
                {isEn
                  ? `Listen: ${String(opsCfg.bindHost || '127.0.0.1')}:${String(opsCfg.port || 8090)}`
                  : `监听地址：${String(opsCfg.bindHost || '127.0.0.1')}:${String(opsCfg.port || 8090)}`}
              </span>
            </div>
            <div class="row" style="gap:8px">
              <span class={`badge ${serverOnlyMode ? 'b-info' : 'b-ok'}`}>
                {serverOnlyMode
                  ? isEn
                    ? 'Server-Only Mode: Enabled'
                    : '服务端直连模式：已开启'
                  : isEn
                    ? 'Deployment: Dual-Side Full Mode'
                    : '服务端直连模式：双端完整模式'}
              </span>
              <span class={`badge ${publicHostsStr ? 'b-info' : ''}`}>
                {publicHostsStr
                  ? isEn
                    ? `Public Hosts: ${publicHostsStr}`
                    : `公网主机白名单：${publicHostsStr}`
                  : isEn
                    ? 'Public Hosts: Default (Local)'
                    : '公网主机白名单：默认（仅本机/内网）'}
              </span>
              <span class="badge">
                {isEn ? 'Scan Cadence' : '扫描频率'}：{cadenceLabel(isEn, currentCadence)}
              </span>
              <span class="badge">
                {isEn ? 'Tick Budget' : '全局预算'}：{String(opsCfg.maxTickBudgetMs ?? 1.0)} ms
              </span>
              <span class="badge">
                {isEn ? 'Ext Quota' : '单扩展配额'}：{String(opsCfg.defaultExtTickQuotaMs ?? 0.5)} ms
              </span>
            </div>
            <div class="muted" style="margin-top:8px;font-size:0.88rem">
              {serverOnlyMode
                ? isEn
                  ? 'Server-only direct mode is active: clients do not need the mod installed; localized icons & lang sync use server caches.'
                  : '当前处于服务端直连模式：玩家客户端无需安装本模组即可访问网页端，图标与本地化名称优先由服务端缓存提供。'
                : isEn
                  ? 'Dual-side full mode: online clients with GridDeck automatically synchronize localized names and item/fluid icons.'
                  : '当前为双端完整模式：已安装模组的在线客户端会自动向服务端同步中文名称与物品/流体高清图标。'}
            </div>
          </div>

          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Extensions & Circuit Breakers' : '已发现扩展与熔断稳定性监控'}</h3>
              <button class="btn" disabled={busy} onClick={() => extAction('platform.ext.reload')}>
                {isEn ? 'Re-check WAITING_DEP' : '重检等待依赖扩展'}
              </button>
            </div>
            <div class="gd-table-wrap">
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
                        {e.id === 'vehicle' && (
                          <span class="badge b-warn" style="margin-left:6px">
                            {isEn ? 'Experimental' : '实验'}
                          </span>
                        )}
                        {e.requiredMods && e.requiredMods.length > 0 && (
                          <span class="badge b-info" style="margin-left:6px">
                            {isEn ? 'Optional Mod' : '可选拓展'}
                          </span>
                        )}
                        {e.missingMods && e.missingMods.length > 0 && (
                          <span class="badge" style="margin-left:6px">
                            {isEn ? `Missing: ${e.missingMods.join(', ')}` : `未安装：${e.missingMods.join(', ')}`}
                          </span>
                        )}
                        {e.runtimeOverride && (
                          <span class="badge b-warn" style="margin-left:6px">
                            {isEn ? 'Runtime Override' : '运行时覆盖'}
                          </span>
                        )}
                        {e.sourceJar && (
                          <span class="badge" style="margin-left:6px" title={isEn ? 'Originating JAR / Classpath Source' : '扩展来源 JAR'}>
                            {e.sourceJar}
                          </span>
                        )}
                        {e.reason && <div class="muted">{e.reason}</div>}
                        {e.id === 'vehicle' && e.state === 'DISABLED' && (
                          <div class="muted" style="font-size:0.86rem;margin-top:2px">
                            {isEn
                              ? 'Disabled by default: Experimental vehicle & drone fleet is off by default to save tick & entity sync overhead; click Enable to try.'
                              : '默认停用原因：载具与无人机编队当前处于实验阶段，默认关闭以节省主线程与实体同步开销；如需体验可点击右侧「启用」。'}
                          </div>
                        )}
                      </td>
                      <td><span class={stateBadge(e.state)}>{labelExtState(lang, e.state)}</span></td>
                      <td class="muted">
                        {isEn
                          ? `Errors: ${e.recentFailures} · Retries: ${e.autoRetries} · Tasks: ${String(e.quota?.scheduledTasks ?? 0)} · Watchdog: ${String(e.quota?.watchdogAlerts ?? 0)}`
                          : `异常: ${e.recentFailures} · 重试: ${e.autoRetries} · 任务: ${String(e.quota?.scheduledTasks ?? 0)} · 看门狗: ${String(e.quota?.watchdogAlerts ?? 0)}`}
                        {e.recentErrors.length > 0 && (
                          <div style="color:var(--red);margin-top:3px">{e.recentErrors[e.recentErrors.length - 1]}</div>
                        )}
                      </td>
                      <td class="muted">{(e.registeredBlocks || []).join(', ') || '—'}</td>
                      <td>
                        <div class="row">
                          <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.enable', { id: e.id, persist: false })}>{isEn ? 'Enable' : '启用'}</button>
                          <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.disable', { id: e.id, persist: false })}>{isEn ? 'Disable' : '关闭'}</button>
                          <button class="btn btn-xs" disabled={busy || e.state === 'REJECTED'} onClick={() => extAction('platform.ext.reset', { id: e.id })}>{isEn ? 'Reset' : '重置'}</button>
                        </div>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          {/* External Extension Discovery Failures (isolated per provider JAR) */}
          {discoveryFailures.length > 0 && (
            <div class="card" style="border-left:3px solid var(--red)">
              <div class="row" style="justify-content:space-between;margin-bottom:10px">
                <h3 style="margin:0;color:var(--red)">
                  {isEn
                    ? `Extension Discovery Failures (${discoveryFailures.length})`
                    : `扩展发现异常隔离报告 (${discoveryFailures.length})`}
                </h3>
                <span class="badge b-err">{isEn ? 'Isolated · Healthy Extensions Unaffected' : '已隔离 · 其余正常扩展不受影响'}</span>
              </div>
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Error Type' : '异常类型'}</th>
                      <th>{isEn ? 'Source JAR' : '来源 JAR'}</th>
                      <th>{isEn ? 'Provider Class' : '提供者类'}</th>
                      <th>{isEn ? 'Detail' : '详情'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {discoveryFailures.map((f, idx) => (
                      <tr key={`${f.providerClass}-${f.sourceLocation}-${idx}`}>
                        <td><span class="badge b-err">{f.errorType}</span></td>
                        <td><code>{f.sourceLocation || '—'}</code></td>
                        <td><code>{f.providerClass || '—'}</code></td>
                        <td class="muted">{f.message}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}

          {/* Reflection Bridge Health Self-Check Report */}
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Reflection Bridge Self-Check Report' : '反射桥自检报告'}</h3>
              <div class="row" style="gap:6px">
                <span class="badge b-ok">
                  {isEn ? 'Active' : '正常'} {bridgeHealth.filter((b) => String(b.status).toUpperCase() === 'ACTIVE').length}
                </span>
                <span class="badge b-warn">
                  {isEn ? 'Fallback' : '降级回退'} {bridgeHealth.filter((b) => String(b.status).toUpperCase() === 'FALLBACK').length}
                </span>
                <span class="badge b-err">
                  {isEn ? 'Failed' : '失败'} {bridgeHealth.filter((b) => String(b.status).toUpperCase() === 'FAILED').length}
                </span>
                <span class="badge">
                  {isEn ? 'Skipped' : '已跳过'} {bridgeHealth.filter((b) => String(b.status).toUpperCase() === 'SKIPPED').length}
                </span>
              </div>
            </div>
            {bridgeHealth.length === 0 ? (
              <div class="muted">
                {isEn
                  ? 'No reflection bridge self-check records reported yet (populated automatically once extensions initialize).'
                  : '暂未收到反射桥自检记录（各扩展初始化完成后会自动上报兼容状态）。'}
              </div>
            ) : (
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Extension' : '扩展'}</th>
                      <th>{isEn ? 'Bridge' : '反射桥'}</th>
                      <th>{isEn ? 'Status' : '状态'}</th>
                      <th>{isEn ? 'Detected Version' : '探测版本'}</th>
                      <th>{isEn ? 'Detail' : '详情'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {bridgeHealth.map((b, idx) => {
                      const st = bridgeStatusInfo(isEn, b.status);
                      return (
                        <tr key={`${b.extId}-${b.bridge}-${idx}`}>
                          <td>
                            <strong>{labelExtName(lang, b.extId)}</strong>{' '}
                            <code class="muted">{b.extId}</code>
                          </td>
                          <td><code>{b.bridge}</code></td>
                          <td><span class={st.cls}>{st.label}</span></td>
                          <td class="mono-sm">{b.detectedVersion || '—'}</td>
                          <td style="word-break:break-word;max-width:380px">
                            <span>{b.detail || '—'}</span>
                            {b.updatedAt > 0 && (
                              <span class="muted mono-sm" style="margin-left:8px;font-size:0.86rem">
                                {formatTime(b.updatedAt)}
                              </span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}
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
            <button type="button" class="btn primary" disabled={busy} onClick={() => triggerOpsRefresh()}>
              {tr(lang, '一键刷新全部扩展快照', 'Force Refresh All Extensions')}
            </button>
            <button type="button" class="btn accent" disabled={busy} onClick={() => reloadLiveConfig()}>
              {tr(lang, '热重载安全配置 (config.reload)', 'Live-Reload Config (config.reload)')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('ae')}>
              {tr(lang, '仅刷新 AE', 'AE Only')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('gt')}>
              {tr(lang, '仅刷新 GT', 'GT Only')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('recipe')}>
              {tr(lang, '重建配方', 'Rebuild Recipes')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('quest')}>
              {tr(lang, '刷新任务书', 'Refresh Quests')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('rts')}>
              {tr(lang, '仅刷新 RTS', 'RTS Only')}
            </button>
            <button type="button" class="btn" disabled={busy} onClick={() => triggerOpsRefresh('vehicle')}>
              {tr(lang, '仅刷新载具', 'Vehicles Only')}
            </button>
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
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Web Service & Runtime Ops Settings' : '服务参数与热更新配置'}</h3>
              <button type="button" class="btn btn-xs accent" disabled={busy} onClick={() => reloadLiveConfig()}>
                {tr(lang, '热重载 griddeck.cfg', 'Live-Reload griddeck.cfg')}
              </button>
            </div>
            <div class="row" style="margin-bottom:12px">
              <span class="badge b-info">{tr(lang, '监听', 'Listen')}: {String(opsCfg.bindHost || '127.0.0.1')}:{String(opsCfg.port || 8090)}</span>
              <span class="badge">{tr(lang, 'Tick 预算', 'Tick Budget')}: {String(opsCfg.maxTickBudgetMs ?? 1.0)}ms</span>
              <span class="badge">{tr(lang, '单扩展配额', 'Ext Quota')}: {String(opsCfg.defaultExtTickQuotaMs ?? 0.5)}ms</span>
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

          {/* Scan Cadence & Tick Budget Controls */}
          <div class="card" style="padding:14px 16px">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Scan Cadence & Tick Budget Governance' : '扫描频率档位与主线程预算配置'}</h3>
              <span class="badge b-info">
                {isEn ? 'Current Cadence' : '当前档位'}：{cadenceLabel(isEn, currentCadence)}
              </span>
            </div>

            <div class="row" style="justify-content:space-between;gap:12px;margin-bottom:10px">
              <div class="row" style="gap:8px">
                <span style="font-weight:600;font-size:0.92rem">{isEn ? 'Scan Cadence' : '扫描频率档位'}</span>
                <div class="gd-seg">
                  {SCAN_CADENCE_OPTIONS.map((opt) => (
                    <button
                      key={opt.id}
                      type="button"
                      class={`gd-seg-btn ${currentCadence === opt.id ? 'active' : ''}`}
                      disabled={busy}
                      onClick={() => void saveOpsSetting({ scanCadence: opt.id }, 'diagnostics')}
                    >
                      {isEn ? opt.en : opt.zh}
                    </button>
                  ))}
                </div>
              </div>

              <div class="row" style="gap:8px">
                <label class="row" style="gap:5px;font-size:0.9rem">
                  <span class="muted">{isEn ? 'Global Budget (ms)' : '全局预算 (ms)'}</span>
                  <input
                    type="number"
                    step="0.5"
                    min="0.5"
                    max="15"
                    style="width:78px;padding:4px 7px"
                    value={budgetInput}
                    onInput={(e) => {
                      setBudgetInput((e.target as HTMLInputElement).value);
                      setBudgetDirty(true);
                    }}
                  />
                </label>
                <label class="row" style="gap:5px;font-size:0.9rem">
                  <span class="muted">{isEn ? 'Per-Ext Quota (ms)' : '单扩展配额 (ms)'}</span>
                  <input
                    type="number"
                    step="0.2"
                    min="0.2"
                    max="10"
                    style="width:78px;padding:4px 7px"
                    value={quotaInput}
                    onInput={(e) => {
                      setQuotaInput((e.target as HTMLInputElement).value);
                      setBudgetDirty(true);
                    }}
                  />
                </label>
                <button
                  type="button"
                  class="btn primary btn-xs"
                  disabled={busy}
                  onClick={() => {
                    const maxTickBudgetMs = parseFloat(budgetInput);
                    const defaultExtTickQuotaMs = parseFloat(quotaInput);
                    if (!Number.isFinite(maxTickBudgetMs) || !Number.isFinite(defaultExtTickQuotaMs)) {
                      setNotice(isEn ? 'Please enter valid millisecond numbers.' : '请输入有效的毫秒数值。');
                      return;
                    }
                    void saveOpsSetting(
                      {
                        maxTickBudgetMs: Math.max(0.5, Math.min(15, maxTickBudgetMs)),
                        defaultExtTickQuotaMs: Math.max(0.2, Math.min(10, defaultExtTickQuotaMs))
                      },
                      'diagnostics'
                    );
                  }}
                >
                  {isEn ? 'Apply Budget' : '保存预算'}
                </button>
              </div>
            </div>

            <code class="muted" style="font-size:0.88rem">
              {isEn
                ? `tickBudget=${String(opsCfg.maxTickBudgetMs ?? 1.0)}ms · extQuota=${String(opsCfg.defaultExtTickQuotaMs ?? 0.5)}ms · scanCadence=${cadenceLabel(true, currentCadence)} · maxTier=${labelTier(lang, String(opsCfg.maxTier ?? 'L3'))} · maxNetworks=${String(opsCfg.maxNetworksDisplayed ?? 16)} · perfLog=${opsCfg.enablePerfLog ? 'on' : 'off'}`
                : `全局预算=${String(opsCfg.maxTickBudgetMs ?? 1.0)}ms · 单扩展配额=${String(opsCfg.defaultExtTickQuotaMs ?? 0.5)}ms · 扫描频率=${cadenceLabel(false, currentCadence)} · 最高档位=${labelTier(lang, String(opsCfg.maxTier ?? 'L3'))} · 最大网络数=${String(opsCfg.maxNetworksDisplayed ?? 16)} · 性能日志=${opsCfg.enablePerfLog ? '开启' : '关闭'}`}
            </code>
          </div>

          {/* Per-Extension MSPT Bill */}
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <h3 style="margin:0">{isEn ? 'Per-Extension MSPT Bill' : '每扩展 MSPT 账单'}</h3>
              <span class="muted" style="font-size:0.88rem">
                {isEn
                  ? 'Tip: Disabling unused extensions immediately frees main-thread budget.'
                  : '提示：关闭未使用的扩展可立即释放主线程预算。'}
              </span>
            </div>
            {extMsptBill.length === 0 ? (
              <div class="muted">
                {isEn
                  ? 'No per-extension MSPT billing samples recorded yet.'
                  : '暂无各扩展主线程耗时账单数据（待扩展执行调度任务后自动汇总）。'}
              </div>
            ) : (
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Extension' : '扩展'}</th>
                      <th>{isEn ? 'State' : '状态'}</th>
                      <th>{isEn ? 'Last ms' : '最近 ms'}</th>
                      <th>{isEn ? 'Avg ms' : '平均 ms'}</th>
                      <th>{isEn ? 'Max ms' : '最大 ms'}</th>
                      <th>{isEn ? 'Ext Quota ms' : '单扩展配额 ms'}</th>
                      <th>{isEn ? 'Over Budget' : '超限次数'}</th>
                      <th>{isEn ? 'Quick Action' : '快捷操作'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {extMsptBill.map((row) => {
                      const stUpper = String(row.state || '').toUpperCase();
                      const isActiveExt = stUpper === 'ENABLED' || stUpper === 'DEGRADED';
                      const isEssential = row.extId === 'core' || row.extId === 'platform';
                      const lastMs = Number(row.lastMs ?? 0);
                      const avgMs = Number(row.avgMs ?? 0);
                      const maxMs = Number(row.maxMs ?? 0);
                      const quotaMs = Number(row.quotaMs ?? 0);
                      const overCount = Number(row.overBudgetCount ?? 0);
                      return (
                        <tr key={row.extId}>
                          <td>
                            <strong>{labelExtName(lang, row.extId, row.extName)}</strong>{' '}
                            <code class="muted">{row.extId}</code>
                          </td>
                          <td>
                            <span class={stateBadge(row.state)}>{labelExtState(lang, row.state)}</span>
                          </td>
                          <td>
                            <span class={msBadgeClass(lastMs)}>{lastMs.toFixed(2)} ms</span>
                          </td>
                          <td class="mono-sm">{avgMs.toFixed(2)}</td>
                          <td class="mono-sm">{maxMs.toFixed(2)}</td>
                          <td class="mono-sm">{quotaMs.toFixed(2)}</td>
                          <td>
                            <span class={overCount > 0 ? 'gd-pill pill-err' : 'mono-sm muted'} title={`${isEn ? 'Executions' : '累计执行'}: ${row.executions ?? 0}`}>
                              {overCount}
                            </span>
                          </td>
                          <td>
                            {isActiveExt && !isEssential ? (
                              <button
                                type="button"
                                class="btn btn-xs danger"
                                disabled={busy}
                                onClick={() =>
                                  void extAction(
                                    'platform.ext.disable',
                                    { id: row.extId, persist: false },
                                    'diagnostics'
                                  )
                                }
                              >
                                {isEn ? 'Disable to Save MSPT' : '停用省开销'}
                              </button>
                            ) : stUpper === 'DISABLED' ? (
                              <button
                                type="button"
                                class="btn btn-xs"
                                disabled={busy}
                                onClick={() =>
                                  void extAction(
                                    'platform.ext.enable',
                                    { id: row.extId, persist: false },
                                    'diagnostics'
                                  )
                                }
                              >
                                {isEn ? 'Enable' : '重新启用'}
                              </button>
                            ) : (
                              <span class="muted">—</span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}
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
                    <option key={h.id} value={h.id}>{h.id} ({formatTime(h.startedAt)} · MSPT {h.avgMspt}ms)</option>
                  ))}
                </select>
                <span class="muted">对比</span>
                <select value={cmpTarget} onChange={(e) => setCmpTarget((e.target as HTMLSelectElement).value)}>
                  <option value="">选择目标报告…</option>
                  {profiler!.history.map((h) => (
                    <option key={h.id} value={h.id}>{h.id} ({formatTime(h.startedAt)} · MSPT {h.avgMspt}ms)</option>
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
            <h3>{isEn ? `Console Command Audit (Recent ${audit.length})` : `有界执行审计日志（最近 ${audit.length} 条）`}</h3>
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Time' : '时间'}</th>
                    <th>{isEn ? 'Operator' : '操作者'}</th>
                    <th>{isEn ? 'Command' : '命令'}</th>
                    <th>{isEn ? 'Duration' : '耗时'}</th>
                    <th>{isEn ? 'Output Preview' : '输出摘要'}</th>
                  </tr>
                </thead>
                <tbody>
                  {audit.slice(0, 30).map((a, i) => (
                    <tr key={`${a.ts}-${i}`}>
                      <td class="mono-sm">{formatTime(a.ts)}</td>
                      <td>{a.operator}</td>
                      <td><code>/{a.command}</code> {a.dangerous && <span class="badge b-err">{isEn ? 'Danger' : '高危'}</span>}</td>
                      <td class="mono-sm">{a.durationMs}ms</td>
                      <td class="muted">{a.outputPreview}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          {/* Persistent Site-Wide Audit Log Viewer (audit.jsonl) */}
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <div class="row" style="gap:8px">
                <h3 style="margin:0">
                  {isEn ? 'Site-Wide Persistent Audit Log' : '全站持久化审计日志'}
                </h3>
                <code>{persistentAudit?.filePath || 'logs/griddeck/audit.jsonl'}</code>
                <span class="badge">
                  {isEn ? 'Size' : '文件大小'}：{formatBytes(persistentAudit?.totalBytes ?? 0)}
                </span>
              </div>
              <div class="row" style="gap:6px">
                <select
                  style="padding:3px 7px;font-size:0.86rem"
                  value={auditLimit}
                  onChange={(e) => setAuditLimit(parseInt((e.target as HTMLSelectElement).value, 10) || 100)}
                >
                  <option value={50}>{isEn ? 'Last 50' : '最近 50 条'}</option>
                  <option value={100}>{isEn ? 'Last 100' : '最近 100 条'}</option>
                  <option value={200}>{isEn ? 'Last 200' : '最近 200 条'}</option>
                </select>
                <button
                  type="button"
                  class="btn btn-xs"
                  disabled={auditLoading}
                  onClick={() => void loadPersistentAudit(auditCategory, auditLimit)}
                >
                  <Icon name="refresh" size={12} />
                  <span>{isEn ? 'Refresh' : '刷新日志'}</span>
                </button>
              </div>
            </div>

            <div class="row" style="gap:6px;margin-bottom:10px">
              {AUDIT_CATEGORIES.map((cat) => (
                <button
                  key={cat.id}
                  type="button"
                  class={`btn btn-xs ${auditCategory === cat.id ? 'active' : ''}`}
                  disabled={auditLoading}
                  onClick={() => setAuditCategory(cat.id)}
                >
                  {isEn ? cat.en : cat.zh}
                </button>
              ))}
            </div>

            {auditErr && (
              <div class="rts-err-box" style="margin-bottom:10px">
                {auditErr}
              </div>
            )}

            {!persistentAudit || persistentAudit.entries.length === 0 ? (
              <div class="muted">
                {auditLoading
                  ? isEn
                    ? 'Loading persistent audit log…'
                    : '正在读取全站持久化审计日志…'
                  : isEn
                    ? 'No persistent audit entries matched the selected category.'
                    : '当前分类下暂无持久化审计记录。'}
              </div>
            ) : (
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Timestamp' : '时间'}</th>
                      <th>{isEn ? 'Category' : '分类'}</th>
                      <th>{isEn ? 'Actor / IP' : '操作者 / IP'}</th>
                      <th>{isEn ? 'Action' : '动作'}</th>
                      <th>{isEn ? 'Target' : '目标'}</th>
                      <th>{isEn ? 'Details' : '详情'}</th>
                      <th>{isEn ? 'Result' : '结果'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {persistentAudit.entries.map((entry, idx) => (
                      <tr key={`${entry.ts}-${entry.action}-${idx}`}>
                        <td class="mono-sm" style="white-space:nowrap">{formatDateTime(entry.ts)}</td>
                        <td>
                          <span class={auditCategoryBadge(entry.category)}>
                            {labelAuditCategory(isEn, entry.category)}
                          </span>
                        </td>
                        <td style="white-space:nowrap">
                          <strong>{entry.actor || '—'}</strong>
                          {entry.ip && (
                            <div class="muted mono-sm" style="font-size:0.86rem">{entry.ip}</div>
                          )}
                        </td>
                        <td><code>{entry.action || '—'}</code></td>
                        <td style="word-break:break-word;max-width:200px">{entry.target || '—'}</td>
                        <td class="muted" style="word-break:break-word;max-width:300px">{entry.details || '—'}</td>
                        <td>
                          <span class={`badge ${entry.ok ? 'b-ok' : 'b-err'}`}>
                            {entry.ok ? (isEn ? 'OK' : '成功') : isEn ? 'Failed' : '失败'}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            )}
          </div>

          {pendingConfirm && (
            <div class="ae-modal-backdrop" role="dialog" aria-modal="true" aria-label={tr(lang, '高危命令二次确认', 'Dangerous Command Confirmation')}>
              <div class="ae-modal" style="max-width:480px;border-color:var(--red)">
                <h3 style="color:var(--red);margin-top:0">
                  {tr(lang, '高危命令二次确认', 'Confirm Dangerous Command')}
                </h3>
                <p>
                  {tr(lang, '你即将以服务端 OP 身份执行高危命令：', 'You are about to execute a dangerous server command as OP:')}
                </p>
                <pre style="color:var(--amber)">/{pendingConfirm.command}</pre>
                {pendingConfirm.confirmToken && (
                  <div class="muted mono-sm" style="font-size:0.82rem;margin-top:4px">
                    {tr(lang, '一次性确认令牌', 'One-time confirm token')}: <code>{pendingConfirm.confirmToken}</code>
                  </div>
                )}
                <div class="row" style="justify-content:flex-end;margin-top:14px">
                  <button type="button" class="btn" onClick={() => setPendingConfirm(null)}>
                    {tr(lang, '取消', 'Cancel')}
                  </button>
                  <button
                    type="button"
                    class="btn danger"
                    onClick={() => runConsoleCommand(pendingConfirm.command, true, pendingConfirm.confirmToken)}
                  >
                    {tr(lang, '确认执行', 'Confirm & Execute')}
                  </button>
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
                      <div class="gd-kpi-big" style="font-size:1.57rem">{formatBytes(asNum(a.diskBytes, 0))}</div>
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

      {/* TAB 10 (Dynamic): Distant Horizons Ops (only when ext.dh.ops is active) */}
      {tab === 'dh' && hasDhOps && (
        <DhOpsTab lang={lang} browsingMode={browsingMode} onFocusInRts={onFocusInRts} />
      )}
    </div>
  );
}
