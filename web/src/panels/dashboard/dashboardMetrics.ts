import { formatCompact, formatCompactBig, formatDuration } from '../../core/format';
import { PanelProps, UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { HelloMessage, NetworkDirectoryItem } from '../../core/protocol';
import { DashboardWidgetConfig, UiPrefs } from '../../core/uiPrefs';

export interface VitalsNetworkItem {
  networkId: string;
  sourceExt: string;
  name: string;
  owner: string;
  status: string;
  stale: boolean;
  evidence?: Record<string, unknown>;
}

export interface VitalsExtensionItem {
  id: string;
  name: string;
  state: string;
  version: string;
}

export interface VitalsPayload {
  tps: number;
  mspt: number;
  lastTickUsedMs: number;
  uptimeSeconds: number;
  activeSessions: number;
  totalSubscriptions: number;
  queueDepth: number;
  tasksThisTick: number;
  heapUsedMb: number;
  heapMaxMb: number;
  networks?: VitalsNetworkItem[];
  extensions?: VitalsExtensionItem[];
}

export interface ActiveCpuJob {
  cpuName: string;
  outputName: string;
  remaining: number;
  startCount: number;
  suspended: boolean;
}

export interface AeListedNet {
  bridgeId: string;
  active?: boolean;
  powered?: boolean;
  entryCount: number;
}

export interface AeNetworkCounts {
  online: number;
  offline: number;
  stale: number;
  unknown: number;
  total: number;
}

export interface AeSummary {
  networks: number;
  networkEntries: AeListedNet[];
  entries: number;
  busyCpus: number;
  totalCpus: number;
  activeJobs: ActiveCpuJob[];
}

export interface GtSummary {
  loaded: boolean;
  powerLoaded: boolean;
  powerFailed: boolean;
  powerLastOkAt: number;
  machinesLoaded: boolean;
  machinesFailed: boolean;
  machinesLastOkAt: number;
  wirelessAvailable: boolean;
  wirelessEu: string;
  wirelessDeltaEut: number;
  lscCount: number;
  lscTotalStored: string;
  lscTotalCapacity: string;
  lscFillPct: number;
  lscInputEut: number;
  lscOutputEut: number;
  aeAvailable: boolean;
  aeAvgPowerUsage: number;
  machinesTotal: number;
  machinesRunning: number;
  machinesIdle: number;
  machinesIssue: number;
  machinesDisabled: number;
}

export interface QuestSummary {
  loaded: boolean;
  total: number;
  completed: number;
  unclaimed: number;
  chapters: number;
}

export interface RecipeSummary {
  loaded: boolean;
  totalRecipes: number;
  catCount: number;
  building: boolean;
  status: string;
}

export interface DashboardAlertItem {
  id: string;
  ts: number;
  severity: 'info' | 'warn' | 'error';
  title: string;
  message: string;
  acked: boolean;
}

export interface AlertsSummary {
  loaded: boolean;
  failed: boolean;
  lastOkAt: number;
  unackedCount: number;
  total: number;
  recent: DashboardAlertItem[];
}

export interface PlayersSummary {
  loaded: boolean;
  onlineCount: number;
  maxPlayers: number;
  names: string[];
}

export interface FleetSummary {
  rtsAnchors: number;
  vehiclesTotal: number;
}

export interface TelemetryHistory {
  labels: string[];
  tpsHistory: number[];
  msptHistory: number[];
  heapHistory: number[];
  powerNetHistory: number[];
}

export type TrendMetricKey = 'mspt' | 'tps' | 'heap' | 'power';

export interface DashboardProps extends PanelProps {
  widgets: DashboardWidgetConfig[];
  onChangeWidgets: (next: DashboardWidgetConfig[]) => void;
  prefs?: UiPrefs;
  onUpdatePrefs?: (next: UiPrefs) => void;
}

export interface WidgetCatalogDef {
  type: DashboardWidgetConfig['type'];
  labelZh: string;
  labelEn: string;
  icon: string;
  accentVar: string;
  defaultSpan: 1 | 2 | 3;
}

export const WIDGET_CATALOG: WidgetCatalogDef[] = [
  { type: 'vitals', labelZh: '服务器生命体征', labelEn: 'Server Vitals', icon: 'activity', accentVar: '--gt-iv', defaultSpan: 2 },
  { type: 'networks', labelZh: '网络健康核心', labelEn: 'Network Health Core', icon: 'topology', accentVar: '--gt-ev', defaultSpan: 1 },
  { type: 'gt_power', labelZh: 'GT5U 电力与机器', labelEn: 'GT5U Power & Machines', icon: 'power', accentVar: '--gt-mv', defaultSpan: 1 },
  { type: 'ae_storage', labelZh: 'AE 存储矩阵', labelEn: 'AE Storage Matrix', icon: 'storage', accentVar: '--gt-ev', defaultSpan: 1 },
  { type: 'ae_cpus', labelZh: '合成队列与 CPU', labelEn: 'Crafting CPUs', icon: 'cpus', accentVar: '--gt-zpm', defaultSpan: 1 },
  { type: 'alerts_live', labelZh: '实时告警中心', labelEn: 'Live Alerts Feed', icon: 'alerts', accentVar: '--gt-uhv', defaultSpan: 1 },
  { type: 'rts_fleet', labelZh: '3D 沙盘与载具编队', labelEn: 'RTS & Vehicle Fleet', icon: 'rts', accentVar: '--gt-uv', defaultSpan: 1 },
  { type: 'tick_budget', labelZh: 'Tick 与扩展状态', labelEn: 'Tick & Extensions', icon: 'terminal', accentVar: '--accent', defaultSpan: 3 },
  { type: 'quick_note', labelZh: '基地工程便签', labelEn: 'Base Quick Note', icon: 'patterns', accentVar: '--gt-hv', defaultSpan: 1 }
];

export interface QuickLaunchDef {
  navId: string;
  extId: string;
  icon: string;
  colorVar: string;
  subZh: string;
  subEn: string;
  labelZh: string;
  labelEn: string;
}

export const QUICK_LAUNCH_TILES: QuickLaunchDef[] = [
  { navId: 'storage', extId: 'ae', icon: 'storage', colorVar: '--gt-ev', subZh: '物品与流体', subEn: 'Items & Fluids', labelZh: 'AE 存储终端', labelEn: 'AE Storage' },
  { navId: 'ordering', extId: 'ae', icon: 'ordering', colorVar: '--gt-iv', subZh: '自动合成下单', subEn: 'Auto Crafting', labelZh: 'AE 自动下单', labelEn: 'AE Ordering' },
  { navId: 'patterns', extId: 'ae', icon: 'patterns', colorVar: '--gt-zpm', subZh: '3×3 与处理样板', subEn: '3×3 & Process', labelZh: '样板工作台', labelEn: 'Pattern Bench' },
  { navId: 'recipes', extId: 'recipe', icon: 'recipes', colorVar: '--gt-mv', subZh: '查合成与用途', subEn: 'Crafts & Uses', labelZh: 'NEI 配方库', labelEn: 'NEI Recipes' },
  { navId: 'quests', extId: 'quest', icon: 'quests', colorVar: '--gt-hv', subZh: '主线任务进度', subEn: 'Quest Progress', labelZh: '任务书', labelEn: 'Questbook' },
  { navId: 'power', extId: 'gt', icon: 'power', colorVar: '--gt-uhv', subZh: '无线 EU 与机器', subEn: 'Wireless EU', labelZh: 'GT 电力监控', labelEn: 'GT Power' },
  { navId: 'rts', extId: 'rts', icon: 'rts', colorVar: '--gt-uv', subZh: '俯视 3D 沙盘', subEn: '3D Tactical Map', labelZh: '3D 指挥沙盘', labelEn: '3D RTS Map' },
  { navId: 'chat', extId: 'social', icon: 'chat', colorVar: '--gt-luv', subZh: '游戏互通与截图', subEn: 'In-Game & Media', labelZh: '聊天与截图', labelEn: 'Chat & Media' }
];

export interface BentoQuickPillDef {
  navId: string;
  extId: string;
  icon: string;
  labelZh: string;
  labelEn: string;
}

export const BENTO_QUICK_PILLS: BentoQuickPillDef[] = [
  { navId: 'storage', extId: 'ae', icon: 'storage', labelZh: 'AE 终端', labelEn: 'AE Terminal' },
  { navId: 'rts', extId: 'rts', icon: 'rts', labelZh: '3D 沙盘', labelEn: '3D RTS' },
  { navId: 'power', extId: 'gt', icon: 'power', labelZh: 'GT 电力', labelEn: 'GT Power' },
  { navId: 'recipes', extId: 'recipe', icon: 'recipes', labelZh: 'NEI 配方', labelEn: 'Recipes' },
  { navId: 'quests', extId: 'quest', icon: 'quests', labelZh: '任务书', labelEn: 'Quests' },
  { navId: 'chat', extId: 'social', icon: 'chat', labelZh: '聊天互通', labelEn: 'Chat' },
  { navId: 'patterns', extId: 'ae', icon: 'patterns', labelZh: '样板台', labelEn: 'Patterns' },
  { navId: 'ordering', extId: 'ae', icon: 'ordering', labelZh: '自动下单', labelEn: 'Order' }
];

export const HISTORY_LIMIT = 16;

export function classifyAeNetworks(
  reportedNetworks: VitalsNetworkItem[],
  listedAeNetworks: AeListedNet[]
): AeNetworkCounts {
  const repById = new Map<string, VitalsNetworkItem>();
  for (const n of reportedNetworks) {
    if (n.sourceExt && n.sourceExt !== 'ae') continue;
    const id = (n.networkId || '').trim();
    if (id) repById.set(id, n);
  }
  const lstById = new Map<string, AeListedNet>();
  for (const a of listedAeNetworks) {
    const id = (a.bridgeId || '').trim();
    if (id) lstById.set(id, a);
  }
  const allIds = new Set<string>([...repById.keys(), ...lstById.keys()]);
  let online = 0;
  let offline = 0;
  let stale = 0;
  let unknown = 0;

  for (const id of allIds) {
    const rep = repById.get(id);
    const lst = lstById.get(id);
    const listedExplicitOffline = lst !== undefined && (lst.active === false || lst.powered === false);
    const reportedExplicitOffline =
      rep !== undefined && !rep.stale && Boolean(rep.status) && rep.status !== 'healthy' && rep.status !== 'unknown';

    if (listedExplicitOffline || reportedExplicitOffline) {
      offline++;
    } else if (rep?.stale) {
      stale++;
    } else if (lst?.active === true || rep?.status === 'healthy') {
      online++;
    } else {
      unknown++;
    }
  }
  return { online, offline, stale, unknown, total: allIds.size };
}

export function fmtUptime(sec: number, isEn: boolean): string {
  if (isEn) {
    return formatDuration(sec);
  }
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = Math.floor(sec % 60);
  return h > 0 ? `${h}时${m}分` : `${m}分${s}秒`;
}

export function formatNumRate(val: number, unit = 'EU/t', signed = false): string {
  if (!Number.isFinite(val) || val === 0) return `0 ${unit}`;
  const prefix = signed && val > 0 ? '+' : '';
  return `${prefix}${formatCompact(val)} ${unit}`;
}

export function formatBigEu(raw: string | number | undefined, unit = 'EU'): string {
  if (raw === null || raw === undefined) return `0 ${unit}`;
  return `${formatCompactBig(raw)} ${unit}`;
}

export function calcBigPct(storedRaw: string, capRaw: string, fallbackPct: number): number {
  if (Number.isFinite(fallbackPct) && fallbackPct > 0) {
    return Math.max(0, Math.min(100, fallbackPct));
  }
  const s = Number(storedRaw);
  const c = Number(capRaw);
  if (Number.isFinite(s) && Number.isFinite(c) && c > 0) {
    return Math.max(0, Math.min(100, (s / c) * 100));
  }
  return 0;
}

export function normalizeSeverity(raw: unknown): 'info' | 'warn' | 'error' {
  const s = asStr(raw, 'warn').toLowerCase().trim();
  if (s === 'error' || s === 'critical' || s === 'crit' || s === 'high') return 'error';
  if (s === 'info' || s === 'low' || s === 'notice') return 'info';
  return 'warn';
}

export function parseAlertItem(raw: unknown, idx = 0): DashboardAlertItem | null {
  const r = asRec(raw);
  if (Object.keys(r).length === 0) return null;
  const ts = asNum(r.ts ?? r.timestamp ?? r.createdAt ?? r.firedAt, Date.now());
  return {
    id: asStr(r.id ?? r.alertId, `al-${ts}-${idx}`),
    ts,
    severity: normalizeSeverity(r.severity),
    title: asStr(r.title ?? r.ruleName ?? r.rule, 'Alert'),
    message: asStr(r.message ?? r.detail ?? r.text, ''),
    acked: asBool(r.acknowledged ?? r.acked, false)
  };
}

export function parseGtPowerFields(rawPayload: unknown) {
  const p = asRec(rawPayload);
  const w = asRec(p.wireless || p.wirelessGrid);
  const lsc = asRec(p.lsc || p.lscSummary);
  const ae = asRec(p.ae || p.aePower || p.aeGrid);
  const lscList = asArr(lsc.items || p.lscControllers || p.lscs || lsc.controllers || lsc.list);

  const lscTotalStored = asStr(lsc.totalStoredEu ?? p.lscTotalStored ?? lsc.totalStored ?? lsc.stored, '0');
  const lscTotalCapacity = asStr(lsc.totalCapacityEu ?? p.lscTotalCapacity ?? lsc.totalCapacity ?? lsc.capacity, '0');
  const lscFillPct = calcBigPct(
    lscTotalStored,
    lscTotalCapacity,
    asNum(lsc.fillPct ?? p.lscFillPct ?? lsc.fillPercent, 0)
  );
  const wirelessEu = asStr(w.storedEu ?? p.wirelessEu ?? p.wirelessEU ?? w.totalEu ?? w.eu ?? w.stored, '0');
  const aeStored = asNum(ae.storedAe ?? p.aeStoredPower ?? ae.storedPower ?? ae.stored, 0);
  const aeUsage = asNum(ae.avgUsageAePerTick ?? p.aeAvgPowerUsage ?? ae.avgPowerUsage ?? ae.avgUsage ?? ae.usagePerTick, 0);

  return {
    wirelessAvailable: asBool(w.available ?? p.wirelessAvailable, wirelessEu !== '0'),
    wirelessEu,
    wirelessDeltaEut: asNum(w.deltaEuPerTick ?? p.wirelessDeltaEut ?? p.wirelessDelta ?? w.deltaEut ?? w.eutDelta ?? w.rateEut, 0),
    lscCount: asNum(lsc.count ?? p.lscCount, lscList.length),
    lscTotalStored,
    lscTotalCapacity,
    lscFillPct,
    lscInputEut: asNum(lsc.totalInputEuPerTick ?? p.lscInputEut ?? lsc.inputEut ?? lsc.totalInputEut ?? lsc.avgInput, 0),
    lscOutputEut: asNum(lsc.totalOutputEuPerTick ?? p.lscOutputEut ?? lsc.outputEut ?? lsc.totalOutputEut ?? lsc.avgOutput, 0),
    aeAvailable: asBool(ae.available ?? p.aeAvailable, aeUsage > 0 || aeStored > 0),
    aeAvgPowerUsage: aeUsage
  };
}

export function parseGtMachineCounts(rawPayload: unknown) {
  const p = asRec(rawPayload);
  const sumRec = asRec(p.counts ?? p.summary);
  const list = asArr(p.machines || p.list || p.items);
  let runningFallback = 0;
  let idleFallback = 0;
  let issueFallback = 0;
  let disabledFallback = 0;
  for (const item of list) {
    const r = asRec(item);
    const st = asStr(r.status).toLowerCase();
    const hasIssue = Boolean(r.hasIssue) || asArr(r.missingMaintenance ?? r.maintMissing).length > 0;
    if (st === 'issue' || st === 'maintenance' || st === 'warning' || (hasIssue && st !== 'disabled' && st !== 'stopped')) {
      issueFallback++;
    } else if (st === 'disabled' || st === 'stopped' || st === 'shutdown' || st === 'error' || r.allowedToWork === false) {
      disabledFallback++;
    } else if (st === 'running' || st === 'active' || (asNum(r.maxProgress, 0) > 0 && asNum(r.progress, 0) > 0)) {
      runningFallback++;
    } else {
      idleFallback++;
    }
  }
  return {
    machinesTotal: Math.max(0, asNum(sumRec.all ?? sumRec.total ?? p.total, list.length)),
    machinesRunning: Math.max(0, asNum(sumRec.active ?? sumRec.running ?? p.running, runningFallback)),
    machinesIdle: Math.max(0, asNum(sumRec.idle ?? p.idle, idleFallback)),
    machinesIssue: Math.max(0, asNum(sumRec.issue ?? sumRec.maintenance ?? p.maintenance, issueFallback)),
    machinesDisabled: Math.max(0, asNum(sumRec.disabled ?? p.disabled, disabledFallback))
  };
}

export function onTileKeyDown(e: KeyboardEvent, action: () => void) {
  if (e.key === 'Enter' || e.key === ' ') {
    e.preventDefault();
    action();
  }
}

export function segmentedBarStyle(pct: number, colorVar: string): string {
  const clamped = Math.max(0, Math.min(100, Math.round(pct)));
  return `width:${clamped}%;background:repeating-linear-gradient(90deg, ${colorVar} 0px, ${colorVar} 10px, rgba(0,0,0,0.24) 10px, rgba(0,0,0,0.24) 12px)`;
}

export function computeVitalsHealth(tps: number, mspt: number): number {
  const tpsScore = Math.max(0, Math.min(1, tps / 20)) * 65;
  const msptScore = Math.max(0, Math.min(1, (55 - Math.max(0, mspt)) / 50)) * 35;
  return Math.max(0, Math.min(100, Math.round(tpsScore + msptScore)));
}

export function healthBadge(status: string): string {
  if (status === 'healthy') return 'badge b-ok';
  if (status === 'degraded' || status === 'unknown') return 'badge b-warn';
  return 'badge b-err';
}

export interface ComputedDashboardMetrics {
  hasVitals: boolean;
  vitalsStale: boolean;
  tpsVal: number | null;
  msptVal: number | null;
  heapPct: number | null;
  tpsTier: string;
  tpsColorCls: string;
  heapBarColor: string;
  vitalsHealthPct: number | null;
  vitalsHealthColor: string;
  gtHasWireless: boolean;
  gtNetEut: number;
  gtMainText: string;
  questPct: number;
  allExts: VitalsExtensionItem[];
  enabledExtsCount: number;
  faultedExtsCount: number;
  totalExtsCount: number;
  extHealthPct: number;
  reportedNetworks: VitalsNetworkItem[];
  aeNetCounts: AeNetworkCounts;
  aeOnlineNets: number;
  aeOfflineNets: number;
  aeStaleNets: number;
  aeIdleCpus: number;
  selectedNetMeta: { name: string; networkId: string } | undefined;
}

export function deriveDashboardMetrics(input: {
  vitals: VitalsPayload | null;
  vitalsFailed: boolean;
  aeSummary: AeSummary;
  gtSummary: GtSummary;
  questSummary: QuestSummary;
  hello: HelloMessage;
  activeExtIds: Set<string>;
  selectedNetworkId?: string;
  networks?: NetworkDirectoryItem[];
  lang?: UiLang;
}): ComputedDashboardMetrics {
  const {
    vitals,
    vitalsFailed,
    aeSummary,
    gtSummary,
    questSummary,
    hello,
    activeExtIds,
    selectedNetworkId,
    networks,
    lang
  } = input;
  const isEn = lang === 'en';
  const hasVitals = vitals !== null;
  const vitalsStale = hasVitals && vitalsFailed;
  const tpsVal = hasVitals ? vitals.tps : null;
  const msptVal = hasVitals ? vitals.mspt : null;
  const heapPct = hasVitals
    ? Math.min(100, Math.round((vitals.heapUsedMb / Math.max(1, vitals.heapMaxMb)) * 100))
    : null;
  const tpsTier = !hasVitals ? 'tier-warn' : vitals.tps >= 19 ? 'tier-ok' : vitals.tps >= 15 ? 'tier-warn' : 'tier-err';
  const tpsColorCls = !hasVitals ? 'muted' : vitals.tps >= 19 ? 'c-ok' : vitals.tps >= 15 ? 'c-warn' : 'c-err';
  const heapBarColor =
    heapPct === null
      ? 'var(--muted)'
      : heapPct >= 85
        ? 'var(--red)'
        : heapPct >= 70
          ? 'var(--amber)'
          : 'var(--green)';
  const vitalsHealthPct = hasVitals ? computeVitalsHealth(vitals.tps, vitals.mspt) : null;
  const vitalsHealthColor =
    vitalsHealthPct === null
      ? 'var(--muted)'
      : vitalsHealthPct >= 85
        ? 'var(--green)'
        : vitalsHealthPct >= 60
          ? 'var(--amber)'
          : 'var(--red)';

  const gtHasWireless = gtSummary.wirelessAvailable && gtSummary.wirelessEu !== '0';
  const gtNetEut = gtHasWireless ? gtSummary.wirelessDeltaEut : gtSummary.lscInputEut - gtSummary.lscOutputEut;
  const gtMainText = !activeExtIds.has('gt')
    ? isEn
      ? 'Disabled'
      : '未启用'
    : !gtSummary.loaded
      ? '—'
      : gtHasWireless
        ? formatBigEu(gtSummary.wirelessEu, 'EU')
        : gtSummary.lscCount > 0
          ? `LSC ${gtSummary.lscFillPct.toFixed(1)}%`
          : gtSummary.machinesLoaded
            ? `${gtSummary.machinesTotal} ${isEn ? 'Units' : '台机器'}`
            : '—';

  const questPct =
    questSummary.total > 0 ? Math.min(100, Math.round((questSummary.completed / questSummary.total) * 100)) : 0;

  const allExts = vitals?.extensions || hello.extensions || [];
  const enabledExtsCount = allExts.filter((e) => e.state === 'ENABLED').length;
  const faultedExtsCount = allExts.filter(
    (e) => e.state === 'FAULTED' || e.state === 'REJECTED' || e.state === 'TRIPPED'
  ).length;
  const totalExtsCount = allExts.length;
  const extHealthPct = totalExtsCount > 0 ? Math.round((enabledExtsCount / totalExtsCount) * 100) : 0;

  const reportedNetworks = vitals?.networks || [];
  const aeNetCounts = classifyAeNetworks(reportedNetworks, aeSummary.networkEntries);
  const aeOnlineNets = aeNetCounts.online;
  const aeOfflineNets = aeNetCounts.offline;
  const aeStaleNets = aeNetCounts.stale;
  const aeIdleCpus = Math.max(0, aeSummary.totalCpus - aeSummary.busyCpus);

  const selectedNetMeta =
    reportedNetworks.find((n) => n.networkId === selectedNetworkId) ||
    (networks || []).find((n) => n.networkId === selectedNetworkId);

  return {
    hasVitals,
    vitalsStale,
    tpsVal,
    msptVal,
    heapPct,
    tpsTier,
    tpsColorCls,
    heapBarColor,
    vitalsHealthPct,
    vitalsHealthColor,
    gtHasWireless,
    gtNetEut,
    gtMainText,
    questPct,
    allExts,
    enabledExtsCount,
    faultedExtsCount,
    totalExtsCount,
    extHealthPct,
    reportedNetworks,
    aeNetCounts,
    aeOnlineNets,
    aeOfflineNets,
    aeStaleNets,
    aeIdleCpus,
    selectedNetMeta
  };
}
