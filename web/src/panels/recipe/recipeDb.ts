import { matchesSearch } from '../ae/pinyin';

export const RECIPE_DB_NAME = 'griddeck_recipes_v1';
const RECIPE_DB_VERSION = 1;
const STORE_META = 'meta';
const STORE_RECIPES = 'recipes';

export interface RecipeStack {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: 'item' | 'fluid' | string;
  count: number;
  unit: string;
  chance?: number; // normalized 0..100 when < 100
  slot?: number;
}

export interface RecipeEntry {
  id: string;
  category: string;
  categoryName: string;
  machineName?: string;
  eut: number;
  durationTicks: number;
  specialValue?: number;
  specialText?: string;
  shapeless?: boolean;
  inputs: RecipeStack[];
  outputs: RecipeStack[];
}

export interface RecipeCategoryMeta {
  id: string;
  name: string;
  enName?: string;
  count: number;
  iconKey?: string;
}

export interface RecipeDbMeta {
  id: 'current';
  revision: string;
  totalRecipes: number;
  totalChunks: number;
  chunkSize?: number;
  categories: RecipeCategoryMeta[];
  syncedAt: number;
}

export interface RecipeSearchQuery {
  query?: string;
  categories?: string[];
  matchMode?: 'all' | 'output' | 'input';
  limit?: number;
  offset?: number;
}

export interface RecipeSearchResult {
  total: number;
  items: RecipeEntry[];
  elapsedMs: number;
}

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

function normalizeChance(raw: unknown): number | undefined {
  if (raw === null || raw === undefined || raw === '') return undefined;
  const n = asNum(raw, -1);
  if (n < 0) return undefined;
  // GT5U uses 0..10000 (10000 = 100%); some serializers send 0..1 or 0..100
  if (n > 100) {
    const pct = n / 100;
    return pct >= 100 ? undefined : Math.round(pct * 100) / 100;
  }
  if (n > 0 && n < 1) {
    return Math.round(n * 10000) / 100;
  }
  if (n >= 100) return undefined;
  return Math.round(n * 100) / 100;
}

export function normalizeRecipeStack(raw: unknown, defaultType: 'item' | 'fluid' = 'item'): RecipeStack {
  if (typeof raw === 'string') {
    return {
      key: raw,
      displayName: raw,
      iconKey: '',
      stackType: defaultType,
      count: defaultType === 'fluid' ? 1000 : 1,
      unit: defaultType === 'fluid' ? 'mB' : ''
    };
  }
  const r = asRec(raw);
  const rawType = asStr(r.stackType ?? r.type ?? r.kind, defaultType).toLowerCase();
  const isFluid =
    r.fluid === true ||
    rawType === 'fluid' ||
    Boolean(r.fluidName) ||
    asStr(r.unit).toLowerCase() === 'mb';
  const stackType: 'item' | 'fluid' = isFluid ? 'fluid' : 'item';
  const key = asStr(r.key ?? r.itemKey ?? r.fluidKey ?? r.id ?? r.fluidName ?? r.regName ?? r.name, '');
  const displayName = asStr(r.displayName ?? r.name ?? r.localizedName ?? r.fluidName ?? key, '?');
  const enName = asStr(r.enName ?? r.englishName ?? r.unlocalizedName ?? r.regName, '') || undefined;
  const iconKey = asStr(r.iconKey ?? r.icon, '');
  const rawAmt = r.amount !== undefined ? r.amount : r.count !== undefined ? r.count : r.stackSize !== undefined ? r.stackSize : r.qty;
  const count = rawAmt !== undefined && rawAmt !== null ? Math.max(0, asNum(rawAmt, 0)) : stackType === 'fluid' ? 1000 : 1;
  const unit = asStr(r.unit, stackType === 'fluid' ? 'mB' : '');
  const chance = normalizeChance(r.chance ?? r.outputChance ?? r.probability);
  const slot = r.slot !== undefined && r.slot !== null ? asNum(r.slot, -1) : undefined;

  return {
    key: key || `${stackType}:${displayName}`,
    displayName,
    enName,
    iconKey,
    stackType,
    count,
    unit,
    chance,
    slot: slot !== undefined && slot >= 0 ? slot : undefined
  };
}

export function normalizeRecipeEntry(raw: unknown, fallbackId = ''): RecipeEntry {
  const r = asRec(raw);
  const category = asStr(r.cat ?? r.category ?? r.categoryId ?? r.recipeMap ?? r.mapId ?? r.type, 'unknown');
  const categoryName = asStr(r.catLabel ?? r.categoryName ?? r.mapName ?? r.machineName ?? r.categoryLabel, category);
  const machineName = asStr(r.machineName ?? r.machine, '') || undefined;

  // Support both unified inputs/outputs AND split itemInputs/fluidInputs/itemOutputs/fluidOutputs
  const unifiedIn = asArr(r.inputs).map((x) => normalizeRecipeStack(x, 'item'));
  const itemIn = asArr(r.itemInputs ?? r.inputItems ?? r.grid).map((x) => normalizeRecipeStack(x, 'item'));
  const fluidIn = asArr(r.fluidInputs ?? r.inputFluids).map((x) => normalizeRecipeStack(x, 'fluid'));
  const inputs: RecipeStack[] = unifiedIn.length > 0 ? [...unifiedIn, ...fluidIn.filter((f) => !unifiedIn.some((u) => u.stackType === 'fluid' && u.key === f.key))] : [...itemIn, ...fluidIn];

  const unifiedOut = asArr(r.outputs).map((x) => normalizeRecipeStack(x, 'item'));
  const itemOut = asArr(r.itemOutputs ?? r.outputItems).map((x) => normalizeRecipeStack(x, 'item'));
  const fluidOut = asArr(r.fluidOutputs ?? r.outputFluids).map((x) => normalizeRecipeStack(x, 'fluid'));
  const singleOut = r.output ? [normalizeRecipeStack(r.output, 'item')] : [];
  const outputs: RecipeStack[] =
    unifiedOut.length > 0
      ? [...unifiedOut, ...fluidOut.filter((f) => !unifiedOut.some((u) => u.stackType === 'fluid' && u.key === f.key))]
      : [...itemOut, ...fluidOut, ...(itemOut.length === 0 && fluidOut.length === 0 ? singleOut : [])];

  const id = asStr(r.id ?? r.recipeId ?? r.uid, '') || fallbackId || `${category}:${outputs[0]?.key || 'out'}:${Math.random().toString(36).slice(2, 9)}`;
  const eut = Math.max(0, asNum(r.eut ?? r.euPerTick ?? r.eu_t ?? r.voltage, 0));
  const durationTicks = Math.max(0, asNum(r.durationTicks ?? r.duration ?? r.ticks ?? r.timeTicks, 0));
  const rawSpecial = r.special !== undefined && r.special !== null ? r.special : r.specialValue;
  const specialValue = rawSpecial !== undefined && rawSpecial !== null ? asNum(rawSpecial, 0) : undefined;
  const specialText = asStr(r.specialText ?? r.specialInfo, '') || undefined;
  const shapeless = typeof r.shapeless === 'boolean' ? r.shapeless : undefined;

  return {
    id,
    category,
    categoryName,
    machineName,
    eut,
    durationTicks,
    specialValue: specialValue && specialValue !== 0 ? specialValue : undefined,
    specialText,
    shapeless,
    inputs,
    outputs
  };
}

export function normalizeCategories(raw: unknown): RecipeCategoryMeta[] {
  if (Array.isArray(raw)) {
    return raw
      .map((item) => {
        if (typeof item === 'string') {
          return { id: item, name: item, count: 0 };
        }
        const r = asRec(item);
        const id = asStr(r.id ?? r.category ?? r.key ?? r.name, '');
        if (!id) return null;
        return {
          id,
          name: asStr(r.name ?? r.displayName ?? r.label, id),
          enName: asStr(r.enName ?? r.englishName, '') || undefined,
          count: Math.max(0, asNum(r.count ?? r.total ?? r.recipeCount, 0)),
          iconKey: asStr(r.iconKey ?? r.icon, '') || undefined
        } as RecipeCategoryMeta;
      })
      .filter((x): x is RecipeCategoryMeta => x !== null)
      .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
  }
  if (raw && typeof raw === 'object') {
    return Object.entries(raw as Record<string, unknown>)
      .map(([k, v]) => ({
        id: k,
        name: k,
        count: Math.max(0, asNum(v, 0))
      }))
      .sort((a, b) => b.count - a.count || a.name.localeCompare(b.name));
  }
  return [];
}

let dbPromise: Promise<IDBDatabase> | null = null;
let memoryCache: RecipeEntry[] | null = null;

export function isIndexedDbSupported(): boolean {
  return typeof indexedDB !== 'undefined';
}

function invalidateMemoryCache(): void {
  memoryCache = null;
}

export function openRecipeDb(): Promise<IDBDatabase> {
  if (!isIndexedDbSupported()) {
    return Promise.reject(new Error('当前浏览器不支持 IndexedDB'));
  }
  if (dbPromise) return dbPromise;

  dbPromise = new Promise<IDBDatabase>((resolve, reject) => {
    const req = indexedDB.open(RECIPE_DB_NAME, RECIPE_DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(STORE_META)) {
        db.createObjectStore(STORE_META, { keyPath: 'id' });
      }
      if (!db.objectStoreNames.contains(STORE_RECIPES)) {
        const store = db.createObjectStore(STORE_RECIPES, { keyPath: 'id' });
        store.createIndex('by_category', 'category', { unique: false });
      }
    };
    req.onsuccess = () => {
      const db = req.result;
      db.onversionchange = () => {
        db.close();
        dbPromise = null;
        invalidateMemoryCache();
      };
      resolve(db);
    };
    req.onerror = () => {
      dbPromise = null;
      reject(req.error || new Error('打开 IndexedDB 失败'));
    };
  });

  return dbPromise;
}

export async function getMeta(): Promise<RecipeDbMeta | null> {
  if (!isIndexedDbSupported()) return null;
  const db = await openRecipeDb();
  return new Promise<RecipeDbMeta | null>((resolve, reject) => {
    const tx = db.transaction(STORE_META, 'readonly');
    const store = tx.objectStore(STORE_META);
    const req = store.get('current');
    req.onsuccess = () => {
      const val = req.result as RecipeDbMeta | undefined;
      resolve(val || null);
    };
    req.onerror = () => reject(req.error || new Error('读取配方元数据失败'));
  });
}

export async function setMeta(meta: Omit<RecipeDbMeta, 'id'>): Promise<void> {
  const db = await openRecipeDb();
  const record: RecipeDbMeta = {
    id: 'current',
    revision: meta.revision,
    totalRecipes: meta.totalRecipes,
    totalChunks: meta.totalChunks,
    chunkSize: meta.chunkSize,
    categories: meta.categories || [],
    syncedAt: meta.syncedAt || Date.now()
  };
  return new Promise<void>((resolve, reject) => {
    const tx = db.transaction(STORE_META, 'readwrite');
    tx.objectStore(STORE_META).put(record);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error || new Error('保存配方元数据失败'));
    tx.onabort = () => reject(tx.error || new Error('保存配方元数据中止'));
  });
}

export async function clearAll(): Promise<void> {
  invalidateMemoryCache();
  if (!isIndexedDbSupported()) return;
  const db = await openRecipeDb();
  return new Promise<void>((resolve, reject) => {
    const tx = db.transaction([STORE_META, STORE_RECIPES], 'readwrite');
    tx.objectStore(STORE_META).clear();
    tx.objectStore(STORE_RECIPES).clear();
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error || new Error('清空本地配方库失败'));
    tx.onabort = () => reject(tx.error || new Error('清空本地配方库中止'));
  });
}

export async function putBatch(recipes: RecipeEntry[]): Promise<number> {
  invalidateMemoryCache();
  if (!recipes || recipes.length === 0) return 0;
  const db = await openRecipeDb();
  return new Promise<number>((resolve, reject) => {
    const tx = db.transaction(STORE_RECIPES, 'readwrite');
    const store = tx.objectStore(STORE_RECIPES);
    let written = 0;
    for (let i = 0; i < recipes.length; i++) {
      const rec = recipes[i];
      if (!rec || !rec.id) continue;
      store.put(rec);
      written++;
    }
    tx.oncomplete = () => resolve(written);
    tx.onerror = () => reject(tx.error || new Error('写入配方批次失败'));
    tx.onabort = () => reject(tx.error || new Error('写入配方批次中止'));
  });
}

export async function countLocalRecipes(): Promise<number> {
  if (!isIndexedDbSupported()) return 0;
  if (memoryCache) return memoryCache.length;
  const db = await openRecipeDb();
  return new Promise<number>((resolve, reject) => {
    const tx = db.transaction(STORE_RECIPES, 'readonly');
    const req = tx.objectStore(STORE_RECIPES).count();
    req.onsuccess = () => resolve(typeof req.result === 'number' ? req.result : 0);
    req.onerror = () => reject(req.error || new Error('统计本地配方数失败'));
  });
}

async function loadAllIntoMemory(): Promise<RecipeEntry[]> {
  if (memoryCache) return memoryCache;
  const db = await openRecipeDb();
  const list = await new Promise<RecipeEntry[]>((resolve, reject) => {
    const tx = db.transaction(STORE_RECIPES, 'readonly');
    const req = tx.objectStore(STORE_RECIPES).getAll();
    req.onsuccess = () => resolve(Array.isArray(req.result) ? (req.result as RecipeEntry[]) : []);
    req.onerror = () => reject(req.error || new Error('读取本地配方缓存失败'));
  });
  memoryCache = list;
  return list;
}

function recipeMatchesQuery(rec: RecipeEntry, query: string, matchMode: 'all' | 'output' | 'input'): boolean {
  const fields: Array<string | undefined> = [];
  if (matchMode === 'all' || matchMode === 'output') {
    for (const o of rec.outputs || []) {
      fields.push(o.displayName, o.enName, o.key);
    }
  }
  if (matchMode === 'all' || matchMode === 'input') {
    for (const inp of rec.inputs || []) {
      fields.push(inp.displayName, inp.enName, inp.key);
    }
  }
  if (matchMode === 'all') {
    fields.push(rec.categoryName, rec.category, rec.machineName, rec.specialText);
  }
  return matchesSearch(query, ...fields);
}

export async function searchLocal(params: RecipeSearchQuery = {}): Promise<RecipeSearchResult> {
  const t0 = performance.now();
  const query = (params.query || '').trim();
  const categories = params.categories && params.categories.length > 0 ? new Set(params.categories) : null;
  const matchMode = params.matchMode || 'all';
  const limit = Math.max(1, Math.min(500, params.limit ?? 48));
  const offset = Math.max(0, params.offset ?? 0);

  if (!isIndexedDbSupported()) {
    return { total: 0, items: [], elapsedMs: 0 };
  }

  const all = await loadAllIntoMemory();
  if (!query && !categories) {
    const items = all.slice(offset, offset + limit);
    return {
      total: all.length,
      items,
      elapsedMs: Math.round((performance.now() - t0) * 10) / 10
    };
  }

  const matched: RecipeEntry[] = [];
  for (let i = 0; i < all.length; i++) {
    const rec = all[i];
    if (categories && !categories.has(rec.category)) continue;
    if (query && !recipeMatchesQuery(rec, query, matchMode)) continue;
    matched.push(rec);
  }

  return {
    total: matched.length,
    items: matched.slice(offset, offset + limit),
    elapsedMs: Math.round((performance.now() - t0) * 10) / 10
  };
}
