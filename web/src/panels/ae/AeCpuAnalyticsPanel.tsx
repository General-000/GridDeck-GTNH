import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { AeCpuInfo } from './AeCraftModal';
import { formatExactCount } from './format';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface BusyPoint {
  ts: number;
  busyCpus: number;
  totalCpus: number;
  busyPct: number;
}

interface CpuJobRecord {
  jobId: string;
  cpuName: string;
  outputName: string;
  outputKey: string;
  amount: number;
  status: 'running' | 'completed' | 'cancelled' | 'unknown' | string;
  startedAt: number;
  endedAt: number;
  durationSec: number;
  storageBytes: number;
}

interface CpuAnalyticsData {
  bridgeId: string;
  windowHours: number;
  truncated: boolean;
  hasUnknown: boolean;
  summary: {
    totalCpus: number;
    busyCpus: number;
    peakConcurrency: number;
    avgBusyPct: number;
    p50DurationSec: number;
    p95DurationSec: number;
    recommendedCpus: number;
    totalJobs: number;
  };
  busySeries: BusyPoint[];
  jobs: CpuJobRecord[];
}

type WindowHours = 1 | 6 | 24 | 168 | 336;
type JobStatusFilter = 'all' | 'running' | 'completed' | 'cancelled' | 'unknown';

const WINDOWS: Array<{ hours: WindowHours; en: string; zh: string }> = [
  { hours: 1, en: '1h', zh: '1 小时' },
  { hours: 6, en: '6h', zh: '6 小时' },
  { hours: 24, en: '24h', zh: '24 小时' },
  { hours: 168, en: '7d', zh: '7 天' },
  { hours: 336, en: '14d', zh: '14 天' }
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

function formatBytes(b: number): string {
  if (!Number.isFinite(b) || b <= 0) return '0 B';
  if (b >= 1_048_576) return `${(b / 1_048_576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${Math.round(b)} B`;
}

function formatDur(sec: number, isEn = true): string {
  if (!Number.isFinite(sec) || sec <= 0) return isEn ? '0s' : '0 秒';
  if (isEn) {
    if (sec >= 3600) return `${Math.floor(sec / 3600)}h ${Math.floor((sec % 3600) / 60)}m`;
    if (sec >= 60) return `${Math.floor(sec / 60)}m ${Math.round(sec % 60)}s`;
    return `${sec.toFixed(1)}s`;
  }
  if (sec >= 3600) return `${Math.floor(sec / 3600)}时${Math.floor((sec % 3600) / 60)}分`;
  if (sec >= 60) return `${Math.floor(sec / 60)}分${Math.round(sec % 60)}秒`;
  return `${sec.toFixed(1)} 秒`;
}

function formatTs(ts: number, windowHours: number): string {
  if (!ts) return '—';
  const d = new Date(ts);
  if (windowHours > 24) {
    return `${d.getMonth() + 1}/${d.getDate()} ${d.toTimeString().slice(0, 5)}`;
  }
  return d.toTimeString().slice(0, 8);
}

function formatFullTime(ts: number): string {
  if (!ts) return '—';
  try {
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
  } catch {
    return String(ts);
  }
}

function parseAnalytics(payload: unknown, fallbackBridge: string, fallbackHours: number): CpuAnalyticsData {
  const p = asRec(payload);
  const s = asRec(p.summary);
  const busySeries: BusyPoint[] = asArr(p.busySeries ?? p.series).map((pt) => {
    const r = asRec(pt);
    return {
      ts: asNum(r.ts, 0),
      busyCpus: asNum(r.busyCpus, 0),
      totalCpus: asNum(r.totalCpus, 0),
      busyPct: asNum(r.busyPct, 0)
    };
  });
  const jobs: CpuJobRecord[] = asArr(p.jobs).map((j, idx) => {
    const r = asRec(j);
    return {
      jobId: asStr(r.jobId, `job-${idx}`),
      cpuName: asStr(r.cpuName, 'CPU'),
      outputName: asStr(r.outputName, asStr(r.outputKey, 'Crafting Job')),
      outputKey: asStr(r.outputKey, ''),
      amount: asNum(r.amount, 0),
      status: asStr(r.status, 'unknown').toLowerCase(),
      startedAt: asNum(r.startedAt, 0),
      endedAt: asNum(r.endedAt, 0),
      durationSec: asNum(r.durationSec, 0),
      storageBytes: asNum(r.storageBytes, 0)
    };
  });
  return {
    bridgeId: asStr(p.bridgeId, fallbackBridge),
    windowHours: asNum(p.windowHours, fallbackHours),
    truncated: Boolean(p.truncated),
    hasUnknown: Boolean(p.hasUnknown) || jobs.some((j) => j.status === 'unknown'),
    summary: {
      totalCpus: asNum(s.totalCpus, 0),
      busyCpus: asNum(s.busyCpus, 0),
      peakConcurrency: asNum(s.peakConcurrency, 0),
      avgBusyPct: asNum(s.avgBusyPct, 0),
      p50DurationSec: asNum(s.p50DurationSec, 0),
      p95DurationSec: asNum(s.p95DurationSec, 0),
      recommendedCpus: asNum(s.recommendedCpus, 0),
      totalJobs: asNum(s.totalJobs, jobs.length)
    },
    busySeries,
    jobs
  };
}

export default function AeCpuAnalyticsPanel({ hello, lang, browsingMode, selectedNetworkId, onSelectNetwork }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canControl = !isGuest && !browsingMode;

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [cpus, setCpus] = useState<AeCpuInfo[]>([]);
  const [analytics, setAnalytics] = useState<CpuAnalyticsData | null>(null);
  const [windowHours, setWindowHours] = useState<WindowHours>(24);
  const [statusFilter, setStatusFilter] = useState<JobStatusFilter>('all');
  const [confirmKey, setConfirmKey] = useState<string | null>(null);
  const [drawerCpu, setDrawerCpu] = useState<AeCpuInfo | null>(null);
  const [drawerJob, setDrawerJob] = useState<CpuJobRecord | null>(null);
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const [loading, setLoading] = useState(false);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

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

  useEffect(() => {
    if (!confirmKey) return;
    const t = window.setTimeout(() => setConfirmKey(null), 4000);
    return () => window.clearTimeout(t);
  }, [confirmKey]);

  async function refreshAll(targetBridge = bridgeId, wHours = windowHours, sFilter = statusFilter, silent = false) {
    if (!targetBridge) return;
    if (!silent) setLoading(true);
    try {
      const [cRes, aRes] = await Promise.all([
        socket.request('ext.ae.cpu.status', { payload: { bridgeId: targetBridge } }, 6000),
        socket.request(
          'ext.ae.cpu.analytics',
          { payload: { bridgeId: targetBridge, windowHours: wHours, statusFilter: sFilter } },
          7000
        ).catch(() => ({ payload: {} }))
      ]);
      const cp = asRec(cRes.payload);
      setCpus(asArr(cp.cpus) as AeCpuInfo[]);
      setAnalytics(parseAnalytics(aRes.payload, targetBridge, wHours));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoading(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    refreshAll(bridgeId, windowHours, statusFilter, false);
    const topic = `ext.ae:network:${bridgeId}:cpus`;
    socket.request('subscribe', { topic }).catch(() => {});
    const off = socket.onText((msg) => {
      if (msg.type === 'ext.ae.cpu.update' && msg.topic === topic) {
        const p = asRec(msg.payload);
        if (Array.isArray(p.cpus)) setCpus(p.cpus as AeCpuInfo[]);
      }
    });
    const timer = window.setInterval(() => refreshAll(bridgeId, windowHours, statusFilter, true), 5000);
    return () => {
      off();
      socket.request('unsubscribe', { topic }).catch(() => {});
      window.clearInterval(timer);
    };
  }, [bridgeId, windowHours, statusFilter]);

  async function handleSuspend(cpu: AeCpuInfo) {
    if (!canControl || !bridgeId) return;
    const key = `suspend:${cpu.index}`;
    if (confirmKey !== key) {
      setConfirmKey(key);
      return;
    }
    setConfirmKey(null);
    try {
      const res = await socket.request('ext.ae.cpu.suspend', { payload: { bridgeId, cpuIndex: cpu.index } }, 6000);
      const p = asRec(res.payload);
      setNotice(`${cpu.name}: ${p.suspended ? (isEn ? 'Suspended' : '已暂停') : (isEn ? 'Resumed' : '已恢复运行')}`);
      refreshAll(bridgeId, windowHours, statusFilter, true);
    } catch (e) {
      setNotice((e as Error).message);
    }
  }

  async function handleCancel(cpu: AeCpuInfo) {
    if (!canControl || !bridgeId) return;
    const key = `cancel:${cpu.index}`;
    if (confirmKey !== key) {
      setConfirmKey(key);
      return;
    }
    setConfirmKey(null);
    try {
      const res = await socket.request('ext.ae.cpu.cancel', { payload: { bridgeId, cpuIndex: cpu.index } }, 6000);
      const p = asRec(res.payload);
      setNotice(
        p.cancelled
          ? (isEn ? `Cancelled job on ${cpu.name}` : `已取消 ${cpu.name} 的合成任务`)
          : (isEn ? `No active job on ${cpu.name}` : `${cpu.name} 当前无可取消任务`)
      );
      refreshAll(bridgeId, windowHours, statusFilter, true);
    } catch (e) {
      setNotice((e as Error).message);
    }
  }

  const liveBusyCount = cpus.filter((c) => c.busy).length;
  const liveTotalCount = cpus.length;
  const sum = analytics?.summary;
  const displayTotal = liveTotalCount || sum?.totalCpus || 0;
  const displayBusy = liveTotalCount > 0 ? liveBusyCount : (sum?.busyCpus || 0);

  // SVG Chart geometry for busySeries
  const W = 760;
  const H = 200;
  const PAD = { l: 48, r: 16, t: 14, b: 26 };
  const plotW = W - PAD.l - PAD.r;
  const plotH = H - PAD.t - PAD.b;

  const series = analytics?.busySeries || [];
  const chartGeom = useMemo(() => {
    if (series.length < 2) return null;
    const n = series.length;
    const xAt = (i: number) => PAD.l + (i / (n - 1)) * plotW;
    const yAt = (pct: number) => PAD.t + (1 - Math.max(0, Math.min(100, pct)) / 100) * plotH;
    const poly = series.map((pt, i) => `${xAt(i).toFixed(1)},${yAt(pt.busyPct).toFixed(1)}`).join(' ');
    const area = `${PAD.l},${(PAD.t + plotH).toFixed(1)} ${poly} ${(PAD.l + plotW).toFixed(1)},${(PAD.t + plotH).toFixed(1)}`;
    const yTicks = [0, 25, 50, 75, 100].map((v) => ({ val: v, y: yAt(v) }));
    const xTickIndices = Array.from(new Set([0, Math.floor((n - 1) * 0.25), Math.floor((n - 1) * 0.5), Math.floor((n - 1) * 0.75), n - 1]));
    return { n, xAt, yAt, poly, area, yTicks, xTickIndices };
  }, [series]);

  function handleChartMove(e: MouseEvent) {
    if (!svgRef.current || !chartGeom) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((e.clientX - rect.left) / Math.max(1, rect.width)) * W;
    const clamped = Math.max(PAD.l, Math.min(PAD.l + plotW, relX));
    const idx = Math.round(((clamped - PAD.l) / plotW) * (chartGeom.n - 1));
    setHoverIdx(Math.max(0, Math.min(chartGeom.n - 1, idx)));
  }

  function renderJobStatusBadge(st: string) {
    if (st === 'completed') return <span class="gd-pill pill-ok">{isEn ? 'Completed' : '已完成'}</span>;
    if (st === 'running') return <span class="badge b-info">{isEn ? 'Running' : '进行中'}</span>;
    if (st === 'cancelled') return <span class="gd-pill pill-err">{isEn ? 'Cancelled' : '已取消'}</span>;
    // Conservative semantics: NEVER render unknown as green!
    return <span class="gd-pill pill-warn">{isEn ? 'Unknown' : '未知 (重启中断)'}</span>;
  }

  const jobs = analytics?.jobs || [];

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="cpus" size={18} />
            <span>{isEn ? 'Crafting CPU Live Monitor & 14-Day Analytics' : '合成处理器监控与 14 天容量分析'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Live CPU controls, rolling 1h–14d utilization curves, concurrency peaks, P50/P95 latency & conservative job history.'
              : '实时 CPU 进度与暂停/取消控制、1h–14d 繁忙率趋势、并发峰值、P50/P95 耗时与严格保守历史追踪。'}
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
          <button class="btn primary" disabled={loading || !bridgeId} onClick={() => refreshAll(bridgeId, windowHours, statusFilter, false)}>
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

      {/* Explicit Warning Banners for truncated / hasUnknown */}
      {analytics?.hasUnknown && (
        <div class="card" style="border-color:var(--amber);background:rgba(245,185,66,0.1);padding:10px 14px">
          <div class="row" style="gap:8px">
            <span class="gd-pill pill-warn">{isEn ? 'UNKNOWN STATUS' : '存在未知状态'}</span>
            <span style="color:var(--amber);font-size:0.95rem">
              {isEn
                ? 'This window contains jobs marked "unknown" (interrupted across server restart or detached CPU). They are strictly excluded from P50/P95 completed metrics and never treated as completed.'
                : '当前统计窗口内包含标记为「未知」的历史任务（由服务端重启或 CPU 离线中断所致）；系统按保守策略不假定其已完成，且已从 P50/P95 完成耗时中剔除。'}
            </span>
          </div>
        </div>
      )}
      {analytics?.truncated && (
        <div class="card" style="border-color:var(--indigo);background:rgba(96,165,250,0.09);padding:10px 14px">
          <div class="row" style="gap:8px">
            <span class="badge b-info">{isEn ? 'TRUNCATED' : '结果已截断'}</span>
            <span style="font-size:0.95rem">
              {isEn
                ? 'Result set exceeded query cap and was truncated to the latest records. Narrow the time window for complete details.'
                : '查询窗口内记录数超过单次返回上限，已按最新记录截断；如需查看更细粒度数据请缩小时间窗口。'}
            </span>
          </div>
        </div>
      )}

      {/* Health Overview KPIs */}
      <div class="gd-kpi-grid gd-kpi-6" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Busy / Total CPUs' : '忙碌 / 总 CPU'}</div>
          <div class="gd-kpi-big c-cyan">{displayBusy} <span class="muted" style="font-size:1.07rem">/ {displayTotal}</span></div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Peak Concurrency' : '窗口峰值并发'}</div>
          <div class="gd-kpi-big c-warn">{sum?.peakConcurrency ?? 0}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Avg Busy Rate' : '平均繁忙率'}</div>
          <div class={`gd-kpi-big ${(sum?.avgBusyPct || 0) >= 80 ? 'c-err' : (sum?.avgBusyPct || 0) >= 50 ? 'c-warn' : 'c-ok'}`}>
            {(sum?.avgBusyPct ?? 0).toFixed(1)}<span class="gd-kpi-unit">%</span>
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'P50 / P95 Duration' : 'P50 / P95 耗时'}</div>
          <div class="gd-kpi-val c-cyan" style="font-size:1.21rem">
            {formatDur(sum?.p50DurationSec || 0, isEn)}
            <span class="muted" style="font-size:0.95rem"> / {formatDur(sum?.p95DurationSec || 0, isEn)}</span>
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Recommended CPUs (RO)' : '建议 CPU 规模 (只读)'}</div>
          <div class="gd-kpi-big c-ok">{sum?.recommendedCpus ?? displayTotal}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Jobs in Window' : '窗口任务总数'}</div>
          <div class="gd-kpi-big">{sum?.totalJobs ?? jobs.length}</div>
        </div>
      </div>

      {/* Live CPU Cards */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'Live Crafting CPUs' : '实时合成处理器集群'}</h3>
            <span class="badge b-info">{liveTotalCount} {isEn ? 'CPUs' : '台 CPU'}</span>
            <span class={`badge ${liveBusyCount > 0 ? 'b-warn' : 'b-ok'}`}>
              {isEn ? `${liveBusyCount} Busy / ${liveTotalCount - liveBusyCount} Idle` : `忙碌 ${liveBusyCount} / 空闲 ${liveTotalCount - liveBusyCount}`}
            </span>
          </div>
          <span class="muted" style="font-size:0.88rem">{isEn ? 'Click a card for detail drawer' : '点击任意卡片展开详情抽屉'}</span>
        </div>

        {cpus.length === 0 ? (
          <div class="muted" style="text-align:center;padding:24px">
            {isEn ? 'No Crafting CPU multiblocks detected in this AE network.' : '当前 AE 网络未检测到合成 CPU 多方块'}
          </div>
        ) : (
          <div class="ae-cpu-grid">
            {cpus.map((cpu) => {
              const pct = cpu.busy && cpu.startCount > 0
                ? Math.max(0, Math.min(100, Math.round(((cpu.startCount - cpu.remaining) / cpu.startCount) * 100)))
                : 0;
              const susConfirm = confirmKey === `suspend:${cpu.index}`;
              const canConfirm = confirmKey === `cancel:${cpu.index}`;
              return (
                <div
                  key={cpu.index}
                  class={`ae-cpu-card ${cpu.busy ? (cpu.suspended ? 'suspended' : 'busy') : ''}`}
                  style="cursor:pointer"
                  onClick={() => {
                    setDrawerJob(null);
                    setDrawerCpu(cpu);
                  }}
                >
                  <div class="row" style="justify-content:space-between;margin-bottom:6px">
                    <strong>{cpu.name}</strong>
                    {cpu.busy ? (
                      cpu.suspended ? (
                        <span class="badge b-warn">{isEn ? 'Suspended' : '已暂停'}</span>
                      ) : (
                        <span class="badge b-info">{isEn ? `Crafting ${pct}%` : `合成中 ${pct}%`}</span>
                      )
                    ) : (
                      <span class="badge b-ok">{isEn ? 'Idle' : '空闲'}</span>
                    )}
                  </div>

                  <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
                    {formatBytes(cpu.storageBytes)}
                    {cpu.busy && cpu.usedBytes > 0 ? ` (${formatBytes(cpu.usedBytes)})` : ''}
                    {' · '}{isEn ? 'Co-Proc' : '并行'} ×{cpu.coProcessors}
                  </div>

                  {cpu.busy ? (
                    <>
                      <div class="row" style="gap:8px;margin-bottom:8px;flex-wrap:nowrap">
                        {cpu.outputIconKey && (
                          <img
                            class="ae-icon-img"
                            style="width:28px;height:28px;flex-shrink:0"
                            src={`/api/assets/icons?key=${encodeURIComponent(cpu.outputIconKey)}`}
                            alt=""
                            onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                          />
                        )}
                        <div style="flex:1;min-width:0">
                          <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                            {cpu.outputName || (isEn ? 'Active Job' : '正在合成')}
                          </div>
                          <div class="muted" style="font-size:0.85rem">
                            {formatExactCount(cpu.outputAmount || 0, cpu.outputUnit || '')} · {isEn ? 'Rem' : '剩'} {cpu.remaining} · {formatDur(cpu.elapsedSec, isEn)}
                          </div>
                        </div>
                      </div>
                      <div class="ae-progress-track">
                        <div class="ae-progress-fill" style={`width:${pct}%`} />
                      </div>
                      {canControl && (
                        <div class="row" style="justify-content:flex-end;margin-top:9px" onClick={(e) => e.stopPropagation()}>
                          <button class={`btn btn-xs ${susConfirm ? 'primary' : ''}`} onClick={() => handleSuspend(cpu)}>
                            {susConfirm
                              ? (cpu.suspended ? (isEn ? 'Confirm Resume?' : '确认恢复?') : (isEn ? 'Confirm Pause?' : '确认暂停?'))
                              : (cpu.suspended ? (isEn ? 'Resume' : '继续') : (isEn ? 'Pause' : '暂停'))}
                          </button>
                          <button class={`btn btn-xs danger ${canConfirm ? 'active' : ''}`} onClick={() => handleCancel(cpu)}>
                            {canConfirm ? (isEn ? 'Confirm Cancel?' : '确认取消?') : (isEn ? 'Cancel' : '取消')}
                          </button>
                        </div>
                      )}
                    </>
                  ) : (
                    <div class="muted" style="font-size:0.88rem;padding:10px 0">
                      {isEn ? 'Standby — ready for remote crafting orders.' : '待命中，可承接远程合成订单'}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </div>

      {/* Busy-Rate Trend SVG Chart */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'CPU Utilization Trend' : 'CPU 繁忙率历史趋势'}</h3>
            <span class="badge b-info">{series.length} {isEn ? 'points' : '点'}</span>
          </div>
          <div class="row" style="gap:5px">
            {WINDOWS.map((w) => (
              <button
                key={w.hours}
                class={`btn btn-xs ${windowHours === w.hours ? 'active' : ''}`}
                onClick={() => setWindowHours(w.hours)}
              >
                {isEn ? w.en : w.zh}
              </button>
            ))}
          </div>
        </div>

        {hoverIdx !== null && series[hoverIdx] && (
          <div class="row" style="justify-content:flex-end;margin-bottom:6px;font-size:0.88rem;gap:12px">
            <span class="muted mono-sm">{formatFullTime(series[hoverIdx].ts)}</span>
            <span class="c-cyan mono-sm">
              {series[hoverIdx].busyCpus} / {series[hoverIdx].totalCpus} {isEn ? 'CPUs' : '台 CPU'} ({series[hoverIdx].busyPct.toFixed(1)}%)
            </span>
          </div>
        )}

        {!chartGeom ? (
          <div class="muted" style="text-align:center;padding:34px;background:#080e1a;border:1px solid var(--border);border-radius:8px">
            {isEn ? 'Collecting CPU utilization samples for selected window…' : '所选时间窗口内采样点不足（至少需 2 点）…'}
          </div>
        ) : (
          <svg
            ref={svgRef}
            viewBox={`0 0 ${W} ${H}`}
            style="width:100%;height:auto;max-height:215px;display:block;background:#080e1a;border:1px solid var(--border);border-radius:8px;cursor:crosshair"
            onMouseMove={handleChartMove}
            onMouseLeave={() => setHoverIdx(null)}
          >
            <defs>
              <linearGradient id="gdCpuBusyGrad" x1="0" y1="0" x2="0" y2="1">
                <stop offset="0%" stop-color="#18e0e8" stop-opacity="0.34" />
                <stop offset="100%" stop-color="#18e0e8" stop-opacity="0.02" />
              </linearGradient>
            </defs>
            {chartGeom.yTicks.map((tk) => (
              <g key={tk.val}>
                <line x1={PAD.l} y1={tk.y} x2={W - PAD.r} y2={tk.y} stroke="#193047" stroke-dasharray={tk.val === 0 ? undefined : '3 3'} />
                <text x={PAD.l - 6} y={tk.y + 4} text-anchor="end" fill="#7f9bb8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                  {tk.val}%
                </text>
              </g>
            ))}
            {chartGeom.xTickIndices.map((idx) => (
              <text key={idx} x={chartGeom.xAt(idx)} y={H - 7} text-anchor="middle" fill="#7f9bb8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                {formatTs(series[idx]?.ts || 0, windowHours)}
              </text>
            ))}
            <polygon points={chartGeom.area} fill="url(#gdCpuBusyGrad)" />
            <polyline fill="none" stroke="#18e0e8" stroke-width="2" stroke-linejoin="round" points={chartGeom.poly} />
            {hoverIdx !== null && series[hoverIdx] && (
              <g>
                <line x1={chartGeom.xAt(hoverIdx)} y1={PAD.t} x2={chartGeom.xAt(hoverIdx)} y2={PAD.t + plotH} stroke="#60a5fa" stroke-dasharray="4 3" />
                <circle cx={chartGeom.xAt(hoverIdx)} cy={chartGeom.yAt(series[hoverIdx].busyPct)} r="4" fill="#18e0e8" stroke="#070d16" stroke-width="1.5" />
              </g>
            )}
          </svg>
        )}
      </div>

      {/* Historical Jobs Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'CPU Job History' : '合成处理器历史任务记录'}</h3>
            <span class="badge">{jobs.length}</span>
          </div>
          <div class="row" style="gap:5px">
            {(['all', 'running', 'completed', 'cancelled', 'unknown'] as JobStatusFilter[]).map((st) => (
              <button
                key={st}
                class={`btn btn-xs ${statusFilter === st ? 'active' : ''}`}
                onClick={() => setStatusFilter(st)}
              >
                {st === 'all' ? (isEn ? 'All' : '全部')
                  : st === 'running' ? (isEn ? 'Running' : '进行中')
                  : st === 'completed' ? (isEn ? 'Completed' : '已完成')
                  : st === 'cancelled' ? (isEn ? 'Cancelled' : '已取消')
                  : (isEn ? 'Unknown' : '未知')}
              </button>
            ))}
          </div>
        </div>

        {jobs.length === 0 ? (
          <div class="muted" style="text-align:center;padding:28px">
            {isEn ? 'No historical crafting jobs in this window.' : '所选窗口与状态条件下暂无历史合成任务'}
          </div>
        ) : (
          <div style="overflow-x:auto">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Started' : '开始时间'}</th>
                  <th>CPU</th>
                  <th>{isEn ? 'Output' : '目标产物'}</th>
                  <th style="width:100px">{isEn ? 'Amount' : '数量'}</th>
                  <th style="width:100px">{isEn ? 'Duration' : '耗时'}</th>
                  <th style="width:110px">{isEn ? 'Memory' : '占用字节'}</th>
                  <th style="width:120px">{isEn ? 'Status' : '状态'}</th>
                </tr>
              </thead>
              <tbody>
                {jobs.map((j) => (
                  <tr
                    key={j.jobId}
                    style="cursor:pointer"
                    onClick={() => {
                      setDrawerCpu(null);
                      setDrawerJob(j);
                    }}
                  >
                    <td class="muted mono-sm" style="font-size:0.88rem;white-space:nowrap">{formatFullTime(j.startedAt)}</td>
                    <td style="font-weight:600">{j.cpuName}</td>
                    <td>{j.outputName}</td>
                    <td class="mono-sm">{j.amount > 0 ? formatExactCount(j.amount) : '—'}</td>
                    <td class="mono-sm c-cyan">{formatDur(j.durationSec, isEn)}</td>
                    <td class="mono-sm muted">{formatBytes(j.storageBytes)}</td>
                    <td>{renderJobStatusBadge(j.status)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Right Detail Drawer for CPU or Historical Job */}
      {(drawerCpu || drawerJob) && (
        <div class="drawer">
          <div class="row" style="justify-content:space-between;margin-bottom:12px;padding-bottom:10px;border-bottom:1px solid var(--border)">
            <strong style="font-size:1.07rem;color:var(--cyan)">
              {drawerCpu
                ? `${drawerCpu.name} (${isEn ? 'Live CPU' : '实时处理器'})`
                : `${isEn ? 'Job Details' : '历史任务详情'} · ${drawerJob!.jobId}`}
            </strong>
            <button class="btn btn-xs" onClick={() => { setDrawerCpu(null); setDrawerJob(null); }}>✕</button>
          </div>

          {drawerCpu && (
            <div style="display:flex;flex-direction:column;gap:10px">
              <div class="gd-kpi-mini">
                <div class="muted" style="font-size:0.85rem">{isEn ? 'Capacity & Parallelism' : '存储容量与并行处理器'}</div>
                <div class="mono-sm" style="margin-top:4px">
                  {formatBytes(drawerCpu.storageBytes)} · {isEn ? 'Co-Processors' : '并行处理器'} ×{drawerCpu.coProcessors}
                </div>
              </div>
              <div class="gd-kpi-mini">
                <div class="muted" style="font-size:0.85rem">{isEn ? 'Current Task' : '当前执行任务'}</div>
                {drawerCpu.busy ? (
                  <div style="margin-top:4px;font-size:0.95rem">
                    <div style="font-weight:700">{drawerCpu.outputName}</div>
                    <div class="muted mono-sm" style="font-size:0.88rem;margin-top:3px">
                      {isEn ? 'Target:' : '目标:'} {formatExactCount(drawerCpu.outputAmount || 0, drawerCpu.outputUnit || '')}
                      {' · '}{isEn ? 'Remaining:' : '剩余:'} {drawerCpu.remaining}
                    </div>
                    <div class="muted mono-sm" style="font-size:0.88rem;margin-top:2px">
                      {isEn ? 'Used Memory:' : '占用字节:'} {formatBytes(drawerCpu.usedBytes)} · {formatDur(drawerCpu.elapsedSec, isEn)}
                    </div>
                    {drawerCpu.sourcePlayer && (
                      <div class="muted" style="font-size:0.88rem;margin-top:2px">
                        {isEn ? 'Requested by:' : '下单人:'} {drawerCpu.sourcePlayer}
                      </div>
                    )}
                  </div>
                ) : (
                  <div class="muted" style="margin-top:4px">{isEn ? 'Idle' : '空闲待命'}</div>
                )}
              </div>

              <div style="margin-top:4px">
                <div class="gd-section-sub">{isEn ? 'Recent Jobs on this CPU' : '该 CPU 近期任务'}</div>
                <div style="display:flex;flex-direction:column;gap:6px">
                  {jobs.filter((j) => j.cpuName === drawerCpu.name).slice(0, 8).map((j) => (
                    <div key={j.jobId} class="gd-list-row" style="font-size:0.88rem">
                      <div style="min-width:0">
                        <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">{j.outputName}</div>
                        <div class="muted mono-sm" style="font-size:0.85rem">{formatFullTime(j.startedAt)} · {formatDur(j.durationSec, isEn)}</div>
                      </div>
                      {renderJobStatusBadge(j.status)}
                    </div>
                  ))}
                  {jobs.filter((j) => j.cpuName === drawerCpu.name).length === 0 && (
                    <div class="muted" style="font-size:0.88rem">{isEn ? 'No history for this CPU in window.' : '当前窗口暂无该 CPU 的历史任务'}</div>
                  )}
                </div>
              </div>
            </div>
          )}

          {drawerJob && (
            <div style="display:flex;flex-direction:column;gap:10px;font-size:0.95rem">
              <div class="gd-kpi-mini">
                <div class="muted" style="font-size:0.85rem">{isEn ? 'Output' : '目标产物'}</div>
                <div style="font-weight:700;margin-top:4px">{drawerJob.outputName}</div>
                <code class="muted" style="font-size:0.85rem">{drawerJob.outputKey}</code>
              </div>
              <div class="gd-list-row">
                <span class="muted">CPU</span>
                <strong>{drawerJob.cpuName}</strong>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Status' : '任务状态'}</span>
                {renderJobStatusBadge(drawerJob.status)}
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Amount' : '合成数量'}</span>
                <code class="c-cyan">{formatExactCount(drawerJob.amount)}</code>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Duration' : '任务耗时'}</span>
                <code>{formatDur(drawerJob.durationSec, isEn)}</code>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'CPU Storage' : 'CPU 存储容量'}</span>
                <code>{formatBytes(drawerJob.storageBytes)}</code>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Started At' : '开始时间'}</span>
                <span class="mono-sm" style="font-size:0.88rem">{formatFullTime(drawerJob.startedAt)}</span>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Ended At' : '结束时间'}</span>
                <span class="mono-sm" style="font-size:0.88rem">{drawerJob.endedAt ? formatFullTime(drawerJob.endedAt) : '—'}</span>
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
