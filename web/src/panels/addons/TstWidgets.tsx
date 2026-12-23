import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { RtsFocusTarget, UiLang } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

export interface TstDysonAndCompCardProps {
  lang?: UiLang;
  onFocusInRts?: (target: RtsFocusTarget) => void;
}

interface DysonGalaxyItem {
  teamId: string;
  teamName: string;
  ownerName: string;
  galaxy: string;
  galaxyZh: string;
  galaxyEn: string;
  galaxyOrder: number;
  present: boolean;
  solarSails: number;
  nodes: number;
  maxSailCapacity: string;
  solarSailToDelete: number;
  overflowing: boolean;
  usingBigInteger: boolean;
  maxPowerPoint: string;
  usedPowerPoint: string;
  availablePowerPoint: string;
  maxPowerPointFormatted: string;
  usedPowerPointFormatted: string;
  availablePowerPointFormatted: string;
  powerUtilPct: number;
}

interface WirelessComputationItem {
  teamId: string;
  teamName: string;
  wirelessEnabled: boolean;
  astralArrayActive: boolean;
  latestActivatedAstralArray: number;
  upload: number;
  download: number;
  netHeadroom: number;
  latestUpload: number;
  previewUploaded: number;
  latestDownload: number;
  previewDownloaded: number;
  hasPosition: boolean;
  dim: number;
  x: number;
  y: number;
  z: number;
}

interface TstOverviewData {
  available: boolean;
  dysonAvailable: boolean;
  computationAvailable: boolean;
  bridgeStatus: string;
  detectedVersion: string;
  bridgeDetail: string;
  timestamp: number;
  dyson: {
    teamCount: number;
    activeGalaxyCount: number;
    totalSolarSails: number;
    totalSolarSailsStr: string;
    totalNodes: number;
    totalNodesStr: string;
    totalMaxPowerPoint: string;
    totalMaxPowerPointFormatted: string;
    totalUsedPowerPoint: string;
    totalUsedPowerPointFormatted: string;
    totalAvailablePowerPoint: string;
    totalAvailablePowerPointFormatted: string;
    overflowGalaxyCount: number;
    totalSolarSailToDelete: number;
    galaxies: DysonGalaxyItem[];
  };
  computation: {
    networkCount: number;
    enabledCount: number;
    astralArrayActiveCount: number;
    totalUpload: number;
    totalDownload: number;
    totalNetHeadroom: number;
    networks: WirelessComputationItem[];
  };
}

const SUFFIXES = ['', 'K', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y'];

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
}

function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function asStr(v: unknown, def = ''): string {
  if (v === null || v === undefined) return def;
  return String(v);
}

function asNum(v: unknown, def = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return def;
}

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function formatBigIntCompact(raw: string | number | undefined): string {
  if (raw === null || raw === undefined) return '0';
  let s = String(raw).trim();
  if (!s) return '0';
  let neg = false;
  if (s.startsWith('-')) {
    neg = true;
    s = s.slice(1);
  }
  if (s.includes('.') || s.includes('e') || s.includes('E')) {
    const n = Number(s);
    if (!Number.isFinite(n)) return `${neg ? '-' : ''}${s}`;
    return formatCompactNum(neg ? -n : n);
  }
  s = s.replace(/^0+/, '') || '0';
  if (s.length <= 3) {
    return `${neg ? '-' : ''}${s}`;
  }
  const group = Math.floor((s.length - 1) / 3);
  if (group < SUFFIXES.length) {
    const intLen = s.length - group * 3;
    const intPart = s.slice(0, intLen);
    const fracPart = s.slice(intLen, intLen + 2).replace(/0+$/, '');
    const sep = fracPart ? `.${fracPart}` : '';
    return `${neg ? '-' : ''}${intPart}${sep} ${SUFFIXES[group]}`;
  }
  const exp = s.length - 1;
  return `${neg ? '-' : ''}${s[0]}.${s.slice(1, 3)}e${exp}`;
}

function formatCompactNum(val: number, signed = false): string {
  if (!Number.isFinite(val)) return '0';
  const sign = signed && val > 0 ? '+' : val < 0 ? '-' : '';
  const abs = Math.abs(val);
  if (abs === 0) return '0';
  if (abs < 1000) {
    return `${sign}${Math.round(abs).toLocaleString()}`;
  }
  const group = Math.min(SUFFIXES.length - 1, Math.floor(Math.log10(abs) / 3));
  const scaled = abs / Math.pow(1000, group);
  const txt = scaled >= 100 ? scaled.toFixed(0) : scaled >= 10 ? scaled.toFixed(1) : scaled.toFixed(2);
  return `${sign}${txt} ${SUFFIXES[group]}`;
}

function parseOverview(rawPayload: unknown): TstOverviewData {
  const p = asRec(rawPayload);
  const d = asRec(p.dyson);
  const c = asRec(p.computation);

  const galaxies: DysonGalaxyItem[] = asArr(d.galaxies).map((item) => {
    const r = asRec(item);
    const maxPowerPoint = asStr(r.maxPowerPoint, '0');
    const usedPowerPoint = asStr(r.usedPowerPoint, '0');
    const availablePowerPoint = asStr(r.availablePowerPoint, '0');
    const solarSailToDelete = Math.max(0, asNum(r.solarSailToDelete, 0));
    return {
      teamId: asStr(r.teamId),
      teamName: asStr(r.teamName, asStr(r.teamId)),
      ownerName: asStr(r.ownerName),
      galaxy: asStr(r.galaxy),
      galaxyZh: asStr(r.galaxyZh, asStr(r.galaxy)),
      galaxyEn: asStr(r.galaxyEn, asStr(r.galaxy)),
      galaxyOrder: asNum(r.galaxyOrder, 99),
      present: asBool(r.present, false),
      solarSails: Math.max(0, asNum(r.solarSails, 0)),
      nodes: Math.max(0, asNum(r.nodes, 0)),
      maxSailCapacity: asStr(r.maxSailCapacity, '0'),
      solarSailToDelete,
      overflowing: asBool(r.overflowing, solarSailToDelete > 0),
      usingBigInteger: asBool(r.usingBigInteger, false),
      maxPowerPoint,
      usedPowerPoint,
      availablePowerPoint,
      maxPowerPointFormatted: asStr(r.maxPowerPointFormatted, formatBigIntCompact(maxPowerPoint)),
      usedPowerPointFormatted: asStr(r.usedPowerPointFormatted, formatBigIntCompact(usedPowerPoint)),
      availablePowerPointFormatted: asStr(r.availablePowerPointFormatted, formatBigIntCompact(availablePowerPoint)),
      powerUtilPct: Math.max(0, Math.min(100, asNum(r.powerUtilPct, 0)))
    };
  });

  const networks: WirelessComputationItem[] = asArr(c.networks).map((item) => {
    const r = asRec(item);
    const pos = asRec(r.controllerPosition);
    const hasPosition = asBool(r.hasPosition, Boolean(r.controllerPosition));
    const upload = Math.max(0, asNum(r.upload, 0));
    const download = Math.max(0, asNum(r.download, 0));
    return {
      teamId: asStr(r.teamId),
      teamName: asStr(r.teamName, asStr(r.teamId)),
      wirelessEnabled: asBool(r.wirelessEnabled, false),
      astralArrayActive: asBool(r.astralArrayActive, false),
      latestActivatedAstralArray: Math.max(0, asNum(r.latestActivatedAstralArray, 0)),
      upload,
      download,
      netHeadroom: asNum(r.netHeadroom, upload - download),
      latestUpload: Math.max(0, asNum(r.latestUpload, 0)),
      previewUploaded: Math.max(0, asNum(r.previewUploaded, 0)),
      latestDownload: Math.max(0, asNum(r.latestDownload, 0)),
      previewDownloaded: Math.max(0, asNum(r.previewDownloaded, 0)),
      hasPosition,
      dim: asNum(pos.dim ?? r.dim, 0),
      x: asNum(pos.x ?? r.x, 0),
      y: asNum(pos.y ?? r.y, 0),
      z: asNum(pos.z ?? r.z, 0)
    };
  });

  const totalMaxPowerPoint = asStr(d.totalMaxPowerPoint, '0');
  const totalUsedPowerPoint = asStr(d.totalUsedPowerPoint, '0');
  const totalAvailablePowerPoint = asStr(d.totalAvailablePowerPoint, '0');

  return {
    available: asBool(p.available, false),
    dysonAvailable: asBool(p.dysonAvailable, false),
    computationAvailable: asBool(p.computationAvailable, false),
    bridgeStatus: asStr(p.bridgeStatus, 'FAILED'),
    detectedVersion: asStr(p.detectedVersion, ''),
    bridgeDetail: asStr(p.bridgeDetail, ''),
    timestamp: asNum(p.timestamp, Date.now()),
    dyson: {
      teamCount: asNum(d.teamCount, 0),
      activeGalaxyCount: asNum(d.activeGalaxyCount, 0),
      totalSolarSails: asNum(d.totalSolarSails, 0),
      totalSolarSailsStr: asStr(d.totalSolarSailsStr, String(asNum(d.totalSolarSails, 0))),
      totalNodes: asNum(d.totalNodes, 0),
      totalNodesStr: asStr(d.totalNodesStr, String(asNum(d.totalNodes, 0))),
      totalMaxPowerPoint,
      totalMaxPowerPointFormatted: asStr(d.totalMaxPowerPointFormatted, formatBigIntCompact(totalMaxPowerPoint)),
      totalUsedPowerPoint,
      totalUsedPowerPointFormatted: asStr(d.totalUsedPowerPointFormatted, formatBigIntCompact(totalUsedPowerPoint)),
      totalAvailablePowerPoint,
      totalAvailablePowerPointFormatted: asStr(
        d.totalAvailablePowerPointFormatted,
        formatBigIntCompact(totalAvailablePowerPoint)
      ),
      overflowGalaxyCount: asNum(d.overflowGalaxyCount, 0),
      totalSolarSailToDelete: asNum(d.totalSolarSailToDelete, 0),
      galaxies
    },
    computation: {
      networkCount: asNum(c.networkCount, networks.length),
      enabledCount: asNum(c.enabledCount, 0),
      astralArrayActiveCount: asNum(c.astralArrayActiveCount, 0),
      totalUpload: asNum(c.totalUpload, 0),
      totalDownload: asNum(c.totalDownload, 0),
      totalNetHeadroom: asNum(c.totalNetHeadroom, 0),
      networks
    }
  };
}

function isUnavailableExtError(message: string): boolean {
  const m = message.toLowerCase();
  return (
    m.includes('unknown_action') ||
    m.includes('unknown action') ||
    m.includes('unknown_extension') ||
    m.includes('extension_not_active') ||
    m.includes('extension_disabled') ||
    m.includes('not_found') ||
    m.includes('waiting_dep')
  );
}

/**
 * Embedded card for PowerPanel & Dashboard displaying:
 * 1. TST Dyson Sphere Program across all 7 galaxies (with red solar-sail overflow alerts);
 * 2. TST Wireless Computation Network (upload/download/headroom, Astral Array state, 3D RTS focus).
 */
export function TstDysonAndCompCard({ lang, onFocusInRts }: TstDysonAndCompCardProps) {
  const isEn = lang === 'en';
  const [data, setData] = useState<TstOverviewData | null>(null);
  const [extAbsent, setExtAbsent] = useState(false);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [selectedTeam, setSelectedTeam] = useState('');
  const [onlyActiveGalaxies, setOnlyActiveGalaxies] = useState(false);

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.tst.overview', { payload: {} }, 6000);
      setData(parseOverview(res.payload));
      setExtAbsent(false);
      setErr('');
    } catch (e) {
      const msg = (e as Error).message || '';
      if (isUnavailableExtError(msg)) {
        setExtAbsent(true);
        setErr('');
      } else {
        setErr(msg);
      }
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
    const timer = window.setInterval(refresh, 5000);
    return () => window.clearInterval(timer);
  }, []);

  const allTeams = useMemo(() => {
    if (!data) return [] as Array<{ id: string; name: string }>;
    const map = new Map<string, string>();
    for (const g of data.dyson.galaxies) {
      if (g.teamId && !map.has(g.teamId)) {
        map.set(g.teamId, g.teamName || g.teamId);
      }
    }
    for (const n of data.computation.networks) {
      if (n.teamId && !map.has(n.teamId)) {
        map.set(n.teamId, n.teamName || n.teamId);
      }
    }
    return Array.from(map.entries()).map(([id, name]) => ({ id, name }));
  }, [data]);

  const visibleGalaxies = useMemo(() => {
    if (!data) return [] as DysonGalaxyItem[];
    return data.dyson.galaxies.filter((g) => {
      if (selectedTeam && g.teamId !== selectedTeam) return false;
      if (onlyActiveGalaxies && g.solarSails <= 0 && g.nodes <= 0 && g.maxPowerPoint === '0') {
        return false;
      }
      return true;
    });
  }, [data, selectedTeam, onlyActiveGalaxies]);

  const visibleNetworks = useMemo(() => {
    if (!data) return [] as WirelessComputationItem[];
    return data.computation.networks.filter((n) => !selectedTeam || n.teamId === selectedTeam);
  }, [data, selectedTeam]);

  // Hide cleanly when TwistSpaceTechnology / ext.tst is not installed on the server
  if (extAbsent) {
    return null;
  }

  const showTeamCol = allTeams.length > 1 && !selectedTeam;
  const dyson = data?.dyson;
  const comp = data?.computation;
  const hasOverflow = (dyson?.overflowGalaxyCount || 0) > 0;
  const netHeadroom = comp?.totalNetHeadroom || 0;

  return (
    <div class="card" style="margin-top:14px">
      {/* Header */}
      <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:12px">
        <div class="row" style="gap:8px;flex-wrap:wrap">
          <Icon name="globe" size={18} />
          <h3 style="margin:0;font-size:1.08rem">
            {isEn
              ? 'TST Dyson Sphere & Wireless Computation'
              : 'TST 戴森球与无线算力监控'}
          </h3>
          {data && (
            <span class={`badge ${data.bridgeStatus === 'ACTIVE' ? 'b-ok' : data.bridgeStatus === 'FALLBACK' ? 'b-info' : ''}`}>
              {data.bridgeStatus}
              {data.detectedVersion && data.detectedVersion !== 'not_loaded' ? ` · v${data.detectedVersion}` : ''}
            </span>
          )}
          {hasOverflow && (
            <span class="gd-pill pill-err" style="font-size:0.85rem">
              ⚠ {isEn
                ? `${dyson!.overflowGalaxyCount} Galaxy Overflow`
                : `${dyson!.overflowGalaxyCount} 星系太阳帆超容`}
            </span>
          )}
        </div>
        <div class="row" style="gap:8px;flex-wrap:wrap">
          {allTeams.length > 1 && (
            <select
              value={selectedTeam}
              onChange={(e) => setSelectedTeam((e.target as HTMLSelectElement).value)}
              style="font-size:0.88rem"
            >
              <option value="">{isEn ? `All Teams (${allTeams.length})` : `全部团队 (${allTeams.length})`}</option>
              {allTeams.map((t) => (
                <option key={t.id} value={t.id}>
                  {t.name}
                </option>
              ))}
            </select>
          )}
          <button class="btn btn-xs" disabled={loading} onClick={refresh}>
            {loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh' : '刷新')}
          </button>
        </div>
      </div>

      {err && (
        <div
          style="border:1px solid var(--red);background:rgba(239,100,97,0.1);color:var(--red);padding:8px 12px;border-radius:var(--radius-md);margin-bottom:12px;font-size:0.9rem"
        >
          {isEn ? 'TST telemetry error: ' : 'TST 数据拉取失败：'}
          {err}
        </div>
      )}

      {/* Section 1: TST Dyson Sphere 7 Galaxies */}
      <div style="margin-bottom:16px">
        <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:10px">
          <div class="row" style="gap:8px">
            <strong style="font-size:0.98rem">
              {isEn ? 'TST Dyson Sphere — 7 Galaxies' : 'TST 戴森球 7 星系监控'}
            </strong>
            <span class="badge b-info" style="font-size:0.85rem">
              {dyson?.activeGalaxyCount || 0} {isEn ? 'active' : '已建设'}
            </span>
          </div>
          <label class="row" style="gap:6px;font-size:0.88rem;cursor:pointer">
            <input
              type="checkbox"
              checked={onlyActiveGalaxies}
              onChange={(e) => setOnlyActiveGalaxies((e.target as HTMLInputElement).checked)}
            />
            <span class="muted">{isEn ? 'Active galaxies only' : '仅显示已建设星系'}</span>
          </label>
        </div>

        {/* Dyson 4 KPI Cards */}
        <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Total Solar Sails' : '太阳帆总数'}</div>
            <div class="gd-kpi-big c-cyan" style="font-size:1.38rem" title={dyson?.totalSolarSailsStr || '0'}>
              {formatBigIntCompact(dyson?.totalSolarSailsStr || '0')}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {isEn ? `Cap = 256 × nodes` : `上限 = 256 × 节点数`}
            </div>
          </div>

          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Total DSP Nodes' : '节点总数'}</div>
            <div class="gd-kpi-big" style="font-size:1.38rem" title={dyson?.totalNodesStr || '0'}>
              {formatBigIntCompact(dyson?.totalNodesStr || '0')}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {dyson?.teamCount || 0} {isEn ? 'teams' : '团队'} · {dyson?.activeGalaxyCount || 0}{' '}
              {isEn ? 'galaxies' : '星系'}
            </div>
          </div>

          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Available Power Points' : '可用功耗点'}</div>
            <div
              class="gd-kpi-big c-ok"
              style="font-size:1.38rem"
              title={dyson?.totalAvailablePowerPoint || '0'}
            >
              {dyson?.totalAvailablePowerPointFormatted || '0'}
            </div>
            <div class="muted mono-sm" style="font-size:0.85rem;margin-top:4px">
              {isEn ? 'Used' : '已用'} {dyson?.totalUsedPowerPointFormatted || '0'} /{' '}
              {dyson?.totalMaxPowerPointFormatted || '0'}
            </div>
          </div>

          <div
            class="gd-kpi-card"
            style={hasOverflow ? 'border-color:var(--red);background:rgba(239,100,97,0.11)' : ''}
          >
            <div class="gd-kpi-label">{isEn ? 'Overflow Alerts' : '超容告警数'}</div>
            <div class={`gd-kpi-big ${hasOverflow ? 'c-err' : 'c-ok'}`} style="font-size:1.38rem">
              {dyson?.overflowGalaxyCount || 0}
            </div>
            <div class={hasOverflow ? 'c-err mono-sm' : 'muted'} style="font-size:0.85rem;margin-top:4px">
              {hasOverflow
                ? isEn
                  ? `⚠ Voiding ${formatCompactNum(dyson!.totalSolarSailToDelete)} sails`
                  : `⚠ 将销毁 ${formatCompactNum(dyson!.totalSolarSailToDelete)} 帆`
                : isEn
                  ? 'All galaxies within capacity'
                  : '所有星系容量正常'}
            </div>
          </div>
        </div>

        {/* Overflow Alert Banner */}
        {hasOverflow && (
          <div
            style="border:1px solid var(--red);background:rgba(239,100,97,0.12);color:var(--red);padding:8px 12px;border-radius:var(--radius-md);margin-bottom:10px;font-size:0.9rem"
          >
            <strong>⚠ {isEn ? 'Solar Sail Overflow Detected: ' : '检测到戴森球太阳帆超容：'}</strong>
            {isEn
              ? `${dyson!.overflowGalaxyCount} galaxy(ies) exceed 256 × nodes capacity — ${formatCompactNum(dyson!.totalSolarSailToDelete)} solar sails are scheduled to decay/void!`
              : `共 ${dyson!.overflowGalaxyCount} 个星系超出 256 × 节点上限，预计将销毁 ${formatCompactNum(dyson!.totalSolarSailToDelete)} 枚太阳帆！请尽快补充戴森节点。`}
          </div>
        )}

        {/* 7-Galaxy Table */}
        {!data ? (
          <div class="muted" style="text-align:center;padding:18px;font-size:0.9rem">
            {isEn ? 'Loading TST Dyson Sphere telemetry…' : '正在加载 TST 戴森球数据…'}
          </div>
        ) : visibleGalaxies.length === 0 ? (
          <div class="muted" style="text-align:center;padding:18px;font-size:0.9rem">
            {data.dysonAvailable
              ? isEn
                ? 'No Dyson Sphere galaxies recorded yet (7 galaxies ready: Solar System / Ross 128 / Barnarda / Vega / Tau Ceti / Alpha Centauri B / Amun-Ra).'
                : '当前存档暂无戴森球建设记录（已就绪监控 7 星系：太阳系 / 罗斯128 / 巴纳德 / 织女星 / 天仓五 / 半人马座B / 阿蒙拉）。'
              : isEn
                ? 'TST DSP_DataStorageMaps bridge unavailable.'
                : '未检测到 TST 戴森球数据表 (DSP_DataStorageMaps)。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  {showTeamCol && <th>{isEn ? 'Team' : '团队'}</th>}
                  <th>{isEn ? 'Galaxy' : '星系'}</th>
                  <th>{isEn ? 'Solar Sails / Cap' : '太阳帆 / 容量上限'}</th>
                  <th>{isEn ? 'Nodes' : '节点数'}</th>
                  <th>{isEn ? 'Available / Max Power' : '可用 / 总功耗点'}</th>
                  <th>{isEn ? 'Status / Overflow' : '状态 / 超容告警'}</th>
                </tr>
              </thead>
              <tbody>
                {visibleGalaxies.map((g) => {
                  const isEmptyRow = !g.present && g.solarSails === 0 && g.nodes === 0 && g.maxPowerPoint === '0';
                  return (
                    <tr
                      key={`${g.teamId}:${g.galaxy}`}
                      style={
                        g.overflowing
                          ? 'background:rgba(239,100,97,0.14)'
                          : isEmptyRow
                            ? 'opacity:0.65'
                            : ''
                      }
                    >
                      {showTeamCol && (
                        <td>
                          <div style="font-weight:600;font-size:0.9rem">{g.teamName}</div>
                          {g.ownerName && g.ownerName !== g.teamName && (
                            <div class="muted" style="font-size:0.85rem">
                              {g.ownerName}
                            </div>
                          )}
                        </td>
                      )}
                      <td>
                        <div style="font-weight:600;font-size:0.92rem">{isEn ? g.galaxyEn : g.galaxyZh}</div>
                        <div class="muted mono-sm" style="font-size:0.85rem">
                          {isEn ? g.galaxyZh : g.galaxy}
                        </div>
                      </td>
                      <td class="mono-sm" style="font-size:0.88rem">
                        <span class={g.overflowing ? 'c-err' : 'c-cyan'} title={String(g.solarSails)}>
                          {formatCompactNum(g.solarSails)}
                        </span>
                        <span class="muted" title={g.maxSailCapacity}>
                          {' '}
                          / {formatBigIntCompact(g.maxSailCapacity)}
                        </span>
                      </td>
                      <td class="mono-sm" style="font-size:0.88rem" title={String(g.nodes)}>
                        {formatCompactNum(g.nodes)}
                      </td>
                      <td style="min-width:190px">
                        <div class="row" style="justify-content:space-between;gap:6px;font-size:0.86rem;margin-bottom:3px">
                          <span class="mono-sm c-ok" title={g.availablePowerPoint}>
                            {g.availablePowerPointFormatted}
                          </span>
                          <span class="muted mono-sm" title={g.maxPowerPoint}>
                            / {g.maxPowerPointFormatted}
                            {g.usingBigInteger && (
                              <span class="badge b-info" style="margin-left:5px;font-size:0.85rem">
                                BigInt
                              </span>
                            )}
                          </span>
                        </div>
                        <div class="ae-progress-track">
                          <div
                            class="ae-progress-fill"
                            style={`width:${Math.max(0, Math.min(100, g.powerUtilPct))}%;${
                              g.powerUtilPct >= 90 ? 'background:var(--amber)' : ''
                            }`}
                          />
                        </div>
                      </td>
                      <td>
                        {g.overflowing ? (
                          <span
                            class="gd-pill pill-err"
                            style="font-weight:700;font-size:0.86rem;white-space:nowrap"
                          >
                            ⚠{' '}
                            {isEn
                              ? `Voiding ${formatCompactNum(g.solarSailToDelete)} sails`
                              : `将销毁 ${formatCompactNum(g.solarSailToDelete)} 帆`}
                          </span>
                        ) : isEmptyRow ? (
                          <span class="badge" style="font-size:0.85rem">
                            {isEn ? 'Idle' : '未建设'}
                          </span>
                        ) : (
                          <span class="gd-pill pill-ok" style="font-size:0.85rem">
                            {isEn ? 'Normal' : '正常'}
                          </span>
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

      {/* Divider */}
      <div style="border-top:1px solid var(--border);margin:14px 0" />

      {/* Section 2: TST Wireless Computation Network */}
      <div>
        <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:10px">
          <div class="row" style="gap:8px">
            <Icon name="cpus" size={16} />
            <strong style="font-size:0.98rem">
              {isEn ? 'TST Wireless Computation Network' : 'TST 无线算力网络'}
            </strong>
            <span class="badge b-info" style="font-size:0.85rem">
              {comp?.enabledCount || 0} / {comp?.networkCount || 0} {isEn ? 'enabled' : '已启用'}
            </span>
          </div>
          <span class="muted" style="font-size:0.85rem">
            {isEn
              ? 'Pure in-memory WorldSavedData telemetry (zero chunk loading)'
              : '纯内存 WorldSavedData 遥测（零区块加载）'}
          </span>
        </div>

        {/* Computation 4 KPI Cards */}
        <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Realtime Upload' : '实时上传算力'}</div>
            <div class="gd-kpi-big c-cyan" style="font-size:1.35rem">
              {formatCompactNum(comp?.totalUpload || 0)}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {isEn ? 'Computation / t' : '算力 / t'}
            </div>
          </div>

          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Realtime Download' : '实时下载算力'}</div>
            <div class="gd-kpi-big c-warn" style="font-size:1.35rem">
              {formatCompactNum(comp?.totalDownload || 0)}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {isEn ? 'Consumed / t' : '消耗 / t'}
            </div>
          </div>

          <div
            class="gd-kpi-card"
            style={netHeadroom < 0 ? 'border-color:var(--red);background:rgba(239,100,97,0.1)' : ''}
          >
            <div class="gd-kpi-label">{isEn ? 'Net Headroom' : '算力净余量'}</div>
            <div class={`gd-kpi-big ${netHeadroom >= 0 ? 'c-ok' : 'c-err'}`} style="font-size:1.35rem">
              {formatCompactNum(netHeadroom, true)}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {netHeadroom >= 0
                ? isEn
                  ? 'Surplus available'
                  : '算力盈余'
                : isEn
                  ? 'Computation deficit!'
                  : '算力不足！'}
            </div>
          </div>

          <div class="gd-kpi-card">
            <div class="gd-kpi-label">{isEn ? 'Astral Array Status' : '星辰阵列状态'}</div>
            <div class="gd-kpi-big" style="font-size:1.35rem;color:var(--indigo)">
              {comp?.astralArrayActiveCount || 0} / {comp?.networkCount || 0}
            </div>
            <div class="muted" style="font-size:0.85rem;margin-top:4px">
              {(comp?.astralArrayActiveCount || 0) > 0
                ? isEn
                  ? 'Astral Array active'
                  : '星辰阵列已激活'
                : isEn
                  ? 'Standby'
                  : '待机中'}
            </div>
          </div>
        </div>

        {/* Per-Team Computation Table */}
        {!data ? (
          <div class="muted" style="text-align:center;padding:16px;font-size:0.9rem">
            {isEn ? 'Loading Wireless Computation networks…' : '正在加载无线算力网络…'}
          </div>
        ) : visibleNetworks.length === 0 ? (
          <div class="muted" style="text-align:center;padding:16px;font-size:0.9rem">
            {data.computationAvailable
              ? isEn
                ? 'No Wireless Computation networks detected yet.'
                : '当前存档暂无无线算力网络数据。'
              : isEn
                ? 'TST WirelessDataPacket bridge unavailable.'
                : '未检测到 TST 无线算力数据表 (WirelessDataPacket)。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Team' : '团队'}</th>
                  <th>{isEn ? 'Wireless' : '无线状态'}</th>
                  <th>{isEn ? 'Upload' : '上传算力'}</th>
                  <th>{isEn ? 'Download' : '下载算力'}</th>
                  <th>{isEn ? 'Net Headroom' : '净余量'}</th>
                  <th>{isEn ? 'Astral Array' : '星辰阵列'}</th>
                  <th>{isEn ? 'Controller' : '控制器定位'}</th>
                </tr>
              </thead>
              <tbody>
                {visibleNetworks.map((net) => {
                  const deficit = net.netHeadroom < 0;
                  return (
                    <tr
                      key={net.teamId}
                      style={deficit ? 'background:rgba(239,100,97,0.1)' : ''}
                    >
                      <td style="font-weight:600;font-size:0.9rem">{net.teamName}</td>
                      <td>
                        {net.wirelessEnabled ? (
                          <span class="gd-pill pill-ok" style="font-size:0.85rem">
                            {isEn ? 'Enabled' : '已启用'}
                          </span>
                        ) : (
                          <span class="badge" style="font-size:0.85rem">
                            {isEn ? 'Disabled' : '已关闭'}
                          </span>
                        )}
                      </td>
                      <td class="mono-sm c-cyan" style="font-size:0.88rem" title={String(net.upload)}>
                        {formatCompactNum(net.upload)}
                      </td>
                      <td class="mono-sm c-warn" style="font-size:0.88rem" title={String(net.download)}>
                        {formatCompactNum(net.download)}
                      </td>
                      <td
                        class={`mono-sm ${deficit ? 'c-err' : 'c-ok'}`}
                        style="font-weight:600;font-size:0.88rem"
                        title={String(net.netHeadroom)}
                      >
                        {formatCompactNum(net.netHeadroom, true)}
                      </td>
                      <td>
                        {net.astralArrayActive ? (
                          <span class="badge b-info" style="font-size:0.85rem">
                            ✦ {isEn ? 'Active' : '已激活'}
                            {net.latestActivatedAstralArray > 1 ? ` ×${net.latestActivatedAstralArray}` : ''}
                          </span>
                        ) : (
                          <span class="badge" style="font-size:0.85rem">
                            {isEn ? 'Standby' : '未激活'}
                          </span>
                        )}
                      </td>
                      <td>
                        {net.hasPosition ? (
                          <div class="row" style="gap:8px;flex-wrap:wrap">
                            <span class="mono-sm muted" style="font-size:0.85rem">
                              ({net.x}, {net.y}, {net.z})
                            </span>
                            {onFocusInRts && (
                              <button
                                class="btn btn-xs"
                                onClick={() =>
                                  onFocusInRts({
                                    dim: net.dim,
                                    x: net.x,
                                    y: net.y,
                                    z: net.z,
                                    label: isEn
                                      ? `TST Wireless Comp (${net.teamName})`
                                      : `TST 无线算力控制器 (${net.teamName})`
                                  })
                                }
                              >
                                🎯 {isEn ? '3D Focus' : '3D 定位'}
                              </button>
                            )}
                          </div>
                        ) : (
                          <span class="muted" style="font-size:0.85rem">
                            —
                          </span>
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
    </div>
  );
}

export default TstDysonAndCompCard;
