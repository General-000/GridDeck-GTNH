import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount, formatFlow } from './format';
import { matchesSearch } from './pinyin';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface FluidEntry {
  key: string;
  displayName: string;
  enName: string;
  iconKey: string;
  amount: number;
  flowPerSec: number;
  craftable: boolean;
  pinned: boolean;
  modId: string;
}

interface FluidPoint {
  ts: number;
  amount: number;
}

const LINE_COLORS = [
  '#18e0e8',
  '#22d39b',
  '#f5b942',
  '#60a5fa',
  '#c084fc',
  '#f87171',
  '#fb923c',
  '#2dd4bf'
];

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
  const n = Number(v);
  return Number.isFinite(n) ? n : def;
}

function formatFluidVol(mb: number): string {
  if (!Number.isFinite(mb) || mb <= 0) return '0 mB';
  if (mb >= 1e12) return `${(mb / 1e12).toFixed(2)} GB`;
  if (mb >= 1e9) return `${(mb / 1e9).toFixed(2)} MB`;
  if (mb >= 1e6) return `${(mb / 1e6).toFixed(2)} kB`;
  if (mb >= 1e3) return `${(mb / 1e3).toFixed(2)} B`;
  return `${Math.round(mb)} mB`;
}

function formatBuckets(mb: number): string {
  if (!Number.isFinite(mb) || mb <= 0) return '0 B';
  const b = mb / 1000;
  if (b >= 1e6) return `${(b / 1e6).toFixed(2)}M B`;
  if (b >= 1e3) return `${(b / 1e3).toFixed(2)}K B`;
  return b >= 100 ? `${Math.round(b).toLocaleString('en-US')} B` : `${b.toFixed(2)} B`;
}

function formatClock(ts: number): string {
  if (!ts) return '--:--';
  return new Date(ts).toTimeString().slice(0, 8);
}

function FluidIcon({ iconKey, name }: { iconKey: string; name: string }) {
  const [failed, setFailed] = useState(false);
  if (!iconKey || failed) {
    return (
      <div class="ae-icon-fallback" style="width:26px;height:26px;font-size:11px;background:#0e7490;flex-shrink:0">
        {(name || 'F').slice(0, 2)}
      </div>
    );
  }
  return (
    <img
      style="width:26px;height:26px;image-rendering:pixelated;border-radius:4px;flex-shrink:0"
      src={`/api/assets/icons?key=${encodeURIComponent(iconKey)}`}
      alt=""
      loading="lazy"
      onError={() => setFailed(true)}
    />
  );
}

type SortBy = 'amount' | 'name' | 'flow';

export default function AeFluidPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onSelectNetwork,
  onNavigate
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canPin = !isGuest && !browsingMode;

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [fluids, setFluids] = useState<FluidEntry[]>([]);
  const [pinnedKeys, setPinnedKeys] = useState<string[]>([]);
  const [historyMap, setHistoryMap] = useState<Record<string, FluidPoint[]>>({});
  const [hiddenSeries, setHiddenSeries] = useState<Set<string>>(() => new Set());
  const [normalizedMode, setNormalizedMode] = useState(false);
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);

  const [query, setQuery] = useState('');
  const [onlyPinned, setOnlyPinned] = useState(false);
  const [sortBy, setSortBy] = useState<SortBy>('amount');
  const [sortDir, setSortDir] = useState<'desc' | 'asc'>('desc');
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [notice, setNotice] = useState('');

  const svgRef = useRef<SVGSVGElement | null>(null);

  async function loadNetworks() {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks).map((n) => {
        const r = asRec(n);
        return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
      }).filter((n) => n.bridgeId);
      setNetworks(list);
      if (list.length > 0) {
        setBridgeId((cur) => {
          if (selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)) return selectedNetworkId;
          if (cur && list.some((n) => n.bridgeId === cur)) return cur;
          return list[0].bridgeId;
        });
      }
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  useEffect(() => {
    loadNetworks();
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  async function refreshData(targetBridge = bridgeId, silent = false) {
    if (!targetBridge) return;
    if (!silent) setLoading(true);
    try {
      const [listRes, histRes] = await Promise.all([
        socket.request('ext.ae.fluids.list', { payload: { bridgeId: targetBridge } }, 7000),
        socket.request('ext.ae.fluids.history', { payload: { bridgeId: targetBridge } }, 7000).catch(() => ({ payload: {} }))
      ]);

      const lp = asRec(listRes.payload);
      const pinsFromResp = asArr(lp.pinnedKeys || lp.pins).map((k) => String(k));
      const pinSet = new Set(pinsFromResp);

      const rawFluids = asArr(lp.fluids || lp.entries || lp.items);
      const parsed: FluidEntry[] = rawFluids.map((it) => {
        const r = asRec(it);
        const key = asStr(r.key);
        const pinned = Boolean(r.pinned) || pinSet.has(key);
        if (pinned) pinSet.add(key);
        return {
          key,
          displayName: asStr(r.displayName ?? r.name, key),
          enName: asStr(r.enName, ''),
          iconKey: asStr(r.iconKey, ''),
          amount: asNum(r.amount ?? r.count, 0),
          flowPerSec: asNum(r.flowPerSec ?? r.flow, 0),
          craftable: Boolean(r.craftable),
          pinned,
          modId: asStr(r.modId, '')
        };
      });
      setFluids(parsed);
      setPinnedKeys(Array.from(pinSet));

      const hp = asRec(histRes.payload);
      const rawSeries = asRec(hp.history ?? hp.series ?? hp.trends ?? hp);
      const nextHist: Record<string, FluidPoint[]> = {};
      for (const [k, v] of Object.entries(rawSeries)) {
        if (!Array.isArray(v)) continue;
        nextHist[k] = v.map((pt) => {
          const pr = asRec(pt);
          return { ts: asNum(pr.ts ?? pr.timestamp, 0), amount: asNum(pr.amount ?? pr.value, 0) };
        });
      }
      setHistoryMap(nextHist);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoading(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    refreshData(bridgeId, false);
    const timer = window.setInterval(() => refreshData(bridgeId, true), 4000);
    return () => window.clearInterval(timer);
  }, [bridgeId]);

  async function togglePin(fl: FluidEntry) {
    if (!canPin || !bridgeId) return;
    const nextPinned = !fl.pinned;
    try {
      await socket.request('ext.ae.fluids.pin', {
        payload: { bridgeId, key: fl.key, pinned: nextPinned }
      }, 6000);
      setNotice(
        nextPinned
          ? (isEn ? `Pinned "${fl.displayName}" for trend tracking` : `已钉选流体「${fl.displayName}」，开始记录趋势曲线`)
          : (isEn ? `Unpinned "${fl.displayName}"` : `已取消钉选「${fl.displayName}」`)
      );
      refreshData(bridgeId, true);
    } catch (e) {
      setNotice((e as Error).message);
    }
  }

  const totalVolumeMb = useMemo(() => fluids.reduce((acc, f) => acc + Math.max(0, f.amount), 0), [fluids]);

  const fluidByKey = useMemo(() => {
    const m = new Map<string, FluidEntry>();
    for (const f of fluids) m.set(f.key, f);
    return m;
  }, [fluids]);

  const filtered = useMemo(() => {
    const out = fluids.filter((f) => {
      if (onlyPinned && !f.pinned) return false;
      if (query.trim() && !matchesSearch(query, f.displayName, f.enName, f.modId, f.key)) return false;
      return true;
    });
    out.sort((a, b) => {
      if (a.pinned !== b.pinned) return a.pinned ? -1 : 1;
      let cmp = 0;
      if (sortBy === 'amount') cmp = a.amount - b.amount;
      else if (sortBy === 'flow') cmp = Math.abs(a.flowPerSec) - Math.abs(b.flowPerSec);
      else cmp = a.displayName.localeCompare(b.displayName);
      return sortDir === 'desc' ? -cmp : cmp;
    });
    return out;
  }, [fluids, query, onlyPinned, sortBy, sortDir]);

  // Multi-line chart data for pinned fluids
  const chartSeriesList = useMemo(() => {
    const keys = pinnedKeys.length > 0 ? pinnedKeys : Object.keys(historyMap);
    return keys.map((key, idx) => {
      const fl = fluidByKey.get(key);
      const pts = historyMap[key] || [];
      return {
        key,
        name: fl?.displayName || key,
        color: LINE_COLORS[idx % LINE_COLORS.length],
        points: pts
      };
    });
  }, [pinnedKeys, historyMap, fluidByKey]);

  const visibleSeries = useMemo(
    () => chartSeriesList.filter((s) => !hiddenSeries.has(s.key) && s.points.length >= 2),
    [chartSeriesList, hiddenSeries]
  );

  const W = 760;
  const H = 220;
  const PAD = { l: 66, r: 18, t: 16, b: 28 };
  const plotW = W - PAD.l - PAD.r;
  const plotH = H - PAD.t - PAD.b;

  const chartGeom = useMemo(() => {
    if (visibleSeries.length === 0) return null;
    // Build unified time axis from longest series
    const refSeries = visibleSeries.reduce((a, b) => (b.points.length > a.points.length ? b : a), visibleSeries[0]);
    const minTs = Math.min(...visibleSeries.map((s) => s.points[0].ts));
    const maxTs = Math.max(...visibleSeries.map((s) => s.points[s.points.length - 1].ts));
    const tsSpan = Math.max(1, maxTs - minTs);

    let globalMax = 1;
    if (normalizedMode) {
      globalMax = 100;
    } else {
      for (const s of visibleSeries) {
        for (const p of s.points) {
          if (p.amount > globalMax) globalMax = p.amount;
        }
      }
    }

    const xAtTs = (ts: number) => PAD.l + ((ts - minTs) / tsSpan) * plotW;
    const yAtVal = (val: number) => PAD.t + (1 - Math.max(0, Math.min(1, val / globalMax))) * plotH;

    const lines = visibleSeries.map((s) => {
      const localMax = Math.max(1, ...s.points.map((p) => p.amount));
      const pts = s.points.map((p) => {
        const yVal = normalizedMode ? (p.amount / localMax) * 100 : p.amount;
        return `${xAtTs(p.ts).toFixed(1)},${yAtVal(yVal).toFixed(1)}`;
      }).join(' ');
      return { ...s, poly: pts, localMax };
    });

    const yTicks = [0, 0.25, 0.5, 0.75, 1].map((f) => ({
      val: globalMax * f,
      y: yAtVal(globalMax * f)
    }));

    const refLen = refSeries.points.length;
    const xTicks = Array.from(new Set([0, Math.floor((refLen - 1) * 0.33), Math.floor((refLen - 1) * 0.66), refLen - 1])).map((i) => ({
      ts: refSeries.points[i].ts,
      x: xAtTs(refSeries.points[i].ts)
    }));

    return { lines, yTicks, xTicks, minTs, maxTs, refPoints: refSeries.points, xAtTs, yAtVal };
  }, [visibleSeries, normalizedMode]);

  function handleChartMove(e: MouseEvent) {
    if (!svgRef.current || !chartGeom) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((e.clientX - rect.left) / Math.max(1, rect.width)) * W;
    const clamped = Math.max(PAD.l, Math.min(PAD.l + plotW, relX));
    const idx = Math.round(((clamped - PAD.l) / plotW) * (chartGeom.refPoints.length - 1));
    setHoverIdx(Math.max(0, Math.min(chartGeom.refPoints.length - 1, idx)));
  }

  function toggleSeriesVis(key: string) {
    setHiddenSeries((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  }

  function handleSortClick(col: SortBy) {
    if (sortBy === col) setSortDir((d) => (d === 'desc' ? 'asc' : 'desc'));
    else {
      setSortBy(col);
      setSortDir(col === 'name' ? 'asc' : 'desc');
    }
  }

  return (
    <div>
      {/* Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="fluids" size={18} />
            <span>{isEn ? 'AE2 Fluid Storage & Trend Analytics' : 'AE2 流体库存与钉选趋势监控'}</span>
          </div>
          <div class="muted" style="font-size:12.5px">
            {isEn
              ? 'Dedicated AE2 / AE2FC fluid volume overview, pinned fluid trend lines, live flow rates, and fast ordering.'
              : '独立流体储量总览、钉选流体多线变化趋势图、实时流速监测与一键下单入口。'}
          </div>
        </div>
        <div class="row">
          <select
            class="gd-net-select"
            value={bridgeId}
            onChange={(e) => {
              const v = (e.target as HTMLSelectElement).value;
              setBridgeId(v);
              onSelectNetwork?.(v);
            }}
          >
            {networks.length === 0 && <option value="">{isEn ? 'No AE Network' : '暂无 AE 网络'}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>{n.name}</option>
            ))}
          </select>
          <button class="btn primary" disabled={loading || !bridgeId} onClick={() => refreshData(bridgeId, false)}>
            {loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh' : '刷新')}
          </button>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>}

      {/* Top KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total Fluid Volume' : '流体总储量'}</div>
          <div class="gd-kpi-big c-cyan" style="font-size:22px">{formatFluidVol(totalVolumeMb)}</div>
          <div class="muted mono-sm" style="font-size:11.5px;margin-top:4px">{formatExactCount(totalVolumeMb, 'mB')}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Fluid Types' : '流体种类数'}</div>
          <div class="gd-kpi-big">{fluids.length}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Pinned Fluids' : '已钉选监控'}</div>
          <div class="gd-kpi-big" style="color:var(--amber)">{pinnedKeys.length}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Craftable Fluids' : '可自动合成流体'}</div>
          <div class="gd-kpi-big c-ok">{fluids.filter((f) => f.craftable).length}</div>
        </div>
      </div>

      {/* Pinned Fluids Multi-Line SVG Trend Chart */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'Pinned Fluids Volume Trend' : '钉选流体储量趋势图'}</h3>
            <span class="badge b-info">{chartSeriesList.length} {isEn ? 'pinned' : '条曲线'}</span>
          </div>
          <div class="row" style="gap:6px">
            <button
              class={`btn btn-xs ${!normalizedMode ? 'active' : ''}`}
              onClick={() => setNormalizedMode(false)}
            >
              {isEn ? 'Absolute (mB)' : '绝对储量 (mB)'}
            </button>
            <button
              class={`btn btn-xs ${normalizedMode ? 'active' : ''}`}
              onClick={() => setNormalizedMode(true)}
            >
              {isEn ? 'Normalized (% Peak)' : '归一化 (% 峰值)'}
            </button>
          </div>
        </div>

        {/* Interactive Legend */}
        {chartSeriesList.length > 0 && (
          <div class="row" style="gap:8px;margin-bottom:10px">
            {chartSeriesList.map((s) => {
              const hidden = hiddenSeries.has(s.key);
              const latestVal = s.points.length > 0 ? s.points[s.points.length - 1].amount : fluidByKey.get(s.key)?.amount || 0;
              return (
                <button
                  key={s.key}
                  class="btn btn-xs"
                  style={`display:inline-flex;align-items:center;gap:6px;opacity:${hidden ? 0.45 : 1};border-color:${hidden ? 'var(--border)' : s.color}`}
                  onClick={() => toggleSeriesVis(s.key)}
                >
                  <span style={`width:9px;height:9px;border-radius:50%;background:${s.color}`} />
                  <span>{s.name}</span>
                  <span class="muted mono-sm">({formatCompactCount(latestVal, 'mB')})</span>
                </button>
              );
            })}
          </div>
        )}

        {!chartGeom ? (
          <div class="muted" style="text-align:center;padding:34px;background:#080e1a;border:1px solid var(--border);border-radius:8px">
            {pinnedKeys.length === 0
              ? (isEn ? 'Click the ★ star next to any fluid below to pin it and track its volume trend over time.' : '点击下方任意流体前的 ☆ 图标钉选流体，即可在此实时追踪多条储量变化趋势线。')
              : (isEn ? 'Collecting trend points for pinned fluids (need ≥ 2 samples)…' : '已钉选流体，正在采样趋势点（需至少 2 次快照）…')}
          </div>
        ) : (
          <>
            {hoverIdx !== null && chartGeom.refPoints[hoverIdx] && (
              <div class="row" style="gap:12px;margin-bottom:6px;font-size:12px">
                <span class="muted mono-sm">{formatClock(chartGeom.refPoints[hoverIdx].ts)}</span>
                {chartGeom.lines.map((ln) => {
                  const pt = ln.points[Math.min(hoverIdx, ln.points.length - 1)];
                  return (
                    <span key={ln.key} class="mono-sm" style={`color:${ln.color}`}>
                      {ln.name}: {formatFluidVol(pt?.amount || 0)}
                    </span>
                  );
                })}
              </div>
            )}
            <svg
              ref={svgRef}
              viewBox={`0 0 ${W} ${H}`}
              style="width:100%;height:auto;max-height:230px;display:block;background:#080e1a;border:1px solid var(--border);border-radius:8px;cursor:crosshair"
              onMouseMove={handleChartMove}
              onMouseLeave={() => setHoverIdx(null)}
            >
              {chartGeom.yTicks.map((tk, i) => (
                <g key={i}>
                  <line x1={PAD.l} y1={tk.y} x2={W - PAD.r} y2={tk.y} stroke="#193047" stroke-dasharray={i === 0 ? undefined : '3 3'} />
                  <text x={PAD.l - 6} y={tk.y + 4} text-anchor="end" fill="#7f9bb8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                    {normalizedMode ? `${Math.round(tk.val)}%` : formatCompactCount(Math.round(tk.val), 'mB')}
                  </text>
                </g>
              ))}
              {chartGeom.xTicks.map((tk, i) => (
                <text key={i} x={tk.x} y={H - 8} text-anchor="middle" fill="#7f9bb8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                  {formatClock(tk.ts)}
                </text>
              ))}
              {chartGeom.lines.map((ln) => (
                <polyline
                  key={ln.key}
                  fill="none"
                  stroke={ln.color}
                  stroke-width="2"
                  stroke-linejoin="round"
                  points={ln.poly}
                />
              ))}
              {hoverIdx !== null && chartGeom.refPoints[hoverIdx] && (
                <g>
                  <line
                    x1={chartGeom.xAtTs(chartGeom.refPoints[hoverIdx].ts)}
                    y1={PAD.t}
                    x2={chartGeom.xAtTs(chartGeom.refPoints[hoverIdx].ts)}
                    y2={PAD.t + plotH}
                    stroke="#60a5fa"
                    stroke-dasharray="4 3"
                  />
                  {chartGeom.lines.map((ln) => {
                    const pt = ln.points[Math.min(hoverIdx, ln.points.length - 1)];
                    if (!pt) return null;
                    const yVal = normalizedMode ? (pt.amount / ln.localMax) * 100 : pt.amount;
                    return (
                      <circle
                        key={ln.key}
                        cx={chartGeom.xAtTs(pt.ts)}
                        cy={chartGeom.yAtVal(yVal)}
                        r="3.8"
                        fill={ln.color}
                        stroke="#070d16"
                        stroke-width="1.5"
                      />
                    );
                  })}
                </g>
              )}
            </svg>
          </>
        )}
      </div>

      {/* Searchable Sortable Fluid Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'Fluid Inventory' : '流体库存明细'}</h3>
            <span class="badge">{filtered.length} / {fluids.length}</span>
          </div>
          <div class="row" style="gap:8px">
            <label class="row" style="gap:5px;font-size:13px;cursor:pointer">
              <input type="checkbox" checked={onlyPinned} onChange={(e) => setOnlyPinned((e.target as HTMLInputElement).checked)} />
              <span>{isEn ? 'Pinned Only' : '仅看已钉选'}</span>
            </label>
            <input
              type="text"
              style="width:230px"
              placeholder={isEn ? 'Search fluids…' : '搜索流体名 / 拼音 / ID…'}
              value={query}
              onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
              onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
            />
          </div>
        </div>

        {filtered.length === 0 ? (
          <div class="muted" style="text-align:center;padding:30px">
            {loading ? (isEn ? 'Loading fluids…' : '正在加载流体列表…') : (isEn ? 'No fluids found.' : '当前筛选条件下暂无流体')}
          </div>
        ) : (
          <div style="overflow-x:auto">
            <table>
              <thead>
                <tr>
                  <th style="width:44px;text-align:center">{isEn ? 'Pin' : '钉选'}</th>
                  <th style="cursor:pointer" onClick={() => handleSortClick('name')}>
                    {isEn ? 'Fluid' : '流体名称'} {sortBy === 'name' ? (sortDir === 'asc' ? '▲' : '▼') : ''}
                  </th>
                  <th style="cursor:pointer;width:170px" onClick={() => handleSortClick('amount')}>
                    {isEn ? 'Volume (mB)' : '储量 (mB)'} {sortBy === 'amount' ? (sortDir === 'asc' ? '▲' : '▼') : ''}
                  </th>
                  <th style="width:130px">{isEn ? 'Buckets (B)' : '换算桶 (B)'}</th>
                  <th style="cursor:pointer;width:130px" onClick={() => handleSortClick('flow')}>
                    {isEn ? 'Flow / s' : '净流速 / s'} {sortBy === 'flow' ? (sortDir === 'asc' ? '▲' : '▼') : ''}
                  </th>
                  <th style="width:110px">{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {filtered.map((fl) => {
                  const flowTxt = formatFlow(fl.flowPerSec, 'mB');
                  return (
                    <tr key={fl.key}>
                      <td style="text-align:center">
                        <button
                          class="btn btn-xs"
                          style={`padding:2px 7px;color:${fl.pinned ? 'var(--amber)' : 'var(--muted)'};border-color:${fl.pinned ? 'var(--amber)' : 'var(--border)'}`}
                          disabled={!canPin}
                          title={fl.pinned ? (isEn ? 'Unpin' : '取消钉选') : (isEn ? 'Pin for trend chart' : '钉选至趋势图')}
                          onClick={() => togglePin(fl)}
                        >
                          {fl.pinned ? '★' : '☆'}
                        </button>
                      </td>
                      <td>
                        <div class="row" style="gap:8px;flex-wrap:nowrap">
                          <FluidIcon iconKey={fl.iconKey} name={fl.displayName} />
                          <div style="min-width:0">
                            <div style="font-weight:600">{fl.displayName}</div>
                            <div class="muted mono-sm" style="font-size:11px">
                              {fl.enName && fl.enName !== fl.displayName ? `${fl.enName} · ` : ''}
                              {fl.key}
                            </div>
                          </div>
                        </div>
                      </td>
                      <td class="mono-sm c-cyan">{formatExactCount(fl.amount, 'mB')}</td>
                      <td class="mono-sm muted">{formatBuckets(fl.amount)}</td>
                      <td class={`mono-sm ${fl.flowPerSec > 0 ? 'c-ok' : fl.flowPerSec < 0 ? 'c-err' : 'muted'}`}>
                        {flowTxt || '—'}
                      </td>
                      <td>
                        <button
                          class={`btn btn-xs ${fl.craftable ? 'primary' : ''}`}
                          onClick={() => onNavigate?.('ordering', { stackFilter: 'fluid', craftableOnly: true })}
                          title={fl.craftable ? (isEn ? 'Go to Ordering Center' : '前往 AE 下单中心下单') : (isEn ? 'Open Ordering Center' : '打开 AE 下单中心')}
                        >
                          {isEn ? 'Order' : '下单'}
                        </button>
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
  );
}
