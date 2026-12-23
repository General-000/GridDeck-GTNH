import { matchesSearch } from '../ae/pinyin';

export const RECIPE_DB_NAME = 'griddeck_recipes_v1';
const RECIPE_DB_VERSION = 2;
const STORE_META = 'meta';
const STORE_RECIPES = 'recipes';

export interface RecipeStack {
  key: string;
  iconKey: string;
  name: string;
  displayName: string; // alias kept in sync with `name`
  enName?: string;
  unlocName?: string;
  regName: string;
  meta: number;
  amount: number;
  count: number; // alias kept in sync with `amount`
  fluid: boolean;
  stackType: 'item' | 'fluid' | string;
  unit: string;
  slot?: number;
  /** GT5U basis points 0..10000 (10000 = 100%, 5000 = 50%, 250 = 2.5%) */
  chance?: number;
  catalyst?: boolean;
}

export interface RecipeItem {
  id: string;
  cat: string;
  catLabel: string;
  catEnLabel?: string;
  // Backward-compatible aliases
  category: string;
  categoryName: string;
  machineName?: string;
  eut: number;
  durationTicks: number;
  special: number;
  specialValue?: number;
  specialText?: string;
  gridWidth?: number;
  gridHeight?: number;
  shapeless?: boolean;
  amps?: number;
  inputs: RecipeStack[];
  outputs: RecipeStack[];
  searchText: string;
}

export type RecipeEntry = RecipeItem;

export interface RecipeCategoryMeta {
  id: string;
  name: string;
  enName?: string;
  count: number;
  iconKey?: string;
  core?: boolean;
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
  itemKey?: string;
  categories?: string[];
  matchMode?: 'all' | 'output' | 'input';
  limit?: number;
  offset?: number;
}

export interface RecipeSearchResult {
  total: number;
  items: RecipeItem[];
  categoryCounts: Record<string, number>;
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

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function normalizeChanceBasisPoints(raw: unknown): number | undefined {
  if (raw === null || raw === undefined || raw === '') return undefined;
  const n = asNum(raw, -1);
  if (n <= 0) return undefined;
  // Fractions 0 < n < 1 -> convert to basis points (0..10000)
  if (n > 0 && n < 1) {
    return Math.round(n * 10000);
  }
  // GT5U native basis points 1..10000
  if (n >= 10000) return undefined;
  return Math.round(n);
}

export function formatChancePct(chance?: number): string | null {
  if (chance === undefined || chance <= 0 || chance >= 10000) return null;
  const pct = chance / 100;
  const clean = Number(pct.toFixed(2));
  return `${clean}%`;
}

function parseRegAndMetaFromKey(key: string): { regName: string; meta: number } {
  if (!key) return { regName: '', meta: 0 };
  let rest = key;
  if (rest.startsWith('item:') || rest.startsWith('fluid:')) {
    rest = rest.slice(rest.indexOf(':') + 1);
  }
  // Support regName@meta or regName:meta (only when trailing segment is integer after mod:name)
  const atIdx = rest.lastIndexOf('@');
  if (atIdx > 0) {
    const m = Number(rest.slice(atIdx + 1).split('#')[0]);
    return { regName: rest.slice(0, atIdx), meta: Number.isFinite(m) ? m : 0 };
  }
  const parts = rest.split(':');
  if (parts.length >= 3 && /^\d+$/.test(parts[parts.length - 1])) {
    const meta = Number(parts.pop());
    return { regName: parts.join(':'), meta };
  }
  return { regName: rest, meta: 0 };
}

export function normalizeRecipeStack(raw: unknown, defaultType: 'item' | 'fluid' = 'item'): RecipeStack {
  if (typeof raw === 'string') {
    const isFl = defaultType === 'fluid' || raw.startsWith('fluid:');
    const parsed = parseRegAndMetaFromKey(raw);
    const amt = isFl ? 1000 : 1;
    return {
      key: raw,
      iconKey: raw,
      name: raw,
      displayName: raw,
      regName: parsed.regName,
      meta: parsed.meta,
      amount: amt,
      count: amt,
      fluid: isFl,
      stackType: isFl ? 'fluid' : 'item',
      unit: isFl ? 'mB' : ''
    };
  }
  const r = asRec(raw);
  const rawType = asStr(r.stackType ?? r.type ?? r.kind, defaultType).toLowerCase();
  const fluid =
    r.fluid === true ||
    rawType === 'fluid' ||
    Boolean(r.fluidName) ||
    asStr(r.unit).toLowerCase() === 'mb' ||
    asStr(r.key).startsWith('fluid:');
  const stackType: 'item' | 'fluid' = fluid ? 'fluid' : 'item';
  const key = asStr(r.key ?? r.itemKey ?? r.fluidKey ?? r.id ?? r.fluidName ?? r.regName ?? r.name, '');
  const name = asStr(r.name ?? r.displayName ?? r.localizedName ?? r.fluidName ?? key, '?');
  const enName = asStr(r.enName ?? r.englishName, '') || undefined;
  const unlocName = asStr(r.unlocName ?? r.unlocalizedName, '') || undefined;
  const parsedKey = parseRegAndMetaFromKey(key);
  const regName = asStr(r.regName ?? r.registryName, parsedKey.regName);
  const meta = Math.max(0, asNum(r.meta ?? r.damage, parsedKey.meta));
  const iconKey = asStr(r.iconKey ?? r.icon, key);
  const rawAmt =
    r.amount !== undefined
      ? r.amount
      : r.count !== undefined
        ? r.count
        : r.stackSize !== undefined
          ? r.stackSize
          : r.qty;
  const amount =
    rawAmt !== undefined && rawAmt !== null
      ? Math.max(0, asNum(rawAmt, 0))
      : fluid
        ? 1000
        : 1;
  const unit = asStr(r.unit, fluid ? 'mB' : '');
  const chance = normalizeChanceBasisPoints(r.chance ?? r.outputChance ?? r.probability);
  const slotRaw = r.slot !== undefined && r.slot !== null ? asNum(r.slot, -1) : -1;
  const catalyst =
    typeof r.catalyst === 'boolean'
      ? r.catalyst
      : typeof r.notConsumed === 'boolean'
        ? r.notConsumed
        : amount === 0 && !fluid
          ? true
          : undefined;

  return {
    key: key || `${stackType}:${name}`,
    iconKey,
    name,
    displayName: name,
    enName,
    unlocName,
    regName,
    meta,
    amount,
    count: amount,
    fluid,
    stackType,
    unit,
    slot: slotRaw >= 0 ? slotRaw : undefined,
    chance,
    catalyst
  };
}

export function buildRecipeSearchText(rec: {
  cat: string;
  catLabel: string;
  catEnLabel?: string;
  machineName?: string;
  specialText?: string;
  inputs: RecipeStack[];
  outputs: RecipeStack[];
}): string {
  const parts: string[] = [rec.cat, rec.catLabel];
  if (rec.catEnLabel) parts.push(rec.catEnLabel);
  if (rec.machineName) parts.push(rec.machineName);
  if (rec.specialText) parts.push(rec.specialText);
  for (const s of rec.outputs) {
    parts.push(s.name);
    if (s.enName) parts.push(s.enName);
    if (s.unlocName) parts.push(s.unlocName);
    if (s.regName) parts.push(s.regName);
    parts.push(s.key);
  }
  for (const s of rec.inputs) {
    parts.push(s.name);
    if (s.enName) parts.push(s.enName);
    if (s.unlocName) parts.push(s.unlocName);
    if (s.regName) parts.push(s.regName);
    parts.push(s.key);
  }
  return parts.filter(Boolean).join(' ').toLowerCase();
}

export function normalizeRecipeEntry(raw: unknown, fallbackId = ''): RecipeItem {
  const r = asRec(raw);
  const cat = asStr(r.cat ?? r.category ?? r.categoryId ?? r.recipeMap ?? r.mapId ?? r.type, 'unknown');
  const catLabel = asStr(r.catLabel ?? r.categoryName ?? r.mapName ?? r.machineName ?? r.categoryLabel, cat);
  const catEnLabel = asStr(r.catEnLabel ?? r.categoryEnName ?? r.enCatLabel, '') || undefined;
  const machineName = asStr(r.machineName ?? r.machine, '') || undefined;

  // Support both unified inputs/outputs AND split itemInputs/fluidInputs/itemOutputs/fluidOutputs
  const unifiedIn = asArr(r.inputs).map((x) => normalizeRecipeStack(x, 'item'));
  const itemIn = asArr(r.itemInputs ?? r.inputItems ?? r.grid).map((x) => normalizeRecipeStack(x, 'item'));
  const fluidIn = asArr(r.fluidInputs ?? r.inputFluids).map((x) => normalizeRecipeStack(x, 'fluid'));
  const inputs: RecipeStack[] =
    unifiedIn.length > 0
      ? [...unifiedIn, ...fluidIn.filter((f) => !unifiedIn.some((u) => u.fluid && u.key === f.key))]
      : [...itemIn, ...fluidIn];

  const unifiedOut = asArr(r.outputs).map((x) => normalizeRecipeStack(x, 'item'));
  const itemOut = asArr(r.itemOutputs ?? r.outputItems).map((x) => normalizeRecipeStack(x, 'item'));
  const fluidOut = asArr(r.fluidOutputs ?? r.outputFluids).map((x) => normalizeRecipeStack(x, 'fluid'));
  const singleOut = r.output ? [normalizeRecipeStack(r.output, 'item')] : [];
  const outputs: RecipeStack[] =
    unifiedOut.length > 0
      ? [...unifiedOut, ...fluidOut.filter((f) => !unifiedOut.some((u) => u.fluid && u.key === f.key))]
      : [...itemOut, ...fluidOut, ...(itemOut.length === 0 && fluidOut.length === 0 ? singleOut : [])];

  const id =
    asStr(r.id ?? r.recipeId ?? r.uid, '') ||
    fallbackId ||
    `${cat}:${outputs[0]?.key || 'out'}:${Math.random().toString(36).slice(2, 9)}`;
  const eut = Math.max(0, asNum(r.eut ?? r.euPerTick ?? r.eu_t ?? r.voltage, 0));
  const durationTicks = Math.max(0, asNum(r.durationTicks ?? r.duration ?? r.ticks ?? r.timeTicks, 0));
  const rawSpecial = r.special !== undefined && r.special !== null ? r.special : r.specialValue;
  const special = rawSpecial !== undefined && rawSpecial !== null ? asNum(rawSpecial, 0) : 0;
  const specialText = asStr(r.specialText ?? r.specialInfo, '') || undefined;
  const gridWidth = r.gridWidth !== undefined ? asNum(r.gridWidth, 0) || undefined : undefined;
  const gridHeight = r.gridHeight !== undefined ? asNum(r.gridHeight, 0) || undefined : undefined;
  const shapeless = typeof r.shapeless === 'boolean' ? r.shapeless : undefined;
  const amps = r.amps !== undefined ? asNum(r.amps, 0) || undefined : undefined;

  const searchText =
    asStr(r.searchText, '').toLowerCase() ||
    buildRecipeSearchText({ cat, catLabel, catEnLabel, machineName, specialText, inputs, outputs });

  return {
    id,
    cat,
    catLabel,
    catEnLabel,
    category: cat,
    categoryName: catLabel,
    machineName,
    eut,
    durationTicks,
    special,
    specialValue: special !== 0 ? special : undefined,
    specialText,
    gridWidth,
    gridHeight,
    shapeless,
    amps,
    inputs,
    outputs,
    searchText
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
        const id = asStr(r.id ?? r.cat ?? r.category ?? r.key ?? r.name, '');
        if (!id) return null;
        return {
          id,
          name: asStr(r.label ?? r.catLabel ?? r.name ?? r.displayName, id),
          enName: asStr(r.enLabel ?? r.catEnLabel ?? r.enName ?? r.englishName, '') || undefined,
          count: Math.max(0, asNum(r.count ?? r.total ?? r.recipeCount, 0)),
          iconKey: asStr(r.iconKey ?? r.icon, '') || undefined,
          core: typeof r.core === 'boolean' ? r.core : asBool(r.isCore, false) ? true : undefined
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
let memoryCache: RecipeItem[] | null = null;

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
    req.onupgradeneeded = (ev) => {
      const db = req.result;
      const oldVersion = ev.oldVersion || 0;
      // Cleanly migrate v1 -> v2 schema so enriched searchText/slot/enName fields are guaranteed
      if (oldVersion > 0 && oldVersion < 2) {
        if (db.objectStoreNames.contains(STORE_META)) {
          db.deleteObjectStore(STORE_META);
        }
        if (db.objectStoreNames.contains(STORE_RECIPES)) {
          db.deleteObjectStore(STORE_RECIPES);
        }
      }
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

export async function putBatch(recipes: RecipeItem[]): Promise<number> {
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

async function loadAllIntoMemory(): Promise<RecipeItem[]> {
  if (memoryCache) return memoryCache;
  const db = await openRecipeDb();
  const list = await new Promise<RecipeItem[]>((resolve, reject) => {
    const tx = db.transaction(STORE_RECIPES, 'readonly');
    const req = tx.objectStore(STORE_RECIPES).getAll();
    req.onsuccess = () => resolve(Array.isArray(req.result) ? (req.result as RecipeItem[]) : []);
    req.onerror = () => reject(req.error || new Error('读取本地配方缓存失败'));
  });
  memoryCache = list;
  return list;
}

function stackMatchesItemKey(s: RecipeStack, targetKey: string): boolean {
  if (!targetKey) return false;
  if (s.key === targetKey || s.iconKey === targetKey) return true;
  // Normalize optional item:/fluid: prefix differences
  const strip = (k: string) => k.replace(/^(item|fluid):/, '');
  return strip(s.key) === strip(targetKey);
}

function recipeMatchesItemKey(rec: RecipeItem, itemKey: string, matchMode: 'all' | 'output' | 'input'): boolean {
  if (matchMode === 'all' || matchMode === 'output') {
    for (const o of rec.outputs || []) {
      if (stackMatchesItemKey(o, itemKey)) return true;
    }
  }
  if (matchMode === 'all' || matchMode === 'input') {
    for (const inp of rec.inputs || []) {
      if (stackMatchesItemKey(inp, itemKey)) return true;
    }
  }
  return false;
}

function recipeMatchesQuery(rec: RecipeItem, query: string, matchMode: 'all' | 'output' | 'input'): boolean {
  const fields: Array<string | undefined> = [];
  if (matchMode === 'all' || matchMode === 'output') {
    for (const o of rec.outputs || []) {
      fields.push(o.name, o.enName, o.unlocName, o.regName, o.key);
    }
  }
  if (matchMode === 'all' || matchMode === 'input') {
    for (const inp of rec.inputs || []) {
      fields.push(inp.name, inp.enName, inp.unlocName, inp.regName, inp.key);
    }
  }
  if (matchMode === 'all') {
    fields.push(rec.catLabel, rec.catEnLabel, rec.cat, rec.machineName, rec.specialText, rec.searchText);
  }
  return matchesSearch(query, ...fields);
}

export async function searchLocal(params: RecipeSearchQuery = {}): Promise<RecipeSearchResult> {
  const t0 = performance.now();
  const query = (params.query || '').trim();
  const itemKey = (params.itemKey || '').trim();
  const categories = params.categories && params.categories.length > 0 ? new Set(params.categories) : null;
  const matchMode = params.matchMode || 'all';
  const limit = Math.max(1, Math.min(500, params.limit ?? 48));
  const offset = Math.max(0, params.offset ?? 0);

  if (!isIndexedDbSupported()) {
    return { total: 0, items: [], categoryCounts: {}, elapsedMs: 0 };
  }

  const all = await loadAllIntoMemory();
  const categoryCounts: Record<string, number> = {};

  if (!query && !itemKey && !categories) {
    for (let i = 0; i < all.length; i++) {
      const c = all[i].cat || all[i].category;
      categoryCounts[c] = (categoryCounts[c] || 0) + 1;
    }
    const items = all.slice(offset, offset + limit);
    return {
      total: all.length,
      items,
      categoryCounts,
      elapsedMs: Math.round((performance.now() - t0) * 10) / 10
    };
  }

  const matched: RecipeItem[] = [];
  for (let i = 0; i < all.length; i++) {
    const rec = all[i];
    if (itemKey) {
      if (!recipeMatchesItemKey(rec, itemKey, matchMode)) continue;
    } else if (query) {
      if (!recipeMatchesQuery(rec, query, matchMode)) continue;
    }
    const catId = rec.cat || rec.category;
    categoryCounts[catId] = (categoryCounts[catId] || 0) + 1;
    if (categories && !categories.has(catId)) continue;
    matched.push(rec);
  }

  return {
    total: matched.length,
    items: matched.slice(offset, offset + limit),
    categoryCounts,
    elapsedMs: Math.round((performance.now() - t0) * 10) / 10
  };
}
