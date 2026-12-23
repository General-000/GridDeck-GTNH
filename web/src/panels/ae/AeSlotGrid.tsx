import { useEffect, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { formatCompactCount, formatExactCount, formatFlow } from './format';

export interface AeStackEntry {
  key: string;
  stackType: string;
  unit: string;
  displayName: string;
  enName?: string;
  modId: string;
  regName: string;
  meta: number;
  count: number;
  craftable: boolean;
  flowPerSec: number;
  iconKey: string;
}

interface Props {
  items: AeStackEntry[];
  viewMode: 'grid' | 'list';
  pinnedKeys: Set<string>;
  iconPreload: string;
  canCraft: boolean;
  canTree: boolean;
  onTogglePin: (key: string) => void;
  onOpenCraft: (item: AeStackEntry) => void;
  onOpenTree: (item: AeStackEntry) => void;
  onNotify: (msg: string) => void;
}

function SlotIcon({ iconKey, name, stackType, eager, size = 36 }: { iconKey: string; name: string; stackType: string; eager: boolean; size?: number }) {
  return (
    <GameIcon
      iconKey={iconKey}
      label={name}
      size={size}
      isFluid={stackType === 'fluid'}
      isEssentia={stackType === 'essentia'}
      eager={eager}
      className="ae-icon-img"
    />
  );
}

const RECESSED_WELL_STYLE =
  'background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px';

export function AeSlotGrid({ items, viewMode, pinnedKeys, iconPreload, canCraft, canTree, onTogglePin, onOpenCraft, onOpenTree, onNotify }: Props) {
  const [hovered, setHovered] = useState<{ item: AeStackEntry; x: number; y: number } | null>(null);
  const [ctxMenu, setCtxMenu] = useState<{ item: AeStackEntry; x: number; y: number } | null>(null);
  const eager = iconPreload === 'eager';

  useEffect(() => {
    if (!ctxMenu) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setCtxMenu(null);
    };
    const onDocDown = () => setCtxMenu(null);
    window.addEventListener('keydown', onKey);
    window.addEventListener('mousedown', onDocDown);
    return () => {
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('mousedown', onDocDown);
    };
  }, [ctxMenu]);

  function openCtx(e: MouseEvent, item: AeStackEntry) {
    e.preventDefault();
    setHovered(null);
    setCtxMenu({ item, x: Math.min(e.clientX, window.innerWidth - 220), y: Math.min(e.clientY, window.innerHeight - 210) });
  }

  function handleMouseDown(e: MouseEvent, item: AeStackEntry) {
    if (e.button === 1) {
      e.preventDefault();
      if (!canCraft) {
        onNotify('当前服务端未启用 AE 远程合成能力');
      } else if (!item.craftable) {
        onNotify(`「${item.displayName}」暂无合成样板，无法下单`);
      } else {
        onOpenCraft(item);
      }
    }
  }

  if (items.length === 0) {
    return (
      <div class="muted" style={`${RECESSED_WELL_STYLE};text-align:center;padding:34px 16px`}>
        当前筛选条件下没有物品或流体
      </div>
    );
  }

  return (
    <div style="min-width:0" onClick={() => ctxMenu && setCtxMenu(null)}>
      {viewMode === 'grid' ? (
        <div class="ae-slot-grid">
          {items.map((item) => {
            const pinned = pinnedKeys.has(item.key);
            const flow = item.flowPerSec || 0;
            const isFluid = item.stackType === 'fluid';
            const isEssentia = item.stackType === 'essentia';
            const isCraftOnly = item.count <= 0 && item.craftable;
            const slotAccent = isFluid
              ? 'background:linear-gradient(180deg, rgba(56,189,248,0.12), var(--slot-bg))'
              : isEssentia
                ? 'background:linear-gradient(180deg, rgba(129,140,248,0.14), var(--slot-bg))'
                : '';
            return (
              <div
                key={item.key}
                class={`ae-slot ${pinned ? 'pinned' : ''}`}
                style={slotAccent}
                onMouseEnter={(e) => setHovered({ item, x: e.clientX, y: e.clientY })}
                onMouseMove={(e) => setHovered({ item, x: e.clientX, y: e.clientY })}
                onMouseLeave={() => setHovered(null)}
                onContextMenu={(e) => openCtx(e, item)}
                onMouseDown={(e) => handleMouseDown(e, item)}
              >
                <SlotIcon iconKey={item.iconKey} name={item.displayName} stackType={item.stackType} eager={eager} />
                {pinned && <span class="ae-badge-pin">★</span>}
                {item.craftable && <span class="ae-badge-craft">+</span>}
                {Math.abs(flow) >= 0.05 && (
                  <span class={`ae-flow-dot ${flow > 0 ? 'up' : 'down'}`} />
                )}
                <span class="ae-slot-count" style={isCraftOnly ? 'color:var(--cyan)' : isFluid ? 'color:#7dd3fc' : ''}>
                  {item.count > 0 ? formatCompactCount(item.count, item.unit) : (item.craftable ? '合成' : '0')}
                </span>
              </div>
            );
          })}
        </div>
      ) : (
        <div style={`${RECESSED_WELL_STYLE};overflow-x:auto;min-width:0`}>
          <table>
            <thead>
              <tr>
                <th style="width:50px">槽位</th>
                <th>名称 / 注册名</th>
                <th style="width:86px">类型</th>
                <th style="width:130px">库存数量</th>
                <th style="width:110px">流速</th>
                <th style="width:205px">操作</th>
              </tr>
            </thead>
            <tbody>
              {items.map((item) => {
                const pinned = pinnedKeys.has(item.key);
                const flowText = formatFlow(item.flowPerSec, item.unit);
                const isFluid = item.stackType === 'fluid';
                const isEssentia = item.stackType === 'essentia';
                return (
                  <tr
                    key={item.key}
                    onContextMenu={(e) => openCtx(e, item)}
                    onMouseDown={(e) => handleMouseDown(e, item)}
                  >
                    <td>
                      <div
                        style={`width:38px;height:38px;display:inline-flex;align-items:center;justify-content:center;${RECESSED_WELL_STYLE};border-radius:2px;${pinned ? 'box-shadow:inset 0 0 0 1px var(--amber)' : ''}`}
                      >
                        <SlotIcon iconKey={item.iconKey} name={item.displayName} stackType={item.stackType} eager={eager} size={28} />
                      </div>
                    </td>
                    <td style="min-width:180px">
                      <div class="row" style="gap:6px">
                        <strong>{item.displayName}</strong>
                        {pinned && <span class="badge b-warn">★ 置顶</span>}
                        {item.craftable && <span class="badge b-info">+ 可合成</span>}
                      </div>
                      <div class="muted mono-sm" style="font-size:0.85rem;margin-top:2px">
                        <code>{item.regName}{item.meta ? `:${item.meta}` : ''}</code> · {item.modId}
                      </div>
                    </td>
                    <td>
                      <span class={`badge ${isFluid ? 'b-info' : isEssentia ? 'b-warn' : ''}`}>
                        {isFluid ? '流体' : isEssentia ? '源质' : item.stackType === 'item' ? '物品' : item.stackType}
                      </span>
                    </td>
                    <td>
                      <code style={item.count <= 0 && item.craftable ? 'color:var(--cyan)' : ''}>
                        {formatExactCount(item.count, item.unit)}
                      </code>
                    </td>
                    <td class="mono-sm" style={`color:${item.flowPerSec > 0 ? 'var(--green)' : item.flowPerSec < 0 ? 'var(--red)' : 'var(--muted)'}`}>
                      {flowText || '—'}
                    </td>
                    <td>
                      <div class="row" style="gap:4px">
                        {item.craftable && canCraft && (
                          <button class="btn btn-xs accent" onClick={() => onOpenCraft(item)}>下单</button>
                        )}
                        {item.craftable && canTree && (
                          <button class="btn btn-xs primary" onClick={() => onOpenTree(item)}>材料树</button>
                        )}
                        <button class={`btn btn-xs ${pinned ? 'active' : ''}`} onClick={() => onTogglePin(item.key)}>
                          {pinned ? '取消置顶' : '置顶 ★'}
                        </button>
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {hovered && !ctxMenu && (
        <div
          class="ae-tooltip"
          style={`left:${Math.min(hovered.x + 14, window.innerWidth - 300)}px;top:${Math.min(hovered.y + 14, window.innerHeight - 155)}px`}
        >
          <div style="font-weight:700;color:#fff;font-size:0.95rem">{hovered.item.displayName}</div>
          {hovered.item.enName && hovered.item.enName !== hovered.item.displayName && (
            <div class="muted" style="font-size:0.85rem">{hovered.item.enName}</div>
          )}
          <div style="color:var(--cyan);font-size:0.88rem;margin-top:3px;font-family:var(--mono)">
            数量：{formatExactCount(hovered.item.count, hovered.item.unit)}
            {hovered.item.craftable ? ' · 可合成 (+)' : ''}
          </div>
          {Math.abs(hovered.item.flowPerSec) >= 0.05 && (
            <div style={`font-size:0.85rem;font-family:var(--mono);color:${hovered.item.flowPerSec > 0 ? 'var(--green)' : 'var(--red)'}`}>
              速率：{formatFlow(hovered.item.flowPerSec, hovered.item.unit)}
            </div>
          )}
          <div class="muted" style="font-size:0.85rem;margin-top:4px;padding-top:4px;border-top:1px solid rgba(255,255,255,0.08)">
            <span style="color:var(--indigo);font-style:italic">{hovered.item.modId}</span> ·{' '}
            <code>{hovered.item.regName}{hovered.item.meta ? `@${hovered.item.meta}` : ''}</code>
          </div>
          <div class="muted" style="font-size:0.85rem;margin-top:3px">
            {hovered.item.craftable ? '中键快速下单 · 右键操作菜单' : '右键打开操作菜单'}
          </div>
        </div>
      )}

      {ctxMenu && (
        <div
          class="ae-ctx-menu"
          style={`left:${ctxMenu.x}px;top:${ctxMenu.y}px`}
          onMouseDown={(e) => e.stopPropagation()}
          onClick={(e) => e.stopPropagation()}
        >
          <div
            class="row"
            style="gap:6px;flex-wrap:nowrap;padding:5px 7px;background:var(--panel-alt);border:1px solid var(--border);border-radius:2px;margin-bottom:3px"
          >
            <SlotIcon
              iconKey={ctxMenu.item.iconKey}
              name={ctxMenu.item.displayName}
              stackType={ctxMenu.item.stackType}
              eager={true}
              size={18}
            />
            <span style="font-size:0.88rem;font-weight:700;color:var(--text);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:170px">
              {ctxMenu.item.displayName}
            </span>
          </div>
          <button
            type="button"
            class="gd-nav-item"
            style="color:var(--text);padding:5px 8px;font-size:0.88rem"
            onClick={() => { onTogglePin(ctxMenu.item.key); setCtxMenu(null); }}
          >
            {pinnedKeys.has(ctxMenu.item.key) ? '取消置顶' : '置顶 ★'}
          </button>
          <button
            type="button"
            class="gd-nav-item"
            style="color:var(--text);padding:5px 8px;font-size:0.88rem"
            onClick={() => {
              navigator.clipboard?.writeText(ctxMenu.item.key);
              onNotify(`已复制标识：${ctxMenu.item.key}`);
              setCtxMenu(null);
            }}
          >
            复制完整标识
          </button>
          <button
            type="button"
            class="gd-nav-item"
            disabled={!ctxMenu.item.craftable || !canCraft}
            style={`padding:5px 8px;font-size:0.88rem;${!ctxMenu.item.craftable || !canCraft ? 'color:var(--muted);opacity:0.45;cursor:not-allowed' : 'color:var(--accent);font-weight:600'}`}
            onClick={() => {
              const it = ctxMenu.item;
              setCtxMenu(null);
              onOpenCraft(it);
            }}
          >
            {ctxMenu.item.craftable ? '下单合成（或中键）' : '下单合成（无样板）'}
          </button>
          {canTree && (
            <button
              type="button"
              class="gd-nav-item"
              disabled={!ctxMenu.item.craftable}
              style={`padding:5px 8px;font-size:0.88rem;${!ctxMenu.item.craftable ? 'color:var(--muted);opacity:0.45;cursor:not-allowed' : 'color:var(--cyan)'}`}
              onClick={() => {
                const it = ctxMenu.item;
                setCtxMenu(null);
                onOpenTree(it);
              }}
            >
              查看递归材料树
            </button>
          )}
        </div>
      )}
    </div>
  );
}
