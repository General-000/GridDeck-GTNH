import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps, UiLang } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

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

function formatBig(val: number): string {
  if (!Number.isFinite(val)) return '0';
  const abs = Math.abs(val);
  if (abs >= 1e15) return `${(val / 1e15).toFixed(2)}P`;
  if (abs >= 1e12) return `${(val / 1e12).toFixed(2)}T`;
  if (abs >= 1e9) return `${(val / 1e9).toFixed(2)}B`;
  if (abs >= 1e6) return `${(val / 1e6).toFixed(2)}M`;
  if (abs >= 1e4) return `${(val / 1e3).toFixed(1)}K`;
  return Math.trunc(val).toLocaleString();
}

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  if (bytes >= 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${Math.trunc(bytes)} B`;
}

function shortUuid(uuid: string): string {
  if (!uuid || uuid.length <= 16) return uuid || '—';
  return `${uuid.slice(0, 8)}…${uuid.slice(-6)}`;
}

// ============================================================================
// 1. PatternGenSubTab — for AePatternWorkbenchPanel
// ============================================================================

interface RecipeMapEntry {
  name: string;
  recipeCount: number;
}

interface VirtualPatternEntry {
  index: number;
  name: string;
  recipeMap: string;
  outputCount: number;
}

interface PatternGenState {
  available: boolean;
  caching: boolean;
  maxGenerateLimit: number;
  statistics: Record<string, unknown>;
  recipeMaps: RecipeMapEntry[];
  playerUuid: string;
  storageSummary: Record<string, unknown>;
  page: number;
  pageSize: number;
  patterns: VirtualPatternEntry[];
}

export function PatternGenSubTab({
  lang,
  browsingMode,
  isGuest
}: {
  lang?: UiLang;
  browsingMode?: boolean;
  isGuest?: boolean;
}) {
  const isEn = lang === 'en';
  const canWrite = !isGuest && !browsingMode;

  const [state, setState] = useState<PatternGenState | null>(null);
  const [page, setPage] = useState(1);
  const [loading, setLoading] = useState(false);
  const [generating, setGenerating] = useState(false);
  const [selectedMap, setSelectedMap] = useState('');
  const [customMap, setCustomMap] = useState('');
  const [filterQuery, setFilterQuery] = useState('');
  const [limit, setLimit] = useState(16);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function loadStatus(targetPage = page) {
    setLoading(true);
    try {
      const res = await socket.request(
        'ext.storage_plus.patterngen.status',
        { payload: { page: targetPage, pageSize: 36 } },
        8000
      );
      const p = asRec(res.payload);
      const maps: RecipeMapEntry[] = asArr(p.recipeMaps).map((m) => {
        const r = asRec(m);
        return { name: asStr(r.name), recipeCount: asNum(r.recipeCount, -1) };
      }).filter((m) => m.name);
      const patterns: VirtualPatternEntry[] = asArr(p.patterns).map((it, idx) => {
        const r = asRec(it);
        return {
          index: asNum(r.index, (targetPage - 1) * 36 + idx),
          name: asStr(r.name, 'Pattern'),
          recipeMap: asStr(r.recipeMap),
          outputCount: asNum(r.outputCount, 1)
        };
      });
      const parsed: PatternGenState = {
        available: Boolean(p.available),
        caching: Boolean(p.caching),
        maxGenerateLimit: asNum(p.maxGenerateLimit, 64),
        statistics: asRec(p.statistics),
        recipeMaps: maps,
        playerUuid: asStr(p.playerUuid),
        storageSummary: asRec(p.storageSummary),
        page: asNum(p.page, targetPage),
        pageSize: asNum(p.pageSize, 36),
        patterns
      };
      setState(parsed);
      if (maps.length > 0 && !selectedMap) {
        setSelectedMap(maps[0].name);
      }
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    loadStatus(page);
  }, [page]);

  async function triggerGenerate() {
    const targetMap = (selectedMap || customMap).trim();
    if (!canWrite || !targetMap) return;
    const clamped = Math.max(1, Math.min(state?.maxGenerateLimit || 64, Math.trunc(limit) || 16));
    setGenerating(true);
    setErr('');
    setNotice('');
    try {
      const res = await socket.request(
        'ext.storage_plus.patterngen.generate',
        { payload: { recipeMap: targetMap, query: filterQuery.trim(), limit: clamped } },
        12000
      );
      const p = asRec(res.payload);
      const msg = asStr(p.message);
      if (p.ok) {
        setNotice(
          msg ||
            (isEn
              ? `Batch generated ${asNum(p.generated, 0)} patterns for ${targetMap} (limit ${clamped}).`
              : `已为 ${targetMap} 批量生成 ${asNum(p.generated, 0)} 张样板（安全上限 ${clamped}）。`)
        );
        loadStatus(page);
      } else {
        setErr(msg || (isEn ? 'Batch pattern generation failed.' : '批量样板生成未成功。'));
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setGenerating(false);
    }
  }

  const statEntries = useMemo(() => Object.entries(state?.statistics || {}), [state]);
  const summaryEntries = useMemo(() => Object.entries(state?.storageSummary || {}), [state]);

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div>
          <h3 style="margin:0">
            <Icon name="patterns" size={16} />{' '}
            {isEn ? 'AE2PatternGen — Recipe Cache & Virtual Pattern HDD' : 'AE2PatternGen — 配方缓存与虚拟样板硬盘'}
          </h3>
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'Inspect cached recipe maps, per-player virtual pattern storage, and trigger bounded batch generation (max 64/req).'
              : '查看服务端配方缓存状态、玩家虚拟样板硬盘，并安全触发批量样板生成（单次硬上限 64 张）。'}
          </div>
        </div>
        <div class="row">
          {state && (
            <span class={`badge ${!state.available ? '' : state.caching ? 'b-warn' : 'b-ok'}`}>
              {!state.available
                ? isEn ? 'Not Loaded' : '未加载'
                : state.caching
                  ? isEn ? 'Caching…' : '正在构建缓存…'
                  : isEn ? 'Cache Ready' : '缓存就绪'}
            </span>
          )}
          <button class="btn btn-xs primary" disabled={loading} onClick={() => loadStatus(page)}>
            <Icon name="refresh" size={13} />
            <span>{loading ? (isEn ? 'Loading…' : '刷新中…') : isEn ? 'Refresh' : '刷新'}</span>
          </button>
        </div>
      </div>

      {err && (
        <div style="border:1px solid var(--red);color:var(--red);padding:7px 10px;border-radius:3px;margin-bottom:10px;font-size:0.88rem">
          {err}
        </div>
      )}
      {notice && (
        <div style="border:1px solid var(--green);color:var(--green);padding:7px 10px;border-radius:3px;margin-bottom:10px;font-size:0.88rem">
          {notice}
        </div>
      )}

      {/* Cache Statistics & Virtual HDD Summary */}
      {(statEntries.length > 0 || summaryEntries.length > 0) && (
        <div class="row" style="margin-bottom:12px;gap:6px">
          {statEntries.map(([k, v]) => (
            <span key={`st-${k}`} class="badge b-info">
              {k}: {String(v)}
            </span>
          ))}
          {summaryEntries
            .filter(([, v]) => v !== null && v !== undefined && String(v).trim() !== '')
            .map(([k, v]) => (
              <span key={`sm-${k}`} class="badge b-ok">
                HDD.{k}: {String(v)}
              </span>
            ))}
        </div>
      )}

      {/* Bounded Batch Generation Bar */}
      <div
        class="row"
        style="padding:10px 12px;background:var(--panel-alt);border:1px solid var(--border);border-radius:4px;margin-bottom:12px;gap:8px"
      >
        {state && state.recipeMaps.length > 0 ? (
          <select
            value={selectedMap}
            onChange={(e) => setSelectedMap((e.target as HTMLSelectElement).value)}
            style="min-width:210px;font-size:0.88rem"
          >
            {state.recipeMaps.map((m) => (
              <option key={m.name} value={m.name}>
                {m.name} {m.recipeCount >= 0 ? `(${m.recipeCount})` : ''}
              </option>
            ))}
          </select>
        ) : (
          <input
            type="text"
            value={customMap}
            onInput={(e) => setCustomMap((e.target as HTMLInputElement).value)}
            placeholder={isEn ? 'Recipe map ID (e.g. gt.recipe.assembler)' : '输入配方表 ID（如 gt.recipe.assembler）'}
            style="min-width:220px;font-size:0.88rem"
          />
        )}
        <input
          type="text"
          value={filterQuery}
          onInput={(e) => setFilterQuery((e.target as HTMLInputElement).value)}
          placeholder={isEn ? 'Optional item filter…' : '可选输出关键字过滤…'}
          style="min-width:170px;font-size:0.88rem"
        />
        <label class="row" style="gap:4px;font-size:0.88rem">
          <span class="muted">{isEn ? 'Cap (≤64):' : '上限 (≤64):'}</span>
          <input
            type="number"
            min={1}
            max={64}
            value={limit}
            onInput={(e) => setLimit(Math.max(1, Math.min(64, Number((e.target as HTMLInputElement).value) || 1)))}
            style="width:72px;font-size:0.88rem"
          />
        </label>
        <button
          class="btn accent"
          disabled={!canWrite || generating || !state?.available || !(selectedMap || customMap).trim()}
          title={
            !canWrite
              ? isEn ? 'Read-only mode (guest or browsing)' : '只读模式（访客或浏览模式禁止生成）'
              : ''
          }
          onClick={triggerGenerate}
        >
          {generating
            ? isEn ? 'Generating…' : '正在生成…'
            : isEn ? 'Batch Generate (≤64)' : '批量生成样板 (≤64)'}
        </button>
      </div>

      {/* Virtual Pattern HDD Table */}
      <div class="row" style="justify-content:space-between;margin-bottom:8px">
        <div class="muted" style="font-size:0.88rem">
          {isEn ? 'Virtual Pattern HDD' : '玩家虚拟样板硬盘'}
          {state?.playerUuid ? ` · ${shortUuid(state.playerUuid)}` : ''}
        </div>
        <div class="row" style="gap:6px">
          <button class="btn btn-xs" disabled={loading || page <= 1} onClick={() => setPage((p) => Math.max(1, p - 1))}>
            {isEn ? 'Prev' : '上一页'}
          </button>
          <span class="mono-sm">
            {isEn ? `Page ${page}` : `第 ${page} 页`}
          </span>
          <button
            class="btn btn-xs"
            disabled={loading || !state || state.patterns.length < state.pageSize}
            onClick={() => setPage((p) => p + 1)}
          >
            {isEn ? 'Next' : '下一页'}
          </button>
        </div>
      </div>

      {!state || state.patterns.length === 0 ? (
        <div class="muted" style="padding:18px;text-align:center;font-size:0.88rem">
          {!state?.available
            ? isEn ? 'AE2PatternGen mod is not loaded.' : '服务端未加载 AE2PatternGen 模组。'
            : isEn ? 'No virtual patterns on this page.' : '当前页暂无虚拟样板记录。'}
        </div>
      ) : (
        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>#</th>
                <th>{isEn ? 'Pattern Output' : '样板产出'}</th>
                <th>{isEn ? 'Recipe Map' : '来源配方表'}</th>
                <th>{isEn ? 'Count' : '数量'}</th>
              </tr>
            </thead>
            <tbody>
              {state.patterns.map((pt) => (
                <tr key={pt.index}>
                  <td class="mono-sm muted">{pt.index + 1}</td>
                  <td style="font-weight:600">{pt.name}</td>
                  <td class="mono-sm">{pt.recipeMap || '—'}</td>
                  <td class="mono-sm c-cyan">×{pt.outputCount}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}

// ============================================================================
// 2. InfinityCellAuditCard — for AeTopologyPanel / AeTerminalPanel
// ============================================================================

interface InfinityCellRecord {
  uuid: string;
  itemTypes: number;
  fluidTypes: number;
  essentiaTypes: number;
  euTypes: number;
  itemUnits: number;
  fluidUnits: number;
  essentiaUnits: number;
  euUnits: number;
  fileBytes: number;
  mounted: boolean;
}

interface Ae2ThingDiskRecord {
  uuid: string;
  channel: string;
  itemCount: number;
  fluidCount: number;
  linkedGrids: number;
}

interface InfinityAuditState {
  infinityAvailable: boolean;
  ae2ThingAvailable: boolean;
  mountedCount: number;
  orphanCount: number;
  totalFileBytes: number;
  infinityCells: InfinityCellRecord[];
  ae2ThingDisks: Ae2ThingDiskRecord[];
  ae2ThingGridCount: number;
}

export function InfinityCellAuditCard({ lang }: { lang?: UiLang }) {
  const isEn = lang === 'en';
  const [data, setData] = useState<InfinityAuditState | null>(null);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [onlyOrphans, setOnlyOrphans] = useState(false);
  const [uuidFilter, setUuidFilter] = useState('');

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.storage_plus.infinity', { payload: {} }, 8000);
      const p = asRec(res.payload);
      setData({
        infinityAvailable: Boolean(p.infinityAvailable),
        ae2ThingAvailable: Boolean(p.ae2ThingAvailable),
        mountedCount: asNum(p.mountedCount, 0),
        orphanCount: asNum(p.orphanCount, 0),
        totalFileBytes: asNum(p.totalFileBytes, 0),
        infinityCells: asArr(p.infinityCells).map((it) => {
          const r = asRec(it);
          return {
            uuid: asStr(r.uuid),
            itemTypes: asNum(r.itemTypes, 0),
            fluidTypes: asNum(r.fluidTypes, 0),
            essentiaTypes: asNum(r.essentiaTypes, 0),
            euTypes: asNum(r.euTypes, 0),
            itemUnits: asNum(r.itemUnits, 0),
            fluidUnits: asNum(r.fluidUnits, 0),
            essentiaUnits: asNum(r.essentiaUnits, 0),
            euUnits: asNum(r.euUnits, 0),
            fileBytes: asNum(r.fileBytes, 0),
            mounted: Boolean(r.mounted)
          };
        }),
        ae2ThingDisks: asArr(p.ae2ThingDisks).map((it) => {
          const r = asRec(it);
          return {
            uuid: asStr(r.uuid),
            channel: asStr(r.channel, 'item'),
            itemCount: asNum(r.itemCount, 0),
            fluidCount: asNum(r.fluidCount, 0),
            linkedGrids: asNum(r.linkedGrids, 0)
          };
        }),
        ae2ThingGridCount: asNum(p.ae2ThingGridCount, 0)
      });
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, []);

  const filteredCells = useMemo(() => {
    if (!data) return [];
    const q = uuidFilter.trim().toLowerCase();
    return data.infinityCells.filter((c) => {
      if (onlyOrphans && c.mounted) return false;
      if (q && !c.uuid.toLowerCase().includes(q)) return false;
      return true;
    });
  }, [data, onlyOrphans, uuidFilter]);

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div>
          <h3 style="margin:0">
            <Icon name="storage" size={16} />{' '}
            {isEn ? 'Infinity Cells (4-Channel) & AE2thing Disk Audit' : '无限元件（四通道）与 AE2thing 磁盘审计'}
          </h3>
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'Audits Item / Fluid / Essentia / EU infinity cells, detects unmounted orphan .dat files, and lists AE2thing StorageManager disks.'
              : '审计物品 / 流体 / 源质 / EU 四通道无限元件、排查未挂载孤儿 .dat 存档文件，并汇总 AE2thing 磁盘与网络绑定。'}
          </div>
        </div>
        <div class="row">
          <input
            type="search"
            value={uuidFilter}
            onInput={(e) => setUuidFilter((e.target as HTMLInputElement).value)}
            placeholder={isEn ? 'Filter UUID…' : '筛选 UUID…'}
            style="width:155px;font-size:0.86rem"
          />
          <button
            class={`btn btn-xs ${onlyOrphans ? 'accent' : ''}`}
            onClick={() => setOnlyOrphans((v) => !v)}
          >
            {isEn ? 'Orphan .dat Only' : '仅看孤儿 .dat'}
          </button>
          <button class="btn btn-xs primary" disabled={loading} onClick={refresh}>
            <Icon name="refresh" size={13} />
            <span>{loading ? (isEn ? 'Auditing…' : '审计中…') : isEn ? 'Audit' : '重新审计'}</span>
          </button>
        </div>
      </div>

      {err && (
        <div style="border:1px solid var(--red);color:var(--red);padding:7px 10px;border-radius:3px;margin-bottom:10px;font-size:0.88rem">
          {err}
        </div>
      )}

      {/* KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Mounted Infinity Cells' : '已挂载无限元件'}</div>
          <div class="gd-kpi-val c-ok">{data?.mountedCount ?? 0}</div>
        </div>
        <div class="gd-kpi-card" style={(data?.orphanCount || 0) > 0 ? 'border-color:var(--amber)' : ''}>
          <div class="gd-kpi-label">{isEn ? 'Orphan .dat Files' : '孤儿 .dat 文件'}</div>
          <div class={`gd-kpi-val ${(data?.orphanCount || 0) > 0 ? 'c-warn' : ''}`}>{data?.orphanCount ?? 0}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total .dat Footprint' : '.dat 磁盘总占用'}</div>
          <div class="gd-kpi-val c-cyan">{formatBytes(data?.totalFileBytes ?? 0)}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'AE2thing Disks / Grids' : 'AE2thing 磁盘 / 网络'}</div>
          <div class="gd-kpi-val">
            {data?.ae2ThingDisks.length ?? 0}
            <span class="gd-kpi-unit">/ {data?.ae2ThingGridCount ?? 0}</span>
          </div>
        </div>
      </div>

      {/* AE2InfinityCell 4-Channel Table */}
      <div style="margin-bottom:12px">
        <div class="row" style="justify-content:space-between;margin-bottom:6px">
          <strong style="font-size:0.92rem">
            {isEn ? 'AE2InfinityCell 4-Channel Records' : 'AE2InfinityCell 四通道元件明细'}
          </strong>
          <span class="badge b-info">{filteredCells.length}</span>
        </div>
        {filteredCells.length === 0 ? (
          <div class="muted" style="padding:14px;text-align:center;font-size:0.88rem">
            {!data?.infinityAvailable
              ? isEn ? 'AE2InfinityCell not loaded.' : '未加载 AE2InfinityCell 模组。'
              : isEn ? 'No infinity cell records found.' : '暂无无限元件记录。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>UUID</th>
                  <th>{isEn ? 'Status' : '状态'}</th>
                  <th>{isEn ? 'Items (Types / Units)' : '物品 (种类 / 总量)'}</th>
                  <th>{isEn ? 'Fluids (Types / mB)' : '流体 (种类 / mB)'}</th>
                  <th>{isEn ? 'Essentia' : '源质'}</th>
                  <th>{isEn ? 'EU Energy' : 'EU 能源'}</th>
                  <th>{isEn ? '.dat Size' : '.dat 大小'}</th>
                </tr>
              </thead>
              <tbody>
                {filteredCells.map((c) => (
                  <tr key={c.uuid}>
                    <td class="mono-sm" title={c.uuid}>
                      {shortUuid(c.uuid)}
                    </td>
                    <td>
                      <span class={`badge ${c.mounted ? 'b-ok' : 'b-warn'}`}>
                        {c.mounted ? (isEn ? 'Mounted' : '已挂载') : isEn ? 'Orphan .dat' : '孤儿 .dat'}
                      </span>
                    </td>
                    <td class="mono-sm" title={c.itemUnits.toLocaleString()}>
                      {c.itemTypes} / <span class="c-cyan">{formatBig(c.itemUnits)}</span>
                    </td>
                    <td class="mono-sm" title={c.fluidUnits.toLocaleString()}>
                      {c.fluidTypes} / <span class="c-cyan">{formatBig(c.fluidUnits)}</span>
                    </td>
                    <td class="mono-sm" title={c.essentiaUnits.toLocaleString()}>
                      {c.essentiaTypes} / {formatBig(c.essentiaUnits)}
                    </td>
                    <td class="mono-sm" title={c.euUnits.toLocaleString()}>
                      {c.euTypes} / <span class="c-accent">{formatBig(c.euUnits)}</span>
                    </td>
                    <td class="mono-sm">{formatBytes(c.fileBytes)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* AE2thing StorageManager Disks Table */}
      {data && (data.ae2ThingAvailable || data.ae2ThingDisks.length > 0) && (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:6px">
            <strong style="font-size:0.92rem">
              {isEn ? 'AE2thing StorageManager Disks' : 'AE2thing 磁盘管理器 (StorageManager)'}
            </strong>
            <span class="badge">{data.ae2ThingDisks.length}</span>
          </div>
          {data.ae2ThingDisks.length === 0 ? (
            <div class="muted" style="padding:12px;text-align:center;font-size:0.88rem">
              {isEn ? 'No AE2thing disks registered.' : '当前未检测到 AE2thing 托管磁盘。'}
            </div>
          ) : (
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>UUID</th>
                    <th>{isEn ? 'Channel' : '存储通道'}</th>
                    <th>{isEn ? 'Items' : '物品数'}</th>
                    <th>{isEn ? 'Fluids' : '流体数'}</th>
                    <th>{isEn ? 'Linked Grids' : '关联网络数'}</th>
                  </tr>
                </thead>
                <tbody>
                  {data.ae2ThingDisks.map((dk) => (
                    <tr key={dk.uuid}>
                      <td class="mono-sm" title={dk.uuid}>
                        {shortUuid(dk.uuid)}
                      </td>
                      <td>
                        <span class="badge b-info">{dk.channel}</span>
                      </td>
                      <td class="mono-sm c-cyan">{formatBig(dk.itemCount)}</td>
                      <td class="mono-sm c-cyan">{formatBig(dk.fluidCount)}</td>
                      <td class="mono-sm">{dk.linkedGrids}</td>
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

// ============================================================================
// 3. AeAddonsTopologyCard — for AeTopologyPanel
// ============================================================================

interface CoordPoint {
  dim: number;
  x: number;
  y: number;
  z: number;
}

interface NetHubEntry {
  uuid: string;
  name: string;
  owner: string;
  overt: boolean;
  sendPos: CoordPoint | null;
  receivePos: CoordPoint | null;
  receiveCount: number;
}

interface PatternMappingEntry {
  recipeType: string;
  providerName: string;
}

interface WirelessDistributorEntry {
  dim: number;
  x: number;
  y: number;
  z: number;
  usedChannels: number;
  maxChannels: number;
  radius: number;
  powered: boolean;
  active: boolean;
  scanning: boolean;
  linkCount: number;
}

interface CraftingDebugEntry {
  timestamp: number;
  player: string;
  item: string;
  amount: number;
  cpuName: string;
  elapsedMs: number;
  status: string;
  summary: string;
}

interface WirelessAddonState {
  wtctAvailable: boolean;
  ae2ThingAvailable: boolean;
  netHubs: NetHubEntry[];
  patternMappings: PatternMappingEntry[];
  wirelessDistributors: WirelessDistributorEntry[];
  debugHistory: CraftingDebugEntry[];
}

type AddonSubTab = 'hubs' | 'distributors' | 'mappings' | 'debug';

function parseCoord(raw: unknown): CoordPoint | null {
  if (!raw || typeof raw !== 'object') return null;
  const r = asRec(raw);
  if (r.x === undefined || r.y === undefined || r.z === undefined) return null;
  return {
    dim: asNum(r.dim, 0),
    x: asNum(r.x, 0),
    y: asNum(r.y, 0),
    z: asNum(r.z, 0)
  };
}

export function AeAddonsTopologyCard({
  lang,
  onFocusInRts
}: {
  lang?: UiLang;
  onFocusInRts?: PanelProps['onFocusInRts'];
}) {
  const isEn = lang === 'en';
  const [subTab, setSubTab] = useState<AddonSubTab>('hubs');
  const [data, setData] = useState<WirelessAddonState | null>(null);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');
  const [mappingQuery, setMappingQuery] = useState('');

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.storage_plus.wireless', { payload: {} }, 8000);
      const p = asRec(res.payload);
      setData({
        wtctAvailable: Boolean(p.wtctAvailable),
        ae2ThingAvailable: Boolean(p.ae2ThingAvailable),
        netHubs: asArr(p.netHubs).map((it) => {
          const r = asRec(it);
          return {
            uuid: asStr(r.uuid),
            name: asStr(r.name, 'NetHub'),
            owner: asStr(r.owner),
            overt: Boolean(r.overt),
            sendPos: parseCoord(r.sendPos),
            receivePos: parseCoord(r.receivePos),
            receiveCount: asNum(r.receiveCount, 0)
          };
        }),
        patternMappings: asArr(p.patternMappings).map((it) => {
          const r = asRec(it);
          return {
            recipeType: asStr(r.recipeType),
            providerName: asStr(r.providerName)
          };
        }),
        wirelessDistributors: asArr(p.wirelessDistributors).map((it) => {
          const r = asRec(it);
          return {
            dim: asNum(r.dim, 0),
            x: asNum(r.x, 0),
            y: asNum(r.y, 0),
            z: asNum(r.z, 0),
            usedChannels: asNum(r.usedChannels, 0),
            maxChannels: asNum(r.maxChannels, 32),
            radius: asNum(r.radius, 0),
            powered: Boolean(r.powered),
            active: Boolean(r.active),
            scanning: Boolean(r.scanning),
            linkCount: asNum(r.linkCount, 0)
          };
        }),
        debugHistory: asArr(p.debugHistory).map((it) => {
          const r = asRec(it);
          return {
            timestamp: asNum(r.timestamp, 0),
            player: asStr(r.player),
            item: asStr(r.item),
            amount: asNum(r.amount, 0),
            cpuName: asStr(r.cpuName),
            elapsedMs: asNum(r.elapsedMs, 0),
            status: asStr(r.status, 'logged'),
            summary: asStr(r.summary)
          };
        })
      });
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, []);

  const filteredMappings = useMemo(() => {
    if (!data) return [];
    const q = mappingQuery.trim().toLowerCase();
    if (!q) return data.patternMappings;
    return data.patternMappings.filter(
      (m) => m.recipeType.toLowerCase().includes(q) || m.providerName.toLowerCase().includes(q)
    );
  }, [data, mappingQuery]);

  function renderCoordCell(pos: CoordPoint | null, label: string) {
    if (!pos) return <span class="muted">—</span>;
    return (
      <div class="row" style="gap:6px">
        <span class="mono-sm">
          D{pos.dim} ({pos.x}, {pos.y}, {pos.z})
        </span>
        {onFocusInRts && (
          <button
            class="btn btn-xs"
            onClick={() => onFocusInRts({ dim: pos.dim, x: pos.x, y: pos.y, z: pos.z, label })}
          >
            🎯
          </button>
        )}
      </div>
    );
  }

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div>
          <h3 style="margin:0">
            <Icon name="topology" size={16} />{' '}
            {isEn
              ? 'AE2 Addons Topology — WTCT NetHubs & AE2thing Wireless'
              : 'AE2 拓展拓扑 — WTCT 无线枢纽与 AE2thing 无线分配/调试'}
          </h3>
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'Wireless hub links, recipe-type pattern mappings, loaded Wireless Distributors, and recent AE2thing crafting debug logs.'
              : 'WTCT 无线网络枢纽、配方类型样板映射、已加载无线分配器频道与 AE2thing 合成调试历史。'}
          </div>
        </div>
        <button class="btn btn-xs primary" disabled={loading} onClick={refresh}>
          <Icon name="refresh" size={13} />
          <span>{loading ? (isEn ? 'Scanning…' : '扫描中…') : isEn ? 'Refresh' : '刷新'}</span>
        </button>
      </div>

      {err && (
        <div style="border:1px solid var(--red);color:var(--red);padding:7px 10px;border-radius:3px;margin-bottom:10px;font-size:0.88rem">
          {err}
        </div>
      )}

      {/* Sub-tabs */}
      <div class="gd-tabbar" style="margin-bottom:10px">
        <button class={`gd-tab ${subTab === 'hubs' ? 'active' : ''}`} onClick={() => setSubTab('hubs')}>
          {isEn ? 'WTCT NetHubs' : 'WTCT 无线枢纽'} ({data?.netHubs.length ?? 0})
        </button>
        <button class={`gd-tab ${subTab === 'distributors' ? 'active' : ''}`} onClick={() => setSubTab('distributors')}>
          {isEn ? 'Wireless Distributors' : '无线分配器'} ({data?.wirelessDistributors.length ?? 0})
        </button>
        <button class={`gd-tab ${subTab === 'mappings' ? 'active' : ''}`} onClick={() => setSubTab('mappings')}>
          {isEn ? 'Pattern Mappings' : '样板配方映射'} ({data?.patternMappings.length ?? 0})
        </button>
        <button class={`gd-tab ${subTab === 'debug' ? 'active' : ''}`} onClick={() => setSubTab('debug')}>
          {isEn ? 'Crafting Debug' : '合成调试日志'} ({data?.debugHistory.length ?? 0})
        </button>
      </div>

      {/* Sub-tab 1: WTCT NetHubs */}
      {subTab === 'hubs' && (
        !data || data.netHubs.length === 0 ? (
          <div class="muted" style="padding:16px;text-align:center;font-size:0.88rem">
            {!data?.wtctAvailable
              ? isEn ? 'WTCT mod is not loaded.' : '未加载 WTCT 模组。'
              : isEn ? 'No WTCT NetHub wireless networks found.' : '当前世界暂无 WTCT 无线枢纽网络。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Hub Name / UUID' : '枢纽名称 / UUID'}</th>
                  <th>{isEn ? 'Owner' : '所有者'}</th>
                  <th>{isEn ? 'Visibility' : '可见性'}</th>
                  <th>{isEn ? 'Sender Pos' : '发送端坐标'}</th>
                  <th>{isEn ? 'Receiver Pos' : '接收端坐标'}</th>
                </tr>
              </thead>
              <tbody>
                {data.netHubs.map((hub) => (
                  <tr key={hub.uuid || hub.name}>
                    <td>
                      <div style="font-weight:600">{hub.name}</div>
                      <div class="mono-sm muted" title={hub.uuid}>
                        {shortUuid(hub.uuid)}
                      </div>
                    </td>
                    <td>{hub.owner || '—'}</td>
                    <td>
                      <span class={`badge ${hub.overt ? 'b-ok' : 'b-info'}`}>
                        {hub.overt ? (isEn ? 'Public' : '公开') : isEn ? 'Private' : '私有'}
                      </span>
                    </td>
                    <td>{renderCoordCell(hub.sendPos, `WTCT Send: ${hub.name}`)}</td>
                    <td>
                      {renderCoordCell(hub.receivePos, `WTCT Recv: ${hub.name}`)}
                      {hub.receiveCount > 1 && (
                        <span class="muted" style="font-size:0.85rem">
                          {' '}
                          (+{hub.receiveCount - 1})
                        </span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )
      )}

      {/* Sub-tab 2: AE2thing Wireless Distributors */}
      {subTab === 'distributors' && (
        !data || data.wirelessDistributors.length === 0 ? (
          <div class="muted" style="padding:16px;text-align:center;font-size:0.88rem">
            {!data?.ae2ThingAvailable
              ? isEn ? 'AE2thing mod is not loaded.' : '未加载 AE2thing 模组。'
              : isEn ? 'No loaded Wireless Distributors found.' : '未检测到已加载的 AE2thing 无线分配器。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Coordinate' : '坐标'}</th>
                  <th>{isEn ? 'Channels' : '频道负载'}</th>
                  <th>{isEn ? 'Radius / Links' : '半径 / 连接数'}</th>
                  <th>{isEn ? 'Status' : '运行状态'}</th>
                  <th>{isEn ? 'Locate' : '定位'}</th>
                </tr>
              </thead>
              <tbody>
                {data.wirelessDistributors.map((wd) => (
                  <tr key={`${wd.dim}:${wd.x}:${wd.y}:${wd.z}`}>
                    <td class="mono-sm">
                      D{wd.dim} ({wd.x}, {wd.y}, {wd.z})
                    </td>
                    <td class="mono-sm c-cyan">
                      {wd.usedChannels} / {wd.maxChannels}
                    </td>
                    <td class="mono-sm">
                      R={wd.radius.toFixed(1)} · {wd.linkCount} {isEn ? 'links' : '连接'}
                    </td>
                    <td>
                      <div class="row" style="gap:4px">
                        <span class={`badge ${wd.powered ? 'b-ok' : 'b-err'}`}>
                          {wd.powered ? (isEn ? 'Powered' : '供电') : isEn ? 'Unpowered' : '无电'}
                        </span>
                        <span class={`badge ${wd.active ? 'b-info' : ''}`}>
                          {wd.active ? (isEn ? 'Active' : '在线') : isEn ? 'Idle' : '离线'}
                        </span>
                        {wd.scanning && <span class="badge b-warn">{isEn ? 'Scanning' : '扫描中'}</span>}
                      </div>
                    </td>
                    <td>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs"
                          onClick={() =>
                            onFocusInRts({
                              dim: wd.dim,
                              x: wd.x,
                              y: wd.y,
                              z: wd.z,
                              label: isEn
                                ? `Wireless Distributor (${wd.usedChannels}/${wd.maxChannels})`
                                : `无线分配器 (${wd.usedChannels}/${wd.maxChannels})`
                            })
                          }
                        >
                          🎯 {isEn ? '3D Locate' : '3D 定位'}
                        </button>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )
      )}

      {/* Sub-tab 3: Pattern Mappings */}
      {subTab === 'mappings' && (
        <div>
          <div class="row" style="margin-bottom:8px">
            <input
              type="search"
              value={mappingQuery}
              onInput={(e) => setMappingQuery((e.target as HTMLInputElement).value)}
              placeholder={isEn ? 'Search recipe type or provider…' : '搜索配方类型或目标样板供应器…'}
              style="min-width:240px;font-size:0.88rem"
            />
          </div>
          {filteredMappings.length === 0 ? (
            <div class="muted" style="padding:16px;text-align:center;font-size:0.88rem">
              {isEn ? 'No recipe-type pattern mappings found.' : '暂无配方类型到供应器的映射规则。'}
            </div>
          ) : (
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Recipe Type' : '配方类型'}</th>
                    <th>{isEn ? 'Target Provider Name' : '目标样板供应器名称'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredMappings.map((pm, idx) => (
                    <tr key={`${pm.recipeType}-${idx}`}>
                      <td class="mono-sm c-cyan">{pm.recipeType}</td>
                      <td style="font-weight:600">{pm.providerName || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {/* Sub-tab 4: AE2thing Crafting Debug History */}
      {subTab === 'debug' && (
        !data || data.debugHistory.length === 0 ? (
          <div class="muted" style="padding:16px;text-align:center;font-size:0.88rem">
            {isEn ? 'No recent AE2thing crafting debug records.' : '暂无最近的 AE2thing 合成调试记录。'}
          </div>
        ) : (
          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Time' : '时间'}</th>
                  <th>{isEn ? 'Player / CPU' : '玩家 / CPU'}</th>
                  <th>{isEn ? 'Target & Amount' : '目标与数量'}</th>
                  <th>{isEn ? 'Elapsed' : '耗时'}</th>
                  <th>{isEn ? 'Status / Summary' : '状态与摘要'}</th>
                </tr>
              </thead>
              <tbody>
                {data.debugHistory.map((ev, idx) => (
                  <tr key={idx}>
                    <td class="mono-sm muted">
                      {ev.timestamp > 0 ? new Date(ev.timestamp).toLocaleTimeString() : '—'}
                    </td>
                    <td class="mono-sm">
                      {ev.player || '—'}
                      {ev.cpuName ? ` · ${ev.cpuName}` : ''}
                    </td>
                    <td>
                      {ev.item ? `${ev.item} ×${formatBig(ev.amount)}` : '—'}
                    </td>
                    <td class="mono-sm">{ev.elapsedMs > 0 ? `${ev.elapsedMs} ms` : '—'}</td>
                    <td>
                      <span class="badge b-info" style="margin-right:6px">
                        {ev.status}
                      </span>
                      <span style="font-size:0.88rem">{ev.summary}</span>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )
      )}
    </div>
  );
}
