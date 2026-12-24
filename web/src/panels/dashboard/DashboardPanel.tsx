import { useEffect, useRef, useState } from 'preact/hooks';
import {
  AreaSparkline,
  CapsuleBarChart,
  CapsuleBarItem,
  IsometricFactoryHero,
  MilestoneStage,
  MilestoneTrack,
  RingDonut,
  RingDonutSegment,
  SemiGauge
} from '../../components/BentoCharts';
import { socket } from '../../core/GridDeckSocket';
import { formatCompact, formatCompactBig, formatDuration, formatTime } from '../../core/format';
import { labelExtName, labelExtState, labelNetStatus, t, tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import {
  DashboardStyleId,
  DashboardWidgetConfig,
  DEFAULT_DASHBOARD_WIDGETS,
  THEME_PRESETS,
  UiPrefs
} from '../../core/uiPrefs';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';

interface VitalsPayload {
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
  networks?: Array<{
    networkId: string;
    sourceExt: string;
    name: string;
    owner: string;
    status: string;
    stale: boolean;
    evidence?: Record<string, unknown>;
  }>;
  extensions?: Array<{ id: string; name: string; state: string; version: string }>;
}

interface ActiveCpuJob {
  cpuName: string;
  outputName: string;
  remaining: number;
  startCount: number;
  suspended: boolean;
}

interface AeListedNet {
  bridgeId: string;
  active?: boolean;
  powered?: boolean;
  entryCount: number;
}

interface AeNetworkCounts {
  online: number;
  offline: number;
  stale: number;
  unknown: number;
  total: number;
}

function classifyAeNetworks(
  reportedNetworks: NonNullable<VitalsPayload['networks']>,
  listedAeNetworks: AeListedNet[]
): AeNetworkCounts {
  const repById = new Map<string, NonNullable<VitalsPayload['networks']>[number]>();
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

interface AeSummary {
  networks: number;
  networkEntries: AeListedNet[];
  entries: number;
  busyCpus: number;
  totalCpus: number;
  activeJobs: ActiveCpuJob[];
}

interface GtSummary {
  loaded: boolean;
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

interface QuestSummary {
  loaded: boolean;
  total: number;
  completed: number;
  unclaimed: number;
  chapters: number;
}

interface RecipeSummary {
  loaded: boolean;
  totalRecipes: number;
  catCount: number;
  building: boolean;
  status: string;
}

interface DashboardAlertItem {
  id: string;
  ts: number;
  severity: 'info' | 'warn' | 'error';
  title: string;
  message: string;
  acked: boolean;
}

interface AlertsSummary {
  loaded: boolean;
  unackedCount: number;
  total: number;
  recent: DashboardAlertItem[];
}

interface PlayersSummary {
  loaded: boolean;
  onlineCount: number;
  maxPlayers: number;
  names: string[];
}

interface FleetSummary {
  rtsAnchors: number;
  vehiclesTotal: number;
}

interface TelemetryHistory {
  labels: string[];
  tpsHistory: number[];
  msptHistory: number[];
  heapHistory: number[];
  powerNetHistory: number[];
}

type TrendMetricKey = 'mspt' | 'tps' | 'heap' | 'power';

interface DashboardProps extends PanelProps {
  widgets: DashboardWidgetConfig[];
  onChangeWidgets: (next: DashboardWidgetConfig[]) => void;
  prefs?: UiPrefs;
  onUpdatePrefs?: (next: UiPrefs) => void;
}

interface WidgetCatalogDef {
  type: DashboardWidgetConfig['type'];
  labelZh: string;
  labelEn: string;
  icon: string;
  accentVar: string;
  defaultSpan: 1 | 2 | 3;
}

const WIDGET_CATALOG: WidgetCatalogDef[] = [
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

interface QuickLaunchDef {
  navId: string;
  extId: string;
  icon: string;
  colorVar: string;
  subZh: string;
  subEn: string;
  labelZh: string;
  labelEn: string;
}

const QUICK_LAUNCH_TILES: QuickLaunchDef[] = [
  { navId: 'storage', extId: 'ae', icon: 'storage', colorVar: '--gt-ev', subZh: '物品与流体', subEn: 'Items & Fluids', labelZh: 'AE 存储终端', labelEn: 'AE Storage' },
  { navId: 'ordering', extId: 'ae', icon: 'ordering', colorVar: '--gt-iv', subZh: '自动合成下单', subEn: 'Auto Crafting', labelZh: 'AE 自动下单', labelEn: 'AE Ordering' },
  { navId: 'patterns', extId: 'ae', icon: 'patterns', colorVar: '--gt-zpm', subZh: '3×3 与处理样板', subEn: '3×3 & Process', labelZh: '样板工作台', labelEn: 'Pattern Bench' },
  { navId: 'recipes', extId: 'recipe', icon: 'recipes', colorVar: '--gt-mv', subZh: '查合成与用途', subEn: 'Crafts & Uses', labelZh: 'NEI 配方库', labelEn: 'NEI Recipes' },
  { navId: 'quests', extId: 'quest', icon: 'quests', colorVar: '--gt-hv', subZh: '主线任务进度', subEn: 'Quest Progress', labelZh: '任务书', labelEn: 'Questbook' },
  { navId: 'power', extId: 'gt', icon: 'power', colorVar: '--gt-uhv', subZh: '无线 EU 与机器', subEn: 'Wireless EU', labelZh: 'GT 电力监控', labelEn: 'GT Power' },
  { navId: 'rts', extId: 'rts', icon: 'rts', colorVar: '--gt-uv', subZh: '俯视 3D 沙盘', subEn: '3D Tactical Map', labelZh: '3D 指挥沙盘', labelEn: '3D RTS Map' },
  { navId: 'chat', extId: 'social', icon: 'chat', colorVar: '--gt-luv', subZh: '游戏互通与截图', subEn: 'In-Game & Media', labelZh: '聊天与截图', labelEn: 'Chat & Media' }
];

const HISTORY_LIMIT = 16;

function fmtUptime(sec: number, isEn: boolean): string {
  if (isEn) {
    return formatDuration(sec);
  }
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = Math.floor(sec % 60);
  return h > 0 ? `${h}时${m}分` : `${m}分${s}秒`;
}

function formatNumRate(val: number, unit = 'EU/t', signed = false): string {
  if (!Number.isFinite(val) || val === 0) return `0 ${unit}`;
  const prefix = signed && val > 0 ? '+' : '';
  return `${prefix}${formatCompact(val)} ${unit}`;
}

function formatBigEu(raw: string | number | undefined, unit = 'EU'): string {
  if (raw === null || raw === undefined) return `0 ${unit}`;
  return `${formatCompactBig(raw)} ${unit}`;
}

function calcBigPct(storedRaw: string, capRaw: string, fallbackPct: number): number {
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

function normalizeSeverity(raw: unknown): 'info' | 'warn' | 'error' {
  const s = asStr(raw, 'warn').toLowerCase().trim();
  if (s === 'error' || s === 'critical' || s === 'crit' || s === 'high') return 'error';
  if (s === 'info' || s === 'low' || s === 'notice') return 'info';
  return 'warn';
}

function parseAlertItem(raw: unknown, idx = 0): DashboardAlertItem | null {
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

function parseGtPowerFields(rawPayload: unknown) {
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

function parseGtMachineCounts(rawPayload: unknown) {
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

function onTileKeyDown(e: KeyboardEvent, action: () => void) {
  if (e.key === 'Enter' || e.key === ' ') {
    e.preventDefault();
    action();
  }
}

function segmentedBarStyle(pct: number, colorVar: string): string {
  const clamped = Math.max(0, Math.min(100, Math.round(pct)));
  return `width:${clamped}%;background:repeating-linear-gradient(90deg, ${colorVar} 0px, ${colorVar} 10px, rgba(0,0,0,0.24) 10px, rgba(0,0,0,0.24) 12px)`;
}

function computeVitalsHealth(tps: number, mspt: number): number {
  const tpsScore = Math.max(0, Math.min(1, tps / 20)) * 65;
  const msptScore = Math.max(0, Math.min(1, (55 - Math.max(0, mspt)) / 50)) * 35;
  return Math.max(0, Math.min(100, Math.round(tpsScore + msptScore)));
}

export default function DashboardPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  networks,
  onNavigate,
  onSelectNetwork,
  widgets,
  onChangeWidgets,
  prefs,
  onUpdatePrefs
}: DashboardProps) {
  const [vitals, setVitals] = useState<VitalsPayload | null>(null);
  const [vitalsLastOkAt, setVitalsLastOkAt] = useState(0);
  const [vitalsFailed, setVitalsFailed] = useState(false);
  const [aeSummary, setAeSummary] = useState<AeSummary>({
    networks: 0,
    networkEntries: [],
    entries: 0,
    busyCpus: 0,
    totalCpus: 0,
    activeJobs: []
  });
  const [gtSummary, setGtSummary] = useState<GtSummary>({
    loaded: false,
    wirelessAvailable: false,
    wirelessEu: '0',
    wirelessDeltaEut: 0,
    lscCount: 0,
    lscTotalStored: '0',
    lscTotalCapacity: '0',
    lscFillPct: 0,
    lscInputEut: 0,
    lscOutputEut: 0,
    aeAvailable: false,
    aeAvgPowerUsage: 0,
    machinesTotal: 0,
    machinesRunning: 0,
    machinesIdle: 0,
    machinesIssue: 0,
    machinesDisabled: 0
  });
  const [questSummary, setQuestSummary] = useState<QuestSummary>({
    loaded: false,
    total: 0,
    completed: 0,
    unclaimed: 0,
    chapters: 0
  });
  const [recipeSummary, setRecipeSummary] = useState<RecipeSummary>({
    loaded: false,
    totalRecipes: 0,
    catCount: 0,
    building: false,
    status: ''
  });
  const [alertsSummary, setAlertsSummary] = useState<AlertsSummary>({
    loaded: false,
    unackedCount: 0,
    total: 0,
    recent: []
  });
  const [playersSummary, setPlayersSummary] = useState<PlayersSummary>({
    loaded: false,
    onlineCount: 0,
    maxPlayers: 0,
    names: []
  });
  const [fleetSummary, setFleetSummary] = useState<FleetSummary>({
    rtsAnchors: 0,
    vehiclesTotal: 0
  });

  // In-memory rolling telemetry history buffer (last 16 samples, zero extra RPCs)
  const [history, setHistory] = useState<TelemetryHistory>({
    labels: [],
    tpsHistory: [],
    msptHistory: [],
    heapHistory: [],
    powerNetHistory: []
  });
  const [trendMetric, setTrendMetric] = useState<TrendMetricKey>('mspt');
  const [localStyle, setLocalStyle] = useState<DashboardStyleId>('classic');
  const [showWidgetsInBento, setShowWidgetsInBento] = useState(false);

  const [editMode, setEditMode] = useState(false);
  const [showAdd, setShowAdd] = useState(false);
  const [dragId, setDragId] = useState<string | null>(null);
  const [dragOverId, setDragOverId] = useState<string | null>(null);
  const [undoStack, setUndoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [redoStack, setRedoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [loading, setLoading] = useState(false);
  const [lastUpdatedAt, setLastUpdatedAt] = useState(0);
  const [degradedSources, setDegradedSources] = useState<string[]>([]);

  const dashboardStyle: DashboardStyleId = prefs?.dashboardStyle ?? localStyle;
  const isBento = dashboardStyle === 'bento';

  const mountedRef = useRef(true);
  const helloRef = useRef(hello);
  helloRef.current = hello;
  const selectedNetRef = useRef(selectedNetworkId);
  selectedNetRef.current = selectedNetworkId;
  const widgetsRef = useRef(widgets);
  widgetsRef.current = widgets;
  const dashboardStyleRef = useRef<DashboardStyleId>(dashboardStyle);
  dashboardStyleRef.current = dashboardStyle;
  const vitalsRef = useRef<VitalsPayload | null>(vitals);
  vitalsRef.current = vitals;
  const gtSummaryRef = useRef<GtSummary>(gtSummary);
  gtSummaryRef.current = gtSummary;

  const isEn = lang === 'en';
  const effectiveEdit = editMode && !browsingMode;
  const activeExtIds = new Set((hello.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));
  const activeExtSig = Array.from(activeExtIds).sort().join(',');
  const widgetTypeSig = Array.from(new Set(widgets.map((w) => w.type))).sort().join(',');

  const isLightTheme = prefs
    ? prefs.theme === 'custom'
      ? Boolean(prefs.customColors.isLight)
      : Boolean(THEME_PRESETS.find((p) => p.id === prefs.theme)?.palette.isLight)
    : typeof document !== 'undefined' && document.documentElement.getAttribute('data-scheme') === 'light';

  function setDashboardStyle(next: DashboardStyleId) {
    if (prefs && onUpdatePrefs) {
      onUpdatePrefs({ ...prefs, dashboardStyle: next });
    } else {
      setLocalStyle(next);
    }
  }

  function handleToggleCopilot() {
    if (prefs && onUpdatePrefs) {
      onUpdatePrefs({ ...prefs, aiCopilotOpen: !prefs.aiCopilotOpen });
    } else {
      onNavigate?.('ai');
    }
  }

  function getEnabledExtSet(): Set<string> {
    return new Set((helloRef.current.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));
  }

  async function refreshFast(showSpinner = false) {
    if (showSpinner) setLoading(true);
    const degraded: string[] = [];
    const snap: {
      vitals: VitalsPayload | null;
      gtPower: ReturnType<typeof parseGtPowerFields> | null;
    } = { vitals: null, gtPower: null };

    try {
      const extSet = getEnabledExtSet();
      const targetNet = selectedNetRef.current;
      const mountedTypes = new Set(widgetsRef.current.map((w) => w.type));
      const bentoActive = dashboardStyleRef.current === 'bento';

      const needVitals =
        bentoActive ||
        mountedTypes.has('vitals') ||
        mountedTypes.has('networks') ||
        mountedTypes.has('tick_budget');
      const needAeNet = bentoActive || mountedTypes.has('ae_storage') || mountedTypes.has('ae_cpus');
      const needAeCpu = bentoActive || mountedTypes.has('ae_cpus');
      const needGt = bentoActive || mountedTypes.has('gt_power');
      const needAlerts = bentoActive || mountedTypes.has('alerts_live');
      const needPlayers = bentoActive || mountedTypes.has('vitals') || mountedTypes.has('alerts_live');
      const needFleet = bentoActive || mountedTypes.has('rts_fleet');

      const tasks: Array<Promise<void>> = [];

      if (needVitals) {
        tasks.push(
          (async () => {
            try {
              const vRes = await socket.request('platform.vitals', {}, 5000);
              if (mountedRef.current && vRes.payload) {
                snap.vitals = vRes.payload as VitalsPayload;
                setVitals(snap.vitals);
                setVitalsLastOkAt(Date.now());
                setVitalsFailed(false);
              } else if (mountedRef.current) {
                setVitalsFailed(true);
                degraded.push('Vitals');
              }
            } catch (err) {
              console.warn('[Dashboard] platform.vitals failed:', err);
              if (mountedRef.current) setVitalsFailed(true);
              degraded.push('Vitals');
            }
          })()
        );
      }

      if (needAeNet && extSet.has('ae')) {
        tasks.push(
          (async () => {
            try {
              const nRes = await socket.request('ext.ae.networks.list', {}, 5000);
              const p = asRec(nRes.payload);
              const nets: AeListedNet[] = asArr(p.networks).map((n) => {
                const r = asRec(n);
                return {
                  bridgeId: asStr(r.bridgeId),
                  active: r.active === undefined ? undefined : Boolean(r.active),
                  powered: r.powered === undefined ? undefined : Boolean(r.powered),
                  entryCount: asNum(r.entryCount, 0)
                };
              });
              const aeNetworks = nets.length;
              const aeEntries = nets.reduce((acc, n) => acc + n.entryCount, 0);
              let aeBusyCpus = 0;
              let aeTotalCpus = 0;
              const activeJobs: ActiveCpuJob[] = [];

              const targetId = targetNet || nets[0]?.bridgeId;
              if (needAeCpu && targetId) {
                try {
                  const cRes = await socket.request('ext.ae.cpu.status', { payload: { bridgeId: targetId } }, 5000);
                  const cp = asRec(cRes.payload);
                  const cpus = asArr(cp.cpus);
                  aeTotalCpus = cpus.length;
                  for (const rawCpu of cpus) {
                    const c = asRec(rawCpu);
                    if (c.busy) {
                      aeBusyCpus++;
                      if (activeJobs.length < 3) {
                        activeJobs.push({
                          cpuName: asStr(c.name, `CPU #${asNum(c.index, aeBusyCpus)}`),
                          outputName: asStr(c.outputName, tr(lang, '合成任务', 'Crafting job')),
                          remaining: Math.max(0, asNum(c.remaining, 0)),
                          startCount: Math.max(0, asNum(c.startCount ?? c.outputAmount, 0)),
                          suspended: Boolean(c.suspended)
                        });
                      }
                    }
                  }
                } catch (err) {
                  console.warn('[Dashboard] ext.ae.cpu.status failed:', err);
                  degraded.push('AE CPU');
                }
              }
              if (mountedRef.current) {
                setAeSummary((prev) => ({
                  networks: aeNetworks,
                  networkEntries: nets,
                  entries: aeEntries,
                  busyCpus: needAeCpu ? aeBusyCpus : prev.busyCpus,
                  totalCpus: needAeCpu ? aeTotalCpus : prev.totalCpus,
                  activeJobs: needAeCpu ? activeJobs : prev.activeJobs
                }));
              }
            } catch (err) {
              console.warn('[Dashboard] ext.ae.networks.list failed:', err);
              degraded.push('AE');
            }
          })()
        );
      }

      if (needGt && extSet.has('gt')) {
        tasks.push(
          (async () => {
            try {
              const [pRes, mRes] = await Promise.all([
                socket
                  .request('ext.gt.power.snapshot', { payload: targetNet ? { bridgeId: targetNet } : {} }, 5500)
                  .catch((err) => {
                    console.warn('[Dashboard] ext.gt.power.snapshot failed:', err);
                    degraded.push('GT Power');
                    return null;
                  }),
                socket
                  .request('ext.gt.machines.list', { payload: { query: '', status: 'all', onlyMulti: false } }, 5500)
                  .catch((err) => {
                    console.warn('[Dashboard] ext.gt.machines.list failed:', err);
                    degraded.push('GT Units');
                    return null;
                  })
              ]);
              if (!mountedRef.current) return;
              if (pRes) {
                snap.gtPower = parseGtPowerFields(pRes.payload);
              }
              if (pRes || mRes) {
                setGtSummary((prev) => ({
                  ...prev,
                  loaded: true,
                  ...(snap.gtPower ?? {}),
                  ...(mRes ? parseGtMachineCounts(mRes.payload) : {})
                }));
              }
            } catch (err) {
              console.warn('[Dashboard] GT telemetry failed:', err);
              degraded.push('GT');
            }
          })()
        );
      }

      if (needAlerts && extSet.has('alerts')) {
        tasks.push(
          (async () => {
            try {
              const res = await socket.request(
                'ext.alerts.history.list',
                { payload: { severity: 'all', onlyUnacked: false, query: '', limit: 6 } },
                5000
              );
              const p = asRec(res.payload);
              const recent = asArr(p.items ?? p.history ?? p.alerts)
                .map((it, i) => parseAlertItem(it, i))
                .filter((it): it is DashboardAlertItem => it !== null)
                .slice(0, 6);
              const unackedCount =
                p.unackedCount !== undefined
                  ? Math.max(0, Math.round(asNum(p.unackedCount, 0)))
                  : recent.filter((x) => !x.acked).length;
              const total = Math.max(recent.length, Math.round(asNum(p.total, recent.length)));
              if (mountedRef.current) {
                setAlertsSummary({ loaded: true, unackedCount, total, recent });
              }
            } catch (err) {
              console.warn('[Dashboard] ext.alerts.history.list failed:', err);
              degraded.push('Alerts');
            }
          })()
        );
      }

      if (needPlayers && extSet.has('social')) {
        tasks.push(
          (async () => {
            try {
              const res = await socket.request('ext.social.players.list', { payload: {} }, 5000);
              const p = asRec(res.payload);
              const list = asArr(p.players ?? p.list);
              const names = list
                .map((item) => asStr(asRec(item).name ?? asRec(item).username ?? asRec(item).player, '').trim())
                .filter(Boolean);
              const onlineCount = Math.max(0, Math.round(asNum(p.onlineCount, names.length)));
              const maxPlayers = Math.max(0, Math.round(asNum(p.maxPlayers, 0)));
              if (mountedRef.current) {
                setPlayersSummary({ loaded: true, onlineCount, maxPlayers, names });
              }
            } catch (err) {
              console.warn('[Dashboard] ext.social.players.list failed:', err);
              degraded.push('Players');
            }
          })()
        );
      }

      if (needFleet && (extSet.has('rts') || extSet.has('vehicle'))) {
        tasks.push(
          (async () => {
            let rtsAnchors = 0;
            let vehiclesTotal = 0;
            if (extSet.has('rts')) {
              try {
                const rRes = await socket.request('ext.rts.nodes.list', { payload: {} }, 5000);
                const rp = asRec(rRes.payload);
                rtsAnchors = asArr(rp.nodes ?? rp.anchors).length;
              } catch (err) {
                console.warn('[Dashboard] ext.rts.nodes.list failed:', err);
                degraded.push('RTS');
              }
            }
            if (extSet.has('vehicle')) {
              try {
                const fRes = await socket.request('ext.vehicle.fleet.list', { payload: {} }, 5000);
                const fp = asRec(fRes.payload);
                vehiclesTotal = asArr(fp.drones ?? fp.vehicles).length;
              } catch (err) {
                console.warn('[Dashboard] ext.vehicle.fleet.list failed:', err);
                degraded.push('Vehicle');
              }
            }
            if (mountedRef.current) {
              setFleetSummary({ rtsAnchors, vehiclesTotal });
            }
          })()
        );
      }

      await Promise.all(tasks);
      if (mountedRef.current) {
        const now = Date.now();
        setDegradedSources(degraded);
        if (degraded.length < tasks.length) {
          setLastUpdatedAt(now);
        }

        // Only append to rolling history when THIS poll tick returned fresh vitals (D1: never append stale cached samples)
        const vSnap = snap.vitals;
        if (vSnap) {
          const gtSnap = snap.gtPower ?? gtSummaryRef.current;
          const tpsSample = Number(Math.max(0, Math.min(20, vSnap.tps)).toFixed(2));
          const msptSample = Number(Math.max(0, vSnap.mspt).toFixed(2));
          const heapSample = Math.min(
            100,
            Math.max(0, Math.round((vSnap.heapUsedMb / Math.max(1, vSnap.heapMaxMb)) * 100))
          );
          const powerSample =
            gtSnap.wirelessAvailable && gtSnap.wirelessEu !== '0'
              ? gtSnap.wirelessDeltaEut
              : gtSnap.lscInputEut - gtSnap.lscOutputEut;
          const sampleLabel = formatTime(now);

          setHistory((prev) => ({
            labels: [...prev.labels, sampleLabel].slice(-HISTORY_LIMIT),
            tpsHistory: [...prev.tpsHistory, tpsSample].slice(-HISTORY_LIMIT),
            msptHistory: [...prev.msptHistory, msptSample].slice(-HISTORY_LIMIT),
            heapHistory: [...prev.heapHistory, heapSample].slice(-HISTORY_LIMIT),
            powerNetHistory: [...prev.powerNetHistory, powerSample].slice(-HISTORY_LIMIT)
          }));
        }
      }
    } finally {
      if (showSpinner && mountedRef.current) setLoading(false);
    }
  }

  // Heavy metadata fetches (BetterQuesting lines + NEI recipe index meta) run ONLY on mount & manual refresh
  async function refreshHeavy() {
    const extSet = getEnabledExtSet();
    const targetNet = selectedNetRef.current;

    const questTask = (async () => {
      if (!extSet.has('quest')) return;
      try {
        const res = await socket.request(
          'ext.quest.lines.list',
          { payload: targetNet ? { bridgeId: targetNet } : {} },
          8000
        );
        const p = asRec(res.payload);
        const lines = asArr(p.lines ?? p.questLines ?? p.chapters ?? p.items);
        let total = 0;
        let completed = 0;
        let unclaimed = 0;
        for (const item of lines) {
          const r = asRec(item);
          total += Math.max(0, asNum(r.totalCount ?? r.total ?? r.questCount, 0));
          completed += Math.max(0, asNum(r.completedCount ?? r.completed ?? r.doneCount, 0));
          unclaimed += Math.max(0, asNum(r.unclaimedCount ?? r.unclaimed, 0));
        }
        if (mountedRef.current) {
          setQuestSummary({
            loaded: true,
            total,
            completed,
            unclaimed,
            chapters: lines.length
          });
        }
      } catch (err) {
        console.warn('[Dashboard] ext.quest.lines.list failed:', err);
      }
    })();

    const recipeTask = (async () => {
      if (!extSet.has('recipe')) return;
      try {
        const res = await socket.request('ext.recipe.meta', { payload: {} }, 8000);
        const p = asRec(res.payload);
        const totalRecipes = Math.max(0, asNum(p.totalRecipes ?? p.total ?? p.recipeCount, 0));
        const rawCats = p.categories ?? p.categoryCounts ?? p.maps;
        const catCount = Array.isArray(rawCats)
          ? rawCats.length
          : rawCats && typeof rawCats === 'object'
            ? Object.keys(rawCats as Record<string, unknown>).length
            : 0;
        const status = asStr(p.status, totalRecipes > 0 ? 'ready' : 'empty');
        const building = asBool(p.building ?? p.indexing ?? p.rebuilding, status === 'building');
        if (mountedRef.current) {
          setRecipeSummary({
            loaded: true,
            totalRecipes,
            catCount,
            building,
            status
          });
        }
      } catch (err) {
        console.warn('[Dashboard] ext.recipe.meta failed:', err);
      }
    })();

    await Promise.all([questTask, recipeTask]);
  }

  async function handleManualRefresh() {
    setLoading(true);
    try {
      await Promise.all([refreshFast(false), refreshHeavy()]);
    } finally {
      if (mountedRef.current) setLoading(false);
    }
  }

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  // Lightweight 6s visibility- & socket-aware telemetry polling
  usePolling(() => refreshFast(false), 6000, { socket, enabled: true, immediate: true });

  // Refresh immediately when selected network, active extensions, mounted widgets, or dashboard style change
  const prevDepSigRef = useRef('');
  useEffect(() => {
    const depSig = `${selectedNetworkId || ''}|${activeExtSig}|${widgetTypeSig}|${dashboardStyle}`;
    if (prevDepSigRef.current && prevDepSigRef.current !== depSig && socket.isOpen) {
      void refreshFast(false);
    }
    prevDepSigRef.current = depSig;
  }, [selectedNetworkId, activeExtSig, widgetTypeSig, dashboardStyle]);

  // Heavy fetches (quest lines + NEI recipe meta) strictly on mount / extension activation (NOT on timer)
  useEffect(() => {
    if (socket.isOpen) {
      void refreshHeavy();
    }
    const offStatus = socket.onStatus((status) => {
      if (status === 'open') {
        void refreshHeavy();
      }
    });
    return () => offStatus();
  }, [activeExtSig]);

  // Instant UI update when a live alert event arrives over WebSocket
  useEffect(() => {
    const offText = socket.onText((msg) => {
      if (!mountedRef.current || msg.type !== 'ext.alerts.alert.fired') return;
      const p = asRec(msg.payload);
      const rawAlert = p.alert && typeof p.alert === 'object' ? p.alert : p;
      const parsed = parseAlertItem(rawAlert);
      if (!parsed) return;
      const srvUnacked = typeof p.unackedCount === 'number' && Number.isFinite(p.unackedCount) ? p.unackedCount : undefined;
      setAlertsSummary((prev) => {
        const deduped = [parsed, ...prev.recent.filter((a) => a.id !== parsed.id)].slice(0, 6);
        return {
          loaded: true,
          unackedCount: srvUnacked !== undefined ? Math.max(0, Math.round(srvUnacked)) : prev.unackedCount + (parsed.acked ? 0 : 1),
          total: prev.total + 1,
          recent: deduped
        };
      });
    });
    return () => offText();
  }, []);

  function commitWidgets(next: DashboardWidgetConfig[]) {
    setUndoStack((prev) => [...prev.slice(-14), widgets]);
    setRedoStack([]);
    onChangeWidgets(next);
  }

  function undo() {
    if (undoStack.length === 0) return;
    const prev = undoStack[undoStack.length - 1];
    setUndoStack((s) => s.slice(0, -1));
    setRedoStack((r) => [...r, widgets]);
    onChangeWidgets(prev);
  }

  function redo() {
    if (redoStack.length === 0) return;
    const next = redoStack[redoStack.length - 1];
    setRedoStack((r) => r.slice(0, -1));
    setUndoStack((u) => [...u, widgets]);
    onChangeWidgets(next);
  }

  function addWidget(type: DashboardWidgetConfig['type']) {
    const def = WIDGET_CATALOG.find((c) => c.type === type);
    const id = `w-${type}-${Date.now().toString(36)}`;
    commitWidgets([
      ...widgets,
      {
        id,
        type,
        span: def ? def.defaultSpan : 1,
        noteText: type === 'quick_note' ? (isEn ? 'Base production notes…' : '在此记录 GTNH 基地产线待办…') : undefined
      }
    ]);
    setShowAdd(false);
  }

  function removeWidget(id: string) {
    commitWidgets(widgets.filter((w) => w.id !== id));
  }

  function cycleSpan(id: string) {
    commitWidgets(
      widgets.map((w) => (w.id === id ? { ...w, span: w.span === 3 ? 1 : ((w.span + 1) as 1 | 2 | 3) } : w))
    );
  }

  function toggleLock(id: string) {
    commitWidgets(widgets.map((w) => (w.id === id ? { ...w, locked: !w.locked } : w)));
  }

  function updateNote(id: string, text: string) {
    onChangeWidgets(widgets.map((w) => (w.id === id ? { ...w, noteText: text } : w)));
  }

  function onDropOn(targetId: string) {
    setDragOverId(null);
    if (!dragId || dragId === targetId) {
      setDragId(null);
      return;
    }
    const fromIdx = widgets.findIndex((w) => w.id === dragId);
    const toIdx = widgets.findIndex((w) => w.id === targetId);
    if (fromIdx < 0 || toIdx < 0) {
      setDragId(null);
      return;
    }
    if (widgets[fromIdx].locked || widgets[toIdx].locked) {
      setDragId(null);
      return;
    }
    const copy = widgets.slice();
    const [moved] = copy.splice(fromIdx, 1);
    copy.splice(toIdx, 0, moved);
    commitWidgets(copy);
    setDragId(null);
  }

  function healthBadge(status: string) {
    if (status === 'healthy') return 'badge b-ok';
    if (status === 'degraded' || status === 'unknown') return 'badge b-warn';
    return 'badge b-err';
  }

  // Computed metrics shared by Classic & Bento views (D1: never fabricate healthy defaults when vitals are absent)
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
          : `${gtSummary.machinesTotal} ${isEn ? 'Units' : '台机器'}`;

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

  const tile1Click = () => {
    if (hello.user.op && onNavigate) {
      onNavigate('admin', { adminTab: 'diagnostics' });
    } else {
      void handleManualRefresh();
    }
  };
  const tile2Click = () => onNavigate?.('storage');
  const tile3Click = () => {
    if (!gtHasWireless && gtSummary.lscCount === 0 && gtSummary.machinesTotal > 0) {
      onNavigate?.('gt');
    } else {
      onNavigate?.('power');
    }
  };
  const tile4Click = () => onNavigate?.('quests');
  const tile5Click = () => onNavigate?.('recipes');
  const tile6Click = () => onNavigate?.(alertsSummary.unackedCount > 0 ? 'alerts' : 'chat');

  function renderWidgetBody(w: DashboardWidgetConfig) {
    if (w.type === 'vitals') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-4">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">TPS</div>
              <div class={`gd-kpi-val ${tpsColorCls}`}>{tpsVal !== null ? tpsVal.toFixed(1) : '—'}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">MSPT</div>
              <div
                class={`gd-kpi-val ${
                  msptVal === null ? 'muted' : msptVal < 35 ? 'c-ok' : msptVal < 48 ? 'c-warn' : 'c-err'
                }`}
              >
                {msptVal !== null ? (
                  <>
                    {msptVal.toFixed(1)}
                    <span class="gd-kpi-unit">ms</span>
                  </>
                ) : (
                  '—'
                )}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Sessions' : '在线会话'}</div>
              <div class="gd-kpi-val">{hasVitals ? vitals.activeSessions : '—'}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Uptime' : '运行时长'}</div>
              <div class="gd-kpi-val" style="font-size:1.21rem">
                {hasVitals ? fmtUptime(vitals.uptimeSeconds, isEn) : '—'}
              </div>
            </div>
          </div>
          <div style="margin-top:11px">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <span class="muted">
                {isEn ? 'JVM Heap' : 'JVM 堆内存'}
                {vitalsStale && vitalsLastOkAt > 0
                  ? tr(lang, ` · 已过期 (${formatTime(vitalsLastOkAt)})`, ` · Stale (${formatTime(vitalsLastOkAt)})`)
                  : ''}
              </span>
              <span class="mono-sm" style="color:var(--text)">
                {hasVitals && heapPct !== null ? `${vitals.heapUsedMb} / ${vitals.heapMaxMb} MB (${heapPct}%)` : '—'}
              </span>
            </div>
            <div class="ae-progress-track">
              <div class="ae-progress-fill" style={segmentedBarStyle(heapPct ?? 0, heapBarColor)} />
            </div>
          </div>
        </div>
      );
    }

    if (w.type === 'networks') {
      const nets = vitals?.networks || [];
      return (
        <div>
          {nets.length === 0 ? (
            <div class="gd-kpi-mini muted">
              {isEn
                ? 'No active AE/RTS networks reported yet. Place an AE Bridge or RTS Node in loaded chunks.'
                : '暂未发现活跃网络。请在常加载区块放置 AE 中枢或 RTS 节点。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:6px">
              {nets.map((n) => (
                <div
                  key={n.networkId}
                  class={`gd-list-row ${selectedNetworkId === n.networkId ? 'selected' : ''}`}
                  style="cursor:pointer"
                  onClick={() => onSelectNetwork?.(n.networkId)}
                >
                  <div style="min-width:0;overflow:hidden">
                    <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {n.name}
                    </div>
                    <div class="muted mono-sm" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {n.sourceExt ? `${isEn ? n.sourceExt.toUpperCase() : labelExtName(lang, n.sourceExt)} · ` : ''}
                      {n.networkId}
                    </div>
                  </div>
                  <span class={healthBadge(n.status)}>{labelNetStatus(lang, n.status)}</span>
                </div>
              ))}
            </div>
          )}
          {activeExtIds.has('ae') && (
            <div class="row" style="margin-top:9px">
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('topology')}>
                {t(lang, 'nav.topology')}
              </button>
            </div>
          )}
        </div>
      );
    }

    if (w.type === 'gt_power') {
      if (!activeExtIds.has('gt')) {
        return (
          <div class="gd-kpi-mini muted">
            {isEn ? 'GT extension is currently disabled.' : 'GT5U 扩展当前未启用。'}
          </div>
        );
      }
      const netLscEut = gtSummary.lscInputEut - gtSummary.lscOutputEut;
      const lscBarColor =
        gtSummary.lscFillPct < 20 ? 'var(--red)' : gtSummary.lscFillPct < 50 ? 'var(--amber)' : 'var(--gt-mv)';
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{gtHasWireless ? (isEn ? 'Wireless EU' : '无线电网 EU') : isEn ? 'LSC Stored' : 'LSC 储电'}</div>
              <div class="gd-kpi-val" style="font-size:1.14rem;color:var(--gt-hv)">
                {gtHasWireless ? formatBigEu(gtSummary.wirelessEu, 'EU') : formatBigEu(gtSummary.lscTotalStored, 'EU')}
              </div>
              <div class="mono-sm" style={`font-size:0.85rem;margin-top:2px;color:${(gtHasWireless ? gtSummary.wirelessDeltaEut : netLscEut) >= 0 ? 'var(--green)' : 'var(--red)'}`}>
                {formatNumRate(gtHasWireless ? gtSummary.wirelessDeltaEut : netLscEut, 'EU/t', true)}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'LSC Charge' : 'LSC 储电率'}</div>
              <div class={`gd-kpi-val ${gtSummary.lscFillPct < 20 && gtSummary.lscCount > 0 ? 'c-err' : 'c-accent'}`} style="font-size:1.14rem">
                {gtSummary.lscCount > 0 ? `${gtSummary.lscFillPct.toFixed(1)}%` : '—'}
              </div>
              <div class="ae-progress-track" style="height:5px;margin-top:5px">
                <div
                  class="ae-progress-fill"
                  style={segmentedBarStyle(gtSummary.lscCount > 0 ? gtSummary.lscFillPct : 0, lscBarColor)}
                />
              </div>
            </div>
          </div>

          <div class="row" style="gap:5px;margin-top:9px">
            <span class="badge b-ok">
              {isEn ? 'Run' : '运行'} {gtSummary.machinesRunning}
            </span>
            <span class={`badge ${gtSummary.machinesIssue > 0 ? 'b-err' : ''}`}>
              {isEn ? 'Issue' : '异常'} {gtSummary.machinesIssue}
            </span>
            <span class="badge">
              {isEn ? 'Idle' : '待机'} {gtSummary.machinesIdle}
            </span>
            {gtSummary.machinesDisabled > 0 && (
              <span class="badge b-warn">
                {isEn ? 'Off' : '停机'} {gtSummary.machinesDisabled}
              </span>
            )}
          </div>

          <div class="row" style="margin-top:9px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('power')}>
              {t(lang, 'nav.power')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('gt')}>
              {t(lang, 'nav.gt')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'ae_storage') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'AE Bridges' : '在线 AE 网络'}</div>
              <div class="gd-kpi-val c-cyan">{aeOnlineNets}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Indexed Types' : '已索引种类'}</div>
              <div class="gd-kpi-val">{formatCompact(aeSummary.entries)}</div>
            </div>
          </div>
          {gtSummary.aeAvailable && gtSummary.aeAvgPowerUsage > 0 && (
            <div class="row" style="justify-content:space-between;margin-top:8px">
              <span class="muted">{isEn ? 'AE Grid Draw' : 'AE 电网功耗'}</span>
              <span class="mono-sm c-cyan">{formatNumRate(gtSummary.aeAvgPowerUsage, 'AE/t')}</span>
            </div>
          )}
          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('storage')}>
              {t(lang, 'nav.storage')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('fluids')}>
              {t(lang, 'nav.fluids')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('patterns')}>
              {t(lang, 'nav.patterns')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'ae_cpus') {
      const cpuPct =
        aeSummary.totalCpus > 0 ? Math.min(100, Math.round((aeSummary.busyCpus / aeSummary.totalCpus) * 100)) : 0;
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Busy CPUs' : '繁忙 CPU'}</div>
              <div class="gd-kpi-val c-cyan">{aeSummary.busyCpus}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Total CPUs' : '总 CPU 数'}</div>
              <div class="gd-kpi-val">{aeSummary.totalCpus}</div>
            </div>
          </div>

          <div style="margin-top:9px">
            <div class="row" style="justify-content:space-between;margin-bottom:3px">
              <span class="muted">{isEn ? 'Utilization' : '合成占用率'}</span>
              <span class="mono-sm">{cpuPct}%</span>
            </div>
            <div class="ae-progress-track" style="height:6px">
              <div
                class="ae-progress-fill"
                style={segmentedBarStyle(cpuPct, cpuPct >= 90 ? 'var(--amber)' : 'var(--cyan)')}
              />
            </div>
          </div>

          {aeSummary.activeJobs.length > 0 && (
            <div style="display:flex;flex-direction:column;gap:4px;margin-top:8px">
              {aeSummary.activeJobs.slice(0, 2).map((job, idx) => (
                <div key={`${job.cpuName}-${idx}`} class="gd-list-row" style="padding:5px 8px">
                  <span style="font-size:0.88rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;min-width:0">
                    {job.outputName}
                  </span>
                  <span class={`badge ${job.suspended ? 'b-warn' : 'b-info'}`}>
                    {job.suspended ? (isEn ? 'Paused' : '暂停') : `×${formatCompact(job.remaining || job.startCount)}`}
                  </span>
                </div>
              ))}
            </div>
          )}

          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('cpus')}>
              {t(lang, 'nav.cpus')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('ordering')}>
              {t(lang, 'nav.ordering')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'alerts_live') {
      if (!activeExtIds.has('alerts')) {
        return (
          <div class="gd-kpi-mini muted">
            {isEn ? 'Alerts extension is currently disabled.' : '告警中心扩展当前未启用。'}
          </div>
        );
      }
      return (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <div class="row" style="gap:5px">
              <span class={`badge ${alertsSummary.unackedCount > 0 ? 'b-err' : 'b-ok'}`}>
                {alertsSummary.unackedCount > 0
                  ? isEn
                    ? `${alertsSummary.unackedCount} Unacked`
                    : `${alertsSummary.unackedCount} 未确认`
                  : isEn
                    ? 'All Clear'
                    : '全部正常'}
              </span>
              <span class="muted mono-sm">
                {isEn ? `Total ${alertsSummary.total}` : `共 ${alertsSummary.total} 条`}
              </span>
            </div>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('alerts')}>
              {t(lang, 'nav.alerts')}
            </button>
          </div>

          {alertsSummary.recent.length === 0 ? (
            <div class="gd-kpi-mini muted" style="border-left:3px solid var(--green)">
              {isEn ? 'No recent alert events. Base telemetry nominal.' : '暂无告警记录，基地运行指标正常。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:5px">
              {alertsSummary.recent.slice(0, 4).map((a) => {
                const borderCol =
                  a.severity === 'error' ? 'var(--red)' : a.severity === 'warn' ? 'var(--amber)' : 'var(--cyan)';
                const sevCls = a.severity === 'error' ? 'b-err' : a.severity === 'warn' ? 'b-warn' : 'b-info';
                return (
                  <div
                    key={a.id}
                    class="gd-list-row"
                    style={`padding:6px 8px;border-left:3px solid ${borderCol};cursor:pointer;opacity:${a.acked ? '0.72' : '1'}`}
                    onClick={() => onNavigate?.('alerts')}
                  >
                    <div style="min-width:0;overflow:hidden;flex:1">
                      <div style="font-size:0.88rem;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                        {a.title}
                      </div>
                      {a.message && (
                        <div class="muted" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {a.message}
                        </div>
                      )}
                    </div>
                    <div style="display:flex;flex-direction:column;align-items:flex-end;gap:2px;flex-shrink:0">
                      <span class={`badge ${sevCls}`} style="font-size:0.85rem;padding:1px 5px">
                        {isEn
                          ? a.severity.toUpperCase()
                          : a.severity === 'error'
                            ? '严重'
                            : a.severity === 'warn'
                              ? '警告'
                              : '提示'}
                      </span>
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {formatTime(a.ts)}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      );
    }

    if (w.type === 'rts_fleet') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'RTS Anchors' : 'RTS 视野锚点'}</div>
              <div class="gd-kpi-val c-ok">{fleetSummary.rtsAnchors}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Active Fleet' : '在线无人机/载具'}</div>
              <div class="gd-kpi-val c-cyan">{fleetSummary.vehiclesTotal}</div>
            </div>
          </div>
          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs primary" onClick={() => onNavigate?.('rts')}>
              {t(lang, 'nav.rts')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('vehicles')}>
              {t(lang, 'nav.vehicles')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'tick_budget') {
      const exts = vitals?.extensions || hello.extensions || [];
      const tickMs = vitals?.lastTickUsedMs ?? 0;
      const budgetPct = Math.min(100, Math.round((tickMs / 10) * 100));
      return (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <span class="muted">
              {isEn ? 'GridDeck Tick Cost' : 'GridDeck 调度耗时'}:{' '}
              <strong style="color:var(--cyan)">{tickMs.toFixed(2)} ms</strong> ·{' '}
              {isEn ? 'Queue' : '队列'}: <strong>{vitals?.queueDepth ?? 0}</strong> ·{' '}
              {isEn ? 'This Tick' : '本 Tick 任务'}: <strong>{vitals?.tasksThisTick ?? 0}</strong> ·{' '}
              {isEn ? 'Subs' : '订阅'}: <strong>{vitals?.totalSubscriptions ?? 0}</strong>
            </span>
            {hello.user.op && (
              <button
                type="button"
                class="btn btn-xs"
                onClick={() => onNavigate?.('admin', { adminTab: 'diagnostics' })}
              >
                {isEn ? 'Open Diagnostics' : '进入性能诊断'}
              </button>
            )}
          </div>
          <div class="ae-progress-track" style="height:5px;margin-bottom:9px">
            <div
              class="ae-progress-fill"
              style={segmentedBarStyle(budgetPct, tickMs > 6 ? 'var(--red)' : tickMs > 3 ? 'var(--amber)' : 'var(--cyan)')}
            />
          </div>
          <div class="row" style="gap:5px">
            {exts.map((e) => (
              <span
                key={e.id}
                class={`badge ${
                  e.state === 'ENABLED'
                    ? 'b-ok'
                    : e.state === 'DISABLED'
                      ? ''
                      : e.state === 'FAULTED' || e.state === 'REJECTED' || e.state === 'TRIPPED'
                        ? 'b-err'
                        : 'b-warn'
                }`}
              >
                {isEn ? e.id : labelExtName(lang, e.id, e.name)} · {labelExtState(lang, e.state)}
              </span>
            ))}
          </div>
        </div>
      );
    }

    return (
      <div>
        <textarea
          class="gd-note-area"
          rows={4}
          readOnly={browsingMode}
          value={w.noteText || ''}
          placeholder={isEn ? 'Write GTNH production tasks, maintenance notes…' : '记录 GTNH 产线维护与扩张计划…'}
          onInput={(e) => updateNote(w.id, (e.target as HTMLTextAreaElement).value)}
        />
        {browsingMode && (
          <div class="muted" style="font-size:0.85rem;margin-top:4px">
            {isEn ? 'Read-only in Browsing Mode' : '浏览模式下便签仅可读'}
          </div>
        )}
      </div>
    );
  }

  function renderViewSwitcher() {
    return (
      <div class="gd-seg" role="group" aria-label={tr(lang, '仪表盘视图切换', 'Dashboard View Switcher')}>
        <button
          type="button"
          class={`gd-seg-btn ${isBento ? 'active' : ''}`}
          onClick={() => setDashboardStyle('bento')}
        >
          {tr(lang, 'Bento 驾驶舱', 'Bento')}
        </button>
        <button
          type="button"
          class={`gd-seg-btn ${!isBento ? 'active' : ''}`}
          onClick={() => setDashboardStyle('classic')}
        >
          {tr(lang, '经典卡片', 'Classic')}
        </button>
      </div>
    );
  }

  function renderEditControls() {
    if (browsingMode) return null;
    return (
      <>
        <button
          type="button"
          class={`btn ${effectiveEdit ? 'accent' : ''}`}
          onClick={() => {
            const nextEdit = !editMode;
            setEditMode(nextEdit);
            setShowAdd(false);
            if (nextEdit && isBento) {
              setShowWidgetsInBento(true);
            }
          }}
        >
          {effectiveEdit ? t(lang, 'dash.doneEdit') : t(lang, 'dash.edit')}
        </button>
        {effectiveEdit && (
          <>
            <button type="button" class="btn" onClick={() => setShowAdd((v) => !v)}>
              + {t(lang, 'dash.addWidget')}
            </button>
            <button type="button" class="btn" disabled={undoStack.length === 0} onClick={undo}>
              {isEn ? 'Undo' : '撤销'}
            </button>
            <button type="button" class="btn" disabled={redoStack.length === 0} onClick={redo}>
              {isEn ? 'Redo' : '重做'}
            </button>
            <button
              type="button"
              class="btn"
              onClick={() => commitWidgets(DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w })))}
            >
              {t(lang, 'dash.reset')}
            </button>
          </>
        )}
      </>
    );
  }

  function renderAddWidgetCard() {
    if (!effectiveEdit || !showAdd) return null;
    return (
      <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent)">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <strong>{isEn ? 'Add Dashboard Widget (9 Modular Types)' : '选择要添加的仪表盘模块（共 9 种）'}</strong>
          <button type="button" class="btn btn-xs" onClick={() => setShowAdd(false)}>
            ×
          </button>
        </div>
        <div class="row" style="gap:6px">
          {WIDGET_CATALOG.map((item) => (
            <button key={item.type} type="button" class="btn" onClick={() => addWidget(item.type)}>
              <span style={`color:var(${item.accentVar});display:inline-flex`}>
                <Icon name={item.icon} size={13} />
              </span>
              <span>+ {isEn ? item.labelEn : item.labelZh}</span>
              <span class="muted mono-sm" style="font-size:0.85rem">
                {item.defaultSpan}x
              </span>
            </button>
          ))}
        </div>
      </div>
    );
  }

  function renderModularWidgetGrid() {
    return (
      <div class="gd-dash-grid">
        {widgets.map((w) => {
          const def = WIDGET_CATALOG.find((c) => c.type === w.type);
          const title = def ? (isEn ? def.labelEn : def.labelZh) : w.type;
          const isDropTarget = effectiveEdit && dragOverId === w.id && dragId !== w.id && !w.locked;
          return (
            <section
              key={w.id}
              class={`card gd-widget span-${w.span} ${effectiveEdit ? 'editable' : ''} ${w.locked ? 'locked' : ''}`}
              style={`min-width:0;${isDropTarget ? 'border-color:var(--cyan);box-shadow:0 0 0 1px var(--cyan)' : ''}`}
              draggable={effectiveEdit && !w.locked}
              onDragStart={() => setDragId(w.id)}
              onDragEnd={() => {
                setDragId(null);
                setDragOverId(null);
              }}
              onDragOver={(e) => {
                if (effectiveEdit) {
                  e.preventDefault();
                  if (!w.locked && dragOverId !== w.id) setDragOverId(w.id);
                }
              }}
              onDragLeave={() => {
                if (dragOverId === w.id) setDragOverId(null);
              }}
              onDrop={() => onDropOn(w.id)}
            >
              <div class="gd-widget-hdr">
                <div class="row" style="gap:6px;min-width:0">
                  {effectiveEdit && !w.locked && (
                    <span class="muted" style="cursor:grab;user-select:none">
                      ⋮⋮
                    </span>
                  )}
                  {def && (
                    <span style={`color:var(${def.accentVar});display:inline-flex`}>
                      <Icon name={def.icon} size={15} />
                    </span>
                  )}
                  <h3 style="margin:0;font-size:1rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                    {title}
                  </h3>
                  {w.locked && (
                    <span class="badge" style="font-size:0.85rem">
                      {isEn ? 'Locked' : '已锁定'}
                    </span>
                  )}
                </div>
                {effectiveEdit && (
                  <div class="row" style="gap:4px;flex-shrink:0">
                    <button
                      type="button"
                      class="btn btn-xs"
                      title={isEn ? 'Cycle column span (1x/2x/3x)' : '切换跨列宽度 (1x/2x/3x)'}
                      onClick={() => cycleSpan(w.id)}
                    >
                      {w.span}x
                    </button>
                    <button
                      type="button"
                      class="btn btn-xs"
                      title={isEn ? 'Lock / Unlock' : '锁定 / 解锁'}
                      onClick={() => toggleLock(w.id)}
                    >
                      {w.locked ? '🔓' : '🔒'}
                    </button>
                    <button
                      type="button"
                      class="btn btn-xs danger"
                      title={isEn ? 'Remove widget' : '移除组件'}
                      onClick={() => removeWidget(w.id)}
                    >
                      ×
                    </button>
                  </div>
                )}
              </div>
              {renderWidgetBody(w)}
            </section>
          );
        })}
      </div>
    );
  }

  // ============================================================================
  // Bento Visual Cockpit View (`prefs.dashboardStyle === 'bento'`)
  // ============================================================================
  if (isBento) {
    const msptSeries = history.msptHistory;
    const tpsSeries = history.tpsHistory;
    const heapSeries = history.heapHistory;
    const powerSeries = history.powerNetHistory.length > 0 ? history.powerNetHistory : gtSummary.loaded ? [gtNetEut] : [];
    const seriesLabels =
      history.labels.length > 0 ? history.labels : [lastUpdatedAt > 0 ? formatTime(lastUpdatedAt) : '--:--'];

    const msptColor =
      msptVal === null ? 'var(--muted)' : msptVal < 35 ? 'var(--green)' : msptVal < 48 ? 'var(--amber)' : 'var(--red)';

    // AE2 Donut segments: Online / Offline / Stale networks + Busy / Idle CPUs (D3: each network counted once)
    const aeDonutSegments: RingDonutSegment[] = [
      { label: tr(lang, '在线网络', 'Online Nets'), value: aeOnlineNets, color: 'var(--cyan)' },
      { label: tr(lang, '离线网络', 'Offline Nets'), value: aeOfflineNets, color: 'var(--red)' },
      ...(aeStaleNets > 0
        ? [{ label: tr(lang, '过期网络', 'Stale Nets'), value: aeStaleNets, color: 'var(--amber)' }]
        : []),
      { label: tr(lang, '繁忙 CPU', 'Busy CPUs'), value: aeSummary.busyCpus, color: 'var(--accent)' },
      { label: tr(lang, '空闲 CPU', 'Idle CPUs'), value: aeIdleCpus, color: 'var(--green)' }
    ];

    // GT5U Machine capsule bars
    const gtMachineBars: CapsuleBarItem[] = [
      {
        label: tr(lang, '运行', 'Run'),
        value: gtSummary.machinesRunning,
        active: gtSummary.machinesRunning > 0 && gtSummary.machinesIssue === 0,
        color: 'var(--green)',
        tooltip: `${tr(lang, '运行中机器', 'Running')}: ${gtSummary.machinesRunning}`
      },
      {
        label: tr(lang, '待机', 'Idle'),
        value: gtSummary.machinesIdle,
        color: 'var(--cyan)',
        tooltip: `${tr(lang, '待机机器', 'Idle')}: ${gtSummary.machinesIdle}`
      },
      {
        label: tr(lang, '异常', 'Issue'),
        value: gtSummary.machinesIssue,
        active: gtSummary.machinesIssue > 0,
        color: 'var(--red)',
        tooltip: `${tr(lang, '异常/待维护', 'Issue')}: ${gtSummary.machinesIssue}`
      },
      {
        label: tr(lang, '停机', 'Off'),
        value: gtSummary.machinesDisabled,
        color: 'var(--amber)',
        tooltip: `${tr(lang, '停机/关闭', 'Stopped')}: ${gtSummary.machinesDisabled}`
      }
    ];

    // Base Milestones stages
    const recipeReadyPct = !activeExtIds.has('recipe')
      ? 0
      : recipeSummary.building
        ? 55
        : recipeSummary.totalRecipes > 0
          ? 100
          : recipeSummary.loaded
            ? 15
            : 0;
    const fleetCount = fleetSummary.rtsAnchors + fleetSummary.vehiclesTotal;
    const fleetPct =
      !activeExtIds.has('rts') && !activeExtIds.has('vehicle')
        ? 0
        : fleetCount > 0
          ? Math.min(100, 35 + fleetCount * 15)
          : 20;

    const milestoneStages: MilestoneStage[] = [
      {
        id: 'quest',
        label: tr(lang, 'BetterQuesting 主线进度', 'BetterQuesting Progress'),
        percent: activeExtIds.has('quest') ? questPct : 0,
        status: !activeExtIds.has('quest')
          ? 'pending'
          : questSummary.unclaimed > 0
            ? 'warn'
            : questPct >= 100
              ? 'done'
              : 'active',
        meta: !activeExtIds.has('quest')
          ? tr(lang, '未启用', 'Off')
          : questSummary.loaded
            ? `${questSummary.completed}/${questSummary.total}`
            : '…'
      },
      {
        id: 'recipe',
        label: tr(lang, 'NEI 配方索引库', 'NEI Recipe Index'),
        percent: recipeReadyPct,
        status: !activeExtIds.has('recipe')
          ? 'pending'
          : recipeSummary.building
            ? 'warn'
            : recipeSummary.totalRecipes > 0
              ? 'done'
              : 'pending',
        meta: !activeExtIds.has('recipe')
          ? tr(lang, '未启用', 'Off')
          : recipeSummary.loaded
            ? `${formatCompact(recipeSummary.totalRecipes)}`
            : '…'
      },
      {
        id: 'ext',
        label: tr(lang, '扩展生态健康度', 'Active Extensions'),
        percent: extHealthPct,
        status: faultedExtsCount > 0 ? 'warn' : enabledExtsCount > 0 ? 'done' : 'pending',
        meta: `${enabledExtsCount}/${totalExtsCount}`
      },
      {
        id: 'fleet',
        label: tr(lang, 'RTS 视野与载具编队', 'RTS & Vehicle Fleet'),
        percent: fleetPct,
        status: fleetCount > 0 ? 'active' : 'pending',
        meta: `${fleetSummary.rtsAnchors} RTS · ${fleetSummary.vehiclesTotal} ${tr(lang, '载具', 'Units')}`
      }
    ];

    // Wide trend card metric configuration
    const activeTrend: {
      values: number[];
      color: string;
      unit: string;
      headline: string;
      sub: string;
    } =
      trendMetric === 'tps'
        ? {
            values: tpsSeries,
            color:
              tpsVal === null ? 'var(--muted)' : tpsVal >= 19 ? 'var(--green)' : tpsVal >= 15 ? 'var(--amber)' : 'var(--red)',
            unit: 'TPS',
            headline: tpsVal !== null ? `${tpsVal.toFixed(2)} TPS` : tr(lang, '暂无数据', 'No Data'),
            sub: tr(lang, '目标 20.0 TPS · 最近 16 次遥测采样', 'Target 20.0 TPS · Last 16 live samples')
          }
        : trendMetric === 'heap'
          ? {
              values: heapSeries,
              color: heapBarColor,
              unit: '%',
              headline:
                hasVitals && heapPct !== null
                  ? `${vitals.heapUsedMb} / ${vitals.heapMaxMb} MB (${heapPct}%)`
                  : tr(lang, '暂无数据', 'No Data'),
              sub: tr(lang, 'JVM 堆内存占用率实时轨迹', 'Live JVM heap occupancy trajectory')
            }
          : trendMetric === 'power'
            ? {
                values: powerSeries,
                color: gtSummary.loaded ? (gtNetEut >= 0 ? 'var(--green)' : 'var(--red)') : 'var(--muted)',
                unit: 'EU/t',
                headline: gtSummary.loaded ? formatNumRate(gtNetEut, 'EU/t', true) : tr(lang, '暂无数据', 'No Data'),
                sub: tr(lang, 'GT5U 无线电网 / LSC 净功率变化率', 'GT5U wireless / LSC net power delta')
              }
            : {
                values: msptSeries,
                color: msptColor,
                unit: 'ms',
                headline: msptVal !== null ? `${msptVal.toFixed(2)} ms` : tr(lang, '暂无数据', 'No Data'),
                sub: tr(lang, '50 ms 单 Tick 预算内越低越流畅', 'Lower is smoother within 50 ms tick budget')
              };

    // Stacked tick-budget & subsystem breakdown bars (all scaled 0..100%)
    const tickMs = hasVitals ? vitals.lastTickUsedMs : 0;
    const msptNum = msptVal ?? 0;
    const heapNum = heapPct ?? 0;
    const worldTickPct = hasVitals ? Math.min(100, Math.round((Math.max(0, msptNum - tickMs) / 50) * 100)) : 0;
    const gdTickPct = hasVitals ? Math.min(100, Math.round((tickMs / 50) * 100)) : 0;
    const cpuUtilPct =
      aeSummary.totalCpus > 0 ? Math.min(100, Math.round((aeSummary.busyCpus / aeSummary.totalCpus) * 100)) : 0;
    const gtRunPct =
      gtSummary.machinesTotal > 0
        ? Math.min(100, Math.round((gtSummary.machinesRunning / gtSummary.machinesTotal) * 100))
        : 0;
    const gtIssuePct =
      gtSummary.machinesTotal > 0
        ? Math.min(100, Math.round((gtSummary.machinesIssue / gtSummary.machinesTotal) * 100))
        : 0;
    const tasksLoadPct = hasVitals ? Math.min(100, vitals.tasksThisTick * 6) : 0;
    const queueBacklogPct = hasVitals ? Math.min(100, vitals.queueDepth * 6) : 0;
    const extFaultPct = totalExtsCount > 0 ? Math.round((faultedExtsCount / totalExtsCount) * 100) : 0;

    const subsystemBars: CapsuleBarItem[] = [
      {
        label: 'Tick',
        value: worldTickPct,
        secondary: gdTickPct,
        active: hasVitals && worldTickPct + gdTickPct >= 75,
        color: msptColor,
        tooltip: hasVitals
          ? `World ${Math.max(0, msptNum - tickMs).toFixed(1)} ms + GridDeck ${tickMs.toFixed(2)} ms / 50 ms`
          : tr(lang, 'Tick 数据未知', 'Tick telemetry unavailable')
      },
      {
        label: 'Heap',
        value: heapNum,
        active: hasVitals && heapNum >= 80,
        color: heapBarColor,
        tooltip: hasVitals
          ? `${tr(lang, 'JVM 堆内存', 'JVM Heap')}: ${heapNum}%`
          : tr(lang, '堆内存数据未知', 'Heap telemetry unavailable')
      },
      {
        label: 'CPU',
        value: cpuUtilPct,
        color: 'var(--accent)',
        tooltip: `${tr(lang, 'AE 合成 CPU 占用', 'AE CPU Utilization')}: ${aeSummary.busyCpus}/${aeSummary.totalCpus} (${cpuUtilPct}%)`
      },
      {
        label: 'GT',
        value: gtRunPct,
        secondary: gtIssuePct,
        active: gtIssuePct > 0,
        color: 'var(--green)',
        tooltip: `${tr(lang, 'GT 运行/异常', 'GT Run/Issue')}: ${gtSummary.machinesRunning}/${gtSummary.machinesIssue} (${gtSummary.machinesTotal})`
      },
      {
        label: 'EXT',
        value: extHealthPct,
        secondary: extFaultPct,
        color: 'var(--cyan)',
        tooltip: `${tr(lang, '扩展启用/异常', 'EXT Enabled/Fault')}: ${enabledExtsCount}/${faultedExtsCount} (${totalExtsCount})`
      },
      {
        label: 'Queue',
        value: tasksLoadPct,
        secondary: queueBacklogPct,
        color: 'var(--indigo)',
        tooltip: `${tr(lang, '本 Tick 任务', 'Tick Tasks')}: ${vitals?.tasksThisTick ?? 0} + ${tr(lang, '排队', 'Queue')}: ${vitals?.queueDepth ?? 0}`
      }
    ];

    const bentoQuickPills = [
      { navId: 'storage', extId: 'ae', icon: 'storage', labelZh: 'AE 终端', labelEn: 'AE Terminal' },
      { navId: 'rts', extId: 'rts', icon: 'rts', labelZh: '3D 沙盘', labelEn: '3D RTS' },
      { navId: 'power', extId: 'gt', icon: 'power', labelZh: 'GT 电力', labelEn: 'GT Power' },
      { navId: 'recipes', extId: 'recipe', icon: 'recipes', labelZh: 'NEI 配方', labelEn: 'Recipes' },
      { navId: 'quests', extId: 'quest', icon: 'quests', labelZh: '任务书', labelEn: 'Quests' },
      { navId: 'chat', extId: 'social', icon: 'chat', labelZh: '聊天互通', labelEn: 'Chat' },
      { navId: 'patterns', extId: 'ae', icon: 'patterns', labelZh: '样板台', labelEn: 'Patterns' },
      { navId: 'ordering', extId: 'ae', icon: 'ordering', labelZh: '自动下单', labelEn: 'Order' }
    ];

    return (
      <div class="gd-bento-root" style="min-width:0;max-width:100%">
        {/* ---- Bento Hero Banner (Adapts to Industrial Smart Hub Light / Spatial Glass / Obsidian / Charcoal / Aurora) ---- */}
        <section class="gd-bento-hero">
          {isLightTheme && (
            <div class="gd-bento-hero-bg" aria-hidden="true">
              <IsometricFactoryHero isLight={true} />
            </div>
          )}

          <div class="gd-bento-hero-content">
            <div class="gd-page-title" style="margin-bottom:4px">
              <Icon name="dashboard" size={19} />
              <span>
                {isLightTheme
                  ? tr(lang, '工业智能中枢 · 基地驾驶舱', 'Industrial Smart Hub · Cockpit')
                  : tr(lang, '基地总览 · Bento 视觉驾驶舱', 'Base Command · Bento Cockpit')}
              </span>
              <span class="gd-live-dot" title={isEn ? 'Live 6s Telemetry' : '6 秒实时遥测'} />
              {lastUpdatedAt > 0 && (
                <span class="badge" style="font-size:0.8rem">
                  {formatTime(lastUpdatedAt)}
                </span>
              )}
              {degradedSources.length > 0 && (
                <span
                  class="badge b-warn"
                  style="font-size:0.8rem"
                  title={tr(
                    lang,
                    `部分数据源读取异常：${degradedSources.join(', ')}`,
                    `Partial telemetry degraded: ${degradedSources.join(', ')}`
                  )}
                >
                  {tr(lang, `降级 ${degradedSources.length}`, `Degraded ${degradedSources.length}`)}
                </span>
              )}
            </div>

            <div class="muted" style="margin-bottom:10px">
              {tr(
                lang,
                '实时汇聚 TPS/MSPT、AE2 物流与合成、GT5U 电力机器与主线里程碑，所有图表基于 6 秒增量遥测自动演化。',
                'Live telemetry across TPS/MSPT, AE2 storage & crafting, GT5U power & machines, and base milestones.'
              )}
            </div>

            <div class="gd-bento-pill-row">
              <button
                type="button"
                class="gd-bento-pill"
                style="cursor:pointer"
                onClick={() => onNavigate?.('topology')}
                title={tr(lang, '查看网络拓扑', 'Open Network Topology')}
              >
                <span style="color:var(--cyan);display:inline-flex">
                  <Icon name="topology" size={12} />
                </span>
                <span>
                  {selectedNetMeta
                    ? selectedNetMeta.name
                    : tr(lang, `全局网络 (${aeOnlineNets} 在线)`, `All Networks (${aeOnlineNets} online)`)}
                </span>
              </button>
              <span class="gd-bento-pill">
                <span style="color:var(--accent);display:inline-flex">
                  <Icon name="activity" size={12} />
                </span>
                <span>
                  {tr(lang, '运行', 'Up')} {fmtUptime(vitals?.uptimeSeconds ?? 0, isEn)}
                </span>
              </span>
              <span class="gd-bento-pill">
                <span style="color:var(--green);display:inline-flex">
                  <Icon name="users" size={12} />
                </span>
                <span>
                  {playersSummary.onlineCount}
                  {playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}{' '}
                  {tr(lang, '在线', 'Online')}
                </span>
              </span>
              {alertsSummary.unackedCount > 0 && (
                <button
                  type="button"
                  class="badge b-err"
                  style="cursor:pointer"
                  onClick={() => onNavigate?.('alerts')}
                >
                  <Icon name="alerts" size={12} />
                  <span>
                    {alertsSummary.unackedCount} {tr(lang, '条未确认告警', 'Unacked Alerts')}
                  </span>
                </button>
              )}
            </div>
          </div>

          <div class="row" style="position:relative;z-index:1;gap:7px;align-items:center;flex-shrink:0">
            {renderViewSwitcher()}
            {renderEditControls()}
            <button type="button" class="btn" disabled={loading} onClick={handleManualRefresh}>
              <Icon name="refresh" size={13} />
              <span>{t(lang, 'dash.refresh')}</span>
            </button>
            <button
              type="button"
              class={`btn ${prefs?.aiCopilotOpen ? 'accent' : ''}`}
              onClick={handleToggleCopilot}
              title={tr(lang, '展开或收起右侧 AI 副驾驶', 'Toggle right AI Copilot drawer')}
            >
              <Icon name="ai" size={13} />
              <span>{tr(lang, 'AI 副驾驶', 'AI Copilot')}</span>
            </button>
          </div>
        </section>

        {renderAddWidgetCard()}

        {/* ---- Row 1: 4 High-Impact Bento KPI & Visual Cards (12-col responsive grid) ---- */}
        <div class="gd-bento-grid">
          {/* Bento Card 1: TPS & MSPT Vitals */}
          <article class="gd-bento-card span-3">
            <div class="gd-bento-card-hdr">
              <div class="gd-bento-card-title">
                <span style={`color:${vitalsHealthColor};display:inline-flex`}>
                  <Icon name="activity" size={15} />
                </span>
                <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {tr(lang, 'TPS & MSPT 生命体征', 'TPS & MSPT Vitals')}
                </span>
              </div>
              <button
                type="button"
                class={`badge ${
                  !hasVitals
                    ? vitalsFailed
                      ? 'b-warn'
                      : ''
                    : vitalsStale
                      ? 'b-warn'
                      : vitalsHealthPct! >= 85
                        ? 'b-ok'
                        : vitalsHealthPct! >= 60
                          ? 'b-warn'
                          : 'b-err'
                }`}
                style="cursor:pointer"
                onClick={tile1Click}
                title={
                  vitalsStale && vitalsLastOkAt > 0
                    ? tr(
                        lang,
                        `最近刷新失败，显示上次成功采样 (${formatTime(vitalsLastOkAt)})`,
                        `Latest poll failed; showing last OK sample (${formatTime(vitalsLastOkAt)})`
                      )
                    : hello.user.op
                      ? tr(lang, '进入性能诊断', 'Open Diagnostics')
                      : tr(lang, '刷新遥测', 'Refresh Vitals')
                }
              >
                {!hasVitals
                  ? vitalsFailed
                    ? tr(lang, '暂无数据', 'No Data')
                    : tr(lang, '采样中', 'Loading')
                  : vitalsStale
                    ? tr(lang, `已过期 ${formatTime(vitalsLastOkAt)}`, `Stale ${formatTime(vitalsLastOkAt)}`)
                    : vitalsHealthPct! >= 85
                      ? tr(lang, '流畅', 'Healthy')
                      : vitalsHealthPct! >= 60
                        ? tr(lang, '波动', 'Fair')
                        : tr(lang, '过载', 'Heavy')}
              </button>
            </div>

            <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
              <div style="min-width:0">
                <div class={`gd-bento-kpi-xl ${tpsColorCls}`}>
                  {tpsVal !== null ? (
                    <>
                      {tpsVal.toFixed(1)}
                      <span class="gd-kpi-unit" style="font-size:0.86rem">
                        TPS
                      </span>
                    </>
                  ) : (
                    '—'
                  )}
                </div>
                <div class="muted mono-sm" style="margin-top:4px;font-size:0.84rem">
                  {hasVitals && msptVal !== null && heapPct !== null
                    ? `${msptVal.toFixed(1)} ms · ${tr(lang, '堆', 'Heap')} ${heapPct}%`
                    : vitalsFailed
                      ? tr(lang, '遥测暂无数据', 'Telemetry unavailable')
                      : tr(lang, '等待遥测采样…', 'Waiting for sample…')}
                </div>
                <div class="muted" style="font-size:0.8rem;margin-top:2px">
                  {hasVitals ? `${vitals.heapUsedMb} / ${vitals.heapMaxMb} MB` : '—'}
                </div>
              </div>
              <SemiGauge
                percent={vitalsHealthPct ?? 0}
                valueText={vitalsHealthPct !== null ? `${vitalsHealthPct}%` : '—'}
                label={tr(lang, '健康度', 'Health')}
                color={vitalsHealthColor}
                size={112}
              />
            </div>

            <div style="margin-top:auto">
              <div class="row" style="justify-content:space-between;margin-bottom:2px">
                <span class="muted" style="font-size:0.78rem">
                  {tr(lang, '近期 MSPT 脉搏', 'Recent MSPT Pulse')}
                </span>
                <span class="mono-sm" style="font-size:0.78rem;color:var(--muted)">
                  {history.msptHistory.length}/{HISTORY_LIMIT}
                </span>
              </div>
              <AreaSparkline values={msptSeries} labels={seriesLabels} color={msptColor} height={64} unit="ms" />
            </div>
          </article>

          {/* Bento Card 2: AE2 Storage & Crafting Network */}
          <article
            class="gd-bento-card span-3"
            style="cursor:pointer"
            role="button"
            tabIndex={0}
            title={tr(lang, '点击前往 AE 存储终端', 'Click to open AE Storage Terminal')}
            onClick={tile2Click}
            onKeyDown={(e) => onTileKeyDown(e, tile2Click)}
          >
            <div class="gd-bento-card-hdr">
              <div class="gd-bento-card-title">
                <span style="color:var(--gt-ev);display:inline-flex">
                  <Icon name="storage" size={15} />
                </span>
                <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {tr(lang, 'AE2 存储与合成网络', 'AE2 Storage & Crafting')}
                </span>
              </div>
              <span class="badge b-info">
                {aeSummary.busyCpus}/{aeSummary.totalCpus} CPU
              </span>
            </div>

            <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex:1">
              <RingDonut
                segments={activeExtIds.has('ae') ? aeDonutSegments : []}
                centerValue={activeExtIds.has('ae') ? formatCompact(aeSummary.entries) : '—'}
                centerLabel={tr(lang, '物品/流体', 'Items')}
                size={120}
                strokeWidth={13}
              />
              <div style="display:flex;flex-direction:column;gap:5px;flex:1;min-width:0">
                <div class="row" style="justify-content:space-between;font-size:0.84rem">
                  <span class="row" style="gap:5px">
                    <span style="width:8px;height:8px;border-radius:99px;background:var(--cyan);display:inline-block" />
                    <span class="muted">{tr(lang, '在线网络', 'Online Net')}</span>
                  </span>
                  <strong class="mono-sm">{aeOnlineNets}</strong>
                </div>
                <div class="row" style="justify-content:space-between;font-size:0.84rem">
                  <span class="row" style="gap:5px">
                    <span style="width:8px;height:8px;border-radius:99px;background:var(--red);display:inline-block" />
                    <span class="muted">{tr(lang, '离线网络', 'Offline')}</span>
                  </span>
                  <strong class="mono-sm">{aeOfflineNets}</strong>
                </div>
                {aeStaleNets > 0 && (
                  <div class="row" style="justify-content:space-between;font-size:0.84rem">
                    <span class="row" style="gap:5px">
                      <span style="width:8px;height:8px;border-radius:99px;background:var(--amber);display:inline-block" />
                      <span class="muted">{tr(lang, '过期网络', 'Stale')}</span>
                    </span>
                    <strong class="mono-sm">{aeStaleNets}</strong>
                  </div>
                )}
                <div class="row" style="justify-content:space-between;font-size:0.84rem">
                  <span class="row" style="gap:5px">
                    <span style="width:8px;height:8px;border-radius:99px;background:var(--accent);display:inline-block" />
                    <span class="muted">{tr(lang, '繁忙 CPU', 'Busy CPU')}</span>
                  </span>
                  <strong class="mono-sm">{aeSummary.busyCpus}</strong>
                </div>
                <div class="row" style="justify-content:space-between;font-size:0.84rem">
                  <span class="row" style="gap:5px">
                    <span style="width:8px;height:8px;border-radius:99px;background:var(--green);display:inline-block" />
                    <span class="muted">{tr(lang, '空闲 CPU', 'Idle CPU')}</span>
                  </span>
                  <strong class="mono-sm">{aeIdleCpus}</strong>
                </div>
                {gtSummary.aeAvailable && gtSummary.aeAvgPowerUsage > 0 && (
                  <div class="muted mono-sm" style="font-size:0.78rem;padding-top:2px;border-top:1px dashed var(--border)">
                    {formatNumRate(gtSummary.aeAvgPowerUsage, 'AE/t')}
                  </div>
                )}
              </div>
            </div>

            <div class="row" style="gap:5px;margin-top:auto" onClick={(e) => e.stopPropagation()}>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('storage')}>
                {tr(lang, '存储终端', 'Storage')}
              </button>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('cpus')}>
                {tr(lang, '合成 CPU', 'CPUs')}
              </button>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('ordering')}>
                {tr(lang, '下单', 'Order')}
              </button>
            </div>
          </article>

          {/* Bento Card 3: GT5U Power & Machines */}
          <article class="gd-bento-card span-3">
            <div class="gd-bento-card-hdr">
              <div class="gd-bento-card-title">
                <span style="color:var(--gt-mv);display:inline-flex">
                  <Icon name="power" size={15} />
                </span>
                <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {tr(lang, 'GT5U 电力与机器状态', 'GT5U Power & Machines')}
                </span>
              </div>
              {gtSummary.machinesIssue > 0 ? (
                <button
                  type="button"
                  class="badge b-err"
                  style="cursor:pointer"
                  onClick={() => onNavigate?.('gt')}
                >
                  {tr(lang, `异常 ${gtSummary.machinesIssue}`, `Issue ${gtSummary.machinesIssue}`)}
                </button>
              ) : (
                <span class="badge b-ok">
                  {gtSummary.lscCount > 0
                    ? `LSC ${gtSummary.lscFillPct.toFixed(0)}%`
                    : `${gtSummary.machinesRunning}/${gtSummary.machinesTotal}`}
                </span>
              )}
            </div>

            <div style="display:flex;align-items:baseline;justify-content:space-between;gap:8px;flex-wrap:wrap">
              <div
                class="gd-bento-kpi-xl"
                style={`font-size:1.58rem;cursor:pointer;${gtHasWireless ? 'color:var(--gt-hv)' : ''}`}
                onClick={tile3Click}
              >
                {gtMainText}
              </div>
              {activeExtIds.has('gt') && gtSummary.loaded && (
                <span
                  class="mono-sm"
                  style={`font-size:0.84rem;font-weight:700;color:${gtNetEut >= 0 ? 'var(--green)' : 'var(--red)'}`}
                >
                  {formatNumRate(gtNetEut, 'EU/t', true)}
                </span>
              )}
            </div>

            <div style="flex:1;display:flex;align-items:center">
              <CapsuleBarChart items={gtMachineBars} height={102} highlightColor="var(--accent)" />
            </div>

            <div class="row" style="gap:5px;margin-top:auto">
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('power')}>
                {t(lang, 'nav.power')}
              </button>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('gt')}>
                {t(lang, 'nav.gt')}
              </button>
              <span class="muted mono-sm" style="margin-left:auto;font-size:0.8rem">
                {tr(lang, `共 ${gtSummary.machinesTotal} 台`, `${gtSummary.machinesTotal} units`)}
              </span>
            </div>
          </article>

          {/* Bento Card 4: Quests & Base Milestones */}
          <article class="gd-bento-card span-3">
            <div class="gd-bento-card-hdr">
              <div class="gd-bento-card-title">
                <span style="color:var(--gt-zpm);display:inline-flex">
                  <Icon name="quests" size={15} />
                </span>
                <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {tr(lang, '任务进度与基地里程碑', 'Quests & Base Milestones')}
                </span>
              </div>
              {questSummary.unclaimed > 0 ? (
                <button
                  type="button"
                  class="badge b-warn"
                  style="cursor:pointer"
                  onClick={tile4Click}
                >
                  {tr(lang, `待领奖 ${questSummary.unclaimed}`, `Claim ${questSummary.unclaimed}`)}
                </button>
              ) : (
                <span class="badge b-ok">
                  {enabledExtsCount}/{totalExtsCount} EXT
                </span>
              )}
            </div>

            <div style="flex:1;display:flex;flex-direction:column;justify-content:center">
              <MilestoneTrack stages={milestoneStages} compact={true} />
            </div>

            <div class="row" style="gap:5px;margin-top:auto">
              <button type="button" class="btn btn-xs" onClick={tile4Click}>
                {t(lang, 'nav.quests')}
              </button>
              <button type="button" class="btn btn-xs" onClick={tile5Click}>
                {t(lang, 'nav.recipes')}
              </button>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('rts')}>
                {tr(lang, '3D 沙盘', 'RTS')}
              </button>
            </div>
          </article>
        </div>

        {/* ---- Row 2: Live Trend & Telemetry Bento Grid (7-col Wide + 5-col Side) ---- */}
        <div class="gd-bento-grid">
          {/* Wide Card: Server Tick & Memory Trend + Tick-Budget Breakdown */}
          <article class="gd-bento-card span-7">
            <div class="gd-bento-card-hdr" style="flex-wrap:wrap">
              <div>
                <div class="gd-bento-card-title" style="color:var(--text);font-size:0.98rem">
                  <span style="color:var(--cyan);display:inline-flex">
                    <Icon name="terminal" size={15} />
                  </span>
                  <span>{tr(lang, '服务器 Tick 与内存趋势', 'Server Tick & Memory Trend')}</span>
                </div>
                <div class="muted" style="font-size:0.82rem;margin-top:2px">
                  {activeTrend.sub}
                </div>
              </div>

              <div class="gd-seg">
                {([
                  ['mspt', 'MSPT', 'MSPT'],
                  ['tps', 'TPS', 'TPS'],
                  ['heap', '堆内存', 'Heap'],
                  ['power', '净电力', 'Power']
                ] as Array<[TrendMetricKey, string, string]>).map(([key, zh, en]) => (
                  <button
                    key={key}
                    type="button"
                    class={`gd-seg-btn ${trendMetric === key ? 'active' : ''}`}
                    onClick={() => setTrendMetric(key)}
                  >
                    {isEn ? en : zh}
                  </button>
                ))}
              </div>
            </div>

            <div class="row" style="justify-content:space-between;align-items:baseline">
              <div class="gd-bento-kpi-xl" style={`color:${activeTrend.color};font-size:1.52rem`}>
                {activeTrend.headline}
              </div>
              <span class="muted mono-sm" style="font-size:0.82rem">
                {tr(lang, 'GridDeck 耗时', 'GD Tick')}: <strong>{tickMs.toFixed(2)} ms</strong> ·{' '}
                {tr(lang, '队列', 'Q')}: <strong>{vitals?.queueDepth ?? 0}</strong> ·{' '}
                {tr(lang, '订阅', 'Subs')}: <strong>{vitals?.totalSubscriptions ?? 0}</strong>
              </span>
            </div>

            <AreaSparkline
              values={activeTrend.values}
              labels={seriesLabels}
              color={activeTrend.color}
              height={134}
              showAxes={true}
              unit={activeTrend.unit}
            />

            <div style="border-top:1px solid var(--border);padding-top:10px">
              <div class="row" style="justify-content:space-between;margin-bottom:4px">
                <span style="font-size:0.86rem;font-weight:600">
                  {tr(lang, '实时 Tick 预算与子系统负载分布 (%)', 'Live Tick-Budget & Subsystem Load (%)')}
                </span>
                {hello.user.op && (
                  <button
                    type="button"
                    class="btn btn-xs"
                    onClick={() => onNavigate?.('admin', { adminTab: 'diagnostics' })}
                  >
                    {tr(lang, '性能诊断', 'Diagnostics')}
                  </button>
                )}
              </div>
              <CapsuleBarChart
                items={subsystemBars}
                height={96}
                highlightColor="var(--accent)"
                stacked={true}
              />
            </div>
          </article>

          {/* Side Card: Recent Alerts & Vivid Status Strips + Quick Launch */}
          <article class="gd-bento-card span-5">
            <div class="gd-bento-card-hdr">
              <div class="gd-bento-card-title" style="color:var(--text);font-size:0.98rem">
                <span style="color:var(--accent);display:inline-flex">
                  <Icon name="alerts" size={15} />
                </span>
                <span>{tr(lang, '实时告警与快捷指挥', 'Recent Alerts & Quick Launch')}</span>
              </div>
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('alerts')}>
                {tr(lang, '告警中心', 'All Alerts')}
              </button>
            </div>

            {/* Vivid Status Strips (Ref 6d973f-style green / amber / red indicator strips) */}
            <div style="display:flex;flex-direction:column;gap:7px">
              <div
                class="gd-status-strip"
                role="button"
                tabIndex={0}
                onClick={tile1Click}
                onKeyDown={(e) => onTileKeyDown(e, tile1Click)}
                style={`margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid ${
                  !hasVitals || vitalsStale
                    ? 'var(--amber)'
                    : vitals.tps >= 19
                      ? 'var(--green)'
                      : vitals.tps >= 15
                        ? 'var(--amber)'
                        : 'var(--red)'
                };background:${
                  !hasVitals || vitalsStale
                    ? 'rgba(240, 173, 56, 0.12)'
                    : vitals.tps >= 19
                      ? 'rgba(61, 214, 140, 0.11)'
                      : vitals.tps >= 15
                        ? 'rgba(240, 173, 56, 0.13)'
                        : 'rgba(239, 100, 97, 0.13)'
                }`}
              >
                <span class="gd-status-strip-item" style="font-weight:600">
                  {!hasVitals
                    ? vitalsFailed
                      ? tr(lang, '服务端主循环遥测暂无数据', 'Server Tick Telemetry Unavailable')
                      : tr(lang, '正在获取服务端主循环遥测…', 'Loading Server Telemetry…')
                    : vitalsStale
                      ? tr(
                          lang,
                          `服务端主循环读数已过期（最后成功 ${formatTime(vitalsLastOkAt)}）`,
                          `Server Telemetry Stale (Last OK ${formatTime(vitalsLastOkAt)})`
                        )
                      : vitals.tps >= 19
                        ? tr(lang, '服务端主循环运行平稳', 'Server Tick Loop Nominal')
                        : vitals.tps >= 15
                          ? tr(lang, '服务端 TPS 轻度波动', 'Server TPS Slight Dip')
                          : tr(lang, '服务端 TPS 过载告警', 'Server TPS Overloaded')}
                </span>
                <span
                  class={`gd-pill ${
                    !hasVitals || vitalsStale
                      ? 'pill-warn'
                      : vitals.tps >= 19
                        ? 'pill-ok'
                        : vitals.tps >= 15
                          ? 'pill-warn'
                          : 'pill-err'
                  }`}
                >
                  {hasVitals && msptVal !== null
                    ? `${vitals.tps.toFixed(1)} TPS · ${msptVal.toFixed(1)} ms`
                    : tr(lang, '暂无数据', 'No Data')}
                </span>
              </div>

              {activeExtIds.has('gt') && (
                <div
                  class="gd-status-strip"
                  role="button"
                  tabIndex={0}
                  onClick={() => onNavigate?.(gtSummary.machinesIssue > 0 ? 'gt' : 'power')}
                  onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.(gtSummary.machinesIssue > 0 ? 'gt' : 'power'))}
                  style={`margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid ${
                    gtSummary.machinesIssue > 0
                      ? 'var(--red)'
                      : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                        ? 'var(--amber)'
                        : 'var(--green)'
                  };background:${
                    gtSummary.machinesIssue > 0
                      ? 'rgba(239, 100, 97, 0.13)'
                      : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                        ? 'rgba(240, 173, 56, 0.13)'
                        : 'rgba(61, 214, 140, 0.11)'
                  }`}
                >
                  <span class="gd-status-strip-item" style="font-weight:600">
                    {gtSummary.machinesIssue > 0
                      ? tr(lang, `${gtSummary.machinesIssue} 台 GT 机器需要维护`, `${gtSummary.machinesIssue} GT Units Need Maintenance`)
                      : tr(lang, 'GT5U 产线与电网状态正常', 'GT5U Grid & Machinery Healthy')}
                  </span>
                  <span
                    class={`gd-pill ${
                      gtSummary.machinesIssue > 0
                        ? 'pill-err'
                        : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                          ? 'pill-warn'
                          : 'pill-ok'
                    }`}
                  >
                    {tr(lang, `运行 ${gtSummary.machinesRunning}`, `Run ${gtSummary.machinesRunning}`)}
                  </span>
                </div>
              )}

              {alertsSummary.recent.length === 0 ? (
                <div
                  class="gd-status-strip"
                  style="margin-bottom:0;padding:9px 12px;border-left:3.5px solid var(--green);background:rgba(61, 214, 140, 0.1)"
                >
                  <span class="gd-status-strip-item" style="font-weight:600">
                    {tr(lang, '暂无活跃告警事件', 'No Active Alert Events')}
                  </span>
                  <span class="gd-pill pill-ok">{tr(lang, '全部正常', 'All Clear')}</span>
                </div>
              ) : (
                alertsSummary.recent.slice(0, 3).map((a) => {
                  const borderCol =
                    a.severity === 'error' ? 'var(--red)' : a.severity === 'warn' ? 'var(--amber)' : 'var(--green)';
                  const bgCol =
                    a.severity === 'error'
                      ? 'rgba(239, 100, 97, 0.12)'
                      : a.severity === 'warn'
                        ? 'rgba(240, 173, 56, 0.12)'
                        : 'rgba(61, 214, 140, 0.1)';
                  const pillCls = a.severity === 'error' ? 'pill-err' : a.severity === 'warn' ? 'pill-warn' : 'pill-ok';
                  return (
                    <div
                      key={a.id}
                      class="gd-status-strip"
                      role="button"
                      tabIndex={0}
                      style={`margin-bottom:0;padding:8px 12px;cursor:pointer;border-left:3.5px solid ${borderCol};background:${bgCol};opacity:${a.acked ? '0.72' : '1'}`}
                      onClick={() => onNavigate?.('alerts')}
                      onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.('alerts'))}
                    >
                      <div style="min-width:0;flex:1">
                        <div style="font-weight:600;font-size:0.87rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {a.title}
                        </div>
                        {a.message && (
                          <div class="muted" style="font-size:0.8rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                            {a.message}
                          </div>
                        )}
                      </div>
                      <span class={`gd-pill ${pillCls}`} style="flex-shrink:0">
                        {formatTime(a.ts)}
                      </span>
                    </div>
                  );
                })
              )}
            </div>

            {/* Quick Navigation Pills */}
            <div style="border-top:1px solid var(--border);padding-top:10px;margin-top:auto">
              <div class="muted" style="font-size:0.82rem;font-weight:600;margin-bottom:7px">
                {tr(lang, '高频控制台直达', 'Quick Command Navigation')}
              </div>
              <div class="gd-bento-pill-row">
                {bentoQuickPills.map((item) => {
                  const enabled = activeExtIds.has(item.extId);
                  return (
                    <button
                      key={item.navId}
                      type="button"
                      class="btn btn-xs"
                      style={enabled ? '' : 'opacity:0.5'}
                      onClick={() => onNavigate?.(item.navId)}
                    >
                      <Icon name={item.icon} size={13} />
                      <span>{isEn ? item.labelEn : item.labelZh}</span>
                    </button>
                  );
                })}
              </div>
            </div>
          </article>
        </div>

        {/* ---- Accessible Drag-and-Drop Custom Widget Grid inside Bento Mode ---- */}
        <div
          class="gd-status-strip"
          style="padding:9px 14px;margin-bottom:12px"
        >
          <div class="gd-status-strip-item">
            <Icon name="patterns" size={14} />
            <strong style="font-size:0.93rem">
              {tr(lang, '自定义拖拽组件区（含网络列表与基地便签）', 'Custom Modular Widgets (Drag-and-Drop & Notes)')}
            </strong>
            <span class="badge">{widgets.length}</span>
          </div>
          <button
            type="button"
            class="btn btn-xs"
            onClick={() => setShowWidgetsInBento((v) => !v)}
          >
            {showWidgetsInBento || effectiveEdit
              ? tr(lang, '收起组件区', 'Collapse Grid')
              : tr(lang, '展开组件区', 'Expand Widgets')}
          </button>
        </div>

        {(showWidgetsInBento || effectiveEdit) && renderModularWidgetGrid()}
      </div>
    );
  }

  // ============================================================================
  // Classic Dashboard View (`prefs.dashboardStyle === 'classic'`) — 100% Preserved
  // ============================================================================
  return (
    <div style="min-width:0;max-width:100%">
      {/* Industrial Page Banner */}
      <div class="gd-page-banner">
        <div style="min-width:0">
          <div class="gd-page-title">
            <Icon name="dashboard" size={18} />
            <span>{t(lang, 'dash.title')}</span>
            <span class="gd-live-dot" title={isEn ? 'Live 6s Telemetry' : '6 秒实时遥测'} />
            {lastUpdatedAt > 0 && (
              <span class="badge" style="font-size:0.85rem">
                {formatTime(lastUpdatedAt)}
              </span>
            )}
            {degradedSources.length > 0 && (
              <span
                class="badge b-warn"
                style="font-size:0.85rem"
                title={tr(
                  lang,
                  `部分数据源读取异常：${degradedSources.join(', ')}`,
                  `Partial telemetry degraded: ${degradedSources.join(', ')}`
                )}
              >
                {tr(lang, `降级 ${degradedSources.length}`, `Degraded ${degradedSources.length}`)}
              </span>
            )}
          </div>
          <div class="muted">{t(lang, 'dash.subtitle')}</div>
        </div>
        <div class="row">
          {renderViewSwitcher()}
          {renderEditControls()}
          <button type="button" class="btn" disabled={loading} onClick={handleManualRefresh}>
            <Icon name="refresh" size={13} />
            <span>{t(lang, 'dash.refresh')}</span>
          </button>
        </div>
      </div>

      {/* Add Widget Selector Card */}
      {renderAddWidgetCard()}

      {/* 1. Top GTNH Base Status Ribbon (6 Clickable Industrial Gauges) */}
      <div class="gd-status-ribbon">
        {/* Tile 1: TPS & MSPT */}
        <div
          role="button"
          tabIndex={0}
          class={`gd-gauge-tile ${tpsTier}`}
          title={hello.user.op ? (isEn ? 'Open Diagnostics' : '点击进入性能诊断') : isEn ? 'Refresh Vitals' : '点击刷新服务器体征'}
          onClick={tile1Click}
          onKeyDown={(e) => onTileKeyDown(e, tile1Click)}
        >
          <div class="gd-gauge-hdr">
            <span>TPS & MSPT</span>
            <span class={tpsColorCls} style="display:inline-flex">
              <Icon name="activity" size={14} />
            </span>
          </div>
          <div class={`gd-gauge-main ${tpsColorCls}`}>
            {tpsVal !== null ? (
              <>
                {tpsVal.toFixed(1)}
                <span class="gd-kpi-unit">TPS</span>
              </>
            ) : (
              tr(lang, '暂无数据', 'No Data')
            )}
          </div>
          <div class="gd-gauge-sub">
            {hasVitals && msptVal !== null && heapPct !== null
              ? `${msptVal.toFixed(1)} MSPT · ${isEn ? 'Heap' : '堆内存'} ${heapPct}%${
                  vitalsStale && vitalsLastOkAt > 0
                    ? tr(lang, ` · 已过期 ${formatTime(vitalsLastOkAt)}`, ` · Stale ${formatTime(vitalsLastOkAt)}`)
                    : ''
                }`
              : vitalsFailed
                ? tr(lang, '遥测读取失败', 'Telemetry failed')
                : tr(lang, '等待采样…', 'Loading…')}
          </div>
          <div class="ae-progress-track" style="height:4px;margin-top:5px">
            <div class="ae-progress-fill" style={segmentedBarStyle(heapPct ?? 0, heapBarColor)} />
          </div>
        </div>

        {/* Tile 2: AE2 Storage & Crafting */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-ev"
          title={isEn ? 'Open AE Storage Terminal' : '点击前往 AE 存储终端'}
          onClick={tile2Click}
          onKeyDown={(e) => onTileKeyDown(e, tile2Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'AE2 Storage & Craft' : 'AE2 存储与合成'}</span>
            {activeExtIds.has('ae') ? (
              <span class="badge b-info" style="font-size:0.85rem;padding:1px 5px">
                {aeSummary.busyCpus}/{aeSummary.totalCpus} CPU
              </span>
            ) : (
              <span style="color:var(--gt-ev);display:inline-flex">
                <Icon name="storage" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {activeExtIds.has('ae') ? (
              <>
                {formatCompact(aeSummary.entries)}
                <span class="gd-kpi-unit">{isEn ? 'items/fluids' : '物品/流体'}</span>
              </>
            ) : (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            )}
          </div>
          <div class="gd-gauge-sub">
            {activeExtIds.has('ae')
              ? isEn
                ? `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeOnlineNets} online net`
                : `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeOnlineNets} 个在线网络`
              : isEn
                ? 'AE2 extension offline'
                : 'AE2 扩展未启用'}
          </div>
        </div>

        {/* Tile 3: GT5U Power & Machines */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-warn"
          title={isEn ? 'Open GT5U Power Monitor' : '点击前往 GT5U 电力监控'}
          onClick={tile3Click}
          onKeyDown={(e) => onTileKeyDown(e, tile3Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'GT5U Power & Units' : 'GT5U 电力与机器'}</span>
            {activeExtIds.has('gt') && gtSummary.machinesIssue > 0 ? (
              <span
                class="badge b-err"
                style="font-size:0.85rem;padding:1px 5px;cursor:pointer"
                title={isEn ? 'Inspect problem machines' : '查看异常机器'}
                onClick={(e) => {
                  e.stopPropagation();
                  onNavigate?.('gt');
                }}
              >
                {isEn ? `Issue ${gtSummary.machinesIssue}` : `异常 ${gtSummary.machinesIssue}`}
              </span>
            ) : (
              <span style="color:var(--gt-mv);display:inline-flex">
                <Icon name="power" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main" style={gtHasWireless ? 'color:var(--gt-hv)' : ''}>
            {gtMainText}
          </div>
          <div class="gd-gauge-sub">
            {activeExtIds.has('gt')
              ? isEn
                ? `Run ${gtSummary.machinesRunning} · Issue ${gtSummary.machinesIssue}${gtHasWireless && gtSummary.lscCount > 0 ? ` · LSC ${gtSummary.lscFillPct.toFixed(0)}%` : ''}`
                : `运行 ${gtSummary.machinesRunning} · 异常 ${gtSummary.machinesIssue}${gtHasWireless && gtSummary.lscCount > 0 ? ` · LSC ${gtSummary.lscFillPct.toFixed(0)}%` : ''}`
              : isEn
                ? 'GT5U extension offline'
                : 'GT5U 扩展未启用'}
          </div>
        </div>

        {/* Tile 4: BetterQuesting Quest Progress */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-zpm"
          title={isEn ? 'Open BetterQuesting Questbook' : '点击打开 BetterQuesting 任务书'}
          onClick={tile4Click}
          onKeyDown={(e) => onTileKeyDown(e, tile4Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'BetterQuesting' : 'BetterQuesting 任务'}</span>
            {questSummary.unclaimed > 0 ? (
              <span class="badge b-warn" style="font-size:0.85rem;padding:1px 5px">
                {isEn ? `Claim ${questSummary.unclaimed}` : `待领奖 ${questSummary.unclaimed}`}
              </span>
            ) : (
              <span style="color:var(--gt-zpm);display:inline-flex">
                <Icon name="quests" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {!activeExtIds.has('quest') ? (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            ) : questSummary.loaded ? (
              <>
                {questSummary.completed}
                <span class="gd-kpi-unit">/ {questSummary.total}</span>
              </>
            ) : (
              '—'
            )}
          </div>
          <div class="gd-gauge-sub">
            {!activeExtIds.has('quest')
              ? isEn
                ? 'Quest extension offline'
                : '任务书扩展未启用'
              : questSummary.loaded
                ? isEn
                  ? `${questPct}% done · ${questSummary.chapters} chapters${questSummary.unclaimed > 0 ? ` · ${questSummary.unclaimed} unclaimed` : ''}`
                  : `完成 ${questPct}% · ${questSummary.chapters} 章节${questSummary.unclaimed > 0 ? ` · 待领奖 ${questSummary.unclaimed}` : ''}`
                : isEn
                  ? 'Loading questbook…'
                  : '正在同步任务进度…'}
          </div>
        </div>

        {/* Tile 5: NEI Recipe Index */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-uv"
          title={isEn ? 'Open NEI Recipe Browser' : '点击打开 NEI 配方索引库'}
          onClick={tile5Click}
          onKeyDown={(e) => onTileKeyDown(e, tile5Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'NEI Recipe Index' : 'NEI 配方索引库'}</span>
            {recipeSummary.building ? (
              <span class="badge b-warn" style="font-size:0.85rem;padding:1px 5px">
                {isEn ? 'Indexing' : '构建中'}
              </span>
            ) : (
              <span style="color:var(--gt-uv);display:inline-flex">
                <Icon name="recipes" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {!activeExtIds.has('recipe') ? (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            ) : recipeSummary.loaded ? (
              <>
                {formatCompact(recipeSummary.totalRecipes)}
                <span class="gd-kpi-unit">{isEn ? 'recipes' : '配方'}</span>
              </>
            ) : (
              '—'
            )}
          </div>
          <div class="gd-gauge-sub">
            {!activeExtIds.has('recipe')
              ? isEn
                ? 'Recipe extension offline'
                : '配方扩展未启用'
              : recipeSummary.loaded
                ? isEn
                  ? `${recipeSummary.catCount} machines · ${recipeSummary.building ? 'building…' : recipeSummary.totalRecipes > 0 ? 'ready' : 'empty'}`
                  : `${recipeSummary.catCount} 种机器 · ${recipeSummary.building ? '索引构建中…' : recipeSummary.totalRecipes > 0 ? '索引就绪' : '待构建'}`
                : isEn
                  ? 'Loading index meta…'
                  : '正在读取配方索引…'}
          </div>
        </div>

        {/* Tile 6: Alerts & Online Players */}
        <div
          role="button"
          tabIndex={0}
          class={`gd-gauge-tile ${alertsSummary.unackedCount > 0 ? 'tier-err' : 'tier-ok'}`}
          title={
            alertsSummary.unackedCount > 0
              ? isEn
                ? 'Open Alert History'
                : '点击处理未确认告警'
              : isEn
                ? 'Open Chat & Online Players'
                : '点击查看聊天与在线玩家'
          }
          onClick={tile6Click}
          onKeyDown={(e) => onTileKeyDown(e, tile6Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'Alerts & Players' : '告警 & 在线玩家'}</span>
            {alertsSummary.unackedCount > 0 ? (
              <span class="badge b-err" style="font-size:0.85rem;padding:1px 5px">
                {alertsSummary.unackedCount} {isEn ? 'Alert' : '未确认'}
              </span>
            ) : (
              <span style="color:var(--gt-iv);display:inline-flex">
                <Icon name="users" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {alertsSummary.unackedCount > 0 ? (
              <>
                <span class="c-err">{alertsSummary.unackedCount}</span>
                <span class="gd-kpi-unit">{isEn ? 'unacked' : '条告警'}</span>
              </>
            ) : (
              <>
                <span class="c-ok">{playersSummary.onlineCount}</span>
                <span class="gd-kpi-unit">
                  {playersSummary.maxPlayers > 0
                    ? `/ ${playersSummary.maxPlayers}`
                    : isEn
                      ? 'online'
                      : '人在线'}
                </span>
              </>
            )}
          </div>
          <div class="gd-gauge-sub">
            {isEn
              ? `Alerts ${alertsSummary.unackedCount} · Online ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`
              : `活跃告警 ${alertsSummary.unackedCount} · 在线玩家 ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`}
          </div>
        </div>
      </div>

      {/* 2. Quick Launch Industrial Command Deck (8 GTNH Beveled Shortcut Tiles) */}
      <div class="gd-launch-grid">
        {QUICK_LAUNCH_TILES.map((item) => {
          const enabled = activeExtIds.has(item.extId);
          return (
            <button
              key={item.navId}
              type="button"
              class="gd-launch-tile"
              style={enabled ? '' : 'opacity:0.55'}
              title={
                enabled
                  ? isEn
                    ? `Open ${item.labelEn}`
                    : `前往 ${item.labelZh}`
                  : isEn
                    ? `${item.labelEn} (extension disabled)`
                    : `${item.labelZh}（扩展未启用）`
              }
              onClick={() => onNavigate?.(item.navId)}
            >
              <div class="gd-launch-icon" style={`color:var(${item.colorVar})`}>
                <Icon name={item.icon} size={16} />
              </div>
              <div style="min-width:0;overflow:hidden;flex:1">
                <div style="font-size:0.92rem;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {isEn ? item.labelEn : item.labelZh}
                </div>
                <div class={isEn ? 'mono-sm' : ''} style="font-size:0.85rem;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {enabled ? (isEn ? item.subEn : item.subZh) : isEn ? 'Offline' : '未启用'}
                </div>
              </div>
            </button>
          );
        })}
      </div>

      {/* 3. Customizable Modular Widget Grid */}
      {renderModularWidgetGrid()}
    </div>
  );
}
