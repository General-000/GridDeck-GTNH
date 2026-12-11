import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { CraftTarget } from './AeCraftModal';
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
  name: string;
  rawName: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  rows: number;
  rowSize: number;
  priority: number;
  patterns: AePatternInfo[];
}

interface Props {
  bridgeId: string;
  canCraft: boolean;
  onOpenCraft: (target: CraftTarget) => void;
  onOpenTree: (target: CraftTarget) => void;
  onNotify: (msg: string) => void;
}

export function AeInterfacePanel({ bridgeId, canCraft, onOpenCraft, onOpenTree, onNotify }: Props) {
  const [groups, setGroups] = useState<AeInterfaceGroup[]>([]);
  const [totalPatterns, setTotalPatterns] = useState(0);
  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [hovered, setHovered] = useState<{ pattern: AePatternInfo; group: string; x: number; y: number } | null>(null);

  async function refresh() {
    if (!bridgeId) return;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.interfaces.list', { payload: { bridgeId } }, 8000);
      const p = (res.payload || {}) as { groups?: AeInterfaceGroup[]; totalPatterns?: number };
      setGroups(p.groups || []);
      setTotalPatterns(Number(p.totalPatterns || 0));
    } catch (e) {
      onNotify((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, [bridgeId]);

  const filtered = useMemo(() => {
    const q = query.trim();
    if (!q) return groups;
    const out: AeInterfaceGroup[] = [];
    for (const g of groups) {
      if (matchesSearch(q, g.name, g.rawName)) {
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
  }, [groups, query]);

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

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">ME 接口与样板总览</h3>
          <span class="badge b-info">{groups.length} 组接口</span>
          <span class="badge">{totalPatterns} 张样板</span>
        </div>
        <div class="row">
          <input
            type="text"
            style="width:260px"
            placeholder="搜索机器名 / 产物 / 原料 (支持拼音)…"
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
          <button class="btn" disabled={loading} onClick={refresh}>刷新样板</button>
        </div>
      </div>

      <div class="muted" style="font-size:12.5px;margin-bottom:10px">
        提示：在任意样板上<strong>鼠标中键</strong>直接弹出下单框，<strong>右键</strong>查看递归材料树。
      </div>

      {filtered.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">
          {loading ? '读取 ME 接口样板中…' : '未找到匹配的 ME 接口或样板'}
        </div>
      ) : (
        <div style="display:flex;flex-direction:column;gap:12px">
          {filtered.map((g, gi) => (
            <div key={`${g.dim}:${g.x}:${g.y}:${g.z}:${gi}`} class="ae-iface-group">
              <div class="row" style="justify-content:space-between;margin-bottom:8px">
                <div class="row">
                  <strong>{g.name}</strong>
                  <span class="muted" style="font-size:12px">({g.x}, {g.y}, {g.z} | D{g.dim})</span>
                </div>
                <div class="row">
                  <span class="badge">优先级 {g.priority}</span>
                  <span class="badge b-info">{g.patterns.length} 样板</span>
                </div>
              </div>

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
                        onOpenTree(toCraftTarget(primary));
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
                        <div class="ae-icon-fallback" style="background:#1e293b">{primary.displayName.slice(0, 2)}</div>
                      )}
                      <span class="ae-badge-craft" title={pat.craftable ? '工作台合成样板' : '处理样板'}>
                        {pat.craftable ? '合' : '处'}
                      </span>
                      <span class="ae-slot-count">{formatCompactCount(primary.count, primary.unit)}</span>
                    </div>
                  );
                })}
              </div>
            </div>
          ))}
        </div>
      )}

      {hovered && (
        <div
          class="ae-tooltip"
          style={`left:${Math.min(hovered.x + 14, window.innerWidth - 300)}px;top:${Math.min(hovered.y + 14, window.innerHeight - 200)}px;max-width:300px`}
        >
          <div style="font-weight:700;color:#fff">{hovered.pattern.outputs[0]?.displayName}</div>
          <div class="muted" style="font-size:11.5px;margin-bottom:4px">
            {hovered.group} · {hovered.pattern.craftable ? '工作台合成' : '机器处理'} · 槽位 #{hovered.pattern.slot}
          </div>
          <div style="font-size:12px;color:var(--cyan);margin-bottom:3px">
            产物：{hovered.pattern.outputs.map((o) => `${o.displayName}×${o.count}`).join('，')}
          </div>
          <div style="font-size:11.5px;color:var(--muted)">
            原料：{hovered.pattern.inputs.slice(0, 6).map((i) => `${i.displayName}×${i.count}`).join('，')}
            {hovered.pattern.inputs.length > 6 ? ` 等 ${hovered.pattern.inputs.length} 项` : ''}
          </div>
        </div>
      )}
    </div>
  );
}
