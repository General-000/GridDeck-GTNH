import { useEffect, useMemo, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { AeCpuInfo, AeCraftModal, CraftTarget } from './AeCraftModal';
import { AeStackEntry } from './AeSlotGrid';
import { formatCompactCount, formatExactCount, formatFlow } from './format';
import { matchesSearch } from './pinyin';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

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

interface AeOrderRecord {
  id: string;
  ts: number;
  player: string;
  requester: string;
  bridgeId: string;
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  amount: number;
  byteTotal: number;
  cpuName: string;
  ignoreMissing: boolean;
  liteMode: boolean;
  status: string;
  message: string;
}

type OrderTab = 'patterns' | 'items' | 'tree';

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
}

function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function asStr(v: unknown, def = ''): string {
  return v === null || v === undefined ? def : String(v);
}

function formatBytes(b: number): string {
  if (!Number.isFinite(b) || b <= 0) return '0 B';
  if (b >= 1_048_576) return `${(b / 1_048_576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${Math.round(b)} B`;
}

function formatTime(ts: number): string {
  if (!ts) return '—';
  try {
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
  } catch {
    return String(ts);
  }
}

function ItemIcon({ iconKey, name, size = 24, isFluid = false }: { iconKey: string; name: string; size?: number; isFluid?: boolean }) {
  return <GameIcon iconKey={iconKey} label={name} size={size} isFluid={isFluid} />;
}

function RecursiveTreeNode({
  node,
  depth,
  isEn,
  onOrder
}: {
  node: AeCraftTreeNode;
  depth: number;
  isEn: boolean;
  onOrder: (target: CraftTarget) => void;
}) {
  const [open, setOpen] = useState(depth < 3);
  const children = node.children || [];
  const hasChildren = children.length > 0;
  const isShort = node.missing > 0;

  return (
    <div
      style={`margin-left:${depth === 0 ? 0 : 18}px;border-left:${depth === 0 ? 'none' : '1px solid var(--border)'};padding-left:${depth === 0 ? 0 : 10}px`}
    >
      <div
        class="ae-tree-row"
        style={isShort ? 'background:rgba(248,113,113,0.1);border-radius:6px;padding:4px 6px;margin:2px 0' : ''}
      >
        <button
          class="btn btn-xs"
          style="padding:1px 6px;font-size:11px;min-width:22px"
          disabled={!hasChildren}
          onClick={() => setOpen((v) => !v)}
        >
          {hasChildren ? (open ? '▾' : '▸') : '·'}
        </button>
        <ItemIcon iconKey={node.iconKey} name={node.displayName} size={20} />
        <strong style={isShort ? 'color:#fca5a5' : ''}>{node.displayName}</strong>
        <span class="badge b-info">{isEn ? 'Need' : '需'} {formatExactCount(node.required, node.unit)}</span>
        <span class="badge">{isEn ? 'Have' : '存'} {formatExactCount(node.stored, node.unit)}</span>
        {isShort && <span class="gd-pill pill-err">{isEn ? 'Missing' : '缺口'} {formatExactCount(node.missing, node.unit)}</span>}
        {node.craftable && <span class="badge b-ok">{isEn ? 'Pattern' : '有样板'}</span>}
        {node.cycle && <span class="badge b-warn">{isEn ? 'Cycle Pruned' : '环路剪枝'}</span>}
        {node.depthTruncated && <span class="badge b-warn">{isEn ? 'Depth Cap' : '深度截断'}</span>}
        {node.craftable && isShort && (
          <button
            class="btn btn-xs primary"
            onClick={() =>
              onOrder({
                key: node.key,
                displayName: node.displayName,
                enName: node.enName,
                iconKey: node.iconKey,
                stackType: node.stackType,
                unit: node.unit,
                initialAmount: Math.max(1, node.missing)
              })
            }
          >
            {isEn ? 'Order Missing' : '补单缺口'}
          </button>
        )}
      </div>
      {open && hasChildren && (
        <div>
          {children.map((c, idx) => (
            <RecursiveTreeNode key={`${c.key}:${idx}`} node={c} depth={depth + 1} isEn={isEn} onOrder={onOrder} />
          ))}
        </div>
      )}
    </div>
  );
}

function collectShortages(node: AeCraftTreeNode | null): AeCraftTreeNode[] {
  if (!node) return [];
  const map = new Map<string, AeCraftTreeNode>();
  const walk = (n: AeCraftTreeNode) => {
    if (n.missing > 0 && (!n.children || n.children.length === 0 || !n.craftable)) {
      const prev = map.get(n.key);
      if (!prev || n.missing > prev.missing) map.set(n.key, n);
    }
    for (const c of n.children || []) walk(c);
  };
  walk(node);
  return Array.from(map.values()).sort((a, b) => b.missing - a.missing);
}

export default function AeOrderingPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  routeHint,
  onSelectNetwork
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const caps = hello?.capabilities || [];
  const canCraft = !isGuest && !browsingMode && (caps.length === 0 || caps.includes('ext.ae.craft.simulate'));
  const supportsIgnoreMissing = caps.includes('ext.ae.craft.ignore_missing');

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [cpus, setCpus] = useState<AeCpuInfo[]>([]);
  const [preferredCpu, setPreferredCpu] = useState(-1);

  const [tab, setTab] = useState<OrderTab>('patterns');
  const [query, setQuery] = useState('');
  const [stackFilter, setStackFilter] = useState<string>(() => routeHint?.stackFilter || 'all');

  // Craftable items (patterns tab) & all storage items (items tab)
  const [craftables, setCraftables] = useState<AeStackEntry[]>([]);
  const [allItems, setAllItems] = useState<AeStackEntry[]>([]);
  const [loadingList, setLoadingList] = useState(false);

  // Recursive Material Shortage Tree tab
  const [treeKey, setTreeKey] = useState('');
  const [treeDisplayName, setTreeDisplayName] = useState('');
  const [treeAmount, setTreeAmount] = useState(1);
  const [treeRoot, setTreeRoot] = useState<AeCraftTreeNode | null>(null);
  const [treeTruncated, setTreeTruncated] = useState(false);
  const [loadingTree, setLoadingTree] = useState(false);

  // Order history & active modal
  const [orders, setOrders] = useState<AeOrderRecord[]>([]);
  const [craftTarget, setCraftTarget] = useState<CraftTarget | null>(null);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function loadNetworks() {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks).map((n) => {
        const r = asRec(n);
        return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
      }).filter((n) => n.bridgeId);
      setNetworks(list);
      if (list.length > 0) {
        setBridgeId((cur) => {
          if (selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)) return selectedNetworkId;
          if (cur && list.some((n) => n.bridgeId === cur)) return cur;
          return list[0].bridgeId;
        });
      }
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  useEffect(() => {
    loadNetworks();
    try {
      const searchPrefill = sessionStorage.getItem('griddeck_ae_order_search');
      if (searchPrefill) {
        sessionStorage.removeItem('griddeck_ae_order_search');
        setQuery(searchPrefill);
        setTab('patterns');
      } else {
        const rawPrefill = sessionStorage.getItem('griddeck_order_prefill');
        if (rawPrefill) {
          sessionStorage.removeItem('griddeck_order_prefill');
          const pf = asRec(JSON.parse(rawPrefill));
          const q = asStr(pf.displayName ?? pf.key);
          if (q) setQuery(q);
          if (asStr(pf.stackType) === 'fluid') setStackFilter('fluid');
        }
      }
    } catch {
      // ignore storage errors
    }
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  async function refreshStatusAndOrders(targetBridge = bridgeId) {
    if (!targetBridge) return;
    try {
      const [cRes, oRes] = await Promise.all([
        socket.request('ext.ae.cpu.status', { payload: { bridgeId: targetBridge } }, 6000),
        socket.request('ext.ae.orders.history', { payload: { bridgeId: targetBridge, limit: 40 } }, 6000).catch(() => ({ payload: {} }))
      ]);
      setCpus(asArr(asRec(cRes.payload).cpus) as AeCpuInfo[]);
      setOrders(asArr(asRec(oRes.payload).orders) as AeOrderRecord[]);
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  async function loadCatalogItems(targetBridge = bridgeId, q = query, st = stackFilter) {
    if (!targetBridge) return;
    setLoadingList(true);
    try {
      const [patRes, itemRes] = await Promise.all([
        socket.request('ext.ae.storage.page', {
          payload: {
            bridgeId: targetBridge,
            query: q.trim(),
            stackType: st === 'all' ? '' : st,
            craftableOnly: true,
            sortBy: 'count',
            sortDir: 'desc',
            page: 1,
            pageSize: 200
          }
        }, 7000),
        socket.request('ext.ae.storage.page', {
          payload: {
            bridgeId: targetBridge,
            query: q.trim(),
            stackType: st === 'all' ? '' : st,
            craftableOnly: false,
            sortBy: 'count',
            sortDir: 'desc',
            page: 1,
            pageSize: 200
          }
        }, 7000)
      ]);
      setCraftables(asArr(asRec(patRes.payload).items) as AeStackEntry[]);
      setAllItems(asArr(asRec(itemRes.payload).items) as AeStackEntry[]);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingList(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    refreshStatusAndOrders(bridgeId);
    const timer = window.setInterval(() => refreshStatusAndOrders(bridgeId), 4000);
    return () => window.clearInterval(timer);
  }, [bridgeId]);

  useEffect(() => {
    if (!bridgeId) return;
    const t = window.setTimeout(() => loadCatalogItems(bridgeId, query, stackFilter), 180);
    return () => window.clearTimeout(t);
  }, [bridgeId, query, stackFilter]);

  async function buildTree(key = treeKey, amt = treeAmount) {
    const cleanKey = key.trim();
    if (!bridgeId || !cleanKey) {
      setNotice(isEn ? 'Enter or pick an item key first' : '请先输入或选择需要展开材料树的物品 Key');
      return;
    }
    setLoadingTree(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.ae.craft.tree',
        { payload: { bridgeId, key: cleanKey, amount: Math.max(1, Math.floor(amt) || 1), maxDepth: 8 } },
        10000
      );
      const p = asRec(res.payload);
      setTreeRoot((p.root as AeCraftTreeNode) || null);
      setTreeTruncated(Boolean(p.truncated));
    } catch (e) {
      setErr((e as Error).message);
      setTreeRoot(null);
    } finally {
      setLoadingTree(false);
    }
  }

  function openOrderModal(entry: Pick<AeStackEntry, 'key' | 'displayName' | 'enName' | 'iconKey' | 'stackType' | 'unit'>, amount = 1) {
    if (!canCraft) {
      setNotice(isEn ? 'Ordering disabled in Guest / Browsing mode' : '当前为访客或浏览模式，禁止发起远程合成下单');
      return;
    }
    setCraftTarget({
      key: entry.key,
      displayName: entry.displayName,
      enName: entry.enName,
      iconKey: entry.iconKey,
      stackType: entry.stackType || 'item',
      unit: entry.unit || '',
      initialAmount: Math.max(1, amount)
    });
  }

  function jumpToTree(entry: Pick<AeStackEntry, 'key' | 'displayName'>) {
    setTreeKey(entry.key);
    setTreeDisplayName(entry.displayName);
    setTab('tree');
    buildTree(entry.key, treeAmount);
  }

  const busyCpus = useMemo(() => cpus.filter((c) => c.busy), [cpus]);
  const shortages = useMemo(() => collectShortages(treeRoot), [treeRoot]);

  const displayedCraftables = useMemo(() => {
    if (!query.trim()) return craftables;
    return craftables.filter((i) => matchesSearch(query, i.displayName, i.enName, i.modId, i.key));
  }, [craftables, query]);

  const displayedAllItems = useMemo(() => {
    if (!query.trim()) return allItems;
    return allItems.filter((i) => matchesSearch(query, i.displayName, i.enName, i.modId, i.key));
  }, [allItems, query]);

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="ordering" size={18} />
            <span>{isEn ? 'AE2 Ordering & Shortage Tree Center' : 'AE2 远程下单与缺料分析中心'}</span>
          </div>
          <div class="muted" style="font-size:12.5px">
            {isEn
              ? 'Order by pattern or storage item, inspect recursive shortage trees, monitor active CPUs, and one-click reorder from history.'
              : '集成按样板/按物品下单、递归材料缺口树展开、实时进行中 CPU 进度与历史订单一键「再次下单」。'}
          </div>
        </div>
        <div class="row" style="gap:8px">
          <select
            class="gd-net-select"
            value={bridgeId}
            onChange={(e) => {
              const v = (e.target as HTMLSelectElement).value;
              setBridgeId(v);
              onSelectNetwork?.(v);
            }}
          >
            {networks.length === 0 && <option value="">{isEn ? 'No AE Network' : '暂无 AE 网络'}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>{n.name}</option>
            ))}
          </select>

          <select
            value={preferredCpu}
            onChange={(e) => setPreferredCpu(Number((e.target as HTMLSelectElement).value))}
            title={isEn ? 'Preferred Target Crafting CPU' : '首选目标合成处理器'}
          >
            <option value={-1}>{isEn ? 'CPU: Auto Assign' : '目标 CPU：自动分配'}</option>
            {cpus.map((c) => (
              <option key={c.index} value={c.index}>
                {c.name} ({formatBytes(c.storageBytes)} · ×{c.coProcessors}){c.busy ? (isEn ? ' [Busy]' : ' [忙碌]') : (isEn ? ' [Idle]' : ' [空闲]')}
              </option>
            ))}
          </select>

          <button class="btn primary" onClick={() => { refreshStatusAndOrders(bridgeId); loadCatalogItems(bridgeId); }}>
            {isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>}

      {/* 3 Main Tabs */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${tab === 'patterns' ? 'active' : ''}`} onClick={() => setTab('patterns')}>
          {isEn ? 'By Pattern' : '按样板'} ({displayedCraftables.length})
        </button>
        <button class={`gd-tab ${tab === 'items' ? 'active' : ''}`} onClick={() => setTab('items')}>
          {isEn ? 'By Storage Item' : '按物品'} ({displayedAllItems.length})
        </button>
        <button class={`gd-tab ${tab === 'tree' ? 'active' : ''}`} onClick={() => setTab('tree')}>
          {isEn ? 'Recursive Shortage Tree' : '递归材料缺口树'}
        </button>
      </div>

      {/* TAB 1 & TAB 2: By Pattern / By Storage Item */}
      {(tab === 'patterns' || tab === 'items') && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px;gap:8px">
            <div class="row" style="gap:6px">
              <input
                type="text"
                style="width:260px"
                placeholder={tab === 'patterns' ? (isEn ? 'Search craftable patterns…' : '搜索可合成样板（支持拼音）…') : (isEn ? 'Search all ME storage items…' : '搜索全网物品/流体（中键可直接下单）…')}
                value={query}
                onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
                onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
              />
              <button class={`btn btn-xs ${stackFilter === 'all' ? 'active' : ''}`} onClick={() => setStackFilter('all')}>{isEn ? 'All' : '全部'}</button>
              <button class={`btn btn-xs ${stackFilter === 'item' ? 'active' : ''}`} onClick={() => setStackFilter('item')}>{isEn ? 'Items' : '物品'}</button>
              <button class={`btn btn-xs ${stackFilter === 'fluid' ? 'active' : ''}`} onClick={() => setStackFilter('fluid')}>{isEn ? 'Fluids' : '流体'}</button>
            </div>
            <span class="muted" style="font-size:12px">
              {preferredCpu >= 0
                ? `${isEn ? 'Preferred CPU:' : '偏好 CPU：'} ${cpus.find((c) => c.index === preferredCpu)?.name || `#${preferredCpu}`}`
                : (isEn ? 'Middle-click any craftable row to order immediately' : '提示：支持单键下单或中键快速弹出合成计划')}
            </span>
          </div>

          {loadingList ? (
            <div class="muted" style="text-align:center;padding:28px">{isEn ? 'Loading AE catalog…' : '加载中…'}</div>
          ) : (tab === 'patterns' ? displayedCraftables : displayedAllItems).length === 0 ? (
            <div class="muted" style="text-align:center;padding:28px">{isEn ? 'No matching items found.' : '未找到匹配项'}</div>
          ) : (
            <div style="max-height:400px;overflow-y:auto">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Item / Fluid' : '物品 / 流体'}</th>
                    <th style="width:130px">{isEn ? 'In Stock' : '当前库存'}</th>
                    <th style="width:110px">{isEn ? 'Flow' : '流速'}</th>
                    <th style="width:170px">{isEn ? 'Action' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {(tab === 'patterns' ? displayedCraftables : displayedAllItems).map((it) => {
                    const flowTxt = formatFlow(it.flowPerSec || 0, it.unit || '');
                    return (
                      <tr
                        key={it.key}
                        onMouseDown={(e) => {
                          if (e.button === 1 && it.craftable) {
                            e.preventDefault();
                            openOrderModal(it, 1);
                          }
                        }}
                      >
                        <td>
                          <div class="row" style="gap:8px;flex-wrap:nowrap">
                            <ItemIcon iconKey={it.iconKey} name={it.displayName} size={24} />
                            <div style="min-width:0">
                              <div class="row" style="gap:6px">
                                <strong>{it.displayName}</strong>
                                {it.craftable && <span class="badge b-ok" style="font-size:10px">{isEn ? 'Craftable' : '可合成'}</span>}
                              </div>
                              <div class="muted mono-sm" style="font-size:11px">{it.key}</div>
                            </div>
                          </div>
                        </td>
                        <td class="mono-sm c-cyan">{formatCompactCount(it.count, it.unit)}</td>
                        <td class={`mono-sm ${(it.flowPerSec || 0) > 0 ? 'c-ok' : (it.flowPerSec || 0) < 0 ? 'c-err' : 'muted'}`}>
                          {flowTxt || '—'}
                        </td>
                        <td>
                          <div class="row" style="gap:5px;flex-wrap:nowrap">
                            {it.craftable && (
                              <button class="btn btn-xs primary" disabled={!canCraft} onClick={() => openOrderModal(it, 1)}>
                                {isEn ? 'Order' : '下单'}
                              </button>
                            )}
                            {it.craftable && (
                              <button class="btn btn-xs" onClick={() => jumpToTree(it)}>
                                {isEn ? 'Tree' : '缺口树'}
                              </button>
                            )}
                          </div>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}

      {/* TAB 3: Recursive Material Shortage Tree */}
      {tab === 'tree' && (
        <div class="card">
          <div class="row" style="gap:8px;margin-bottom:10px">
            <input
              type="text"
              style="flex:1;min-width:240px"
              placeholder={isEn ? 'Enter item key or select below (e.g. minecraft:iron_ingot@0)…' : '输入物品 Key 或从下方下拉选择可合成目标…'}
              value={treeKey}
              onInput={(e) => setTreeKey((e.target as HTMLInputElement).value)}
              onKeyDown={(e) => { if (e.key === 'Enter') buildTree(); }}
            />
            <select
              style="max-width:240px"
              value=""
              onChange={(e) => {
                const k = (e.target as HTMLSelectElement).value;
                if (!k) return;
                const found = craftables.find((c) => c.key === k);
                setTreeKey(k);
                setTreeDisplayName(found?.displayName || k);
                buildTree(k, treeAmount);
              }}
            >
              <option value="">{isEn ? 'Quick pick pattern…' : '快捷选择网络样板…'}</option>
              {craftables.slice(0, 80).map((c) => (
                <option key={c.key} value={c.key}>{c.displayName}</option>
              ))}
            </select>
            <input
              type="number"
              min={1}
              max={1000000}
              style="width:100px"
              value={treeAmount}
              onInput={(e) => setTreeAmount(Math.max(1, Number((e.target as HTMLInputElement).value) || 1))}
            />
            <button class="btn primary" disabled={loadingTree || !treeKey.trim()} onClick={() => buildTree()}>
              {loadingTree ? (isEn ? 'Building…' : '展开中…') : (isEn ? 'Analyze Tree' : '展开缺口树')}
            </button>
            {treeRoot && canCraft && (
              <button
                class="btn"
                onClick={() =>
                  openOrderModal(
                    {
                      key: treeRoot.key,
                      displayName: treeRoot.displayName || treeDisplayName || treeKey,
                      enName: treeRoot.enName,
                      iconKey: treeRoot.iconKey,
                      stackType: treeRoot.stackType,
                      unit: treeRoot.unit
                    },
                    treeAmount
                  )
                }
              >
                {isEn ? 'Simulate & Order' : '直接下单'}
              </button>
            )}
          </div>

          {treeTruncated && (
            <div class="badge b-warn" style="margin-bottom:8px">
              {isEn ? 'Some branches were pruned due to max depth (8) or recipe cycle.' : '部分分支已触发最大深度（8 层）或循环配方保护剪枝'}
            </div>
          )}

          {shortages.length > 0 && (
            <div class="gd-kpi-mini" style="border-color:rgba(248,113,113,0.45);margin-bottom:10px">
              <div style="font-size:12.5px;font-weight:700;color:var(--red);margin-bottom:6px">
                {isEn ? `Base Material Shortages (${shortages.length})` : `底层原材料缺口汇总（共 ${shortages.length} 种）`}
              </div>
              <div class="row" style="gap:6px">
                {shortages.map((sh) => (
                  <span key={sh.key} class="gd-pill pill-err">
                    {sh.displayName}: −{formatExactCount(sh.missing, sh.unit)}
                  </span>
                ))}
              </div>
            </div>
          )}

          {treeRoot ? (
            <div class="ae-plan-scroll" style="padding:10px;max-height:420px">
              <RecursiveTreeNode
                node={treeRoot}
                depth={0}
                isEn={isEn}
                onOrder={(target) => setCraftTarget(target)}
              />
            </div>
          ) : (
            <div class="muted" style="text-align:center;padding:30px">
              {isEn ? 'Select a craftable item and click Analyze Tree to inspect recursive shortages.' : '选择任意可合成目标并点击「展开缺口树」，即可递归定位每层缺料。'}
            </div>
          )}
        </div>
      )}

      {/* BOTTOM LIVE SECTION: Active In-Progress CPUs + Persistent Order History */}
      <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(360px,1fr));gap:12px;align-items:start">
        {/* Live Active Orders */}
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div class="row">
              <h3 style="margin:0">{isEn ? 'In-Progress Crafting Orders' : '进行中合成订单'}</h3>
              <span class={`badge ${busyCpus.length > 0 ? 'b-warn' : 'b-ok'}`}>{busyCpus.length} {isEn ? 'active' : '运行中'}</span>
            </div>
          </div>

          {busyCpus.length === 0 ? (
            <div class="muted" style="text-align:center;padding:24px">
              {isEn ? 'All Crafting CPUs are currently idle.' : '当前所有合成 CPU 均为空闲状态'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:8px">
              {busyCpus.map((cpu) => {
                const pct = cpu.startCount > 0
                  ? Math.max(0, Math.min(100, Math.round(((cpu.startCount - cpu.remaining) / cpu.startCount) * 100)))
                  : 0;
                return (
                  <div key={cpu.index} class="gd-kpi-mini">
                    <div class="row" style="justify-content:space-between;margin-bottom:5px">
                      <div class="row" style="gap:7px">
                        <ItemIcon iconKey={cpu.outputIconKey || ''} name={cpu.outputName || '?'} size={22} />
                        <strong>{cpu.outputName || 'Crafting'}</strong>
                      </div>
                      <span class={`badge ${cpu.suspended ? 'b-warn' : 'b-info'}`}>
                        {cpu.name} · {cpu.suspended ? (isEn ? 'Paused' : '已暂停') : `${pct}%`}
                      </span>
                    </div>
                    <div class="muted mono-sm" style="font-size:11.5px;margin-bottom:5px">
                      {isEn ? 'Target' : '目标'}: {formatExactCount(cpu.outputAmount || 0, cpu.outputUnit || '')} · {isEn ? 'Rem' : '剩'} {cpu.remaining} · {cpu.elapsedSec}s
                    </div>
                    <div class="ae-progress-track">
                      <div class="ae-progress-fill" style={`width:${pct}%`} />
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>

        {/* Historical Orders with One-Click Reorder */}
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div class="row">
              <h3 style="margin:0">{isEn ? 'Order History' : '历史下单记录'}</h3>
              <span class="badge b-info">{orders.length}</span>
            </div>
          </div>

          {orders.length === 0 ? (
            <div class="muted" style="text-align:center;padding:24px">
              {isEn ? 'No order history yet.' : '暂无历史下单记录'}
            </div>
          ) : (
            <div style="max-height:320px;overflow-y:auto">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Time' : '时间'}</th>
                    <th>{isEn ? 'Output' : '产物'}</th>
                    <th style="width:86px">{isEn ? 'Amt' : '数量'}</th>
                    <th style="width:74px">{isEn ? 'Status' : '状态'}</th>
                    <th style="width:94px">{isEn ? 'Action' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {orders.map((o) => (
                    <tr key={o.id}>
                      <td class="muted mono-sm" style="font-size:11px;white-space:nowrap">{formatTime(o.ts)}</td>
                      <td>
                        <div class="row" style="gap:6px;flex-wrap:nowrap">
                          <ItemIcon iconKey={o.iconKey} name={o.displayName || o.key} size={18} />
                          <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:150px">
                            {o.displayName || o.key}
                          </span>
                        </div>
                      </td>
                      <td class="mono-sm">{formatCompactCount(o.amount, o.unit || '')}</td>
                      <td>
                        <span class={`badge ${o.status === 'submitted' ? 'b-ok' : 'b-err'}`}>
                          {o.status === 'submitted' ? (isEn ? 'OK' : '成功') : (isEn ? 'Fail' : '失败')}
                        </span>
                      </td>
                      <td>
                        {canCraft && (
                          <button
                            class="btn btn-xs primary"
                            onClick={() =>
                              setCraftTarget({
                                key: o.key,
                                displayName: o.displayName || o.key,
                                enName: o.enName,
                                iconKey: o.iconKey || '',
                                stackType: o.stackType || 'item',
                                unit: o.unit || '',
                                initialAmount: Math.max(1, o.amount || 1)
                              })
                            }
                          >
                            {isEn ? 'Reorder' : '再次下单'}
                          </button>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      </div>

      {/* Craft Simulation & Submit Modal */}
      {craftTarget && bridgeId && (
        <AeCraftModal
          bridgeId={bridgeId}
          target={craftTarget}
          supportsIgnoreMissing={supportsIgnoreMissing}
          onClose={() => setCraftTarget(null)}
          onSubmitted={(msg) => {
            setNotice(msg);
            refreshStatusAndOrders(bridgeId);
          }}
        />
      )}
    </div>
  );
}
