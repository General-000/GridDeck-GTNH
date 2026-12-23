import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

type GtsrTab = 'hubs' | 'drills' | 'clusters' | 'tcds';
type HubKindFilter = 'all' | 'steam' | 'water';

interface HubNodeRow {
  idx: number;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  mode: 'input' | 'output';
  out: boolean;
  modeLocked: boolean;
  rate: number;
  ratePct: number;
  maxRate: number;
  stored: number;
  capacity: number;
  maxCap: number;
  capPct: number;
  fluid: string;
  type: string;
  auto: boolean;
}

interface HubArrayRow {
  kind: 'steam' | 'water';
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  stored: number;
  capacity: number;
  fluidName: string;
  active: boolean;
  formed: boolean;
  boundNodes: HubNodeRow[];
}

interface DrillNodeRow {
  idx: number;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  working: boolean;
  isMiner: boolean;
  tier: number;
}

interface DrillingHubRow {
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  steamCost: number;
  steamInsufficient: boolean;
  superheated: boolean;
  active: boolean;
  boundNodes: DrillNodeRow[];
}

interface ClusterRow {
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  formed: boolean;
  heatPct: number;
  steamPerSec: number;
  lubePerSec: number;
  steamShortage: boolean;
  lubeShortage: boolean;
  firstFailingLink: string;
  firstFailingLinkIndex: number;
  orePerSec: number;
  boostersActive: number;
  boostersFailed: number;
  segmentCount: number;
}

interface TcdsRow {
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  heat: number;
  maxHeat: number;
  heatCap: string;
  outputTier: number;
  flow: number;
  efficiency: number;
  outputEquivalent: number;
  superheated: boolean;
  steamBuffer: number;
}

interface GtsrOverviewData {
  gtsrAvailable: boolean;
  version: string;
  truncated: boolean;
  summary: {
    total: number;
    hubs: number;
    steamHubs: number;
    waterHubs: number;
    drills: number;
    clusters: number;
    tcds: number;
    totalBoundNodes: number;
    warnings: number;
  };
  hubs: HubArrayRow[];
  drills: DrillingHubRow[];
  clusters: ClusterRow[];
  tcds: TcdsRow[];
}

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
}

function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function asStr(v: unknown, def = ''): string {
  return v === null || v === undefined ? def : String(v);
}

function asNum(v: unknown, def = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return def;
}

function coordId(dim: number, x: number, y: number, z: number): string {
  return `${dim}:${x}:${y}:${z}`;
}

function formatFluid(n: number): string {
  if (!Number.isFinite(n)) return '0';
  const abs = Math.abs(n);
  if (abs >= 1e9) return `${(n / 1e9).toFixed(2)}G`;
  if (abs >= 1e6) return `${(n / 1e6).toFixed(2)}M`;
  if (abs >= 1e3) return `${(n / 1e3).toFixed(1)}K`;
  return String(Math.round(n));
}

function parseOverview(payload: unknown): GtsrOverviewData {
  const p = asRec(payload);
  const hubs: HubArrayRow[] = asArr(p.hubs).map((item) => {
    const r = asRec(item);
    const kind = asStr(r.kind).toLowerCase() === 'water' ? 'water' : 'steam';
    const boundNodes: HubNodeRow[] = asArr(r.boundNodes).map((ni, idx) => {
      const nr = asRec(ni);
      const out = nr.out !== undefined ? Boolean(nr.out) : asStr(nr.mode).toLowerCase() === 'output';
      return {
        idx: asNum(nr.idx, idx),
        name: asStr(nr.name, ''),
        dim: asNum(nr.dim, 0),
        x: asNum(nr.x, 0),
        y: asNum(nr.y, 0),
        z: asNum(nr.z, 0),
        mode: out ? 'output' : 'input',
        out,
        modeLocked: Boolean(nr.modeLocked),
        rate: asNum(nr.rate, 0),
        ratePct: asNum(nr.ratePct, 0),
        maxRate: asNum(nr.maxRate, 0),
        stored: asNum(nr.stored, 0),
        capacity: asNum(nr.capacity, 0),
        maxCap: asNum(nr.maxCap, 0),
        capPct: asNum(nr.capPct, 0),
        fluid: asStr(nr.fluid, ''),
        type: asStr(nr.type, ''),
        auto: Boolean(nr.auto)
      };
    });
    return {
      kind,
      name: asStr(r.name, kind === 'water' ? 'Water Hub Array' : 'Steam Hub Array'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      stored: asNum(r.stored, 0),
      capacity: asNum(r.capacity, 0),
      fluidName: asStr(r.fluidName, kind),
      active: Boolean(r.active),
      formed: r.formed !== undefined ? Boolean(r.formed) : true,
      boundNodes
    };
  });

  const drills: DrillingHubRow[] = asArr(p.drills).map((item) => {
    const r = asRec(item);
    const boundNodes: DrillNodeRow[] = asArr(r.boundNodes).map((ni, idx) => {
      const nr = asRec(ni);
      return {
        idx: asNum(nr.idx, idx),
        name: asStr(nr.name, `#${idx + 1}`),
        dim: asNum(nr.dim, 0),
        x: asNum(nr.x, 0),
        y: asNum(nr.y, 0),
        z: asNum(nr.z, 0),
        active: Boolean(nr.active),
        working: Boolean(nr.working),
        isMiner: Boolean(nr.isMiner),
        tier: asNum(nr.tier, 0)
      };
    });
    return {
      name: asStr(r.name, 'Singularity Drilling Hub'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      steamCost: asNum(r.steamCost, 0),
      steamInsufficient: Boolean(r.steamInsufficient),
      superheated: Boolean(r.superheated),
      active: Boolean(r.active),
      boundNodes
    };
  });

  const clusters: ClusterRow[] = asArr(p.clusters).map((item) => {
    const r = asRec(item);
    return {
      name: asStr(r.name, 'Steam Mineral Logistics Cluster'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      active: Boolean(r.active),
      formed: r.formed !== undefined ? Boolean(r.formed) : true,
      heatPct: asNum(r.heatPct, 0),
      steamPerSec: asNum(r.steamPerSec, 0),
      lubePerSec: asNum(r.lubePerSec, 0),
      steamShortage: Boolean(r.steamShortage),
      lubeShortage: Boolean(r.lubeShortage),
      firstFailingLink: asStr(r.firstFailingLink, ''),
      firstFailingLinkIndex: asNum(r.firstFailingLinkIndex, 0),
      orePerSec: asNum(r.orePerSec, 0),
      boostersActive: asNum(r.boostersActive, 0),
      boostersFailed: asNum(r.boostersFailed, 0),
      segmentCount: asNum(r.segmentCount, 0)
    };
  });

  const tcds: TcdsRow[] = asArr(p.tcds).map((item) => {
    const r = asRec(item);
    return {
      name: asStr(r.name, 'TCDS Generator'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      active: Boolean(r.active),
      heat: asNum(r.heat, 0),
      maxHeat: asNum(r.maxHeat, 0),
      heatCap: asStr(r.heatCap, ''),
      outputTier: asNum(r.outputTier, 100),
      flow: asNum(r.flow, 1),
      efficiency: asNum(r.efficiency, 1),
      outputEquivalent: asNum(r.outputEquivalent, 0),
      superheated: Boolean(r.superheated),
      steamBuffer: asNum(r.steamBuffer, 0)
    };
  });

  const sum = asRec(p.summary);
  const warnings = asNum(
    sum.warnings,
    drills.filter((d) => d.steamInsufficient).length +
      clusters.filter((c) => c.steamShortage || c.lubeShortage || c.boostersFailed > 0).length
  );

  return {
    gtsrAvailable: Boolean(p.gtsrAvailable),
    version: asStr(p.version, 'unknown'),
    truncated: Boolean(p.truncated),
    summary: {
      total: asNum(sum.total, hubs.length + drills.length + clusters.length + tcds.length),
      hubs: asNum(sum.hubs, hubs.length),
      steamHubs: asNum(sum.steamHubs, hubs.filter((h) => h.kind === 'steam').length),
      waterHubs: asNum(sum.waterHubs, hubs.filter((h) => h.kind === 'water').length),
      drills: asNum(sum.drills, drills.length),
      clusters: asNum(sum.clusters, clusters.length),
      tcds: asNum(sum.tcds, tcds.length),
      totalBoundNodes: asNum(
        sum.totalBoundNodes,
        hubs.reduce((s, h) => s + h.boundNodes.length, 0) + drills.reduce((s, d) => s + d.boundNodes.length, 0)
      ),
      warnings
    },
    hubs,
    drills,
    clusters,
    tcds
  };
}

function initialTabFromHint(subTab?: string): GtsrTab {
  if (subTab === 'drills' || subTab === 'clusters' || subTab === 'tcds' || subTab === 'hubs') {
    return subTab;
  }
  return 'hubs';
}

export default function GtsrHubPanel(props: PanelProps) {
  const { hello, lang, browsingMode, routeHint, onFocusInRts } = props;
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canEdit = !isGuest && !browsingMode;

  const [tab, setTab] = useState<GtsrTab>(() => initialTabFromHint(routeHint?.subTab));
  const [hubKindFilter, setHubKindFilter] = useState<HubKindFilter>('all');
  const [query, setQuery] = useState('');
  const [data, setData] = useState<GtsrOverviewData>(() => parseOverview({}));
  const [loading, setLoading] = useState(false);
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  // Inline edit draft maps (preserved across periodic background refresh)
  const [renameDrafts, setRenameDrafts] = useState<Record<string, string>>({});
  const [rateDrafts, setRateDrafts] = useState<Record<string, string>>({});
  const [capDrafts, setCapDrafts] = useState<Record<string, string>>({});
  const [tcdsFlowDrafts, setTcdsFlowDrafts] = useState<Record<string, number>>({});

  useEffect(() => {
    if (routeHint?.subTab) {
      setTab(initialTabFromHint(routeHint.subTab));
    }
  }, [routeHint?.subTab]);

  async function refresh(silent = false) {
    if (!silent) setLoading(true);
    try {
      const res = await socket.request('ext.gtsr.overview', { payload: {} }, 7000);
      const parsed = parseOverview(res.payload);
      setData(parsed);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoading(false);
    }
  }

  useEffect(() => {
    refresh(false);
    const timer = window.setInterval(() => refresh(true), 5000);
    return () => window.clearInterval(timer);
  }, []);

  async function sendHubAction(
    hub: HubArrayRow,
    node: HubNodeRow,
    op: 'rename' | 'set_mode' | 'set_rate' | 'set_capacity' | 'set_auto',
    extra: Record<string, unknown>,
    key: string
  ) {
    if (!canEdit) return;
    setBusyKey(key);
    try {
      const res = await socket.request(
        'ext.gtsr.hub.action',
        {
          payload: {
            hubDim: hub.dim,
            hubX: hub.x,
            hubY: hub.y,
            hubZ: hub.z,
            nodeDim: node.dim,
            nodeX: node.x,
            nodeY: node.y,
            nodeZ: node.z,
            op,
            ...extra
          }
        },
        6000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Hub node updated' : '枢纽节点已更新'));
      setErr('');
      await refresh(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyKey(null);
    }
  }

  async function sendDrillAction(
    hub: DrillingHubRow,
    node: DrillNodeRow,
    op: 'toggle' | 'rename',
    extra: Record<string, unknown>,
    key: string
  ) {
    if (!canEdit) return;
    setBusyKey(key);
    try {
      const res = await socket.request(
        'ext.gtsr.drill.action',
        {
          payload: {
            hubDim: hub.dim,
            hubX: hub.x,
            hubY: hub.y,
            hubZ: hub.z,
            nodeDim: node.dim,
            nodeX: node.x,
            nodeY: node.y,
            nodeZ: node.z,
            op,
            ...extra
          }
        },
        6000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Drill node updated' : '钻井节点已更新'));
      setErr('');
      await refresh(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyKey(null);
    }
  }

  async function sendTcdsFlow(t: TcdsRow, flow: number) {
    if (!canEdit) return;
    const key = `tcds:${coordId(t.dim, t.x, t.y, t.z)}`;
    const clamped = Math.max(1, Math.min(1_000_000, Math.round(flow)));
    setBusyKey(key);
    try {
      const res = await socket.request(
        'ext.gtsr.tcds.flow',
        { payload: { dim: t.dim, x: t.x, y: t.y, z: t.z, flow: clamped } },
        6000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? `TCDS flow set to ${clamped}` : `TCDS 流量已设为 ${clamped}`));
      setErr('');
      await refresh(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyKey(null);
    }
  }

  const normalizedQuery = query.trim().toLowerCase();

  const filteredHubs = useMemo(() => {
    return data.hubs.filter((h) => {
      if (hubKindFilter !== 'all' && h.kind !== hubKindFilter) return false;
      if (!normalizedQuery) return true;
      const hay = `${h.name} ${h.fluidName} ${h.dim} ${h.x} ${h.y} ${h.z}`.toLowerCase();
      if (hay.includes(normalizedQuery)) return true;
      return h.boundNodes.some((n) =>
        `${n.name} ${n.type} ${n.fluid} ${n.dim} ${n.x} ${n.y} ${n.z}`.toLowerCase().includes(normalizedQuery)
      );
    });
  }, [data.hubs, hubKindFilter, normalizedQuery]);

  const filteredDrills = useMemo(() => {
    if (!normalizedQuery) return data.drills;
    return data.drills.filter((d) => {
      const hay = `${d.name} ${d.dim} ${d.x} ${d.y} ${d.z}`.toLowerCase();
      if (hay.includes(normalizedQuery)) return true;
      return d.boundNodes.some((n) => `${n.name} ${n.dim} ${n.x} ${n.y} ${n.z}`.toLowerCase().includes(normalizedQuery));
    });
  }, [data.drills, normalizedQuery]);

  const filteredClusters = useMemo(() => {
    if (!normalizedQuery) return data.clusters;
    return data.clusters.filter((c) =>
      `${c.name} ${c.firstFailingLink} ${c.dim} ${c.x} ${c.y} ${c.z}`.toLowerCase().includes(normalizedQuery)
    );
  }, [data.clusters, normalizedQuery]);

  const filteredTcds = useMemo(() => {
    if (!normalizedQuery) return data.tcds;
    return data.tcds.filter((t) => `${t.name} ${t.dim} ${t.x} ${t.y} ${t.z}`.toLowerCase().includes(normalizedQuery));
  }, [data.tcds, normalizedQuery]);

  const tabs: Array<{ id: GtsrTab; zh: string; en: string; count: number; warn?: boolean }> = [
    { id: 'hubs', zh: '蒸汽与蓄水枢纽', en: 'Steam & Water Hubs', count: data.summary.hubs },
    {
      id: 'drills',
      zh: '奇点钻井枢纽',
      en: 'Singularity Drilling',
      count: data.summary.drills,
      warn: data.drills.some((d) => d.steamInsufficient)
    },
    {
      id: 'clusters',
      zh: '矿物物流集群',
      en: 'Mineral Logistics',
      count: data.summary.clusters,
      warn: data.clusters.some((c) => c.steamShortage || c.lubeShortage || c.boostersFailed > 0)
    },
    { id: 'tcds', zh: 'TCDS 致密蒸汽', en: 'TCDS Dense Steam', count: data.summary.tcds }
  ];

  function renderFocusBtn(dim: number, x: number, y: number, z: number, label: string) {
    if (!onFocusInRts) return null;
    return (
      <button
        class="btn btn-xs"
        style="font-size:0.85rem"
        onClick={() => onFocusInRts({ dim, x, y, z, label })}
      >
        🎯 {isEn ? '3D Focus' : '3D 定位'}
      </button>
    );
  }

  return (
    <div>
      {/* Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="terminal" size={18} />
            <span>{isEn ? 'GT Steam Reborn — Web HubTerminal' : '蒸汽枢纽终端 (GTSR)'}</span>
            {data.version && data.version !== 'not_loaded' && (
              <span class="badge b-info" style="font-size:0.85rem">v{data.version.replace(/^v/i, '')}</span>
            )}
            {!canEdit && (
              <span class="badge b-warn" style="font-size:0.85rem">
                {isGuest ? (isEn ? 'Guest Read-Only' : '访客只读') : (isEn ? 'Browsing Read-Only' : '浏览模式只读')}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:0.9rem">
            {isEn
              ? 'Manage Steam/Water Hub Arrays, Singularity Drilling Hubs, Mineral Logistics Clusters & TCDS flow setpoints (teleport/recycle disabled for safety).'
              : '集中监控与安全操控蒸汽/蓄水枢纽阵列、奇点钻井枢纽、蒸汽矿物物流集群与 TCDS 致密蒸汽发生器（已禁高危传送/回收）。'}
          </div>
        </div>
        <div class="row" style="gap:8px">
          <button class="btn primary" disabled={loading} onClick={() => refresh(false)}>
            {loading ? (isEn ? 'Scanning…' : '扫描中…') : (isEn ? 'Refresh' : '立即刷新')}
          </button>
        </div>
      </div>

      {/* KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Steam / Water Hubs' : '蒸汽 / 蓄水枢纽'}</div>
          <div class="gd-kpi-big c-cyan">{data.summary.hubs}</div>
          <div class="muted" style="font-size:0.85rem">
            {isEn
              ? `${data.summary.steamHubs} Steam · ${data.summary.waterHubs} Water`
              : `蒸汽 ${data.summary.steamHubs} · 蓄水 ${data.summary.waterHubs}`}
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Drilling Hubs & Bound Nodes' : '钻井枢纽 / 绑定节点'}</div>
          <div class="gd-kpi-big c-ok">{data.summary.drills}</div>
          <div class="muted" style="font-size:0.85rem">
            {isEn ? `${data.summary.totalBoundNodes} bound nodes` : `共绑定 ${data.summary.totalBoundNodes} 个节点`}
          </div>
        </div>
        <div class="gd-kpi-card" style={data.summary.warnings > 0 ? 'border-color:var(--amber)' : ''}>
          <div class="gd-kpi-label">{isEn ? 'Logistics Clusters' : '矿物物流集群'}</div>
          <div class={`gd-kpi-big ${data.summary.warnings > 0 ? 'c-warn' : ''}`}>{data.summary.clusters}</div>
          <div class="muted" style="font-size:0.85rem">
            {data.summary.warnings > 0
              ? (isEn ? `${data.summary.warnings} active warning(s)` : `存在 ${data.summary.warnings} 项异常告警`)
              : (isEn ? 'All nominal' : '供汽与增压正常')}
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'TCDS Generators' : 'TCDS 致密蒸汽发生器'}</div>
          <div class="gd-kpi-big">{data.summary.tcds}</div>
          <div class="muted" style="font-size:0.85rem">
            {data.truncated
              ? (isEn ? 'Scan cap reached' : '已达单轮扫描上限')
              : (isEn ? 'Live loaded chunks' : '已加载区块实时同步')}
          </div>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span style="font-size:0.9rem">{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px;font-size:0.9rem">{err}</div>
      )}

      {/* 4-Tab Bar + Search */}
      <div class="card" style="padding:10px 14px">
        <div class="row" style="justify-content:space-between;gap:10px;align-items:center">
          <div class="gd-tabbar" style="margin-bottom:0">
            {tabs.map((t) => (
              <button
                key={t.id}
                class={`gd-tab ${tab === t.id ? 'active' : ''}`}
                style="font-size:0.9rem"
                onClick={() => setTab(t.id)}
              >
                <span>{isEn ? t.en : t.zh}</span>
                <span class="badge" style="font-size:0.85rem;margin-left:6px">{t.count}</span>
                {t.warn && <span class="badge b-warn" style="font-size:0.85rem;margin-left:4px">!</span>}
              </button>
            ))}
          </div>

          <div class="row" style="gap:8px">
            {tab === 'hubs' && (
              <div class="row" style="gap:4px">
                {(['all', 'steam', 'water'] as HubKindFilter[]).map((k) => (
                  <button
                    key={k}
                    class={`btn btn-xs ${hubKindFilter === k ? 'active' : ''}`}
                    style="font-size:0.85rem"
                    onClick={() => setHubKindFilter(k)}
                  >
                    {k === 'all'
                      ? (isEn ? 'All' : '全部')
                      : k === 'steam'
                        ? (isEn ? 'Steam' : '蒸汽')
                        : (isEn ? 'Water' : '蓄水')}
                  </button>
                ))}
              </div>
            )}
            <input
              type="text"
              style="width:220px;font-size:0.9rem"
              placeholder={isEn ? 'Filter name / node / coord…' : '筛选控制器 / 节点 / 坐标…'}
              value={query}
              onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
              onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
            />
          </div>
        </div>
      </div>

      {/* TAB 1: Steam & Water Hub Arrays */}
      {tab === 'hubs' && (
        <div>
          {filteredHubs.length === 0 ? (
            <div class="card muted" style="text-align:center;padding:34px;font-size:0.92rem">
              {loading
                ? (isEn ? 'Scanning Steam/Water Hub Arrays…' : '正在扫描蒸汽与蓄水枢纽阵列…')
                : (isEn ? 'No loaded Steam/Water Hub Arrays found.' : '当前已加载区块中未发现蒸汽或蓄水枢纽阵列')}
            </div>
          ) : (
            filteredHubs.map((hub) => {
              const hKey = coordId(hub.dim, hub.x, hub.y, hub.z);
              const fillPct = hub.capacity > 0 ? Math.min(100, Math.round((hub.stored / hub.capacity) * 100)) : 0;
              return (
                <div class="card" key={hKey}>
                  <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:10px">
                    <div class="row" style="gap:8px;align-items:center">
                      <span class={`badge ${hub.kind === 'water' ? 'b-info' : 'b-warn'}`} style="font-size:0.85rem">
                        {hub.kind === 'water' ? (isEn ? 'Water Hub' : '蓄水枢纽') : (isEn ? 'Steam Hub' : '蒸汽枢纽')}
                      </span>
                      <strong style="font-size:1rem">{hub.name}</strong>
                      <span class={`gd-pill ${hub.active ? 'pill-ok' : 'pill-warn'}`} style="font-size:0.85rem">
                        {hub.active ? (isEn ? 'Active' : '运行中') : (isEn ? 'Idle' : '待机')}
                      </span>
                      {!hub.formed && (
                        <span class="badge b-err" style="font-size:0.85rem">{isEn ? 'Unformed' : '未成型'}</span>
                      )}
                      {hub.fluidName && (
                        <span class="badge" style="font-size:0.85rem">{hub.fluidName}</span>
                      )}
                    </div>
                    <div class="row" style="gap:8px;align-items:center">
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {isEn ? `Dim ${hub.dim}` : `维度 ${hub.dim}`} ({hub.x}, {hub.y}, {hub.z})
                      </span>
                      {renderFocusBtn(hub.dim, hub.x, hub.y, hub.z, hub.name)}
                    </div>
                  </div>

                  {/* Storage Bar */}
                  <div style="margin-bottom:12px">
                    <div class="row" style="justify-content:space-between;font-size:0.88rem;margin-bottom:4px">
                      <span class="muted">{isEn ? 'Buffer Storage' : '枢纽总储量'}</span>
                      <span class="mono-sm">
                        {formatFluid(hub.stored)} / {formatFluid(hub.capacity)} L ({fillPct}%)
                      </span>
                    </div>
                    <div class="ae-progress-track">
                      <div class="ae-progress-fill" style={`width:${fillPct}%`} />
                    </div>
                  </div>

                  {/* Bound Nodes Table */}
                  {hub.boundNodes.length === 0 ? (
                    <div class="muted" style="font-size:0.88rem;padding:8px 0">
                      {isEn ? 'No bound cache nodes.' : '暂未绑定缓存节点'}
                    </div>
                  ) : (
                    <div class="gd-table-wrap">
                      <table>
                        <thead>
                          <tr>
                            <th style="width:42px">#</th>
                            <th>{isEn ? 'Node Name' : '节点名称'}</th>
                            <th>{isEn ? 'Coordinates' : '坐标'}</th>
                            <th>{isEn ? 'Mode' : '模式'}</th>
                            <th>{isEn ? 'Rate (L/t)' : '传输速率 (L/t)'}</th>
                            <th>{isEn ? 'Capacity (L)' : '容量上限 (L)'}</th>
                            <th>{isEn ? 'Auto' : '自动输出'}</th>
                            <th style="width:110px">{isEn ? 'Locate' : '定位'}</th>
                          </tr>
                        </thead>
                        <tbody>
                          {hub.boundNodes.map((node) => {
                            const nKey = `${hKey}:${coordId(node.dim, node.x, node.y, node.z)}:${node.idx}`;
                            const nameVal = renameDrafts[nKey] !== undefined ? renameDrafts[nKey] : node.name;
                            const rateVal = rateDrafts[nKey] !== undefined ? rateDrafts[nKey] : String(node.rate);
                            const capVal = capDrafts[nKey] !== undefined ? capDrafts[nKey] : String(node.capacity);
                            return (
                              <tr key={nKey}>
                                <td class="mono-sm" style="font-size:0.85rem">{node.idx + 1}</td>
                                <td>
                                  {canEdit ? (
                                    <div class="row" style="gap:4px;flex-wrap:nowrap">
                                      <input
                                        type="text"
                                        style="width:140px;font-size:0.85rem"
                                        value={nameVal}
                                        onInput={(e) =>
                                          setRenameDrafts((prev) => ({
                                            ...prev,
                                            [nKey]: (e.target as HTMLInputElement).value
                                          }))
                                        }
                                      />
                                      <button
                                        class="btn btn-xs"
                                        style="font-size:0.85rem"
                                        disabled={busyKey === `${nKey}:rename`}
                                        onClick={() =>
                                          sendHubAction(hub, node, 'rename', { name: nameVal }, `${nKey}:rename`)
                                        }
                                      >
                                        {isEn ? 'Save' : '改名'}
                                      </button>
                                    </div>
                                  ) : (
                                    <span style="font-size:0.9rem">{node.name || node.type || `#${node.idx + 1}`}</span>
                                  )}
                                </td>
                                <td class="mono-sm" style="font-size:0.85rem">
                                  D{node.dim} ({node.x}, {node.y}, {node.z})
                                </td>
                                <td>
                                  {canEdit && !node.modeLocked ? (
                                    <button
                                      class={`btn btn-xs ${node.out ? 'primary' : ''}`}
                                      style="font-size:0.85rem"
                                      disabled={busyKey === `${nKey}:mode`}
                                      onClick={() =>
                                        sendHubAction(hub, node, 'set_mode', { out: !node.out }, `${nKey}:mode`)
                                      }
                                    >
                                      {node.out ? (isEn ? 'Output' : '输出') : (isEn ? 'Input' : '输入')}
                                    </button>
                                  ) : (
                                    <span class={`badge ${node.out ? 'b-ok' : 'b-info'}`} style="font-size:0.85rem">
                                      {node.out ? (isEn ? 'Output' : '输出') : (isEn ? 'Input' : '输入')}
                                      {node.modeLocked ? ' 🔒' : ''}
                                    </span>
                                  )}
                                </td>
                                <td>
                                  {canEdit ? (
                                    <div class="row" style="gap:4px;flex-wrap:nowrap">
                                      <input
                                        type="number"
                                        min={0}
                                        style="width:92px;font-size:0.85rem"
                                        value={rateVal}
                                        onInput={(e) =>
                                          setRateDrafts((prev) => ({
                                            ...prev,
                                            [nKey]: (e.target as HTMLInputElement).value
                                          }))
                                        }
                                      />
                                      <button
                                        class="btn btn-xs"
                                        style="font-size:0.85rem"
                                        disabled={busyKey === `${nKey}:rate`}
                                        onClick={() =>
                                          sendHubAction(
                                            hub,
                                            node,
                                            'set_rate',
                                            { rate: Math.max(0, Math.floor(Number(rateVal) || 0)) },
                                            `${nKey}:rate`
                                          )
                                        }
                                      >
                                        ✓
                                      </button>
                                    </div>
                                  ) : (
                                    <span class="mono-sm" style="font-size:0.85rem">{formatFluid(node.rate)}</span>
                                  )}
                                </td>
                                <td>
                                  {canEdit ? (
                                    <div class="row" style="gap:4px;flex-wrap:nowrap">
                                      <input
                                        type="number"
                                        min={0}
                                        style="width:105px;font-size:0.85rem"
                                        value={capVal}
                                        onInput={(e) =>
                                          setCapDrafts((prev) => ({
                                            ...prev,
                                            [nKey]: (e.target as HTMLInputElement).value
                                          }))
                                        }
                                      />
                                      <button
                                        class="btn btn-xs"
                                        style="font-size:0.85rem"
                                        disabled={busyKey === `${nKey}:cap`}
                                        onClick={() =>
                                          sendHubAction(
                                            hub,
                                            node,
                                            'set_capacity',
                                            { capacity: Math.max(0, Math.floor(Number(capVal) || 0)) },
                                            `${nKey}:cap`
                                          )
                                        }
                                      >
                                        ✓
                                      </button>
                                    </div>
                                  ) : (
                                    <span class="mono-sm" style="font-size:0.85rem">
                                      {formatFluid(node.stored)} / {formatFluid(node.capacity)}
                                    </span>
                                  )}
                                </td>
                                <td>
                                  {canEdit ? (
                                    <button
                                      class={`btn btn-xs ${node.auto ? 'primary' : ''}`}
                                      style="font-size:0.85rem"
                                      disabled={busyKey === `${nKey}:auto`}
                                      onClick={() =>
                                        sendHubAction(hub, node, 'set_auto', { auto: !node.auto }, `${nKey}:auto`)
                                      }
                                    >
                                      {node.auto ? (isEn ? 'ON' : '开') : (isEn ? 'OFF' : '关')}
                                    </button>
                                  ) : (
                                    <span class={`badge ${node.auto ? 'b-ok' : ''}`} style="font-size:0.85rem">
                                      {node.auto ? (isEn ? 'ON' : '开') : (isEn ? 'OFF' : '关')}
                                    </span>
                                  )}
                                </td>
                                <td>{renderFocusBtn(node.dim, node.x, node.y, node.z, node.name || hub.name)}</td>
                              </tr>
                            );
                          })}
                        </tbody>
                      </table>
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      )}

      {/* TAB 2: Singularity Drilling Hub */}
      {tab === 'drills' && (
        <div>
          {filteredDrills.length === 0 ? (
            <div class="card muted" style="text-align:center;padding:34px;font-size:0.92rem">
              {loading
                ? (isEn ? 'Scanning Singularity Drilling Hubs…' : '正在扫描奇点钻井枢纽…')
                : (isEn ? 'No loaded Singularity Drilling Hubs found.' : '当前已加载区块中未发现奇点钻井枢纽')}
            </div>
          ) : (
            filteredDrills.map((hub) => {
              const hKey = coordId(hub.dim, hub.x, hub.y, hub.z);
              return (
                <div class="card" key={hKey} style={hub.steamInsufficient ? 'border-color:var(--red)' : ''}>
                  <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:10px">
                    <div class="row" style="gap:8px;align-items:center">
                      <strong style="font-size:1rem">{hub.name}</strong>
                      <span class={`gd-pill ${hub.active ? 'pill-ok' : 'pill-warn'}`} style="font-size:0.85rem">
                        {hub.active ? (isEn ? 'Running' : '运行中') : (isEn ? 'Idle' : '待机')}
                      </span>
                      {hub.superheated && (
                        <span class="badge b-info" style="font-size:0.85rem">{isEn ? 'Superheated' : '过热蒸汽'}</span>
                      )}
                      {hub.steamInsufficient && (
                        <span class="badge b-err" style="font-size:0.85rem">
                          ⚠ {isEn ? 'Steam Insufficient' : '蒸汽不足'}
                        </span>
                      )}
                      <span class="badge" style="font-size:0.85rem">
                        {isEn ? `Steam: ${hub.steamCost} L/s` : `耗汽: ${hub.steamCost} L/s`}
                      </span>
                    </div>
                    <div class="row" style="gap:8px;align-items:center">
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {isEn ? `Dim ${hub.dim}` : `维度 ${hub.dim}`} ({hub.x}, {hub.y}, {hub.z})
                      </span>
                      {renderFocusBtn(hub.dim, hub.x, hub.y, hub.z, hub.name)}
                    </div>
                  </div>

                  {hub.boundNodes.length === 0 ? (
                    <div class="muted" style="font-size:0.88rem;padding:8px 0">
                      {isEn ? 'No bound drilling/mining nodes.' : '暂未绑定远程钻井/采矿节点'}
                    </div>
                  ) : (
                    <div class="gd-table-wrap">
                      <table>
                        <thead>
                          <tr>
                            <th style="width:42px">#</th>
                            <th>{isEn ? 'Type / Tier' : '类型 / 阶层'}</th>
                            <th>{isEn ? 'Node Name' : '节点名称'}</th>
                            <th>{isEn ? 'Status' : '状态'}</th>
                            <th>{isEn ? 'Coordinates' : '坐标'}</th>
                            <th style="width:180px">{isEn ? 'Actions' : '操作'}</th>
                          </tr>
                        </thead>
                        <tbody>
                          {hub.boundNodes.map((node) => {
                            const nKey = `drill:${hKey}:${coordId(node.dim, node.x, node.y, node.z)}:${node.idx}`;
                            const nameVal = renameDrafts[nKey] !== undefined ? renameDrafts[nKey] : node.name;
                            return (
                              <tr key={nKey}>
                                <td class="mono-sm" style="font-size:0.85rem">{node.idx + 1}</td>
                                <td>
                                  <span class="badge b-info" style="font-size:0.85rem">
                                    {node.isMiner ? (isEn ? 'Miner' : '矿机') : (isEn ? 'Drill' : '钻井')} T{node.tier}
                                  </span>
                                </td>
                                <td>
                                  {canEdit ? (
                                    <div class="row" style="gap:4px;flex-wrap:nowrap">
                                      <input
                                        type="text"
                                        style="width:150px;font-size:0.85rem"
                                        value={nameVal}
                                        onInput={(e) =>
                                          setRenameDrafts((prev) => ({
                                            ...prev,
                                            [nKey]: (e.target as HTMLInputElement).value
                                          }))
                                        }
                                      />
                                      <button
                                        class="btn btn-xs"
                                        style="font-size:0.85rem"
                                        disabled={busyKey === `${nKey}:rename`}
                                        onClick={() =>
                                          sendDrillAction(hub, node, 'rename', { name: nameVal }, `${nKey}:rename`)
                                        }
                                      >
                                        {isEn ? 'Save' : '改名'}
                                      </button>
                                    </div>
                                  ) : (
                                    <span style="font-size:0.9rem">{node.name}</span>
                                  )}
                                </td>
                                <td>
                                  <span
                                    class={`gd-pill ${
                                      node.working ? 'pill-ok' : node.active ? 'pill-warn' : 'pill-err'
                                    }`}
                                    style="font-size:0.85rem"
                                  >
                                    {node.working
                                      ? (isEn ? 'Working' : '作业中')
                                      : node.active
                                        ? (isEn ? 'Enabled' : '待机')
                                        : (isEn ? 'Paused' : '已暂停')}
                                  </span>
                                </td>
                                <td class="mono-sm" style="font-size:0.85rem">
                                  D{node.dim} ({node.x}, {node.y}, {node.z})
                                </td>
                                <td>
                                  <div class="row" style="gap:6px;flex-wrap:nowrap">
                                    {canEdit && (
                                      <button
                                        class={`btn btn-xs ${node.active ? 'danger' : 'primary'}`}
                                        style="font-size:0.85rem"
                                        disabled={busyKey === `${nKey}:toggle`}
                                        onClick={() =>
                                          sendDrillAction(
                                            hub,
                                            node,
                                            'toggle',
                                            { active: !node.active },
                                            `${nKey}:toggle`
                                          )
                                        }
                                      >
                                        {node.active ? (isEn ? 'Pause' : '暂停') : (isEn ? 'Start' : '启动')}
                                      </button>
                                    )}
                                    {renderFocusBtn(node.dim, node.x, node.y, node.z, node.name)}
                                  </div>
                                </td>
                              </tr>
                            );
                          })}
                        </tbody>
                      </table>
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      )}

      {/* TAB 3: Steam Mineral Logistics Cluster */}
      {tab === 'clusters' && (
        <div class="card">
          {filteredClusters.length === 0 ? (
            <div class="muted" style="text-align:center;padding:34px;font-size:0.92rem">
              {loading
                ? (isEn ? 'Scanning Mineral Logistics Clusters…' : '正在扫描蒸汽矿物物流集群…')
                : (isEn ? 'No loaded Mineral Logistics Clusters found.' : '当前已加载区块中未发现蒸汽矿物物流集群')}
            </div>
          ) : (
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Cluster' : '物流集群'}</th>
                    <th>{isEn ? 'Status' : '状态'}</th>
                    <th>{isEn ? 'Heat' : '预热'}</th>
                    <th>{isEn ? 'Steam / Lube' : '蒸汽 / 润滑 (L/s)'}</th>
                    <th>{isEn ? 'Throughput' : '矿石吞吐'}</th>
                    <th>{isEn ? 'Boosters / Segs' : '增压器 / 段数'}</th>
                    <th>{isEn ? 'Diagnostics' : '告警诊断'}</th>
                    <th style="width:110px">{isEn ? 'Locate' : '定位'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredClusters.map((c) => {
                    const cKey = coordId(c.dim, c.x, c.y, c.z);
                    const hasWarn = c.steamShortage || c.lubeShortage || c.boostersFailed > 0 || Boolean(c.firstFailingLink);
                    return (
                      <tr key={cKey}>
                        <td>
                          <strong style="font-size:0.92rem">{c.name}</strong>
                          <div class="muted mono-sm" style="font-size:0.85rem">
                            D{c.dim} ({c.x}, {c.y}, {c.z})
                          </div>
                        </td>
                        <td>
                          <span class={`gd-pill ${c.active ? 'pill-ok' : 'pill-warn'}`} style="font-size:0.85rem">
                            {c.active ? (isEn ? 'Running' : '运行中') : (isEn ? 'Stopped' : '已停机')}
                          </span>
                          {!c.formed && (
                            <div style="margin-top:4px">
                              <span class="badge b-err" style="font-size:0.85rem">{isEn ? 'Unformed' : '未成型'}</span>
                            </div>
                          )}
                        </td>
                        <td style="min-width:110px">
                          <div class="mono-sm" style="font-size:0.85rem;margin-bottom:3px">{c.heatPct}%</div>
                          <div class="ae-progress-track">
                            <div class="ae-progress-fill" style={`width:${Math.max(0, Math.min(100, c.heatPct))}%`} />
                          </div>
                        </td>
                        <td class="mono-sm" style="font-size:0.85rem">
                          <div>{formatFluid(c.steamPerSec)} L/s</div>
                          <div class="muted">{formatFluid(c.lubePerSec)} L/s</div>
                        </td>
                        <td class="mono-sm c-cyan" style="font-size:0.88rem">
                          {c.orePerSec.toFixed(1)} {isEn ? 'ore/s' : '矿/秒'}
                        </td>
                        <td class="mono-sm" style="font-size:0.85rem">
                          <span class="badge b-ok" style="font-size:0.85rem">{c.boostersActive}</span>
                          {c.boostersFailed > 0 && (
                            <span class="badge b-err" style="font-size:0.85rem;margin-left:4px">
                              ✕ {c.boostersFailed}
                            </span>
                          )}
                          <div class="muted" style="font-size:0.85rem;margin-top:2px">
                            {isEn ? `${c.segmentCount} ext` : `${c.segmentCount} 扩展段`}
                          </div>
                        </td>
                        <td>
                          {!hasWarn ? (
                            <span class="badge b-ok" style="font-size:0.85rem">{isEn ? 'Healthy' : '正常'}</span>
                          ) : (
                            <div class="row" style="gap:4px">
                              {c.steamShortage && (
                                <span class="badge b-err" style="font-size:0.85rem">
                                  ⚠ {isEn ? 'Steam Shortage' : '蒸汽不足'}
                                </span>
                              )}
                              {c.lubeShortage && (
                                <span class="badge b-err" style="font-size:0.85rem">
                                  ⚠ {isEn ? 'Lube Shortage' : '润滑不足'}
                                </span>
                              )}
                              {c.boostersFailed > 0 && (
                                <span class="badge b-warn" style="font-size:0.85rem">
                                  ⚠ {isEn ? `${c.boostersFailed} Booster Fail` : `${c.boostersFailed} 增压故障`}
                                </span>
                              )}
                              {c.firstFailingLink && (
                                <span class="badge b-warn" style="font-size:0.85rem">
                                  {isEn ? `Link: ${c.firstFailingLink}` : `故障环节: ${c.firstFailingLink}`}
                                </span>
                              )}
                            </div>
                          )}
                        </td>
                        <td>{renderFocusBtn(c.dim, c.x, c.y, c.z, c.name)}</td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {/* TAB 4: TCDS Dense Steam Generator */}
      {tab === 'tcds' && (
        <div>
          {filteredTcds.length === 0 ? (
            <div class="card muted" style="text-align:center;padding:34px;font-size:0.92rem">
              {loading
                ? (isEn ? 'Scanning TCDS Generators…' : '正在扫描 TCDS 致密蒸汽发生器…')
                : (isEn ? 'No loaded TCDS Dense Steam Generators found.' : '当前已加载区块中未发现 TCDS 致密蒸汽发生器')}
            </div>
          ) : (
            filteredTcds.map((t) => {
              const tKey = coordId(t.dim, t.x, t.y, t.z);
              const draftFlow = tcdsFlowDrafts[tKey] !== undefined ? tcdsFlowDrafts[tKey] : t.flow;
              const heatPct = t.maxHeat > 0 ? Math.max(0, Math.min(100, Math.round((t.heat / t.maxHeat) * 100))) : 0;
              return (
                <div class="card" key={tKey}>
                  <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:12px">
                    <div class="row" style="gap:8px;align-items:center">
                      <strong style="font-size:1rem">{t.name}</strong>
                      <span class={`gd-pill ${t.active ? 'pill-ok' : 'pill-warn'}`} style="font-size:0.85rem">
                        {t.active ? (isEn ? 'Running' : '运行中') : (isEn ? 'Idle' : '待机')}
                      </span>
                      <span class="badge b-info" style="font-size:0.85rem">
                        {isEn ? `Tier ${t.outputTier}` : `输出阶层 ${t.outputTier}`}
                      </span>
                      {t.superheated && (
                        <span class="badge b-warn" style="font-size:0.85rem">{isEn ? 'Superheated' : '过热模式'}</span>
                      )}
                    </div>
                    <div class="row" style="gap:8px;align-items:center">
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {isEn ? `Dim ${t.dim}` : `维度 ${t.dim}`} ({t.x}, {t.y}, {t.z})
                      </span>
                      {renderFocusBtn(t.dim, t.x, t.y, t.z, t.name)}
                    </div>
                  </div>

                  <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
                    <div class="gd-kpi-mini">
                      <div class="muted" style="font-size:0.85rem">{isEn ? 'Core Heat' : '炉温'}</div>
                      <div class="gd-kpi-val c-warn" style="font-size:1.15rem">
                        {t.heat.toFixed(1)}
                        {t.heatCap ? <span class="gd-kpi-unit">/ {t.heatCap}</span> : null}
                      </div>
                      {t.maxHeat > 0 && (
                        <div class="ae-progress-track" style="margin-top:4px">
                          <div class="ae-progress-fill" style={`width:${heatPct}%`} />
                        </div>
                      )}
                    </div>
                    <div class="gd-kpi-mini">
                      <div class="muted" style="font-size:0.85rem">{isEn ? 'Current Flow' : '当前流量设定'}</div>
                      <div class="gd-kpi-val c-cyan" style="font-size:1.15rem">{t.flow}</div>
                      <div class="muted" style="font-size:0.85rem">
                        {isEn ? `Eff: ${(t.efficiency * 100).toFixed(1)}%` : `效率: ${(t.efficiency * 100).toFixed(1)}%`}
                      </div>
                    </div>
                    <div class="gd-kpi-mini">
                      <div class="muted" style="font-size:0.85rem">{isEn ? 'Steam Buffer' : '致密蒸汽缓存'}</div>
                      <div class="gd-kpi-val" style="font-size:1.15rem">{formatFluid(t.steamBuffer)} L</div>
                    </div>
                    <div class="gd-kpi-mini">
                      <div class="muted" style="font-size:0.85rem">{isEn ? 'Output Equiv.' : '蒸汽当量输出'}</div>
                      <div class="gd-kpi-val c-ok" style="font-size:1.15rem">{formatFluid(t.outputEquivalent)}</div>
                    </div>
                  </div>

                  {canEdit && (
                    <div class="gd-kpi-mini" style="padding:10px 12px">
                      <div class="row" style="justify-content:space-between;gap:10px;align-items:center">
                        <div class="row" style="gap:10px;align-items:center;flex:1;min-width:240px">
                          <span style="font-size:0.88rem;white-space:nowrap">
                            {isEn ? 'Flow Setpoint:' : '流量设定:'}
                          </span>
                          <input
                            type="range"
                            min={1}
                            max={5000}
                            step={10}
                            style="flex:1;min-width:140px"
                            value={Math.min(5000, Math.max(1, draftFlow))}
                            onInput={(e) =>
                              setTcdsFlowDrafts((prev) => ({
                                ...prev,
                                [tKey]: Number((e.target as HTMLInputElement).value) || 1
                              }))
                            }
                          />
                          <input
                            type="number"
                            min={1}
                            max={1000000}
                            style="width:110px;font-size:0.88rem"
                            value={draftFlow}
                            onInput={(e) =>
                              setTcdsFlowDrafts((prev) => ({
                                ...prev,
                                [tKey]: Number((e.target as HTMLInputElement).value) || 1
                              }))
                            }
                          />
                        </div>
                        <div class="row" style="gap:6px">
                          {[250, 500, 1000, 2000].map((preset) => (
                            <button
                              key={preset}
                              class="btn btn-xs"
                              style="font-size:0.85rem"
                              onClick={() => setTcdsFlowDrafts((prev) => ({ ...prev, [tKey]: preset }))}
                            >
                              {preset}
                            </button>
                          ))}
                          <button
                            class="btn primary btn-xs"
                            style="font-size:0.88rem"
                            disabled={busyKey === `tcds:${tKey}`}
                            onClick={() => sendTcdsFlow(t, draftFlow)}
                          >
                            {busyKey === `tcds:${tKey}`
                              ? (isEn ? 'Applying…' : '应用中…')
                              : (isEn ? 'Apply Flow' : '应用流量')}
                          </button>
                        </div>
                      </div>
                    </div>
                  )}
                </div>
              );
            })
          )}
        </div>
      )}
    </div>
  );
}
