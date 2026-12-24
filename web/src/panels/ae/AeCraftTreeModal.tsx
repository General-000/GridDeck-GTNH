import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asBool, asRec } from '../../core/parse';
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
  lang?: UiLang;
  onClose: () => void;
  onOpenCraft: (target: CraftTarget) => void;
}

function TreeBranch({ node, depth, lang }: { node: AeCraftTreeNode; depth: number; lang?: UiLang }) {
  const [open, setOpen] = useState(depth < 3);
  const hasChildren = node.children && node.children.length > 0;

  return (
    <div style={`margin-left:${depth === 0 ? 0 : 18}px;border-left:${depth === 0 ? 'none' : '1px solid var(--border)'};padding-left:${depth === 0 ? 0 : 10}px`}>
      <div class="ae-tree-row">
        <button
          type="button"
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
        <span class="badge b-info">{tr(lang, '需', 'Need')} {formatExactCount(node.required, node.unit)}</span>
        <span class="badge">{tr(lang, '存', 'Have')} {formatExactCount(node.stored, node.unit)}</span>
        {node.missing > 0 && <span class="badge b-err">{tr(lang, '缺', 'Miss')} {formatExactCount(node.missing, node.unit)}</span>}
        {node.craftable && <span class="badge b-ok">{tr(lang, '有样板', 'Pattern')}</span>}
        {node.cycle && <span class="badge b-warn">{tr(lang, '环路剪枝', 'Cycle')}</span>}
        {node.depthTruncated && <span class="badge b-warn">{tr(lang, '深度截断', 'Depth Cap')}</span>}
      </div>
      {open && hasChildren && (
        <div>
          {node.children.map((c, idx) => (
            <TreeBranch key={`${c.key}:${idx}`} node={c} depth={depth + 1} lang={lang} />
          ))}
        </div>
      )}
    </div>
  );
}

export function AeCraftTreeModal({ bridgeId, target, lang, onClose, onOpenCraft }: Props) {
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
      const p = asRec(res.payload);
      setRoot((p.root as AeCraftTreeNode) || null);
      setTruncated(asBool(p.truncated));
    } catch (e) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    void load(Math.max(1, target.initialAmount || 1));
  }, [bridgeId, target.key]);

  return (
    <div
      class="ae-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={tr(lang, `递归材料树：${target.displayName}`, `Craft Tree: ${target.displayName}`)}
      onClick={onClose}
    >
      <div class="ae-modal" style="max-width:780px" onClick={(e) => e.stopPropagation()}>
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div>
            <h3 style="margin:0;color:var(--cyan)">
              {tr(lang, '递归材料树：', 'Recursive Craft Tree: ')}{target.displayName}
            </h3>
            <div class="muted" style="font-size:0.88rem">
              {tr(lang, '最多展开 8 层 · 自动检测循环配方剪枝', 'Up to 8 levels deep · automatic recipe cycle pruning')}
            </div>
          </div>
          <button type="button" class="btn" aria-label={tr(lang, '关闭', 'Close')} onClick={onClose}>✕</button>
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
          <button type="button" class="btn primary" disabled={loading} onClick={() => void load()}>
            {tr(lang, '重新展开', 'Rebuild Tree')}
          </button>
          <button
            type="button"
            class="btn"
            onClick={() => {
              onClose();
              onOpenCraft({ ...target, initialAmount: amount });
            }}
          >
            {tr(lang, '直接去下单', 'Order Now')}
          </button>
          {truncated && (
            <span class="badge b-warn">
              {tr(lang, '部分分支已触发深度/环路保护截断', 'Some branches pruned by depth/cycle guard')}
            </span>
          )}
        </div>

        {err && <div class="muted" style="color:var(--red);margin-bottom:8px">{err}</div>}
        {loading && <div class="muted">{tr(lang, '正在构建递归材料树…', 'Building recursive craft tree…')}</div>}

        {root && (
          <div class="ae-plan-scroll" style="padding:8px 4px">
            <TreeBranch node={root} depth={0} lang={lang} />
          </div>
        )}
      </div>
    </div>
  );
}
