import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';
import {
  clearAll,
  countLocalRecipes,
  formatChancePct,
  getMeta,
  isIndexedDbSupported,
  normalizeCategories,
  normalizeRecipeEntry,
  putBatch,
  RecipeCategoryMeta,
  RecipeDbMeta,
  RecipeItem,
  RecipeStack,
  searchLocal,
  setMeta
} from './recipeDb';

type LayoutMode = 'compact' | 'detailed' | 'grouped';
type MatchMode = 'all' | 'output' | 'input';

interface NeiFocus {
  mode: 'output' | 'input' | 'search';
  itemKey?: string;
  query: string;
  label: string;
  iconKey?: string;
  isFluid?: boolean;
  category?: string;
}

interface FocusCatTab {
  id: string;
  label: string;
  enLabel?: string;
  count: number;
  iconKey?: string;
}

interface AeStockHint {
  count: number;
  unit: string;
  craftable: boolean;
  displayName: string;
}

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

interface VoltageTierInfo {
  maxEut: number;
  name: string;
  color: string;
  border: string;
  bg: string;
}

const GT_TIERS: VoltageTierInfo[] = [
  { maxEut: 8, name: 'ULV', color: 'var(--gt-ulv)', border: 'rgba(156, 163, 175, 0.55)', bg: 'rgba(156, 163, 175, 0.12)' },
  { maxEut: 32, name: 'LV', color: 'var(--gt-lv)', border: 'rgba(212, 212, 216, 0.55)', bg: 'rgba(212, 212, 216, 0.12)' },
  { maxEut: 128, name: 'MV', color: 'var(--gt-mv)', border: 'rgba(245, 158, 11, 0.55)', bg: 'rgba(245, 158, 11, 0.12)' },
  { maxEut: 512, name: 'HV', color: 'var(--gt-hv)', border: 'rgba(250, 204, 21, 0.55)', bg: 'rgba(250, 204, 21, 0.12)' },
  { maxEut: 2048, name: 'EV', color: 'var(--gt-ev)', border: 'rgba(56, 189, 248, 0.55)', bg: 'rgba(56, 189, 248, 0.12)' },
  { maxEut: 8192, name: 'IV', color: 'var(--gt-iv)', border: 'rgba(74, 222, 128, 0.55)', bg: 'rgba(74, 222, 128, 0.12)' },
  { maxEut: 32768, name: 'LuV', color: 'var(--gt-luv)', border: 'rgba(244, 114, 182, 0.55)', bg: 'rgba(244, 114, 182, 0.12)' },
  { maxEut: 131072, name: 'ZPM', color: 'var(--gt-zpm)', border: 'rgba(192, 132, 252, 0.55)', bg: 'rgba(192, 132, 252, 0.12)' },
  { maxEut: 524288, name: 'UV', color: 'var(--gt-uv)', border: 'rgba(45, 212, 191, 0.55)', bg: 'rgba(45, 212, 191, 0.12)' },
  { maxEut: 2097152, name: 'UHV', color: 'var(--gt-uhv)', border: 'rgba(239, 68, 68, 0.55)', bg: 'rgba(239, 68, 68, 0.12)' },
  { maxEut: 8388608, name: 'UEV', color: '#a78bfa', border: 'rgba(167, 139, 250, 0.55)', bg: 'rgba(167, 139, 250, 0.12)' },
  { maxEut: 33554432, name: 'UIV', color: '#60a5fa', border: 'rgba(96, 165, 250, 0.55)', bg: 'rgba(96, 165, 250, 0.12)' },
  { maxEut: 134217728, name: 'UMV', color: '#fbbf24', border: 'rgba(251, 191, 36, 0.55)', bg: 'rgba(251, 191, 36, 0.12)' },
  { maxEut: 536870912, name: 'UXV', color: '#fb7185', border: 'rgba(251, 113, 133, 0.55)', bg: 'rgba(251, 113, 133, 0.12)' },
  { maxEut: Number.POSITIVE_INFINITY, name: 'MAX', color: '#e879f9', border: 'rgba(232, 121, 249, 0.6)', bg: 'rgba(232, 121, 249, 0.14)' }
];

// Core GTNH machine category priority + fallback Chinese labels when server lang sync is pending
const CORE_CAT_ORDER: Array<{ match: string; zh: string; en: string }> = [
  { match: 'minecraft.crafting', zh: '工作台', en: 'Crafting Table' },
  { match: 'minecraft.smelting', zh: '熔炉', en: 'Furnace' },
  { match: 'blastfurnace', zh: '工业高炉', en: 'Electric Blast Furnace' },
  { match: 'assembler', zh: '组装机', en: 'Assembling Machine' },
  { match: 'circuitassembler', zh: '电路组装机', en: 'Circuit Assembler' },
  { match: 'assemblyline', zh: '装配线', en: 'Assembly Line' },
  { match: 'chemicalreactor', zh: '化学反应釜', en: 'Chemical Reactor' },
  { match: 'largechemicalreactor', zh: '大型化学反应釜', en: 'Large Chemical Reactor' },
  { match: 'alloysmelter', zh: '合金炉', en: 'Alloy Smelter' },
  { match: 'bender', zh: '卷板机', en: 'Bending Machine' },
  { match: 'wiremill', zh: '线材轧机', en: 'Wiremill' },
  { match: 'lathe', zh: '车床', en: 'Lathe' },
  { match: 'cutter', zh: '切割机', en: 'Cutting Machine' },
  { match: 'extruder', zh: '压模机', en: 'Extruder' },
  { match: 'compressor', zh: '压缩机', en: 'Compressor' },
  { match: 'macerator', zh: '研磨机', en: 'Macerator' },
  { match: 'extractor', zh: '提取机', en: 'Extractor' },
  { match: 'centrifuge', zh: '离心机', en: 'Centrifuge' },
  { match: 'electrolyzer', zh: '电解机', en: 'Electrolyzer' },
  { match: 'mixer', zh: '搅拌机', en: 'Mixer' },
  { match: 'distillationtower', zh: '蒸馏塔', en: 'Distillation Tower' },
  { match: 'distillery', zh: '蒸馏室', en: 'Distillery' },
  { match: 'vacuumfreezer', zh: '真空冷冻机', en: 'Vacuum Freezer' },
  { match: 'implosioncompressor', zh: '聚爆压缩机', en: 'Implosion Compressor' },
  { match: 'fluidsolidifier', zh: '流体固化机', en: 'Fluid Solidifier' },
  { match: 'fluidextractor', zh: '流体提取机', en: 'Fluid Extractor' },
  { match: 'laserengraver', zh: '激光蚀刻机', en: 'Laser Engraver' },
  { match: 'formingpress', zh: '冲压机床', en: 'Forming Press' },
  { match: 'forgehammer', zh: '锻造锤', en: 'Forge Hammer' },
  { match: 'autoclave', zh: '高压釜', en: 'Autoclave' },
  { match: 'chemicalbath', zh: '化学浸洗机', en: 'Chemical Bath' },
  { match: 'arcfurnace', zh: '电弧炉', en: 'Arc Furnace' },
  { match: 'crackingunit', zh: '裂化机', en: 'Oil Cracker' },
  { match: 'pyrolyse', zh: '热解炉', en: 'Pyrolyse Oven' },
  { match: 'canner', zh: '装罐机', en: 'Canner' },
  { match: 'sifter', zh: '筛选机', en: 'Sifter' },
  { match: 'brewery', zh: '酿造室', en: 'Brewery' },
  { match: 'fermenter', zh: '发酵槽', en: 'Fermenter' },
  { match: 'polarizer', zh: '磁化机', en: 'Polarizer' }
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

function hasCjk(s: string): boolean {
  return /[\u4e00-\u9fff]/.test(s);
}

function getCoreCatIndex(cat: Pick<RecipeCategoryMeta, 'id' | 'core'>): number {
  const lower = cat.id.toLowerCase();
  for (let i = 0; i < CORE_CAT_ORDER.length; i++) {
    const rule = CORE_CAT_ORDER[i];
    if (lower === rule.match || lower.endsWith(`.${rule.match}`) || lower.includes(rule.match)) {
      return i;
    }
  }
  return cat.core ? 100 : -1;
}

function resolveCatDisplayLabel(catId: string, rawName: string, enName: string | undefined, isEn: boolean): string {
  if (isEn) {
    if (enName) return enName;
    if (rawName && !hasCjk(rawName) && rawName !== catId) return rawName;
  } else {
    if (rawName && hasCjk(rawName)) return rawName;
  }
  const lower = catId.toLowerCase();
  for (const rule of CORE_CAT_ORDER) {
    if (lower === rule.match || lower.endsWith(`.${rule.match}`) || lower.includes(rule.match)) {
      return isEn ? rule.en : rule.zh;
    }
  }
  return rawName || catId;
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

function getVoltageTier(eut: number): Pick<VoltageTierInfo, 'name' | 'color' | 'border' | 'bg'> | null {
  if (!eut || eut <= 0) return null;
  for (const t of GT_TIERS) {
    if (eut <= t.maxEut) return { name: t.name, color: t.color, border: t.border, bg: t.bg };
  }
  const last = GT_TIERS[GT_TIERS.length - 1];
  return { name: last.name, color: last.color, border: last.border, bg: last.bg };
}

function formatDuration(ticks: number, isEn: boolean): string {
  if (!ticks || ticks <= 0) return isEn ? 'Instant' : '瞬时';
  const sec = ticks / 20;
  if (sec < 60) {
    return `${sec.toFixed(1)}s`;
  }
  const min = Math.floor(sec / 60);
  const rem = Math.round(sec % 60);
  return `${min}m${rem}s`;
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

function getCatalystBadge(stack: RecipeStack): string | null {
  const isCat = Boolean(stack.catalyst || (!stack.fluid && stack.amount === 0));
  if (!isCat) return null;
  const hay = `${stack.name} ${stack.enName || ''} ${stack.key}`;
  // Programmed circuit detection
  if (/circuit|电路|integrated_circuit|programmed/i.test(hay)) {
    const m = hay.match(/(?:#|config(?:uration)?\s*=?\s*|电路\s*#?)(\d{1,2})/i);
    if (m) return `C#${m[1]}`;
    if (stack.meta > 0 && stack.meta <= 24) return `C#${stack.meta}`;
    return 'C';
  }
  return '不消耗';
}

function isCraftingRecipe(rec: RecipeItem): boolean {
  const lower = `${rec.cat} ${rec.catLabel}`.toLowerCase();
  const hasFluid = rec.inputs.some((s) => s.fluid) || rec.outputs.some((s) => s.fluid);
  return (
    !hasFluid &&
    (lower === 'minecraft.crafting' ||
      lower.includes('crafting') ||
      lower.includes('workbench') ||
      lower.includes('工作台')) &&
    rec.inputs.length <= 9
  );
}

function isFurnaceRecipe(rec: RecipeItem): boolean {
  const lower = `${rec.cat} ${rec.catLabel}`.toLowerCase();
  return (
    lower === 'minecraft.smelting' ||
    lower.includes('smelting') ||
    (rec.eut === 0 && (lower.includes('furnace') || lower.includes('熔炉')) && !lower.includes('blast'))
  );
}

function isBlastFurnaceRecipe(rec: RecipeItem): boolean {
  const lower = `${rec.cat} ${rec.catLabel} ${rec.catEnLabel || ''}`.toLowerCase();
  return lower.includes('blast') || lower.includes('高炉') || lower.includes('ebf');
}

function stackMatchesFocusedKey(s: RecipeStack, focusedKey?: string): boolean {
  if (!focusedKey) return false;
  if (s.key === focusedKey || s.iconKey === focusedKey) return true;
  const strip = (k: string) => k.replace(/^(item|fluid):/, '');
  return strip(s.key) === strip(focusedKey);
}

function NeiProgressArrow({ activeColor = 'var(--accent)' }: { activeColor?: string }) {
  return (
    <svg width="46" height="18" viewBox="0 0 46 18" style="display:block;flex-shrink:0">
      <line x1="2" y1="9" x2="35" y2="9" stroke="var(--border-strong)" stroke-width="3.2" stroke-linecap="square" />
      <line x1="2" y1="9" x2="35" y2="9" stroke={activeColor} stroke-width="2" stroke-linecap="square" opacity="0.92" />
      <polygon points="34,3.5 44,9 34,14.5" fill={activeColor} />
    </svg>
  );
}

function FurnaceFlameIcon() {
  return (
    <svg width="20" height="20" viewBox="0 0 24 24" style="display:block;flex-shrink:0">
      <path
        d="M12.5 2C12.5 2 17 6.2 17 11.2c0 2.1-.9 4-2.3 5.2.3-1.2.1-2.5-.8-3.4-.5 1.4-1.6 2.2-2.9 2.2-1.7 0-3-1.4-3-3.2 0-1.4.8-2.7 1.6-3.7-1.9 1.2-3.6 3.5-3.6 6.2C6 18.6 8.7 21 12 21c3.8 0 6.5-2.8 6.5-6.6C18.5 9.6 15.6 5.2 12.5 2z"
        fill="#fb923c"
        stroke="#f59e0b"
        stroke-width="0.6"
      />
    </svg>
  );
}

function NeiSlot({
  stack,
  isOutput = false,
  big = false,
  focusedKey,
  onLookupR,
  onLookupU,
  onHover,
  onLeave
}: {
  stack: RecipeStack;
  isOutput?: boolean;
  big?: boolean;
  focusedKey?: string;
  onLookupR: (s: RecipeStack) => void;
  onLookupU: (s: RecipeStack) => void;
  onHover: (s: RecipeStack, x: number, y: number) => void;
  onLeave: () => void;
}) {
  const catBadge = !isOutput ? getCatalystBadge(stack) : null;
  const chanceLabel = isOutput ? formatChancePct(stack.chance) : null;
  const isFocused = stackMatchesFocusedKey(stack, focusedKey);
  const qtyText = stack.fluid
    ? formatCompactCount(stack.amount, 'mB')
    : stack.amount > 1
      ? formatCompactCount(stack.amount)
      : '';

  const cls = [
    'nei-slot',
    big ? 'big' : '',
    stack.fluid ? 'fluid' : '',
    catBadge ? 'catalyst' : '',
    isFocused ? 'focused' : ''
  ]
    .filter(Boolean)
    .join(' ');

  return (
    <div
      role="button"
      tabIndex={0}
      class={cls}
      onClick={(e) => {
        e.stopPropagation();
        onLookupR(stack);
      }}
      onContextMenu={(e) => {
        e.preventDefault();
        e.stopPropagation();
        onLookupU(stack);
      }}
      onKeyDown={(e) => {
        if (e.key === 'Enter' || e.key === 'r' || e.key === 'R') {
          e.preventDefault();
          onLookupR(stack);
        } else if (e.key === 'u' || e.key === 'U') {
          e.preventDefault();
          onLookupU(stack);
        }
      }}
      onMouseEnter={(e) => onHover(stack, e.clientX, e.clientY)}
      onMouseMove={(e) => onHover(stack, e.clientX, e.clientY)}
      onMouseLeave={onLeave}
    >
      <GameIcon
        iconKey={stack.iconKey}
        label={stack.name}
        size={big ? 36 : 32}
        isFluid={stack.fluid}
      />

      {/* Quick R / U hover pill buttons */}
      <div class="nei-slot-ru">
        <button
          type="button"
          class="nei-ru-btn r"
          title="R 查合成"
          onClick={(e) => {
            e.stopPropagation();
            onLookupR(stack);
          }}
        >
          R
        </button>
        <button
          type="button"
          class="nei-ru-btn u"
          title="U 查用途"
          onClick={(e) => {
            e.stopPropagation();
            onLookupU(stack);
          }}
        >
          U
        </button>
      </div>

      {catBadge && <span class="nei-slot-cat">{catBadge}</span>}
      {qtyText && <span class="nei-slot-qty">{qtyText}</span>}
      {chanceLabel && (
        <span class={`nei-slot-chance ${(stack.chance || 0) >= 5000 ? 'high' : 'low'}`}>
          {chanceLabel}
        </span>
      )}
    </div>
  );
}

export default function RecipesPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  networks,
  onNavigate
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const isOp = Boolean(hello?.user?.op || hello?.user?.role === 'OP');
  const isOwner = hello?.user?.role === 'OWNER' || isOp;
  const canRebuild = !isGuest && !browsingMode && (isOp || isOwner);
  const canClearServer = isOp && !browsingMode;

  const activeBridgeId = selectedNetworkId || networks?.[0]?.networkId || '';

  const [serverMeta, setServerMeta] = useState<ServerRecipeMeta | null>(null);
  const [localMeta, setLocalMeta] = useState<RecipeDbMeta | null>(null);
  const [localCount, setLocalCount] = useState(0);
  const [metaLoading, setMetaLoading] = useState(false);
  const [langRev, setLangRev] = useState(0);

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

  // Overview search & filters
  const [query, setQuery] = useState('');
  const [matchMode, setMatchMode] = useState<MatchMode>('all');
  const [selectedCats, setSelectedCats] = useState<string[]>([]);
  const [catFilterText, setCatFilterText] = useState('');
  const [coreOnlyCats, setCoreOnlyCats] = useState(true);
  const [showAllCats, setShowAllCats] = useState(false);
  const [layout, setLayout] = useState<LayoutMode>('detailed');
  const [pageSize, setPageSize] = useState(24);
  const [page, setPage] = useState(0);
  const [expandedGroups, setExpandedGroups] = useState<Record<string, boolean>>({});

  // NEI Focus & History Stack
  const [history, setHistory] = useState<NeiFocus[]>([]);
  const [historyIdx, setHistoryIdx] = useState(-1);
  const [focusCatTabs, setFocusCatTabs] = useState<FocusCatTab[]>([]);
  const [focusAeStock, setFocusAeStock] = useState<AeStockHint | null>(null);

  const activeFocus: NeiFocus | null = historyIdx >= 0 && historyIdx < history.length ? history[historyIdx] : null;

  // Hover Tooltip & Keyboard Shortcut Refs
  const [hoveredSlot, setHoveredSlot] = useState<{ stack: RecipeStack; x: number; y: number } | null>(null);
  const hoveredSlotRef = useRef<{ stack: RecipeStack; x: number; y: number } | null>(null);
  const historyIdxRef = useRef(-1);
  hoveredSlotRef.current = hoveredSlot;
  historyIdxRef.current = historyIdx;

  // Results
  const [results, setResults] = useState<RecipeItem[]>([]);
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

  // Category lookup map for resolving Chinese labels quickly
  const categoryMetaMap = useMemo(() => {
    const m = new Map<string, RecipeCategoryMeta>();
    for (const c of localMeta?.categories || []) m.set(c.id, c);
    for (const c of serverMeta?.categories || []) m.set(c.id, c);
    return m;
  }, [localMeta, serverMeta]);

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

  // Push a NEI R/U focus entry onto the history stack
  function pushNeiFocus(next: NeiFocus) {
    setHoveredSlot(null);
    setHistory((prev) => {
      const base = prev.slice(0, historyIdxRef.current + 1);
      const top = base[base.length - 1];
      if (
        top &&
        top.mode === next.mode &&
        (top.itemKey || '') === (next.itemKey || '') &&
        top.query === next.query &&
        (top.category || '') === (next.category || '')
      ) {
        return prev;
      }
      const combined = [...base, next];
      const trimmed = combined.length > 30 ? combined.slice(combined.length - 30) : combined;
      setHistoryIdx(trimmed.length - 1);
      return trimmed;
    });
    setPage(0);
  }

  function lookupStackR(stack: RecipeStack) {
    pushNeiFocus({
      mode: 'output',
      itemKey: stack.key,
      query: stack.name,
      label: stack.name,
      iconKey: stack.iconKey,
      isFluid: stack.fluid
    });
  }

  function lookupStackU(stack: RecipeStack) {
    pushNeiFocus({
      mode: 'input',
      itemKey: stack.key,
      query: stack.name,
      label: stack.name,
      iconKey: stack.iconKey,
      isFluid: stack.fluid
    });
  }

  function goBack() {
    setHoveredSlot(null);
    setHistoryIdx((idx) => (idx >= 0 ? idx - 1 : -1));
    setPage(0);
  }

  function goForward() {
    setHoveredSlot(null);
    setHistoryIdx((idx) => (idx + 1 < history.length ? idx + 1 : idx));
    setPage(0);
  }

  function exitFocus() {
    setHoveredSlot(null);
    setHistoryIdx(-1);
    setFocusCatTabs([]);
    setFocusAeStock(null);
    setPage(0);
  }

  function selectFocusCategory(catId: string) {
    if (historyIdx < 0) return;
    setHistory((prev) =>
      prev.map((item, i) => (i === historyIdx ? { ...item, category: catId } : item))
    );
    setPage(0);
  }

  // On mount: load meta + consume `griddeck_recipe_jump` deep-link
  useEffect(() => {
    refreshMeta();
    try {
      const raw = sessionStorage.getItem('griddeck_recipe_jump');
      if (raw) {
        sessionStorage.removeItem('griddeck_recipe_jump');
        const parsed = asRec(JSON.parse(raw));
        const modeRaw = asStr(parsed.mode, 'output');
        const mode: NeiFocus['mode'] = modeRaw === 'input' ? 'input' : modeRaw === 'search' ? 'search' : 'output';
        const itemKey = asStr(parsed.itemKey, '') || undefined;
        const q = asStr(parsed.query ?? parsed.label ?? parsed.name, '');
        const label = asStr(parsed.label ?? parsed.query ?? parsed.itemKey, q || 'Recipe');
        if (itemKey || q) {
          pushNeiFocus({
            mode,
            itemKey,
            query: q || label,
            label,
            iconKey: asStr(parsed.iconKey, itemKey || ''),
            isFluid: Boolean(parsed.isFluid)
          });
        }
      }
    } catch {
      // ignore malformed jump payload
    }
  }, []);

  // Live `lang.updated` WebSocket auto-refresh (debounced 600ms)
  useEffect(() => {
    let timer: number | null = null;
    const off = socket.onText((msg) => {
      if (msg.type === 'lang.updated') {
        if (timer !== null) window.clearTimeout(timer);
        timer = window.setTimeout(() => {
          timer = null;
          refreshMeta();
          setLangRev((n) => n + 1);
        }, 600);
      }
    });
    return () => {
      off();
      if (timer !== null) window.clearTimeout(timer);
    };
  }, []);

  // Global NEI keyboard shortcuts: R (查合成), U (查用途), Backspace (后退)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.ctrlKey || e.metaKey || e.altKey) return;
      const target = e.target as HTMLElement | null;
      if (
        target &&
        (target.tagName === 'INPUT' ||
          target.tagName === 'TEXTAREA' ||
          target.tagName === 'SELECT' ||
          target.isContentEditable)
      ) {
        return;
      }
      if (e.key === 'r' || e.key === 'R') {
        if (hoveredSlotRef.current) {
          e.preventDefault();
          lookupStackR(hoveredSlotRef.current.stack);
        }
      } else if (e.key === 'u' || e.key === 'U') {
        if (hoveredSlotRef.current) {
          e.preventDefault();
          lookupStackU(hoveredSlotRef.current.stack);
        }
      } else if (e.key === 'Backspace') {
        if (historyIdxRef.current >= 0) {
          e.preventDefault();
          goBack();
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, []);

  // Poll server meta automatically while server is rebuilding index
  useEffect(() => {
    if (!serverMeta?.building) return;
    const t = window.setInterval(() => {
      refreshMeta();
    }, 3000);
    return () => window.clearInterval(t);
  }, [serverMeta?.building]);

  // Fetch AE stock hint for the currently focused NEI item when an AE bridge is connected
  useEffect(() => {
    if (!activeFocus || !activeBridgeId) {
      setFocusAeStock(null);
      return;
    }
    let alive = true;
    const q = activeFocus.label || activeFocus.query;
    socket
      .request(
        'ext.ae.storage.page',
        {
          payload: {
            bridgeId: activeBridgeId,
            query: q,
            stackType: activeFocus.isFluid ? 'fluid' : '',
            craftableOnly: false,
            sortBy: 'count',
            sortDir: 'desc',
            page: 1,
            pageSize: 12
          }
        },
        4500
      )
      .then((res) => {
        if (!alive) return;
        const items = asArr(asRec(res.payload).items);
        if (items.length === 0) {
          setFocusAeStock(null);
          return;
        }
        const strip = (k: string) => k.replace(/^(item|fluid):/, '');
        const exact =
          items.find((it) => {
            const r = asRec(it);
            const k = asStr(r.key);
            return (
              (activeFocus.itemKey && (k === activeFocus.itemKey || strip(k) === strip(activeFocus.itemKey))) ||
              asStr(r.displayName) === activeFocus.label
            );
          }) || items[0];
        const er = asRec(exact);
        setFocusAeStock({
          count: Math.max(0, asNum(er.count, 0)),
          unit: asStr(er.unit, activeFocus.isFluid ? 'mB' : ''),
          craftable: asBool(er.craftable, false),
          displayName: asStr(er.displayName, activeFocus.label)
        });
      })
      .catch(() => {
        if (alive) setFocusAeStock(null);
      });
    return () => {
      alive = false;
    };
  }, [activeFocus?.itemKey, activeFocus?.label, activeBridgeId]);

  function buildFocusTabsFromRaw(rawCats: unknown, recipesFallback: RecipeItem[]): FocusCatTab[] {
    const out: FocusCatTab[] = [];
    if (Array.isArray(rawCats)) {
      for (const item of rawCats) {
        const r = asRec(item);
        const id = asStr(r.id ?? r.cat ?? r.category);
        if (!id) continue;
        const meta = categoryMetaMap.get(id);
        const rawLabel = asStr(r.label ?? r.catLabel ?? r.name, meta?.name || id);
        const enLabel = asStr(r.enLabel ?? r.catEnLabel ?? r.enName, meta?.enName || '') || undefined;
        out.push({
          id,
          label: resolveCatDisplayLabel(id, rawLabel, enLabel, isEn),
          enLabel,
          count: Math.max(0, asNum(r.count ?? r.total, 0)),
          iconKey: asStr(r.iconKey, meta?.iconKey || '') || undefined
        });
      }
    } else if (rawCats && typeof rawCats === 'object') {
      for (const [id, val] of Object.entries(rawCats as Record<string, unknown>)) {
        const meta = categoryMetaMap.get(id);
        const cnt = typeof val === 'object' && val !== null ? asNum(asRec(val).count, 0) : asNum(val, 0);
        const rawLabel =
          typeof val === 'object' && val !== null
            ? asStr(asRec(val).label ?? asRec(val).catLabel ?? asRec(val).name, meta?.name || id)
            : meta?.name || id;
        const enLabel = meta?.enName;
        out.push({
          id,
          label: resolveCatDisplayLabel(id, rawLabel, enLabel, isEn),
          enLabel,
          count: Math.max(0, cnt),
          iconKey: meta?.iconKey
        });
      }
    }
    if (out.length === 0 && recipesFallback.length > 0) {
      const m = new Map<string, FocusCatTab>();
      for (const rec of recipesFallback) {
        const prev = m.get(rec.cat);
        if (prev) {
          prev.count++;
        } else {
          const meta = categoryMetaMap.get(rec.cat);
          m.set(rec.cat, {
            id: rec.cat,
            label: resolveCatDisplayLabel(rec.cat, rec.catLabel || meta?.name || rec.cat, rec.catEnLabel || meta?.enName, isEn),
            enLabel: rec.catEnLabel || meta?.enName,
            count: 1,
            iconKey: meta?.iconKey
          });
        }
      }
      out.push(...Array.from(m.values()));
    }
    return out.sort((a, b) => b.count - a.count || a.label.localeCompare(b.label));
  }

  // Execute NEI Lookup (when activeFocus is set) OR Overview Search (local IndexedDB / server lookup)
  useEffect(() => {
    let alive = true;
    const delay = activeFocus ? 40 : hasLocalIndex ? 85 : 220;

    const timer = window.setTimeout(async () => {
      setSearching(true);
      const t0 = performance.now();
      try {
        if (activeFocus) {
          // Authentic NEI Focus mode: call backend `ext.recipe.lookup` for live Chinese overlay, categoryCounts & client icon sync!
          try {
            const res = await socket.request(
              'ext.recipe.lookup',
              {
                payload: {
                  itemKey: activeFocus.itemKey || '',
                  query: activeFocus.query || activeFocus.label,
                  mode: activeFocus.mode === 'search' ? 'all' : activeFocus.mode,
                  category: activeFocus.category || '',
                  limit: 60,
                  offset: page * pageSize
                }
              },
              10000
            );
            if (!alive) return;
            const p = asRec(res.payload);
            const rawList = asArr(p.recipes ?? p.items ?? p.results ?? p.entries);
            const normalized = rawList.map((r, i) => normalizeRecipeEntry(r, `nei-${i}`));
            const tabs = buildFocusTabsFromRaw(p.categoryCounts ?? p.categories, normalized);
            setFocusCatTabs(tabs);
            setSearchSource('server');
            setResults(normalized);
            setTotalMatches(asNum(p.total ?? p.totalMatches ?? p.count, normalized.length));
            setSearchMs(Math.round((performance.now() - t0) * 10) / 10);
            setErr('');
          } catch (lookupErr) {
            // Fallback to local IndexedDB if server lookup unavailable
            if (!alive) return;
            if (hasLocalIndex) {
              const locRes = await searchLocal({
                itemKey: activeFocus.itemKey,
                query: activeFocus.itemKey ? '' : activeFocus.query,
                categories: activeFocus.category ? [activeFocus.category] : undefined,
                matchMode: activeFocus.mode === 'search' ? 'all' : activeFocus.mode,
                limit: 60,
                offset: page * pageSize
              });
              if (!alive) return;
              setFocusCatTabs(buildFocusTabsFromRaw(locRes.categoryCounts, locRes.items));
              setSearchSource('local');
              setResults(locRes.items);
              setTotalMatches(locRes.total);
              setSearchMs(locRes.elapsedMs);
            } else {
              setResults([]);
              setTotalMatches(0);
              setErr((lookupErr as Error).message);
            }
          }
        } else if (hasLocalIndex) {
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
          // Server-side online search (prefer ext.recipe.lookup when single/empty cat, fallback to ext.recipe.search)
          let res: Record<string, unknown>;
          try {
            res = await socket.request(
              'ext.recipe.lookup',
              {
                payload: {
                  itemKey: '',
                  query: query.trim(),
                  mode: matchMode,
                  category: selectedCats.length === 1 ? selectedCats[0] : '',
                  categories: selectedCats,
                  limit: pageSize,
                  offset: page * pageSize
                }
              },
              10000
            );
          } catch {
            res = await socket.request(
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
          }
          if (!alive) return;
          const p = asRec(res.payload);
          const rawList = asArr(p.recipes ?? p.items ?? p.results ?? p.entries);
          const normalized = rawList.map((r, i) => normalizeRecipeEntry(r, `srv-${page}-${i}`));
          setSearchSource('server');
          setResults(normalized);
          setTotalMatches(asNum(p.total ?? p.totalMatches ?? p.count, normalized.length));
          setSearchMs(Math.round((performance.now() - t0) * 10) / 10);
          setErr('');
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
  }, [
    activeFocus?.mode,
    activeFocus?.itemKey,
    activeFocus?.query,
    activeFocus?.category,
    hasLocalIndex,
    localMeta?.syncedAt,
    query,
    selectedCats,
    matchMode,
    pageSize,
    page,
    langRev
  ]);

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
            : '服务端配方索引当前为空，请先由管理员/主人点击「服务端重建索引」。'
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
      const catCounts = new Map<string, RecipeCategoryMeta>();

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
        const batch: RecipeItem[] = rawRecipes.map((r, j) => normalizeRecipeEntry(r, `c${i}-${j}`));

        for (const rec of batch) {
          const prev = catCounts.get(rec.cat);
          if (prev) {
            prev.count++;
          } else {
            catCounts.set(rec.cat, {
              id: rec.cat,
              name: rec.catLabel || rec.cat,
              enName: rec.catEnLabel,
              count: 1
            });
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

  function handleImportToPatternEditor(rec: RecipeItem) {
    const isCrafting = isCraftingRecipe(rec);
    const mode: 'crafting' | 'processing' = isCrafting ? 'crafting' : 'processing';

    const payload = {
      source: 'recipe',
      recipeId: rec.id,
      category: rec.cat,
      categoryName: rec.catLabel,
      mode,
      eut: rec.eut,
      durationTicks: rec.durationTicks,
      inputs: (rec.inputs || []).map((s, idx) => ({
        key: s.key,
        displayName: s.name,
        enName: s.enName,
        iconKey: s.iconKey,
        stackType: s.stackType,
        unit: s.unit || (s.fluid ? 'mB' : ''),
        count: Math.max(1, s.amount || 1),
        slot: s.slot ?? idx
      })),
      outputs: (rec.outputs || []).map((s, idx) => ({
        key: s.key,
        displayName: s.name,
        enName: s.enName,
        iconKey: s.iconKey,
        stackType: s.stackType,
        unit: s.unit || (s.fluid ? 'mB' : ''),
        count: Math.max(1, s.amount || 1),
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
        ? `Sent "${rec.outputs[0]?.name || rec.id}" to Pattern Editor.`
        : `已将「${rec.outputs[0]?.name || rec.id}」配方导入样板编辑器。`
    );
    onNavigate?.('patterns');
  }

  function handleAddToPlanner(rec: RecipeItem) {
    const out = rec.outputs[0];
    const title = out ? `${out.name} ×${out.amount}` : rec.catLabel;
    const inSummary = rec.inputs
      .slice(0, 6)
      .map((s) => `${s.name}×${s.fluid ? `${s.amount}mB` : s.amount}`)
      .join(' + ');
    const notes = `[${resolveCatDisplayLabel(rec.cat, rec.catLabel, rec.catEnLabel, isEn)}] ${rec.eut > 0 ? `${rec.eut} EU/t · ` : ''}${formatDuration(rec.durationTicks, isEn)} | 原料: ${inSummary}`;
    try {
      sessionStorage.setItem(
        'griddeck_planner_import',
        JSON.stringify({
          title,
          notes,
          key: out?.key || '',
          displayName: out?.name || title,
          iconKey: out?.iconKey || '',
          stackType: out?.stackType || 'item',
          amount: out?.amount || 1
        })
      );
    } catch {
      // ignore
    }
    onNavigate?.('planner');
  }

  function handleJumpToAeOrder(label: string, isFluid = false) {
    try {
      sessionStorage.setItem('griddeck_ae_order_search', label);
    } catch {
      // ignore
    }
    onNavigate?.('ordering', { stackFilter: isFluid ? 'fluid' : 'all' });
  }

  function toggleCategory(catId: string) {
    setSelectedCats((prev) => (prev.includes(catId) ? prev.filter((c) => c !== catId) : [...prev, catId]));
  }

  // Merge overview categories from serverMeta (preferred for latest Chinese labels) or localMeta
  const allCategories = useMemo<RecipeCategoryMeta[]>(() => {
    const src = (serverMeta?.categories?.length ? serverMeta.categories : localMeta?.categories) || [];
    return src.map((c) => ({
      ...c,
      name: resolveCatDisplayLabel(c.id, c.name, c.enName, isEn)
    }));
  }, [serverMeta, localMeta, isEn]);

  const filteredCategories = useMemo<RecipeCategoryMeta[]>(() => {
    let list = allCategories;
    if (coreOnlyCats && !catFilterText.trim()) {
      const cores = list
        .map((c) => ({ c, idx: getCoreCatIndex(c) }))
        .filter((x) => x.idx >= 0)
        .sort((a, b) => a.idx - b.idx || b.c.count - a.c.count)
        .map((x) => x.c);
      if (cores.length > 0) list = cores;
    }
    if (catFilterText.trim()) {
      list = list.filter((c) => matchesSearch(catFilterText, c.name, c.enName, c.id));
    }
    return list;
  }, [allCategories, coreOnlyCats, catFilterText]);

  const visibleCategories = showAllCats ? filteredCategories : filteredCategories.slice(0, 16);

  // Grouped view (按产物合并)
  const groupedResults = useMemo(() => {
    if (layout !== 'grouped') return [];
    const map = new Map<string, { groupKey: string; primary: RecipeStack | null; recipes: RecipeItem[] }>();
    for (const rec of results) {
      const primary = rec.outputs[0] || null;
      const gKey = primary ? `${primary.stackType}:${primary.key || primary.name}` : `no-out:${rec.id}`;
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

  function renderRecipeVisualBody(rec: RecipeItem) {
    const focusedKey = activeFocus?.itemKey;
    const tier = getVoltageTier(rec.eut);
    const totalEu = rec.eut > 0 && rec.durationTicks > 0 ? rec.eut * rec.durationTicks : 0;

    // 1. Genuine 3x3 Crafting Table Layout
    if (isCraftingRecipe(rec)) {
      const grid: Array<RecipeStack | null> = Array(9).fill(null);
      const overflow: RecipeStack[] = [];
      rec.inputs.forEach((inp) => {
        if (inp.slot !== undefined && inp.slot >= 0 && inp.slot < 9 && !grid[inp.slot]) {
          grid[inp.slot] = inp;
        } else {
          overflow.push(inp);
        }
      });
      overflow.forEach((inp) => {
        const emptyIdx = grid.findIndex((x) => x === null);
        if (emptyIdx >= 0) grid[emptyIdx] = inp;
      });

      return (
        <div style="display:flex;align-items:center;justify-content:center;flex-wrap:wrap;gap:14px;padding:4px 0;min-width:0">
          <div style="display:flex;flex-direction:column;align-items:center;gap:4px">
            <div class="nei-craft-3x3">
              {grid.map((cell, ci) =>
                cell ? (
                  <NeiSlot
                    key={`cg-${ci}`}
                    stack={cell}
                    focusedKey={focusedKey}
                    onLookupR={lookupStackR}
                    onLookupU={lookupStackU}
                    onHover={(s, x, y) => setHoveredSlot({ stack: s, x, y })}
                    onLeave={() => setHoveredSlot(null)}
                  />
                ) : (
                  <div key={`cg-empty-${ci}`} class="nei-slot empty" />
                )
              )}
            </div>
            {rec.shapeless && (
              <span class="badge b-info" style="font-size:0.85rem;padding:1px 6px">
                {isEn ? 'Shapeless' : '无序合成'}
              </span>
            )}
          </div>

          <div class="nei-process-center" style="min-width:86px">
            <NeiProgressArrow activeColor="var(--cyan)" />
            <span class="muted" style="font-size:0.85rem">
              {isEn ? '3×3 Craft' : '3×3 合成'}
            </span>
          </div>

          <div class="nei-slot-group">
            {rec.outputs.map((s, idx) => (
              <NeiSlot
                key={`co-${idx}`}
                stack={s}
                isOutput
                big={idx === 0}
                focusedKey={focusedKey}
                onLookupR={lookupStackR}
                onLookupU={lookupStackU}
                onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                onLeave={() => setHoveredSlot(null)}
              />
            ))}
          </div>
        </div>
      );
    }

    // 2. Furnace Smelting Layout
    if (isFurnaceRecipe(rec)) {
      const dur = rec.durationTicks > 0 ? rec.durationTicks : 200;
      return (
        <div style="display:flex;align-items:center;justify-content:center;flex-wrap:wrap;gap:16px;padding:8px 0;min-width:0">
          <div style="display:flex;flex-direction:column;align-items:center;gap:5px">
            <div class="nei-slot-group">
              {rec.inputs.map((s, idx) => (
                <NeiSlot
                  key={`fi-${idx}`}
                  stack={s}
                  focusedKey={focusedKey}
                  onLookupR={lookupStackR}
                  onLookupU={lookupStackU}
                  onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                  onLeave={() => setHoveredSlot(null)}
                />
              ))}
            </div>
            <FurnaceFlameIcon />
          </div>

          <div class="nei-process-center" style="min-width:92px">
            <NeiProgressArrow activeColor="var(--gt-mv)" />
            <span class="mono-sm" style="font-size:0.85rem;color:var(--gt-mv)">
              {(dur / 20).toFixed(1)}s
            </span>
          </div>

          <div class="nei-slot-group">
            {rec.outputs.map((s, idx) => (
              <NeiSlot
                key={`fo-${idx}`}
                stack={s}
                isOutput
                big={idx === 0}
                focusedKey={focusedKey}
                onLookupR={lookupStackR}
                onLookupU={lookupStackU}
                onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                onLeave={() => setHoveredSlot(null)}
              />
            ))}
          </div>
        </div>
      );
    }

    // 3. Authentic GT5U Machine Layout
    const itemInputs = rec.inputs.filter((s) => !s.fluid);
    const fluidInputs = rec.inputs.filter((s) => s.fluid);
    const itemOutputs = rec.outputs.filter((s) => !s.fluid);
    const fluidOutputs = rec.outputs.filter((s) => s.fluid);
    const isBlast = isBlastFurnaceRecipe(rec);

    return (
      <div class="nei-machine-grid">
        {/* LEFT: Item Inputs + Fluid Inputs */}
        <div style="display:flex;flex-direction:column;gap:6px;min-width:0">
          {itemInputs.length > 0 && (
            <div class="nei-slot-group">
              {itemInputs.map((s, idx) => (
                <NeiSlot
                  key={`ii-${idx}`}
                  stack={s}
                  focusedKey={focusedKey}
                  onLookupR={lookupStackR}
                  onLookupU={lookupStackU}
                  onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                  onLeave={() => setHoveredSlot(null)}
                />
              ))}
            </div>
          )}
          {fluidInputs.length > 0 && (
            <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap">
              <span class="muted" style="font-size:0.85rem;color:var(--cyan)">
                {isEn ? 'Fluid In' : '流体输入'}
              </span>
              <div class="nei-slot-group">
                {fluidInputs.map((s, idx) => (
                  <NeiSlot
                    key={`fli-${idx}`}
                    stack={s}
                    focusedKey={focusedKey}
                    onLookupR={lookupStackR}
                    onLookupU={lookupStackU}
                    onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                    onLeave={() => setHoveredSlot(null)}
                  />
                ))}
              </div>
            </div>
          )}
          {rec.inputs.length === 0 && <span class="muted" style="font-size:0.88rem">—</span>}
        </div>

        {/* CENTER: NEI Progress Arrow + Voltage Tier + Duration + Total EU + Furnace Heat */}
        <div class="nei-process-center">
          <NeiProgressArrow activeColor={tier?.color || 'var(--accent)'} />
          <div style="display:flex;align-items:center;justify-content:center;gap:4px;flex-wrap:wrap">
            {tier ? (
              <span
                class="badge"
                style={`color:${tier.color};border-color:${tier.border};background:${tier.bg};border-radius:3px;font-family:var(--mono);font-size:0.85rem;padding:1px 6px`}
              >
                {tier.name} · {formatCompactCount(rec.eut)} EU/t
                {rec.amps && rec.amps > 1 ? ` ×${rec.amps}A` : ''}
              </span>
            ) : (
              <span class="badge" style="border-radius:3px;font-family:var(--mono);font-size:0.85rem;padding:1px 6px">
                0 EU/t
              </span>
            )}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem">
            ⏱ {formatDuration(rec.durationTicks, isEn)} ({rec.durationTicks}t)
          </div>
          {totalEu > 0 && (
            <div class="muted mono-sm" style="font-size:0.85rem">
              ∑ {formatCompactCount(totalEu)} EU
            </div>
          )}
          {isBlast && rec.special > 0 ? (
            <span
              class="badge"
              style="color:var(--gt-mv);border-color:rgba(245,158,11,0.58);background:rgba(245,158,11,0.14);border-radius:3px;font-family:var(--mono);font-size:0.85rem;padding:1px 6px"
            >
              🔥 炉温 {rec.special} K
            </span>
          ) : rec.specialText ? (
            <span class="badge b-warn" style="font-size:0.85rem;padding:1px 6px">
              {rec.specialText}
            </span>
          ) : rec.special > 0 ? (
            <span class="badge b-warn" style="font-family:var(--mono);font-size:0.85rem;padding:1px 6px">
              {isEn ? `Special ${rec.special}` : `特殊值 ${rec.special}`}
            </span>
          ) : null}
        </div>

        {/* RIGHT: Item Outputs + Fluid Outputs */}
        <div style="display:flex;flex-direction:column;gap:6px;align-items:flex-end;min-width:0">
          {itemOutputs.length > 0 && (
            <div class="nei-slot-group" style="justify-content:flex-end">
              {itemOutputs.map((s, idx) => (
                <NeiSlot
                  key={`io-${idx}`}
                  stack={s}
                  isOutput
                  focusedKey={focusedKey}
                  onLookupR={lookupStackR}
                  onLookupU={lookupStackU}
                  onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                  onLeave={() => setHoveredSlot(null)}
                />
              ))}
            </div>
          )}
          {fluidOutputs.length > 0 && (
            <div style="display:flex;align-items:center;justify-content:flex-end;gap:6px;flex-wrap:wrap">
              <span class="muted" style="font-size:0.85rem;color:var(--cyan)">
                {isEn ? 'Fluid Out' : '流体输出'}
              </span>
              <div class="nei-slot-group" style="justify-content:flex-end">
                {fluidOutputs.map((s, idx) => (
                  <NeiSlot
                    key={`flo-${idx}`}
                    stack={s}
                    isOutput
                    focusedKey={focusedKey}
                    onLookupR={lookupStackR}
                    onLookupU={lookupStackU}
                    onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                    onLeave={() => setHoveredSlot(null)}
                  />
                ))}
              </div>
            </div>
          )}
          {rec.outputs.length === 0 && <span class="muted" style="font-size:0.88rem">—</span>}
        </div>
      </div>
    );
  }

  return (
    <div class="gd-recipes-root">
      {/* Page Banner (strict wrap, zero overflow) */}
      <div class="gd-page-banner" style="flex-wrap:wrap;gap:10px">
        <div style="flex:1 1 320px;min-width:0">
          <div class="gd-page-title" style="flex-wrap:wrap">
            <span class="gd-live-dot" />
            <Icon name="recipes" size={18} />
            <span>{isEn ? 'GTNH 2.9.0 NEI Recipe Explorer' : 'GTNH 2.9.0 NEI 配方与用途查询'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Left-click or press R for recipes, right-click or press U for uses, Backspace to go back. Live 32×32 pixel icons, 3×3 crafting grid, GT5U machine view & AE2 integration.'
              : '左键/R 查合成，右键/U 查用途，Backspace 返回上一级；支持实时像素图标、3×3 工作台、GT5U 机器槽位、中文/拼音检索与 AE 样板直导。'}
          </div>
        </div>
        <div style="display:flex;flex-wrap:wrap;align-items:center;gap:6px;max-width:100%">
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
                ? 'Sync to Browser'
                : '同步配方到浏览器'}
          </button>
          {canRebuild && (
            <button class="btn" disabled={rebuilding || syncProg.active} onClick={handleServerRebuild}>
              {rebuilding || serverMeta?.building
                ? isEn
                  ? 'Rebuilding…'
                  : '重建中…'
                : isEn
                  ? 'Rebuild Index'
                  : '服务端重建索引'}
            </button>
          )}
          {canClearServer && (
            <button
              class="btn danger"
              disabled={clearingServer || syncProg.active}
              onClick={() => setConfirmClearServer(true)}
            >
              {isEn ? 'Clear Server' : '清空服务端缓存'}
            </button>
          )}
          <button class="btn" disabled={metaLoading} onClick={refreshMeta}>
            {metaLoading ? '…' : isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {/* Responsive KPI Grid (auto-fit minmax 175px -> zero right-edge overflow at 1280px!) */}
      <div class="gd-recipes-kpi-grid">
        <div class="gd-kpi-card" style="border-left:3px solid var(--cyan)">
          <div class="gd-kpi-label">{isEn ? 'Server Recipe Index' : '服务端配方索引'}</div>
          <div class="gd-kpi-big c-cyan" style="font-size:1.43rem">
            {formatExactCount(serverMeta?.totalRecipes || 0)}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:4px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
            {serverMeta?.totalChunks || 0} {isEn ? 'chunks' : '分块'}
            {serverMeta?.diskSizeBytes ? ` · ${formatBytes(serverMeta.diskSizeBytes)}` : ''}
            {serverMeta?.building && <span class="badge b-warn" style="margin-left:5px">{isEn ? 'Building' : '构建中'}</span>}
          </div>
        </div>

        <div class="gd-kpi-card" style={`border-left:3px solid ${hasLocalIndex ? 'var(--green)' : 'var(--amber)'}`}>
          <div class="gd-kpi-label">{isEn ? 'Browser IndexedDB Cache' : '浏览器 IndexedDB 缓存'}</div>
          <div class="row" style="justify-content:space-between;align-items:baseline;gap:4px">
            <span class={`gd-kpi-big ${hasLocalIndex ? 'c-ok' : 'c-warn'}`} style="font-size:1.43rem">
              {formatExactCount(localCount)}
            </span>
            {hasLocalIndex && (
              <button class="btn btn-xs" onClick={handleClearLocal}>
                {isEn ? 'Clear' : '清空本地'}
              </button>
            )}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:4px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
            {localMeta?.syncedAt ? `${formatTime(localMeta.syncedAt)}` : isEn ? 'Not synced yet' : '尚未同步到本地'}
          </div>
        </div>

        <div class="gd-kpi-card" style={`border-left:3px solid ${hasLocalIndex && !needsSync ? 'var(--green)' : needsSync ? 'var(--amber)' : 'var(--cyan)'}`}>
          <div class="gd-kpi-label">{isEn ? 'Sync Status' : '修订同步状态'}</div>
          <div class="row" style="gap:6px;margin-top:2px">
            {hasLocalIndex && !needsSync ? (
              <span class="gd-pill pill-ok">{isEn ? 'UP TO DATE' : '已是最新'}</span>
            ) : needsSync ? (
              <span class="gd-pill pill-warn">{isEn ? 'SYNC RECOMMENDED' : '待同步更新'}</span>
            ) : (
              <span class="badge b-info">{isEn ? 'SERVER LIVE' : '服务端在线'}</span>
            )}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:5px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
            {isEn ? 'SRV' : '服务端'}: {serverMeta?.revision || '—'} · {isEn ? 'LOC' : '本地'}: {localMeta?.revision || '—'}
          </div>
        </div>

        <div class="gd-kpi-card" style={`border-left:3px solid ${activeFocus ? 'var(--accent)' : 'var(--gt-zpm)'}`}>
          <div class="gd-kpi-label">{isEn ? 'Query Matches' : '当前匹配与耗时'}</div>
          <div class="row" style="gap:6px;align-items:baseline">
            <span class="gd-kpi-big" style="font-size:1.43rem">
              {formatExactCount(totalMatches)}
            </span>
            <span class="muted mono-sm" style="font-size:0.85rem">
              ({searchMs} ms)
            </span>
          </div>
          <div style="margin-top:4px">
            <span class={`badge ${activeFocus ? 'b-warn' : searchSource === 'local' ? 'b-ok' : 'b-info'}`}>
              {activeFocus
                ? activeFocus.mode === 'output'
                  ? isEn ? 'NEI R · Recipes' : 'NEI R · 查合成'
                  : activeFocus.mode === 'input'
                    ? isEn ? 'NEI U · Uses' : 'NEI U · 查用途'
                    : isEn ? 'NEI Focus' : 'NEI 聚焦'
                : searchSource === 'local'
                  ? isEn ? 'Local IndexedDB' : '本地缓存检索'
                  : isEn ? 'Server Live' : '服务端在线检索'}
            </span>
          </div>
        </div>
      </div>

      {/* Sync Progress Bar */}
      {syncProg.active && (
        <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel-alt)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <div class="row" style="gap:8px;min-width:0">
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
        <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel-alt);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);border-left:3px solid var(--red);background:var(--panel-alt);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* NEI Navigation & History Breadcrumb Bar */}
      {(history.length > 0 || activeFocus) && (
        <div class="nei-nav-bar">
          <div class="row" style="gap:4px;flex-shrink:0">
            <button
              class="btn btn-xs"
              disabled={historyIdx < 0}
              title={isEn ? 'Back (Backspace)' : '后退 (Backspace)'}
              onClick={goBack}
            >
              ← {isEn ? 'Back' : '后退'}
            </button>
            <button
              class="btn btn-xs"
              disabled={historyIdx >= history.length - 1}
              onClick={goForward}
            >
              → {isEn ? 'Fwd' : '前进'}
            </button>
          </div>

          <div style="display:flex;align-items:center;flex-wrap:wrap;gap:4px;flex:1 1 180px;min-width:0">
            {history.slice(Math.max(0, history.length - 7)).map((item, relIdx) => {
              const absIdx = Math.max(0, history.length - 7) + relIdx;
              const isCur = absIdx === historyIdx;
              return (
                <div key={`${absIdx}-${item.mode}-${item.label}`} style="display:inline-flex;align-items:center;gap:4px;max-width:100%;min-width:0">
                  {relIdx > 0 && <span class="muted" style="font-size:0.85rem">→</span>}
                  <button
                    type="button"
                    class={`nei-crumb ${isCur ? 'active' : ''}`}
                    onClick={() => {
                      setHistoryIdx(absIdx);
                      setPage(0);
                    }}
                  >
                    <span
                      style={`font-family:var(--mono);font-weight:800;font-size:0.85rem;padding:0 4px;border-radius:3px;border:1px solid ${
                        item.mode === 'output'
                          ? 'rgba(56,189,248,0.45)'
                          : item.mode === 'input'
                            ? 'rgba(240,173,56,0.5)'
                            : 'var(--border-strong)'
                      };background:${
                        item.mode === 'output'
                          ? 'rgba(56,189,248,0.14)'
                          : item.mode === 'input'
                            ? 'var(--accent-dim)'
                            : 'var(--panel-elev)'
                      };color:${item.mode === 'output' ? 'var(--cyan)' : item.mode === 'input' ? 'var(--amber)' : 'var(--text)'}`}
                    >
                      {item.mode === 'output' ? 'R' : item.mode === 'input' ? 'U' : 'Q'}
                    </span>
                    {item.iconKey && (
                      <GameIcon iconKey={item.iconKey} label={item.label} size={16} isFluid={item.isFluid} />
                    )}
                    <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{item.label}</span>
                  </button>
                </div>
              );
            })}
          </div>

          <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;flex-shrink:0">
            {activeFocus && focusAeStock && (
              <span class={`badge ${focusAeStock.count > 0 ? 'b-ok' : 'b-warn'}`} style="font-family:var(--mono);font-size:0.85rem">
                AE: {formatCompactCount(focusAeStock.count, focusAeStock.unit)}
                {focusAeStock.craftable ? ' · 可合成' : ''}
              </span>
            )}
            {activeFocus && (
              <>
                <button
                  class="btn btn-xs"
                  onClick={() =>
                    pushNeiFocus({
                      ...activeFocus,
                      mode: activeFocus.mode === 'output' ? 'input' : 'output',
                      category: ''
                    })
                  }
                >
                  {activeFocus.mode === 'output'
                    ? isEn
                      ? 'Switch to Uses (U)'
                      : '切到查用途 U'
                    : isEn
                      ? 'Switch to Recipes (R)'
                      : '切到查合成 R'}
                </button>
                <button
                  class="btn btn-xs primary"
                  onClick={() => handleJumpToAeOrder(activeFocus.label, activeFocus.isFluid)}
                >
                  {isEn ? 'AE Order' : 'AE 下单'}
                </button>
              </>
            )}
            <button class="btn btn-xs danger" onClick={exitFocus}>
              ✕ {isEn ? 'Overview' : '返回总览'}
            </button>
          </div>
        </div>
      )}

      {/* Search & Machine Tabs Card */}
      <div class="card" style="padding:13px 15px;min-width:0;max-width:100%">
        {/* Search Bar + Mode + Layout (strict flex-wrap so buttons never clip!) */}
        <div style="display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin-bottom:10px;width:100%;min-width:0">
          <input
            type="text"
            style="flex:1 1 240px;min-width:0;max-width:100%"
            placeholder={
              isEn
                ? 'Search item, fluid, machine, or Pinyin (e.g. circuit, ebf, lbd)… Press Enter for NEI lookup'
                : '搜索物品、流体、机器或拼音首字母（如：钢锭、gd、高炉、聚乙烯）…'
            }
            value={query}
            onInput={(e) => {
              const v = (e.target as HTMLInputElement).value;
              setQuery(v);
              if (activeFocus) exitFocus();
            }}
            onCompositionEnd={(e) => {
              const v = (e.target as HTMLInputElement).value;
              setQuery(v);
              if (activeFocus) exitFocus();
            }}
          />
          {query && (
            <button class="btn btn-xs" onClick={() => setQuery('')}>
              {isEn ? 'Clear' : '清空'}
            </button>
          )}

          {/* Match Scope */}
          <div class="gd-seg" style="flex-shrink:0;max-width:100%">
            <button
              class={`gd-seg-btn ${!activeFocus && matchMode === 'all' ? 'active' : ''}`}
              onClick={() => {
                if (activeFocus) exitFocus();
                setMatchMode('all');
              }}
            >
              {isEn ? 'All' : '全部'}
            </button>
            <button
              class={`gd-seg-btn ${(!activeFocus && matchMode === 'output') || activeFocus?.mode === 'output' ? 'active' : ''}`}
              onClick={() => {
                if (activeFocus) {
                  pushNeiFocus({ ...activeFocus, mode: 'output', category: '' });
                } else {
                  setMatchMode('output');
                }
              }}
            >
              {isEn ? 'Recipes R' : '查合成 R'}
            </button>
            <button
              class={`gd-seg-btn ${(!activeFocus && matchMode === 'input') || activeFocus?.mode === 'input' ? 'active' : ''}`}
              onClick={() => {
                if (activeFocus) {
                  pushNeiFocus({ ...activeFocus, mode: 'input', category: '' });
                } else {
                  setMatchMode('input');
                }
              }}
            >
              {isEn ? 'Uses U' : '查用途 U'}
            </button>
          </div>

          {/* Layout Mode */}
          <div class="gd-seg" style="flex-shrink:0;max-width:100%">
            <button class={`gd-seg-btn ${layout === 'compact' ? 'active' : ''}`} onClick={() => setLayout('compact')}>
              {isEn ? 'Compact' : '缩略'}
            </button>
            <button class={`gd-seg-btn ${layout === 'detailed' ? 'active' : ''}`} onClick={() => setLayout('detailed')}>
              {isEn ? 'NEI View' : 'NEI 槽位'}
            </button>
            <button class={`gd-seg-btn ${layout === 'grouped' ? 'active' : ''}`} onClick={() => setLayout('grouped')}>
              {isEn ? 'Grouped' : '按产物合并'}
            </button>
          </div>
        </div>

        {/* NEI Focus Machine Tabs vs Overview Machine Category Tabs */}
        {activeFocus ? (
          <div style="border-top:1px solid var(--border);padding-top:9px">
            <div class="row" style="justify-content:space-between;margin-bottom:7px;gap:6px">
              <div class="row" style="gap:6px;min-width:0">
                <span class="badge b-info" style="font-size:0.85rem">
                  {activeFocus.mode === 'output'
                  ? isEn ? 'R · Crafting Machines' : 'R 合成来源机器'
                  : isEn ? 'U · Usage Machines' : 'U 消耗用途机器'}
                </span>
                <strong style="font-size:0.95rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                  {activeFocus.label}
                </strong>
              </div>
              <span class="muted" style="font-size:0.85rem">
                {isEn ? 'Click machine tab to filter' : '点击机器页签切换分类（仿游戏内 NEI 顶栏）'}
              </span>
            </div>
            <div style="display:flex;flex-wrap:wrap;gap:5px">
              <button
                class={`btn btn-xs ${!activeFocus.category ? 'active' : ''}`}
                onClick={() => selectFocusCategory('')}
              >
                {isEn ? 'All Machines' : '全部机器'} ({formatExactCount(focusCatTabs.reduce((acc, c) => acc + c.count, 0) || totalMatches)})
              </button>
              {focusCatTabs.map((ct) => {
                const active = activeFocus.category === ct.id;
                return (
                  <button
                    key={ct.id}
                    class={`btn btn-xs ${active ? 'active' : ''}`}
                    style="display:inline-flex;align-items:center;gap:5px"
                    onClick={() => selectFocusCategory(active ? '' : ct.id)}
                  >
                    {ct.iconKey && <GameIcon iconKey={ct.iconKey} label={ct.label} size={15} />}
                    <span>{ct.label}</span>
                    <span class="muted mono-sm" style="font-size:0.85rem">
                      ({ct.count})
                    </span>
                  </button>
                );
              })}
            </div>
          </div>
        ) : (
          <div style="border-top:1px solid var(--border);padding-top:9px">
            <div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px;margin-bottom:8px">
              <div style="display:flex;flex-wrap:wrap;align-items:center;gap:6px">
                <div class="gd-seg">
                  <button
                    class={`gd-seg-btn ${coreOnlyCats ? 'active' : ''}`}
                    onClick={() => setCoreOnlyCats(true)}
                  >
                    {isEn ? 'Core GT5U' : '核心 GT5U 机器'}
                  </button>
                  <button
                    class={`gd-seg-btn ${!coreOnlyCats ? 'active' : ''}`}
                    onClick={() => setCoreOnlyCats(false)}
                  >
                    {isEn ? `All (${allCategories.length})` : `全部机器 (${allCategories.length})`}
                  </button>
                </div>
                {selectedCats.length > 0 && (
                  <button class="btn btn-xs danger" onClick={() => setSelectedCats([])}>
                    {isEn ? `Reset (${selectedCats.length})` : `清空已选 (${selectedCats.length})`}
                  </button>
                )}
              </div>

              <div style="display:flex;flex-wrap:wrap;align-items:center;gap:6px">
                <input
                  type="text"
                  style="width:165px;max-width:100%;padding:4px 8px;font-size:0.88rem"
                  placeholder={isEn ? 'Filter machines…' : '筛选机器名称/拼音…'}
                  value={catFilterText}
                  onInput={(e) => setCatFilterText((e.target as HTMLInputElement).value)}
                  onCompositionEnd={(e) => setCatFilterText((e.target as HTMLInputElement).value)}
                />
                {filteredCategories.length > 16 && (
                  <button class="btn btn-xs" onClick={() => setShowAllCats((v) => !v)}>
                    {showAllCats
                      ? isEn
                        ? 'Collapse'
                        : '收起'
                      : isEn
                        ? `Show All (${filteredCategories.length})`
                        : `展开全部 (${filteredCategories.length})`}
                  </button>
                )}
              </div>
            </div>

            <div style="display:flex;flex-wrap:wrap;gap:5px">
              {visibleCategories.length === 0 ? (
                <span class="muted" style="font-size:0.88rem">
                  {isEn ? 'No machine categories loaded yet.' : '暂无机器分类，请刷新或等待服务端索引就绪。'}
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
                      {cat.iconKey && <GameIcon iconKey={cat.iconKey} label={cat.name} size={15} />}
                      <span>{cat.name}</span>
                      {cat.count > 0 && (
                        <span class="muted mono-sm" style="font-size:0.85rem">
                          {formatCompactCount(cat.count)}
                        </span>
                      )}
                    </button>
                  );
                })
              )}
            </div>
          </div>
        )}
      </div>

      {/* Results Area */}
      {searching ? (
        <div class="card muted" style="text-align:center;padding:34px">
          {isEn ? 'Searching NEI recipes…' : '正在检索配方…'}
        </div>
      ) : results.length === 0 ? (
        <div class="card muted" style="text-align:center;padding:36px">
          <div style="margin-bottom:8px">
            {activeFocus
              ? isEn
                ? `No ${activeFocus.mode === 'output' ? 'crafting recipes' : 'uses'} found for "${activeFocus.label}".`
                : `未找到「${activeFocus.label}」对应的${activeFocus.mode === 'output' ? '合成配方' : '用途配方'}。`
              : isEn
                ? 'No recipes match the current search and machine filters.'
                : '没有找到符合当前关键词与机器条件的配方。'}
          </div>
          {!hasLocalIndex && (serverMeta?.totalRecipes || 0) > 0 && (
            <button class="btn primary" onClick={handleSyncToBrowser}>
              {isEn ? 'Sync Recipes to Browser IndexedDB' : '立即同步全量配方至浏览器 IndexedDB'}
            </button>
          )}
        </div>
      ) : layout === 'compact' ? (
        /* COMPACT (缩略 NEI 卡片) LAYOUT */
        <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(min(300px,100%),1fr));gap:10px;margin-bottom:14px;width:100%">
          {results.map((rec) => {
            const tier = getVoltageTier(rec.eut);
            const catTitle = resolveCatDisplayLabel(rec.cat, rec.catLabel, rec.catEnLabel, isEn);
            return (
              <div
                key={rec.id}
                class="card"
                style={`margin-bottom:0;padding:11px 12px;display:flex;flex-direction:column;gap:8px;min-width:0;border-top:2px solid ${tier ? tier.color : 'var(--border-strong)'}`}
              >
                <div class="row" style="justify-content:space-between;gap:6px">
                  <span class="badge b-info" style="max-width:170px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                    {catTitle}
                  </span>
                  <div class="row" style="gap:4px">
                    {tier && (
                      <span
                        class="badge"
                        style={`color:${tier.color};border-color:${tier.border};background:${tier.bg};border-radius:3px;font-family:var(--mono);font-size:0.85rem`}
                      >
                        {tier.name} · {formatCompactCount(rec.eut)} EU/t
                      </span>
                    )}
                    {rec.durationTicks > 0 && (
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {(rec.durationTicks / 20).toFixed(1)}s
                      </span>
                    )}
                  </div>
                </div>

                <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                  <div class="nei-slot-group" style="flex:1;min-width:0">
                    {rec.inputs.slice(0, 6).map((s, idx) => (
                      <NeiSlot
                        key={`ci-${idx}`}
                        stack={s}
                        focusedKey={activeFocus?.itemKey}
                        onLookupR={lookupStackR}
                        onLookupU={lookupStackU}
                        onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                        onLeave={() => setHoveredSlot(null)}
                      />
                    ))}
                    {rec.inputs.length > 6 && (
                      <span class="muted mono-sm" style="font-size:0.85rem">+{rec.inputs.length - 6}</span>
                    )}
                  </div>
                  <span style="color:var(--accent);font-weight:800;font-size:1.14rem">➜</span>
                  <div class="nei-slot-group">
                    {rec.outputs.slice(0, 3).map((s, idx) => (
                      <NeiSlot
                        key={`co-${idx}`}
                        stack={s}
                        isOutput
                        focusedKey={activeFocus?.itemKey}
                        onLookupR={lookupStackR}
                        onLookupU={lookupStackU}
                        onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                        onLeave={() => setHoveredSlot(null)}
                      />
                    ))}
                  </div>
                </div>

                <div class="row" style="justify-content:space-between;border-top:1px dashed var(--border);padding-top:7px;gap:6px">
                  <span class="muted" style="font-size:0.85rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1;min-width:0">
                    {rec.outputs[0]?.name || rec.id}
                  </span>
                  <button
                    class="btn btn-xs primary"
                    disabled={browsingMode}
                    onClick={() => handleImportToPatternEditor(rec)}
                  >
                    {isEn ? 'Pattern' : '导入样板'}
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      ) : layout === 'detailed' ? (
        /* AUTHENTIC NEI DETAILED MACHINE/CRAFTING VIEW */
        <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(min(440px,100%),1fr));gap:10px;margin-bottom:14px;width:100%">
          {results.map((rec) => {
            const tier = getVoltageTier(rec.eut);
            const catTitle = resolveCatDisplayLabel(rec.cat, rec.catLabel, rec.catEnLabel, isEn);
            const primaryOut = rec.outputs[0];
            return (
              <div
                key={rec.id}
                class="card"
                style={`margin-bottom:0;padding:12px 14px;display:flex;flex-direction:column;gap:10px;min-width:0;border-top:2px solid ${tier ? tier.color : isFurnaceRecipe(rec) ? 'var(--gt-mv)' : 'var(--border-strong)'}`}
              >
                {/* Recipe Header */}
                <div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:6px;border-bottom:1px solid var(--border);padding-bottom:7px">
                  <div style="display:flex;align-items:center;gap:7px;min-width:0;flex:1">
                    <span class="badge b-info" style="font-size:0.85rem">
                      {catTitle}
                    </span>
                    {primaryOut && (
                      <strong style="font-size:0.95rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                        {primaryOut.name}
                        {primaryOut.amount > 1 ? ` ×${formatCompactCount(primaryOut.amount, primaryOut.unit)}` : ''}
                      </strong>
                    )}
                  </div>
                  {primaryOut?.enName && primaryOut.enName !== primaryOut.name && (
                    <span class="muted" style="font-size:0.85rem;max-width:180px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                      {primaryOut.enName}
                    </span>
                  )}
                </div>

                {/* Visual Recipe Body: 3x3 Crafting / Furnace / GT5U Machine */}
                {renderRecipeVisualBody(rec)}

                {/* Card Footer Actions */}
                <div style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:6px;border-top:1px dashed var(--border);padding-top:8px">
                  <div style="display:flex;flex-wrap:wrap;gap:5px">
                    <button
                      class="btn btn-xs primary"
                      disabled={browsingMode}
                      onClick={() => handleImportToPatternEditor(rec)}
                    >
                      {isEn ? 'To Pattern Editor' : '导入样板编辑器'}
                    </button>
                    <button
                      class="btn btn-xs"
                      disabled={browsingMode}
                      onClick={() => handleAddToPlanner(rec)}
                    >
                      {isEn ? '+ Planner' : '加入计划器'}
                    </button>
                    {primaryOut && (
                      <button
                        class="btn btn-xs"
                        onClick={() => handleJumpToAeOrder(primaryOut.name, primaryOut.fluid)}
                      >
                        {isEn ? 'AE Order' : 'AE 下单'}
                      </button>
                    )}
                  </div>
                  <div style="display:flex;flex-wrap:wrap;gap:5px">
                    {primaryOut && (
                      <button
                        class="btn btn-xs"
                        title={isEn ? 'Find all recipes using this output (U)' : '查看该产物作为原料的所有用途 (U)'}
                        onClick={() => lookupStackU(primaryOut)}
                      >
                        {isEn ? 'Uses (U)' : '查产物用途 U'}
                      </button>
                    )}
                    {primaryOut?.key && (
                      <button
                        class="btn btn-xs"
                        title={primaryOut.key}
                        onClick={() => {
                          navigator.clipboard?.writeText(primaryOut.key);
                          setNotice(isEn ? `Copied key: ${primaryOut.key}` : `已复制标识：${primaryOut.key}`);
                        }}
                      >
                        {isEn ? 'Copy Key' : '复制 Key'}
                      </button>
                    )}
                  </div>
                </div>
              </div>
            );
          })}
        </div>
      ) : (
        /* GROUPED BY OUTPUT (按产物合并) LAYOUT */
        <div style="display:flex;flex-direction:column;gap:10px;margin-bottom:14px;width:100%">
          {groupedResults.map((grp) => {
            const expanded = expandedGroups[grp.groupKey] !== false;
            return (
              <div key={grp.groupKey} class="card" style="margin-bottom:0;padding:12px 14px;min-width:0">
                <div
                  class="row"
                  style="justify-content:space-between;cursor:pointer;gap:8px"
                  onClick={() => setExpandedGroups((prev) => ({ ...prev, [grp.groupKey]: !expanded }))}
                >
                  <div class="row" style="gap:9px;min-width:0">
                    <span class="muted mono-sm">{expanded ? '▾' : '▸'}</span>
                    {grp.primary ? (
                      <>
                        <GameIcon
                          iconKey={grp.primary.iconKey}
                          label={grp.primary.name}
                          size={28}
                          isFluid={grp.primary.fluid}
                        />
                        <strong style="font-size:1rem">{grp.primary.name}</strong>
                      </>
                    ) : (
                      <strong>{isEn ? 'Unnamed Output' : '未命名产物'}</strong>
                    )}
                    <span class="gd-pill pill-ok">
                      {grp.recipes.length} {isEn ? 'routes' : '种配方路线'}
                    </span>
                  </div>
                  <span class="muted" style="font-size:0.88rem">
                    {expanded ? (isEn ? 'Collapse' : '点击折叠') : isEn ? 'Expand' : '点击展开'}
                  </span>
                </div>

                {expanded && (
                  <div style="display:flex;flex-direction:column;gap:8px;margin-top:10px;padding-top:10px;border-top:1px solid var(--border)">
                    {grp.recipes.map((rec) => {
                      const tier = getVoltageTier(rec.eut);
                      const catTitle = resolveCatDisplayLabel(rec.cat, rec.catLabel, rec.catEnLabel, isEn);
                      return (
                        <div key={rec.id} class="gd-list-row" style="flex-wrap:wrap;gap:10px;align-items:center">
                          <div style="display:flex;align-items:center;flex-wrap:wrap;gap:6px;min-width:0">
                            <span class="badge b-info">{catTitle}</span>
                            {tier && (
                              <span
                                class="badge"
                                style={`color:${tier.color};border-color:${tier.border};background:${tier.bg};border-radius:3px;font-family:var(--mono);font-size:0.85rem`}
                              >
                                {tier.name} {formatCompactCount(rec.eut)} EU/t
                              </span>
                            )}
                            <span class="muted mono-sm" style="font-size:0.85rem">
                              {formatDuration(rec.durationTicks, isEn)}
                            </span>
                          </div>
                          <div style="display:flex;align-items:center;flex-wrap:wrap;gap:6px;flex:1;min-width:0">
                            {rec.inputs.map((s, idx) => (
                              <NeiSlot
                                key={`gin-${idx}`}
                                stack={s}
                                focusedKey={activeFocus?.itemKey}
                                onLookupR={lookupStackR}
                                onLookupU={lookupStackU}
                                onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                                onLeave={() => setHoveredSlot(null)}
                              />
                            ))}
                            <span style="color:var(--accent);font-weight:800">➜</span>
                            {rec.outputs.map((s, idx) => (
                              <NeiSlot
                                key={`gout-${idx}`}
                                stack={s}
                                isOutput
                                focusedKey={activeFocus?.itemKey}
                                onLookupR={lookupStackR}
                                onLookupU={lookupStackU}
                                onHover={(st, x, y) => setHoveredSlot({ stack: st, x, y })}
                                onLeave={() => setHoveredSlot(null)}
                              />
                            ))}
                          </div>
                          <button
                            class="btn btn-xs primary"
                            disabled={browsingMode}
                            onClick={() => handleImportToPatternEditor(rec)}
                          >
                            {isEn ? 'To Pattern' : '导入样板'}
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
          <div class="muted mono-sm" style="font-size:0.92rem">
            {isEn
              ? `Showing ${page * pageSize + 1}–${Math.min(totalMatches, (page + 1) * pageSize)} of ${formatExactCount(totalMatches)}`
              : `显示第 ${page * pageSize + 1}–${Math.min(totalMatches, (page + 1) * pageSize)} 条，共 ${formatExactCount(totalMatches)} 条`}
          </div>
          <div class="row" style="gap:6px">
            <select
              style="padding:4px 8px;font-size:0.88rem"
              value={pageSize}
              onChange={(e) => setPageSize(Number((e.target as HTMLSelectElement).value) || 24)}
            >
              <option value={24}>24 / {isEn ? 'page' : '页'}</option>
              <option value={36}>36 / {isEn ? 'page' : '页'}</option>
              <option value={60}>60 / {isEn ? 'page' : '页'}</option>
              <option value={100}>100 / {isEn ? 'page' : '页'}</option>
            </select>
            <button class="btn btn-xs" disabled={page <= 0} onClick={() => setPage((p) => Math.max(0, p - 1))}>
              {isEn ? 'Prev' : '上一页'}
            </button>
            <span class="mono-sm" style="font-size:0.92rem">
              {page + 1} / {totalPages}
            </span>
            <button
              class="btn btn-xs"
              disabled={page + 1 >= totalPages}
              onClick={() => setPage((p) => Math.min(totalPages - 1, p + 1))}
            >
              {isEn ? 'Next' : '下一页'}
            </button>
          </div>
        </div>
      )}

      {/* Floating Crisp NEI Slot Tooltip */}
      {hoveredSlot && (
        <div
          class="ae-tooltip"
          style={`left:${Math.max(8, Math.min(window.innerWidth - 300, hoveredSlot.x + 14))}px;top:${Math.max(8, Math.min(window.innerHeight - 160, hoveredSlot.y + 14))}px;max-width:290px`}
        >
          <div class="row" style="gap:8px;flex-wrap:nowrap;margin-bottom:4px">
            <GameIcon
              iconKey={hoveredSlot.stack.iconKey}
              label={hoveredSlot.stack.name}
              size={24}
              isFluid={hoveredSlot.stack.fluid}
            />
            <div style="min-width:0">
              <div style="font-weight:700;color:#fff;font-size:0.95rem;word-break:break-word">
                {hoveredSlot.stack.name}
              </div>
              {hoveredSlot.stack.enName && hoveredSlot.stack.enName !== hoveredSlot.stack.name && (
                <div class="muted" style="font-size:0.85rem">{hoveredSlot.stack.enName}</div>
              )}
            </div>
          </div>

          <div style="font-size:0.88rem;color:var(--cyan);font-family:var(--mono)">
            {hoveredSlot.stack.catalyst || (!hoveredSlot.stack.fluid && hoveredSlot.stack.amount === 0)
              ? isEn
                ? 'Not Consumed (Circuit / Mold / Catalyst)'
                : '不消耗（编程电路 / 模具 / 催化剂）'
              : formatExactCount(hoveredSlot.stack.amount, hoveredSlot.stack.unit)}
          </div>

          {formatChancePct(hoveredSlot.stack.chance) && (
            <div style="font-size:0.85rem;color:var(--amber);margin-top:2px">
              {isEn ? 'Output Chance: ' : '产出概率：'}
              {formatChancePct(hoveredSlot.stack.chance)}
            </div>
          )}

          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:3px;word-break:break-all">
            {hoveredSlot.stack.key}
          </div>

          <div style="font-size:0.85rem;color:var(--accent);margin-top:5px;padding-top:4px;border-top:1px solid var(--border)">
            {isEn ? 'Left-click / R: Recipes · Right-click / U: Uses' : '左键 / R 查合成 · 右键 / U 查用途'}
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
