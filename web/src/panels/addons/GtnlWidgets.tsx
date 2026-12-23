import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { UiLang } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

export interface GtnlPowerCardProps {
  lang?: UiLang;
}

export interface GtnlWirelessMeCardProps {
  lang?: UiLang;
  browsingMode?: boolean;
  isGuest?: boolean;
}

interface SteamTeamItem {
  teamId: string;
  teamName: string;
  steam: string;
  ratePerSec: number;
  ratePerSecStr: string;
}

interface SteamPoint {
  ts: number;
  steam: string;
  ratePerSec: number;
}

interface EnergyRow {
  name: string;
  mode: string;
  eut: number;
  eutStr: string;
  stored: string;
  capacity: string;
  active: boolean;
  status: string;
}

interface StellarBranch {
  branch: string;
  unlockedCount: number;
  totalCount: number;
  totalLevels: number;
}

interface StellarUpgrade {
  id: string;
  name: string;
  level: number;
  maxLevel: number;
  branch: string;
  unlocked: boolean;
}

interface GtnlOverviewData {
  available: boolean;
  version: string;
  subsystems: {
    steam: boolean;
    wirelessMe: boolean;
    energyMonitor: boolean;
    stellar: boolean;
  };
  steam: {
    available: boolean;
    teamId: string;
    teamName: string;
    balance: string;
    totalSteam: string;
    ratePerSec: number;
    ratePerSecStr: string;
    totalRatePerSec: number;
    teamCount: number;
    teams: SteamTeamItem[];
    history: SteamPoint[];
  };
  energyMonitor: {
    available: boolean;
    owner: string;
    wiredStored: string;
    wiredCapacity: string;
    wirelessStored: string;
    totalWirelessEut: number;
    totalWirelessEutStr: string;
    totalWiredEut: number;
    rowCount: number;
    rows: EnergyRow[];
  };
  stellar: {
    available: boolean;
    teamId: string;
    teamName: string;
    spendablePoints: number;
    lifetimePoints: number;
    tier: number;
    unlockedCount: number;
    totalUpgrades: number;
    branches: StellarBranch[];
    upgrades: StellarUpgrade[];
  };
}

interface WirelessMeFreqRow {
  freq: string;
  groupName: string;
  clusterTitle: string;
  entrances: number;
  nodes: number;
  devices: number;
  online: number;
  missing: number;
  stable: boolean;
  paused: boolean;
}

interface WirelessMeData {
  available: boolean;
  entranceLimit: number;
  totalEntrances: number;
  totalFrequencies: number;
  totalOnline: number;
  totalMissing: number;
  pausedCount: number;
  frequencies: WirelessMeFreqRow[];
}

const SUFFIXES = ['', 'K', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y'];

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

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function formatBigUnit(raw: string | number | undefined, unit: string, signed = false): string {
  if (raw === null || raw === undefined) return `0 ${unit}`;
  let s = String(raw).trim();
  if (!s) return `0 ${unit}`;
  let neg = false;
  if (s.startsWith('-')) {
    neg = true;
    s = s.slice(1);
  } else if (s.startsWith('+')) {
    s = s.slice(1);
  }
  if (s.includes('.') || s.includes('e') || s.includes('E')) {
    const n = Number(s);
    if (!Number.isFinite(n)) return `${neg ? '-' : ''}${s} ${unit}`;
    return formatRate(neg ? -n : n, unit, signed);
  }
  s = s.replace(/^0+/, '') || '0';
  const sign = neg ? '-' : signed && s !== '0' ? '+' : '';
  if (s.length <= 3) {
    return `${sign}${s} ${unit}`;
  }
  const group = Math.floor((s.length - 1) / 3);
  if (group < SUFFIXES.length) {
    const intLen = s.length - group * 3;
    const intPart = s.slice(0, intLen);
    const fracPart = s.slice(intLen, intLen + 2).replace(/0+$/, '');
    return `${sign}${intPart}${fracPart ? `.${fracPart}` : ''} ${SUFFIXES[group]}${unit}`;
  }
  const exp = s.length - 1;
  return `${sign}${s[0]}.${s.slice(1, 3)}e${exp} ${unit}`;
}

function formatRate(val: number, unit: string, signed = false): string {
  if (!Number.isFinite(val) || val === 0) return `0 ${unit}`;
  const sign = val < 0 ? '-' : signed ? '+' : '';
  const abs = Math.abs(val);
  if (abs < 1000) {
    const txt = abs >= 100 || Number.isInteger(abs) ? Math.round(abs).toString() : abs.toFixed(1);
    return `${sign}${txt} ${unit}`;
  }
  const group = Math.min(SUFFIXES.length - 1, Math.floor(Math.log10(abs) / 3));
  const scaled = abs / Math.pow(1000, group);
  const txt = scaled >= 100 ? scaled.toFixed(0) : scaled >= 10 ? scaled.toFixed(1) : scaled.toFixed(2);
  return `${sign}${txt} ${SUFFIXES[group]}${unit}`;
}

function parseOverview(payload: unknown): GtnlOverviewData {
  const p = asRec(payload);
  const subs = asRec(p.subsystems);
  const st = asRec(p.steam);
  const em = asRec(p.energyMonitor);
  const sl = asRec(p.stellar);

  const teams: SteamTeamItem[] = asArr(st.teams).map((it) => {
    const r = asRec(it);
    return {
      teamId: asStr(r.teamId),
      teamName: asStr(r.teamName, asStr(r.teamId)),
      steam: asStr(r.steam, '0'),
      ratePerSec: asNum(r.ratePerSec, 0),
      ratePerSecStr: asStr(r.ratePerSecStr, '0')
    };
  });

  const history: SteamPoint[] = asArr(st.history).map((it) => {
    const r = asRec(it);
    return {
      ts: asNum(r.ts, 0),
      steam: asStr(r.steam, '0'),
      ratePerSec: asNum(r.ratePerSec, 0)
    };
  });

  const rows: EnergyRow[] = asArr(em.rows).map((it) => {
    const r = asRec(it);
    return {
      name: asStr(r.name, 'GTNL Machine'),
      mode: asStr(r.mode, 'wireless'),
      eut: asNum(r.eut, 0),
      eutStr: asStr(r.eutStr, String(asNum(r.eut, 0))),
      stored: asStr(r.stored, '0'),
      capacity: asStr(r.capacity, '0'),
      active: asBool(r.active, false),
      status: asStr(r.status, 'idle')
    };
  });

  const upgrades: StellarUpgrade[] = asArr(sl.upgrades).map((it) => {
    const r = asRec(it);
    const level = asNum(r.level, 0);
    return {
      id: asStr(r.id),
      name: asStr(r.name, asStr(r.id)),
      level,
      maxLevel: asNum(r.maxLevel, 0),
      branch: asStr(r.branch, 'general'),
      unlocked: asBool(r.unlocked, level > 0)
    };
  });

  const branches: StellarBranch[] = asArr(sl.branches).map((it) => {
    const r = asRec(it);
    return {
      branch: asStr(r.branch, 'general'),
      unlockedCount: asNum(r.unlockedCount, 0),
      totalCount: asNum(r.totalCount, 0),
      totalLevels: asNum(r.totalLevels, 0)
    };
  });

  return {
    available: asBool(p.available, false),
    version: asStr(p.version, ''),
    subsystems: {
      steam: asBool(subs.steam, asBool(st.available, false)),
      wirelessMe: asBool(subs.wirelessMe, false),
      energyMonitor: asBool(subs.energyMonitor, asBool(em.available, false)),
      stellar: asBool(subs.stellar, asBool(sl.available, false))
    },
    steam: {
      available: asBool(st.available, false),
      teamId: asStr(st.teamId),
      teamName: asStr(st.teamName),
      balance: asStr(st.balance, asStr(st.totalSteam, '0')),
      totalSteam: asStr(st.totalSteam, '0'),
      ratePerSec: asNum(st.ratePerSec, 0),
      ratePerSecStr: asStr(st.ratePerSecStr, '0'),
      totalRatePerSec: asNum(st.totalRatePerSec, 0),
      teamCount: asNum(st.teamCount, teams.length),
      teams,
      history
    },
    energyMonitor: {
      available: asBool(em.available, false),
      owner: asStr(em.owner),
      wiredStored: asStr(em.wiredStored, '0'),
      wiredCapacity: asStr(em.wiredCapacity, '0'),
      wirelessStored: asStr(em.wirelessStored, '0'),
      totalWirelessEut: asNum(em.totalWirelessEut, 0),
      totalWirelessEutStr: asStr(em.totalWirelessEutStr, String(asNum(em.totalWirelessEut, 0))),
      totalWiredEut: asNum(em.totalWiredEut, 0),
      rowCount: asNum(em.rowCount, rows.length),
      rows
    },
    stellar: {
      available: asBool(sl.available, false),
      teamId: asStr(sl.teamId),
      teamName: asStr(sl.teamName),
      spendablePoints: asNum(sl.spendablePoints, 0),
      lifetimePoints: asNum(sl.lifetimePoints, 0),
      tier: asNum(sl.tier, 0),
      unlockedCount: asNum(sl.unlockedCount, 0),
      totalUpgrades: asNum(sl.totalUpgrades, upgrades.length),
      branches,
      upgrades
    }
  };
}

function parseWirelessMe(payload: unknown): WirelessMeData {
  const p = asRec(payload);
  const frequencies: WirelessMeFreqRow[] = asArr(p.frequencies).map((it) => {
    const r = asRec(it);
    return {
      freq: asStr(r.freq),
      groupName: asStr(r.groupName),
      clusterTitle: asStr(r.clusterTitle, asStr(r.freq)),
      entrances: asNum(r.entrances, 0),
      nodes: asNum(r.nodes, 0),
      devices: asNum(r.devices, 0),
      online: asNum(r.online, 0),
      missing: asNum(r.missing, 0),
      stable: asBool(r.stable, true),
      paused: asBool(r.paused, false)
    };
  });

  return {
    available: asBool(p.available, false),
    entranceLimit: Math.max(1, asNum(p.entranceLimit, 4096)),
    totalEntrances: asNum(p.totalEntrances, 0),
    totalFrequencies: asNum(p.totalFrequencies, frequencies.length),
    totalOnline: asNum(p.totalOnline, 0),
    totalMissing: asNum(p.totalMissing, 0),
    pausedCount: asNum(p.pausedCount, 0),
    frequencies
  };
}

/**
 * Compact GTNH-styled PowerPanel widget for GTNL:
 * Global Wireless Steam balance + live L/s net rate + mini trend sparkline +
 * GTNL wireless multiblock EU/t summary + collapsible Stellar Iris upgrade tree.
 */
export function GtnlPowerCard({ lang }: GtnlPowerCardProps) {
  const isEn = lang === 'en';
  const [data, setData] = useState<GtnlOverviewData | null>(null);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [showEnergyRows, setShowEnergyRows] = useState(false);
  const [showStellarTree, setShowStellarTree] = useState(false);
  const [branchFilter, setBranchFilter] = useState<string>('all');

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.gtnl.overview', { payload: {} }, 6000);
      setData(parseOverview(res.payload));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
    const timer = window.setInterval(refresh, 5000);
    return () => window.clearInterval(timer);
  }, []);

  const sparkline = useMemo(() => {
    const pts = data?.steam.history || [];
    if (pts.length < 2) return null;
    const w = 360;
    const h = 68;
    const padX = 6;
    const padY = 8;
    const values = pts.map((p) => p.ratePerSec);
    let minV = Math.min(0, ...values);
    let maxV = Math.max(0, ...values);
    if (maxV - minV < 1e-6) {
      maxV = minV + 1;
    }
    const span = maxV - minV;
    const plotW = w - padX * 2;
    const plotH = h - padY * 2;
    const xAt = (i: number) => padX + (i / (pts.length - 1)) * plotW;
    const yAt = (v: number) => padY + plotH - ((v - minV) / span) * plotH;

    const linePts = values.map((v, i) => `${xAt(i).toFixed(1)},${yAt(v).toFixed(1)}`).join(' ');
    const baseY = yAt(0);
    const areaPts = `${xAt(0).toFixed(1)},${baseY.toFixed(1)} ${linePts} ${xAt(pts.length - 1).toFixed(1)},${baseY.toFixed(1)}`;
    const latest = values[values.length - 1] || 0;
    const stroke = latest < 0 ? 'var(--red)' : latest > 0 ? 'var(--green)' : 'var(--cyan)';
    return { w, h, linePts, areaPts, baseY, minV, maxV, stroke, count: pts.length };
  }, [data]);

  const stellarBranches = useMemo(() => {
    if (!data) return [];
    if (data.stellar.branches.length > 0) return data.stellar.branches;
    const map = new Map<string, StellarBranch>();
    for (const u of data.stellar.upgrades) {
      const br = u.branch || 'general';
      let cur = map.get(br);
      if (!cur) {
        cur = { branch: br, unlockedCount: 0, totalCount: 0, totalLevels: 0 };
        map.set(br, cur);
      }
      cur.totalCount += 1;
      if (u.unlocked || u.level > 0) {
        cur.unlockedCount += 1;
        cur.totalLevels += u.level;
      }
    }
    return Array.from(map.values());
  }, [data]);

  const filteredUpgrades = useMemo(() => {
    const all = data?.stellar.upgrades || [];
    if (branchFilter === 'all') return all;
    return all.filter((u) => u.branch === branchFilter);
  }, [data, branchFilter]);

  if (err && !data) {
    return null;
  }
  if (data && !data.available) {
    return null;
  }

  const steamRate = data?.steam.ratePerSec || 0;
  const steamRateColor = steamRate > 0 ? 'var(--green)' : steamRate < 0 ? 'var(--red)' : 'var(--muted)';
  const wirelessEut = data?.energyMonitor.totalWirelessEut || 0;
  const wirelessEutColor = wirelessEut > 0 ? 'var(--cyan)' : wirelessEut < 0 ? 'var(--amber)' : 'var(--muted)';

  return (
    <div class="card" style="margin-top:12px">
      <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:10px">
        <div class="row" style="gap:8px;flex-wrap:wrap">
          <Icon name="activity" size={16} />
          <h3 style="margin:0;font-size:1.02rem">
            {isEn ? 'GTNL Wireless Steam, Energy & Stellar Iris' : 'GTNL 全局无线蒸汽 · 无线多方块 · 星辉虹膜'}
          </h3>
          {data?.version && data.version !== 'not_loaded' && (
            <span class="badge b-info">GTNL {data.version}</span>
          )}
        </div>
        <button class="btn btn-xs" onClick={refresh} disabled={loading}>
          <Icon name="refresh" size={13} />
          <span>{loading ? (isEn ? 'Syncing…' : '同步中…') : isEn ? 'Refresh' : '刷新'}</span>
        </button>
      </div>

      {err && (
        <div class="badge b-warn" style="margin-bottom:8px;font-size:0.85rem">
          {err}
        </div>
      )}

      {/* 4 Compact KPI Tiles */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:10px">
        <div class="gd-kpi-mini">
          <div class="gd-kpi-label">{isEn ? 'Global Wireless Steam' : '全局无线蒸汽余额'}</div>
          <div class="gd-kpi-val" style="color:var(--cyan);font-size:1.2rem">
            {formatBigUnit(data?.steam.balance || '0', 'L')}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:2px">
            {data?.steam.teamName
              ? `${isEn ? 'Team' : '团队'}: ${data.steam.teamName}`
              : isEn
                ? `${data?.steam.teamCount || 0} team(s)`
                : `${data?.steam.teamCount || 0} 个蒸汽团队`}
          </div>
        </div>

        <div class="gd-kpi-mini">
          <div class="gd-kpi-label">{isEn ? 'Steam Net Rate' : '无线蒸汽净速率'}</div>
          <div class="gd-kpi-val" style={`color:${steamRateColor};font-size:1.2rem`}>
            {formatRate(steamRate, 'L/s', true)}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:2px">
            {isEn ? '60-sample rolling window' : '60 点滚动窗口实时采样'}
          </div>
        </div>

        <div class="gd-kpi-mini">
          <div class="gd-kpi-label">{isEn ? 'GTNL Wireless EU/t' : 'GTNL 无线多方块 EU/t'}</div>
          <div class="gd-kpi-val" style={`color:${wirelessEutColor};font-size:1.2rem`}>
            {formatBigUnit(data?.energyMonitor.totalWirelessEutStr || '0', 'EU/t', true)}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:2px">
            {isEn
              ? `Wireless: ${formatBigUnit(data?.energyMonitor.wirelessStored || '0', 'EU')} · ${data?.energyMonitor.rowCount || 0} rows`
              : `无线储量 ${formatBigUnit(data?.energyMonitor.wirelessStored || '0', 'EU')} · ${data?.energyMonitor.rowCount || 0} 项`}
          </div>
        </div>

        <div class="gd-kpi-mini">
          <div class="gd-kpi-label">{isEn ? 'Stellar Iris Tree' : '星辉虹膜升级树'}</div>
          <div class="gd-kpi-val" style="color:var(--indigo);font-size:1.2rem">
            T{data?.stellar.tier || 0} · {data?.stellar.unlockedCount || 0}/{data?.stellar.totalUpgrades || 0}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:2px">
            {isEn
              ? `Pts: ${data?.stellar.spendablePoints || 0} / ${data?.stellar.lifetimePoints || 0}`
              : `可用点数 ${data?.stellar.spendablePoints || 0} / 累计 ${data?.stellar.lifetimePoints || 0}`}
          </div>
        </div>
      </div>

      {/* Mini Sparkline Trend */}
      <div style="background:var(--slot-bg);border:1px solid var(--border);border-radius:4px;padding:8px 10px;margin-bottom:10px">
        <div class="row" style="justify-content:space-between;margin-bottom:4px;font-size:0.85rem">
          <span class="muted">
            {isEn ? 'Wireless Steam L/s Trend (last 60 samples)' : '无线蒸汽净速率趋势（最近 60 次采样）'}
          </span>
          {sparkline && (
            <span class="mono-sm muted" style="font-size:0.85rem">
              {isEn ? 'Range' : '区间'}: {formatRate(sparkline.minV, 'L/s', true)} ~ {formatRate(sparkline.maxV, 'L/s', true)}
            </span>
          )}
        </div>
        {!sparkline ? (
          <div class="muted" style="text-align:center;padding:12px 0;font-size:0.86rem">
            {isEn ? 'Warming up steam rate history (need ≥ 2 samples)…' : '正在采集无线蒸汽趋势样本（需 ≥ 2 次采样）…'}
          </div>
        ) : (
          <svg
            viewBox={`0 0 ${sparkline.w} ${sparkline.h}`}
            style="width:100%;height:68px;display:block"
            preserveAspectRatio="none"
          >
            <line
              x1="4"
              y1={sparkline.baseY}
              x2={sparkline.w - 4}
              y2={sparkline.baseY}
              stroke="var(--border)"
              stroke-dasharray="3 3"
              stroke-width="1"
            />
            <polygon points={sparkline.areaPts} fill={sparkline.stroke} fill-opacity="0.16" />
            <polyline
              fill="none"
              stroke={sparkline.stroke}
              stroke-width="2"
              stroke-linejoin="round"
              points={sparkline.linePts}
            />
          </svg>
        )}
      </div>

      {/* Action Bar for Collapsible Sections */}
      <div class="row" style="gap:8px;flex-wrap:wrap">
        <button class="btn btn-xs" onClick={() => setShowStellarTree((v) => !v)}>
          <span>
            {showStellarTree
              ? isEn ? '▾ Hide Stellar Iris Upgrade Tree' : '▾ 收起星辉虹膜升级树'
              : isEn ? '▸ Expand Stellar Iris Upgrade Tree' : '▸ 展开星辉虹膜升级树'}
          </span>
          <span class="badge b-info" style="margin-left:4px">
            T{data?.stellar.tier || 0} · {data?.stellar.unlockedCount || 0}/{data?.stellar.totalUpgrades || 0}
          </span>
        </button>

        {data && data.energyMonitor.rows.length > 0 && (
          <button class="btn btn-xs" onClick={() => setShowEnergyRows((v) => !v)}>
            <span>
              {showEnergyRows
                ? isEn ? '▾ Hide GTNL Energy Rows' : '▾ 收起 GTNL 无线多方块明细'
                : isEn ? '▸ GTNL Energy Monitor Rows' : '▸ 查看 GTNL 无线多方块明细'}
            </span>
            <span class="badge" style="margin-left:4px">{data.energyMonitor.rows.length}</span>
          </button>
        )}
      </div>

      {/* Collapsible GTNL Energy Monitor Rows */}
      {showEnergyRows && data && data.energyMonitor.rows.length > 0 && (
        <div class="gd-table-wrap" style="margin-top:10px">
          <table>
            <thead>
              <tr>
                <th>{isEn ? 'Multiblock / Entry' : '多方块 / 监控项'}</th>
                <th>{isEn ? 'Mode' : '模式'}</th>
                <th>{isEn ? 'Net EU/t' : '实时 EU/t'}</th>
                <th>{isEn ? 'Status' : '状态'}</th>
              </tr>
            </thead>
            <tbody>
              {data.energyMonitor.rows.slice(0, 30).map((r, idx) => (
                <tr key={`${r.name}-${idx}`}>
                  <td style="font-weight:600;font-size:0.9rem">{r.name}</td>
                  <td>
                    <span class={`badge ${r.mode === 'wireless' ? 'b-info' : ''}`}>
                      {r.mode === 'wireless' ? (isEn ? 'Wireless' : '无线') : isEn ? 'Wired' : '有线'}
                    </span>
                  </td>
                  <td class="mono-sm" style={`color:${r.eut >= 0 ? 'var(--green)' : 'var(--amber)'};font-size:0.88rem`}>
                    {formatBigUnit(r.eutStr, 'EU/t', true)}
                  </td>
                  <td>
                    <span class={`badge ${r.active ? 'b-ok' : ''}`}>
                      {r.active ? (isEn ? 'Active' : '运行中') : isEn ? 'Idle' : '待机'}
                    </span>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      {/* Collapsible Stellar Iris 5-Branch Upgrade Tree */}
      {showStellarTree && data && (
        <div style="margin-top:10px;padding-top:10px;border-top:1px solid var(--border)">
          <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:8px">
            <div class="row" style="gap:8px;flex-wrap:wrap;font-size:0.9rem">
              <span style="font-weight:700">{isEn ? 'Stellar Iris Team Upgrades' : '星辉虹膜团队升级树'}</span>
              <span class="badge b-info">{isEn ? `Tier ${data.stellar.tier}` : `阶层 T${data.stellar.tier}`}</span>
              <span class="badge b-ok">
                {isEn ? 'Spendable' : '可用点数'}: {data.stellar.spendablePoints}
              </span>
              <span class="badge">
                {isEn ? 'Lifetime' : '累计点数'}: {data.stellar.lifetimePoints}
              </span>
              <span class="badge">
                {isEn ? 'Unlocked' : '已解锁'}: {data.stellar.unlockedCount} / {data.stellar.totalUpgrades}
              </span>
            </div>
          </div>

          {stellarBranches.length > 0 && (
            <div class="row" style="gap:6px;flex-wrap:wrap;margin-bottom:8px">
              <button
                class={`btn btn-xs ${branchFilter === 'all' ? 'btn-primary' : ''}`}
                onClick={() => setBranchFilter('all')}
              >
                {isEn ? 'All Branches' : '全部分支'} ({data.stellar.upgrades.length})
              </button>
              {stellarBranches.map((br) => (
                <button
                  key={br.branch}
                  class={`btn btn-xs ${branchFilter === br.branch ? 'btn-primary' : ''}`}
                  onClick={() => setBranchFilter(br.branch)}
                >
                  {br.branch} ({br.unlockedCount}/{br.totalCount})
                </button>
              ))}
            </div>
          )}

          {filteredUpgrades.length === 0 ? (
            <div class="muted" style="text-align:center;padding:14px 0;font-size:0.88rem">
              {isEn ? 'No Stellar Iris upgrades unlocked yet.' : '当前团队尚无星辉虹膜升级节点记录'}
            </div>
          ) : (
            <div class="gd-table-wrap" style="max-height:260px;overflow-y:auto">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Upgrade' : '升级项'}</th>
                    <th>{isEn ? 'Branch' : '分支'}</th>
                    <th>{isEn ? 'Level' : '等级'}</th>
                    <th>{isEn ? 'State' : '状态'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredUpgrades.map((u) => (
                    <tr key={`${u.branch}-${u.id}`}>
                      <td>
                        <div style="font-weight:600;font-size:0.9rem">{u.name}</div>
                        {u.name !== u.id && (
                          <div class="mono-sm muted" style="font-size:0.85rem">{u.id}</div>
                        )}
                      </td>
                      <td>
                        <span class="badge">{u.branch}</span>
                      </td>
                      <td class="mono-sm" style="font-size:0.88rem">
                        Lv.{u.level}{u.maxLevel > 0 ? ` / ${u.maxLevel}` : ''}
                      </td>
                      <td>
                        <span class={`badge ${u.unlocked || u.level > 0 ? 'b-ok' : ''}`}>
                          {u.unlocked || u.level > 0 ? (isEn ? 'Unlocked' : '已解锁') : isEn ? 'Locked' : '未解锁'}
                        </span>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

/**
 * Clean AeTopologyPanel widget for GTNL Wireless ME frequencies & cluster health:
 * Shows N / 4096 entrance capacity bar, Online/Missing/Stable/Paused badges,
 * and non-guest remote pause/resume toggle.
 */
export function GtnlWirelessMeCard({ lang, browsingMode, isGuest }: GtnlWirelessMeCardProps) {
  const isEn = lang === 'en';
  const readOnly = Boolean(isGuest) || Boolean(browsingMode);

  const [data, setData] = useState<WirelessMeData | null>(null);
  const [loading, setLoading] = useState(false);
  const [busyFreq, setBusyFreq] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const [statusFilter, setStatusFilter] = useState<'all' | 'missing' | 'paused'>('all');
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.gtnl.wireless_me', { payload: {} }, 6000);
      setData(parseWirelessMe(res.payload));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
    const timer = window.setInterval(refresh, 5000);
    return () => window.clearInterval(timer);
  }, []);

  async function togglePause(row: WirelessMeFreqRow) {
    if (readOnly) return;
    const nextPaused = !row.paused;
    setBusyFreq(row.freq);
    setNotice('');
    setErr('');
    try {
      const res = await socket.request(
        'ext.gtnl.wireless_me.pause',
        { payload: { frequency: row.freq, paused: nextPaused } },
        6000
      );
      const p = asRec(res.payload);
      if (p.ok === false) {
        setErr(asStr(p.message, isEn ? 'Failed to toggle cluster pause state' : '切换集群暂停状态失败'));
      } else {
        setNotice(
          asStr(
            p.message,
            nextPaused
              ? isEn ? `Cluster ${row.freq} paused` : `集群 ${row.freq} 已暂停`
              : isEn ? `Cluster ${row.freq} resumed` : `集群 ${row.freq} 已恢复`
          )
        );
        await refresh();
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyFreq(null);
    }
  }

  const filteredRows = useMemo(() => {
    const rows = data?.frequencies || [];
    const q = query.trim().toLowerCase();
    return rows.filter((r) => {
      if (statusFilter === 'missing' && r.missing <= 0) return false;
      if (statusFilter === 'paused' && !r.paused) return false;
      if (!q) return true;
      return (
        r.freq.toLowerCase().includes(q) ||
        r.groupName.toLowerCase().includes(q) ||
        r.clusterTitle.toLowerCase().includes(q)
      );
    });
  }, [data, query, statusFilter]);

  if (err && !data) {
    return null;
  }
  if (data && !data.available) {
    return null;
  }

  const entranceLimit = data?.entranceLimit || 4096;
  const totalEntrances = data?.totalEntrances || 0;
  const usagePct = Math.max(0, Math.min(100, (totalEntrances / entranceLimit) * 100));
  const barColor = usagePct >= 95 ? 'var(--red)' : usagePct >= 80 ? 'var(--amber)' : 'var(--cyan)';

  return (
    <div class="card" style="margin-top:12px">
      <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:10px">
        <div class="row" style="gap:8px;flex-wrap:wrap">
          <Icon name="topology" size={16} />
          <h3 style="margin:0;font-size:1.02rem">
            {isEn ? 'GTNL Wireless ME Frequencies & Cluster Health' : 'GTNL 无线 ME 频率与集群健康'}
          </h3>
          <span class="badge b-info">
            {isEn ? `${data?.totalFrequencies || 0} freqs` : `${data?.totalFrequencies || 0} 个频率`}
          </span>
          <span class="badge b-ok">
            {isEn ? `Online ${data?.totalOnline || 0}` : `在线 ${data?.totalOnline || 0}`}
          </span>
          {(data?.totalMissing || 0) > 0 && (
            <span class="badge b-err">
              {isEn ? `Missing ${data?.totalMissing}` : `缺失 ${data?.totalMissing}`}
            </span>
          )}
          {(data?.pausedCount || 0) > 0 && (
            <span class="badge b-warn">
              {isEn ? `Paused ${data?.pausedCount}` : `已暂停 ${data?.pausedCount}`}
            </span>
          )}
        </div>
        <button class="btn btn-xs" onClick={refresh} disabled={loading}>
          <Icon name="refresh" size={13} />
          <span>{loading ? (isEn ? 'Syncing…' : '同步中…') : isEn ? 'Refresh' : '刷新'}</span>
        </button>
      </div>

      {/* Global Entrance Limit Bar (N / 4096) */}
      <div style="margin-bottom:10px">
        <div class="row" style="justify-content:space-between;margin-bottom:4px;font-size:0.88rem">
          <span class="muted">{isEn ? 'Global Wireless ME Entrances' : '全局无线 ME 接入容量'}</span>
          <span class="mono-sm" style="font-size:0.88rem">
            {totalEntrances} / {entranceLimit} ({usagePct.toFixed(1)}%)
          </span>
        </div>
        <div class="ae-progress-track">
          <div class="ae-progress-fill" style={`width:${usagePct}%;background:${barColor}`} />
        </div>
      </div>

      {/* Search & Filter Row */}
      <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px;margin-bottom:10px">
        <div class="row" style="gap:6px;flex-wrap:wrap">
          <button
            class={`btn btn-xs ${statusFilter === 'all' ? 'btn-primary' : ''}`}
            onClick={() => setStatusFilter('all')}
          >
            {isEn ? 'All' : '全部'} ({data?.frequencies.length || 0})
          </button>
          <button
            class={`btn btn-xs ${statusFilter === 'missing' ? 'btn-primary' : ''}`}
            onClick={() => setStatusFilter('missing')}
          >
            {isEn ? 'Missing' : '缺失异常'} ({(data?.frequencies || []).filter((r) => r.missing > 0).length})
          </button>
          <button
            class={`btn btn-xs ${statusFilter === 'paused' ? 'btn-primary' : ''}`}
            onClick={() => setStatusFilter('paused')}
          >
            {isEn ? 'Paused' : '已暂停'} ({data?.pausedCount || 0})
          </button>
        </div>

        <input
          type="search"
          value={query}
          onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
          placeholder={isEn ? 'Search freq / group / title…' : '搜索频率 / 分组 / 集群名…'}
          style="min-width:210px;font-size:0.88rem"
        />
      </div>

      {notice && (
        <div class="badge b-ok" style="margin-bottom:8px;font-size:0.86rem">
          {notice}
        </div>
      )}
      {err && (
        <div class="badge b-err" style="margin-bottom:8px;font-size:0.86rem">
          {err}
        </div>
      )}

      {filteredRows.length === 0 ? (
        <div class="muted" style="text-align:center;padding:18px 0;font-size:0.88rem">
          {isEn ? 'No GTNL wireless ME frequencies detected.' : '当前未检测到符合条件的 GTNL 无线 ME 频率集群'}
        </div>
      ) : (
        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>{isEn ? 'Frequency / Cluster' : '频率 / 集群名称'}</th>
                <th>{isEn ? 'Group' : '分组'}</th>
                <th>{isEn ? 'Entrances' : '接入数'}</th>
                <th>{isEn ? 'Nodes / Devices' : '节点 / 设备'}</th>
                <th>{isEn ? 'Health Status' : '集群健康状态'}</th>
                <th style="width:116px">{isEn ? 'Control' : '远程控制'}</th>
              </tr>
            </thead>
            <tbody>
              {filteredRows.map((row) => {
                const isBusy = busyFreq === row.freq;
                return (
                  <tr key={row.freq}>
                    <td>
                      <div style="font-weight:600;font-size:0.9rem">{row.clusterTitle || row.freq}</div>
                      {row.clusterTitle && row.clusterTitle !== row.freq && (
                        <div class="mono-sm muted" style="font-size:0.85rem">#{row.freq}</div>
                      )}
                    </td>
                    <td style="font-size:0.88rem">{row.groupName || <span class="muted">—</span>}</td>
                    <td class="mono-sm" style="font-size:0.88rem">{row.entrances}</td>
                    <td class="mono-sm muted" style="font-size:0.88rem">
                      {row.nodes} / {row.devices}
                    </td>
                    <td>
                      <div class="row" style="gap:5px;flex-wrap:wrap">
                        <span class="badge b-ok">
                          {isEn ? `Online ${row.online}` : `在线 ${row.online}`}
                        </span>
                        <span class={`badge ${row.missing > 0 ? 'b-err' : ''}`}>
                          {isEn ? `Missing ${row.missing}` : `缺失 ${row.missing}`}
                        </span>
                        <span class={`badge ${row.stable ? 'b-info' : 'b-warn'}`}>
                          {row.stable ? (isEn ? 'Stable' : '稳定') : isEn ? 'Unstable' : '波动'}
                        </span>
                        {row.paused && (
                          <span class="badge b-warn">{isEn ? 'Paused' : '已暂停'}</span>
                        )}
                      </div>
                    </td>
                    <td>
                      {readOnly ? (
                        <span class="badge" style="font-size:0.85rem">
                          {isEn ? 'Read-only' : '只读'}
                        </span>
                      ) : (
                        <button
                          class={`btn btn-xs ${row.paused ? 'btn-primary' : ''}`}
                          disabled={isBusy}
                          onClick={() => togglePause(row)}
                        >
                          {isBusy
                            ? isEn ? 'Working…' : '执行中…'
                            : row.paused
                              ? isEn ? 'Resume' : '恢复运行'
                              : isEn ? 'Pause' : '暂停集群'}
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
  );
}
