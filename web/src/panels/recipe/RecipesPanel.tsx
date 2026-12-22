import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';
import {
  clearAll,
  countLocalRecipes,
  getMeta,
  isIndexedDbSupported,
  normalizeCategories,
  normalizeRecipeEntry,
  putBatch,
  RecipeCategoryMeta,
  RecipeDbMeta,
  RecipeEntry,
  RecipeStack,
  searchLocal,
  setMeta
} from './recipeDb';

type LayoutMode = 'compact' | 'detailed' | 'grouped';
type MatchMode = 'all' | 'output' | 'input';

interface ServerRecipeMeta {
  revision: string;
  totalRecipes: number;
  totalChunks: number;
  chunkSize: number;
  categories: RecipeCategoryMeta[];
  builtAt: number;
  building: boolean;
  diskSizeBytes: number;
  status: string;
}

interface SyncProgress {
  active: boolean;
  currentChunk: number;
  totalChunks: number;
  syncedRecipes: number;
  totalRecipes: number;
  phase: string;
}

const GT_TIERS: Array<{ maxEut: number; name: string; color: string }> = [
  { maxEut: 8, name: 'ULV', color: '#94a3b8' },
  { maxEut: 32, name: 'LV', color: '#cbd5e1' },
  { maxEut: 128, name: 'MV', color: '#fb923c' },
  { maxEut: 512, name: 'HV', color: '#facc15' },
  { maxEut: 2048, name: 'EV', color: '#a855f7' },
  { maxEut: 8192, name: 'IV', color: '#38bdf8' },
  { maxEut: 32768, name: 'LuV', color: '#f472b6' },
  { maxEut: 131072, name: 'ZPM', color: '#22d3ee' },
  { maxEut: 524288, name: 'UV', color: '#34d399' },
  { maxEut: 2097152, name: 'UHV', color: '#f87171' },
  { maxEut: 8388608, name: 'UEV', color: '#c084fc' },
  { maxEut: 33554432, name: 'UIV', color: '#60a5fa' },
  { maxEut: 134217728, name: 'UMV', color: '#fbbf24' },
  { maxEut: 536870912, name: 'UXV', color: '#fb7185' },
  { maxEut: Number.POSITIVE_INFINITY, name: 'MAX', color: '#e879f9' }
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

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function parseServerMeta(raw: unknown): ServerRecipeMeta {
  const p = asRec(raw);
  const categories = normalizeCategories(p.categories ?? p.categoryCounts ?? p.maps);
  const totalRecipes = Math.max(0, asNum(p.totalRecipes ?? p.total ?? p.recipeCount, 0));
  const chunkSize = Math.max(1, asNum(p.chunkSize ?? p.pageSize, 400));
  const totalChunks = Math.max(
    0,
    asNum(p.totalChunks ?? p.chunkCount ?? p.chunks, totalRecipes > 0 ? Math.ceil(totalRecipes / chunkSize) : 0)
  );
  const status = asStr(p.status, totalRecipes > 0 ? 'ready' : 'empty');
  return {
    revision: asStr(p.revision ?? p.version ?? p.indexRevision ?? p.hash, ''),
    totalRecipes,
    totalChunks,
    chunkSize,
    categories,
    builtAt: asNum(p.builtAt ?? p.updatedAt ?? p.generatedAt, 0),
    building: asBool(p.building ?? p.indexing ?? p.rebuilding, status === 'building'),
    diskSizeBytes: Math.max(0, asNum(p.diskBytes ?? p.diskSizeBytes ?? p.cacheBytes ?? p.sizeBytes, 0)),
    status
  };
}

function getVoltageTier(eut: number): { name: string; color: string } | null {
  if (!eut || eut <= 0) return null;
  for (const t of GT_TIERS) {
    if (eut <= t.maxEut) return { name: t.name, color: t.color };
  }
  return { name: 'MAX', color: '#e879f9' };
}

function formatDuration(ticks: number, isEn: boolean): string {
  if (!ticks || ticks <= 0) return isEn ? 'Instant' : '瞬时';
  const sec = ticks / 20;
  if (sec < 60) {
    const s = sec >= 10 ? sec.toFixed(1) : sec.toFixed(2).replace(/\.?0+$/, '');
    return `${s}s (${ticks}t)`;
  }
  const min = Math.floor(sec / 60);
  const rem = Math.round(sec % 60);
  return `${min}m${rem}s (${ticks}t)`;
}

function formatBytes(b: number): string {
  if (!b || b <= 0) return '0 B';
  if (b >= 1_048_576) return `${(b / 1_048_576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${b} B`;
}

function formatTime(ts: number): string {
  if (!ts) return '—';
  try {
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
  } catch {
    return String(ts);
  }
}

function StackChip({
  stack,
  compact = false,
  isEn,
  onClick
}: {
  stack: RecipeStack;
  compact?: boolean;
  isEn: boolean;
  onClick?: (s: RecipeStack) => void;
}) {
  const [failed, setFailed] = useState(false);
  const isFluid = stack.stackType === 'fluid';
  const sz = compact ? 22 : 28;
  const qtyText =
    stack.count > 0
      ? isFluid
        ? formatCompactCount(stack.count, 'mB')
        : `×${formatCompactCount(stack.count)}`
      : isEn
        ? 'NC'
        : '不消耗';
  const exactTitle = `${stack.displayName}${stack.enName && stack.enName !== stack.displayName ? ` (${stack.enName})` : ''}\n${stack.key}\n${stack.count === 0 ? (isEn ? 'Not consumed (circuit/mold/catalyst)' : '不消耗（编程电路/模具/催化剂）') : formatExactCount(stack.count, stack.unit)}${stack.chance !== undefined ? `\n${isEn ? 'Chance' : '概率'}: ${stack.chance}%` : ''}`;

  return (
    <button
      type="button"
      title={exactTitle}
      onClick={() => onClick?.(stack)}
      style={`display:inline-flex;align-items:center;gap:5px;padding:${compact ? '2px 6px' : '4px 8px'};border-radius:7px;border:1px solid ${isFluid ? 'rgba(24,224,232,0.38)' : 'var(--border)'};background:${isFluid ? 'rgba(24,224,232,0.08)' : '#0a1220'};color:var(--text);cursor:pointer;max-width:${compact ? '170px' : '240px'};text-align:left;font-size:${compact ? '11.5px' : '12.5px'}`}
    >
      {stack.iconKey && !failed ? (
        <img
          src={`/api/assets/icons?key=${encodeURIComponent(stack.iconKey)}`}
          alt=""
          loading="lazy"
          style={`width:${sz}px;height:${sz}px;image-rendering:pixelated;flex-shrink:0`}
          onError={() => setFailed(true)}
        />
      ) : (
        <span
          class="ae-icon-fallback"
          style={`width:${sz}px;height:${sz}px;font-size:10px;background:${isFluid ? '#0e7490' : '#1e293b'};flex-shrink:0`}
        >
          {(stack.displayName || '?').slice(0, 2)}
        </span>
      )}
      <span style="min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1">
        {stack.displayName}
      </span>
      {qtyText && (
        <span class="mono-sm" style={`font-size:11px;font-weight:700;color:${isFluid ? 'var(--cyan)' : '#e2e8f0'};flex-shrink:0`}>
          {qtyText}
        </span>
      )}
      {stack.chance !== undefined && (
        <span class="badge b-warn" style="font-size:10px;padding:0 4px;flex-shrink:0">
          {stack.chance}%
        </span>
      )}
    </button>
  );
}

export default function RecipesPanel({ hello, lang, browsingMode, onNavigate }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const isOp = Boolean(hello?.user?.op || hello?.user?.role === 'OP');
  const isOwner = hello?.user?.role === 'OWNER' || isOp;
  const canRebuild = !isGuest && !browsingMode && (isOp || isOwner);
  const canClearServer = isOp && !browsingMode;

  const [serverMeta, setServerMeta] = useState<ServerRecipeMeta | null>(null);
  const [localMeta, setLocalMeta] = useState<RecipeDbMeta | null>(null);
  const [localCount, setLocalCount] = useState(0);
  const [metaLoading, setMetaLoading] = useState(false);

  // Sync progress state
  const [syncProg, setSyncProg] = useState<SyncProgress>({
    active: false,
    currentChunk: 0,
    totalChunks: 0,
    syncedRecipes: 0,
    totalRecipes: 0,
    phase: ''
  });
  const cancelSyncRef = useRef(false);

  // Search & view controls
  const [query, setQuery] = useState('');
  const [matchMode, setMatchMode] = useState<MatchMode>('all');
  const [selectedCats, setSelectedCats] = useState<string[]>([]);
  const [catFilterText, setCatFilterText] = useState('');
  const [showAllCats, setShowAllCats] = useState(false);
  const [layout, setLayout] = useState<LayoutMode>('detailed');
  const [pageSize, setPageSize] = useState(36);
  const [page, setPage] = useState(0);
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({});

  // Results
  const [results, setResults] = useState<RecipeEntry[]>([]);
  const [totalMatches, setTotalMatches] = useState(0);
  const [searchMs, setSearchMs] = useState(0);
  const [searching, setSearching] = useState(false);
  const [searchSource, setSearchSource] = useState<'local' | 'server'>('local');

  // Action feedback
  const [rebuilding, setRebuilding] = useState(false);
  const [clearingServer, setClearingServer] = useState(false);
  const [confirmClearServer, setConfirmClearServer] = useState(false);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  const hasLocalIndex = localCount > 0;
  const needsSync =
    Boolean(serverMeta && serverMeta.totalRecipes > 0) &&
    (!hasLocalIndex || (Boolean(serverMeta?.revision) && serverMeta?.revision !== localMeta?.revision));

  async function refreshMeta() {
    setMetaLoading(true);
    try {
      const [srvRes, locM, locC] = await Promise.all([
        socket.request('ext.recipe.meta', { payload: {} }, 8000).catch((e) => {
          setErr((e as Error).message);
          return null;
        }),
        getMeta().catch(() => null),
        countLocalRecipes().catch(() => 0)
      ]);
      if (srvRes) {
        setServerMeta(parseServerMeta(srvRes.payload));
        setErr('');
      }
      setLocalMeta(locM);
      setLocalCount(locC);
    } finally {
      setMetaLoading(false);
    }
  }

  useEffect(() => {
    refreshMeta();
  }, []);

  // Poll server meta automatically while server is rebuilding index
  useEffect(() => {
    if (!serverMeta?.building) return;
    const t = window.setInterval(() => {
      refreshMeta();
    }, 3000);
    return () => window.clearInterval(t);
  }, [serverMeta?.building]);

  // Execute search: prefer local IndexedDB when synced, otherwise fall back to ext.recipe.search
  useEffect(() => {
    let alive = true;
    const delay = hasLocalIndex ? 90 : 260;
    const timer = window.setTimeout(async () => {
      setSearching(true);
      try {
        if (hasLocalIndex) {
          const res = await searchLocal({
            query,
            categories: selectedCats,
            matchMode,
            limit: pageSize,
            offset: page * pageSize
          });
          if (!alive) return;
          setSearchSource('local');
          setResults(res.items);
          setTotalMatches(res.total);
          setSearchMs(res.elapsedMs);
        } else {
          const t0 = performance.now();
          const res = await socket.request(
            'ext.recipe.search',
            {
              payload: {
                query: query.trim(),
                categories: selectedCats,
                category: selectedCats.length === 1 ? selectedCats[0] : '',
                mode: matchMode,
                matchMode,
                limit: pageSize,
                offset: page * pageSize
              }
            },
            10000
          );
          if (!alive) return;
          const p = asRec(res.payload);
          const rawList = asArr(p.recipes ?? p.items ?? p.results ?? p.entries);
          const normalized = rawList.map((r, i) => normalizeRecipeEntry(r, `srv-${page}-${i}`));
          setSearchSource('server');
          setResults(normalized);
          setTotalMatches(asNum(p.total ?? p.totalMatches ?? p.count, normalized.length));
          setSearchMs(Math.round((performance.now() - t0) * 10) / 10);
        }
      } catch (e) {
        if (!alive) return;
        setResults([]);
        setTotalMatches(0);
        setErr((e as Error).message);
      } finally {
        if (alive) setSearching(false);
      }
    }, delay);

    return () => {
      alive = false;
      window.clearTimeout(timer);
    };
  }, [hasLocalIndex, localMeta?.syncedAt, query, selectedCats, matchMode, pageSize, page]);

  // Reset to page 0 on filter change
  useEffect(() => {
    setPage(0);
  }, [query, selectedCats, matchMode, pageSize]);

  async function handleSyncToBrowser() {
    if (!isIndexedDbSupported()) {
      setErr(isEn ? 'IndexedDB is unavailable in this browser context.' : '当前浏览器环境不支持 IndexedDB 本地存储。');
      return;
    }
    if (syncProg.active) return;

    cancelSyncRef.current = false;
    setErr('');
    setNotice('');
    setSyncProg({
      active: true,
      currentChunk: 0,
      totalChunks: 0,
      syncedRecipes: 0,
      totalRecipes: 0,
      phase: isEn ? 'Fetching server recipe metadata…' : '正在获取服务端配方元数据…'
    });

    try {
      const metaRes = await socket.request('ext.recipe.meta', { payload: {} }, 10000);
      const latestMeta = parseServerMeta(metaRes.payload);
      setServerMeta(latestMeta);

      if (latestMeta.totalRecipes === 0 || latestMeta.totalChunks === 0) {
        setSyncProg((p) => ({ ...p, active: false }));
        setNotice(
          isEn
            ? 'Server recipe index is empty. Ask OP/Owner to run "Rebuild Server Index" first.'
            : '服务端配方索引当前为空，请先由 OP/服主点击「服务端重建索引」。'
        );
        return;
      }

      setSyncProg({
        active: true,
        currentChunk: 0,
        totalChunks: latestMeta.totalChunks,
        syncedRecipes: 0,
        totalRecipes: latestMeta.totalRecipes,
        phase: isEn ? 'Clearing old local IndexedDB cache…' : '正在清理旧的本地 IndexedDB 缓存…'
      });
      await clearAll();

      let totalWritten = 0;
      const catCounts = new Map<string, { id: string; name: string; count: number }>();

      for (let i = 0; i < latestMeta.totalChunks; i++) {
        if (cancelSyncRef.current) {
          setNotice(
            isEn
              ? `Sync cancelled at chunk ${i}/${latestMeta.totalChunks} (${totalWritten} recipes kept locally).`
              : `已取消同步（进度 ${i}/${latestMeta.totalChunks} 块，保留已写入的 ${totalWritten} 条配方）。`
          );
          const partialCount = await countLocalRecipes();
          setLocalCount(partialCount);
          setSyncProg((p) => ({ ...p, active: false }));
          return;
        }

        setSyncProg({
          active: true,
          currentChunk: i + 1,
          totalChunks: latestMeta.totalChunks,
          syncedRecipes: totalWritten,
          totalRecipes: latestMeta.totalRecipes,
          phase: isEn
            ? `Downloading chunk ${i + 1} / ${latestMeta.totalChunks}…`
            : `正在同步第 ${i + 1} / ${latestMeta.totalChunks} 块配方…`
        });

        const chunkRes = await socket.request(
          'ext.recipe.chunk',
          {
            payload: {
              chunkIndex: i,
              index: i,
              chunk: i,
              revision: latestMeta.revision
            }
          },
          20000
        );
        const cp = asRec(chunkRes.payload);
        const rawRecipes = asArr(cp.recipes ?? cp.items ?? cp.entries ?? cp.data);
        const batch: RecipeEntry[] = rawRecipes.map((r, j) => normalizeRecipeEntry(r, `c${i}-${j}`));

        for (const rec of batch) {
          const prev = catCounts.get(rec.category);
          if (prev) {
            prev.count++;
          } else {
            catCounts.set(rec.category, { id: rec.category, name: rec.categoryName || rec.category, count: 1 });
          }
        }

        const written = await putBatch(batch);
        totalWritten += written;
      }

      const finalCategories: RecipeCategoryMeta[] =
        latestMeta.categories.length > 0
          ? latestMeta.categories
          : Array.from(catCounts.values()).sort((a, b) => b.count - a.count);

      const savedMeta: Omit<RecipeDbMeta, 'id'> = {
        revision: latestMeta.revision || `rev-${Date.now()}`,
        totalRecipes: totalWritten,
        totalChunks: latestMeta.totalChunks,
        chunkSize: latestMeta.chunkSize,
        categories: finalCategories,
        syncedAt: Date.now()
      };
      await setMeta(savedMeta);
      setLocalMeta({ id: 'current', ...savedMeta });
      setLocalCount(totalWritten);
      setNotice(
        isEn
          ? `Synced ${formatExactCount(totalWritten)} recipes (${latestMeta.totalChunks} chunks) to browser IndexedDB!`
          : `已成功同步 ${formatExactCount(totalWritten)} 条配方（${latestMeta.totalChunks} 块）至浏览器 IndexedDB！`
      );
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setSyncProg((p) => ({ ...p, active: false }));
    }
  }

  function handleCancelSync() {
    cancelSyncRef.current = true;
  }

  async function handleClearLocal() {
    try {
      await clearAll();
      setLocalMeta(null);
      setLocalCount(0);
      setNotice(isEn ? 'Cleared browser IndexedDB recipe cache.' : '已清空浏览器本地 IndexedDB 配方缓存。');
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  async function handleServerRebuild() {
    if (!canRebuild || rebuilding) return;
    setRebuilding(true);
    setErr('');
    try {
      const res = await socket.request('ext.recipe.rebuild', { payload: {} }, 30000);
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Server recipe index rebuild started/completed.' : '服务端配方索引重建已触发/完成。'));
      await refreshMeta();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setRebuilding(false);
    }
  }

  async function handleServerClear() {
    if (!canClearServer || clearingServer) return;
    setClearingServer(true);
    setErr('');
    try {
      const res = await socket.request('ext.recipe.clear', { payload: {} }, 10000);
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Server recipe disk cache cleared.' : '已清空服务端配方磁盘缓存。'));
      setConfirmClearServer(false);
      await refreshMeta();
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setClearingServer(false);
    }
  }

  function handleImportToPatternEditor(rec: RecipeEntry) {
    const catLower = `${rec.category} ${rec.categoryName}`.toLowerCase();
    const hasFluid =
      (rec.inputs || []).some((s) => s.stackType === 'fluid') ||
      (rec.outputs || []).some((s) => s.stackType === 'fluid');
    const isCraftingCat =
      catLower.includes('crafting') ||
      catLower.includes('workbench') ||
      catLower.includes('shaped') ||
      catLower.includes('shapeless') ||
      catLower.includes('工作台');
    const mode: 'crafting' | 'processing' = isCraftingCat && !hasFluid && (rec.inputs || []).length <= 9 ? 'crafting' : 'processing';

    const payload = {
      source: 'recipe',
      recipeId: rec.id,
      category: rec.category,
      categoryName: rec.categoryName,
      mode,
      eut: rec.eut,
      durationTicks: rec.durationTicks,
      inputs: (rec.inputs || []).map((s, idx) => ({
        key: s.key,
        displayName: s.displayName,
        enName: s.enName,
        iconKey: s.iconKey,
        stackType: s.stackType,
        unit: s.unit || (s.stackType === 'fluid' ? 'mB' : ''),
        count: Math.max(1, s.count || 1),
        slot: s.slot ?? idx
      })),
      outputs: (rec.outputs || []).map((s, idx) => ({
        key: s.key,
        displayName: s.displayName,
        enName: s.enName,
        iconKey: s.iconKey,
        stackType: s.stackType,
        unit: s.unit || (s.stackType === 'fluid' ? 'mB' : ''),
        count: Math.max(1, s.count || 1),
        slot: s.slot ?? idx
      })),
      importedAt: Date.now()
    };

    try {
      sessionStorage.setItem('griddeck_pattern_import', JSON.stringify(payload));
    } catch {
      // ignore storage quota edge case
    }
    setNotice(
      isEn
        ? `Sent "${rec.outputs[0]?.displayName || rec.id}" to Pattern Editor.`
        : `已将「${rec.outputs[0]?.displayName || rec.id}」配方导入样板编辑器。`
    );
    onNavigate?.('patterns');
  }

  function quickSearchStack(stack: RecipeStack, targetMode: MatchMode) {
    setQuery(stack.displayName);
    setMatchMode(targetMode);
    setPage(0);
  }

  function toggleCategory(catId: string) {
    setSelectedCats((prev) => (prev.includes(catId) ? prev.filter((c) => c !== catId) : [...prev, catId]));
  }

  // Merge categories from localMeta or serverMeta
  const availableCategories = useMemo<RecipeCategoryMeta[]>(() => {
    const src = (hasLocalIndex && localMeta?.categories?.length ? localMeta.categories : serverMeta?.categories) || [];
    if (!catFilterText.trim()) return src;
    return src.filter((c) => matchesSearch(catFilterText, c.name, c.enName, c.id));
  }, [hasLocalIndex, localMeta, serverMeta, catFilterText]);

  const visibleCategories = showAllCats ? availableCategories : availableCategories.slice(0, 14);

  // Grouped view (按产物合并)
  const groupedResults = useMemo(() => {
    if (layout !== 'grouped') return [];
    const map = new Map<string, { groupKey: string; primary: RecipeStack | null; recipes: RecipeEntry[] }>();
    for (const rec of results) {
      const primary = rec.outputs[0] || null;
      const gKey = primary ? `${primary.stackType}:${primary.key || primary.displayName}` : `no-out:${rec.id}`;
      const existing = map.get(gKey);
      if (existing) {
        existing.recipes.push(rec);
      } else {
        map.set(gKey, { groupKey: gKey, primary, recipes: [rec] });
      }
    }
    return Array.from(map.values());
  }, [results, layout]);

  const totalPages = Math.max(1, Math.ceil(totalMatches / pageSize));
  const syncPct =
    syncProg.totalChunks > 0 ? Math.min(100, Math.round((syncProg.currentChunk / syncProg.totalChunks) * 100)) : 0;

  return (
    <div>
      {/* Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="recipes" size={18} />
            <span>{isEn ? 'GTNH 2.9.0 Recipe Library (IndexedDB)' : 'GTNH 2.9.0 全量配方库（IndexedDB 本地检索）'}</span>
          </div>
          <div class="muted" style="font-size:12.5px">
            {isEn
              ? 'Vanilla GT5U RecipeMaps + Crafting/Furnace chunked index synced to browser IndexedDB for zero-latency Chinese/Pinyin search and 1-click Pattern Editor import.'
              : '纯原版 GT5U 全量配方表 + 工作台/熔炉分块索引，一键同步至浏览器 IndexedDB 实现零延迟中文/拼音检索并直导样板编辑器。'}
          </div>
        </div>
        <div class="row" style="gap:6px">
          <button
            class="btn primary"
            disabled={syncProg.active || Boolean(serverMeta?.building)}
            onClick={handleSyncToBrowser}
          >
            {syncProg.active
              ? isEn
                ? `Syncing ${syncPct}%…`
                : `同步中 ${syncPct}%…`
              : isEn
                ? 'Sync Recipes to Browser'
                : '获取/同步配方到浏览器'}
          </button>
          {canRebuild && (
            <button class="btn" disabled={rebuilding || syncProg.active} onClick={handleServerRebuild}>
              {rebuilding || serverMeta?.building
                ? isEn
                  ? 'Rebuilding…'
                  : '重建中…'
                : isEn
                  ? 'Rebuild Server Index'
                  : '服务端重建索引'}
            </button>
          )}
          {canClearServer && (
            <button
              class="btn danger"
              disabled={clearingServer || syncProg.active}
              onClick={() => setConfirmClearServer(true)}
            >
              {isEn ? 'Clear Server Cache' : '清空服务端缓存'}
            </button>
          )}
          <button class="btn" disabled={metaLoading} onClick={refreshMeta}>
            {metaLoading ? '…' : isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {/* KPI Status Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Server Recipe Index' : '服务端配方索引'}</div>
          <div class="gd-kpi-big c-cyan" style="font-size:21px">
            {formatExactCount(serverMeta?.totalRecipes || 0)}
          </div>
          <div class="muted mono-sm" style="font-size:11.5px;margin-top:4px">
            {serverMeta?.totalChunks || 0} {isEn ? 'chunks' : '分块'}
            {serverMeta?.diskSizeBytes ? ` · ${formatBytes(serverMeta.diskSizeBytes)}` : ''}
            {serverMeta?.building && <span class="badge b-warn" style="margin-left:6px">{isEn ? 'Building' : '构建中'}</span>}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Browser IndexedDB Cache' : '浏览器 IndexedDB 缓存'}</div>
          <div class="row" style="justify-content:space-between;align-items:baseline">
            <span class={`gd-kpi-big ${hasLocalIndex ? 'c-ok' : 'c-warn'}`} style="font-size:21px">
              {formatExactCount(localCount)}
            </span>
            {hasLocalIndex && (
              <button class="btn btn-xs" onClick={handleClearLocal}>
                {isEn ? 'Clear Local' : '清空本地'}
              </button>
            )}
          </div>
          <div class="muted mono-sm" style="font-size:11.5px;margin-top:4px">
            {localMeta?.syncedAt ? `${isEn ? 'Synced' : '同步于'} ${formatTime(localMeta.syncedAt)}` : isEn ? 'Not synced yet' : '尚未同步到本地'}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Revision Sync Status' : '修订版本同步状态'}</div>
          <div class="row" style="gap:6px;margin-top:4px">
            {hasLocalIndex && !needsSync ? (
              <span class="gd-pill pill-ok">{isEn ? 'UP TO DATE' : '已是最新'}</span>
            ) : needsSync ? (
              <span class="gd-pill pill-warn">{isEn ? 'SYNC RECOMMENDED' : '待同步更新'}</span>
            ) : (
              <span class="badge b-info">{isEn ? 'SERVER FALLBACK' : '服务端回退模式'}</span>
            )}
          </div>
          <div class="muted mono-sm" style="font-size:11px;margin-top:6px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
            SRV: {serverMeta?.revision || '—'} · LOC: {localMeta?.revision || '—'}
          </div>
        </div>

        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Active Query Performance' : '当前检索模式与耗时'}</div>
          <div class="row" style="gap:8px;align-items:baseline">
            <span class="gd-kpi-big" style="font-size:21px">
              {formatExactCount(totalMatches)}
            </span>
            <span class="muted mono-sm" style="font-size:12px">
              ({searchMs} ms)
            </span>
          </div>
          <div style="margin-top:4px">
            <span class={`badge ${searchSource === 'local' ? 'b-ok' : 'b-info'}`}>
              {searchSource === 'local'
                ? isEn
                  ? 'IndexedDB Local'
                  : 'IndexedDB 本地零延迟'
                : isEn
                  ? 'Server RPC Fallback'
                  : '服务端在线检索'}
            </span>
          </div>
        </div>
      </div>

      {/* Sync Progress Bar */}
      {syncProg.active && (
        <div class="card" style="border-color:var(--cyan);background:rgba(24,224,232,0.06)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <div class="row" style="gap:8px">
              <span class="badge b-info">{syncPct}%</span>
              <strong>{syncProg.phase}</strong>
              <span class="muted mono-sm">
                ({syncProg.currentChunk}/{syncProg.totalChunks} · {formatExactCount(syncProg.syncedRecipes)} / {formatExactCount(syncProg.totalRecipes)})
              </span>
            </div>
            <button class="btn btn-xs danger" onClick={handleCancelSync}>
              {isEn ? 'Cancel' : '取消'}
            </button>
          </div>
          <div class="ae-progress-track" style="height:10px">
            <div class="ae-progress-fill" style={`width:${syncPct}%`} />
          </div>
        </div>
      )}

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* Search & Layout Toolbar */}
      <div class="card">
        <div class="row" style="gap:8px;margin-bottom:10px">
          <input
            type="text"
            style="flex:1;min-width:220px"
            placeholder={
              isEn
                ? 'Search recipes by item, fluid, machine, or Pinyin initials (e.g. circuit, ebf, lbd)…'
                : '搜索物品、流体、机器或拼音首字母（如：电路、dl、高炉、聚乙烯）…'
            }
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
          {query && (
            <button class="btn btn-xs" onClick={() => setQuery('')}>
              {isEn ? 'Clear' : '清空'}
            </button>
          )}

          {/* Match Scope */}
          <div class="gd-seg">
            <button class={`gd-seg-btn ${matchMode === 'all' ? 'active' : ''}`} onClick={() => setMatchMode('all')}>
              {isEn ? 'All' : '全部'}
            </button>
            <button class={`gd-seg-btn ${matchMode === 'output' ? 'active' : ''}`} onClick={() => setMatchMode('output')}>
              {isEn ? 'Outputs' : '查合成(产物)'}
            </button>
            <button class={`gd-seg-btn ${matchMode === 'input' ? 'active' : ''}`} onClick={() => setMatchMode('input')}>
              {isEn ? 'Uses' : '查用途(原料)'}
            </button>
          </div>

          {/* Layout Toggle: 缩略 / 详细 / 按产物合并 */}
          <div class="gd-seg">
            <button class={`gd-seg-btn ${layout === 'compact' ? 'active' : ''}`} onClick={() => setLayout('compact')}>
              {isEn ? 'Compact' : '缩略'}
            </button>
            <button class={`gd-seg-btn ${layout === 'detailed' ? 'active' : ''}`} onClick={() => setLayout('detailed')}>
              {isEn ? 'Detailed' : '详细'}
            </button>
            <button class={`gd-seg-btn ${layout === 'grouped' ? 'active' : ''}`} onClick={() => setLayout('grouped')}>
              {isEn ? 'Group Output' : '按产物合并'}
            </button>
          </div>
        </div>

        {/* Category Multi-Select Chips */}
        <div style="border-top:1px solid var(--border);padding-top:10px">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <div class="row" style="gap:6px">
              <span class="muted" style="font-size:12px">
                {isEn ? 'Recipe Categories (multi-select):' : '配方机器/分类（支持多选）：'}
              </span>
              {selectedCats.length > 0 && (
                <button class="btn btn-xs danger" onClick={() => setSelectedCats([])}>
                  {isEn ? `Reset (${selectedCats.length})` : `清空已选 (${selectedCats.length})`}
                </button>
              )}
            </div>
            <div class="row" style="gap:6px">
              <input
                type="text"
                style="width:170px;padding:4px 8px;font-size:12px"
                placeholder={isEn ? 'Filter categories…' : '筛选机器分类…'}
                value={catFilterText}
                onInput={(e) => setCatFilterText((e.target as HTMLInputElement).value)}
                onCompositionEnd={(e) => setCatFilterText((e.target as HTMLInputElement).value)}
              />
              {availableCategories.length > 14 && (
                <button class="btn btn-xs" onClick={() => setShowAllCats((v) => !v)}>
                  {showAllCats
                    ? isEn
                      ? 'Collapse'
                      : '收起'
                    : isEn
                      ? `Show All (${availableCategories.length})`
                      : `展开全部 (${availableCategories.length})`}
                </button>
              )}
            </div>
          </div>

          <div class="row" style="gap:5px">
            {visibleCategories.length === 0 ? (
              <span class="muted" style="font-size:12px">
                {isEn ? 'No categories loaded yet.' : '暂无分类数据，请同步或刷新索引。'}
              </span>
            ) : (
              visibleCategories.map((cat) => {
                const active = selectedCats.includes(cat.id);
                return (
                  <button
                    key={cat.id}
                    class={`btn btn-xs ${active ? 'active' : ''}`}
                    style="display:inline-flex;align-items:center;gap:5px"
                    onClick={() => toggleCategory(cat.id)}
                  >
                    <span>{isEn && cat.enName ? cat.enName : cat.name}</span>
                    {cat.count > 0 && (
                      <span class="muted mono-sm" style="font-size:10.5px">
                        {formatCompactCount(cat.count)}
                      </span>
                    )}
                  </button>
                );
              })
            )}
          </div>
        </div>
      </div>

      {/* Results Area */}
      {searching ? (
        <div class="card muted" style="text-align:center;padding:34px">
          {isEn ? 'Searching recipes…' : '正在检索配方…'}
        </div>
      ) : results.length === 0 ? (
        <div class="card muted" style="text-align:center;padding:36px">
          <div style="margin-bottom:8px">
            {isEn ? 'No recipes match the current search and category filters.' : '没有找到符合当前关键词与分类条件的配方。'}
          </div>
          {!hasLocalIndex && (serverMeta?.totalRecipes || 0) > 0 && (
            <button class="btn primary" onClick={handleSyncToBrowser}>
              {isEn ? 'Sync Recipes to Browser IndexedDB' : '立即同步全量配方至浏览器 IndexedDB'}
            </button>
          )}
        </div>
      ) : layout === 'compact' ? (
        /* COMPACT (缩略) LAYOUT */
        <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));gap:10px;margin-bottom:14px">
          {results.map((rec) => {
            const tier = getVoltageTier(rec.eut);
            return (
              <div key={rec.id} class="card" style="margin-bottom:0;padding:11px 12px;display:flex;flex-direction:column;gap:8px">
                <div class="row" style="justify-content:space-between;gap:6px">
                  <span class="badge b-info" style="max-width:165px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                    {rec.categoryName || rec.category}
                  </span>
                  <div class="row" style="gap:4px">
                    {tier && (
                      <span class="badge" style={`color:${tier.color};border-color:${tier.color}55;font-family:var(--mono)`}>
                        {tier.name} · {formatCompactCount(rec.eut)} EU/t
                      </span>
                    )}
                    {rec.durationTicks > 0 && (
                      <span class="muted mono-sm" style="font-size:11px">
                        {(rec.durationTicks / 20).toFixed(1)}s
                      </span>
                    )}
                  </div>
                </div>

                <div class="row" style="gap:4px">
                  {(rec.inputs || []).slice(0, 4).map((s, idx) => (
                    <StackChip key={`in-${idx}`} stack={s} compact isEn={isEn} onClick={(st) => quickSearchStack(st, 'output')} />
                  ))}
                  {(rec.inputs || []).length > 4 && (
                    <span class="muted mono-sm" style="font-size:11px">+{rec.inputs.length - 4}</span>
                  )}
                </div>

                <div class="row" style="justify-content:space-between;align-items:center;border-top:1px dashed var(--border);padding-top:7px">
                  <div class="row" style="gap:4px;flex:1;min-width:0">
                    <span style="color:var(--cyan);font-weight:700">➜</span>
                    {(rec.outputs || []).slice(0, 2).map((s, idx) => (
                      <StackChip key={`out-${idx}`} stack={s} compact isEn={isEn} onClick={(st) => quickSearchStack(st, 'input')} />
                    ))}
                    {(rec.outputs || []).length > 2 && (
                      <span class="muted mono-sm" style="font-size:11px">+{rec.outputs.length - 2}</span>
                    )}
                  </div>
                  <button
                    class="btn btn-xs primary"
                    disabled={browsingMode}
                    onClick={() => handleImportToPatternEditor(rec)}
                  >
                    {isEn ? 'To Pattern' : '导入样板'}
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      ) : layout === 'detailed' ? (
        /* DETAILED (详细) LAYOUT */
        <div style="display:flex;flex-direction:column;gap:10px;margin-bottom:14px">
          {results.map((rec) => {
            const tier = getVoltageTier(rec.eut);
            const totalEu = rec.eut > 0 && rec.durationTicks > 0 ? rec.eut * rec.durationTicks : 0;
            return (
              <div key={rec.id} class="card" style="margin-bottom:0;padding:13px 15px">
                <div class="row" style="justify-content:space-between;margin-bottom:10px">
                  <div class="row" style="gap:8px">
                    <span class="badge b-info">{rec.categoryName || rec.category}</span>
                    {rec.machineName && rec.machineName !== rec.categoryName && (
                      <span class="muted" style="font-size:12px">{rec.machineName}</span>
                    )}
                    {tier ? (
                      <span class="badge" style={`color:${tier.color};border-color:${tier.color}66;font-family:var(--mono)`}>
                        {tier.name} · {formatExactCount(rec.eut)} EU/t
                      </span>
                    ) : (
                      <span class="badge" style="font-family:var(--mono)">0 EU/t</span>
                    )}
                    <span class="badge" style="font-family:var(--mono)">
                      ⏱ {formatDuration(rec.durationTicks, isEn)}
                    </span>
                    {totalEu > 0 && (
                      <span class="muted mono-sm" style="font-size:11.5px">
                        ∑ {formatCompactCount(totalEu)} EU
                      </span>
                    )}
                    {rec.specialText && <span class="badge b-warn">{rec.specialText}</span>}
                    {!rec.specialText && rec.specialValue !== undefined && rec.specialValue > 0 && (
                      <span class="badge b-warn">Special: {rec.specialValue}</span>
                    )}
                  </div>
                  <button
                    class="btn btn-xs primary"
                    disabled={browsingMode}
                    onClick={() => handleImportToPatternEditor(rec)}
                  >
                    {isEn ? 'Import to Pattern Editor' : '导入样板编辑器'}
                  </button>
                </div>

                <div style="display:grid;grid-template-columns:1fr auto 1fr;gap:12px;align-items:center">
                  <div>
                    <div class="muted" style="font-size:11.5px;margin-bottom:5px">
                      {isEn ? `Inputs (${rec.inputs.length})` : `原料 (${rec.inputs.length})`}
                    </div>
                    <div class="row" style="gap:6px">
                      {rec.inputs.length === 0 ? (
                        <span class="muted" style="font-size:12px">—</span>
                      ) : (
                        rec.inputs.map((s, idx) => (
                          <StackChip key={`in-${idx}`} stack={s} isEn={isEn} onClick={(st) => quickSearchStack(st, 'output')} />
                        ))
                      )}
                    </div>
                  </div>

                  <div style="font-size:20px;color:var(--cyan);padding:0 4px">➜</div>

                  <div>
                    <div class="muted" style="font-size:11.5px;margin-bottom:5px">
                      {isEn ? `Outputs (${rec.outputs.length})` : `产物 (${rec.outputs.length})`}
                    </div>
                    <div class="row" style="gap:6px">
                      {rec.outputs.length === 0 ? (
                        <span class="muted" style="font-size:12px">—</span>
                      ) : (
                        rec.outputs.map((s, idx) => (
                          <StackChip key={`out-${idx}`} stack={s} isEn={isEn} onClick={(st) => quickSearchStack(st, 'input')} />
                        ))
                      )}
                    </div>
                  </div>
                </div>
              </div>
            );
          })}
        </div>
      ) : (
        /* GROUPED BY OUTPUT (按产物合并) LAYOUT */
        <div style="display:flex;flex-direction:column;gap:10px;margin-bottom:14px">
          {groupedResults.map((grp) => {
            const expanded = expandedGroups[grp.groupKey] !== false;
            return (
              <div key={grp.groupKey} class="card" style="margin-bottom:0;padding:12px 14px">
                <div
                  class="row"
                  style="justify-content:space-between;cursor:pointer"
                  onClick={() => setExpandedGroups((prev) => ({ ...prev, [grp.groupKey]: !expanded }))}
                >
                  <div class="row" style="gap:10px">
                    <span class="muted mono-sm">{expanded ? '▾' : '▸'}</span>
                    {grp.primary ? (
                      <StackChip stack={grp.primary} isEn={isEn} />
                    ) : (
                      <strong>{isEn ? 'Unnamed Output' : '未命名产物'}</strong>
                    )}
                    <span class="gd-pill pill-ok">
                      {grp.recipes.length} {isEn ? 'recipes' : '种配方路线'}
                    </span>
                  </div>
                  <span class="muted" style="font-size:12px">
                    {expanded ? (isEn ? 'Click to collapse' : '点击折叠') : (isEn ? 'Click to expand' : '点击展开')}
                  </span>
                </div>

                {expanded && (
                  <div style="display:flex;flex-direction:column;gap:7px;margin-top:10px;padding-top:10px;border-top:1px solid var(--border)">
                    {grp.recipes.map((rec) => {
                      const tier = getVoltageTier(rec.eut);
                      return (
                        <div key={rec.id} class="gd-list-row" style="flex-wrap:wrap;gap:8px">
                          <div class="row" style="gap:6px;flex:1;min-width:240px">
                            <span class="badge b-info">{rec.categoryName || rec.category}</span>
                            {tier && (
                              <span class="badge" style={`color:${tier.color};border-color:${tier.color}55;font-family:var(--mono)`}>
                                {tier.name} {formatCompactCount(rec.eut)} EU/t
                              </span>
                            )}
                            <span class="muted mono-sm" style="font-size:11.5px">
                              {formatDuration(rec.durationTicks, isEn)}
                            </span>
                          </div>
                          <div class="row" style="gap:5px;flex:2;min-width:240px">
                            {rec.inputs.map((s, idx) => (
                              <StackChip key={`gin-${idx}`} stack={s} compact isEn={isEn} onClick={(st) => quickSearchStack(st, 'output')} />
                            ))}
                            <span style="color:var(--cyan)">➜</span>
                            {rec.outputs.map((s, idx) => (
                              <StackChip key={`gout-${idx}`} stack={s} compact isEn={isEn} onClick={(st) => quickSearchStack(st, 'input')} />
                            ))}
                          </div>
                          <button
                            class="btn btn-xs primary"
                            disabled={browsingMode}
                            onClick={() => handleImportToPatternEditor(rec)}
                          >
                            {isEn ? 'Import to Pattern Editor' : '导入样板编辑器'}
                          </button>
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}

      {/* Pagination Bar */}
      {totalMatches > 0 && (
        <div class="card" style="padding:10px 14px;display:flex;align-items:center;justify-content:space-between;flex-wrap:wrap;gap:10px">
          <div class="muted mono-sm" style="font-size:12.5px">
            {isEn
              ? `Showing ${page * pageSize + 1}–${Math.min(totalMatches, (page + 1) * pageSize)} of ${formatExactCount(totalMatches)}`
              : `显示第 ${page * pageSize + 1}–${Math.min(totalMatches, (page + 1) * pageSize)} 条，共 ${formatExactCount(totalMatches)} 条`}
          </div>
          <div class="row" style="gap:6px">
            <select
              style="padding:4px 8px;font-size:12px"
              value={pageSize}
              onChange={(e) => setPageSize(Number((e.target as HTMLSelectElement).value) || 36)}
            >
              <option value={24}>24 / {isEn ? 'page' : '页'}</option>
              <option value={36}>36 / {isEn ? 'page' : '页'}</option>
              <option value={72}>72 / {isEn ? 'page' : '页'}</option>
              <option value={120}>120 / {isEn ? 'page' : '页'}</option>
            </select>
            <button class="btn btn-xs" disabled={page <= 0} onClick={() => setPage((p) => Math.max(0, p - 1))}>
              {isEn ? 'Prev' : '上一页'}
            </button>
            <span class="mono-sm" style="font-size:12.5px">
              {page + 1} / {totalPages}
            </span>
            <button class="btn btn-xs" disabled={page + 1 >= totalPages} onClick={() => setPage((p) => Math.min(totalPages - 1, p + 1))}>
              {isEn ? 'Next' : '下一页'}
            </button>
          </div>
        </div>
      )}

      {/* OP Confirm Server Cache Clear Modal */}
      {confirmClearServer && (
        <div class="ae-modal-backdrop" onClick={() => setConfirmClearServer(false)}>
          <div class="ae-modal" style="max-width:440px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--red)">{isEn ? 'Confirm Clear Server Recipe Cache' : '确认清空服务端配方缓存'}</h3>
            <p class="muted" style="line-height:1.6">
              {isEn
                ? 'This deletes the server-side chunked recipe cache on disk. Players will not be able to sync new chunks until an OP/Owner rebuilds the index.'
                : '该操作将清空服务端落盘的分块配方缓存文件；在重新执行「服务端重建索引」前，玩家将无法拉取新分块。是否继续？'}
            </p>
            <div class="row" style="justify-content:flex-end;margin-top:14px">
              <button class="btn" onClick={() => setConfirmClearServer(false)}>
                {isEn ? 'Cancel' : '取消'}
              </button>
              <button class="btn danger" disabled={clearingServer} onClick={handleServerClear}>
                {clearingServer ? '…' : isEn ? 'Confirm Clear' : '确认清空'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
