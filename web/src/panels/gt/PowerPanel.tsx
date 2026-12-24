import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { formatCompact, formatCompactBig, formatTime } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';
import { GtswnPowerCard } from '../addons/GtswnPowerCard';
import { GtnlPowerCard } from '../addons/GtnlWidgets';
import { TstDysonAndCompCard } from '../addons/TstWidgets';
import { MessTechReactorSafetyBanner, OthEntanglementCard } from '../addons/AddonsWidgets';

interface LscControllerItem {
  id: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  stored: string;
  capacity: string;
  fillPct: number;
  inputEut: number;
  outputEut: number;
  wirelessMode: boolean;
  wirelessEu: string;
  owner: string;
  status: string;
}

interface BatteryBufferItem {
  id: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  stored: string;
  capacity: string;
  fillPct: number;
  tier: string;
  eut: number;
}

interface PowerSnapshot {
  ts: number;
  wirelessAvailable: boolean;
  wirelessEu: string;
  wirelessDeltaEut: number;
  wirelessUsers: number;
  lscTotalStored: string;
  lscTotalCapacity: string;
  lscFillPct: number;
  lscInputEut: number;
  lscOutputEut: number;
  lscCount: number;
  aeAvailable: boolean;
  aeStoredPower: number;
  aeMaxStoredPower: number;
  aeAvgPowerUsage: number;
  lscControllers: LscControllerItem[];
  batteryBuffers: BatteryBufferItem[];
}

interface PowerHistoryPoint {
  ts: number;
  lscInputEut: number;
  lscOutputEut: number;
  wirelessDeltaEut: number;
  aeAvgPowerUsage: number;
  lscFillPct: number;
}

interface AlertThresholds {
  minLscFillPct: number;
  minNetEut: number;
  minWirelessEuExp: number; // 0 = disabled, otherwise 10^n
}

const THRESHOLD_STORAGE_KEY = 'griddeck_gt_power_thresholds_v1';

/**
 * Formats arbitrary-precision integer EU strings (from Java BigInteger) without IEEE-754 overflow.
 */
function formatBigEu(raw: string | number | undefined, unit = 'EU'): string {
  if (raw === null || raw === undefined) return `0 ${unit}`;
  const formatted = formatCompactBig(raw);
  const unitClean = unit.trim();
  return unitClean ? `${formatted} ${unitClean}` : formatted;
}

function formatNumRate(val: number, unit = 'EU/t', signed = false): string {
  if (!Number.isFinite(val)) return `0 ${unit}`;
  const sign = signed && val > 0 ? '+' : val < 0 ? '-' : '';
  const abs = Math.abs(val);
  const compact = formatCompact(abs);
  const base = compact === '0' ? '0' : `${sign}${compact}`;
  const unitClean = unit.trim();
  return unitClean ? `${base} ${unitClean}` : base;
}

function bigIntDigitCount(raw: string): number {
  const clean = (raw || '0').trim().replace(/^-/, '').replace(/^0+/, '');
  return clean.length;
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

function parseSnapshot(rawPayload: unknown): PowerSnapshot {
  const p = asRec(rawPayload);
  const w = asRec(p.wireless || p.wirelessGrid);
  const lsc = asRec(p.lsc || p.lscSummary);
  const batObj = asRec(p.batteryBuffers);
  const ae = asRec(p.ae || p.aePower || p.aeGrid);

  const lscListRaw = asArr(lsc.items || p.lscControllers || p.lscs || lsc.controllers || lsc.list);
  const lscControllers: LscControllerItem[] = lscListRaw.map((item, idx) => {
    const r = asRec(item);
    const stored = asStr(r.storedEu ?? r.stored ?? r.storedEU, '0');
    const capacity = asStr(r.capacityEu ?? r.capacity ?? r.maxCapacity ?? r.euCapacity, '0');
    const fillPct = calcBigPct(stored, capacity, asNum(r.fillPct ?? r.fillPercent ?? r.percent, 0));
    return {
      id: asStr(r.id, `lsc-${idx}`),
      name: asStr(r.name ?? r.displayName, 'Lapotronic Supercapacitor'),
      dim: asNum(r.dim ?? r.dimension, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      stored,
      capacity,
      fillPct,
      inputEut: asNum(r.inputEuPerTick ?? r.inputEut ?? r.avgInput ?? r.input, 0),
      outputEut: asNum(r.outputEuPerTick ?? r.outputEut ?? r.avgOutput ?? r.output, 0),
      wirelessMode: asBool(r.wirelessMode ?? r.wireless, false),
      wirelessEu: asStr(r.wirelessValue ?? r.wirelessEu ?? r.wirelessEU, '0'),
      owner: asStr(r.owner ?? r.ownerName, ''),
      status: asStr(r.status, r.active === false ? 'idle' : 'online')
    };
  });

  const batListRaw = Array.isArray(p.batteryBuffers)
    ? p.batteryBuffers
    : asArr(batObj.items || p.batteries || p.buffers);
  const batteryBuffers: BatteryBufferItem[] = batListRaw.map((item, idx) => {
    const r = asRec(item);
    const stored = asStr(r.storedEu ?? r.stored ?? r.storedEU, '0');
    const capacity = asStr(r.capacityEu ?? r.capacity ?? r.euCapacity ?? r.maxCapacity, '0');
    const fillPct = calcBigPct(stored, capacity, asNum(r.fillPct ?? r.fillPercent, 0));
    return {
      id: asStr(r.id, `bat-${idx}`),
      name: asStr(r.name ?? r.displayName, 'Battery Buffer'),
      dim: asNum(r.dim ?? r.dimension, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      stored,
      capacity,
      fillPct,
      tier: asStr(r.tier ?? r.voltageTier, r.metaTileId ? `#${r.metaTileId}` : ''),
      eut: asNum(r.eut ?? r.avgEut, 0)
    };
  });

  const lscTotalStored = asStr(lsc.totalStoredEu ?? p.lscTotalStored ?? lsc.totalStored ?? lsc.stored, '0');
  const lscTotalCapacity = asStr(lsc.totalCapacityEu ?? p.lscTotalCapacity ?? lsc.totalCapacity ?? lsc.capacity, '0');
  const lscFillPct = calcBigPct(
    lscTotalStored,
    lscTotalCapacity,
    asNum(lsc.fillPct ?? p.lscFillPct ?? lsc.fillPercent, 0)
  );
  const wirelessOwners = asArr(w.owners);
  const wirelessEu = asStr(w.storedEu ?? p.wirelessEu ?? p.wirelessEU ?? w.totalEu ?? w.eu ?? w.stored, '0');
  const aeStored = asNum(ae.storedAe ?? p.aeStoredPower ?? ae.storedPower ?? ae.stored, 0);
  const aeCap = asNum(ae.capacityAe ?? ae.maxStoredAe ?? p.aeMaxStoredPower ?? ae.maxStoredPower ?? ae.capacity, 0);
  const aeUsage = asNum(ae.avgUsageAePerTick ?? p.aeAvgPowerUsage ?? ae.avgPowerUsage ?? ae.avgUsage ?? ae.usagePerTick, 0);

  return {
    ts: asNum(p.timestamp ?? p.ts, Date.now()),
    wirelessAvailable: asBool(w.available ?? p.wirelessAvailable, wirelessEu !== '0'),
    wirelessEu,
    wirelessDeltaEut: asNum(w.deltaEuPerTick ?? p.wirelessDeltaEut ?? p.wirelessDelta ?? w.deltaEut ?? w.eutDelta ?? w.rateEut, 0),
    wirelessUsers: asNum(w.userCount ?? p.wirelessUsers ?? w.users, wirelessOwners.length),
    lscTotalStored,
    lscTotalCapacity,
    lscFillPct,
    lscInputEut: asNum(lsc.totalInputEuPerTick ?? p.lscInputEut ?? lsc.inputEut ?? lsc.totalInputEut ?? lsc.avgInput, 0),
    lscOutputEut: asNum(lsc.totalOutputEuPerTick ?? p.lscOutputEut ?? lsc.outputEut ?? lsc.totalOutputEut ?? lsc.avgOutput, 0),
    lscCount: asNum(lsc.count ?? p.lscCount, lscControllers.length),
    aeAvailable: asBool(ae.available ?? p.aeAvailable, aeUsage > 0 || aeStored > 0),
    aeStoredPower: aeStored,
    aeMaxStoredPower: aeCap,
    aeAvgPowerUsage: aeUsage,
    lscControllers,
    batteryBuffers
  };
}

function parseHistory(rawPayload: unknown): PowerHistoryPoint[] {
  const p = asRec(rawPayload);
  const arr = asArr(p.points || p.history || p.samples || rawPayload);
  return arr.map((item) => {
    const r = asRec(item);
    return {
      ts: asNum(r.ts ?? r.timestamp, 0),
      lscInputEut: asNum(r.lscInputEut ?? r.inputEut ?? r.lscIn, 0),
      lscOutputEut: asNum(r.lscOutputEut ?? r.outputEut ?? r.lscOut, 0),
      wirelessDeltaEut: asNum(r.wirelessDeltaEut ?? r.wirelessDelta ?? r.wirelessRate, 0),
      aeAvgPowerUsage: asNum(r.aeAvgPowerUsage ?? r.aeUsage ?? r.aePowerUsage, 0),
      lscFillPct: asNum(r.lscFillPct ?? r.fillPct, 0)
    };
  });
}

function loadThresholds(): AlertThresholds {
  try {
    const raw = localStorage.getItem(THRESHOLD_STORAGE_KEY);
    if (raw) {
      const o = JSON.parse(raw);
      return {
        minLscFillPct: Math.max(0, Math.min(100, Number(o.minLscFillPct ?? 20))),
        minNetEut: Number(o.minNetEut ?? 0),
        minWirelessEuExp: Math.max(0, Math.min(24, Number(o.minWirelessEuExp ?? 0)))
      };
    }
  } catch {
    // ignore
  }
  return { minLscFillPct: 20, minNetEut: 0, minWirelessEuExp: 0 };
}

type ChartMode = 'lsc_io' | 'wireless_delta' | 'ae_usage';

export default function PowerPanel({ hello, lang, browsingMode, selectedNetworkId, onNavigate, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const caps = useMemo(() => new Set(hello?.capabilities || []), [hello?.capabilities]);
  const hasTst = caps.has('ext.tst.dyson') || caps.has('ext.tst.computation');
  const hasGtnlPower = caps.has('ext.gtnl.steam') || caps.has('ext.gtnl.energy_monitor') || caps.has('ext.gtnl.stellar');
  const hasGtswn = caps.has('ext.gtswn.overview');
  const hasMessTech = caps.has('ext.addons.messtech');
  const hasOth = caps.has('ext.addons.oth');
  const [snap, setSnap] = useState<PowerSnapshot | null>(null);
  const [history, setHistory] = useState<PowerHistoryPoint[]>([]);
  const [chartMode, setChartMode] = useState<ChartMode>('lsc_io');
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [thresholds, setThresholds] = useState<AlertThresholds>(() => loadThresholds());
  const [showThresholdCfg, setShowThresholdCfg] = useState(false);

  const svgRef = useRef<SVGSVGElement | null>(null);
  const reqSeqRef = useRef(0);

  useEffect(() => {
    try {
      localStorage.setItem(THRESHOLD_STORAGE_KEY, JSON.stringify(thresholds));
    } catch {
      // ignore
    }
  }, [thresholds]);

  async function refresh(silent = false) {
    const seq = ++reqSeqRef.current;
    if (!silent) setLoading(true);
    try {
      const [sRes, hRes] = await Promise.all([
        socket.request('ext.gt.power.snapshot', { payload: selectedNetworkId ? { bridgeId: selectedNetworkId } : {} }, 6000),
        socket.request('ext.gt.power.history', { payload: { limit: 120 } }, 6000).catch(() => ({ payload: { points: [] } }))
      ]);
      if (seq !== reqSeqRef.current) return;
      setSnap(parseSnapshot(sRes.payload));
      setHistory(parseHistory(hRes.payload));
      setErr('');
    } catch (e) {
      if (seq === reqSeqRef.current) {
        setErr((e as Error).message);
      }
    } finally {
      if (!silent && seq === reqSeqRef.current) setLoading(false);
    }
  }

  useEffect(() => {
    void refresh(false);
  }, [selectedNetworkId]);

  usePolling(() => refresh(true), 3000, {
    immediate: false,
    socket
  });

  const netLscEut = (snap?.lscInputEut || 0) - (snap?.lscOutputEut || 0);
  const alertLscLow = snap !== null && snap.lscCount > 0 && thresholds.minLscFillPct > 0 && snap.lscFillPct < thresholds.minLscFillPct;
  const alertNetNeg = snap !== null && snap.lscCount > 0 && netLscEut < thresholds.minNetEut;
  const alertWirelessLow =
    snap !== null &&
    snap.wirelessAvailable &&
    thresholds.minWirelessEuExp > 0 &&
    bigIntDigitCount(snap.wirelessEu) <= thresholds.minWirelessEuExp;

  const chartSeries = useMemo(() => {
    const pts = history;
    if (chartMode === 'lsc_io') {
      return {
        primaryLabel: isEn ? 'LSC Input (EU/t)' : 'LSC 输入 (EU/t)',
        secondaryLabel: isEn ? 'LSC Output (EU/t)' : 'LSC 输出 (EU/t)',
        primaryColor: '#18e0e8',
        secondaryColor: '#f5b942',
        unit: 'EU/t',
        primary: pts.map((p) => p.lscInputEut),
        secondary: pts.map((p) => p.lscOutputEut),
        hasSecondary: true
      };
    }
    if (chartMode === 'wireless_delta') {
      return {
        primaryLabel: isEn ? 'Wireless ΔEU/t' : '无线电网 ΔEU/t',
        secondaryLabel: '',
        primaryColor: '#22d39b',
        secondaryColor: '',
        unit: 'EU/t',
        primary: pts.map((p) => p.wirelessDeltaEut),
        secondary: [] as number[],
        hasSecondary: false
      };
    }
    return {
      primaryLabel: isEn ? 'AE2 Avg Usage (AE/t)' : 'AE2 平均功耗 (AE/t)',
      secondaryLabel: '',
      primaryColor: '#60a5fa',
      secondaryColor: '',
      unit: 'AE/t',
      primary: pts.map((p) => p.aeAvgPowerUsage),
      secondary: [] as number[],
      hasSecondary: false
    };
  }, [history, chartMode, isEn]);

  const W = 760;
  const H = 220;
  const PAD = { l: 64, r: 18, t: 16, b: 28 };
  const plotW = W - PAD.l - PAD.r;
  const plotH = H - PAD.t - PAD.b;

  const chartGeom = useMemo(() => {
    const n = history.length;
    if (n < 2) return null;
    const allVals = chartSeries.hasSecondary
      ? [...chartSeries.primary, ...chartSeries.secondary]
      : [...chartSeries.primary];
    let minV = Math.min(0, ...allVals);
    let maxV = Math.max(1, ...allVals);
    if (minV === maxV) {
      maxV = minV + 10;
    }
    const span = maxV - minV;
    const xAt = (i: number) => PAD.l + (i / (n - 1)) * plotW;
    const yAt = (v: number) => PAD.t + (1 - (v - minV) / span) * plotH;

    const pPoints = chartSeries.primary.map((v, i) => `${xAt(i).toFixed(1)},${yAt(v).toFixed(1)}`).join(' ');
    const pArea = `${PAD.l},${yAt(Math.max(minV, 0)).toFixed(1)} ${pPoints} ${(PAD.l + plotW).toFixed(1)},${yAt(Math.max(minV, 0)).toFixed(1)}`;
    const sPoints = chartSeries.hasSecondary
      ? chartSeries.secondary.map((v, i) => `${xAt(i).toFixed(1)},${yAt(v).toFixed(1)}`).join(' ')
      : '';

    const yTicks = [0, 0.25, 0.5, 0.75, 1].map((f) => {
      const val = minV + span * f;
      return { val, y: yAt(val) };
    });

    const xTickIndices = Array.from(new Set([0, Math.floor((n - 1) * 0.25), Math.floor((n - 1) * 0.5), Math.floor((n - 1) * 0.75), n - 1]));

    return { n, minV, maxV, xAt, yAt, pPoints, pArea, sPoints, yTicks, xTickIndices };
  }, [history, chartSeries]);

  function handleChartMove(e: MouseEvent) {
    if (!svgRef.current || !chartGeom) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((e.clientX - rect.left) / Math.max(1, rect.width)) * W;
    const clamped = Math.max(PAD.l, Math.min(PAD.l + plotW, relX));
    const idx = Math.round(((clamped - PAD.l) / plotW) * (chartGeom.n - 1));
    setHoverIdx(Math.max(0, Math.min(chartGeom.n - 1, idx)));
  }

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="power" size={18} />
            <span>{isEn ? 'GT5U & AE2 Power Grid Monitor' : '电力监控中心（GT5U 无线电网 · LSC · AE2）'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Real-time GT5U Wireless EU, Lapotronic Supercapacitor (LSC), Battery Buffers & AE2 Grid Power (3s polling).'
              : '实时监控 GT5U 无线 EU、兰波顿超级电容 (LSC) 吞吐、电池箱储能与 AE2 电网功耗（每 3 秒自动刷新）。'}
          </div>
        </div>
        <div class="row">
          {!browsingMode && (
            <button class={`btn ${showThresholdCfg ? 'active' : ''}`} onClick={() => setShowThresholdCfg((v) => !v)}>
              {isEn ? 'Alert Thresholds' : '阈值告警设置'}
            </button>
          )}
          <button class="btn primary" disabled={loading} onClick={() => void refresh(false)}>
            {loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh Now' : '立即刷新')}
          </button>
        </div>
      </div>

      {err && (
        <div class="card" style="border-color:var(--red);background:rgba(248,113,113,0.09);color:var(--red);padding:10px 14px">
          {isEn ? 'Power telemetry error: ' : '电力数据拉取失败：'}{err}
        </div>
      )}

      {/* Active Alerts Banner */}
      {hasMessTech && (
        <MessTechReactorSafetyBanner
          lang={lang}
          browsingMode={browsingMode}
          isGuest={isGuest}
          onFocusInRts={onFocusInRts}
        />
      )}
      {(alertLscLow || alertNetNeg || alertWirelessLow) && (
        <div class="card" style="border-color:var(--amber);background:rgba(245,185,66,0.1);padding:10px 14px">
          <div class="row" style="gap:10px">
            <span class="gd-pill pill-warn">{isEn ? 'POWER ALERT' : '电力告警'}</span>
            {alertLscLow && (
              <span style="color:var(--amber);font-size:0.95rem">
                {isEn
                  ? `LSC fill ${snap!.lscFillPct.toFixed(1)}% below target ${thresholds.minLscFillPct}%`
                  : `LSC 总储电率 ${snap!.lscFillPct.toFixed(1)}% 低于告警阈值 ${thresholds.minLscFillPct}%`}
              </span>
            )}
            {alertNetNeg && (
              <span style="color:var(--red);font-size:0.95rem">
                {isEn
                  ? `LSC net power ${formatNumRate(netLscEut, 'EU/t', true)} below ${thresholds.minNetEut} EU/t`
                  : `LSC 净功率 ${formatNumRate(netLscEut, 'EU/t', true)} 低于阈值 ${thresholds.minNetEut} EU/t`}
              </span>
            )}
            {alertWirelessLow && (
              <span style="color:var(--amber);font-size:0.95rem">
                {isEn
                  ? `Wireless EU below 10^${thresholds.minWirelessEuExp} EU target`
                  : `无线 EU 储量低于 10^${thresholds.minWirelessEuExp} EU 警戒线`}
              </span>
            )}
          </div>
        </div>
      )}

      {/* Alert Threshold Config */}
      {showThresholdCfg && !browsingMode && (
        <div class="card" style="border-color:rgba(24,224,232,0.45)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong>{isEn ? 'Local Alert Thresholds (saved in browser)' : '本地预警阈值配置（保存在浏览器）'}</strong>
            <button class="btn btn-xs" onClick={() => setShowThresholdCfg(false)}>✕</button>
          </div>
          <div class="row" style="gap:16px">
            <label class="row" style="font-size:0.95rem">
              <span class="muted">{isEn ? 'Min LSC Fill %' : 'LSC 最低储电 %'}</span>
              <input
                type="number"
                min={0}
                max={100}
                style="width:80px"
                value={thresholds.minLscFillPct}
                onInput={(e) => setThresholds((p) => ({ ...p, minLscFillPct: Math.max(0, Math.min(100, Number((e.target as HTMLInputElement).value) || 0)) }))}
              />
            </label>
            <label class="row" style="font-size:0.95rem">
              <span class="muted">{isEn ? 'Min Net EU/t' : 'LSC 最低净功率 EU/t'}</span>
              <input
                type="number"
                style="width:120px"
                value={thresholds.minNetEut}
                onInput={(e) => setThresholds((p) => ({ ...p, minNetEut: Number((e.target as HTMLInputElement).value) || 0 }))}
              />
            </label>
            <label class="row" style="font-size:0.95rem">
              <span class="muted">{isEn ? 'Min Wireless EU (10^N, 0=off)' : '无线 EU 警戒量级 (10^N, 0=关闭)'}</span>
              <input
                type="number"
                min={0}
                max={24}
                style="width:74px"
                value={thresholds.minWirelessEuExp}
                onInput={(e) => setThresholds((p) => ({ ...p, minWirelessEuExp: Math.max(0, Math.min(24, Number((e.target as HTMLInputElement).value) || 0)) }))}
              />
            </label>
          </div>
        </div>
      )}

      {/* Top 4 KPI Cards */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        {/* 1. GT5U Wireless EU */}
        <div
          class="gd-kpi-card"
          style={alertWirelessLow ? 'border-color:var(--red);background:rgba(248,113,113,0.08)' : ''}
        >
          <div class="row" style="justify-content:space-between;margin-bottom:4px">
            <span class="gd-kpi-label" style="margin:0">{isEn ? 'GT5U Wireless EU' : 'GT5U 无线电网总储能'}</span>
            <span class={`badge ${snap?.wirelessAvailable ? 'b-ok' : ''}`}>
              {snap?.wirelessAvailable ? (isEn ? 'ACTIVE' : '已接入') : (isEn ? 'IDLE' : '未启用')}
            </span>
          </div>
          <div class="gd-kpi-big c-cyan" style="font-size:1.57rem">
            {formatBigEu(snap?.wirelessEu ?? '0', 'EU')}
          </div>
          <div class="row" style="justify-content:space-between;margin-top:6px;font-size:0.88rem">
            <span class={((snap?.wirelessDeltaEut || 0) >= 0) ? 'c-ok mono-sm' : 'c-err mono-sm'}>
              Δ {formatNumRate(snap?.wirelessDeltaEut || 0, 'EU/t', true)}
            </span>
            {snap && snap.wirelessUsers > 0 && (
              <span class="muted">{snap.wirelessUsers} {isEn ? 'users' : '用户'}</span>
            )}
          </div>
        </div>

        {/* 2. LSC Total Stored / Capacity */}
        <div
          class="gd-kpi-card"
          style={alertLscLow ? 'border-color:var(--amber);background:rgba(245,185,66,0.08)' : ''}
        >
          <div class="row" style="justify-content:space-between;margin-bottom:4px">
            <span class="gd-kpi-label" style="margin:0">{isEn ? 'LSC Total Storage' : 'LSC 超级电容总储能'}</span>
            <span class={`gd-pill ${alertLscLow ? 'pill-warn' : 'pill-ok'}`}>
              {(snap?.lscFillPct || 0).toFixed(1)}%
            </span>
          </div>
          <div class="gd-kpi-big" style="font-size:1.43rem">
            {formatBigEu(snap?.lscTotalStored ?? '0', 'EU')}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem;margin:4px 0 6px">
            / {formatBigEu(snap?.lscTotalCapacity ?? '0', 'EU')} ({snap?.lscCount || 0} LSC)
          </div>
          <div class="ae-progress-track">
            <div
              class="ae-progress-fill"
              style={`width:${Math.max(0, Math.min(100, snap?.lscFillPct || 0))}%;${alertLscLow ? 'background:var(--amber)' : ''}`}
            />
          </div>
        </div>

        {/* 3. LSC Input vs Output EU/t */}
        <div
          class="gd-kpi-card"
          style={alertNetNeg ? 'border-color:var(--red);background:rgba(248,113,113,0.08)' : ''}
        >
          <div class="row" style="justify-content:space-between;margin-bottom:4px">
            <span class="gd-kpi-label" style="margin:0">{isEn ? 'LSC Throughput (In / Out)' : 'LSC 实时输入 / 输出'}</span>
            <span class={`gd-pill ${netLscEut >= 0 ? 'pill-ok' : 'pill-err'}`}>
              {netLscEut >= 0 ? (isEn ? 'SURPLUS' : '盈余') : (isEn ? 'DEFICIT' : '亏电')}
            </span>
          </div>
          <div class={`gd-kpi-big ${netLscEut >= 0 ? 'c-ok' : 'c-err'}`} style="font-size:1.5rem">
            {formatNumRate(netLscEut, 'EU/t', true)}
          </div>
          <div class="row" style="justify-content:space-between;margin-top:6px;font-size:0.88rem">
            <span class="c-cyan mono-sm">↓ {formatNumRate(snap?.lscInputEut || 0, 'EU/t')}</span>
            <span class="c-warn mono-sm">↑ {formatNumRate(snap?.lscOutputEut || 0, 'EU/t')}</span>
          </div>
        </div>

        {/* 4. AE2 Grid Power */}
        <div class="gd-kpi-card">
          <div class="row" style="justify-content:space-between;margin-bottom:4px">
            <span class="gd-kpi-label" style="margin:0">{isEn ? 'AE2 Grid Power' : 'AE2 电网储能与功耗'}</span>
            <span class={`badge ${snap?.aeAvailable ? 'b-info' : ''}`}>
              {snap?.aeAvailable ? 'ME' : isEn ? 'N/A' : '未接入'}
            </span>
          </div>
          <div class="gd-kpi-big" style="font-size:1.5rem;color:var(--indigo)">
            {formatNumRate(snap?.aeAvgPowerUsage || 0, 'AE/t')}
          </div>
          <div class="muted mono-sm" style="font-size:0.88rem;margin-top:6px">
            {isEn ? 'Stored: ' : '储量: '}{formatNumRate(snap?.aeStoredPower || 0, 'AE')}
            {snap && snap.aeMaxStoredPower > 0 ? ` / ${formatNumRate(snap.aeMaxStoredPower, 'AE')}` : ''}
          </div>
        </div>
      </div>

      {/* Dual-Series Inline SVG Trend Chart */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'Power Trend Telemetry' : '实时电力趋势曲线'}</h3>
            <span class="badge b-info">{history.length} {isEn ? 'samples' : '采样点'}</span>
          </div>
          <div class="row" style="gap:6px">
            <button class={`btn btn-xs ${chartMode === 'lsc_io' ? 'active' : ''}`} onClick={() => setChartMode('lsc_io')}>
              {isEn ? 'LSC In vs Out' : 'LSC 输入/输出'}
            </button>
            <button class={`btn btn-xs ${chartMode === 'wireless_delta' ? 'active' : ''}`} onClick={() => setChartMode('wireless_delta')}>
              {isEn ? 'Wireless ΔEU/t' : '无线 ΔEU/t'}
            </button>
            <button class={`btn btn-xs ${chartMode === 'ae_usage' ? 'active' : ''}`} onClick={() => setChartMode('ae_usage')}>
              {isEn ? 'AE2 Usage' : 'AE2 功耗'}
            </button>
          </div>
        </div>

        {/* Legend & Hover readout */}
        <div class="row" style="justify-content:space-between;margin-bottom:8px;font-size:0.92rem">
          <div class="row" style="gap:14px">
            <span class="row" style="gap:5px">
              <span style={`display:inline-block;width:12px;height:3px;border-radius:2px;background:${chartSeries.primaryColor}`} />
              <span>{chartSeries.primaryLabel}</span>
            </span>
            {chartSeries.hasSecondary && (
              <span class="row" style="gap:5px">
                <span style={`display:inline-block;width:12px;height:3px;border-radius:2px;background:${chartSeries.secondaryColor}`} />
                <span>{chartSeries.secondaryLabel}</span>
              </span>
            )}
          </div>
          {hoverIdx !== null && history[hoverIdx] ? (
            <div class="mono-sm" style="color:var(--text)">
              <span class="muted">{formatTime(history[hoverIdx].ts)} · </span>
              <span style={`color:${chartSeries.primaryColor}`}>
                {formatNumRate(chartSeries.primary[hoverIdx] || 0, chartSeries.unit, chartMode === 'wireless_delta')}
              </span>
              {chartSeries.hasSecondary && (
                <>
                  <span class="muted"> / </span>
                  <span style={`color:${chartSeries.secondaryColor}`}>
                    {formatNumRate(chartSeries.secondary[hoverIdx] || 0, chartSeries.unit)}
                  </span>
                </>
              )}
            </div>
          ) : (
            <span class="muted" style="font-size:0.88rem">{isEn ? 'Hover chart to inspect samples' : '鼠标悬停图表查看采样明细'}</span>
          )}
        </div>

        {!chartGeom ? (
          <div class="muted" style="text-align:center;padding:42px 0;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px">
            {isEn ? 'Collecting power history samples (need ≥ 2 points)…' : '正在采集电力历史样本（至少需要 2 个采样点）…'}
          </div>
        ) : (
          <svg
            ref={svgRef}
            viewBox={`0 0 ${W} ${H}`}
            style="width:100%;height:auto;max-height:240px;display:block;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px;cursor:crosshair"
            onMouseMove={handleChartMove}
            onMouseLeave={() => setHoverIdx(null)}
          >
            <defs>
              <linearGradient id="gdPwrAreaGrad" x1="0" y1="0" x2="0" y2="1">
                <stop offset="0%" stop-color={chartSeries.primaryColor} stop-opacity="0.28" />
                <stop offset="100%" stop-color={chartSeries.primaryColor} stop-opacity="0.02" />
              </linearGradient>
            </defs>

            {/* Y Grid & Labels */}
            {chartGeom.yTicks.map((tk, i) => (
              <g key={i}>
                <line
                  x1={PAD.l}
                  y1={tk.y}
                  x2={W - PAD.r}
                  y2={tk.y}
                  stroke="var(--border)"
                  stroke-dasharray={i === 0 ? undefined : '3 3'}
                  stroke-width="1"
                />
                <text
                  x={PAD.l - 6}
                  y={tk.y + 4}
                  text-anchor="end"
                  fill="var(--muted)"
                  font-size="10.5"
                  font-family="ui-monospace, Consolas, monospace"
                >
                  {formatNumRate(tk.val, '', false).trim()}
                </text>
              </g>
            ))}

            {/* X Labels */}
            {chartGeom.xTickIndices.map((idx) => (
              <text
                key={idx}
                x={chartGeom.xAt(idx)}
                y={H - 8}
                text-anchor="middle"
                fill="var(--muted)"
                font-size="10.5"
                font-family="ui-monospace, Consolas, monospace"
              >
                {formatTime(history[idx]?.ts || 0)}
              </text>
            ))}

            {/* Primary Area & Line */}
            <polygon points={chartGeom.pArea} fill="url(#gdPwrAreaGrad)" />
            <polyline
              fill="none"
              stroke={chartSeries.primaryColor}
              stroke-width="2"
              stroke-linejoin="round"
              points={chartGeom.pPoints}
            />

            {/* Secondary Line */}
            {chartSeries.hasSecondary && (
              <polyline
                fill="none"
                stroke={chartSeries.secondaryColor}
                stroke-width="2"
                stroke-linejoin="round"
                points={chartGeom.sPoints}
              />
            )}

            {/* Hover Crosshair */}
            {hoverIdx !== null && history[hoverIdx] && (
              <g>
                <line
                  x1={chartGeom.xAt(hoverIdx)}
                  y1={PAD.t}
                  x2={chartGeom.xAt(hoverIdx)}
                  y2={PAD.t + plotH}
                  stroke="var(--cyan)"
                  stroke-dasharray="4 3"
                  stroke-width="1.2"
                />
                <circle
                  cx={chartGeom.xAt(hoverIdx)}
                  cy={chartGeom.yAt(chartSeries.primary[hoverIdx] || 0)}
                  r="4"
                  fill={chartSeries.primaryColor}
                  stroke="var(--panel)"
                  stroke-width="1.5"
                />
                {chartSeries.hasSecondary && (
                  <circle
                    cx={chartGeom.xAt(hoverIdx)}
                    cy={chartGeom.yAt(chartSeries.secondary[hoverIdx] || 0)}
                    r="4"
                    fill={chartSeries.secondaryColor}
                    stroke="var(--panel)"
                    stroke-width="1.5"
                  />
                )}
              </g>
            )}
          </svg>
        )}
      </div>

      {/* LSC Controllers Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'Lapotronic Supercapacitor (LSC) Controllers' : 'LSC 兰波顿超级电容阵列'}</h3>
            <span class="badge b-info">{snap?.lscControllers.length || 0}</span>
          </div>
          <span class="muted" style="font-size:0.88rem">
            {isEn ? 'Only scans loaded chunks (zero implicit chunk loading)' : '仅扫描已加载区块内的 LSC 控制器（零隐式加载）'}
          </span>
        </div>

        {!snap || snap.lscControllers.length === 0 ? (
          <div class="muted" style="text-align:center;padding:24px">
            {isEn ? 'No loaded LSC controllers detected.' : '当前已加载区块内未检测到 LSC 兰波顿超级电容控制器'}
          </div>
        ) : (
          <div style="overflow-x:auto">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Controller' : 'LSC 控制器'}</th>
                  <th>{isEn ? 'Coords' : '坐标'}</th>
                  <th>{isEn ? 'Storage & Fill' : '储量 / 容量'}</th>
                  <th>{isEn ? 'Input EU/t' : '输入 EU/t'}</th>
                  <th>{isEn ? 'Output EU/t' : '输出 EU/t'}</th>
                  <th>{isEn ? 'Mode' : '模式'}</th>
                  <th style="width:110px">{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {snap.lscControllers.map((c) => {
                  const low = thresholds.minLscFillPct > 0 && c.fillPct < thresholds.minLscFillPct;
                  return (
                    <tr key={c.id}>
                      <td>
                        <div style="font-weight:600">{c.name}</div>
                        {c.owner && <div class="muted" style="font-size:0.85rem">{c.owner}</div>}
                      </td>
                      <td class="mono-sm muted">{isEn ? `Dim ${c.dim}` : `维度 ${c.dim}`} ({c.x}, {c.y}, {c.z})</td>
                      <td style="min-width:190px">
                        <div class="row" style="justify-content:space-between;font-size:0.88rem;margin-bottom:3px">
                          <span class="mono-sm">{formatBigEu(c.stored)} / {formatBigEu(c.capacity)}</span>
                          <span class={`gd-pill ${low ? 'pill-warn' : 'pill-ok'}`}>{c.fillPct.toFixed(1)}%</span>
                        </div>
                        <div class="ae-progress-track">
                          <div class="ae-progress-fill" style={`width:${c.fillPct}%;${low ? 'background:var(--amber)' : ''}`} />
                        </div>
                      </td>
                      <td class="mono-sm c-cyan">{formatNumRate(c.inputEut, 'EU/t')}</td>
                      <td class="mono-sm c-warn">{formatNumRate(c.outputEut, 'EU/t')}</td>
                      <td>
                        {c.wirelessMode ? (
                          <span class="badge b-ok">{isEn ? 'Wireless' : '无线模式'}</span>
                        ) : (
                          <span class="badge">{isEn ? 'Local' : '本地缓存'}</span>
                        )}
                      </td>
                      <td>
                        {onFocusInRts && (
                          <button
                            class="btn btn-xs"
                            onClick={() => onFocusInRts({ dim: c.dim, x: c.x, y: c.y, z: c.z, label: c.name })}
                          >
                            🎯 {isEn ? '3D Focus' : '3D 定位'}
                          </button>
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

      {/* Battery Buffers Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div class="row">
            <h3 style="margin:0">{isEn ? 'GT Battery Buffers' : 'GT 电池箱监控'}</h3>
            <span class="badge">{snap?.batteryBuffers.length || 0}</span>
          </div>
        </div>

        {!snap || snap.batteryBuffers.length === 0 ? (
          <div class="muted" style="text-align:center;padding:20px">
            {isEn ? 'No loaded GT battery buffers detected.' : '当前已加载区块内未检测到 GT 电池箱'}
          </div>
        ) : (
          <div style="overflow-x:auto">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Battery Buffer' : '电池箱名称'}</th>
                  <th>{isEn ? 'Tier' : '电压等级'}</th>
                  <th>{isEn ? 'Coords' : '坐标'}</th>
                  <th>{isEn ? 'Stored / Capacity' : '储量 / 容量'}</th>
                  <th style="width:110px">{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {snap.batteryBuffers.map((b) => (
                  <tr key={b.id}>
                    <td style="font-weight:600">{b.name}</td>
                    <td>{b.tier ? <span class="badge b-info">{b.tier}</span> : <span class="muted">—</span>}</td>
                    <td class="mono-sm muted">{isEn ? `Dim ${b.dim}` : `维度 ${b.dim}`} ({b.x}, {b.y}, {b.z})</td>
                    <td style="min-width:190px">
                      <div class="row" style="justify-content:space-between;font-size:0.88rem;margin-bottom:3px">
                        <span class="mono-sm">{formatBigEu(b.stored)} / {formatBigEu(b.capacity)}</span>
                        <span class="mono-sm c-cyan">{b.fillPct.toFixed(1)}%</span>
                      </div>
                      <div class="ae-progress-track">
                        <div class="ae-progress-fill" style={`width:${b.fillPct}%`} />
                      </div>
                    </td>
                    <td>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() => onFocusInRts({ dim: b.dim, x: b.x, y: b.y, z: b.z, label: b.name })}
                        >
                          🎯 {isEn ? '3D Focus' : '3D 定位'}
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Optional Mod Expansion Power Cards (zero render/RPC on pure vanilla GTNH 2.9.0) */}
      {hasGtswn && <GtswnPowerCard lang={lang} onNavigate={onNavigate} />}
      {hasTst && <TstDysonAndCompCard lang={lang} onFocusInRts={onFocusInRts} />}
      {hasGtnlPower && <GtnlPowerCard lang={lang} />}
      {hasOth && <OthEntanglementCard lang={lang} onFocusInRts={onFocusInRts} />}
    </div>
  );
}
