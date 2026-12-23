import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { RtsFocusTarget, UiLang } from '../../core/panelRegistry';

// ---- Shared Helpers ----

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

function isPermanentUnavailableError(err: unknown): boolean {
  const msg = err instanceof Error ? err.message : String(err || '');
  return msg.includes('EXTENSION_UNAVAILABLE') || msg.includes('NOT_FOUND');
}

function formatCompactNum(val: number): string {
  if (!Number.isFinite(val)) return '0';
  const abs = Math.abs(val);
  const sign = val < 0 ? '-' : '';
  if (abs >= 1e12) return `${sign}${(abs / 1e12).toFixed(2)}T`;
  if (abs >= 1e9) return `${sign}${(abs / 1e9).toFixed(2)}G`;
  if (abs >= 1e6) return `${sign}${(abs / 1e6).toFixed(2)}M`;
  if (abs >= 1e3) return `${sign}${(abs / 1e3).toFixed(1)}K`;
  return Number.isInteger(val) ? String(val) : val.toFixed(1);
}

function formatCoord(dim: number, x: number, y: number, z: number): string {
  return `D${dim} (${x}, ${y}, ${z})`;
}

// ============================================================================
// 1. MessTech Nuclear Reactor Safety Banner (GtMachinesPanel & PowerPanel)
// ============================================================================

export interface MessTechReactorSafetyBannerProps {
  lang?: UiLang;
  browsingMode?: boolean;
  isGuest?: boolean;
  onFocusInRts?: (target: RtsFocusTarget) => void;
}

interface MtReactorRow {
  id: string;
  name: string;
  owner: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  hottestPageHeatPercent: number;
  pageHeatPercents: number[];
  reactorStable: boolean;
  cyclesToMeltdown: number;
  meltdownCountdownActive: boolean;
  meltdownCountdownSeconds: number;
  ratedEUPerTick: number;
  fluidMode: boolean;
  missingLockedComponents: boolean;
  allowedToWork: boolean;
  active: boolean;
  critical: boolean;
  status: string;
}

function parseReactors(payload: unknown): { available: boolean; modVersion: string; reactors: MtReactorRow[] } {
  const p = asRec(payload);
  const available = asBool(p.available, false);
  const modVersion = asStr(p.modVersion, '');
  const reactors: MtReactorRow[] = asArr(p.reactors).map((raw, idx) => {
    const r = asRec(raw);
    const dim = asNum(r.dim, 0);
    const x = asNum(r.x, 0);
    const y = asNum(r.y, 0);
    const z = asNum(r.z, 0);
    const heat = Math.max(0, Math.min(100, asNum(r.hottestPageHeatPercent, 0)));
    const meltdown = asBool(r.meltdownCountdownActive, false);
    return {
      id: asStr(r.id, `mt_reactor:${dim}:${x}:${y}:${z}:${idx}`),
      name: asStr(r.name, 'MTReactor'),
      owner: asStr(r.owner, ''),
      dim,
      x,
      y,
      z,
      hottestPageHeatPercent: heat,
      pageHeatPercents: asArr(r.pageHeatPercents).map((n) => Math.max(0, Math.min(100, asNum(n, 0)))),
      reactorStable: r.reactorStable !== undefined ? asBool(r.reactorStable, true) : true,
      cyclesToMeltdown: asNum(r.cyclesToMeltdown, -1),
      meltdownCountdownActive: meltdown,
      meltdownCountdownSeconds: asNum(r.meltdownCountdownSeconds, 0),
      ratedEUPerTick: asNum(r.ratedEUPerTick, 0),
      fluidMode: asBool(r.fluidMode, false),
      missingLockedComponents: asBool(r.missingLockedComponents, false),
      allowedToWork: r.allowedToWork !== undefined ? asBool(r.allowedToWork, true) : true,
      active: asBool(r.active, false),
      critical: asBool(r.critical, meltdown || heat >= 80),
      status: asStr(r.status, meltdown ? 'meltdown' : heat >= 80 ? 'critical' : 'ok')
    };
  });
  return { available, modVersion, reactors };
}

export function MessTechReactorSafetyBanner({
  lang,
  browsingMode,
  isGuest,
  onFocusInRts
}: MessTechReactorSafetyBannerProps) {
  const isEn = lang === 'en';
  const readOnly = Boolean(browsingMode || isGuest);
  const [available, setAvailable] = useState(false);
  const [modVersion, setModVersion] = useState('');
  const [reactors, setReactors] = useState<MtReactorRow[]>([]);
  const [armedId, setArmedId] = useState<string | null>(null);
  const [stoppingId, setStoppingId] = useState<string | null>(null);
  const [notice, setNotice] = useState('');
  const [dormant, setDormant] = useState(false);
  const armTimerRef = useRef<number | null>(null);

  async function refresh() {
    try {
      const res = await socket.request('ext.addons.messtech.reactors', {}, 5000);
      const parsed = parseReactors(res.payload);
      setAvailable(parsed.available);
      setModVersion(parsed.modVersion);
      setReactors(parsed.reactors);
      if (!parsed.available) {
        setDormant(true);
      }
    } catch (e) {
      if (isPermanentUnavailableError(e)) {
        setAvailable(false);
        setDormant(true);
      }
    }
  }

  useEffect(() => {
    if (dormant) return;
    let alive = true;
    refresh();
    const timer = window.setInterval(() => {
      if (alive) refresh();
    }, 4000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [dormant]);

  useEffect(() => {
    return () => {
      if (armTimerRef.current !== null) {
        window.clearTimeout(armTimerRef.current);
      }
    };
  }, []);

  if (!available || reactors.length === 0) {
    return null;
  }

  const criticalReactors = reactors.filter((r) => r.meltdownCountdownActive || r.hottestPageHeatPercent >= 80);
  const meltdownReactors = reactors.filter((r) => r.meltdownCountdownActive);
  const hasCritical = criticalReactors.length > 0;

  async function handleEmergencyStopClick(r: MtReactorRow) {
    if (readOnly || stoppingId === r.id) return;
    if (armedId !== r.id) {
      setArmedId(r.id);
      if (armTimerRef.current !== null) {
        window.clearTimeout(armTimerRef.current);
      }
      armTimerRef.current = window.setTimeout(() => {
        setArmedId((prev) => (prev === r.id ? null : prev));
        armTimerRef.current = null;
      }, 5000);
      return;
    }

    if (armTimerRef.current !== null) {
      window.clearTimeout(armTimerRef.current);
      armTimerRef.current = null;
    }
    setArmedId(null);
    setStoppingId(r.id);
    try {
      const res = await socket.request(
        'ext.addons.messtech.reactor.stop',
        { payload: { dim: r.dim, x: r.x, y: r.y, z: r.z } },
        6000
      );
      const p = asRec(res.payload);
      const msg = asStr(
        p.message,
        isEn ? `Emergency SCRAM sent to ${r.name}` : `已向 ${r.name} 下发紧急停堆指令`
      );
      setNotice(msg);
      await refresh();
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setStoppingId(null);
    }
  }

  function heatColor(pct: number): string {
    if (pct >= 80) return 'var(--red)';
    if (pct >= 60) return 'var(--amber)';
    return 'var(--green)';
  }

  return (
    <div
      class="card"
      style={{
        marginBottom: '14px',
        padding: '12px 14px',
        borderColor: hasCritical ? 'var(--red)' : 'var(--border-strong)',
        boxShadow: hasCritical ? '0 0 0 1px rgba(239, 100, 97, 0.45)' : undefined
      }}
    >
      <style>{`@keyframes gdAddonsMeltdownPulse{0%,100%{background:rgba(220,38,38,0.22);border-color:rgba(239,100,97,0.95);}50%{background:rgba(220,38,38,0.42);border-color:#fca5a5;}}`}</style>

      {hasCritical && (
        <div
          style={{
            marginBottom: '10px',
            padding: '9px 12px',
            borderRadius: '4px',
            border: '1px solid var(--red)',
            animation: 'gdAddonsMeltdownPulse 1.3s ease-in-out infinite',
            display: 'flex',
            flexWrap: 'wrap',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: '8px',
            fontSize: '0.92rem',
            fontWeight: 700,
            color: '#fecaca'
          }}
        >
          <span>
            {meltdownReactors.length > 0
              ? (isEn
                  ? `☢ NUCLEAR MELTDOWN COUNTDOWN ACTIVE (${meltdownReactors.length} reactor${meltdownReactors.length > 1 ? 's' : ''}) — Immediate SCRAM recommended!`
                  : `☢ 核反应堆熔毁倒计时已激活（${meltdownReactors.length} 座反应堆）— 请立即执行紧急停堆！`)
              : (isEn
                  ? `⚠ CRITICAL REACTOR OVERHEAT (${criticalReactors.length} reactor${criticalReactors.length > 1 ? 's' : ''} ≥ 80% heat)`
                  : `⚠ 核反应堆严重过热告警（${criticalReactors.length} 座反应堆最高页热量 ≥ 80%）`)}
          </span>
          <span class="badge b-err" style="font-size:0.86rem">
            MessTech {modVersion || 'MTReactor'}
          </span>
        </div>
      )}

      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: '8px',
          marginBottom: '10px'
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: '8px', flexWrap: 'wrap' }}>
          <strong style={{ fontSize: '0.98rem' }}>
            {isEn ? '☢ MessTech Nuclear Safety Monitor' : '☢ MessTech 核反应堆安全监护'}
          </strong>
          <span class={`badge ${hasCritical ? 'b-err' : 'b-ok'}`} style="font-size:0.86rem">
            {isEn
              ? `${reactors.length} Loaded · ${criticalReactors.length} Critical`
              : `已加载 ${reactors.length} 座 · 危急 ${criticalReactors.length} 座`}
          </span>
          {readOnly && (
            <span class="badge b-warn" style="font-size:0.85rem">
              {isEn ? 'Read-Only (SCRAM Locked)' : '只读/访客模式（已锁定停堆）'}
            </span>
          )}
        </div>
        <button class="btn btn-xs" onClick={() => refresh()}>
          {isEn ? 'Refresh' : '刷新'}
        </button>
      </div>

      {notice && (
        <div
          style={{
            marginBottom: '10px',
            padding: '7px 10px',
            borderRadius: '4px',
            border: '1px solid var(--cyan)',
            background: 'rgba(56, 189, 248, 0.1)',
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'center',
            gap: '8px',
            fontSize: '0.88rem'
          }}
        >
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}

      <div class="gd-table-wrap">
        <table style="font-size:0.9rem">
          <thead>
            <tr>
              <th>{isEn ? 'Reactor' : '核反应堆'}</th>
              <th>{isEn ? 'Hottest / Page Heat' : '最高页 / 分页热量'}</th>
              <th>{isEn ? 'Stability & Status' : '稳定性与倒计时'}</th>
              <th>{isEn ? 'Output & Mode' : '额定出力 / 模式'}</th>
              <th>{isEn ? 'Actions' : '安全操作'}</th>
            </tr>
          </thead>
          <tbody>
            {reactors.map((r) => {
              const isArmed = armedId === r.id;
              const isStopping = stoppingId === r.id;
              return (
                <tr key={r.id}>
                  <td>
                    <div style="font-weight:600;font-size:0.92rem">{r.name}</div>
                    <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                      {formatCoord(r.dim, r.x, r.y, r.z)}
                      {r.owner ? ` · ${r.owner}` : ''}
                    </div>
                  </td>
                  <td style="min-width:170px">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:4px">
                      <span style={{ fontWeight: 700, color: heatColor(r.hottestPageHeatPercent), fontSize: '0.92rem' }}>
                        {r.hottestPageHeatPercent.toFixed(1)}%
                      </span>
                      {r.pageHeatPercents.length > 0 && (
                        <span class="muted" style="font-size:0.85rem">
                          {r.pageHeatPercents.length} {isEn ? 'pg' : '页'}
                        </span>
                      )}
                    </div>
                    <div
                      style={{
                        height: '6px',
                        width: '100%',
                        background: 'var(--slot-bg)',
                        borderRadius: '3px',
                        overflow: 'hidden',
                        border: '1px solid var(--border)'
                      }}
                    >
                      <div
                        style={{
                          height: '100%',
                          width: `${Math.max(2, Math.min(100, r.hottestPageHeatPercent))}%`,
                          background: heatColor(r.hottestPageHeatPercent)
                        }}
                      />
                    </div>
                    {r.pageHeatPercents.length > 1 && (
                      <div style="display:flex;flex-wrap:wrap;gap:4px;margin-top:5px">
                        {r.pageHeatPercents.slice(0, 8).map((pHeat, idx) => (
                          <span
                            key={idx}
                            class={`badge ${pHeat >= 80 ? 'b-err' : pHeat >= 60 ? 'b-warn' : ''}`}
                            style="font-size:0.85rem;padding:1px 5px"
                          >
                            P{idx + 1}:{pHeat.toFixed(0)}%
                          </span>
                        ))}
                      </div>
                    )}
                  </td>
                  <td>
                    <div style="display:flex;flex-wrap:wrap;gap:5px;align-items:center">
                      {r.meltdownCountdownActive ? (
                        <span class="badge b-err" style="font-size:0.86rem">
                          {isEn
                            ? `MELTDOWN ${r.meltdownCountdownSeconds.toFixed(1)}s`
                            : `熔毁倒计时 ${r.meltdownCountdownSeconds.toFixed(1)}s`}
                        </span>
                      ) : r.critical ? (
                        <span class="badge b-err" style="font-size:0.86rem">
                          {isEn ? 'CRITICAL HEAT' : '过热危险'}
                        </span>
                      ) : !r.allowedToWork ? (
                        <span class="badge" style="font-size:0.86rem">
                          {isEn ? 'STOPPED' : '已停堆'}
                        </span>
                      ) : (
                        <span class={`badge ${r.reactorStable ? 'b-ok' : 'b-warn'}`} style="font-size:0.86rem">
                          {r.reactorStable ? (isEn ? 'Stable' : '稳定运行') : (isEn ? 'Unstable' : '不稳定')}
                        </span>
                      )}
                      {r.missingLockedComponents && (
                        <span class="badge b-warn" style="font-size:0.85rem">
                          {isEn ? 'Missing Locked' : '锁定元件缺失'}
                        </span>
                      )}
                      {r.cyclesToMeltdown >= 0 && (
                        <span class="muted" style="font-size:0.85rem">
                          {isEn ? `${r.cyclesToMeltdown} cyc to melt` : `距熔毁 ${r.cyclesToMeltdown} 周期`}
                        </span>
                      )}
                    </div>
                  </td>
                  <td>
                    <div style="font-family:var(--mono);font-size:0.9rem">
                      {formatCompactNum(r.ratedEUPerTick)} EU/t
                    </div>
                    <span class="badge b-info" style="font-size:0.85rem;margin-top:3px">
                      {r.fluidMode ? (isEn ? 'Fluid Mode' : '流体冷却模式') : (isEn ? 'EU Mode' : 'EU 直出模式')}
                    </span>
                  </td>
                  <td>
                    <div style="display:flex;flex-wrap:wrap;gap:6px;align-items:center">
                      <button
                        class="btn btn-xs danger"
                        style={
                          isArmed
                            ? 'background:rgba(220,38,38,0.85);color:#fff;border-color:#fca5a5;font-weight:700'
                            : undefined
                        }
                        disabled={readOnly || !r.allowedToWork || isStopping}
                        title={
                          readOnly
                            ? (isEn ? 'Guest or browsing mode cannot trigger SCRAM' : '访客或浏览模式下禁止停堆')
                            : !r.allowedToWork
                              ? (isEn ? 'Reactor already stopped' : '反应堆已处于停机状态')
                              : (isEn ? 'Click twice to confirm emergency SCRAM' : '连续点击两次确认执行紧急停堆')
                        }
                        onClick={() => handleEmergencyStopClick(r)}
                      >
                        {isStopping
                          ? (isEn ? 'Stopping…' : '停堆中…')
                          : isArmed
                            ? (isEn ? '⚠ Confirm SCRAM' : '⚠ 再次点击确认停堆')
                            : (isEn ? 'Emergency Stop' : '紧急停堆')}
                      </button>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() =>
                            onFocusInRts({
                              dim: r.dim,
                              x: r.x,
                              y: r.y,
                              z: r.z,
                              label: r.name
                            })
                          }
                        >
                          🎯 {isEn ? '3D Focus' : '3D 定位'}
                        </button>
                      )}
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
    </div>
  );
}

// ============================================================================
// 2. ProgrammableHatches Diagnostics Card (AeTopologyPanel & GtMachinesPanel)
// ============================================================================

export interface ProgHatchesDiagnosticsCardProps {
  lang?: UiLang;
  onFocusInRts?: (target: RtsFocusTarget) => void;
}

interface PhUnloadedChunk {
  dim: number;
  chunkX: number;
  chunkZ: number;
  x: number;
  z: number;
  label: string;
}

interface PhAnchorAlertRow {
  id: string;
  name: string;
  mode: string;
  owner: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  hasWarning: boolean;
  unloadedCount: number;
  unloadedChunks: PhUnloadedChunk[];
  detail: string;
}

interface PhDiagnosticRow {
  id: string;
  kind: string;
  typeName: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  side: number;
  status: string;
  hasIssue: boolean;
  summary: string;
  details: Record<string, unknown>;
}

function parseProgHatch(payload: unknown): {
  available: boolean;
  modVersion: string;
  anchorAlerts: PhAnchorAlertRow[];
  hatchDiagnostics: PhDiagnosticRow[];
} {
  const p = asRec(payload);
  const available = asBool(p.available, false);
  const modVersion = asStr(p.modVersion, '');
  const anchorAlerts: PhAnchorAlertRow[] = asArr(p.anchorAlerts).map((raw, idx) => {
    const r = asRec(raw);
    const dim = asNum(r.dim, 0);
    const x = asNum(r.x, 0);
    const y = asNum(r.y, 0);
    const z = asNum(r.z, 0);
    const unloadedChunks: PhUnloadedChunk[] = asArr(r.unloadedChunks).map((cRaw) => {
      const c = asRec(cRaw);
      const cd = asNum(c.dim, dim);
      const cx = asNum(c.chunkX, 0);
      const cz = asNum(c.chunkZ, 0);
      return {
        dim: cd,
        chunkX: cx,
        chunkZ: cz,
        x: asNum(c.x, cx * 16),
        z: asNum(c.z, cz * 16),
        label: asStr(c.label, `D${cd} [${cx}, ${cz}]`)
      };
    });
    return {
      id: asStr(r.id, `ph_anchor:${dim}:${x}:${y}:${z}:${idx}`),
      name: asStr(r.name, 'TileAnchorAlert'),
      mode: asStr(r.mode, 'ALL'),
      owner: asStr(r.owner, ''),
      dim,
      x,
      y,
      z,
      active: r.active !== undefined ? asBool(r.active, true) : true,
      hasWarning: asBool(r.hasWarning, unloadedChunks.length > 0),
      unloadedCount: asNum(r.unloadedCount, unloadedChunks.length),
      unloadedChunks,
      detail: asStr(r.detail, '')
    };
  });

  const hatchDiagnostics: PhDiagnosticRow[] = asArr(p.hatchDiagnostics).map((raw, idx) => {
    const r = asRec(raw);
    const dim = asNum(r.dim, 0);
    const x = asNum(r.x, 0);
    const y = asNum(r.y, 0);
    const z = asNum(r.z, 0);
    return {
      id: asStr(r.id, `ph_diag:${dim}:${x}:${y}:${z}:${idx}`),
      kind: asStr(r.kind, 'unknown'),
      typeName: asStr(r.typeName, 'PH Device'),
      name: asStr(r.name, asStr(r.typeName, 'PH Device')),
      dim,
      x,
      y,
      z,
      side: asNum(r.side, -1),
      status: asStr(r.status, 'ok'),
      hasIssue: asBool(r.hasIssue, false),
      summary: asStr(r.summary, ''),
      details: asRec(r.details)
    };
  });

  return { available, modVersion, anchorAlerts, hatchDiagnostics };
}

export function ProgHatchesDiagnosticsCard({ lang, onFocusInRts }: ProgHatchesDiagnosticsCardProps) {
  const isEn = lang === 'en';
  const [available, setAvailable] = useState(false);
  const [modVersion, setModVersion] = useState('');
  const [anchorAlerts, setAnchorAlerts] = useState<PhAnchorAlertRow[]>([]);
  const [diagnostics, setDiagnostics] = useState<PhDiagnosticRow[]>([]);
  const [onlyIssues, setOnlyIssues] = useState(false);
  const [dormant, setDormant] = useState(false);

  async function refresh() {
    try {
      const res = await socket.request('ext.addons.proghatch', {}, 5000);
      const parsed = parseProgHatch(res.payload);
      setAvailable(parsed.available);
      setModVersion(parsed.modVersion);
      setAnchorAlerts(parsed.anchorAlerts);
      setDiagnostics(parsed.hatchDiagnostics);
      if (!parsed.available) {
        setDormant(true);
      }
    } catch (e) {
      if (isPermanentUnavailableError(e)) {
        setAvailable(false);
        setDormant(true);
      }
    }
  }

  useEffect(() => {
    if (dormant) return;
    let alive = true;
    refresh();
    const timer = window.setInterval(() => {
      if (alive) refresh();
    }, 8000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [dormant]);

  const warningAnchorCount = useMemo(
    () => anchorAlerts.filter((a) => a.hasWarning).length,
    [anchorAlerts]
  );
  const issueCount = useMemo(
    () => diagnostics.filter((d) => d.hasIssue).length,
    [diagnostics]
  );
  const filteredDiagnostics = useMemo(
    () => (onlyIssues ? diagnostics.filter((d) => d.hasIssue) : diagnostics),
    [diagnostics, onlyIssues]
  );

  if (!available) {
    return null;
  }

  function diagStatusBadge(st: string) {
    if (st === 'error') return <span class="badge b-err">{isEn ? 'Error' : '故障'}</span>;
    if (st === 'warn') return <span class="badge b-warn">{isEn ? 'Warning' : '告警'}</span>;
    if (st === 'sleep') return <span class="badge b-info">{isEn ? 'Sleeping' : '休眠'}</span>;
    return <span class="badge b-ok">{isEn ? 'OK' : '正常'}</span>;
  }

  return (
    <div
      class="card"
      style={{
        marginBottom: '14px',
        padding: '12px 14px',
        borderColor: warningAnchorCount > 0 ? 'var(--red)' : issueCount > 0 ? 'var(--amber)' : undefined
      }}
    >
      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: '8px',
          marginBottom: '10px'
        }}
      >
        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
          <strong style="font-size:0.98rem">
            {isEn ? 'ProgrammableHatches Diagnostics & Chunk Alerts' : 'ProgrammableHatches 区块卸载告警与总成诊断'}
          </strong>
          {modVersion && <span class="badge b-info">{modVersion}</span>}
          <span class={`badge ${warningAnchorCount > 0 ? 'b-err' : 'b-ok'}`}>
            {isEn
              ? `Chunk Anchors: ${anchorAlerts.length} (${warningAnchorCount} warn)`
              : `区块锚告警器: ${anchorAlerts.length}（${warningAnchorCount} 异常）`}
          </span>
          <span class={`badge ${issueCount > 0 ? 'b-warn' : 'b-ok'}`}>
            {isEn
              ? `PH Devices: ${diagnostics.length} (${issueCount} issues)`
              : `PH 设备: ${diagnostics.length}（${issueCount} 告警）`}
          </span>
        </div>
        <div style="display:flex;align-items:center;gap:6px">
          <button
            class={`btn btn-xs ${onlyIssues ? 'active' : ''}`}
            onClick={() => setOnlyIssues((v) => !v)}
          >
            {onlyIssues ? (isEn ? 'Issues Only' : '仅看异常') : (isEn ? 'Show All' : '显示全部')}
          </button>
          <button class="btn btn-xs" onClick={() => refresh()}>
            {isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {/* ME Chunk-Unload Anchor Alerts */}
      {anchorAlerts.length > 0 && (
        <div style="margin-bottom:12px">
          <div class="muted" style="font-size:0.88rem;font-weight:600;margin-bottom:6px">
            {isEn ? 'ME Chunk-Unload Alerts (TileAnchorAlert)' : 'ME 区块卸载实时告警（TileAnchorAlert）'}
          </div>
          <div class="gd-table-wrap">
            <table style="font-size:0.9rem">
              <thead>
                <tr>
                  <th>{isEn ? 'Anchor' : '告警器'}</th>
                  <th>{isEn ? 'Mode' : '模式'}</th>
                  <th>{isEn ? 'Status & Unloaded Chunks' : '状态与未加载区块'}</th>
                  <th>{isEn ? 'Locate' : '定位'}</th>
                </tr>
              </thead>
              <tbody>
                {anchorAlerts.map((a) => (
                  <tr key={a.id}>
                    <td>
                      <div style="font-weight:600">{a.name}</div>
                      <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                        {formatCoord(a.dim, a.x, a.y, a.z)}
                      </div>
                    </td>
                    <td>
                      <span class="badge b-info">{a.mode}</span>
                    </td>
                    <td>
                      <div style="display:flex;flex-wrap:wrap;gap:5px;align-items:center">
                        <span class={`badge ${a.hasWarning ? 'b-err' : 'b-ok'}`}>
                          {a.hasWarning
                            ? (isEn ? `Unloaded (${a.unloadedCount})` : `区块卸载 (${a.unloadedCount})`)
                            : (isEn ? 'All Chunks Loaded' : '区块全部已加载')}
                        </span>
                        {a.unloadedChunks.slice(0, 6).map((c, idx) => (
                          <span key={idx} class="badge b-warn" style="font-size:0.85rem">
                            {c.label}
                          </span>
                        ))}
                      </div>
                    </td>
                    <td>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() =>
                            onFocusInRts({ dim: a.dim, x: a.x, y: a.y, z: a.z, label: a.name })
                          }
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
        </div>
      )}

      {/* PH Buffered / Cyclic / Chance / Maintainer / Submitter Diagnostics */}
      {filteredDiagnostics.length > 0 ? (
        <div>
          <div class="muted" style="font-size:0.88rem;font-weight:600;margin-bottom:6px">
            {isEn
              ? 'Loaded PH Hatches & Automation Diagnostics'
              : '已加载 PH 总成与自动化设备诊断（缓冲/循环/概率/维持/提交器）'}
          </div>
          <div class="gd-table-wrap">
            <table style="font-size:0.9rem">
              <thead>
                <tr>
                  <th>{isEn ? 'Device' : '设备'}</th>
                  <th>{isEn ? 'Status' : '状态'}</th>
                  <th>{isEn ? 'Diagnostic Detail' : '诊断详情'}</th>
                  <th>{isEn ? 'Locate' : '定位'}</th>
                </tr>
              </thead>
              <tbody>
                {filteredDiagnostics.map((d) => (
                  <tr key={d.id}>
                    <td>
                      <div style="font-weight:600">{d.name}</div>
                      <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                        {d.typeName} · {formatCoord(d.dim, d.x, d.y, d.z)}
                      </div>
                    </td>
                    <td>{diagStatusBadge(d.status)}</td>
                    <td style="font-size:0.88rem">{d.summary}</td>
                    <td>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() =>
                            onFocusInRts({ dim: d.dim, x: d.x, y: d.y, z: d.z, label: d.name })
                          }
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
        </div>
      ) : (
        <div class="muted" style="font-size:0.88rem">
          {onlyIssues
            ? (isEn ? 'No ProgrammableHatches issues detected in loaded chunks.' : '当前已加载区块内未检测到 ProgrammableHatches 异常设备。')
            : (isEn ? 'No loaded ProgrammableHatches anchor alerts or diagnostic hatches found.' : '当前已加载区块内未扫描到 PH 区块告警器或诊断总成。')}
        </div>
      )}
    </div>
  );
}

// ============================================================================
// 3. OTH 123Technology Entanglement & Void Nexus Card (PowerPanel)
// ============================================================================

export interface OthEntanglementCardProps {
  lang?: UiLang;
  onFocusInRts?: (target: RtsFocusTarget) => void;
}

interface OthDimPoint {
  dim: number;
  dimName: string;
  balance: number;
  balanceText: string;
  creditedLaunches: number;
}

interface OthMatrixRow {
  id: string;
  name: string;
  owner: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  active: boolean;
  allowedToWork: boolean;
  virtualPotential: number;
  virtualPotentialText: string;
  psionicAcceleration: number;
  stageName: string;
  structureTier: number;
  connectedPsionicModuleCount: number;
  activePower: number;
  generatedPower: number;
  wirelessModeEnabled: boolean;
}

function parseOth(payload: unknown): {
  available: boolean;
  modVersion: string;
  totalBalance: number;
  totalLaunches: number;
  points: OthDimPoint[];
  matrices: OthMatrixRow[];
} {
  const p = asRec(payload);
  const available = asBool(p.available, false);
  const modVersion = asStr(p.modVersion, '');
  const points: OthDimPoint[] = asArr(p.entanglementPoints).map((raw) => {
    const r = asRec(raw);
    const dim = asNum(r.dim, 0);
    const bal = asNum(r.balance, 0);
    return {
      dim,
      dimName: asStr(r.dimName, `DIM${dim}`),
      balance: bal,
      balanceText: asStr(r.balanceText, String(bal)),
      creditedLaunches: asNum(r.creditedLaunches, 0)
    };
  });
  const matrices: OthMatrixRow[] = asArr(p.voidNexusMatrices).map((raw, idx) => {
    const r = asRec(raw);
    const dim = asNum(r.dim, 0);
    const x = asNum(r.x, 0);
    const y = asNum(r.y, 0);
    const z = asNum(r.z, 0);
    const vp = asNum(r.virtualPotential, 0);
    return {
      id: asStr(r.id, `oth_vnm:${dim}:${x}:${y}:${z}:${idx}`),
      name: asStr(r.name, 'Void Nexus Matrix'),
      owner: asStr(r.owner, ''),
      dim,
      x,
      y,
      z,
      active: asBool(r.active, false),
      allowedToWork: r.allowedToWork !== undefined ? asBool(r.allowedToWork, true) : true,
      virtualPotential: vp,
      virtualPotentialText: asStr(r.virtualPotentialText, String(vp)),
      psionicAcceleration: asNum(r.psionicAcceleration, 0),
      stageName: asStr(r.stageName, 'Unknown'),
      structureTier: asNum(r.structureTier, 0),
      connectedPsionicModuleCount: asNum(r.connectedPsionicModuleCount, 0),
      activePower: asNum(r.activePower, 0),
      generatedPower: asNum(r.generatedPower, 0),
      wirelessModeEnabled: asBool(r.wirelessModeEnabled, false)
    };
  });
  return {
    available,
    modVersion,
    totalBalance: asNum(p.totalEntanglementBalance, 0),
    totalLaunches: asNum(p.totalCreditedLaunches, 0),
    points,
    matrices
  };
}

export function OthEntanglementCard({ lang, onFocusInRts }: OthEntanglementCardProps) {
  const isEn = lang === 'en';
  const [available, setAvailable] = useState(false);
  const [modVersion, setModVersion] = useState('');
  const [totalBalance, setTotalBalance] = useState(0);
  const [totalLaunches, setTotalLaunches] = useState(0);
  const [points, setPoints] = useState<OthDimPoint[]>([]);
  const [matrices, setMatrices] = useState<OthMatrixRow[]>([]);
  const [dormant, setDormant] = useState(false);

  async function refresh() {
    try {
      const res = await socket.request('ext.addons.oth', {}, 5000);
      const parsed = parseOth(res.payload);
      setAvailable(parsed.available);
      setModVersion(parsed.modVersion);
      setTotalBalance(parsed.totalBalance);
      setTotalLaunches(parsed.totalLaunches);
      setPoints(parsed.points);
      setMatrices(parsed.matrices);
      if (!parsed.available) {
        setDormant(true);
      }
    } catch (e) {
      if (isPermanentUnavailableError(e)) {
        setAvailable(false);
        setDormant(true);
      }
    }
  }

  useEffect(() => {
    if (dormant) return;
    let alive = true;
    refresh();
    const timer = window.setInterval(() => {
      if (alive) refresh();
    }, 10000);
    return () => {
      alive = false;
      window.clearInterval(timer);
    };
  }, [dormant]);

  if (!available) {
    return null;
  }

  return (
    <div class="card" style="margin-bottom:14px;padding:12px 14px">
      <div
        style={{
          display: 'flex',
          flexWrap: 'wrap',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: '8px',
          marginBottom: '10px'
        }}
      >
        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
          <strong style="font-size:0.98rem">
            {isEn ? '123Technology (OTH) Entanglement & Void Nexus' : '123Technology（OTH）诗云轨道纠缠点 & 虚境链接矩阵'}
          </strong>
          {modVersion && <span class="badge b-info">{modVersion}</span>}
          <span class="badge b-ok">
            {isEn ? `Balance: ${formatCompactNum(totalBalance)}` : `纠缠点总余额: ${formatCompactNum(totalBalance)}`}
          </span>
          <span class="badge">
            {isEn ? `Launches: ${totalLaunches}` : `累计发射: ${totalLaunches}`}
          </span>
          <span class="badge b-info">
            {isEn ? `Matrices: ${matrices.length}` : `虚境矩阵: ${matrices.length}`}
          </span>
        </div>
        <button class="btn btn-xs" onClick={() => refresh()}>
          {isEn ? 'Refresh' : '刷新'}
        </button>
      </div>

      {points.length > 0 && (
        <div style="margin-bottom:12px">
          <div class="muted" style="font-size:0.88rem;font-weight:600;margin-bottom:6px">
            {isEn ? 'Per-Dimension Entanglement Point Balance' : '各维度诗云轨道纠缠点余额（只读）'}
          </div>
          <div class="gd-table-wrap">
            <table style="font-size:0.9rem">
              <thead>
                <tr>
                  <th>{isEn ? 'Dimension' : '维度'}</th>
                  <th>{isEn ? 'Entanglement Balance' : '纠缠点余额'}</th>
                  <th>{isEn ? 'Credited Launches' : '累计计入发射'}</th>
                </tr>
              </thead>
              <tbody>
                {points.map((pt) => (
                  <tr key={pt.dim}>
                    <td style="font-family:var(--mono)">
                      D{pt.dim} · {pt.dimName.replace(/§[0-9a-fk-or]/gi, '')}
                    </td>
                    <td style="font-family:var(--mono);font-weight:700;color:var(--cyan)">
                      {pt.balanceText}
                    </td>
                    <td style="font-family:var(--mono)">{pt.creditedLaunches}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {matrices.length > 0 ? (
        <div>
          <div class="muted" style="font-size:0.88rem;font-weight:600;margin-bottom:6px">
            {isEn ? 'Loaded Void Nexus Matrices (OTEVoidNexusMatrix)' : '已加载虚境链接矩阵（OTEVoidNexusMatrix）'}
          </div>
          <div class="gd-table-wrap">
            <table style="font-size:0.9rem">
              <thead>
                <tr>
                  <th>{isEn ? 'Matrix' : '虚境矩阵'}</th>
                  <th>{isEn ? 'Stage & Tier' : '阶段 / 结构等级'}</th>
                  <th>{isEn ? 'Virtual Potential & Psionics' : '虚能 / 灵能加速 / 模块'}</th>
                  <th>{isEn ? 'Power (Active / Gen)' : '功率（耗电 / 发电）'}</th>
                  <th>{isEn ? 'Locate' : '定位'}</th>
                </tr>
              </thead>
              <tbody>
                {matrices.map((m) => (
                  <tr key={m.id}>
                    <td>
                      <div style="font-weight:600">{m.name}</div>
                      <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                        {formatCoord(m.dim, m.x, m.y, m.z)}
                      </div>
                    </td>
                    <td>
                      <div style="display:flex;flex-wrap:wrap;gap:5px;align-items:center">
                        <span class={`badge ${m.active ? 'b-ok' : 'b-warn'}`}>{m.stageName}</span>
                        <span class="badge b-info">T{m.structureTier}</span>
                      </div>
                    </td>
                    <td style="font-family:var(--mono);font-size:0.88rem">
                      <div>
                        {isEn ? 'VP' : '虚能'}: <strong>{formatCompactNum(m.virtualPotential)}</strong>
                      </div>
                      <div class="muted" style="font-size:0.85rem">
                        {isEn ? 'Accel' : '灵能加速'}: {m.psionicAcceleration.toFixed(2)}x ·{' '}
                        {isEn ? 'Mods' : '模块'}: {m.connectedPsionicModuleCount}
                      </div>
                    </td>
                    <td style="font-family:var(--mono);font-size:0.88rem">
                      <div>
                        {formatCompactNum(m.activePower)} / <span style="color:var(--green)">{formatCompactNum(m.generatedPower)}</span> EU/t
                      </div>
                      {m.wirelessModeEnabled && (
                        <span class="badge b-info" style="font-size:0.85rem;margin-top:3px">
                          {isEn ? 'Wireless EU' : '无线电网'}
                        </span>
                      )}
                    </td>
                    <td>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() =>
                            onFocusInRts({ dim: m.dim, x: m.x, y: m.y, z: m.z, label: m.name })
                          }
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
        </div>
      ) : (
        points.length === 0 && (
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'No loaded OTH entanglement point data or Void Nexus Matrices detected.'
              : '当前已加载维度中未检测到 OTH 纠缠点数据或虚境链接矩阵。'}
          </div>
        )
      )}
    </div>
  );
}
