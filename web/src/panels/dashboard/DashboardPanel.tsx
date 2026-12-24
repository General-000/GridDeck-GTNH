import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatTime } from '../../core/format';
import { tr } from '../../core/i18n';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { DashboardStyleId, DashboardWidgetConfig, THEME_PRESETS } from '../../core/uiPrefs';
import { usePolling } from '../../core/usePolling';
import { DashboardBentoView } from './DashboardBentoView';
import { DashboardClassicView } from './DashboardClassicView';
import {
  ActiveCpuJob,
  AeListedNet,
  AeSummary,
  AlertsSummary,
  DashboardAlertItem,
  DashboardProps,
  deriveDashboardMetrics,
  FleetSummary,
  GtSummary,
  HISTORY_LIMIT,
  parseAlertItem,
  parseGtMachineCounts,
  parseGtPowerFields,
  PlayersSummary,
  QuestSummary,
  RecipeSummary,
  TelemetryHistory,
  TrendMetricKey,
  VitalsPayload,
  WIDGET_CATALOG
} from './dashboardMetrics';
import {
  DashboardAddWidgetCard,
  DashboardEditControls,
  DashboardModularWidgetGrid,
  DashboardViewSwitcher
} from './DashboardWidgets';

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
    powerLoaded: false,
    powerFailed: false,
    powerLastOkAt: 0,
    machinesLoaded: false,
    machinesFailed: false,
    machinesLastOkAt: 0,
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
    failed: false,
    lastOkAt: 0,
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
              const nowGt = Date.now();
              if (pRes) {
                snap.gtPower = parseGtPowerFields(pRes.payload);
              }
              const parsedMachines = mRes ? parseGtMachineCounts(mRes.payload) : null;
              setGtSummary((prev) => ({
                ...prev,
                loaded: prev.loaded || Boolean(pRes || mRes),
                powerLoaded: prev.powerLoaded || Boolean(pRes),
                powerFailed: !pRes,
                powerLastOkAt: pRes ? nowGt : prev.powerLastOkAt,
                machinesLoaded: prev.machinesLoaded || Boolean(mRes),
                machinesFailed: !mRes,
                machinesLastOkAt: mRes ? nowGt : prev.machinesLastOkAt,
                ...(snap.gtPower ?? {}),
                ...(parsedMachines ?? {})
              }));
            } catch (err) {
              console.warn('[Dashboard] GT telemetry failed:', err);
              if (mountedRef.current) {
                setGtSummary((prev) => ({ ...prev, powerFailed: true, machinesFailed: true }));
              }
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
                setAlertsSummary({
                  loaded: true,
                  failed: false,
                  lastOkAt: Date.now(),
                  unackedCount,
                  total,
                  recent
                });
              }
            } catch (err) {
              console.warn('[Dashboard] ext.alerts.history.list failed:', err);
              if (mountedRef.current) {
                setAlertsSummary((prev) => ({ ...prev, failed: true }));
              }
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

  usePolling(() => refreshFast(false), 6000, { socket, enabled: true, immediate: true });

  const prevDepSigRef = useRef('');
  useEffect(() => {
    const depSig = `${selectedNetworkId || ''}|${activeExtSig}|${widgetTypeSig}|${dashboardStyle}`;
    if (prevDepSigRef.current && prevDepSigRef.current !== depSig && socket.isOpen) {
      void refreshFast(false);
    }
    prevDepSigRef.current = depSig;
  }, [selectedNetworkId, activeExtSig, widgetTypeSig, dashboardStyle]);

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
          failed: prev.failed,
          lastOkAt: prev.lastOkAt || Date.now(),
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

  const metrics = deriveDashboardMetrics({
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
  });

  const tile1Click = () => {
    if (hello.user.op && onNavigate) {
      onNavigate('admin', { adminTab: 'diagnostics' });
    } else {
      void handleManualRefresh();
    }
  };
  const tile2Click = () => onNavigate?.('storage');
  const tile3Click = () => {
    if (!metrics.gtHasWireless && gtSummary.lscCount === 0 && gtSummary.machinesTotal > 0) {
      onNavigate?.('gt');
    } else {
      onNavigate?.('power');
    }
  };
  const tile4Click = () => onNavigate?.('quests');
  const tile5Click = () => onNavigate?.('recipes');
  const tile6Click = () => onNavigate?.(alertsSummary.unackedCount > 0 ? 'alerts' : 'chat');

  const viewSwitcher = <DashboardViewSwitcher lang={lang} isBento={isBento} onChangeStyle={setDashboardStyle} />;
  const editControls = (
    <DashboardEditControls
      lang={lang}
      browsingMode={browsingMode}
      effectiveEdit={effectiveEdit}
      undoCount={undoStack.length}
      redoCount={redoStack.length}
      onToggleEdit={() => {
        const nextEdit = !editMode;
        setEditMode(nextEdit);
        setShowAdd(false);
        if (nextEdit && isBento) {
          setShowWidgetsInBento(true);
        }
      }}
      onToggleAdd={() => setShowAdd((v) => !v)}
      onUndo={undo}
      onRedo={redo}
      onReset={commitWidgets}
    />
  );
  const addWidgetCard = (
    <DashboardAddWidgetCard
      lang={lang}
      effectiveEdit={effectiveEdit}
      showAdd={showAdd}
      onClose={() => setShowAdd(false)}
      onAddWidget={addWidget}
    />
  );
  const modularWidgetGrid = (
    <DashboardModularWidgetGrid
      lang={lang}
      hello={hello}
      browsingMode={browsingMode}
      selectedNetworkId={selectedNetworkId}
      activeExtIds={activeExtIds}
      widgets={widgets}
      effectiveEdit={effectiveEdit}
      dragId={dragId}
      dragOverId={dragOverId}
      vitals={vitals}
      vitalsLastOkAt={vitalsLastOkAt}
      aeSummary={aeSummary}
      gtSummary={gtSummary}
      alertsSummary={alertsSummary}
      fleetSummary={fleetSummary}
      metrics={metrics}
      onNavigate={onNavigate}
      onSelectNetwork={onSelectNetwork}
      onDragStart={(id) => setDragId(id)}
      onDragEnd={() => {
        setDragId(null);
        setDragOverId(null);
      }}
      onDragOver={(id) => setDragOverId(id)}
      onDragLeave={() => setDragOverId(null)}
      onDropOn={onDropOn}
      onCycleSpan={cycleSpan}
      onToggleLock={toggleLock}
      onRemoveWidget={removeWidget}
      onUpdateNote={updateNote}
    />
  );

  if (isBento) {
    return (
      <DashboardBentoView
        hello={hello}
        lang={lang}
        prefs={prefs}
        isLightTheme={isLightTheme}
        activeExtIds={activeExtIds}
        vitals={vitals}
        vitalsLastOkAt={vitalsLastOkAt}
        vitalsFailed={vitalsFailed}
        aeSummary={aeSummary}
        gtSummary={gtSummary}
        questSummary={questSummary}
        recipeSummary={recipeSummary}
        alertsSummary={alertsSummary}
        playersSummary={playersSummary}
        fleetSummary={fleetSummary}
        history={history}
        trendMetric={trendMetric}
        onChangeTrendMetric={setTrendMetric}
        loading={loading}
        lastUpdatedAt={lastUpdatedAt}
        degradedSources={degradedSources}
        metrics={metrics}
        effectiveEdit={effectiveEdit}
        showWidgetsInBento={showWidgetsInBento}
        widgetsCount={widgets.length}
        onToggleShowWidgets={() => setShowWidgetsInBento((v) => !v)}
        onManualRefresh={() => void handleManualRefresh()}
        onToggleCopilot={handleToggleCopilot}
        onNavigate={onNavigate}
        tile1Click={tile1Click}
        tile2Click={tile2Click}
        tile3Click={tile3Click}
        tile4Click={tile4Click}
        tile5Click={tile5Click}
        viewSwitcher={viewSwitcher}
        editControls={editControls}
        addWidgetCard={addWidgetCard}
        modularWidgetGrid={modularWidgetGrid}
      />
    );
  }

  return (
    <DashboardClassicView
      hello={hello}
      lang={lang}
      activeExtIds={activeExtIds}
      vitalsLastOkAt={vitalsLastOkAt}
      vitalsFailed={vitalsFailed}
      aeSummary={aeSummary}
      gtSummary={gtSummary}
      questSummary={questSummary}
      recipeSummary={recipeSummary}
      alertsSummary={alertsSummary}
      playersSummary={playersSummary}
      loading={loading}
      lastUpdatedAt={lastUpdatedAt}
      degradedSources={degradedSources}
      metrics={metrics}
      onManualRefresh={() => void handleManualRefresh()}
      onNavigate={onNavigate}
      tile1Click={tile1Click}
      tile2Click={tile2Click}
      tile3Click={tile3Click}
      tile4Click={tile4Click}
      tile5Click={tile5Click}
      tile6Click={tile6Click}
      viewSwitcher={viewSwitcher}
      editControls={editControls}
      addWidgetCard={addWidgetCard}
      modularWidgetGrid={modularWidgetGrid}
    />
  );
}
