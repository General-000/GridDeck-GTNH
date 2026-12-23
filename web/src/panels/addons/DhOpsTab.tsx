import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps, UiLang } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

interface DhThreadPoolRow {
  id: string;
  name: string;
  available: boolean;
  activeThreads: number;
  poolSize: number;
  maxPoolSize: number;
  queueSize: number;
  completedTasks: number;
  avgRunTimeMs: number | null;
  shutdown: boolean;
}

interface DhPlayerSyncRow {
  name: string;
  dimension: string;
  ready: boolean;
  transferQueueSize: number;
  bandwidthLimitKBps: number;
  renderDistance: number;
}

interface DhConfigState {
  found: boolean;
  path: string;
  numberOfThreads: number | string | null;
  threadRunTimeRatio: number | string | null;
  playerBandwidthLimit: number | string | null;
  globalBandwidthLimit: number | string | null;
  generatorPlan: string | null;
  limitIfServerUnhealthy: boolean | string | null;
}

interface DhOverviewPayload {
  available: boolean;
  healthStatus: string;
  detectedVersion: string;
  healthDetail: string;
  sampledAt: number;
  world: {
    serverWorldLoaded: boolean;
    loadedLevelCount: number;
    loadedLevels: string[];
    chunkUpdateQueuedCount: number;
  };
  pregen: {
    running: boolean;
    statusString: string;
    runningDetail: string;
  };
  threadPools: DhThreadPoolRow[];
  players: {
    available: boolean;
    connectedCount: number;
    readyCount: number;
    sharedBandwidthLimitKBps: number;
    entries: DhPlayerSyncRow[];
  };
  config: DhConfigState;
}

interface DhDimSqliteRow {
  dim: number;
  hasDimId: boolean;
  name: string;
  folder: string;
  sqliteBytes: number;
  walBytes: number;
  shmBytes: number;
  totalBytes: number;
  totalMb: number;
  populated: boolean;
  jdbcInspected: boolean;
  fullDataRows: number | null;
  chunkHashRows: number | null;
  beaconCount: number;
  lastModifiedMs: number;
}

interface DhBeaconRow {
  dim: number;
  dimName: string;
  x: number;
  y: number;
  z: number;
  colorR: number;
  colorG: number;
  colorB: number;
  colorHex: string;
}

interface DhSqlitePayload {
  scannedAt: number;
  cached: boolean;
  cacheTtlMs: number;
  scanDurationMs: number;
  worldDirFound: boolean;
  jdbcAvailable: boolean;
  jdbcTimeBudgetReached: boolean;
  totalBytes: number;
  totalGb: number;
  dimensionCount: number;
  populatedCount: number;
  totalFullDataRows: number;
  totalChunkHashRows: number;
  totalBeaconCount: number;
  dimensions: DhDimSqliteRow[];
  beacons: DhBeaconRow[];
}

const GENERATOR_PLANS = ['DISABLED', 'INTERNAL_SERVER', 'SURFACE'] as const;

const POOL_LABELS_ZH: Record<string, string> = {
  fileHandler: '文件处理 / SQLite I/O',
  updatePropagator: 'LOD 更新传播',
  worldGen: '远景世界生成 / 预生成',
  networkCompression: '网络数据压缩',
  chunkToLodBuilder: '区块转 LOD 构建',
  cleanup: '资源回收清理'
};

function fmtBytes(bytes: number): string {
  const b = Number.isFinite(bytes) && bytes > 0 ? bytes : 0;
  if (b < 1024) return `${b} B`;
  if (b < 1024 * 1024) return `${(b / 1024).toFixed(1)} KB`;
  if (b < 1024 * 1024 * 1024) return `${(b / (1024 * 1024)).toFixed(2)} MB`;
  return `${(b / (1024 * 1024 * 1024)).toFixed(3)} GB`;
}

function fmtCount(v: number | null | undefined): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '—';
  return v.toLocaleString();
}

function fmtTime(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return '—';
  const d = new Date(ts);
  const pad = (n: number) => String(n).padStart(2, '0');
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function healthBadgeClass(status: string): string {
  const s = String(status || '').toUpperCase();
  if (s === 'ACTIVE') return 'badge b-ok';
  if (s === 'FALLBACK') return 'badge b-warn';
  if (s === 'FAILED') return 'badge b-err';
  return 'badge';
}

function queuePillClass(size: number): string {
  if (size >= 500) return 'gd-pill pill-err';
  if (size >= 100) return 'gd-pill pill-warn';
  return 'gd-pill pill-ok';
}

export function DhOpsTab({
  lang,
  browsingMode,
  onFocusInRts
}: {
  lang?: UiLang;
  browsingMode?: boolean;
  onFocusInRts?: PanelProps['onFocusInRts'];
}) {
  const isEn = lang === 'en';
  const readOnly = Boolean(browsingMode);

  const [overview, setOverview] = useState<DhOverviewPayload | null>(null);
  const [sqlite, setSqlite] = useState<DhSqlitePayload | null>(null);
  const [loadingOv, setLoadingOv] = useState(false);
  const [loadingSql, setLoadingSql] = useState(false);
  const [busyAction, setBusyAction] = useState(false);
  const [autoPoll, setAutoPoll] = useState(true);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');
  const [cmdOutput, setCmdOutput] = useState<string[]>([]);

  // Remote Pregen form + secondary confirmation state
  const [pregenDim, setPregenDim] = useState('0');
  const [pregenX, setPregenX] = useState(0);
  const [pregenZ, setPregenZ] = useState(0);
  const [pregenRadius, setPregenRadius] = useState(64);
  const [confirmAction, setConfirmAction] = useState<'start' | 'stop' | null>(null);

  // Safe Config Allowlist Tuning form
  const [cfgThreads, setCfgThreads] = useState('4');
  const [cfgRatio, setCfgRatio] = useState('0.5');
  const [cfgPlayerBw, setCfgPlayerBw] = useState('500');
  const [cfgGlobalBw, setCfgGlobalBw] = useState('0');
  const [cfgGenPlan, setCfgGenPlan] = useState<string>('INTERNAL_SERVER');
  const [cfgInitialized, setCfgInitialized] = useState(false);

  // 59-Dim SQLite filter
  const [dimFilter, setDimFilter] = useState('');
  const [populatedOnly, setPopulatedOnly] = useState(false);

  async function loadOverview(silent = false) {
    if (!silent) setLoadingOv(true);
    try {
      const res = await socket.request('ext.dh.overview', { payload: {} }, 6000);
      const p = (res.payload || {}) as DhOverviewPayload;
      setOverview(p);
      setErr('');
      if (!cfgInitialized && p.config) {
        if (p.config.numberOfThreads !== null && p.config.numberOfThreads !== undefined) {
          setCfgThreads(String(p.config.numberOfThreads));
        }
        if (p.config.threadRunTimeRatio !== null && p.config.threadRunTimeRatio !== undefined) {
          setCfgRatio(String(p.config.threadRunTimeRatio));
        }
        if (p.config.playerBandwidthLimit !== null && p.config.playerBandwidthLimit !== undefined) {
          setCfgPlayerBw(String(p.config.playerBandwidthLimit));
        }
        if (p.config.globalBandwidthLimit !== null && p.config.globalBandwidthLimit !== undefined) {
          setCfgGlobalBw(String(p.config.globalBandwidthLimit));
        }
        if (p.config.generatorPlan) {
          const upper = String(p.config.generatorPlan).toUpperCase();
          if ((GENERATOR_PLANS as readonly string[]).includes(upper)) {
            setCfgGenPlan(upper);
          }
        }
        setCfgInitialized(true);
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoadingOv(false);
    }
  }

  async function loadSqlite(force = false) {
    setLoadingSql(true);
    try {
      const res = await socket.request('ext.dh.sqlite', { payload: { force } }, 8000);
      const p = (res.payload || {}) as DhSqlitePayload;
      setSqlite(p);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingSql(false);
    }
  }

  useEffect(() => {
    loadOverview(false);
    loadSqlite(false);
  }, []);

  useEffect(() => {
    if (!autoPoll) return;
    const id = window.setInterval(() => {
      loadOverview(true);
    }, 5000);
    return () => window.clearInterval(id);
  }, [autoPoll]);

  async function executePregenStart() {
    if (readOnly) return;
    const clampedR = Math.max(8, Math.min(512, Math.round(Number(pregenRadius) || 64)));
    setBusyAction(true);
    setConfirmAction(null);
    try {
      const res = await socket.request(
        'ext.dh.pregen.start',
        {
          payload: {
            dimension: pregenDim.trim() || '0',
            x: Math.round(Number(pregenX) || 0),
            z: Math.round(Number(pregenZ) || 0),
            chunkRadius: clampedR
          }
        },
        8000
      );
      const p = (res.payload || {}) as { message?: string; command?: string; lines?: string[] };
      setNotice(p.message || `${isEn ? 'Dispatched' : '已执行'}: ${p.command || ''}`);
      setCmdOutput(Array.isArray(p.lines) ? p.lines : []);
      setErr('');
      await loadOverview(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyAction(false);
    }
  }

  async function executePregenStop() {
    if (readOnly) return;
    setBusyAction(true);
    setConfirmAction(null);
    try {
      const res = await socket.request('ext.dh.pregen.stop', { payload: {} }, 8000);
      const p = (res.payload || {}) as { message?: string; command?: string; lines?: string[] };
      setNotice(p.message || `${isEn ? 'Dispatched' : '已执行'}: ${p.command || '/dh pregen stop'}`);
      setCmdOutput(Array.isArray(p.lines) ? p.lines : []);
      setErr('');
      await loadOverview(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyAction(false);
    }
  }

  async function applyConfigKey(key: string, value: string) {
    if (readOnly) return;
    setBusyAction(true);
    try {
      const res = await socket.request(
        'ext.dh.config.set',
        { payload: { key, value: value.trim() } },
        8000
      );
      const p = (res.payload || {}) as { message?: string; command?: string; lines?: string[] };
      setNotice(p.message || `${isEn ? 'Applied' : '已应用'}: ${p.command || key}`);
      setCmdOutput(Array.isArray(p.lines) ? p.lines : []);
      setErr('');
      await loadOverview(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setBusyAction(false);
    }
  }

  const filteredDims = useMemo(() => {
    const rows = sqlite?.dimensions || [];
    const q = dimFilter.trim().toLowerCase();
    return rows.filter((d) => {
      if (populatedOnly && !d.populated) return false;
      if (!q) return true;
      return (
        String(d.dim).includes(q) ||
        (d.name || '').toLowerCase().includes(q) ||
        (d.folder || '').toLowerCase().includes(q)
      );
    });
  }, [sqlite, dimFilter, populatedOnly]);

  const maxDimBytes = useMemo(() => {
    const rows = sqlite?.dimensions || [];
    return rows.reduce((m, r) => (r.totalBytes > m ? r.totalBytes : m), 1);
  }, [sqlite]);

  const clampedRadiusPreview = Math.max(8, Math.min(512, Math.round(Number(pregenRadius) || 64)));
  const pregenCmdPreview = `/dh pregen start ${pregenDim.trim() || '0'} ${Math.round(Number(pregenX) || 0)} ${Math.round(Number(pregenZ) || 0)} ${clampedRadiusPreview}`;

  return (
    <div>
      {/* Top Toolbar & Bridge Health Banner */}
      <div class="card" style="padding:12px 16px">
        <div class="row" style="justify-content:space-between;gap:10px">
          <div class="row" style="gap:8px">
            <Icon name="globe" size={16} />
            <strong style="font-size:1.05rem">
              {isEn ? 'Distant Horizons Server Ops & SQLite Diagnostics' : 'Distant Horizons 远景运维与 59 维 SQLite 诊断'}
            </strong>
            <span class={healthBadgeClass(overview?.healthStatus || 'SKIPPED')}>
              {overview?.healthStatus || (loadingOv ? '…' : 'N/A')}
            </span>
            {overview?.detectedVersion && (
              <span class="badge b-info mono-sm">v{overview.detectedVersion}</span>
            )}
            {readOnly && (
              <span class="badge b-warn">
                {isEn ? 'Browsing Mode (Read-Only)' : '浏览模式（仅只读）'}
              </span>
            )}
          </div>
          <div class="row" style="gap:8px">
            <label class="row" style="gap:5px;font-size:0.88rem;cursor:pointer">
              <input
                type="checkbox"
                checked={autoPoll}
                onChange={(e) => setAutoPoll((e.target as HTMLInputElement).checked)}
              />
              <span class="muted">{isEn ? 'Auto 5s' : '每 5 秒刷新'}</span>
            </label>
            <button
              class="btn btn-xs"
              disabled={loadingOv}
              onClick={() => loadOverview(false)}
            >
              <Icon name="refresh" size={13} /> {isEn ? 'Refresh Telemetry' : '刷新实时状态'}
            </button>
            <button
              class="btn btn-xs primary"
              disabled={loadingSql}
              onClick={() => loadSqlite(true)}
            >
              <Icon name="storage" size={13} /> {isEn ? 'Rescan SQLite' : '重扫 SQLite'}
            </button>
          </div>
        </div>
        {overview?.healthDetail && (
          <div class="muted mono-sm" style="margin-top:6px;font-size:0.85rem;word-break:break-word">
            {overview.healthDetail}
          </div>
        )}
      </div>

      {notice && (
        <div
          class="card"
          style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center"
        >
          <span style="color:var(--cyan);font-size:0.92rem">{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>×</button>
        </div>
      )}

      {err && (
        <div
          class="card"
          style="border-color:var(--red);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center"
        >
          <span style="font-size:0.92rem">{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>×</button>
        </div>
      )}

      {/* KPI Ribbon (5 Cards) */}
      <div
        class="gd-kpi-grid"
        style="grid-template-columns:repeat(auto-fit,minmax(185px,1fr));margin-bottom:12px"
      >
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Loaded Dimensions' : '已加载维度数'}</div>
          <div class="gd-kpi-big">
            {overview ? overview.world.loadedLevelCount : '—'}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:3px">
            {overview?.world.serverWorldLoaded
              ? (isEn ? 'DH ServerWorld Active' : 'DH 服务端世界已挂载')
              : (isEn ? 'ServerWorld Idle' : '服务端世界未就绪')}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Chunk Update Queue' : '区块更新队列'}</div>
          <div class="gd-kpi-big">
            {overview && overview.world.chunkUpdateQueuedCount >= 0
              ? overview.world.chunkUpdateQueuedCount.toLocaleString()
              : '—'}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:3px">
            WorldChunkUpdateManager
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Online Sync Players' : '在线同步玩家'}</div>
          <div class="gd-kpi-big">
            {overview
              ? `${overview.players.readyCount}/${overview.players.connectedCount}`
              : '—'}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:3px">
            {overview && overview.players.sharedBandwidthLimitKBps > 0
              ? `${isEn ? 'Share' : '均摊带宽'}: ${overview.players.sharedBandwidthLimitKBps} KB/s`
              : (isEn ? 'Ready / Connected' : '就绪 / 已连接')}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Pregen Status' : '预生成状态'}</div>
          <div class="gd-kpi-big" style="font-size:1.3rem">
            {overview?.pregen.running ? (
              <span class="c-warn">{isEn ? 'RUNNING' : '运行中'}</span>
            ) : (
              <span class="c-ok">{isEn ? 'IDLE' : '空闲'}</span>
            )}
          </div>
          <div
            class="muted"
            style="font-size:0.85rem;margin-top:3px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis"
            title={overview?.pregen.statusString || ''}
          >
            {overview?.pregen.statusString || '—'}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total SQLite Disk' : 'SQLite 总磁盘占用'}</div>
          <div class="gd-kpi-big" style="font-size:1.45rem">
            {sqlite ? fmtBytes(sqlite.totalBytes) : (loadingSql ? '…' : '—')}
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:3px">
            {sqlite
              ? (isEn
                ? `${sqlite.populatedCount}/${sqlite.dimensionCount} dims populated`
                : `${sqlite.populatedCount} / ${sqlite.dimensionCount} 维度有数据`)
              : (isEn ? 'Scanning…' : '等待扫描…')}
          </div>
        </div>
      </div>

      {/* ThreadPoolUtil Real-Time Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <h3 style="margin:0">
            {isEn ? 'Engine Thread Pools (ThreadPoolUtil)' : '远景引擎线程池实时状态 (ThreadPoolUtil)'}
          </h3>
          {overview?.sampledAt ? (
            <span class="muted mono-sm" style="font-size:0.85rem">
              {isEn ? 'Sampled' : '采样时间'}: {fmtTime(overview.sampledAt)}
            </span>
          ) : null}
        </div>
        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>{isEn ? 'Pool' : '线程池'}</th>
                <th>{isEn ? 'Status' : '状态'}</th>
                <th>{isEn ? 'Active / Pool' : '活跃 / 池大小'}</th>
                <th>{isEn ? 'Queued Tasks' : '队列积压'}</th>
                <th>{isEn ? 'Avg Time (ms)' : '平均耗时'}</th>
                <th>{isEn ? 'Completed' : '已完成任务'}</th>
              </tr>
            </thead>
            <tbody>
              {(overview?.threadPools || []).length === 0 ? (
                <tr>
                  <td colSpan={6} class="muted" style="text-align:center;padding:16px">
                    {loadingOv
                      ? (isEn ? 'Probing ThreadPoolUtil…' : '正在读取 ThreadPoolUtil 线程池…')
                      : (isEn ? 'No thread pool telemetry available.' : '暂无线程池遥测数据。')}
                  </td>
                </tr>
              ) : (
                (overview?.threadPools || []).map((tp) => (
                  <tr key={tp.id}>
                    <td>
                      <strong>{isEn ? tp.name : (POOL_LABELS_ZH[tp.id] || tp.name)}</strong>{' '}
                      <code class="muted" style="font-size:0.85rem">{tp.id}</code>
                    </td>
                    <td>
                      {!tp.available ? (
                        <span class="badge">{isEn ? 'N/A' : '未就绪'}</span>
                      ) : tp.shutdown ? (
                        <span class="badge b-err">{isEn ? 'Shutdown' : '已停止'}</span>
                      ) : tp.activeThreads > 0 ? (
                        <span class="badge b-info">{isEn ? 'Busy' : '繁忙'}</span>
                      ) : (
                        <span class="badge b-ok">{isEn ? 'Ready' : '就绪'}</span>
                      )}
                    </td>
                    <td class="mono-sm">
                      {tp.activeThreads} / {tp.poolSize}
                      {tp.maxPoolSize > tp.poolSize ? ` (max ${tp.maxPoolSize})` : ''}
                    </td>
                    <td>
                      <span class={queuePillClass(tp.queueSize)}>
                        {tp.queueSize.toLocaleString()}
                      </span>
                    </td>
                    <td class="mono-sm">
                      {tp.avgRunTimeMs !== null && tp.avgRunTimeMs !== undefined
                        ? `${tp.avgRunTimeMs.toFixed(2)} ms`
                        : '—'}
                    </td>
                    <td class="mono-sm">{tp.completedTasks.toLocaleString()}</td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* Online Player LOD Sync Table */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <h3 style="margin:0">
            {isEn ? 'Online Player LOD Sync (ServerPlayerStateManager)' : '在线玩家远景 LOD 同步状态'}
          </h3>
          <div class="row" style="gap:6px">
            <span class="badge b-info">
              {isEn ? 'Connected' : '已连接'}: {overview?.players.connectedCount ?? 0}
            </span>
            <span class="badge b-ok">
              {isEn ? 'Ready' : '已就绪'}: {overview?.players.readyCount ?? 0}
            </span>
            {overview && overview.players.sharedBandwidthLimitKBps > 0 && (
              <span class="badge">
                {isEn ? 'Shared BW' : '共享带宽'}: {overview.players.sharedBandwidthLimitKBps} KB/s
              </span>
            )}
          </div>
        </div>
        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>{isEn ? 'Player' : '玩家'}</th>
                <th>{isEn ? 'Dimension' : '所在维度'}</th>
                <th>{isEn ? 'Sync State' : '同步状态'}</th>
                <th>{isEn ? 'Transfer Queue' : '传输队列'}</th>
                <th>{isEn ? 'BW Limit' : '带宽上限'}</th>
                <th>{isEn ? 'LOD Radius' : '远景半径'}</th>
              </tr>
            </thead>
            <tbody>
              {(overview?.players.entries || []).length === 0 ? (
                <tr>
                  <td colSpan={6} class="muted" style="text-align:center;padding:14px">
                    {isEn
                      ? 'No Distant Horizons clients currently connected.'
                      : '当前无在线 Distant Horizons 同步玩家。'}
                  </td>
                </tr>
              ) : (
                (overview?.players.entries || []).map((pl, idx) => (
                  <tr key={`${pl.name}-${idx}`}>
                    <td><strong>{pl.name}</strong></td>
                    <td class="mono-sm">{pl.dimension || '—'}</td>
                    <td>
                      <span class={`badge ${pl.ready ? 'b-ok' : 'b-warn'}`}>
                        {pl.ready ? (isEn ? 'Ready' : '就绪') : (isEn ? 'Handshaking' : '握手中')}
                      </span>
                    </td>
                    <td>
                      <span class={queuePillClass(pl.transferQueueSize)}>
                        {pl.transferQueueSize}
                      </span>
                    </td>
                    <td class="mono-sm">
                      {pl.bandwidthLimitKBps > 0 ? `${pl.bandwidthLimitKBps} KB/s` : '—'}
                    </td>
                    <td class="mono-sm">
                      {pl.renderDistance > 0 ? `${pl.renderDistance} chunks` : '—'}
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* Remote Pregen Controller + Safe Config Tuning Grid */}
      <div class="gd-settings-grid" style="margin-bottom:12px">
        {/* Remote Pregen Controller */}
        <div class="card" style="margin-bottom:0">
          <h3>{isEn ? 'Remote Pregen Controller (OP)' : '远程远景预生成控制器（OP）'}</h3>
          <p class="muted" style="margin:0 0 10px;font-size:0.88rem">
            {isEn
              ? 'Executes validated /dh pregen start or stop on server main thread with audit logging. Chunk radius is safely clamped to 8..512.'
              : '在主线程执行受控校验的 /dh pregen start / stop 并写入审计日志。区块半径强制钳位在 8..512 范围内。'}
          </p>

          <div class="row" style="gap:8px;align-items:flex-end;margin-bottom:10px">
            <div class="field" style="margin:0;width:96px">
              <label class="muted" style="font-size:0.86rem">{isEn ? 'Dim ID' : '维度 ID'}</label>
              <input
                type="text"
                value={pregenDim}
                disabled={readOnly || busyAction}
                onInput={(e) => setPregenDim((e.target as HTMLInputElement).value)}
              />
            </div>
            <div class="field" style="margin:0;width:92px">
              <label class="muted" style="font-size:0.86rem">X</label>
              <input
                type="number"
                value={pregenX}
                disabled={readOnly || busyAction}
                onInput={(e) => setPregenX(Number((e.target as HTMLInputElement).value))}
              />
            </div>
            <div class="field" style="margin:0;width:92px">
              <label class="muted" style="font-size:0.86rem">Z</label>
              <input
                type="number"
                value={pregenZ}
                disabled={readOnly || busyAction}
                onInput={(e) => setPregenZ(Number((e.target as HTMLInputElement).value))}
              />
            </div>
            <div class="field" style="margin:0;width:128px">
              <label class="muted" style="font-size:0.86rem">
                {isEn ? 'Chunk Radius (8-512)' : '区块半径 (8-512)'}
              </label>
              <input
                type="number"
                min={8}
                max={512}
                value={pregenRadius}
                disabled={readOnly || busyAction}
                onInput={(e) => setPregenRadius(Number((e.target as HTMLInputElement).value))}
              />
            </div>
          </div>

          <div class="muted mono-sm" style="margin-bottom:10px;font-size:0.86rem">
            {isEn ? 'Command Preview' : '指令预览'}: <code>{pregenCmdPreview}</code>
          </div>

          <div class="row" style="gap:8px">
            <button
              class="btn primary"
              disabled={readOnly || busyAction}
              onClick={() => setConfirmAction('start')}
            >
              {isEn ? 'Start Pregen' : '启动预生成'}
            </button>
            <button
              class="btn danger"
              disabled={readOnly || busyAction}
              onClick={() => setConfirmAction('stop')}
            >
              {isEn ? 'Stop Pregen' : '停止预生成'}
            </button>
          </div>

          {/* Inline Secondary Confirmation Box */}
          {confirmAction && !readOnly && (
            <div
              style="margin-top:10px;padding:10px 12px;border:1px solid var(--amber);border-radius:4px;background:var(--slot-bg)"
            >
              <div style="font-weight:700;color:var(--amber);font-size:0.9rem;margin-bottom:6px">
                {confirmAction === 'start'
                  ? (isEn ? 'Confirm Remote Pregen Start' : '二次确认：启动远程远景预生成')
                  : (isEn ? 'Confirm Remote Pregen Stop' : '二次确认：停止当前远景预生成')}
              </div>
              <div class="mono-sm" style="margin-bottom:8px;font-size:0.86rem">
                <code>{confirmAction === 'start' ? pregenCmdPreview : '/dh pregen stop'}</code>
              </div>
              <div class="row" style="gap:8px">
                <button
                  class={`btn btn-xs ${confirmAction === 'stop' ? 'danger' : 'primary'}`}
                  disabled={busyAction}
                  onClick={() => (confirmAction === 'start' ? executePregenStart() : executePregenStop())}
                >
                  {isEn ? 'Confirm Execute' : '确认执行'}
                </button>
                <button
                  class="btn btn-xs"
                  disabled={busyAction}
                  onClick={() => setConfirmAction(null)}
                >
                  {isEn ? 'Cancel' : '取消'}
                </button>
              </div>
            </div>
          )}

          {cmdOutput.length > 0 && (
            <pre
              class="mono-sm"
              style="margin:10px 0 0;padding:8px 10px;background:var(--slot-bg);border-radius:3px;max-height:110px;overflow-y:auto;font-size:0.85rem"
            >
              {cmdOutput.join('\n')}
            </pre>
          )}
        </div>

        {/* Safe Config Allowlist Tuning Form */}
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:6px">
            <h3 style="margin:0">{isEn ? 'Safe Config Tuning (Allowlist)' : '安全参数热微调（严格白名单）'}</h3>
            <span class={`badge ${overview?.config?.found ? 'b-ok' : 'b-warn'}`}>
              {overview?.config?.found
                ? 'DistantHorizons.toml'
                : (isEn ? 'TOML Not Found' : '未找到 TOML')}
            </span>
          </div>
          <div class="row" style="gap:6px;margin-bottom:10px">
            <span class="badge">
              limitIfServerUnhealthy:{' '}
              {overview?.config?.limitIfServerUnhealthy === null || overview?.config?.limitIfServerUnhealthy === undefined
                ? '—'
                : String(overview.config.limitIfServerUnhealthy)}
            </span>
            <span class="muted" style="font-size:0.85rem">
              {isEn ? 'Only 5 validated keys permitted' : '仅放行 5 项安全键，写入审计日志'}
            </span>
          </div>

          <div style="display:flex;flex-direction:column;gap:8px">
            <div class="row" style="justify-content:space-between">
              <div style="min-width:170px">
                <div style="font-weight:600;font-size:0.9rem">numberOfThreads</div>
                <div class="muted" style="font-size:0.85rem">
                  {isEn ? 'Range 1..8 · Current' : '范围 1..8 · 当前'}: {String(overview?.config?.numberOfThreads ?? '—')}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <input
                  type="number"
                  min={1}
                  max={8}
                  style="width:100px"
                  value={cfgThreads}
                  disabled={readOnly || busyAction}
                  onInput={(e) => setCfgThreads((e.target as HTMLInputElement).value)}
                />
                <button
                  class="btn btn-xs primary"
                  disabled={readOnly || busyAction}
                  onClick={() => applyConfigKey('numberOfThreads', cfgThreads)}
                >
                  {isEn ? 'Apply' : '应用'}
                </button>
              </div>
            </div>

            <div class="row" style="justify-content:space-between">
              <div style="min-width:170px">
                <div style="font-weight:600;font-size:0.9rem">threadRunTimeRatio</div>
                <div class="muted" style="font-size:0.85rem">
                  {isEn ? 'Range 0.1..1.0 · Current' : '范围 0.1..1.0 · 当前'}: {String(overview?.config?.threadRunTimeRatio ?? '—')}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <input
                  type="number"
                  min={0.1}
                  max={1.0}
                  step={0.05}
                  style="width:100px"
                  value={cfgRatio}
                  disabled={readOnly || busyAction}
                  onInput={(e) => setCfgRatio((e.target as HTMLInputElement).value)}
                />
                <button
                  class="btn btn-xs primary"
                  disabled={readOnly || busyAction}
                  onClick={() => applyConfigKey('threadRunTimeRatio', cfgRatio)}
                >
                  {isEn ? 'Apply' : '应用'}
                </button>
              </div>
            </div>

            <div class="row" style="justify-content:space-between">
              <div style="min-width:170px">
                <div style="font-weight:600;font-size:0.9rem">playerBandwidthLimit</div>
                <div class="muted" style="font-size:0.85rem">
                  {isEn ? '50..5000 KB/s · Current' : '50..5000 KB/s · 当前'}: {String(overview?.config?.playerBandwidthLimit ?? '—')}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <input
                  type="number"
                  min={50}
                  max={5000}
                  style="width:100px"
                  value={cfgPlayerBw}
                  disabled={readOnly || busyAction}
                  onInput={(e) => setCfgPlayerBw((e.target as HTMLInputElement).value)}
                />
                <button
                  class="btn btn-xs primary"
                  disabled={readOnly || busyAction}
                  onClick={() => applyConfigKey('playerBandwidthLimit', cfgPlayerBw)}
                >
                  {isEn ? 'Apply' : '应用'}
                </button>
              </div>
            </div>

            <div class="row" style="justify-content:space-between">
              <div style="min-width:170px">
                <div style="font-weight:600;font-size:0.9rem">globalBandwidthLimit</div>
                <div class="muted" style="font-size:0.85rem">
                  {isEn ? '0..50000 KB/s · Current' : '0..50000 KB/s · 当前'}: {String(overview?.config?.globalBandwidthLimit ?? '—')}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <input
                  type="number"
                  min={0}
                  max={50000}
                  style="width:100px"
                  value={cfgGlobalBw}
                  disabled={readOnly || busyAction}
                  onInput={(e) => setCfgGlobalBw((e.target as HTMLInputElement).value)}
                />
                <button
                  class="btn btn-xs primary"
                  disabled={readOnly || busyAction}
                  onClick={() => applyConfigKey('globalBandwidthLimit', cfgGlobalBw)}
                >
                  {isEn ? 'Apply' : '应用'}
                </button>
              </div>
            </div>

            <div class="row" style="justify-content:space-between">
              <div style="min-width:170px">
                <div style="font-weight:600;font-size:0.9rem">generatorPlan</div>
                <div class="muted" style="font-size:0.85rem">
                  {isEn ? 'Current' : '当前'}: {String(overview?.config?.generatorPlan ?? '—')}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <select
                  style="width:155px"
                  value={cfgGenPlan}
                  disabled={readOnly || busyAction}
                  onChange={(e) => setCfgGenPlan((e.target as HTMLSelectElement).value)}
                >
                  {GENERATOR_PLANS.map((plan) => (
                    <option key={plan} value={plan}>{plan}</option>
                  ))}
                </select>
                <button
                  class="btn btn-xs primary"
                  disabled={readOnly || busyAction}
                  onClick={() => applyConfigKey('generatorPlan', cfgGenPlan)}
                >
                  {isEn ? 'Apply' : '应用'}
                </button>
              </div>
            </div>
          </div>
        </div>
      </div>

      {/* 59-Dim SQLite Disk & Coverage Leaderboard */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px;gap:8px">
          <div>
            <h3 style="margin:0">
              {isEn ? '59-Dimension SQLite Disk & Coverage Leaderboard' : '59 维度 SQLite 磁盘占用与覆盖率排行榜'}
            </h3>
            <div class="row" style="gap:6px;margin-top:4px">
              <span class="badge b-info">
                {isEn ? 'Total' : '总占用'}: {sqlite ? fmtBytes(sqlite.totalBytes) : '—'}
              </span>
              <span class="badge">
                FullData: {sqlite ? fmtCount(sqlite.totalFullDataRows) : '—'}
              </span>
              <span class="badge">
                ChunkHash: {sqlite ? fmtCount(sqlite.totalChunkHashRows) : '—'}
              </span>
              <span class={`badge ${sqlite?.jdbcAvailable ? 'b-ok' : 'b-warn'}`}>
                {sqlite?.jdbcAvailable
                  ? (isEn ? 'JDBC Read-Only Active' : 'JDBC 只读探测正常')
                  : (isEn ? 'Disk-Only Mode' : '纯磁盘统计模式')}
              </span>
              {sqlite?.jdbcTimeBudgetReached && (
                <span class="badge b-warn">
                  {isEn ? '2s Guard Reached (Top Dims Inspected)' : '触发 2 秒保护（已优先探测最大维度）'}
                </span>
              )}
              {sqlite && (
                <span class="muted mono-sm" style="font-size:0.85rem">
                  {sqlite.cached ? (isEn ? 'Cached 30s' : '30 秒缓存') : `${sqlite.scanDurationMs} ms`}
                </span>
              )}
            </div>
          </div>
          <div class="row" style="gap:8px">
            <label class="row" style="gap:5px;font-size:0.86rem;cursor:pointer">
              <input
                type="checkbox"
                checked={populatedOnly}
                onChange={(e) => setPopulatedOnly((e.target as HTMLInputElement).checked)}
              />
              <span class="muted">{isEn ? 'Populated Only' : '仅看有数据维度'}</span>
            </label>
            <input
              type="text"
              style="width:190px"
              placeholder={isEn ? 'Filter dim ID / name…' : '筛选维度 ID / 名称…'}
              value={dimFilter}
              onInput={(e) => setDimFilter((e.target as HTMLInputElement).value)}
            />
          </div>
        </div>

        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>#</th>
                <th>{isEn ? 'Dimension' : '维度'}</th>
                <th>SQLite</th>
                <th>WAL</th>
                <th>{isEn ? 'Total Size' : '总计占用'}</th>
                <th>FullData</th>
                <th>ChunkHash</th>
                <th>{isEn ? 'Beacons' : '信标'}</th>
                <th>{isEn ? 'Updated' : '最后更新'}</th>
              </tr>
            </thead>
            <tbody>
              {filteredDims.length === 0 ? (
                <tr>
                  <td colSpan={9} class="muted" style="text-align:center;padding:18px">
                    {loadingSql
                      ? (isEn ? 'Scanning world directories asynchronously…' : '正在异步扫描世界目录中的 DistantHorizons.sqlite…')
                      : (isEn ? 'No DistantHorizons.sqlite files found.' : '未发现匹配的 DistantHorizons.sqlite 数据库文件。')}
                  </td>
                </tr>
              ) : (
                filteredDims.map((d, idx) => {
                  const pct = Math.max(2, Math.min(100, Math.round((d.totalBytes / maxDimBytes) * 100)));
                  return (
                    <tr key={`${d.folder}-${idx}`}>
                      <td class="mono-sm muted">{idx + 1}</td>
                      <td>
                        <div>
                          <strong>{(d.name || d.folder).replace(/§[0-9a-fk-or]/gi, '')}</strong>{' '}
                          {d.hasDimId && (
                            <span class="badge" style="margin-left:4px">DIM {d.dim}</span>
                          )}
                        </div>
                        <div class="muted mono-sm" style="font-size:0.85rem">{d.folder}</div>
                      </td>
                      <td class="mono-sm">{fmtBytes(d.sqliteBytes)}</td>
                      <td class="mono-sm muted">{d.walBytes > 0 ? fmtBytes(d.walBytes) : '—'}</td>
                      <td style="min-width:140px">
                        <div class="mono-sm" style="font-weight:700">{fmtBytes(d.totalBytes)}</div>
                        <div class="ae-progress-track" style="height:5px;margin-top:4px">
                          <div class="ae-progress-fill" style={`width:${d.totalBytes > 0 ? pct : 0}%`} />
                        </div>
                      </td>
                      <td class="mono-sm">{fmtCount(d.fullDataRows)}</td>
                      <td class="mono-sm">{fmtCount(d.chunkHashRows)}</td>
                      <td class="mono-sm">{d.beaconCount > 0 ? d.beaconCount : '—'}</td>
                      <td class="mono-sm muted">{fmtTime(d.lastModifiedMs)}</td>
                    </tr>
                  );
                })
              )}
            </tbody>
          </table>
        </div>
      </div>

      {/* BeaconBeam Coordinates with One-Click 3D RTS Focus */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <h3 style="margin:0">
            {isEn ? 'Discovered Beacon Beams (SQLite BeaconBeam)' : '远景信标光束坐标（SQLite BeaconBeam）'}
          </h3>
          <span class="badge b-info">
            {sqlite?.totalBeaconCount ?? 0} {isEn ? 'beacons' : '座信标'}
          </span>
        </div>

        {(sqlite?.beacons || []).length === 0 ? (
          <div class="muted" style="font-size:0.9rem">
            {isEn
              ? 'No beacon coordinates extracted yet (requires dh_sqlite.JDBC read-only inspection and placed beacons).'
              : '暂未检索到信标坐标（需要 dh_sqlite.JDBC 只读探测且世界内存在已加载的远景信标）。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Color' : '光束颜色'}</th>
                  <th>{isEn ? 'Dimension' : '维度'}</th>
                  <th>{isEn ? 'Coordinates' : '坐标 (X, Y, Z)'}</th>
                  <th>{isEn ? 'Action' : '定位'}</th>
                </tr>
              </thead>
              <tbody>
                {(sqlite?.beacons || []).map((b, idx) => (
                  <tr key={`${b.dim}-${b.x}-${b.y}-${b.z}-${idx}`}>
                    <td>
                      <div class="row" style="gap:6px">
                        <span
                          class="gd-swatch"
                          style={`background:${b.colorHex};width:14px;height:14px`}
                        />
                        <code class="mono-sm">{b.colorHex}</code>
                      </div>
                    </td>
                    <td>
                      <strong>{(b.dimName || `DIM ${b.dim}`).replace(/§[0-9a-fk-or]/gi, '')}</strong>{' '}
                      <span class="badge">DIM {b.dim}</span>
                    </td>
                    <td class="mono-sm c-cyan">
                      ({b.x}, {b.y}, {b.z})
                    </td>
                    <td>
                      {onFocusInRts ? (
                        <button
                          class="btn btn-xs primary"
                          onClick={() =>
                            onFocusInRts({
                              dim: b.dim,
                              x: b.x,
                              y: b.y,
                              z: b.z,
                              label: `${isEn ? 'DH Beacon' : '远景信标'} (${b.x}, ${b.y}, ${b.z})`
                            })
                          }
                        >
                          🎯 {isEn ? '3D Focus' : '3D 定位'}
                        </button>
                      ) : (
                        <span class="muted" style="font-size:0.85rem">—</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </div>
  );
}
