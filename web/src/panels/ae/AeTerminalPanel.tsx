import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asNum, asRec, asStr } from '../../core/parse';
import { Icon } from '../../shell/icons';
import { AeSlotGrid, AeStackEntry } from './AeSlotGrid';
import { AeTerminalBar, AeTerminalInfo } from './AeTerminalBar';
import { AeMetricsMiniChart, AeMetricsPoint } from './AeMetricsMiniChart';
import { AeCraftModal, CraftTarget } from './AeCraftModal';
import { AeCpuPanel } from './AeCpuPanel';
import { AeInterfacePanel } from './AeInterfacePanel';
import { AeCraftTreeModal } from './AeCraftTreeModal';
import { AeOrderHistoryPanel } from './AeOrderHistoryPanel';
import { AeCraftingTermPanel, AeTerminalAccess, GridSlotItem } from './AeCraftingTermPanel';
import { AePatternTermPanel, PatternDraft } from './AePatternTermPanel';
import { matchesSearch } from './pinyin';

interface AeNetworkSummary {
  bridgeId: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  powered: boolean;
  avgPowerUsage: number;
  storedPower: number;
  maxStoredPower: number;
  nodeCount: number;
  entryCount: number;
  scale: string;
  recommendedTier: string;
}

interface AeStackTypeInfo {
  id: string;
  displayName: string;
  unit: string;
}

const PIN_KEY = 'griddeck_ae_pins';

type AeSubTab = 'storage' | 'crafting' | 'pattern' | 'interfaces' | 'cpus' | 'history';

export default function AeTerminalPanel({ hello, lang, tierPreset, effectiveParams, selectedNetworkId, routeHint, onSelectNetwork }: PanelProps) {
  const isEn = lang === 'en';
  const [available, setAvailable] = useState(true);
  const [networks, setNetworks] = useState<AeNetworkSummary[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [subTab, setSubTab] = useState<AeSubTab>(() => (routeHint?.subTab as AeSubTab) || 'storage');
  const [craftTarget, setCraftTarget] = useState<CraftTarget | null>(null);
  const [treeTarget, setTreeTarget] = useState<CraftTarget | null>(null);
  const [terminalAccess, setTerminalAccess] = useState<AeTerminalAccess | null>(null);
  const [patternDraft, setPatternDraft] = useState<PatternDraft | null>(null);

  const caps = hello.capabilities || [];
  const isOp = Boolean(hello.user?.op);
  const canCraft = caps.includes('ext.ae.craft.simulate');
  const supportsIgnoreMissing = caps.includes('ext.ae.craft.ignore_missing');
  const canCpuRead = caps.includes('ext.ae.cpu.read');
  const canCpuControl = caps.includes('ext.ae.cpu.control');
  const canInterfaces = caps.includes('ext.ae.interfaces.read');
  const canTree = caps.includes('ext.ae.craft.tree');
  const canHistory = caps.includes('ext.ae.orders.history');
  const canWorkbench = caps.includes('ext.ae.workbench.craft');
  const canPattern = caps.includes('ext.ae.pattern.encode');
  const supportsUltimate = caps.includes('ext.ae.pattern.ultimate');
  const [overview, setOverview] = useState<AeNetworkSummary | null>(null);
  const [stackTypes, setStackTypes] = useState<AeStackTypeInfo[]>([]);
  const [terminals, setTerminals] = useState<AeTerminalInfo[]>([]);
  const [metrics, setMetrics] = useState<AeMetricsPoint[]>([]);
  const [syncMode, setSyncMode] = useState<'delta' | 'paged'>('delta');

  const [itemsMap, setItemsMap] = useState<Map<string, AeStackEntry>>(() => new Map());
  const [pagedItems, setPagedItems] = useState<AeStackEntry[]>([]);
  const [pagedTotal, setPagedTotal] = useState(0);
  const [page, setPage] = useState(1);

  const [query, setQuery] = useState('');
  const [stackFilter, setStackFilter] = useState(() => routeHint?.stackFilter || 'all');
  const [craftableOnly, setCraftableOnly] = useState(() => Boolean(routeHint?.craftableOnly));

  useEffect(() => {
    if (routeHint?.subTab) {
      setSubTab(routeHint.subTab as AeSubTab);
    }
    if (routeHint?.stackFilter !== undefined) {
      setStackFilter(routeHint.stackFilter);
    }
    if (routeHint?.craftableOnly !== undefined) {
      setCraftableOnly(routeHint.craftableOnly);
    }
  }, [routeHint?.subTab, routeHint?.stackFilter, routeHint?.craftableOnly]);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);
  const [sortBy, setSortBy] = useState<'count' | 'name' | 'flow'>('count');
  const [sortDir, setSortDir] = useState<'desc' | 'asc'>('desc');
  const [viewMode, setViewMode] = useState<'grid' | 'list'>('grid');
  const [notice, setNotice] = useState('');
  const [loading, setLoading] = useState(false);

  const [pinnedKeys, setPinnedKeys] = useState<Set<string>>(() => {
    try {
      const raw = localStorage.getItem(PIN_KEY);
      return new Set<string>(raw ? JSON.parse(raw) : []);
    } catch {
      return new Set<string>();
    }
  });

  const aeParams = asRec(effectiveParams?.ae);
  const pageSize = asNum(aeParams.pageSize, 300);
  const iconPreload = asStr(aeParams.iconPreload, 'prefetch1');
  const wantPaged = tierPreset === 'L1' || overview?.scale === 'mega';

  const pageFetchRef = useRef<number | null>(null);
  const reqSeqRef = useRef(0);
  const filterRef = useRef({
    query,
    stackFilter,
    craftableOnly,
    sortBy,
    sortDir,
    page,
    pageSize
  });
  filterRef.current = {
    query,
    stackFilter,
    craftableOnly,
    sortBy,
    sortDir,
    page,
    pageSize
  };

  async function loadNetworks() {
    const res = await socket.request('ext.ae.networks.list');
    const p = asRec(res.payload);
    setAvailable(p.available !== false);
    const list = asArr(p.networks) as AeNetworkSummary[];
    setNetworks(list);
    if (list.length > 0) {
      setBridgeId((cur) => (cur && list.some((n) => n.bridgeId === cur) ? cur : list[0].bridgeId));
    }
  }

  async function loadSnapshot(id: string) {
    const mySeq = ++reqSeqRef.current;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.storage.snapshot', { payload: { bridgeId: id } });
      if (mySeq !== reqSeqRef.current) return;
      const p = asRec(res.payload);
      setOverview((p.overview as AeNetworkSummary) || null);
      setStackTypes(asArr(p.stackTypes) as AeStackTypeInfo[]);
      setTerminals(asArr(p.terminals) as AeTerminalInfo[]);
      if (p.terminalAccess) setTerminalAccess(p.terminalAccess as AeTerminalAccess);
      if (p.syncMode === 'paged') {
        setSyncMode('paged');
        setPagedItems(asArr(p.items) as AeStackEntry[]);
        setPagedTotal(asNum(p.total, 0));
      } else {
        setSyncMode('delta');
        const next = new Map<string, AeStackEntry>();
        for (const it of asArr(p.items) as AeStackEntry[]) {
          next.set(it.key, it);
        }
        setItemsMap(next);
      }
      const mh = await socket.request('ext.ae.metrics.history', { payload: { bridgeId: id } });
      if (mySeq !== reqSeqRef.current) return;
      setMetrics(asArr(asRec(mh.payload).points) as AeMetricsPoint[]);
    } catch (e) {
      if (mySeq === reqSeqRef.current) {
        setNotice(e instanceof Error ? e.message : String(e));
      }
    } finally {
      if (mySeq === reqSeqRef.current) {
        setLoading(false);
      }
    }
  }

  async function loadPage(id: string, targetPage?: number) {
    const mySeq = ++reqSeqRef.current;
    const f = filterRef.current;
    const resolvedPage = targetPage !== undefined ? targetPage : f.page;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.storage.page', {
        payload: {
          bridgeId: id,
          query: f.query,
          stackType: f.stackFilter,
          craftableOnly: f.craftableOnly,
          sortBy: f.sortBy,
          sortDir: f.sortDir,
          page: resolvedPage,
          pageSize: f.pageSize
        }
      });
      if (mySeq !== reqSeqRef.current) return;
      const p = asRec(res.payload);
      setSyncMode('paged');
      setOverview((p.overview as AeNetworkSummary) || null);
      setStackTypes(asArr(p.stackTypes) as AeStackTypeInfo[]);
      setTerminals(asArr(p.terminals) as AeTerminalInfo[]);
      if (p.terminalAccess) setTerminalAccess(p.terminalAccess as AeTerminalAccess);
      setPagedItems(asArr(p.items) as AeStackEntry[]);
      setPagedTotal(asNum(p.total, 0));
    } catch (e) {
      if (mySeq === reqSeqRef.current) {
        setNotice(e instanceof Error ? e.message : String(e));
      }
    } finally {
      if (mySeq === reqSeqRef.current) {
        setLoading(false);
      }
    }
  }

  useEffect(() => {
    loadNetworks().catch((e) => setNotice(e instanceof Error ? e.message : String(e)));
  }, []);

  // Subscribe with ref-counted auto-resubscribe on reconnect & clean unmount hibernation
  useEffect(() => {
    if (!bridgeId) return;
    const storageTopic = `ext.ae:network:${bridgeId}:storage`;
    const overviewTopic = `ext.ae:network:${bridgeId}:overview`;

    if (wantPaged) {
      void loadPage(bridgeId, 1);
    } else {
      void loadSnapshot(bridgeId);
    }

    const offStorageSub = socket.subscribeTopic(storageTopic);
    const offOverviewSub = socket.subscribeTopic(overviewTopic);

    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.ae.storage.delta' && msg.topic === storageTopic) {
        const p = asRec(msg.payload);
        if (p.mode === 'paged') {
          if (pageFetchRef.current) window.clearTimeout(pageFetchRef.current);
          pageFetchRef.current = window.setTimeout(() => {
            void loadPage(bridgeId);
          }, 250);
        } else if (p.mode === 'delta') {
          const upserts = asArr(p.upserts) as AeStackEntry[];
          const removals = asArr(p.removals).map((r) => asStr(r));
          setItemsMap((prev) => {
            const next = new Map(prev);
            for (const rem of removals) next.delete(rem);
            for (const u of upserts) next.set(u.key, u);
            return next;
          });
        }
      } else if (msg.type === 'ext.ae.overview.update' && msg.topic === overviewTopic) {
        const p = asRec(msg.payload);
        if (p.overview) setOverview(p.overview as AeNetworkSummary);
        if (p.terminals) setTerminals(asArr(p.terminals) as AeTerminalInfo[]);
      }
    });

    let sawClosed = false;
    const offStatus = socket.onStatus((status) => {
      if (status === 'closed') {
        sawClosed = true;
      } else if (status === 'open' && sawClosed) {
        sawClosed = false;
        if (wantPaged) {
          void loadPage(bridgeId);
        } else {
          void loadSnapshot(bridgeId);
        }
      }
    });

    return () => {
      offText();
      offStatus();
      if (pageFetchRef.current) window.clearTimeout(pageFetchRef.current);
      offStorageSub();
      offOverviewSub();
    };
  }, [bridgeId, wantPaged]);

  // Refetch server page when filters change in paged mode
  useEffect(() => {
    if (!bridgeId || syncMode !== 'paged') return;
    const t = window.setTimeout(() => void loadPage(bridgeId, page), 220);
    return () => window.clearTimeout(t);
  }, [query, stackFilter, craftableOnly, sortBy, sortDir, page, pageSize]);

  function togglePin(key: string) {
    setPinnedKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key); else next.add(key);
      try { localStorage.setItem(PIN_KEY, JSON.stringify(Array.from(next))); } catch {}
      return next;
    });
  }

  async function renameCurrent() {
    if (!bridgeId || !overview) return;
    const next = window.prompt(tr(lang, '输入新的 AE 网络名称：', 'Enter new AE network name:'), overview.name);
    if (!next || !next.trim()) return;
    await socket.request('ext.ae.networks.rename', { payload: { bridgeId, name: next.trim() } });
    await loadNetworks();
    setOverview((o) => (o ? { ...o, name: next.trim() } : o));
  }

  const displayedItems = useMemo(() => {
    if (syncMode === 'paged') {
      return pagedItems;
    }
    const list: AeStackEntry[] = [];
    itemsMap.forEach((it) => {
      if (stackFilter !== 'all' && it.stackType !== stackFilter) return;
      if (craftableOnly && !it.craftable) return;
      if (!matchesSearch(query, it.displayName, it.enName, it.modId, it.regName, it.key)) return;
      list.push(it);
    });
    const dir = sortDir === 'asc' ? 1 : -1;
    list.sort((a, b) => {
      const pa = pinnedKeys.has(a.key) ? 1 : 0;
      const pb = pinnedKeys.has(b.key) ? 1 : 0;
      if (pa !== pb) return pb - pa;
      let c = 0;
      if (sortBy === 'name') c = a.displayName.localeCompare(b.displayName, 'zh-CN');
      else if (sortBy === 'flow') c = Math.abs(a.flowPerSec) - Math.abs(b.flowPerSec);
      else c = a.count - b.count;
      return c !== 0 ? c * dir : a.displayName.localeCompare(b.displayName, 'zh-CN');
    });
    return list.slice(0, pageSize);
  }, [syncMode, pagedItems, itemsMap, stackFilter, craftableOnly, query, sortBy, sortDir, pinnedKeys, pageSize]);

  if (!available) {
    return (
      <div class="card" style="border-left:3px solid var(--amber)">
        <div class="gd-page-title" style="margin-bottom:6px">
          <Icon name="storage" size={17} />
          <span>{tr(lang, 'AE 终端（ext.ae）未就绪', 'AE Terminal (ext.ae) Not Ready')}</span>
        </div>
        <div
          class="muted"
          style="background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:12px 14px"
        >
          {tr(
            lang,
            '服务端未检测到 Applied Energistics 2 或 API 探针已降级。',
            'Applied Energistics 2 was not detected on the server, or its reflection bridge is degraded.'
          )}
        </div>
      </div>
    );
  }

  async function refreshTerminalAccess(id = bridgeId) {
    if (!id) return;
    try {
      const res = await socket.request('ext.ae.terminals.status', { payload: { bridgeId: id } });
      const p = asRec(res.payload);
      if (p.terminals) setTerminals(asArr(p.terminals) as AeTerminalInfo[]);
      if (p.terminalAccess) setTerminalAccess(p.terminalAccess as AeTerminalAccess);
    } catch {
      // ignore
    }
  }

  async function togglePhysicalTerminalRequirement(nextRequire: boolean) {
    try {
      await socket.request('ext.ae.settings.set', { payload: { requirePhysicalTerminal: nextRequire } });
      await refreshTerminalAccess();
      setNotice(
        nextRequire
          ? tr(lang, '已启用「严格联动游戏内实体终端」', 'Enabled strict in-game physical terminal requirement')
          : tr(lang, '管理员已覆盖：全局开放合成终端与样板终端', 'OP Override: Crafting & Pattern terminals unlocked globally')
      );
    } catch (e) {
      setNotice(e instanceof Error ? e.message : String(e));
    }
  }

  function handleSendWorkbenchToPattern(slots: Array<GridSlotItem | null>) {
    setPatternDraft({ mode: 'crafting', craftGrid: slots });
    setSubTab('pattern');
  }

  function handleLoadPatternToEditor(draft: PatternDraft) {
    setPatternDraft(draft);
    setSubTab('pattern');
  }

  const allItemsList = useMemo(() => {
    if (syncMode === 'paged') return pagedItems;
    return Array.from(itemsMap.values()).sort((a, b) => b.count - a.count);
  }, [syncMode, pagedItems, itemsMap]);

  function entryToCraftTarget(item: AeStackEntry): CraftTarget {
    return {
      key: item.key,
      displayName: item.displayName,
      enName: item.enName,
      iconKey: item.iconKey,
      stackType: item.stackType,
      unit: item.unit,
      initialAmount: 1
    };
  }

  const isNetOnline = overview ? overview.active && overview.powered : networks.length > 0;
  const totalStoredCount = syncMode === 'paged' ? pagedTotal : itemsMap.size;

  return (
    <div style="min-width:0">
      {/* GTNH Industrial Page Banner */}
      <div class="gd-page-banner">
        <div style="min-width:0">
          <div class="gd-page-title">
            <span
              class="gd-live-dot"
              style={isNetOnline ? '' : 'background:var(--amber);box-shadow:0 0 6px var(--amber)'}
            />
            <Icon name="storage" size={18} />
            <span>{tr(lang, 'AE2 ME 存储与终端中枢', 'AE2 ME Storage & Terminal Hub')}</span>
            {overview && (
              <span class={`badge ${isNetOnline ? 'b-ok' : 'b-warn'}`}>
                {overview.active
                  ? overview.powered
                    ? isEn ? 'ONLINE' : '在线'
                    : isEn ? 'NO POWER' : '无供电'
                  : isEn ? 'OFFLINE' : '离线'}
              </span>
            )}
          </div>
          <div class="row" style="gap:6px;margin-top:4px">
            <span class={`badge ${syncMode === 'paged' ? 'b-warn' : 'b-ok'}`}>
              {syncMode === 'paged' ? (isEn ? 'Server Paged' : '服务端分页') : (isEn ? 'Delta Live' : '增量实时同步')}
            </span>
            {overview && (
              <>
                <span class="badge b-info">{overview.avgPowerUsage} AE/t</span>
                <span class="badge">{isEn ? 'Nodes' : '节点'} {overview.nodeCount}</span>
                <span class="badge">{isEn ? 'Types' : '种类'} {overview.entryCount}</span>
                <span class="badge">{isEn ? `Dim ${overview.dim}` : `维度 ${overview.dim}`} ({overview.x}, {overview.y}, {overview.z})</span>
              </>
            )}
          </div>
        </div>

        <div class="row" style="gap:6px">
          <select
            class="gd-net-select"
            value={bridgeId}
            onChange={(e) => {
              const v = (e.target as HTMLSelectElement).value;
              setBridgeId(v);
              onSelectNetwork?.(v);
            }}
          >
            {networks.length === 0 && <option value="">{tr(lang, '未发现 AE 网络中枢', 'No AE Network Found')}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>
                {n.name} ({n.active ? tr(lang, '在线', 'Online') : tr(lang, '离线', 'Offline')})
              </option>
            ))}
          </select>
          <button type="button" class="btn btn-xs primary" onClick={loadNetworks}>
            <Icon name="refresh" size={12} />
            <span>{tr(lang, '刷新网络', 'Refresh')}</span>
          </button>
          {bridgeId && (
            <button type="button" class="btn btn-xs" onClick={renameCurrent}>
              {tr(lang, '重命名', 'Rename')}
            </button>
          )}
        </div>
      </div>

      {/* Compact Industrial Casing: Terminal Bus + Power Sparkline + Sub-Tabs */}
      <div class="card" style="padding:10px 13px">
        <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:9px">
          <AeTerminalBar terminals={terminals} lang={lang} />
          <AeMetricsMiniChart points={metrics} lang={lang} />
        </div>

        <div
          class="gd-tabbar"
          style="margin-bottom:0;border-bottom:none;padding-bottom:0;padding-top:9px;border-top:1px solid var(--border);justify-content:space-between"
        >
          <div class="row" style="gap:4px">
            <button type="button" class={`gd-tab ${subTab === 'storage' ? 'active' : ''}`} onClick={() => setSubTab('storage')}>
              {tr(lang, '存储终端', 'Storage')}
            </button>
            {canWorkbench && (
              <button type="button" class={`gd-tab ${subTab === 'crafting' ? 'active' : ''}`} onClick={() => setSubTab('crafting')}>
                {terminalAccess && !terminalAccess.craftingUnlocked ? '🔒 ' : ''}{tr(lang, '合成终端 (3×3)', 'Crafting (3×3)')}
              </button>
            )}
            {canPattern && (
              <button type="button" class={`gd-tab ${subTab === 'pattern' ? 'active' : ''}`} onClick={() => setSubTab('pattern')}>
                {terminalAccess && !terminalAccess.patternUnlocked ? '🔒 ' : ''}{tr(lang, '样板终端', 'Patterns')}
              </button>
            )}
            {canInterfaces && (
              <button type="button" class={`gd-tab ${subTab === 'interfaces' ? 'active' : ''}`} onClick={() => setSubTab('interfaces')}>
                {tr(lang, 'ME 接口与样板', 'Interfaces')}
              </button>
            )}
            {canCpuRead && (
              <button type="button" class={`gd-tab ${subTab === 'cpus' ? 'active' : ''}`} onClick={() => setSubTab('cpus')}>
                {tr(lang, '合成 CPU', 'CPUs')}
              </button>
            )}
            {canHistory && (
              <button type="button" class={`gd-tab ${subTab === 'history' ? 'active' : ''}`} onClick={() => setSubTab('history')}>
                {tr(lang, '下单历史', 'History')}
              </button>
            )}
          </div>

          {isOp && terminalAccess && (
            <button
              type="button"
              class={`btn btn-xs ${terminalAccess.requirePhysicalTerminal ? '' : 'accent'}`}
              onClick={() => togglePhysicalTerminalRequirement(!terminalAccess.requirePhysicalTerminal)}
              title={tr(
                lang,
                '切换是否必须游戏内接驳在线的 ME 合成/样板/接口终端才解锁对应网页功能',
                'Toggle whether in-game online ME terminals are required to unlock web terminals'
              )}
            >
              {terminalAccess.requirePhysicalTerminal
                ? tr(lang, '终端联动：严格', 'Terminal Lock: Strict')
                : tr(lang, '终端联动：管理员覆盖开放', 'Terminal Lock: OP Override')}
            </button>
          )}
        </div>
      </div>

      {notice && (
        <div
          class="card"
          style="border-color:var(--accent);border-left:3px solid var(--accent);padding:9px 13px;display:flex;justify-content:space-between;align-items:center;gap:10px"
        >
          <span>{notice}</span>
          <button type="button" class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}

      {networks.length === 0 ? (
        <div class="card">
          <div
            style="background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:18px 16px;text-align:center"
          >
            <p style="margin:0 0 6px">
              {tr(lang, '当前未发现已加载的 AE2 网络。', 'No loaded AE2 networks discovered yet.')}
            </p>
            <p class="muted" style="margin:0">
              {isEn ? (
                <>In dual-side mode, place <code>griddeck:ae_bridge</code> adjacent to any ME cable/controller; in <code>serverOnlyMode=true</code>, loaded chunks are scanned automatically — then click Refresh.</>
              ) : (
                <>双端模式下请紧贴任意 ME 线缆/控制器放置 <code>griddeck:ae_bridge</code>；纯服务端模式（<code>serverOnlyMode=true</code>）会自动扫描已加载区块内的 ME 网络（请先确保基地区块已加载），然后点击上方「刷新网络」。</>
              )}
            </p>
          </div>
        </div>
      ) : (
        <>
          {subTab === 'storage' && (
            <div class="card" style="min-width:0">
              {/* Compact Recessed AE2 Terminal Toolbar */}
              <div
                style="background:var(--panel-alt);border:1px solid var(--border);border-radius:3px;padding:8px 10px;margin-bottom:9px;display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;min-width:0"
              >
                <div class="row" style="gap:6px;flex:1 1 320px;min-width:0">
                  <div style="position:relative;flex:1 1 200px;min-width:150px;max-width:320px">
                    <input
                      type="text"
                      style="width:100%;padding-right:26px"
                      placeholder={tr(lang, '搜索中英文/拼音首字母 (如 fzzp / iron)…', 'Search items / fluids / mod ID…')}
                      value={query}
                      onInput={(e) => { setQuery((e.target as HTMLInputElement).value); setPage(1); }}
                      onCompositionEnd={(e) => { setQuery((e.target as HTMLInputElement).value); setPage(1); }}
                    />
                    {query && (
                      <button
                        type="button"
                        title={tr(lang, '清空搜索', 'Clear search')}
                        onClick={() => { setQuery(''); setPage(1); }}
                        style="position:absolute;right:5px;top:50%;transform:translateY(-50%);border:none;background:transparent;color:var(--muted);cursor:pointer;font-size:0.88rem;padding:2px 4px"
                      >
                        ✕
                      </button>
                    )}
                  </div>

                  <div class="gd-seg">
                    <button
                      type="button"
                      class={`gd-seg-btn ${stackFilter === 'all' ? 'active' : ''}`}
                      onClick={() => { setStackFilter('all'); setPage(1); }}
                    >
                      {tr(lang, '全部', 'All')}
                    </button>
                    {stackTypes.map((st) => {
                      const stLabel =
                        lang === 'en'
                          ? st.id === 'item'
                            ? 'Items'
                            : st.id === 'fluid'
                              ? 'Fluids'
                              : st.id === 'essentia'
                                ? 'Essentia'
                                : st.displayName
                          : st.displayName;
                      return (
                        <button
                          type="button"
                          key={st.id}
                          class={`gd-seg-btn ${stackFilter === st.id ? 'active' : ''}`}
                          onClick={() => { setStackFilter(st.id); setPage(1); }}
                        >
                          {stLabel}
                        </button>
                      );
                    })}
                  </div>

                  <button
                    type="button"
                    class={`btn btn-xs ${craftableOnly ? 'accent' : ''}`}
                    onClick={() => { setCraftableOnly(!craftableOnly); setPage(1); }}
                  >
                    {tr(lang, '+ 仅可合成', '+ Craftable')}
                  </button>
                </div>

                <div class="row" style="gap:6px">
                  <select
                    style="padding:4px 8px;font-size:0.88rem"
                    value={sortBy}
                    onChange={(e) => setSortBy((e.target as HTMLSelectElement).value as 'count' | 'name' | 'flow')}
                  >
                    <option value="count">{tr(lang, '按数量', 'By Count')}</option>
                    <option value="name">{tr(lang, '按名称', 'By Name')}</option>
                    <option value="flow">{tr(lang, '按速率', 'By Flow')}</option>
                  </select>
                  <button
                    type="button"
                    class="btn btn-xs"
                    onClick={() => setSortDir(sortDir === 'desc' ? 'asc' : 'desc')}
                  >
                    {sortDir === 'desc' ? tr(lang, '降序 ↓', 'Desc ↓') : tr(lang, '升序 ↑', 'Asc ↑')}
                  </button>
                  <div class="gd-seg">
                    <button
                      type="button"
                      class={`gd-seg-btn ${viewMode === 'grid' ? 'active' : ''}`}
                      onClick={() => setViewMode('grid')}
                    >
                      {tr(lang, '方格', 'Grid')}
                    </button>
                    <button
                      type="button"
                      class={`gd-seg-btn ${viewMode === 'list' ? 'active' : ''}`}
                      onClick={() => setViewMode('list')}
                    >
                      {tr(lang, '列表', 'List')}
                    </button>
                  </div>
                </div>
              </div>

              {/* Compact Terminal Status Readout */}
              <div class="row" style="justify-content:space-between;margin-bottom:8px;font-size:0.85rem">
                <span class="muted mono-sm">
                  {loading
                    ? tr(lang, '同步 ME 存储中…', 'Syncing ME storage…')
                    : tr(
                        lang,
                        `显示 ${displayedItems.length} / ${totalStoredCount} 项${pinnedKeys.size > 0 ? ` · 置顶 ${pinnedKeys.size}` : ''}`,
                        `Showing ${displayedItems.length} / ${totalStoredCount} entries${pinnedKeys.size > 0 ? ` · Pinned ${pinnedKeys.size}` : ''}`
                      )}
                </span>
                <span class="muted" style="font-size:0.85rem">
                  {tr(lang, '提示：中键快速下单 · 右键操作菜单', 'Tip: Middle-click to craft · Right-click for menu')}
                </span>
              </div>

              <AeSlotGrid
                items={displayedItems}
                viewMode={viewMode}
                pinnedKeys={pinnedKeys}
                iconPreload={iconPreload}
                canCraft={canCraft}
                canTree={canTree}
                lang={lang}
                onTogglePin={togglePin}
                onOpenCraft={(item) => setCraftTarget(entryToCraftTarget(item))}
                onOpenTree={(item) => setTreeTarget(entryToCraftTarget(item))}
                onNotify={(m) => setNotice(m)}
              />

              {syncMode === 'paged' && pagedTotal > pageSize && (
                <div
                  class="row"
                  style="justify-content:center;margin-top:10px;padding-top:10px;border-top:1px solid var(--border)"
                >
                  <button type="button" class="btn btn-xs" disabled={page <= 1} onClick={() => setPage(page - 1)}>
                    {tr(lang, '上一页', 'Prev')}
                  </button>
                  <span class="badge">
                    {tr(
                      lang,
                      `第 ${page} / ${Math.ceil(pagedTotal / pageSize)} 页 · 共 ${pagedTotal} 项`,
                      `Page ${page} / ${Math.ceil(pagedTotal / pageSize)} · ${pagedTotal} items`
                    )}
                  </span>
                  <button type="button" class="btn btn-xs" disabled={page * pageSize >= pagedTotal} onClick={() => setPage(page + 1)}>
                    {tr(lang, '下一页', 'Next')}
                  </button>
                </div>
              )}
            </div>
          )}

          {subTab === 'crafting' && bridgeId && (
            <AeCraftingTermPanel
              bridgeId={bridgeId}
              items={allItemsList}
              access={terminalAccess}
              isOp={isOp}
              lang={lang}
              onToggleOverride={togglePhysicalTerminalRequirement}
              onSendToPattern={handleSendWorkbenchToPattern}
              onNotify={(m) => setNotice(m)}
            />
          )}

          {subTab === 'pattern' && bridgeId && (
            <AePatternTermPanel
              bridgeId={bridgeId}
              items={allItemsList}
              access={terminalAccess}
              isOp={isOp}
              supportsUltimate={supportsUltimate}
              initialDraft={patternDraft}
              lang={lang}
              onDraftConsumed={() => setPatternDraft(null)}
              onToggleOverride={togglePhysicalTerminalRequirement}
              onRefreshAccess={() => refreshTerminalAccess()}
              onNotify={(m) => setNotice(m)}
            />
          )}

          {subTab === 'interfaces' && bridgeId && (
            <AeInterfacePanel
              bridgeId={bridgeId}
              canCraft={canCraft}
              canManage={Boolean(terminalAccess?.interfaceManageUnlocked)}
              canPatternEdit={canPattern && Boolean(terminalAccess?.patternUnlocked)}
              lang={lang}
              onOpenCraft={(t) => setCraftTarget(t)}
              onOpenTree={(t) => setTreeTarget(t)}
              onLoadPatternToEditor={handleLoadPatternToEditor}
              onRefreshAccess={() => refreshTerminalAccess()}
              onNotify={(m) => setNotice(m)}
            />
          )}

          {subTab === 'cpus' && bridgeId && (
            <AeCpuPanel
              bridgeId={bridgeId}
              canControl={canCpuControl}
              lang={lang}
              onNotify={(m) => setNotice(m)}
            />
          )}

          {subTab === 'history' && bridgeId && (
            <AeOrderHistoryPanel
              bridgeId={bridgeId}
              canCraft={canCraft}
              lang={lang}
              onReorder={(t) => setCraftTarget(t)}
              onNotify={(m) => setNotice(m)}
            />
          )}
        </>
      )}

      {craftTarget && bridgeId && (
        <AeCraftModal
          bridgeId={bridgeId}
          target={craftTarget}
          supportsIgnoreMissing={supportsIgnoreMissing}
          lang={lang}
          onClose={() => setCraftTarget(null)}
          onSubmitted={(m) => setNotice(m)}
        />
      )}

      {treeTarget && bridgeId && (
        <AeCraftTreeModal
          bridgeId={bridgeId}
          target={treeTarget}
          lang={lang}
          onClose={() => setTreeTarget(null)}
          onOpenCraft={(t) => setCraftTarget(t)}
        />
      )}
    </div>
  );
}
