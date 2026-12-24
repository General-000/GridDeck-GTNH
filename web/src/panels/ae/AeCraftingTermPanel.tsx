import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asRec, asStr } from '../../core/parse';
import { AeStackEntry } from './AeSlotGrid';
import { matchesSearch } from './pinyin';
import { formatCompactCount } from './format';

export interface AeTerminalAccess {
  requirePhysicalTerminal: boolean;
  craftingUnlocked: boolean;
  patternUnlocked: boolean;
  patternExUnlocked: boolean;
  interfaceManageUnlocked: boolean;
  craftingOnline: number;
  patternOnline: number;
  patternExOnline: number;
  interfaceOnline: number;
  blankPatternCount: number;
}

export interface GridSlotItem {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  availableInMe?: number;
}

interface WorkbenchPreview {
  valid: boolean;
  output?: { key: string; displayName: string; enName?: string; iconKey: string; count: number };
  maxCraftable: number;
  containersReturned?: Array<{ key: string; displayName: string; iconKey: string; count: number }>;
  error?: string;
}

interface RecipeSummary {
  recipeId: number;
  output: { key: string; displayName: string; enName?: string; iconKey: string; count: number };
  grid: Array<{ slot: number; key: string; displayName: string; enName?: string; iconKey: string; availableInMe: number }>;
  shapeless: boolean;
  craftableInMe: boolean;
}

interface Props {
  bridgeId: string;
  items: AeStackEntry[];
  access: AeTerminalAccess | null;
  isOp: boolean;
  lang?: UiLang;
  onToggleOverride: (nextRequirePhysical: boolean) => void;
  onSendToPattern: (slots: Array<GridSlotItem | null>) => void;
  onNotify: (msg: string) => void;
}

export function AeCraftingTermPanel({ bridgeId, items, access, isOp, lang, onToggleOverride, onSendToPattern, onNotify }: Props) {
  const [grid, setGrid] = useState<Array<GridSlotItem | null>>(() => Array(9).fill(null));
  const [selectedSlot, setSelectedSlot] = useState<number>(0);
  const [preview, setPreview] = useState<WorkbenchPreview | null>(null);
  const [customTimes, setCustomTimes] = useState(1);
  const [crafting, setCrafting] = useState(false);

  const [itemQuery, setItemQuery] = useState('');
  const [recipeQuery, setRecipeQuery] = useState('');
  const [recipes, setRecipes] = useState<RecipeSummary[]>([]);
  const [searchingRecipes, setSearchingRecipes] = useState(false);

  const unlocked = !access || access.craftingUnlocked;

  const filteredMeItems = useMemo(() => {
    const out: AeStackEntry[] = [];
    for (const it of items) {
      if (it.stackType !== 'item' || it.count <= 0) continue;
      if (!matchesSearch(itemQuery, it.displayName, it.enName, it.modId, it.regName, it.key)) continue;
      out.push(it);
      if (out.length >= 120) break;
    }
    return out;
  }, [items, itemQuery]);

  async function refreshPreview(nextGrid: Array<GridSlotItem | null>) {
    if (!bridgeId || !unlocked) return;
    const slotsPayload: Array<{ slot: number; key: string }> = [];
    for (let i = 0; i < 9; i++) {
      if (nextGrid[i]) slotsPayload.push({ slot: i, key: nextGrid[i]!.key });
    }
    if (slotsPayload.length === 0) {
      setPreview(null);
      return;
    }
    try {
      const res = await socket.request('ext.ae.workbench.preview', {
        payload: { bridgeId, slots: slotsPayload }
      });
      setPreview((res.payload || null) as WorkbenchPreview | null);
    } catch (e) {
      setPreview({ valid: false, maxCraftable: 0, error: e instanceof Error ? e.message : String(e) });
    }
  }

  useEffect(() => {
    if (!unlocked) return;
    const t = window.setTimeout(() => void refreshPreview(grid), 120);
    return () => window.clearTimeout(t);
  }, [bridgeId, grid, unlocked]);

  async function searchRecipes(q = recipeQuery) {
    if (!bridgeId) return;
    setSearchingRecipes(true);
    try {
      const res = await socket.request('ext.ae.workbench.recipes', {
        payload: { bridgeId, query: q.trim(), limit: 24 }
      }, 8000);
      const p = asRec(res.payload);
      setRecipes(asArr(p.recipes) as RecipeSummary[]);
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setSearchingRecipes(false);
    }
  }

  useEffect(() => {
    if (unlocked && bridgeId) {
      void searchRecipes('');
    }
  }, [bridgeId, unlocked]);

  function placeItemInSlot(item: AeStackEntry) {
    setGrid((prev) => {
      const next = prev.slice();
      const target = selectedSlot >= 0 && selectedSlot < 9 ? selectedSlot : next.findIndex((s) => !s);
      const idx = target >= 0 ? target : 0;
      next[idx] = {
        key: item.key,
        displayName: item.displayName,
        enName: item.enName,
        iconKey: item.iconKey,
        availableInMe: item.count
      };
      const nextEmpty = next.findIndex((s, i) => i > idx && !s);
      if (nextEmpty >= 0) setSelectedSlot(nextEmpty);
      return next;
    });
  }

  function clearSlot(idx: number) {
    setGrid((prev) => {
      const next = prev.slice();
      next[idx] = null;
      return next;
    });
    setSelectedSlot(idx);
  }

  function applyRecipe(r: RecipeSummary) {
    const next: Array<GridSlotItem | null> = Array(9).fill(null);
    for (const s of r.grid) {
      if (s.slot >= 0 && s.slot < 9) {
        next[s.slot] = {
          key: s.key,
          displayName: s.displayName,
          enName: s.enName,
          iconKey: s.iconKey,
          availableInMe: s.availableInMe
        };
      }
    }
    setGrid(next);
  }

  async function executeCraft(times: number) {
    const clamped = Math.max(1, Math.min(64, Math.floor(times)));
    const slotsPayload: Array<{ slot: number; key: string }> = [];
    for (let i = 0; i < 9; i++) {
      if (grid[i]) slotsPayload.push({ slot: i, key: grid[i]!.key });
    }
    if (slotsPayload.length === 0) return;
    setCrafting(true);
    try {
      const res = await socket.request('ext.ae.workbench.craft', {
        payload: { bridgeId, slots: slotsPayload, times: clamped }
      }, 8000);
      const p = asRec(res.payload);
      onNotify(
        asStr(
          p.message,
          asBool(p.ok) ? tr(lang, '合成成功', 'Craft succeeded') : tr(lang, '合成失败', 'Craft failed')
        )
      );
      void refreshPreview(grid);
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setCrafting(false);
    }
  }

  if (!unlocked) {
    return (
      <div class="card" style="text-align:center;padding:32px">
        <h3>🔒 {tr(lang, '网页合成终端尚未解锁', 'Web Crafting Terminal Locked')}</h3>
        <p class="muted">
          {tr(
            lang,
            '当前 AE 网络未检测到在线（通电且有频道）的 ME 合成终端。请在游戏内给该 ME 网络接上一块 ME 合成终端即可自动解锁。',
            'No online (powered & channelled) ME Crafting Terminal detected on this network. Attach one in-game to unlock.'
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
      {/* Left: Live ME Storage Picker */}
      <div class="card" style="margin-bottom:0">
        <div class="row" style="justify-content:space-between;margin-bottom:8px">
          <h3 style="margin:0">
            {tr(lang, `ME 物品库（点击填入第 #${selectedSlot + 1} 格）`, `ME Storage (Click to fill slot #${selectedSlot + 1})`)}
          </h3>
          <span class="badge b-info">{tr(lang, `${filteredMeItems.length} 项`, `${filteredMeItems.length} items`)}</span>
        </div>
        <input
          type="text"
          style="width:100%;margin-bottom:10px"
          placeholder={tr(lang, '搜索 ME 原料（中文/英文/拼音）…', 'Search ME ingredients…')}
          value={itemQuery}
          onInput={(e) => setItemQuery((e.target as HTMLInputElement).value)}
          onCompositionEnd={(e) => setItemQuery((e.target as HTMLInputElement).value)}
        />
        <div class="ae-slot-grid" style="max-height:430px;overflow-y:auto;padding-right:2px">
          {filteredMeItems.map((it) => (
            <div
              key={it.key}
              class="ae-slot"
              title={tr(
                lang,
                `${it.displayName} (库存 ${it.count}) — 点击放入当前选中格`,
                `${it.displayName} (In stock: ${it.count}) — Click to place in selected slot`
              )}
              onClick={() => placeItemInSlot(it)}
            >
              {it.iconKey ? (
                <img class="ae-icon-img" src={`/api/assets/icons?key=${encodeURIComponent(it.iconKey)}`} alt={it.displayName} loading="lazy" />
              ) : (
                <div class="ae-icon-fallback" style="background:var(--panel-elev)">{it.displayName.slice(0, 2)}</div>
              )}
              <span class="ae-slot-count">{formatCompactCount(it.count, it.unit)}</span>
            </div>
          ))}
        </div>
      </div>

      {/* Right: 3x3 Workbench + Recipe Autofill */}
      <div style="display:flex;flex-direction:column;gap:14px">
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <h3 style="margin:0">
              {tr(
                lang,
                '3×3 合成终端（预览不锁料，点击合成才原子扣料）',
                '3×3 Crafting Terminal (Non-locking preview; atomic consume on craft)'
              )}
            </h3>
            <div class="row">
              <button type="button" class="btn" onClick={() => setGrid(Array(9).fill(null))}>
                {tr(lang, '清空 3×3', 'Clear 3×3')}
              </button>
              <button type="button" class="btn" onClick={() => onSendToPattern(grid)}>
                {tr(lang, '转为写样板 →', 'Send to Pattern →')}
              </button>
            </div>
          </div>

          <div class="row" style="gap:20px;align-items:center;justify-content:center;padding:8px 0">
            <div class="ae-craft-3x3">
              {grid.map((cell, idx) => (
                <div
                  key={idx}
                  class={`ae-slot ${selectedSlot === idx ? 'selected' : ''}`}
                  title={
                    cell
                      ? tr(lang, `${cell.displayName}（左键选中 / 右键清空）`, `${cell.displayName} (Left-click select / Right-click clear)`)
                      : tr(lang, `空槽 #${idx + 1}（点击选中后在左侧选原料）`, `Empty slot #${idx + 1} (Select then pick item on left)`)
                  }
                  onClick={() => setSelectedSlot(idx)}
                  onContextMenu={(e) => { e.preventDefault(); clearSlot(idx); }}
                >
                  {cell ? (
                    <>
                      {cell.iconKey ? (
                        <img class="ae-icon-img" src={`/api/assets/icons?key=${encodeURIComponent(cell.iconKey)}`} alt={cell.displayName} />
                      ) : (
                        <div class="ae-icon-fallback" style="background:var(--panel-elev)">{cell.displayName.slice(0, 2)}</div>
                      )}
                      <span class="ae-slot-count" style="font-size:10px">#{idx + 1}</span>
                    </>
                  ) : (
                    <span class="muted" style="font-size:0.85rem">{idx + 1}</span>
                  )}
                </div>
              ))}
            </div>

            <div style="font-size:1.71rem;color:var(--cyan)">➜</div>

            <div style="display:flex;flex-direction:column;align-items:center;gap:6px;min-width:170px">
              <div class={`ae-slot ${preview?.valid ? 'pinned' : ''}`} style="width:74px;height:74px">
                {preview?.valid && preview.output ? (
                  <>
                    <img
                      class="ae-icon-img"
                      style="width:42px;height:42px"
                      src={`/api/assets/icons?key=${encodeURIComponent(preview.output.iconKey)}`}
                      alt={preview.output.displayName}
                    />
                    <span class="ae-slot-count">×{preview.output.count}</span>
                  </>
                ) : (
                  <span class="muted" style="font-size:0.85rem">{tr(lang, '无配方', 'No Recipe')}</span>
                )}
              </div>
              <div style="font-weight:700;text-align:center">
                {preview?.valid && preview.output ? preview.output.displayName : tr(lang, '等待摆入配方', 'Place ingredients')}
              </div>
              {preview?.valid && (
                <span class={`badge ${preview.maxCraftable > 0 ? 'b-ok' : 'b-err'}`}>
                  {tr(lang, `ME 最多可做 ${preview.maxCraftable} 次`, `ME max craftable: ${preview.maxCraftable}`)}
                </span>
              )}
              {preview?.containersReturned && preview.containersReturned.length > 0 && (
                <span class="badge b-info" style="font-size:0.85rem">
                  {tr(lang, '返还容器/工具：', 'Returns: ')}{preview.containersReturned.map((c) => c.displayName).join(', ')}
                </span>
              )}
              {preview?.error && <span class="muted" style="color:var(--red);font-size:0.88rem">{preview.error}</span>}
            </div>
          </div>

          <div class="row" style="justify-content:center;margin-top:12px;border-top:1px solid var(--border);padding-top:12px">
            <button
              type="button"
              class="btn primary"
              disabled={crafting || !preview?.valid || (preview.maxCraftable || 0) < 1}
              onClick={() => void executeCraft(1)}
            >
              {tr(lang, '合成 ×1', 'Craft ×1')}
            </button>
            <button
              type="button"
              class="btn"
              disabled={crafting || !preview?.valid || (preview.maxCraftable || 0) < 1}
              onClick={() => void executeCraft(Math.min(16, preview?.maxCraftable || 1))}
            >
              {tr(lang, '合成 ×16', 'Craft ×16')}
            </button>
            <button
              type="button"
              class="btn"
              disabled={crafting || !preview?.valid || (preview.maxCraftable || 0) < 1}
              onClick={() => void executeCraft(Math.min(64, preview?.maxCraftable || 1))}
            >
              {tr(lang, '合成 ×64', 'Craft ×64')}
            </button>
            <input
              type="number"
              min={1}
              max={64}
              style="width:72px"
              value={customTimes}
              onInput={(e) => setCustomTimes(Number((e.target as HTMLInputElement).value))}
            />
            <button
              type="button"
              class="btn"
              disabled={crafting || !preview?.valid || (preview.maxCraftable || 0) < 1}
              onClick={() => void executeCraft(customTimes)}
            >
              {tr(lang, '自定义合成', 'Custom Craft')}
            </button>
          </div>
        </div>

        {/* Web NEI '+' Recipe Autofill */}
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <h3 style="margin:0">{tr(lang, '配方库一键填入（Web NEI +）', 'Recipe Autofill (Web NEI +)')}</h3>
            <div class="row">
              <input
                type="text"
                style="width:200px"
                placeholder={tr(lang, '搜工作台配方名 (如 钻石块 / piston)…', 'Search 3×3 recipes (e.g. piston)…')}
                value={recipeQuery}
                onInput={(e) => setRecipeQuery((e.target as HTMLInputElement).value)}
                onCompositionEnd={(e) => setRecipeQuery((e.target as HTMLInputElement).value)}
                onKeyDown={(e) => { if (e.key === 'Enter') void searchRecipes(); }}
              />
              <button type="button" class="btn primary" disabled={searchingRecipes} onClick={() => void searchRecipes()}>
                {searchingRecipes ? tr(lang, '搜索中…', 'Searching…') : tr(lang, '搜配方', 'Search')}
              </button>
            </div>
          </div>

          <div style="max-height:220px;overflow-y:auto;display:flex;flex-direction:column;gap:6px">
            {recipes.length === 0 ? (
              <div class="muted" style="text-align:center;padding:16px">
                {tr(lang, '输入产物中英文名搜索工作台配方', 'Enter an item name to search crafting table recipes')}
              </div>
            ) : (
              recipes.map((r) => (
                <div key={r.recipeId} class="ae-recipe-row">
                  <div class="row" style="gap:8px;min-width:0;flex:1">
                    <img
                      style="width:24px;height:24px;image-rendering:pixelated"
                      src={`/api/assets/icons?key=${encodeURIComponent(r.output.iconKey)}`}
                      alt=""
                      onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                    />
                    <div style="min-width:0">
                      <div style="font-weight:600">
                        {r.output.displayName} ×{r.output.count}{' '}
                        {r.craftableInMe ? (
                          <span class="badge b-ok">{tr(lang, 'ME 可做', 'Craftable')}</span>
                        ) : (
                          <span class="badge">{tr(lang, '缺料', 'Missing')}</span>
                        )}
                      </div>
                      <div class="muted" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                        {tr(lang, '原料：', 'Inputs: ')}{r.grid.map((g) => g.displayName).slice(0, 5).join(' + ')}
                      </div>
                    </div>
                  </div>
                  <button type="button" class="btn primary" onClick={() => applyRecipe(r)}>
                    {tr(lang, '+ 填入 3×3', '+ Fill 3×3')}
                  </button>
                </div>
              ))
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
