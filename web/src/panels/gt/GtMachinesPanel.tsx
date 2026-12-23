import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { matchesSearch } from '../ae/pinyin';
import { formatCompactCount } from '../ae/format';
import { MessTechReactorSafetyBanner, ProgHatchesDiagnosticsCard } from '../addons/AddonsWidgets';

interface MachineStack {
  name: string;
  count: number;
  unit: string;
  iconKey: string;
}

interface GtMachineRow {
  id: string;
  name: string;
  enName: string;
  iconKey: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  multiblock: boolean;
  status: string; // running | idle | maintenance | warning | error | disabled
  allowedToWork: boolean;
  progress: number;
  maxProgress: number;
  progressPct: number;
  eut: number;
  eutRaw: string;
  storedEu: string;
  euCapacity: string;
  structureValid: boolean;
  maintMissing: string[]; // wrench | screwdriver | soft_mallet | hard_hammer | soldering | crowbar
  shutDownReason: string;
  recipeMessage: string;
  owner: string;
  inputItems: MachineStack[];
  outputItems: MachineStack[];
  inputFluids: MachineStack[];
  outputFluids: MachineStack[];
}

interface MachineSummary {
  total: number;
  running: number;
  idle: number;
  maintenance: number;
  disabled: number;
}

const MAINT_TOOLS: Array<{ key: string; aliases: string[]; zh: string; en: string; icon: string }> = [
  { key: 'wrench', aliases: ['wrench', 'mwrench'], zh: '扳手', en: 'Wrench', icon: '🔧' },
  { key: 'screwdriver', aliases: ['screwdriver', 'mscrewdriver'], zh: '螺丝刀', en: 'Screwdriver', icon: '🪛' },
  { key: 'soft_mallet', aliases: ['soft_mallet', 'softmallet', 'soft_hammer', 'msofthammer'], zh: '软锤', en: 'Soft Mallet', icon: '🔨' },
  { key: 'hard_hammer', aliases: ['hard_hammer', 'hardhammer', 'mhardhammer'], zh: '锻造锤', en: 'Hard Hammer', icon: '⚒' },
  { key: 'soldering', aliases: ['soldering', 'soldering_iron', 'msolderingtool'], zh: '电烙铁', en: 'Soldering', icon: '⚡' },
  { key: 'crowbar', aliases: ['crowbar', 'mcrowbar'], zh: '撬棍', en: 'Crowbar', icon: '🪝' }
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
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return def;
}

function parseStacks(raw: unknown, defaultUnit = ''): MachineStack[] {
  return asArr(raw).map((item) => {
    if (typeof item === 'string') {
      return { name: item, count: 1, unit: defaultUnit, iconKey: '' };
    }
    const r = asRec(item);
    return {
      name: asStr(r.displayName ?? r.name ?? r.fluidName ?? r.key, '?'),
      count: asNum(r.count ?? r.amount ?? r.stackSize, 1),
      unit: asStr(r.unit, defaultUnit),
      iconKey: asStr(r.iconKey, '')
    };
  });
}

function normalizeMaint(r: Record<string, unknown>): string[] {
  const out = new Set<string>();
  const rawList = asArr(r.missingMaintenance ?? r.maintMissing ?? r.maintenanceIssues ?? r.missingTools);
  for (const x of rawList) {
    const s = String(x || '').toLowerCase();
    for (const t of MAINT_TOOLS) {
      if (t.aliases.includes(s) || s.includes(t.key)) {
        out.add(t.key);
      }
    }
  }
  // Check map { wrench: true/false, screwdriver: true/false, ... } from GtMachineEntry.maintenance
  if (r.maintenance && typeof r.maintenance === 'object' && !Array.isArray(r.maintenance)) {
    for (const [k, v] of Object.entries(r.maintenance as Record<string, unknown>)) {
      if (v === false) {
        const lower = k.toLowerCase();
        for (const t of MAINT_TOOLS) {
          if (t.aliases.includes(lower) || lower.includes(t.key)) {
            out.add(t.key);
          }
        }
      }
    }
  }
  // Also check explicit top-level boolean flags (true means OK in GT5U, false means faulty)
  const checks: Array<[string, string]> = [
    ['mWrench', 'wrench'],
    ['mScrewdriver', 'screwdriver'],
    ['mSoftHammer', 'soft_mallet'],
    ['mHardHammer', 'hard_hammer'],
    ['mSolderingTool', 'soldering'],
    ['mCrowbar', 'crowbar']
  ];
  for (const [field, key] of checks) {
    if (r[field] === false) out.add(key);
  }
  return Array.from(out);
}

function normalizeStatus(rawStatus: string, maintCount: number, hasIssue: boolean, allowedToWork: boolean, progress: number, maxProgress: number): string {
  const s = (rawStatus || '').toLowerCase();
  if (s === 'issue' || s === 'maintenance' || s === 'warning' || ((hasIssue || maintCount > 0) && s !== 'disabled' && s !== 'stopped')) {
    return 'maintenance';
  }
  if (s === 'disabled' || s === 'stopped' || s === 'shutdown' || s === 'error' || !allowedToWork) {
    return 'disabled';
  }
  if (s === 'running' || s === 'active' || (maxProgress > 0 && progress > 0)) {
    return 'running';
  }
  return 'idle';
}

function parseMachines(payload: unknown): { rows: GtMachineRow[]; summary: MachineSummary } {
  const p = asRec(payload);
  const rawList = asArr(p.machines || p.list || p.items);
  const rows: GtMachineRow[] = rawList.map((item, idx) => {
    const r = asRec(item);
    const dim = asNum(r.dim ?? r.dimension, 0);
    const x = asNum(r.x, 0);
    const y = asNum(r.y, 0);
    const z = asNum(r.z, 0);
    const progress = asNum(r.progress ?? r.progresstime, 0);
    const maxProgress = asNum(r.maxProgress ?? r.maxProgresstime, 0);
    const progressPct =
      r.progressPct !== undefined
        ? Math.max(0, Math.min(100, asNum(r.progressPct, 0)))
        : maxProgress > 0
          ? Math.max(0, Math.min(100, Math.round((progress / maxProgress) * 100)))
          : 0;
    const maintMissing = normalizeMaint(r);
    const allowedToWork = r.allowedToWork !== undefined ? Boolean(r.allowedToWork) : asStr(r.status).toLowerCase() !== 'disabled';
    const hasIssue = Boolean(r.hasIssue) || maintMissing.length > 0;
    const status = normalizeStatus(asStr(r.status), maintMissing.length, hasIssue, allowedToWork, progress, maxProgress);
    const eutRaw = asStr(r.eut ?? r.euPerTick ?? r.lEUt, '0');
    return {
      id: asStr(r.id, `${dim}:${x}:${y}:${z}:${idx}`),
      name: asStr(r.displayName ?? r.name, 'GT Machine'),
      enName: asStr(r.enName, ''),
      iconKey: asStr(r.iconKey, ''),
      dim,
      x,
      y,
      z,
      multiblock: Boolean(r.multiblock ?? r.isMultiblock ?? r.kind === 'multiblock'),
      status,
      allowedToWork,
      progress,
      maxProgress,
      progressPct,
      eut: asNum(eutRaw, 0),
      eutRaw,
      storedEu: asStr(r.storedEu ?? r.storedEU, '0'),
      euCapacity: asStr(r.euCapacity ?? r.maxEu, '0'),
      structureValid: r.structureValid !== undefined ? Boolean(r.structureValid) : true,
      maintMissing,
      shutDownReason: asStr(r.shutDownReason ?? r.shutdownReason, ''),
      recipeMessage: asStr(r.recipeMessage ?? r.recipe, ''),
      owner: asStr(r.ownerName ?? r.owner, ''),
      inputItems: parseStacks(r.inputItems ?? r.inputs, ''),
      outputItems: parseStacks(r.outputItems ?? r.outputs, ''),
      inputFluids: parseStacks(r.inputFluids ?? r.fluidInputs, 'mB'),
      outputFluids: parseStacks(r.outputFluids ?? r.fluidOutputs, 'mB')
    };
  });

  const sumRec = asRec(p.counts ?? p.summary);
  const summary: MachineSummary = {
    total: asNum(sumRec.all ?? sumRec.total ?? p.total, rows.length),
    running: asNum(sumRec.active ?? sumRec.running ?? p.running, rows.filter((m) => m.status === 'running').length),
    idle: asNum(sumRec.idle ?? p.idle, rows.filter((m) => m.status === 'idle').length),
    maintenance: asNum(sumRec.issue ?? sumRec.maintenance ?? p.maintenance, rows.filter((m) => m.status === 'maintenance' || m.maintMissing.length > 0).length),
    disabled: asNum(sumRec.disabled ?? p.disabled, rows.filter((m) => m.status === 'disabled').length)
  };
  return { rows, summary };
}

function formatEut(v: number): string {
  if (!v) return '0 EU/t';
  const sign = v > 0 ? '+' : '-';
  const abs = Math.abs(v);
  if (abs >= 1e9) return `${sign}${(abs / 1e9).toFixed(2)}G EU/t`;
  if (abs >= 1e6) return `${sign}${(abs / 1e6).toFixed(2)}M EU/t`;
  if (abs >= 1e3) return `${sign}${(abs / 1e3).toFixed(1)}K EU/t`;
  return `${sign}${Math.round(abs)} EU/t`;
}

type StatusFilter = 'all' | 'running' | 'idle' | 'maintenance' | 'disabled';
type SortKey = 'status' | 'progress' | 'eut' | 'name';

const STATUS_RANK: Record<string, number> = {
  maintenance: 0,
  disabled: 1,
  running: 2,
  idle: 3
};

export default function GtMachinesPanel({ hello, lang, browsingMode, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canControl = !isGuest && !browsingMode;
  const caps = useMemo(() => new Set(hello?.capabilities || []), [hello?.capabilities]);
  const hasMessTech = caps.has('ext.addons.messtech');
  const hasProgHatch = caps.has('ext.addons.proghatch');

  const [machines, setMachines] = useState<GtMachineRow[]>([]);
  const [summary, setSummary] = useState<MachineSummary>({ total: 0, running: 0, idle: 0, maintenance: 0, disabled: 0 });
  const [query, setQuery] = useState('');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all');
  const [onlyMulti, setOnlyMulti] = useState(false);
  const [sortBy, setSortBy] = useState<SortKey>('status');
  const [expandedIds, setExpandedIds] = useState<Set<string>>(() => new Set());
  const [togglingId, setTogglingId] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function refresh(silent = false) {
    if (!silent) setLoading(true);
    try {
      const backendStatus =
        statusFilter === 'all'
          ? 'all'
          : statusFilter === 'maintenance'
            ? 'issue'
            : statusFilter === 'running'
              ? 'active'
              : statusFilter;
      const res = await socket.request(
        'ext.gt.machines.list',
        {
          payload: {
            query: query.trim(),
            status: backendStatus,
            onlyMulti
          }
        },
        7000
      );
      const parsed = parseMachines(res.payload);
      setMachines(parsed.rows);
      setSummary(parsed.summary);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoading(false);
    }
  }

  useEffect(() => {
    const t = window.setTimeout(() => refresh(false), 120);
    const interval = window.setInterval(() => refresh(true), 4000);
    return () => {
      window.clearTimeout(t);
      window.clearInterval(interval);
    };
  }, [query, statusFilter, onlyMulti]);

  const displayed = useMemo(() => {
    const filtered = machines.filter((m) => {
      if (onlyMulti && !m.multiblock) return false;
      if (statusFilter === 'maintenance') {
        if (m.status !== 'maintenance' && m.maintMissing.length === 0) return false;
      } else if (statusFilter !== 'all' && m.status !== statusFilter) {
        return false;
      }
      if (query.trim()) {
        const coord = `${m.dim} ${m.x} ${m.y} ${m.z}`;
        if (!matchesSearch(query, m.name, m.enName, m.owner, m.recipeMessage, coord)) return false;
      }
      return true;
    });

    const sorted = filtered.slice();
    sorted.sort((a, b) => {
      if (sortBy === 'status') {
        const d = (STATUS_RANK[a.status] ?? 9) - (STATUS_RANK[b.status] ?? 9);
        if (d !== 0) return d;
        return Math.abs(b.eut) - Math.abs(a.eut);
      }
      if (sortBy === 'progress') return b.progressPct - a.progressPct;
      if (sortBy === 'eut') return Math.abs(b.eut) - Math.abs(a.eut);
      return a.name.localeCompare(b.name);
    });
    return sorted;
  }, [machines, query, statusFilter, onlyMulti, sortBy]);

  function toggleExpand(id: string) {
    setExpandedIds((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }

  async function handleTogglePower(m: GtMachineRow) {
    if (!canControl) return;
    setTogglingId(m.id);
    try {
      const targetEnable = m.status === 'disabled' || !m.allowedToWork;
      const res = await socket.request(
        'ext.gt.machines.toggle',
        { payload: { dim: m.dim, x: m.x, y: m.y, z: m.z, enabled: targetEnable } },
        6000
      );
      const p = asRec(res.payload);
      setNotice(
        asStr(
          p.message,
          targetEnable
            ? (isEn ? `Started ${m.name}` : `已发送启动指令：${m.name}`)
            : (isEn ? `Stopped ${m.name}` : `已发送停机指令：${m.name}`)
        )
      );
      refresh(true);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setTogglingId(null);
    }
  }

  function statusBadge(st: string) {
    if (st === 'running') return <span class="gd-pill pill-ok">{isEn ? 'Running' : '运行中'}</span>;
    if (st === 'maintenance') return <span class="gd-pill pill-warn">{isEn ? 'Maintenance' : '维护故障'}</span>;
    if (st === 'disabled') return <span class="gd-pill pill-err">{isEn ? 'Stopped' : '已停机'}</span>;
    return <span class="badge b-info">{isEn ? 'Idle' : '空闲'}</span>;
  }

  const filterPills: Array<{ id: StatusFilter; zh: string; en: string; count?: number }> = [
    { id: 'all', zh: '全部', en: 'All', count: summary.total },
    { id: 'running', zh: '运行中', en: 'Running', count: summary.running },
    { id: 'idle', zh: '空闲', en: 'Idle', count: summary.idle },
    { id: 'maintenance', zh: '维护故障', en: 'Maintenance', count: summary.maintenance },
    { id: 'disabled', zh: '已停机', en: 'Stopped', count: summary.disabled }
  ];

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="gt" size={18} />
            <span>{isEn ? 'GT5U Machine Monitor' : 'GT 机器全局监控台'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Live GT5U multiblock & singleblock telemetry, 6-tool maintenance alerts, remote start/stop & 3D RTS focus.'
              : '实时监测已加载区块内 GT5U 单/多方块进度、EU/t、6 项维护告警、仓室物料与远程启停（每 4 秒刷新）。'}
          </div>
        </div>
        <div class="row">
          <button class="btn primary" disabled={loading} onClick={() => refresh(false)}>
            {loading ? (isEn ? 'Scanning…' : '扫描中…') : (isEn ? 'Refresh' : '立即刷新')}
          </button>
        </div>
      </div>

      {/* KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total Machines' : '已监测机器总数'}</div>
          <div class="gd-kpi-big c-cyan">{summary.total}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Running' : '运行中'}</div>
          <div class="gd-kpi-big c-ok">{summary.running}</div>
        </div>
        <div class="gd-kpi-card" style={summary.maintenance > 0 ? 'border-color:var(--amber)' : ''}>
          <div class="gd-kpi-label">{isEn ? 'Maintenance Issues' : '维护故障'}</div>
          <div class={`gd-kpi-big ${summary.maintenance > 0 ? 'c-warn' : ''}`}>{summary.maintenance}</div>
        </div>
        <div class="gd-kpi-card" style={summary.disabled > 0 ? 'border-color:rgba(248,113,113,0.45)' : ''}>
          <div class="gd-kpi-label">{isEn ? 'Stopped / Disabled' : '已停机'}</div>
          <div class={`gd-kpi-big ${summary.disabled > 0 ? 'c-err' : 'muted'}`}>{summary.disabled}</div>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>
      )}

      {/* Optional MessTech Nuclear Reactor Safety Banner (auto-hidden when MessTech absent) */}
      {hasMessTech && (
        <MessTechReactorSafetyBanner
          lang={lang}
          browsingMode={browsingMode}
          isGuest={isGuest}
          onFocusInRts={onFocusInRts}
        />
      )}

      {/* Filter & Sort Toolbar */}
      <div class="card" style="padding:12px 14px">
        <div class="row" style="justify-content:space-between;gap:10px">
          <div class="row" style="gap:6px">
            {filterPills.map((fp) => (
              <button
                key={fp.id}
                class={`btn btn-xs ${statusFilter === fp.id ? 'active' : ''}`}
                onClick={() => setStatusFilter(fp.id)}
              >
                {isEn ? fp.en : fp.zh}
                {fp.count !== undefined && <span class="muted" style="margin-left:4px">({fp.count})</span>}
              </button>
            ))}
          </div>

          <div class="row" style="gap:8px">
            <input
              type="text"
              style="width:220px"
              placeholder={isEn ? 'Search name / coord / owner…' : '搜索机器名 / 拼音 / 坐标 / 所有者…'}
              value={query}
              onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
              onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
            />
            <label class="row" style="gap:5px;font-size:0.95rem;cursor:pointer">
              <input
                type="checkbox"
                checked={onlyMulti}
                onChange={(e) => setOnlyMulti((e.target as HTMLInputElement).checked)}
              />
              <span>{isEn ? 'Multiblocks Only' : '仅多方块'}</span>
            </label>
            <select value={sortBy} onChange={(e) => setSortBy((e.target as HTMLSelectElement).value as SortKey)}>
              <option value="status">{isEn ? 'Sort: Status' : '排序：状态'}</option>
              <option value="progress">{isEn ? 'Sort: Progress' : '排序：进度'}</option>
              <option value="eut">{isEn ? 'Sort: EU/t' : '排序：EU/t'}</option>
              <option value="name">{isEn ? 'Sort: Name' : '排序：名称'}</option>
            </select>
          </div>
        </div>
      </div>

      {/* Machine Table */}
      <div class="card">
        {displayed.length === 0 ? (
          <div class="muted" style="text-align:center;padding:34px">
            {loading
              ? (isEn ? 'Scanning GT machines…' : '正在扫描 GT 机器…')
              : (isEn ? 'No GT machines match current filters.' : '当前筛选条件下未发现 GT 机器')}
          </div>
        ) : (
          <div style="overflow-x:auto">
            <table>
              <thead>
                <tr>
                  <th style="width:34px" />
                  <th>{isEn ? 'Machine' : '机器名称'}</th>
                  <th style="width:96px">{isEn ? 'Status' : '状态'}</th>
                  <th style="width:170px">{isEn ? 'Progress' : '加工进度'}</th>
                  <th style="width:120px">EU/t</th>
                  <th>{isEn ? 'Maintenance' : '维护状况'}</th>
                  <th style="width:176px">{isEn ? 'Actions' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {displayed.map((m) => {
                  const isOpen = expandedIds.has(m.id);
                  const isStopped = m.status === 'disabled' || !m.allowedToWork;
                  return (
                    <>
                      <tr key={m.id}>
                        <td style="text-align:center">
                          <button
                            class="btn btn-xs"
                            style="padding:2px 6px"
                            onClick={() => toggleExpand(m.id)}
                            title={isEn ? 'Toggle details' : '展开/收起仓室详情'}
                          >
                            {isOpen ? '▾' : '▸'}
                          </button>
                        </td>
                        <td>
                          <div class="row" style="gap:8px;flex-wrap:nowrap">
                            {m.iconKey && (
                              <img
                                style="width:24px;height:24px;image-rendering:pixelated;flex-shrink:0"
                                src={`/api/assets/icons?key=${encodeURIComponent(m.iconKey)}`}
                                alt=""
                                onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                              />
                            )}
                            <div style="min-width:0">
                              <div class="row" style="gap:6px">
                                <strong style="white-space:nowrap">{m.name}</strong>
                                {m.multiblock && <span class="badge b-info" style="font-size:0.85rem">{isEn ? 'Multi' : '多方块'}</span>}
                                {m.multiblock && !m.structureValid && (
                                  <span class="badge b-err" style="font-size:0.85rem">{isEn ? 'Incomplete' : '结构不完整'}</span>
                                )}
                              </div>
                              <div class="muted mono-sm" style="font-size:0.85rem">
                                {isEn ? `Dim ${m.dim}` : `维度 ${m.dim}`} ({m.x}, {m.y}, {m.z}){m.owner ? ` · ${m.owner}` : ''}
                              </div>
                            </div>
                          </div>
                        </td>
                        <td>{statusBadge(m.status)}</td>
                        <td>
                          <div class="row" style="justify-content:space-between;font-size:0.85rem;margin-bottom:3px">
                            <span class="mono-sm">{m.progressPct}%</span>
                            <span class="muted mono-sm">{m.maxProgress > 0 ? `${m.progress}/${m.maxProgress}t` : '—'}</span>
                          </div>
                          <div class="ae-progress-track">
                            <div class="ae-progress-fill" style={`width:${m.progressPct}%`} />
                          </div>
                        </td>
                        <td class={`mono-sm ${m.eut > 0 ? 'c-ok' : m.eut < 0 ? 'c-amber' : 'muted'}`} style={m.eut < 0 ? 'color:var(--amber)' : ''}>
                          {formatEut(m.eut)}
                        </td>
                        <td>
                          {m.maintMissing.length === 0 ? (
                            <span class="badge b-ok">{isEn ? 'OK' : '正常'}</span>
                          ) : (
                            <div class="row" style="gap:4px">
                              {m.maintMissing.map((mk) => {
                                const tool = MAINT_TOOLS.find((t) => t.key === mk);
                                return (
                                  <span key={mk} class="badge b-warn" style="font-size:0.85rem">
                                    {tool ? `${tool.icon} ${isEn ? tool.en : tool.zh}` : mk}
                                  </span>
                                );
                              })}
                            </div>
                          )}
                        </td>
                        <td>
                          <div class="row" style="gap:5px;flex-wrap:nowrap">
                            {canControl && (
                              <button
                                class={`btn btn-xs ${isStopped ? 'primary' : 'danger'}`}
                                disabled={togglingId === m.id}
                                onClick={() => handleTogglePower(m)}
                              >
                                {togglingId === m.id
                                  ? '…'
                                  : isStopped
                                    ? (isEn ? 'Start' : '启动')
                                    : (isEn ? 'Stop' : '停机')}
                              </button>
                            )}
                            {onFocusInRts && (
                              <button
                                class="btn btn-xs"
                                onClick={() => onFocusInRts({ dim: m.dim, x: m.x, y: m.y, z: m.z, label: m.name })}
                              >
                                🎯 {isEn ? '3D' : '3D 定位'}
                              </button>
                            )}
                          </div>
                        </td>
                      </tr>

                      {isOpen && (
                        <tr key={`${m.id}-detail`}>
                          <td colSpan={7} style="background:#08101e;padding:12px 16px">
                            <div class="row" style="gap:16px;margin-bottom:10px;font-size:0.92rem">
                              <span>
                                <span class="muted">{isEn ? 'Buffer EU: ' : '内部缓存: '}</span>
                                <code class="c-cyan">{m.storedEu} / {m.euCapacity} EU</code>
                              </span>
                              {m.recipeMessage && (
                                <span>
                                  <span class="muted">{isEn ? 'Recipe: ' : '当前配方: '}</span>
                                  <span>{m.recipeMessage}</span>
                                </span>
                              )}
                              {m.shutDownReason && (
                                <span class="badge b-err">
                                  {isEn ? 'Shutdown: ' : '停机原因: '}{m.shutDownReason}
                                </span>
                              )}
                            </div>

                            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:10px">
                              {/* Inputs */}
                              <div class="gd-kpi-mini">
                                <div class="muted" style="font-size:0.85rem;margin-bottom:6px">
                                  {isEn ? 'Inputs (Items & Fluids)' : '输入仓（物品 / 流体）'}
                                </div>
                                {m.inputItems.length === 0 && m.inputFluids.length === 0 ? (
                                  <div class="muted" style="font-size:0.88rem">—</div>
                                ) : (
                                  <div class="row" style="gap:5px">
                                    {m.inputItems.map((st, idx) => (
                                      <span key={`ii-${idx}`} class="badge">
                                        {st.name} ×{formatCompactCount(st.count)}
                                      </span>
                                    ))}
                                    {m.inputFluids.map((fl, idx) => (
                                      <span key={`if-${idx}`} class="badge b-info">
                                        {fl.name} {formatCompactCount(fl.count, 'mB')}
                                      </span>
                                    ))}
                                  </div>
                                )}
                              </div>

                              {/* Outputs */}
                              <div class="gd-kpi-mini">
                                <div class="muted" style="font-size:0.85rem;margin-bottom:6px">
                                  {isEn ? 'Outputs (Items & Fluids)' : '输出仓（物品 / 流体）'}
                                </div>
                                {m.outputItems.length === 0 && m.outputFluids.length === 0 ? (
                                  <div class="muted" style="font-size:0.88rem">—</div>
                                ) : (
                                  <div class="row" style="gap:5px">
                                    {m.outputItems.map((st, idx) => (
                                      <span key={`oi-${idx}`} class="badge b-ok">
                                        {st.name} ×{formatCompactCount(st.count)}
                                      </span>
                                    ))}
                                    {m.outputFluids.map((fl, idx) => (
                                      <span key={`of-${idx}`} class="badge b-info">
                                        {fl.name} {formatCompactCount(fl.count, 'mB')}
                                      </span>
                                    ))}
                                  </div>
                                )}
                              </div>
                            </div>
                          </td>
                        </tr>
                      )}
                    </>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Optional ProgrammableHatches Diagnostics Card (auto-hidden when mod absent) */}
      {hasProgHatch && <ProgHatchesDiagnosticsCard lang={lang} onFocusInRts={onFocusInRts} />}
    </div>
  );
}
