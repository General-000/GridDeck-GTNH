import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { CraftTarget } from './AeCraftModal';
import { PatternDraft } from './AePatternTermPanel';
import { matchesSearch } from './pinyin';
import { formatCompactCount } from './format';

interface PatternStackRef {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  count: number;
}

interface AePatternInfo {
  slot: number;
  craftable: boolean;
  outputs: PatternStackRef[];
  inputs: PatternStackRef[];
}

interface AeInterfaceGroup {
  interfaceId: string;
  name: string;
  rawName: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  side: number;
  rows: number;
  rowSize: number;
  priority: number;
  freeSlots: number;
  patterns: AePatternInfo[];
}

interface Props {
  bridgeId: string;
  canCraft: boolean;
  canManage: boolean;
  canPatternEdit: boolean;
  lang?: UiLang;
  onOpenCraft: (target: CraftTarget) => void;
  onOpenTree: (target: CraftTarget) => void;
  onLoadPatternToEditor: (draft: PatternDraft) => void;
  onRefreshAccess: () => void;
  onNotify: (msg: string) => void;
}

export function AeInterfacePanel({
  bridgeId,
  canCraft,
  canManage,
  canPatternEdit,
  lang,
  onOpenCraft,
  onOpenTree,
  onLoadPatternToEditor,
  onRefreshAccess,
  onNotify
}: Props) {
  const [groups, setGroups] = useState<AeInterfaceGroup[]>([]);
  const [totalPatterns, setTotalPatterns] = useState(0);
  const [query, setQuery] = useState('');
  const [showEmpty, setShowEmpty] = useState(false);
  const [loading, setLoading] = useState(false);
  const [hovered, setHovered] = useState<{ pattern: AePatternInfo; group: string; x: number; y: number } | null>(null);
  const [ctxMenu, setCtxMenu] = useState<{ group: AeInterfaceGroup; pattern: AePatternInfo; x: number; y: number } | null>(null);

  async function refresh() {
    if (!bridgeId) return;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.interfaces.list', { payload: { bridgeId } }, 8000);
      const p = asRec(res.payload);
      setGroups(asArr(p.groups) as AeInterfaceGroup[]);
      setTotalPatterns(asNum(p.totalPatterns, 0));
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    void refresh();
  }, [bridgeId]);

  const filtered = useMemo(() => {
    const q = query.trim();
    const out: AeInterfaceGroup[] = [];
    for (const g of groups) {
      if (!showEmpty && g.patterns.length === 0) continue;
      if (!q || matchesSearch(q, g.name, g.rawName)) {
        out.push(g);
        continue;
      }
      const pats = g.patterns.filter((p) => {
        for (const r of p.outputs) {
          if (matchesSearch(q, r.displayName, r.enName, r.key)) return true;
        }
        for (const r of p.inputs) {
          if (matchesSearch(q, r.displayName, r.enName, r.key)) return true;
        }
        return false;
      });
      if (pats.length > 0) {
        out.push({ ...g, patterns: pats });
      }
    }
    return out;
  }, [groups, query, showEmpty]);

  function toCraftTarget(ref: PatternStackRef): CraftTarget {
    return {
      key: ref.key,
      displayName: ref.displayName,
      enName: ref.enName,
      iconKey: ref.iconKey,
      stackType: ref.stackType,
      unit: ref.unit,
      initialAmount: Math.max(1, ref.count || 1)
    };
  }

  async function handleRemove(group: AeInterfaceGroup, pat: AePatternInfo, clearToBlank: boolean) {
    setCtxMenu(null);
    try {
      const res = await socket.request('ext.ae.interfaces.remove_pattern', {
        payload: { bridgeId, interfaceId: group.interfaceId, slot: pat.slot, clearToBlank }
      }, 8000);
      const p = asRec(res.payload);
      onNotify(
        asStr(
          p.message,
          asBool(p.removed)
            ? tr(lang, '已移出样板', 'Pattern removed')
            : tr(lang, '移出失败', 'Failed to remove pattern')
        )
      );
      onRefreshAccess();
      void refresh();
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    }
  }

  function handleLoadToEditor(pat: AePatternInfo) {
    setCtxMenu(null);
    onLoadPatternToEditor({
      mode: 'processing',
      procInputs: pat.inputs.map((r) => ({ ...r, count: Math.max(1, r.count) })),
      procOutputs: pat.outputs.map((r) => ({ ...r, count: Math.max(1, r.count) }))
    });
  }

  return (
    <div class="card" onClick={() => ctxMenu && setCtxMenu(null)}>
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">{tr(lang, 'ME 接口与样板总览', 'ME Interfaces & Patterns')}</h3>
          <span class="badge b-info">{tr(lang, `${groups.length} 组接口`, `${groups.length} Interfaces`)}</span>
          <span class="badge">{tr(lang, `${totalPatterns} 张样板`, `${totalPatterns} Patterns`)}</span>
          {canManage ? (
            <span class="badge b-ok">{tr(lang, '接口管理已解锁', 'Manage Unlocked')}</span>
          ) : (
            <span class="badge">{tr(lang, '只读（接入 ME 接口终端解锁移出/直塞）', 'Read-only (connect ME Interface Terminal to manage)')}</span>
          )}
        </div>
        <div class="row">
          <label class="row" style="gap:4px;font-size:0.92rem;cursor:pointer">
            <input type="checkbox" checked={showEmpty} onChange={(e) => setShowEmpty((e.target as HTMLInputElement).checked)} />
            <span>{tr(lang, '显示空接口', 'Show Empty')}</span>
          </label>
          <input
            type="text"
            style="width:240px"
            placeholder={tr(lang, '搜索机器名 / 产物 / 原料 (支持拼音)…', 'Search machine / output / input…')}
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
          <button type="button" class="btn" disabled={loading} onClick={refresh}>
            {tr(lang, '刷新样板', 'Refresh')}
          </button>
        </div>
      </div>

      <div class="muted" style="font-size:0.92rem;margin-bottom:10px">
        {lang === 'en' ? (
          <>Tip: <strong>Left / Middle-click</strong> a pattern to order; <strong>Right-click</strong> for actions (craft tree, load in editor, extract/clear to ME).</>
        ) : (
          <>提示：样板上<strong>左键 / 中键</strong>直接弹出下单框，<strong>右键</strong>打开操作菜单（查看材料树 / 载入样板终端编辑 / 移出或洗白回 ME）。</>
        )}
      </div>

      {filtered.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">
          {loading
            ? tr(lang, '读取 ME 接口样板中…', 'Loading ME interface patterns…')
            : tr(lang, '未找到匹配的 ME 接口或样板', 'No matching ME interfaces or patterns found')}
        </div>
      ) : (
        <div style="display:flex;flex-direction:column;gap:12px">
          {filtered.map((g, gi) => (
            <div key={`${g.interfaceId || gi}`} class="ae-iface-group">
              <div class="row" style="justify-content:space-between;margin-bottom:8px">
                <div class="row">
                  <strong>{g.name}</strong>
                  <span class="muted" style="font-size:0.88rem">
                    ({g.x}, {g.y}, {g.z} | {tr(lang, `维度 ${g.dim}`, `Dim ${g.dim}`)})
                  </span>
                </div>
                <div class="row">
                  <span class="badge">{tr(lang, '优先级', 'Priority')} {g.priority}</span>
                  <span class="badge b-info">{g.patterns.length} {tr(lang, '样板', 'patterns')}</span>
                  <span class={`badge ${g.freeSlots > 0 ? 'b-ok' : 'b-warn'}`}>{tr(lang, '空槽', 'Free')} {g.freeSlots}</span>
                </div>
              </div>

              {g.patterns.length === 0 ? (
                <div class="muted" style="font-size:0.88rem;padding:6px 0">
                  {tr(lang, '暂无样板（可在「样板终端」编码后一键直塞此接口）', 'No patterns (encode in Pattern Terminal to insert directly)')}
                </div>
              ) : (
                <div class="ae-slot-grid">
                  {g.patterns.map((pat) => {
                    const primary = pat.outputs[0];
                    if (!primary) return null;
                    return (
                      <div
                        key={`${pat.slot}:${primary.key}`}
                        class="ae-slot"
                        onMouseEnter={(e) => setHovered({ pattern: pat, group: g.name, x: e.clientX, y: e.clientY })}
                        onMouseMove={(e) => setHovered({ pattern: pat, group: g.name, x: e.clientX, y: e.clientY })}
                        onMouseLeave={() => setHovered(null)}
                        onMouseDown={(e) => {
                          if (e.button === 1) {
                            e.preventDefault();
                            if (canCraft) onOpenCraft(toCraftTarget(primary));
                          }
                        }}
                        onClick={() => { if (canCraft) onOpenCraft(toCraftTarget(primary)); }}
                        onContextMenu={(e) => {
                          e.preventDefault();
                          setHovered(null);
                          setCtxMenu({
                            group: g,
                            pattern: pat,
                            x: Math.min(e.clientX, window.innerWidth - 220),
                            y: Math.min(e.clientY, window.innerHeight - 210)
                          });
                        }}
                      >
                        {primary.iconKey ? (
                          <img
                            class="ae-icon-img"
                            src={`/api/assets/icons?key=${encodeURIComponent(primary.iconKey)}`}
                            alt={primary.displayName}
                            loading="lazy"
                          />
                        ) : (
                          <div class="ae-icon-fallback" style="background:var(--panel-elev)">{primary.displayName.slice(0, 2)}</div>
                        )}
                        <span class="ae-badge-craft" title={pat.craftable ? tr(lang, '工作台合成样板', 'Crafting Pattern') : tr(lang, '处理样板', 'Processing Pattern')}>
                          {pat.craftable ? tr(lang, '合', 'C') : tr(lang, '处', 'P')}
                        </span>
                        <span class="ae-slot-count">{formatCompactCount(primary.count, primary.unit)}</span>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          ))}
        </div>
      )}

      {hovered && !ctxMenu && (
        <div
          class="ae-tooltip"
          style={`left:${Math.min(hovered.x + 14, window.innerWidth - 300)}px;top:${Math.min(hovered.y + 14, window.innerHeight - 200)}px;max-width:300px`}
        >
          <div style="font-weight:700;color:var(--text)">{hovered.pattern.outputs[0]?.displayName}</div>
          <div class="muted" style="font-size:0.85rem;margin-bottom:4px">
            {hovered.group} · {hovered.pattern.craftable ? tr(lang, '工作台合成', 'Crafting') : tr(lang, '机器处理', 'Processing')} ·{' '}
            {tr(lang, `槽位 #${hovered.pattern.slot}`, `Slot #${hovered.pattern.slot}`)}
          </div>
          <div style="font-size:0.88rem;color:var(--cyan);margin-bottom:3px">
            {tr(lang, '产物：', 'Outputs: ')}{hovered.pattern.outputs.map((o) => `${o.displayName}×${o.count}`).join(', ')}
          </div>
          <div style="font-size:0.85rem;color:var(--muted)">
            {tr(lang, '原料：', 'Inputs: ')}{hovered.pattern.inputs.slice(0, 6).map((i) => `${i.displayName}×${i.count}`).join(', ')}
            {hovered.pattern.inputs.length > 6 ? tr(lang, ` 等 ${hovered.pattern.inputs.length} 项`, ` (+${hovered.pattern.inputs.length - 6} more)`) : ''}
          </div>
        </div>
      )}

      {ctxMenu && (
        <div class="ae-ctx-menu" style={`left:${ctxMenu.x}px;top:${ctxMenu.y}px`} onClick={(e) => e.stopPropagation()}>
          <div class="muted" style="padding:4px 8px;border-bottom:1px solid var(--border);margin-bottom:4px">
            {ctxMenu.pattern.outputs[0]?.displayName} ({tr(lang, `槽位 #${ctxMenu.pattern.slot}`, `Slot #${ctxMenu.pattern.slot}`)})
          </div>
          {canCraft && ctxMenu.pattern.outputs[0] && (
            <button
              type="button"
              class="nav-item"
              onClick={() => {
                const t = toCraftTarget(ctxMenu.pattern.outputs[0]);
                setCtxMenu(null);
                onOpenCraft(t);
              }}
            >
              {tr(lang, '下单合成', 'Order Craft')}
            </button>
          )}
          {ctxMenu.pattern.outputs[0] && (
            <button
              type="button"
              class="nav-item"
              onClick={() => {
                const t = toCraftTarget(ctxMenu.pattern.outputs[0]);
                setCtxMenu(null);
                onOpenTree(t);
              }}
            >
              {tr(lang, '查看递归材料树', 'View Craft Tree')}
            </button>
          )}
          {canPatternEdit && (
            <button type="button" class="nav-item" onClick={() => handleLoadToEditor(ctxMenu.pattern)}>
              {tr(lang, '载入样板终端编辑', 'Load into Pattern Editor')}
            </button>
          )}
          <button
            type="button"
            class="nav-item"
            disabled={!canManage}
            onClick={() => void handleRemove(ctxMenu.group, ctxMenu.pattern, false)}
          >
            {canManage
              ? tr(lang, '移出样板回 ME 存储', 'Extract Pattern to ME')
              : tr(lang, '移出样板（需 ME 接口终端）', 'Extract Pattern (Needs Interface Terminal)')}
          </button>
          <button
            type="button"
            class="nav-item"
            style={canManage ? 'color:var(--amber)' : ''}
            disabled={!canManage}
            onClick={() => void handleRemove(ctxMenu.group, ctxMenu.pattern, true)}
          >
            {canManage
              ? tr(lang, '洗白为空白样板回 ME', 'Clear to Blank Pattern in ME')
              : tr(lang, '洗白样板（需 ME 接口终端）', 'Clear Pattern (Needs Interface Terminal)')}
          </button>
        </div>
      )}
    </div>
  );
}
