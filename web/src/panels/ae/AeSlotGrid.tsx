import { useState } from 'preact/hooks';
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

function SlotIcon({ iconKey, name, stackType, eager }: { iconKey: string; name: string; stackType: string; eager: boolean }) {
  const [failed, setFailed] = useState(false);
  const src = iconKey ? `/api/assets/icons?key=${encodeURIComponent(iconKey)}` : '';
  const initial = (name || '?').slice(0, 2);

  if (!src || failed) {
    const bg = stackType === 'fluid' ? '#0e7490' : stackType === 'essentia' ? '#6d28d9' : '#1e293b';
    return (
      <div class="ae-icon-fallback" style={`background:${bg}`}>
        {initial}
      </div>
    );
  }
  return (
    <img
      class="ae-icon-img"
      src={src}
      alt={name}
      loading={eager ? 'eager' : 'lazy'}
      onError={() => setFailed(true)}
    />
  );
}

export function AeSlotGrid({ items, viewMode, pinnedKeys, iconPreload, canCraft, canTree, onTogglePin, onOpenCraft, onOpenTree, onNotify }: Props) {
  const [hovered, setHovered] = useState<{ item: AeStackEntry; x: number; y: number } | null>(null);
  const [ctxMenu, setCtxMenu] = useState<{ item: AeStackEntry; x: number; y: number } | null>(null);
  const eager = iconPreload === 'eager';

  function openCtx(e: MouseEvent, item: AeStackEntry) {
    e.preventDefault();
    setCtxMenu({ item, x: Math.min(e.clientX, window.innerWidth - 210), y: Math.min(e.clientY, window.innerHeight - 190) });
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
    return <div class="card muted" style="text-align:center;padding:34px">当前筛选条件下没有物品或流体</div>;
  }

  return (
    <div onClick={() => ctxMenu && setCtxMenu(null)}>
      {viewMode === 'grid' ? (
        <div class="ae-slot-grid">
          {items.map((item) => {
            const pinned = pinnedKeys.has(item.key);
            const flow = item.flowPerSec || 0;
            return (
              <div
                key={item.key}
                class={`ae-slot ${pinned ? 'pinned' : ''}`}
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
                <span class="ae-slot-count">
                  {item.count > 0 ? formatCompactCount(item.count, item.unit) : (item.craftable ? 'Craft' : '0')}
                </span>
              </div>
            );
          })}
        </div>
      ) : (
        <div class="card" style="padding:0;overflow:hidden">
          <table>
            <thead>
              <tr>
                <th style="width:44px">图标</th>
                <th>名称 / ID</th>
                <th>类型</th>
                <th>数量</th>
                <th>速率</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {items.map((item) => {
                const pinned = pinnedKeys.has(item.key);
                const flowText = formatFlow(item.flowPerSec, item.unit);
                return (
                  <tr key={item.key} onContextMenu={(e) => openCtx(e, item)}>
                    <td><SlotIcon iconKey={item.iconKey} name={item.displayName} stackType={item.stackType} eager={eager} /></td>
                    <td>
                      <strong>{item.displayName}</strong> {item.craftable && <span class="badge b-info">可合成</span>}
                      <div class="muted"><code>{item.regName}{item.meta ? `:${item.meta}` : ''}</code> · {item.modId}</div>
                    </td>
                    <td><span class="badge">{item.stackType}</span></td>
                    <td><code>{formatExactCount(item.count, item.unit)}</code></td>
                    <td style={`color:${item.flowPerSec > 0 ? 'var(--green)' : item.flowPerSec < 0 ? 'var(--red)' : 'var(--muted)'}`}>
                      {flowText || '—'}
                    </td>
                    <td>
                      <div class="row" style="gap:4px">
                        {item.craftable && canCraft && (
                          <button class="btn primary" onClick={() => onOpenCraft(item)}>下单</button>
                        )}
                        {item.craftable && canTree && (
                          <button class="btn" onClick={() => onOpenTree(item)}>材料树</button>
                        )}
                        <button class="btn" onClick={() => onTogglePin(item.key)}>{pinned ? '取消置顶' : '置顶 ★'}</button>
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
          style={`left:${Math.min(hovered.x + 14, window.innerWidth - 290)}px;top:${Math.min(hovered.y + 14, window.innerHeight - 135)}px`}
        >
          <div style="font-weight:700;color:#fff">{hovered.item.displayName}</div>
          {hovered.item.enName && hovered.item.enName !== hovered.item.displayName && (
            <div class="muted" style="font-size:11.5px">{hovered.item.enName}</div>
          )}
          <div style="color:var(--cyan);font-size:12.5px">
            数量：{formatExactCount(hovered.item.count, hovered.item.unit)}
            {hovered.item.craftable ? ' · 可合成 (+)' : ''}
          </div>
          {Math.abs(hovered.item.flowPerSec) >= 0.05 && (
            <div style={`font-size:12px;color:${hovered.item.flowPerSec > 0 ? 'var(--green)' : 'var(--red)'}`}>
              速率：{formatFlow(hovered.item.flowPerSec, hovered.item.unit)}
            </div>
          )}
          <div class="muted" style="font-size:11.5px;margin-top:3px">
            {hovered.item.modId} · <code>{hovered.item.regName}{hovered.item.meta ? `@${hovered.item.meta}` : ''}</code>
          </div>
        </div>
      )}

      {ctxMenu && (
        <div class="ae-ctx-menu" style={`left:${ctxMenu.x}px;top:${ctxMenu.y}px`} onClick={(e) => e.stopPropagation()}>
          <div class="muted" style="padding:4px 8px;border-bottom:1px solid var(--border);margin-bottom:4px">
            {ctxMenu.item.displayName}
          </div>
          <button class="nav-item" onClick={() => { onTogglePin(ctxMenu.item.key); setCtxMenu(null); }}>
            {pinnedKeys.has(ctxMenu.item.key) ? '取消置顶' : '置顶 ★'}
          </button>
          <button
            class="nav-item"
            onClick={() => {
              navigator.clipboard?.writeText(ctxMenu.item.key);
              onNotify(`已复制标识：${ctxMenu.item.key}`);
              setCtxMenu(null);
            }}
          >
            复制完整标识
          </button>
          <button
            class="nav-item"
            disabled={!ctxMenu.item.craftable || !canCraft}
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
              class="nav-item"
              disabled={!ctxMenu.item.craftable}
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
