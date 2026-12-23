import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { CraftTarget } from './AeCraftModal';
import { formatExactCount } from './format';

interface AeCraftTreeNode {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  required: number;
  stored: number;
  missing: number;
  craftable: boolean;
  cycle: boolean;
  depthTruncated: boolean;
  children: AeCraftTreeNode[];
}

interface Props {
  bridgeId: string;
  target: CraftTarget;
  onClose: () => void;
  onOpenCraft: (target: CraftTarget) => void;
}

function TreeBranch({ node, depth }: { node: AeCraftTreeNode; depth: number }) {
  const [open, setOpen] = useState(depth < 3);
  const hasChildren = node.children && node.children.length > 0;

  return (
    <div style={`margin-left:${depth === 0 ? 0 : 18}px;border-left:${depth === 0 ? 'none' : '1px solid var(--border)'};padding-left:${depth === 0 ? 0 : 10}px`}>
      <div class="ae-tree-row">
        <button
          class="btn"
          style="padding:1px 6px;font-size:0.85rem;min-width:24px"
          disabled={!hasChildren}
          onClick={() => setOpen(!open)}
        >
          {hasChildren ? (open ? '▾' : '▸') : '·'}
        </button>
        {node.iconKey && (
          <img
            style="width:20px;height:20px;image-rendering:pixelated"
            src={`/api/assets/icons?key=${encodeURIComponent(node.iconKey)}`}
            alt=""
            onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
          />
        )}
        <strong>{node.displayName}</strong>
        <span class="badge b-info">需 {formatExactCount(node.required, node.unit)}</span>
        <span class="badge">存 {formatExactCount(node.stored, node.unit)}</span>
        {node.missing > 0 && <span class="badge b-err">缺 {formatExactCount(node.missing, node.unit)}</span>}
        {node.craftable && <span class="badge b-ok">有样板</span>}
        {node.cycle && <span class="badge b-warn">环路剪枝</span>}
        {node.depthTruncated && <span class="badge b-warn">深度截断</span>}
      </div>
      {open && hasChildren && (
        <div>
          {node.children.map((c, idx) => (
            <TreeBranch key={`${c.key}:${idx}`} node={c} depth={depth + 1} />
          ))}
        </div>
      )}
    </div>
  );
}

export function AeCraftTreeModal({ bridgeId, target, onClose, onOpenCraft }: Props) {
  const [amount, setAmount] = useState(Math.max(1, target.initialAmount || 1));
  const [root, setRoot] = useState<AeCraftTreeNode | null>(null);
  const [truncated, setTruncated] = useState(false);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');

  async function load(nextAmt = amount) {
    setLoading(true);
    setErr('');
    try {
      const res = await socket.request('ext.ae.craft.tree', {
        payload: { bridgeId, key: target.key, amount: Math.max(1, nextAmt), maxDepth: 8 }
      }, 8000);
      const p = (res.payload || {}) as { root?: AeCraftTreeNode; truncated?: boolean };
      setRoot(p.root || null);
      setTruncated(Boolean(p.truncated));
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    load(Math.max(1, target.initialAmount || 1));
  }, [bridgeId, target.key]);

  return (
    <div class="ae-modal-backdrop" onClick={onClose}>
      <div class="ae-modal" style="max-width:780px" onClick={(e) => e.stopPropagation()}>
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div>
            <h3 style="margin:0;color:var(--cyan)">递归材料树：{target.displayName}</h3>
            <div class="muted" style="font-size:0.88rem">最多展开 8 层 · 自动检测循环配方剪枝</div>
          </div>
          <button class="btn" onClick={onClose}>✕</button>
        </div>

        <div class="row" style="margin-bottom:10px">
          <input
            type="number"
            min={1}
            max={1000000}
            style="width:120px"
            value={amount}
            onInput={(e) => setAmount(Number((e.target as HTMLInputElement).value))}
          />
          <button class="btn primary" disabled={loading} onClick={() => load()}>重新展开</button>
          <button
            class="btn"
            onClick={() => {
              onClose();
              onOpenCraft({ ...target, initialAmount: amount });
            }}
          >
            直接去下单
          </button>
          {truncated && <span class="badge b-warn">部分分支已触发深度/环路保护截断</span>}
        </div>

        {err && <div class="muted" style="color:var(--red);margin-bottom:8px">{err}</div>}
        {loading && <div class="muted">正在构建递归材料树…</div>}

        {root && (
          <div class="ae-plan-scroll" style="padding:8px 4px">
            <TreeBranch node={root} depth={0} />
          </div>
        )}
      </div>
    </div>
  );
}
