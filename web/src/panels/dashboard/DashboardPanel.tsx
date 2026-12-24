import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatCompact, formatCompactBig, formatDuration, formatTime } from '../../core/format';
import { labelExtName, labelExtState, labelNetStatus, t, tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { DashboardWidgetConfig, DEFAULT_DASHBOARD_WIDGETS } from '../../core/uiPrefs';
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

interface AeSummary {
  networks: number;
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

interface DashboardProps extends PanelProps {
  widgets: DashboardWidgetConfig[];
  onChangeWidgets: (next: DashboardWidgetConfig[]) => void;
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

export default function DashboardPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onNavigate,
  onSelectNetwork,
  widgets,
  onChangeWidgets
}: DashboardProps) {
  const [vitals, setVitals] = useState<VitalsPayload | null>(null);
  const [aeSummary, setAeSummary] = useState<AeSummary>({
    networks: 0,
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

  const [editMode, setEditMode] = useState(false);
  const [showAdd, setShowAdd] = useState(false);
  const [dragId, setDragId] = useState<string | null>(null);
  const [dragOverId, setDragOverId] = useState<string | null>(null);
  const [undoStack, setUndoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [redoStack, setRedoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [loading, setLoading] = useState(false);
  const [lastUpdatedAt, setLastUpdatedAt] = useState(0);
  const [degradedSources, setDegradedSources] = useState<string[]>([]);

  const mountedRef = useRef(true);
  const helloRef = useRef(hello);
  helloRef.current = hello;
  const selectedNetRef = useRef(selectedNetworkId);
  selectedNetRef.current = selectedNetworkId;
  const widgetsRef = useRef(widgets);
  widgetsRef.current = widgets;

  const isEn = lang === 'en';
  const effectiveEdit = editMode && !browsingMode;
  const activeExtIds = new Set((hello.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));
  const activeExtSig = Array.from(activeExtIds).sort().join(',');
  const widgetTypeSig = Array.from(new Set(widgets.map((w) => w.type))).sort().join(',');

  function getEnabledExtSet(): Set<string> {
    return new Set((helloRef.current.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));
  }

  async function refreshFast(showSpinner = false) {
    if (showSpinner) setLoading(true);
    const degraded: string[] = [];
    try {
      const extSet = getEnabledExtSet();
      const targetNet = selectedNetRef.current;
      const mountedTypes = new Set(widgetsRef.current.map((w) => w.type));

      const needVitals =
        mountedTypes.has('vitals') || mountedTypes.has('networks') || mountedTypes.has('tick_budget');
      const needAeNet = mountedTypes.has('ae_storage') || mountedTypes.has('ae_cpus');
      const needAeCpu = mountedTypes.has('ae_cpus');
      const needGt = mountedTypes.has('gt_power');
      const needAlerts = mountedTypes.has('alerts_live');
      const needPlayers = mountedTypes.has('vitals') || mountedTypes.has('alerts_live');
      const needFleet = mountedTypes.has('rts_fleet');

      const tasks: Array<Promise<void>> = [];

      if (needVitals) {
        tasks.push(
          (async () => {
            try {
              const vRes = await socket.request('platform.vitals', {}, 5000);
              if (mountedRef.current && vRes.payload) {
                setVitals(vRes.payload as VitalsPayload);
              }
            } catch (err) {
              console.warn('[Dashboard] platform.vitals failed:', err);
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
              const nets = asArr(p.networks).map((n) => {
                const r = asRec(n);
                return { bridgeId: asStr(r.bridgeId), entryCount: asNum(r.entryCount, 0) };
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
              if (pRes || mRes) {
                setGtSummary((prev) => ({
                  ...prev,
                  loaded: true,
                  ...(pRes ? parseGtPowerFields(pRes.payload) : {}),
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
        setDegradedSources(degraded);
        setLastUpdatedAt(Date.now());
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

  // Lightweight 6s visibility- & socket-aware telemetry polling (only queries mounted widget types)
  usePolling(() => refreshFast(false), 6000, { socket, enabled: true, immediate: true });

  // Refresh immediately when selected network, active extensions, or mounted widget types change
  const prevDepSigRef = useRef('');
  useEffect(() => {
    const depSig = `${selectedNetworkId || ''}|${activeExtSig}|${widgetTypeSig}`;
    if (prevDepSigRef.current && prevDepSigRef.current !== depSig && socket.isOpen) {
      void refreshFast(false);
    }
    prevDepSigRef.current = depSig;
  }, [selectedNetworkId, activeExtSig, widgetTypeSig]);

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

  // Computed metrics for Status Ribbon
  const tpsVal = vitals ? vitals.tps : 20.0;
  const msptVal = vitals ? vitals.mspt : 0.0;
  const heapPct = vitals ? Math.min(100, Math.round((vitals.heapUsedMb / Math.max(1, vitals.heapMaxMb)) * 100)) : 0;
  const tpsTier = tpsVal >= 19 ? 'tier-ok' : tpsVal >= 15 ? 'tier-warn' : 'tier-err';
  const tpsColorCls = tpsVal >= 19 ? 'c-ok' : tpsVal >= 15 ? 'c-warn' : 'c-err';
  const heapBarColor = heapPct >= 85 ? 'var(--red)' : heapPct >= 70 ? 'var(--amber)' : 'var(--green)';

  const gtHasWireless = gtSummary.wirelessAvailable && gtSummary.wirelessEu !== '0';
  const gtMainText = !activeExtIds.has('gt')
    ? isEn ? 'Disabled' : '未启用'
    : !gtSummary.loaded
      ? '—'
      : gtHasWireless
        ? formatBigEu(gtSummary.wirelessEu, 'EU')
        : gtSummary.lscCount > 0
          ? `LSC ${gtSummary.lscFillPct.toFixed(1)}%`
          : `${gtSummary.machinesTotal} ${isEn ? 'Units' : '台机器'}`;

  const questPct =
    questSummary.total > 0 ? Math.min(100, Math.round((questSummary.completed / questSummary.total) * 100)) : 0;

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
              <div class={`gd-kpi-val ${tpsColorCls}`}>{tpsVal.toFixed(1)}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">MSPT</div>
              <div class={`gd-kpi-val ${msptVal < 35 ? 'c-ok' : msptVal < 48 ? 'c-warn' : 'c-err'}`}>
                {msptVal.toFixed(1)}
                <span class="gd-kpi-unit">ms</span>
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Sessions' : '在线会话'}</div>
              <div class="gd-kpi-val">{vitals?.activeSessions ?? 0}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Uptime' : '运行时长'}</div>
              <div class="gd-kpi-val" style="font-size:1.21rem">
                {fmtUptime(vitals?.uptimeSeconds ?? 0, isEn)}
              </div>
            </div>
          </div>
          <div style="margin-top:11px">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <span class="muted">{isEn ? 'JVM Heap' : 'JVM 堆内存'}</span>
              <span class="mono-sm" style="color:var(--text)">
                {vitals ? `${vitals.heapUsedMb} / ${vitals.heapMaxMb} MB (${heapPct}%)` : '—'}
              </span>
            </div>
            <div class="ae-progress-track">
              <div class="ae-progress-fill" style={segmentedBarStyle(heapPct, heapBarColor)} />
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
              <div class="gd-kpi-val c-cyan">{aeSummary.networks}</div>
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
          {!browsingMode && (
            <>
              <button
                type="button"
                class={`btn ${effectiveEdit ? 'accent' : ''}`}
                onClick={() => {
                  setEditMode((v) => !v);
                  setShowAdd(false);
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
          )}
          <button type="button" class="btn" disabled={loading} onClick={handleManualRefresh}>
            <Icon name="refresh" size={13} />
            <span>{t(lang, 'dash.refresh')}</span>
          </button>
        </div>
      </div>

      {/* Add Widget Selector Card */}
      {effectiveEdit && showAdd && (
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
      )}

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
            {tpsVal.toFixed(1)}
            <span class="gd-kpi-unit">TPS</span>
          </div>
          <div class="gd-gauge-sub">
            {msptVal.toFixed(1)} MSPT · {isEn ? 'Heap' : '堆内存'} {heapPct}%
          </div>
          <div class="ae-progress-track" style="height:4px;margin-top:5px">
            <div class="ae-progress-fill" style={segmentedBarStyle(heapPct, heapBarColor)} />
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
                ? `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeSummary.networks} online net`
                : `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeSummary.networks} 个在线网络`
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
    </div>
  );
}
