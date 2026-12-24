import { useMemo, useState } from 'preact/hooks';
import { formatCompact, formatCompactBig } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';

export interface WirelessHistorySample {
  ts: number;
  eut: number;
  euStored: string;
  inEut: number;
  outEut: number;
}

export interface MonitorProfileItem {
  id: string;
  name: string;
  uuid: string;
  enabled: boolean;
  euStored: string;
  avgEut: number;
}

export interface GtswnOverviewData {
  ts: number;
  available: boolean;
  healthStatus: string;
  detectedVersion: string;
  healthDetail: string;
  safetyEnabled: boolean;
  wireless: {
    available: boolean;
    online: boolean;
    networkUuid: string;
    owner: string;
    euStored: string;
    eut: number;
    eutStr: string;
    avgEut: number;
    avgEutStr: string;
    history: WirelessHistorySample[];
    profiles: MonitorProfileItem[];
  };
  counts: {
    devices: number;
    devicesRunning: number;
    devicesIdle: number;
    devicesError: number;
    devicesOffline: number;
    quantumControllers: number;
    quantumControllersOnline: number;
    quantumIncorporations: number;
    quantumSecurity: number;
    wirelessNodes: number;
    uplinkNodes: number;
    downlinkNodes: number;
    profiles: number;
  };
  totals: {
    inAvgEut: number;
    outAvgEut: number;
    netAvgEut: number;
  };
}

export function formatBigEu(raw: string | number | undefined, unit = 'EU'): string {
  if (raw === null || raw === undefined) return `0 ${unit}`;
  const formatted = formatCompactBig(raw);
  const unitClean = unit.trim();
  return unitClean ? `${formatted} ${unitClean}` : formatted;
}

export function formatRate(val: number, unit = 'EU/t', signed = false): string {
  if (!Number.isFinite(val)) return `0 ${unit}`;
  const sign = signed && val > 0 ? '+' : val < 0 ? '-' : '';
  const abs = Math.abs(val);
  const compact = formatCompact(abs);
  const unitClean = unit.trim();
  const base = compact === '0' ? '0' : `${sign}${compact}`;
  return unitClean ? `${base} ${unitClean}` : base;
}

export function labelGtswnHealthStatus(isEn: boolean, status: string): string {
  const s = (status || '').toUpperCase();
  if (isEn) {
    if (s === 'ACTIVE') return 'Active';
    if (s === 'FALLBACK') return 'Fallback';
    if (s === 'FAILED') return 'Failed';
    if (s === 'SKIPPED') return 'Skipped';
    return 'Unknown';
  }
  if (s === 'ACTIVE') return '桥接正常';
  if (s === 'FALLBACK') return '降级兼容';
  if (s === 'FAILED') return '桥接异常';
  if (s === 'SKIPPED') return '已跳过';
  return '未知';
}

export function parseGtswnOverview(payload: unknown): GtswnOverviewData {
  const p = asRec(payload);
  const w = asRec(p.wireless);
  const c = asRec(p.counts);
  const t = asRec(p.totals);

  const history: WirelessHistorySample[] = asArr(w.history).map((item) => {
    const r = asRec(item);
    return {
      ts: asNum(r.ts, 0),
      eut: asNum(r.eut, 0),
      euStored: asStr(r.euStored, '0'),
      inEut: asNum(r.inEut, 0),
      outEut: asNum(r.outEut, 0)
    };
  });

  const profiles: MonitorProfileItem[] = asArr(w.profiles).map((item, idx) => {
    const r = asRec(item);
    return {
      id: asStr(r.id, `profile-${idx}`),
      name: asStr(r.name, `Profile ${idx + 1}`),
      uuid: asStr(r.uuid, ''),
      enabled: asBool(r.enabled, true),
      euStored: asStr(r.euStored, '0'),
      avgEut: asNum(r.avgEut, 0)
    };
  });

  return {
    ts: asNum(p.ts, Date.now()),
    available: asBool(p.available, false),
    healthStatus: asStr(p.healthStatus, 'FALLBACK'),
    detectedVersion: asStr(p.detectedVersion, 'not_loaded'),
    healthDetail: asStr(p.healthDetail, ''),
    safetyEnabled: asBool(p.safetyEnabled, true),
    wireless: {
      available: asBool(w.available, false),
      online: asBool(w.online, false),
      networkUuid: asStr(w.networkUuid, ''),
      owner: asStr(w.owner, ''),
      euStored: asStr(w.euStored, '0'),
      eut: asNum(w.eut, 0),
      eutStr: asStr(w.eutStr, '0'),
      avgEut: asNum(w.avgEut, 0),
      avgEutStr: asStr(w.avgEutStr, '0'),
      history,
      profiles
    },
    counts: {
      devices: asNum(c.devices, 0),
      devicesRunning: asNum(c.devicesRunning, 0),
      devicesIdle: asNum(c.devicesIdle, 0),
      devicesError: asNum(c.devicesError, 0),
      devicesOffline: asNum(c.devicesOffline, 0),
      quantumControllers: asNum(c.quantumControllers, 0),
      quantumControllersOnline: asNum(c.quantumControllersOnline, 0),
      quantumIncorporations: asNum(c.quantumIncorporations, 0),
      quantumSecurity: asNum(c.quantumSecurity, 0),
      wirelessNodes: asNum(c.wirelessNodes, 0),
      uplinkNodes: asNum(c.uplinkNodes, 0),
      downlinkNodes: asNum(c.downlinkNodes, 0),
      profiles: asNum(c.profiles, profiles.length)
    },
    totals: {
      inAvgEut: asNum(t.inAvgEut, 0),
      outAvgEut: asNum(t.outAvgEut, 0),
      netAvgEut: asNum(t.netAvgEut, 0)
    }
  };
}

/**
 * Progressive lightweight embedded card for PowerPanel (zero dependency on full GtswnPanel bundle).
 * Stops polling immediately if `ext.gtswn` is unavailable or tab is hidden.
 */
export function GtswnPowerCard({
  lang,
  onNavigate
}: {
  lang?: UiLang;
  onNavigate?: (navId: string) => void;
}) {
  const isEn = lang === 'en';
  const [data, setData] = useState<GtswnOverviewData | null>(null);
  const [unavailable, setUnavailable] = useState(false);

  usePolling(
    async () => {
      try {
        const res = await socket.request('ext.gtswn.overview', { payload: { historyLimit: 36 } }, 5000);
        setData(parseGtswnOverview(res.payload));
        setUnavailable(false);
      } catch {
        setUnavailable(true);
      }
    },
    5000,
    { enabled: !unavailable, immediate: true, socket }
  );

  const spark = useMemo(() => {
    const pts = data?.wireless.history || [];
    if (pts.length < 2) return null;
    const vals = pts.map((p) => p.eut);
    let minV = Math.min(0, ...vals);
    let maxV = Math.max(1, ...vals);
    if (minV === maxV) maxV = minV + 10;
    const span = maxV - minV;
    const w = 240;
    const h = 48;
    const poly = vals
      .map((v, i) => {
        const x = (i / (vals.length - 1)) * w;
        const y = h - 4 - ((v - minV) / span) * (h - 8);
        return `${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .join(' ');
    const zeroY = h - 4 - ((0 - minV) / span) * (h - 8);
    return { w, h, poly, zeroY };
  }, [data]);

  if (unavailable && !data) {
    return null;
  }

  return (
    <div class="card" style="border-left:3px solid var(--cyan)">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div class="row" style="gap:8px">
          <Icon name="power" size={16} />
          <strong style="font-size:1rem">
            {isEn ? 'GTSWN Wireless Grid & Quantum AE' : 'GTSWN 无线电网与量子 AE'}
          </strong>
          {data && (
            <span class={data.wireless.online ? 'gd-pill pill-ok' : 'gd-pill pill-warn'}>
              {data.wireless.online
                ? isEn ? 'Online' : '无线在线'
                : labelGtswnHealthStatus(isEn, data.healthStatus)}
            </span>
          )}
          {data && (
            <span class={data.safetyEnabled ? 'badge b-ok' : 'badge b-warn'}>
              {data.safetyEnabled
                ? isEn ? 'Safety ON' : '安全保护开启'
                : isEn ? 'Safety OFF' : '安全保护关闭'}
            </span>
          )}
        </div>
        {onNavigate && (
          <button class="btn btn-xs" onClick={() => onNavigate('gtswn')}>
            {isEn ? 'Open GTSWN Panel →' : '打开 GTSWN 面板 →'}
          </button>
        )}
      </div>

      {!data ? (
        <div class="muted" style="font-size:0.9rem">
          {isEn ? 'Loading GTSWN telemetry…' : '正在加载 GTSWN 遥测数据…'}
        </div>
      ) : (
        <div class="row" style="justify-content:space-between;gap:14px;align-items:center">
          <div class="gd-kpi-grid gd-kpi-4" style="flex:1;min-width:280px">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'GTSWN Stored EU' : '无线电网储量'}</div>
              <div class="mono-sm c-cyan" style="font-size:1.05rem;font-weight:700">
                {formatBigEu(data.wireless.euStored, 'EU')}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Live / Avg EU/t' : '瞬时 / 平均功率'}</div>
              <div
                class={`mono-sm ${data.wireless.eut >= 0 ? 'c-ok' : 'c-err'}`}
                style="font-size:1.02rem;font-weight:700"
              >
                {formatRate(data.wireless.eut, 'EU/t', true)}
              </div>
              <div class="muted" style="font-size:0.85rem">
                {isEn ? 'Avg ' : '均值 '}
                {formatRate(data.wireless.avgEut, 'EU/t', true)}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Bound DIT Devices' : '台账设备 (DIT)'}</div>
              <div class="mono-sm" style="font-size:1.05rem;font-weight:700">
                {data.counts.devices}
              </div>
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `${data.counts.devicesRunning} running`
                  : `${data.counts.devicesRunning} 运行中`}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Quantum & Nodes' : '量子控制器与节点'}</div>
              <div class="mono-sm" style="font-size:1.05rem;font-weight:700">
                {data.counts.quantumControllers} / {data.counts.wirelessNodes}
              </div>
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `${data.counts.quantumIncorporations} incorporated`
                  : `${data.counts.quantumIncorporations} 已并网`}
              </div>
            </div>
          </div>

          {spark && (
            <div style="flex-shrink:0;background:var(--slot-bg);border:1px solid var(--border);border-radius:3px;padding:6px 8px">
              <div class="muted" style="font-size:0.85rem;margin-bottom:3px">
                {isEn ? 'EU/t Sparkline' : '无线功率走势'}
              </div>
              <svg width={spark.w} height={spark.h} viewBox={`0 0 ${spark.w} ${spark.h}`}>
                <line
                  x1="0"
                  y1={spark.zeroY}
                  x2={spark.w}
                  y2={spark.zeroY}
                  stroke="var(--border-strong)"
                  stroke-dasharray="3,3"
                  stroke-width="1"
                />
                <polyline
                  fill="none"
                  stroke="var(--cyan)"
                  stroke-width="2"
                  stroke-linejoin="round"
                  points={spark.poly}
                />
              </svg>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
