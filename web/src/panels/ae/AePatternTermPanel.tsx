import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asRec, asStr } from '../../core/parse';
import { AeStackEntry } from './AeSlotGrid';
import { AeTerminalAccess, GridSlotItem } from './AeCraftingTermPanel';
import { matchesSearch } from './pinyin';
import { formatCompactCount } from './format';

export interface PatternDraftSlot {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  count: number;
}

export interface PatternDraft {
  mode: 'crafting' | 'processing';
  craftGrid?: Array<GridSlotItem | null>;
  procInputs?: PatternDraftSlot[];
  procOutputs?: PatternDraftSlot[];
}

interface AeCatalogEntry {
  key: string;
  iconKey: string;
  displayName: string;
  enName?: string;
  modId: string;
  regName: string;
  meta: number;
  stackType: string;
  unit: string;
  inStock: number;
}

interface InterfaceTargetOption {
  interfaceId: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  freeSlots: number;
}

interface Props {
  bridgeId: string;
  items: AeStackEntry[];
  access: AeTerminalAccess | null;
  isOp: boolean;
  supportsUltimate: boolean;
  initialDraft: PatternDraft | null;
  lang?: UiLang;
  onDraftConsumed: () => void;
  onToggleOverride: (nextRequirePhysical: boolean) => void;
  onRefreshAccess: () => void;
  onNotify: (msg: string) => void;
}

export function AePatternTermPanel({
  bridgeId,
  items,
  access,
  isOp,
  supportsUltimate,
  initialDraft,
  lang,
  onDraftConsumed,
  onToggleOverride,
  onRefreshAccess,
  onNotify
}: Props) {
  const [mode, setMode] = useState<'crafting' | 'processing'>('crafting');
  const [craftGrid, setCraftGrid] = useState<Array<GridSlotItem | null>>(() => Array(9).fill(null));
  const [selectedCraftSlot, setSelectedCraftSlot] = useState(0);
  const [craftPreview, setCraftPreview] = useState<{ valid: boolean; output?: { displayName: string; iconKey: string; count: number } } | null>(null);

  const [procInputs, setProcInputs] = useState<PatternDraftSlot[]>([]);
  const [procOutputs, setProcOutputs] = useState<PatternDraftSlot[]>([]);
  const [pickTarget, setPickTarget] = useState<'input' | 'output'>('input');

  const [substitute, setSubstitute] = useState(false);
  const [beSubstitute, setBeSubstitute] = useState(false);
  const [destination, setDestination] = useState<'interface' | 'storage'>('interface');
  const [interfaces, setInterfaces] = useState<InterfaceTargetOption[]>([]);
  const [selectedInterfaceId, setSelectedInterfaceId] = useState('');

  const [sourceTab, setSourceTab] = useState<'me' | 'catalog'>('me');
  const [query, setQuery] = useState('');
  const [stackFilter, setStackFilter] = useState<'all' | 'item' | 'fluid'>('all');
  const [catalogEntries, setCatalogEntries] = useState<AeCatalogEntry[]>([]);
  const [searchingCatalog, setSearchingCatalog] = useState(false);
  const [encoding, setEncoding] = useState(false);

  const unlocked = !access || access.patternUnlocked;
  const maxProcInputs = access?.patternExUnlocked ? 18 : 9;
  const maxProcOutputs = access?.patternExUnlocked ? 6 : 3;

  useEffect(() => {
    if (!initialDraft) return;
    setMode(initialDraft.mode);
    if (initialDraft.mode === 'crafting' && initialDraft.craftGrid) {
      setCraftGrid(initialDraft.craftGrid.slice(0, 9));
    } else if (initialDraft.mode === 'processing') {
      setProcInputs(initialDraft.procInputs || []);
      setProcOutputs(initialDraft.procOutputs || []);
    }
    onDraftConsumed();
  }, [initialDraft]);

  async function loadInterfaces() {
    if (!bridgeId) return;
    try {
      const res = await socket.request('ext.ae.interfaces.list', { payload: { bridgeId } }, 8000);
      const p = asRec(res.payload);
      const list = (asArr(p.groups) as InterfaceTargetOption[]).filter((g) => (g.freeSlots || 0) > 0);
      setInterfaces(list);
      if (list.length > 0) {
        setSelectedInterfaceId((cur) => (cur && list.some((g) => g.interfaceId === cur) ? cur : list[0].interfaceId));
      } else {
        setSelectedInterfaceId('');
      }
    } catch {
      // ignore
    }
  }

  useEffect(() => {
    if (unlocked && bridgeId) {
      void loadInterfaces();
    }
  }, [bridgeId, unlocked]);

  useEffect(() => {
    if (access && !access.interfaceManageUnlocked && destination === 'interface') {
      setDestination('storage');
    }
  }, [access]);

  useEffect(() => {
    if (!unlocked || !bridgeId || mode !== 'crafting') return;
    const slotsPayload: Array<{ slot: number; key: string }> = [];
    for (let i = 0; i < 9; i++) {
      if (craftGrid[i]) slotsPayload.push({ slot: i, key: craftGrid[i]!.key });
    }
    if (slotsPayload.length === 0) {
      setCraftPreview(null);
      return;
    }
    const t = window.setTimeout(async () => {
      try {
        const res = await socket.request('ext.ae.workbench.preview', { payload: { bridgeId, slots: slotsPayload } });
        setCraftPreview((res.payload || null) as { valid: boolean; output?: { displayName: string; iconKey: string; count: number } } | null);
      } catch {
        setCraftPreview({ valid: false });
      }
    }, 120);
    return () => window.clearTimeout(t);
  }, [bridgeId, mode, craftGrid, unlocked]);

  async function searchCatalog(q = query, st = stackFilter) {
    if (!bridgeId) return;
    setSearchingCatalog(true);
    try {
      const res = await socket.request('ext.ae.catalog.search', {
        payload: { bridgeId, query: q.trim(), stackType: mode === 'crafting' ? 'item' : st, limit: 60 }
      }, 8000);
      const p = asRec(res.payload);
      setCatalogEntries(asArr(p.entries) as AeCatalogEntry[]);
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setSearchingCatalog(false);
    }
  }

  useEffect(() => {
    if (sourceTab !== 'catalog' || !unlocked || !bridgeId) return;
    const t = window.setTimeout(() => void searchCatalog(query, stackFilter), 220);
    return () => window.clearTimeout(t);
  }, [sourceTab, query, stackFilter, mode, bridgeId, unlocked]);

  const pickerList = useMemo<AeCatalogEntry[]>(() => {
    if (sourceTab === 'catalog') return catalogEntries;
    const out: AeCatalogEntry[] = [];
    for (const it of items) {
      const wantType = mode === 'crafting' ? 'item' : stackFilter;
      if (wantType !== 'all' && it.stackType !== wantType) continue;
      if (!matchesSearch(query, it.displayName, it.enName, it.modId, it.regName, it.key)) continue;
      out.push({
        key: it.key,
        iconKey: it.iconKey,
        displayName: it.displayName,
        enName: it.enName,
        modId: it.modId,
        regName: it.regName,
        meta: it.meta,
        stackType: it.stackType,
        unit: it.unit,
        inStock: it.count
      });
      if (out.length >= 100) break;
    }
    return out;
  }, [sourceTab, catalogEntries, items, mode, stackFilter, query]);

  function pickEntry(entry: AeCatalogEntry) {
    if (mode === 'crafting') {
      if (entry.stackType !== 'item') {
        onNotify(
          tr(
            lang,
            '工作台样板仅支持物品；流体请切换到「处理样板模式」',
            'Crafting patterns only accept items; switch to Processing mode for fluids'
          )
        );
        return;
      }
      setCraftGrid((prev) => {
        const next = prev.slice();
        const idx = selectedCraftSlot >= 0 && selectedCraftSlot < 9 ? selectedCraftSlot : 0;
        next[idx] = { key: entry.key, displayName: entry.displayName, enName: entry.enName, iconKey: entry.iconKey };
        const nextEmpty = next.findIndex((s, i) => i > idx && !s);
        if (nextEmpty >= 0) setSelectedCraftSlot(nextEmpty);
        return next;
      });
    } else {
      const defaultAmt = entry.stackType === 'fluid' ? 1000 : 1;
      const slotItem: PatternDraftSlot = {
        key: entry.key,
        displayName: entry.displayName,
        enName: entry.enName,
        iconKey: entry.iconKey,
        stackType: entry.stackType,
        unit: entry.unit,
        count: defaultAmt
      };
      if (pickTarget === 'input') {
        setProcInputs((prev) => {
          if (prev.length >= maxProcInputs) {
            onNotify(tr(lang, `原料槽已达上限 (${maxProcInputs})`, `Input slots full (${maxProcInputs})`));
            return prev;
          }
          return [...prev, slotItem];
        });
      } else {
        setProcOutputs((prev) => {
          if (prev.length >= maxProcOutputs) {
            onNotify(tr(lang, `产物槽已达上限 (${maxProcOutputs})`, `Output slots full (${maxProcOutputs})`));
            return prev;
          }
          return [...prev, slotItem];
        });
      }
    }
  }

  function scaleProcessing(factor: number) {
    const apply = (list: PatternDraftSlot[]) =>
      list.map((s) => ({
        ...s,
        count: factor > 0 ? Math.min(1_000_000, s.count * factor) : Math.max(1, Math.floor(s.count / Math.abs(factor)))
      }));
    setProcInputs(apply);
    setProcOutputs(apply);
  }

  async function handleReloadCatalog() {
    try {
      const res = await socket.request('ext.ae.catalog.reload', {});
      onNotify(asStr(asRec(res.payload).message, tr(lang, '已重建目录缓存', 'Catalog cache rebuilt')));
      if (sourceTab === 'catalog') void searchCatalog();
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    }
  }

  async function handleEncode() {
    if (!bridgeId) return;
    const inputsPayload: Array<{ slot: number; key: string; count: number }> = [];
    const outputsPayload: Array<{ slot: number; key: string; count: number }> = [];

    if (mode === 'crafting') {
      for (let i = 0; i < 9; i++) {
        if (craftGrid[i]) inputsPayload.push({ slot: i, key: craftGrid[i]!.key, count: 1 });
      }
      if (inputsPayload.length === 0) {
        onNotify(tr(lang, '请先在 3×3 摆入工作台配方', 'Place a 3×3 crafting recipe first'));
        return;
      }
    } else {
      procInputs.forEach((s, idx) => inputsPayload.push({ slot: idx, key: s.key, count: Math.max(1, s.count) }));
      procOutputs.forEach((s, idx) => outputsPayload.push({ slot: idx, key: s.key, count: Math.max(1, s.count) }));
      if (inputsPayload.length === 0 || outputsPayload.length === 0) {
        onNotify(tr(lang, '处理样板必须至少有 1 个原料和 1 个产物', 'Processing pattern requires at least 1 input and 1 output'));
        return;
      }
    }

    if (destination === 'interface' && !selectedInterfaceId) {
      onNotify(
        tr(
          lang,
          '没有可用的空槽 ME 接口，请先在游戏内添加接口或改为「存入 ME 存储」',
          'No ME Interface with free slots available — switch destination to ME Storage'
        )
      );
      return;
    }

    setEncoding(true);
    try {
      const res = await socket.request('ext.ae.pattern.encode', {
        payload: {
          bridgeId,
          mode,
          inputs: inputsPayload,
          outputs: outputsPayload,
          substitute,
          beSubstitute,
          destination,
          interfaceId: destination === 'interface' ? selectedInterfaceId : undefined
        }
      }, 10000);
      const p = asRec(res.payload);
      onNotify(
        asStr(
          p.message,
          asBool(p.encoded)
            ? tr(lang, '样板编码成功', 'Pattern encoded successfully')
            : tr(lang, '样板编码失败', 'Pattern encoding failed')
        )
      );
      onRefreshAccess();
      void loadInterfaces();
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setEncoding(false);
    }
  }

  if (!unlocked) {
    return (
      <div class="card" style="text-align:center;padding:32px">
        <h3>🔒 {tr(lang, '网页样板终端尚未解锁', 'Web Pattern Terminal Locked')}</h3>
        <p class="muted">
          {tr(
            lang,
            '当前 AE 网络未检测到在线（通电且有频道）的 ME 样板终端 / 扩展样板终端 / 流体样板终端。',
            'No online ME Pattern / Extended / Fluid Pattern Terminal detected on this network.'
          )}
        </p>
        {isOp && (
          <button type="button" class="btn primary" style="margin-top:8px" onClick={() => onToggleOverride(false)}>
            {tr(lang, '管理员覆盖：关闭严格联动直接开放', 'OP Override: Disable Physical Terminal Requirement')}
          </button>
        )}
      </div>
    );
  }

  return (
    <div class="ae-split-layout">
      {/* Left: Dual-Source Picker (ME Stock OR Global Item/Fluid Catalog) */}
      <div class="card" style="margin-bottom:0">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <div class="row">
            <button type="button" class={`btn ${sourceTab === 'me' ? 'active' : ''}`} onClick={() => setSourceTab('me')}>
              {tr(lang, 'ME 现货', 'ME Stock')}
            </button>
            <button type="button" class={`btn ${sourceTab === 'catalog' ? 'active' : ''}`} onClick={() => setSourceTab('catalog')}>
              {tr(lang, '全服物品/流体目录', 'Global Catalog')}
            </button>
          </div>
          {isOp && sourceTab === 'catalog' && (
            <button type="button" class="btn" style="font-size:0.88rem" onClick={handleReloadCatalog}>
              {tr(lang, '重建缓存', 'Rebuild Cache')}
            </button>
          )}
        </div>

        <div class="row" style="margin-bottom:8px">
          <input
            type="text"
            style="flex:1;min-width:160px"
            placeholder={
              sourceTab === 'catalog'
                ? tr(lang, '搜全服任意物品/流体（零库存也可写样板）…', 'Search global items/fluids (even with 0 stock)…')
                : tr(lang, '搜索 ME 现货（支持拼音）…', 'Search ME stock…')
            }
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
          {mode === 'processing' && (
            <>
              <button type="button" class={`btn ${stackFilter === 'all' ? 'active' : ''}`} onClick={() => setStackFilter('all')}>
                {tr(lang, '全', 'All')}
              </button>
              <button type="button" class={`btn ${stackFilter === 'item' ? 'active' : ''}`} onClick={() => setStackFilter('item')}>
                {tr(lang, '物', 'Item')}
              </button>
              {supportsUltimate && (
                <button type="button" class={`btn ${stackFilter === 'fluid' ? 'active' : ''}`} onClick={() => setStackFilter('fluid')}>
                  {tr(lang, '流', 'Fluid')}
                </button>
              )}
            </>
          )}
        </div>

        {mode === 'processing' && (
          <div class="row" style="margin-bottom:8px;font-size:0.92rem">
            <span class="muted">{tr(lang, '点击左侧将添加到：', 'Click item to add to:')}</span>
            <button type="button" class={`btn ${pickTarget === 'input' ? 'primary' : ''}`} onClick={() => setPickTarget('input')}>
              {tr(lang, '原料槽', 'Inputs')} ({procInputs.length}/{maxProcInputs})
            </button>
            <button type="button" class={`btn ${pickTarget === 'output' ? 'primary' : ''}`} onClick={() => setPickTarget('output')}>
              {tr(lang, '产物槽', 'Outputs')} ({procOutputs.length}/{maxProcOutputs})
            </button>
          </div>
        )}

        {searchingCatalog && <div class="muted" style="margin-bottom:6px">{tr(lang, '索引检索中…', 'Searching catalog…')}</div>}

        <div class="ae-slot-grid" style="max-height:420px;overflow-y:auto">
          {pickerList.map((entry) => (
            <div
              key={entry.key}
              class="ae-slot"
              title={`${entry.displayName}${entry.enName && entry.enName !== entry.displayName ? ` (${entry.enName})` : ''}\n${entry.key}\n${tr(lang, 'ME 库存', 'ME Stock')}: ${entry.inStock}`}
              onClick={() => pickEntry(entry)}
            >
              {entry.iconKey ? (
                <img class="ae-icon-img" src={`/api/assets/icons?key=${encodeURIComponent(entry.iconKey)}`} alt={entry.displayName} loading="lazy" />
              ) : (
                <div class="ae-icon-fallback" style="background:var(--panel-elev)">{entry.displayName.slice(0, 2)}</div>
              )}
              {entry.stackType === 'fluid' && <span class="ae-badge-craft">{tr(lang, '液', 'F')}</span>}
              <span class="ae-slot-count">{entry.inStock > 0 ? formatCompactCount(entry.inStock, entry.unit) : '0'}</span>
            </div>
          ))}
        </div>
      </div>

      {/* Right: Pattern Editor + Destination Delivery */}
      <div class="card" style="margin-bottom:0">
        <div class="row" style="justify-content:space-between;margin-bottom:12px">
          <div class="row">
            <h3 style="margin:0">{tr(lang, '样板编码终端', 'Pattern Encoder')}</h3>
            <button type="button" class={`btn ${mode === 'crafting' ? 'active' : ''}`} onClick={() => setMode('crafting')}>
              {tr(lang, '工作台样板', 'Crafting')}
            </button>
            <button type="button" class={`btn ${mode === 'processing' ? 'active' : ''}`} onClick={() => setMode('processing')}>
              {tr(lang, '处理样板', 'Processing')} {supportsUltimate ? tr(lang, '(物品+流体)', '(Items+Fluids)') : ''}
            </button>
          </div>
          <span class={`badge ${(access?.blankPatternCount || 0) > 0 ? 'b-ok' : 'b-err'}`}>
            {tr(lang, `ME 空白样板：${access?.blankPatternCount ?? 0} 张`, `Blank Patterns: ${access?.blankPatternCount ?? 0}`)}
          </span>
        </div>

        {mode === 'crafting' ? (
          <div>
            <div class="row" style="gap:20px;align-items:center;justify-content:center;padding:8px 0">
              <div class="ae-craft-3x3">
                {craftGrid.map((cell, idx) => (
                  <div
                    key={idx}
                    class={`ae-slot ${selectedCraftSlot === idx ? 'selected' : ''}`}
                    title={cell ? tr(lang, `${cell.displayName}（右键清空）`, `${cell.displayName} (Right-click to clear)`) : tr(lang, `空槽 #${idx + 1}`, `Empty #${idx + 1}`)}
                    onClick={() => setSelectedCraftSlot(idx)}
                    onContextMenu={(e) => {
                      e.preventDefault();
                      setCraftGrid((p) => { const n = p.slice(); n[idx] = null; return n; });
                    }}
                  >
                    {cell ? (
                      <img class="ae-icon-img" src={`/api/assets/icons?key=${encodeURIComponent(cell.iconKey)}`} alt={cell.displayName} />
                    ) : (
                      <span class="muted" style="font-size:0.85rem">{idx + 1}</span>
                    )}
                  </div>
                ))}
              </div>
              <div style="font-size:1.71rem;color:var(--cyan)">➜</div>
              <div style="display:flex;flex-direction:column;align-items:center;gap:6px;min-width:140px">
                <div class={`ae-slot ${craftPreview?.valid ? 'pinned' : ''}`} style="width:72px;height:72px">
                  {craftPreview?.valid && craftPreview.output ? (
                    <>
                      <img class="ae-icon-img" style="width:40px;height:40px" src={`/api/assets/icons?key=${encodeURIComponent(craftPreview.output.iconKey)}`} alt="" />
                      <span class="ae-slot-count">×{craftPreview.output.count}</span>
                    </>
                  ) : (
                    <span class="muted" style="font-size:0.85rem">{tr(lang, '无配方', 'None')}</span>
                  )}
                </div>
                <div style="font-weight:700;text-align:center">
                  {craftPreview?.output?.displayName || tr(lang, '等待有效配方', 'Waiting for recipe')}
                </div>
              </div>
            </div>
            <div class="row" style="justify-content:center;margin-top:8px">
              <button type="button" class="btn" onClick={() => setCraftGrid(Array(9).fill(null))}>
                {tr(lang, '清空 3×3', 'Clear 3×3')}
              </button>
            </div>
          </div>
        ) : (
          <div>
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <span class="muted" style="font-size:0.92rem">
                {tr(lang, `原料列表（${procInputs.length}/${maxProcInputs}）`, `Inputs (${procInputs.length}/${maxProcInputs})`)}
              </span>
              <div class="row">
                <button type="button" class="btn" onClick={() => scaleProcessing(2)}>×2</button>
                <button type="button" class="btn" onClick={() => scaleProcessing(-2)}>÷2</button>
                <button type="button" class="btn" onClick={() => { setProcInputs([]); setProcOutputs([]); }}>
                  {tr(lang, '全部清空', 'Clear All')}
                </button>
              </div>
            </div>

            <div class="ae-proc-list">
              {procInputs.length === 0 ? (
                <div class="muted" style="padding:10px;text-align:center">
                  {tr(lang, '从左侧点击添加原料（支持物品与流体 mB）', 'Click items/fluids on the left to add inputs')}
                </div>
              ) : (
                procInputs.map((s, idx) => (
                  <div key={`${s.key}:${idx}`} class="ae-proc-row">
                    <img style="width:22px;height:22px;image-rendering:pixelated" src={`/api/assets/icons?key=${encodeURIComponent(s.iconKey)}`} alt="" />
                    <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{s.displayName}</span>
                    <input
                      type="number"
                      min={1}
                      max={1000000}
                      style="width:88px;padding:4px 6px"
                      value={s.count}
                      onInput={(e) => {
                        const v = Math.max(1, Number((e.target as HTMLInputElement).value) || 1);
                        setProcInputs((prev) => prev.map((it, i) => (i === idx ? { ...it, count: v } : it)));
                      }}
                    />
                    <span class="muted" style="width:26px;font-size:0.88rem">{s.unit || tr(lang, '个', 'ea')}</span>
                    <button type="button" class="btn danger" style="padding:3px 7px" onClick={() => setProcInputs((p) => p.filter((_, i) => i !== idx))}>✕</button>
                  </div>
                ))
              )}
            </div>

            <div class="muted" style="font-size:0.92rem;margin:10px 0 6px">
              {tr(lang, `产物列表（${procOutputs.length}/${maxProcOutputs}）`, `Outputs (${procOutputs.length}/${maxProcOutputs})`)}
            </div>
            <div class="ae-proc-list">
              {procOutputs.length === 0 ? (
                <div class="muted" style="padding:10px;text-align:center">
                  {tr(lang, '切换左侧目标为「产物槽」后点击添加产物', 'Switch picker target to Outputs, then click to add')}
                </div>
              ) : (
                procOutputs.map((s, idx) => (
                  <div key={`${s.key}:${idx}`} class="ae-proc-row">
                    <img style="width:22px;height:22px;image-rendering:pixelated" src={`/api/assets/icons?key=${encodeURIComponent(s.iconKey)}`} alt="" />
                    <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{s.displayName}</span>
                    <input
                      type="number"
                      min={1}
                      max={1000000}
                      style="width:88px;padding:4px 6px"
                      value={s.count}
                      onInput={(e) => {
                        const v = Math.max(1, Number((e.target as HTMLInputElement).value) || 1);
                        setProcOutputs((prev) => prev.map((it, i) => (i === idx ? { ...it, count: v } : it)));
                      }}
                    />
                    <span class="muted" style="width:26px;font-size:0.88rem">{s.unit || tr(lang, '个', 'ea')}</span>
                    <button type="button" class="btn danger" style="padding:3px 7px" onClick={() => setProcOutputs((p) => p.filter((_, i) => i !== idx))}>✕</button>
                  </div>
                ))
              )}
            </div>
          </div>
        )}

        {/* Options & Destination */}
        <div style="border-top:1px solid var(--border);margin-top:14px;padding-top:12px;display:flex;flex-direction:column;gap:10px">
          <div class="row" style="font-size:0.95rem">
            <label class="row" style="gap:5px;cursor:pointer">
              <input type="checkbox" checked={substitute} onChange={(e) => setSubstitute((e.target as HTMLInputElement).checked)} />
              <span>{tr(lang, '允许矿词替换', 'Allow Substitutions')}</span>
            </label>
            <label class="row" style="gap:5px;cursor:pointer;margin-left:8px">
              <input type="checkbox" checked={beSubstitute} onChange={(e) => setBeSubstitute((e.target as HTMLInputElement).checked)} />
              <span>{tr(lang, '可作为替换原料', 'Be Substituted')}</span>
            </label>
          </div>

          <div class="row" style="font-size:0.95rem">
            <span class="muted">{tr(lang, '编码去向：', 'Destination:')}</span>
            <label class="row" style="gap:4px;cursor:pointer">
              <input
                type="radio"
                name="patDest"
                checked={destination === 'interface'}
                disabled={access != null && !access.interfaceManageUnlocked}
                onChange={() => setDestination('interface')}
              />
              <span>
                {tr(lang, '直塞 ME 接口/样板总线', 'Insert into ME Interface')}
                {!access?.interfaceManageUnlocked ? tr(lang, ' (需 ME 接口终端)', ' (Needs Interface Terminal)') : ''}
              </span>
            </label>
            <label class="row" style="gap:4px;cursor:pointer;margin-left:8px">
              <input type="radio" name="patDest" checked={destination === 'storage'} onChange={() => setDestination('storage')} />
              <span>{tr(lang, '存入 ME 存储', 'Store in ME Network')}</span>
            </label>
          </div>

          {destination === 'interface' && (
            <div class="row">
              <select
                style="flex:1"
                value={selectedInterfaceId}
                onChange={(e) => setSelectedInterfaceId((e.target as HTMLSelectElement).value)}
              >
                {interfaces.length === 0 && (
                  <option value="">{tr(lang, '当前网络没有空槽 ME 接口', 'No ME Interfaces with free slots')}</option>
                )}
                {interfaces.map((g) => (
                  <option key={g.interfaceId} value={g.interfaceId}>
                    {g.name} ({g.x}, {g.y}, {g.z}) · {tr(lang, '空槽', 'Free')} {g.freeSlots}
                  </option>
                ))}
              </select>
              <button type="button" class="btn" onClick={loadInterfaces}>
                {tr(lang, '刷新接口', 'Refresh')}
              </button>
            </div>
          )}

          <div class="row" style="justify-content:flex-end">
            <button
              type="button"
              class="btn primary"
              disabled={encoding || (access != null && access.blankPatternCount <= 0)}
              onClick={handleEncode}
            >
              {encoding
                ? tr(lang, '编码中…', 'Encoding…')
                : destination === 'interface'
                  ? tr(lang, '消耗 1 空白样板并直塞接口', 'Consume 1 Blank & Insert into Interface')
                  : tr(lang, '消耗 1 空白样板并存入 ME', 'Consume 1 Blank & Store in ME')}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
