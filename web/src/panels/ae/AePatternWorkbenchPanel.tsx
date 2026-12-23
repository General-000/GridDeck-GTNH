import { useEffect, useMemo, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount } from './format';
import { matchesSearch } from './pinyin';
import { PatternGenSubTab } from '../addons/StoragePlusWidgets';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface StackRef {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  count: number;
}

interface PatternInfo {
  slot: number;
  craftable: boolean;
  outputs: StackRef[];
  inputs: StackRef[];
}

interface InterfaceGroup {
  interfaceId: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  rows: number;
  rowSize: number;
  freeSlots: number;
  patterns: PatternInfo[];
}

interface RecipeItem {
  recipeId: number;
  output: { key: string; displayName: string; enName?: string; iconKey: string; count: number };
  grid: Array<{ slot: number; key: string; displayName: string; enName?: string; iconKey: string; count?: number }>;
  shapeless: boolean;
}

interface CatalogEntry {
  key: string;
  iconKey: string;
  displayName: string;
  enName?: string;
  stackType: string;
  unit: string;
  inStock: number;
}

interface BufferEntry {
  bufferId: string;
  craftable: boolean;
  primaryOutputName: string;
  primaryOutputKey: string;
  primaryOutputIconKey: string;
  sourceInterfaceId: string;
  sourceInterfaceName: string;
  sourceSlot: number;
  stashedAt: number;
  inputs: StackRef[];
  outputs: StackRef[];
}

interface EditingSlotTarget {
  interfaceId: string;
  interfaceName: string;
  slot: number;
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
  const n = Number(v);
  return Number.isFinite(n) ? n : def;
}

const RECESSED_WELL =
  'background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px';

function TinyIcon({
  iconKey,
  label,
  size = 28,
  isFluid = false,
  isEssentia = false
}: {
  iconKey: string;
  label: string;
  size?: number;
  isFluid?: boolean;
  isEssentia?: boolean;
}) {
  return <GameIcon iconKey={iconKey} label={label} size={size} isFluid={isFluid} isEssentia={isEssentia} />;
}

function MiniSlotBox({
  iconKey,
  label,
  stackType,
  boxSize = 32,
  iconSize = 24
}: {
  iconKey: string;
  label: string;
  stackType?: string;
  boxSize?: number;
  iconSize?: number;
}) {
  const isFluid = stackType === 'fluid';
  const isEssentia = stackType === 'essentia';
  const bg = isFluid
    ? 'background:linear-gradient(180deg, rgba(56,189,248,0.14), var(--slot-bg))'
    : isEssentia
      ? 'background:linear-gradient(180deg, rgba(129,140,248,0.14), var(--slot-bg))'
      : 'background:var(--slot-bg)';
  return (
    <div
      style={`width:${boxSize}px;height:${boxSize}px;min-width:${boxSize}px;display:inline-flex;align-items:center;justify-content:center;${bg};border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:2px;flex-shrink:0`}
    >
      <TinyIcon iconKey={iconKey} label={label} size={iconSize} isFluid={isFluid} isEssentia={isEssentia} />
    </div>
  );
}

export default function AePatternWorkbenchPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onSelectNetwork,
  onFocusInRts
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canEdit = !isGuest && !browsingMode;
  const hasPatternGen = useMemo(
    () => (hello?.capabilities || []).includes('ext.storage_plus.patterngen'),
    [hello?.capabilities]
  );

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');

  // Left pane: Recipes vs Network Patterns
  const [leftTab, setLeftTab] = useState<'recipes' | 'patterns'>('patterns');
  const [leftQuery, setLeftQuery] = useState('');
  const [recipes, setRecipes] = useState<RecipeItem[]>([]);
  const [searchingRecipes, setSearchingRecipes] = useState(false);

  // Center pane: Pattern Editor (3x3 Crafting vs 9x3 Processing)
  const [mode, setMode] = useState<'crafting' | 'processing'>('processing');
  const [craftGrid, setCraftGrid] = useState<Array<StackRef | null>>(() => Array(9).fill(null));
  const [selectedCraftSlot, setSelectedCraftSlot] = useState(0);
  const [craftPreview, setCraftPreview] = useState<{ valid: boolean; output?: { displayName: string; iconKey: string; count: number } } | null>(null);
  const [procInputs, setProcInputs] = useState<StackRef[]>([]);
  const [procOutputs, setProcOutputs] = useState<StackRef[]>([]);
  const [pickTarget, setPickTarget] = useState<'input' | 'output'>('input');
  const [substitute, setSubstitute] = useState(false);
  const [beSubstitute, setBeSubstitute] = useState(false);
  const [editingTarget, setEditingTarget] = useState<EditingSlotTarget | null>(null);
  const [saving, setSaving] = useState(false);

  // Center inline catalog picker
  const [catQuery, setCatQuery] = useState('');
  const [catType, setCatType] = useState<'all' | 'item' | 'fluid'>('all');
  const [catalog, setCatalog] = useState<CatalogEntry[]>([]);
  const [searchingCat, setSearchingCat] = useState(false);

  // Right pane: ME Interfaces + Swap Mode + 54-slot Physical Buffer
  const [interfaces, setInterfaces] = useState<InterfaceGroup[]>([]);
  const [ifaceQuery, setIfaceQuery] = useState('');
  const [selectedInterfaceId, setSelectedInterfaceId] = useState('');
  const [swapMode, setSwapMode] = useState(false);
  const [swapSource, setSwapSource] = useState<{ interfaceId: string; interfaceName: string; slot: number } | null>(null);
  const [bufferEntries, setBufferEntries] = useState<BufferEntry[]>([]);
  const [bufferCap, setBufferCap] = useState(54);

  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');
  const [loading, setLoading] = useState(false);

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
      const raw = sessionStorage.getItem('griddeck_pattern_import');
      if (raw) {
        sessionStorage.removeItem('griddeck_pattern_import');
        const parsed = asRec(JSON.parse(raw));
        const impMode = asStr(parsed.mode) === 'crafting' ? 'crafting' : 'processing';
        const impInputs = asArr(parsed.inputs).map((it) => {
          const r = asRec(it);
          const st = asStr(r.stackType, 'item');
          return {
            key: asStr(r.key),
            displayName: asStr(r.displayName, asStr(r.key)),
            enName: asStr(r.enName) || undefined,
            iconKey: asStr(r.iconKey),
            stackType: st,
            unit: asStr(r.unit, st === 'fluid' ? 'mB' : ''),
            count: Math.max(1, asNum(r.count, 1)),
            slot: asNum(r.slot, -1)
          };
        }).filter((s) => s.key);
        const impOutputs = asArr(parsed.outputs).map((it) => {
          const r = asRec(it);
          const st = asStr(r.stackType, 'item');
          return {
            key: asStr(r.key),
            displayName: asStr(r.displayName, asStr(r.key)),
            enName: asStr(r.enName) || undefined,
            iconKey: asStr(r.iconKey),
            stackType: st,
            unit: asStr(r.unit, st === 'fluid' ? 'mB' : ''),
            count: Math.max(1, asNum(r.count, 1))
          };
        }).filter((s) => s.key);

        if (impInputs.length > 0 || impOutputs.length > 0) {
          setEditingTarget(null);
          const catName = asStr(parsed.categoryName, asStr(parsed.category, 'Recipe'));
          const mainOut = impOutputs[0]?.displayName || catName;
          if (impMode === 'crafting') {
            setMode('crafting');
            const nextGrid: Array<StackRef | null> = Array(9).fill(null);
            impInputs.slice(0, 9).forEach((s, idx) => {
              const targetSlot = s.slot >= 0 && s.slot < 9 && !nextGrid[s.slot] ? s.slot : idx;
              nextGrid[targetSlot] = {
                key: s.key,
                displayName: s.displayName,
                enName: s.enName,
                iconKey: s.iconKey,
                stackType: 'item',
                unit: '',
                count: 1
              };
            });
            setCraftGrid(nextGrid);
            setNotice(
              isEn
                ? `Imported crafting recipe "${mainOut}" (${catName}) into 3×3 editor.`
                : `已从配方库导入「${mainOut}」（${catName}）至 3×3 合成样板编辑器。`
            );
          } else {
            setMode('processing');
            setProcInputs(impInputs.slice(0, 18).map(({ slot: _slot, ...rest }) => rest));
            setProcOutputs(impOutputs.slice(0, 6));
            setNotice(
              isEn
                ? `Imported processing recipe "${mainOut}" (${catName}) into 9×3 editor.`
                : `已从配方库导入「${mainOut}」（${catName}）至 9×3 处理样板编辑器。`
            );
          }
        }
      }
    } catch {
      // ignore malformed sessionStorage import payload
    }
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  async function refreshInterfacesAndBuffer(targetBridge = bridgeId) {
    if (!targetBridge) return;
    setLoading(true);
    try {
      const [iRes, bRes] = await Promise.all([
        socket.request('ext.ae.interfaces.list', { payload: { bridgeId: targetBridge } }, 8000),
        socket.request('ext.ae.pattern.buffer.list', { payload: { bridgeId: targetBridge } }, 6000).catch(() => ({ payload: {} }))
      ]);
      const ip = asRec(iRes.payload);
      const groups = asArr(ip.groups) as InterfaceGroup[];
      setInterfaces(groups);
      if (groups.length > 0) {
        setSelectedInterfaceId((cur) => (cur && groups.some((g) => g.interfaceId === cur) ? cur : groups[0].interfaceId));
      } else {
        setSelectedInterfaceId('');
      }
      const bp = asRec(bRes.payload);
      setBufferEntries(asArr(bp.entries) as BufferEntry[]);
      setBufferCap(asNum(bp.capacity, 54));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    setEditingTarget(null);
    setSwapSource(null);
    refreshInterfacesAndBuffer(bridgeId);
  }, [bridgeId]);

  // Search recipes in left pane when leftTab === 'recipes'
  useEffect(() => {
    if (!bridgeId || leftTab !== 'recipes') return;
    const t = window.setTimeout(async () => {
      setSearchingRecipes(true);
      try {
        const res = await socket.request('ext.ae.workbench.recipes', { payload: { bridgeId, query: leftQuery.trim(), limit: 40 } }, 6000);
        const p = asRec(res.payload);
        setRecipes(asArr(p.recipes) as RecipeItem[]);
      } catch (e) {
        setNotice((e as Error).message);
      } finally {
        setSearchingRecipes(false);
      }
    }, 220);
    return () => window.clearTimeout(t);
  }, [bridgeId, leftTab, leftQuery]);

  // Search item/fluid catalog in center pane
  useEffect(() => {
    if (!bridgeId) return;
    const t = window.setTimeout(async () => {
      setSearchingCat(true);
      try {
        const res = await socket.request(
          'ext.ae.catalog.search',
          { payload: { bridgeId, query: catQuery.trim(), stackType: mode === 'crafting' ? 'item' : catType, limit: 48 } },
          7000
        );
        const p = asRec(res.payload);
        setCatalog(asArr(p.entries) as CatalogEntry[]);
      } catch {
        setCatalog([]);
      } finally {
        setSearchingCat(false);
      }
    }, 220);
    return () => window.clearTimeout(t);
  }, [bridgeId, catQuery, catType, mode]);

  // Live crafting preview in 3x3 mode
  useEffect(() => {
    if (!bridgeId || mode !== 'crafting') return;
    const slots: Array<{ slot: number; key: string }> = [];
    for (let i = 0; i < 9; i++) {
      if (craftGrid[i]) slots.push({ slot: i, key: craftGrid[i]!.key });
    }
    if (slots.length === 0) {
      setCraftPreview(null);
      return;
    }
    const t = window.setTimeout(async () => {
      try {
        const res = await socket.request('ext.ae.workbench.preview', { payload: { bridgeId, slots } }, 5000);
        setCraftPreview((res.payload || null) as { valid: boolean; output?: { displayName: string; iconKey: string; count: number } } | null);
      } catch {
        setCraftPreview({ valid: false });
      }
    }, 150);
    return () => window.clearTimeout(t);
  }, [bridgeId, mode, craftGrid]);

  // Flatten all patterns across interfaces for Left Pane 'patterns' view
  const flattenedPatterns = useMemo(() => {
    const out: Array<{ group: InterfaceGroup; pattern: PatternInfo }> = [];
    for (const g of interfaces) {
      for (const pat of g.patterns || []) {
        if (leftQuery.trim()) {
          const hitGroup = matchesSearch(leftQuery, g.name);
          const hitOut = (pat.outputs || []).some((o) => matchesSearch(leftQuery, o.displayName, o.enName, o.key));
          const hitIn = (pat.inputs || []).some((i) => matchesSearch(leftQuery, i.displayName, i.enName, i.key));
          if (!hitGroup && !hitOut && !hitIn) continue;
        }
        out.push({ group: g, pattern: pat });
      }
    }
    return out;
  }, [interfaces, leftQuery]);

  const filteredInterfaces = useMemo(() => {
    const q = ifaceQuery.trim();
    if (!q) return interfaces;
    return interfaces.filter((g) => {
      if (matchesSearch(q, g.name, `${g.x} ${g.y} ${g.z}`)) return true;
      return (g.patterns || []).some((p) => (p.outputs || []).some((o) => matchesSearch(q, o.displayName, o.enName, o.key)));
    });
  }, [interfaces, ifaceQuery]);

  function loadRecipeIntoEditor(rec: RecipeItem) {
    setEditingTarget(null);
    setMode('crafting');
    const nextGrid: Array<StackRef | null> = Array(9).fill(null);
    for (const g of rec.grid || []) {
      if (g.slot >= 0 && g.slot < 9) {
        nextGrid[g.slot] = {
          key: g.key,
          displayName: g.displayName,
          enName: g.enName,
          iconKey: g.iconKey,
          stackType: 'item',
          unit: '',
          count: 1
        };
      }
    }
    setCraftGrid(nextGrid);
    setNotice(isEn ? `Loaded recipe "${rec.output?.displayName}" into 3×3 editor` : `已将配方「${rec.output?.displayName}」载入 3×3 编辑器`);
  }

  function loadPatternIntoEditor(group: InterfaceGroup, pat: PatternInfo) {
    setEditingTarget({ interfaceId: group.interfaceId, interfaceName: group.name, slot: pat.slot });
    setSelectedInterfaceId(group.interfaceId);
    if (pat.craftable && (pat.inputs || []).length <= 9) {
      setMode('crafting');
      const nextGrid: Array<StackRef | null> = Array(9).fill(null);
      (pat.inputs || []).slice(0, 9).forEach((inp, idx) => {
        nextGrid[idx] = { ...inp, count: 1 };
      });
      setCraftGrid(nextGrid);
    } else {
      setMode('processing');
      setProcInputs((pat.inputs || []).map((r) => ({ ...r, count: Math.max(1, r.count || 1) })));
      setProcOutputs((pat.outputs || []).map((r) => ({ ...r, count: Math.max(1, r.count || 1) })));
    }
    setNotice(
      isEn
        ? `Editing ${group.name} slot #${pat.slot} (in-place overwrite consumes 0 blank patterns)`
        : `正在编辑 ${group.name} 槽位 #${pat.slot}（原槽位保存回写不消耗空白样板）`
    );
  }

  function pickCatalogEntry(entry: CatalogEntry) {
    if (mode === 'crafting') {
      if (entry.stackType !== 'item') {
        setNotice(isEn ? 'Crafting patterns only accept items; switch to Processing for fluids.' : '3×3 合成样板仅支持物品；流体请切至「9×3 处理样板」');
        return;
      }
      setCraftGrid((prev) => {
        const next = prev.slice();
        const idx = selectedCraftSlot >= 0 && selectedCraftSlot < 9 ? selectedCraftSlot : 0;
        next[idx] = {
          key: entry.key,
          displayName: entry.displayName,
          enName: entry.enName,
          iconKey: entry.iconKey,
          stackType: 'item',
          unit: '',
          count: 1
        };
        const nextEmpty = next.findIndex((s, i) => i > idx && !s);
        if (nextEmpty >= 0) setSelectedCraftSlot(nextEmpty);
        return next;
      });
    } else {
      const slotItem: StackRef = {
        key: entry.key,
        displayName: entry.displayName,
        enName: entry.enName,
        iconKey: entry.iconKey,
        stackType: entry.stackType,
        unit: entry.unit || (entry.stackType === 'fluid' ? 'mB' : ''),
        count: entry.stackType === 'fluid' ? 1000 : 1
      };
      if (pickTarget === 'input') {
        setProcInputs((prev) => (prev.length >= 18 ? prev : [...prev, slotItem]));
      } else {
        setProcOutputs((prev) => (prev.length >= 6 ? prev : [...prev, slotItem]));
      }
    }
  }

  function buildPayloadSlots() {
    const inputs: Array<{ slot: number; key: string; count: number }> = [];
    const outputs: Array<{ slot: number; key: string; count: number }> = [];
    if (mode === 'crafting') {
      craftGrid.forEach((cell, i) => {
        if (cell) inputs.push({ slot: i, key: cell.key, count: 1 });
      });
    } else {
      procInputs.forEach((s, i) => inputs.push({ slot: i, key: s.key, count: Math.max(1, s.count) }));
      procOutputs.forEach((s, i) => outputs.push({ slot: i, key: s.key, count: Math.max(1, s.count) }));
    }
    return { inputs, outputs };
  }

  async function handleOverwriteInPlace() {
    if (!canEdit || !bridgeId || !editingTarget) return;
    const { inputs, outputs } = buildPayloadSlots();
    if (inputs.length === 0 || (mode === 'processing' && outputs.length === 0)) {
      setNotice(isEn ? 'Pattern inputs/outputs cannot be empty' : '样板原料/产物不能为空');
      return;
    }
    setSaving(true);
    try {
      const res = await socket.request(
        'ext.ae.pattern.overwrite',
        {
          payload: {
            bridgeId,
            interfaceId: editingTarget.interfaceId,
            slot: editingTarget.slot,
            mode,
            inputs,
            outputs,
            substitute,
            allowSubstitute: substitute,
            beSubstitute
          }
        },
        10000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Pattern overwritten in place (0 blank patterns consumed)' : '原槽位样板覆写成功（未消耗空白样板）'));
      refreshInterfacesAndBuffer(bridgeId);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setSaving(false);
    }
  }

  async function handleEncodeInsert(dest: 'interface' | 'storage') {
    if (!canEdit || !bridgeId) return;
    const { inputs, outputs } = buildPayloadSlots();
    if (inputs.length === 0 || (mode === 'processing' && outputs.length === 0)) {
      setNotice(isEn ? 'Pattern inputs/outputs cannot be empty' : '样板原料/产物不能为空');
      return;
    }
    if (dest === 'interface' && !selectedInterfaceId) {
      setNotice(isEn ? 'Select a target ME Interface on the right pane first' : '请先在右侧选择一个目标 ME 接口');
      return;
    }
    setSaving(true);
    try {
      const payload = {
        bridgeId,
        mode,
        inputs,
        outputs,
        substitute,
        beSubstitute,
        destination: dest,
        interfaceId: dest === 'interface' ? selectedInterfaceId : undefined
      };
      const res = await socket.request('ext.ae.pattern.encode', { payload }, 10000);
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Pattern encoded successfully' : '样板编码并写入成功'));
      refreshInterfacesAndBuffer(bridgeId);
    } catch (e) {
      setNotice((e as Error).message);
    } finally {
      setSaving(false);
    }
  }

  async function handleSlotClick(group: InterfaceGroup, slotIdx: number, pat: PatternInfo | undefined) {
    setSelectedInterfaceId(group.interfaceId);
    if (swapMode && canEdit) {
      if (!swapSource) {
        if (!pat) {
          setNotice(isEn ? 'Pick an occupied source slot first' : '交换模式：请先点击一个已有样板的源槽位');
          return;
        }
        setSwapSource({ interfaceId: group.interfaceId, interfaceName: group.name, slot: slotIdx });
        setNotice(isEn ? `Selected source ${group.name} #${slotIdx} — click target slot to swap/move` : `已选源槽位 ${group.name} #${slotIdx}，请点击任意目标槽位对调/移动`);
        return;
      }
      if (swapSource.interfaceId === group.interfaceId && swapSource.slot === slotIdx) {
        setSwapSource(null);
        return;
      }
      try {
        const res = await socket.request(
          'ext.ae.pattern.swap',
          {
            payload: {
              bridgeId,
              srcInterfaceId: swapSource.interfaceId,
              srcSlot: swapSource.slot,
              dstInterfaceId: group.interfaceId,
              dstSlot: slotIdx
            }
          },
          8000
        );
        const p = asRec(res.payload);
        setNotice(asStr(p.message, isEn ? 'Patterns swapped' : '样板槽位移动/对调成功'));
        setSwapSource(null);
        refreshInterfacesAndBuffer(bridgeId);
      } catch (e) {
        setNotice((e as Error).message);
        setSwapSource(null);
      }
      return;
    }

    if (pat) {
      loadPatternIntoEditor(group, pat);
    } else {
      setEditingTarget(null);
    }
  }

  async function handleStash(group: InterfaceGroup, slotIdx: number) {
    if (!canEdit || !bridgeId) return;
    try {
      const res = await socket.request(
        'ext.ae.pattern.buffer.stash',
        { payload: { bridgeId, interfaceId: group.interfaceId, slot: slotIdx } },
        8000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Stashed physical pattern to 54-slot buffer' : '已将物理样板移入 54 格缓存区'));
      if (editingTarget?.interfaceId === group.interfaceId && editingTarget?.slot === slotIdx) {
        setEditingTarget(null);
      }
      refreshInterfacesAndBuffer(bridgeId);
    } catch (e) {
      setNotice((e as Error).message);
    }
  }

  async function handlePop(buf: BufferEntry) {
    if (!canEdit || !bridgeId) return;
    if (!selectedInterfaceId) {
      setNotice(isEn ? 'Select a target ME Interface first' : '请先在上方点击选中一个目标 ME 接口');
      return;
    }
    try {
      const res = await socket.request(
        'ext.ae.pattern.buffer.pop',
        { payload: { bridgeId, bufferId: buf.bufferId, interfaceId: selectedInterfaceId, slot: -1 } },
        8000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? 'Popped pattern into selected ME Interface' : '已将缓存样板写回所选 ME 接口'));
      refreshInterfacesAndBuffer(bridgeId);
    } catch (e) {
      setNotice((e as Error).message);
    }
  }

  function scaleProc(factor: number) {
    const fn = (list: StackRef[]) =>
      list.map((s) => ({
        ...s,
        count: factor > 0 ? Math.min(1_000_000, s.count * factor) : Math.max(1, Math.floor(s.count / Math.abs(factor)))
      }));
    setProcInputs(fn);
    setProcOutputs(fn);
  }

  const selectedIfaceObj = interfaces.find((g) => g.interfaceId === selectedInterfaceId) || null;

  return (
    <div style="min-width:0">
      {/* Banner */}
      <div class="gd-page-banner">
        <div style="min-width:0">
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="patterns" size={18} />
            <span>{isEn ? 'AE2 3-Pane Pattern Workbench' : 'AE2 三栏专业样板工作台'}</span>
            <span class={`badge ${mode === 'crafting' ? 'b-warn' : 'b-info'}`}>
              {mode === 'crafting' ? (isEn ? '3×3 CRAFT' : '3×3 合成') : (isEn ? '9×3 PROC' : '9×3 处理')}
            </span>
          </div>
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'Vanilla AE2 + AE2FC pattern authoring: recipe & network browser, in-place overwrite (0 blank patterns), cross-interface slot swap & 54-slot physical buffer.'
              : '纯原版 AE2 + AE2FC 样板工作台：左栏配方/样板检索 · 中栏原槽覆写不耗空白样板 · 右栏跨接口对调与 54 格物理缓存区。'}
          </div>
        </div>
        <div class="row" style="gap:6px">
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
          <button class="btn btn-xs primary" disabled={loading || !bridgeId} onClick={() => refreshInterfacesAndBuffer(bridgeId)}>
            <Icon name="refresh" size={12} />
            <span>{loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh' : '刷新')}</span>
          </button>
        </div>
      </div>

      {notice && (
        <div
          class="card"
          style="border-color:var(--accent);border-left:3px solid var(--accent);padding:9px 13px;display:flex;justify-content:space-between;align-items:center;gap:10px"
        >
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);border-left:3px solid var(--red);color:var(--red);padding:9px 13px">
          {err}
        </div>
      )}

      {/* 3-Pane Workspace */}
      <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(min(320px,100%),1fr));gap:12px;align-items:start;min-width:0">
        {/* LEFT PANE: Recipe Library OR Flattened Network Patterns */}
        <div class="card" style="margin-bottom:0;min-width:0">
          <div class="row" style="justify-content:space-between;margin-bottom:8px;gap:6px">
            <div class="gd-seg">
              <button
                type="button"
                class={`gd-seg-btn ${leftTab === 'patterns' ? 'active' : ''}`}
                onClick={() => setLeftTab('patterns')}
              >
                {isEn ? 'Patterns' : '网络样板'} ({flattenedPatterns.length})
              </button>
              <button
                type="button"
                class={`gd-seg-btn ${leftTab === 'recipes' ? 'active' : ''}`}
                onClick={() => setLeftTab('recipes')}
              >
                {isEn ? 'Recipes' : '配方库'}
              </button>
            </div>
            <span class="muted mono-sm" style="font-size:0.85rem">
              {leftTab === 'patterns' ? (isEn ? `${interfaces.length} IFACE` : `${interfaces.length} 个接口`) : (isEn ? '3×3 LIB' : '3×3 配方库')}
            </span>
          </div>

          <div style="position:relative;margin-bottom:8px">
            <input
              type="text"
              style="width:100%;padding-right:26px"
              placeholder={leftTab === 'recipes' ? (isEn ? 'Search crafting recipes…' : '搜索工作台配方…') : (isEn ? 'Search existing patterns / interfaces…' : '搜索已有样板 / 机器接口 (支持拼音)…')}
              value={leftQuery}
              onInput={(e) => setLeftQuery((e.target as HTMLInputElement).value)}
              onCompositionEnd={(e) => setLeftQuery((e.target as HTMLInputElement).value)}
            />
            {leftQuery && (
              <button
                type="button"
                title={isEn ? 'Clear' : '清空'}
                onClick={() => setLeftQuery('')}
                style="position:absolute;right:5px;top:50%;transform:translateY(-50%);border:none;background:transparent;color:var(--muted);cursor:pointer;font-size:0.88rem;padding:2px 4px"
              >
                ✕
              </button>
            )}
          </div>

          <div
            style="max-height:540px;overflow-y:auto;display:flex;flex-direction:column;gap:5px;padding:6px;background:var(--panel-alt);border:1px solid var(--border);border-radius:3px"
          >
            {leftTab === 'patterns' ? (
              flattenedPatterns.length === 0 ? (
                <div class="muted" style={`${RECESSED_WELL};text-align:center;padding:24px 12px;font-size:0.88rem`}>
                  {isEn ? 'No encoded patterns match query.' : '未找到匹配的网络样板'}
                </div>
              ) : (
                flattenedPatterns.slice(0, 100).map(({ group, pattern }) => {
                  const primary = pattern.outputs?.[0];
                  const isEditingThis = editingTarget?.interfaceId === group.interfaceId && editingTarget?.slot === pattern.slot;
                  return (
                    <div
                      key={`${group.interfaceId}:${pattern.slot}`}
                      class={`gd-list-row ${isEditingThis ? 'selected' : ''}`}
                      style="cursor:pointer;padding:6px 8px"
                      onClick={() => loadPatternIntoEditor(group, pattern)}
                    >
                      <div class="row" style="gap:8px;min-width:0;flex:1;flex-wrap:nowrap">
                        <MiniSlotBox
                          iconKey={primary?.iconKey || ''}
                          label={primary?.displayName || '?'}
                          stackType={primary?.stackType}
                          boxSize={32}
                          iconSize={24}
                        />
                        <div style="min-width:0;flex:1">
                          <div style="font-weight:600;font-size:0.92rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                            {primary?.displayName || '?'}
                            {primary && primary.count > 1 ? ` ×${formatCompactCount(primary.count, primary.unit)}` : ''}
                          </div>
                          <div class="muted mono-sm" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                            {group.name} · #{pattern.slot}
                          </div>
                        </div>
                      </div>
                      <span class={`badge ${pattern.craftable ? 'b-warn' : 'b-info'}`} style="font-size:0.85rem">
                        {pattern.craftable ? (isEn ? '3×3' : '合成') : (isEn ? 'Proc' : '处理')}
                      </span>
                    </div>
                  );
                })
              )
            ) : (
              searchingRecipes ? (
                <div class="muted" style={`${RECESSED_WELL};text-align:center;padding:22px 12px;font-size:0.88rem`}>
                  {isEn ? 'Searching recipes…' : '正在检索配方…'}
                </div>
              ) : recipes.length === 0 ? (
                <div class="muted" style={`${RECESSED_WELL};text-align:center;padding:22px 12px;font-size:0.88rem`}>
                  {isEn ? 'Type a keyword to search recipes.' : '输入物品关键词检索配方'}
                </div>
              ) : (
                recipes.map((rec) => (
                  <div
                    key={rec.recipeId}
                    class="gd-list-row"
                    style="cursor:pointer;padding:6px 8px"
                    onClick={() => loadRecipeIntoEditor(rec)}
                  >
                    <div class="row" style="gap:8px;min-width:0;flex:1;flex-wrap:nowrap">
                      <MiniSlotBox
                        iconKey={rec.output?.iconKey || ''}
                        label={rec.output?.displayName || '?'}
                        boxSize={32}
                        iconSize={24}
                      />
                      <div style="min-width:0;flex:1">
                        <div style="font-weight:600;font-size:0.92rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {rec.output?.displayName} ×{rec.output?.count || 1}
                        </div>
                        <div class="muted" style="font-size:0.85rem">
                          {rec.shapeless ? (isEn ? 'Shapeless' : '无序') : (isEn ? 'Shaped' : '有序')} · {(rec.grid || []).length} {isEn ? 'inputs' : '格原料'}
                        </div>
                      </div>
                    </div>
                    <span class="badge b-warn" style="font-size:0.85rem">{isEn ? 'Load' : '载入'}</span>
                  </div>
                ))
              )
            )}
          </div>
        </div>

        {/* CENTER PANE: Authentic AE2 Pattern Terminal (3x3 Crafting / 9x3 Processing + Catalog Picker) */}
        <div class="card" style="margin-bottom:0;min-width:0">
          {/* Mode Switcher Bar: Clear Visual Separation Crafting (Amber) vs Processing (Cyan) */}
          <div class="row" style="justify-content:space-between;margin-bottom:9px;gap:6px">
            <div class="row" style="gap:5px">
              <button
                type="button"
                class={`btn btn-xs ${mode === 'crafting' ? 'accent' : ''}`}
                onClick={() => setMode('crafting')}
              >
                {isEn ? '3×3 Crafting' : '3×3 合成样板'}
              </button>
              <button
                type="button"
                class={`btn btn-xs ${mode === 'processing' ? 'primary' : ''}`}
                onClick={() => setMode('processing')}
              >
                {isEn ? '9×3 Processing (Items+Fluids)' : '9×3 处理样板 (物品+流体)'}
              </button>
            </div>
            {editingTarget && (
              <button type="button" class="btn btn-xs" onClick={() => setEditingTarget(null)}>
                {isEn ? 'New Pattern' : '切回新建'}
              </button>
            )}
          </div>

          {editingTarget && (
            <div
              class="gd-list-row selected"
              style="margin-bottom:9px;font-size:0.88rem;border-left:3px solid var(--accent)"
            >
              <span style="min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                {isEn ? 'In-place target:' : '原槽位编辑：'}
                <strong class="c-accent"> {editingTarget.interfaceName} #{editingTarget.slot}</strong>
              </span>
              <span class="gd-pill pill-ok">{isEn ? '0 Blank' : '不耗空白样板'}</span>
            </div>
          )}

          {/* Authentic AE2 Terminal Faceplate Well */}
          <div
            style={`background:var(--panel-alt);border:1px solid var(--border);border-top:2px solid ${mode === 'crafting' ? 'var(--accent)' : 'var(--cyan)'};border-radius:3px;padding:11px;margin-bottom:10px;box-shadow:inset 1px 1px 0 var(--bevel-hi), inset -1px -1px 0 var(--bevel-lo)`}
          >
            {mode === 'crafting' ? (
              <div>
                <div class="row" style="justify-content:space-between;margin-bottom:8px">
                  <span class="badge b-warn">
                    {isEn ? 'CRAFTING MATRIX · 3×3' : '工作台合成矩阵 · 3×3'}
                  </span>
                  <button type="button" class="btn btn-xs" onClick={() => setCraftGrid(Array(9).fill(null))}>
                    {isEn ? 'Clear 3×3' : '清空 3×3'}
                  </button>
                </div>

                {/* Recessed 3x3 Input Grid -> Arrow -> Recessed Output Slot */}
                <div class="row" style="gap:14px;justify-content:center;align-items:center;padding:6px 0">
                  <div style={`${RECESSED_WELL};padding:6px;background:var(--panel)`}>
                    <div class="ae-craft-3x3">
                      {craftGrid.map((cell, idx) => (
                        <div
                          key={idx}
                          class={`ae-slot ${selectedCraftSlot === idx ? 'selected' : ''}`}
                          title={cell ? `${cell.displayName} (${isEn ? 'Right-click to clear' : '右键清空'})` : `#${idx + 1}`}
                          onClick={() => setSelectedCraftSlot(idx)}
                          onContextMenu={(e) => {
                            e.preventDefault();
                            setCraftGrid((p) => { const n = p.slice(); n[idx] = null; return n; });
                          }}
                        >
                          {cell ? (
                            <TinyIcon iconKey={cell.iconKey} label={cell.displayName} size={34} />
                          ) : (
                            <span class="muted mono-sm" style="font-size:0.85rem;opacity:0.55">{idx + 1}</span>
                          )}
                        </div>
                      ))}
                    </div>
                  </div>

                  {/* Industrial Crafting Arrow */}
                  <div
                    style={`display:flex;flex-direction:column;align-items:center;gap:2px;color:${craftPreview?.valid ? 'var(--accent)' : 'var(--muted)'}`}
                    aria-hidden="true"
                  >
                    <svg width="28" height="22" viewBox="0 0 28 22" fill="none">
                      <path
                        d="M2 8H16V3L26 11L16 19V14H2V8Z"
                        fill="currentColor"
                        opacity={craftPreview?.valid ? '0.92' : '0.38'}
                      />
                    </svg>
                    <span class="mono-sm" style="font-size:0.85rem;letter-spacing:0.04em">
                      {craftPreview?.valid ? (isEn ? 'VALID' : '有效') : '3×3'}
                    </span>
                  </div>

                  {/* Double-Framed Recessed Output Slot */}
                  <div style="display:flex;flex-direction:column;align-items:center;gap:5px;min-width:96px">
                    <div
                      style={`padding:4px;background:var(--panel);border:1px solid ${craftPreview?.valid ? 'var(--accent)' : 'var(--border-strong)'};border-radius:3px;box-shadow:inset 1px 1px 0 var(--bevel-hi), inset -1px -1px 0 var(--bevel-lo)`}
                    >
                      <div class={`ae-slot ${craftPreview?.valid ? 'pinned' : ''}`} style="width:64px;height:64px">
                        {craftPreview?.valid && craftPreview.output ? (
                          <>
                            <TinyIcon iconKey={craftPreview.output.iconKey} label={craftPreview.output.displayName} size={38} />
                            <span class="ae-slot-count">×{craftPreview.output.count}</span>
                          </>
                        ) : (
                          <span class="muted" style="font-size:0.85rem">{isEn ? 'None' : '无配方'}</span>
                        )}
                      </div>
                    </div>
                    <div
                      class="muted"
                      style="font-size:0.85rem;text-align:center;max-width:112px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap"
                      title={craftPreview?.output?.displayName || ''}
                    >
                      {craftPreview?.output?.displayName || (isEn ? 'Output Preview' : '合成预览')}
                    </div>
                  </div>
                </div>

                <div class="muted" style="text-align:center;font-size:0.85rem;margin-top:4px">
                  {isEn
                    ? 'Click a slot to focus · Right-click to clear · Pick items from catalog below'
                    : '左键选中槽位 · 右键清空 · 从下方目录点击填入原料'}
                </div>
              </div>
            ) : (
              <div>
                {/* Processing Mode Controls */}
                <div class="row" style="justify-content:space-between;margin-bottom:8px;gap:6px">
                  <div class="gd-seg">
                    <button
                      type="button"
                      class={`gd-seg-btn ${pickTarget === 'input' ? 'active' : ''}`}
                      onClick={() => setPickTarget('input')}
                    >
                      {isEn ? `Inputs (${procInputs.length}/18)` : `原料 (${procInputs.length}/18)`}
                    </button>
                    <button
                      type="button"
                      class={`gd-seg-btn ${pickTarget === 'output' ? 'active' : ''}`}
                      onClick={() => setPickTarget('output')}
                    >
                      {isEn ? `Outputs (${procOutputs.length}/6)` : `产物 (${procOutputs.length}/6)`}
                    </button>
                  </div>
                  <div class="row" style="gap:4px">
                    <button type="button" class="btn btn-xs" onClick={() => scaleProc(2)}>×2</button>
                    <button type="button" class="btn btn-xs" onClick={() => scaleProc(-2)}>÷2</button>
                    <button type="button" class="btn btn-xs" onClick={() => { setProcInputs([]); setProcOutputs([]); }}>
                      {isEn ? 'Clear' : '清空'}
                    </button>
                  </div>
                </div>

                {/* PROCESSING INPUTS WELL */}
                <div
                  style={`border:1px solid ${pickTarget === 'input' ? 'var(--cyan)' : 'var(--border)'};border-radius:3px;padding:7px;background:var(--panel);cursor:pointer`}
                  onClick={() => setPickTarget('input')}
                >
                  <div class="row" style="justify-content:space-between;margin-bottom:5px">
                    <span class="badge b-info" style="font-size:0.85rem">
                      {isEn ? 'INPUTS · Items & Fluids' : '输入原料（物品 / 流体 mB）'}
                    </span>
                    {pickTarget === 'input' && (
                      <span class="mono-sm c-cyan" style="font-size:0.85rem;font-weight:700">
                        ● {isEn ? 'ACTIVE TARGET' : '当前填入目标'}
                      </span>
                    )}
                  </div>
                  <div class="ae-proc-list">
                    {procInputs.length === 0 ? (
                      <div class="muted" style="padding:9px;text-align:center;font-size:0.85rem">
                        {isEn ? 'Pick items or fluids from catalog below' : '从下方目录点击添加原料（支持物品与流体）'}
                      </div>
                    ) : (
                      procInputs.map((s, idx) => (
                        <div key={`in-${s.key}-${idx}`} class="ae-proc-row">
                          <MiniSlotBox
                            iconKey={s.iconKey}
                            label={s.displayName}
                            stackType={s.stackType}
                            boxSize={26}
                            iconSize={20}
                          />
                          <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:0.88rem">
                            {s.displayName}
                          </span>
                          <input
                            type="number"
                            min={1}
                            max={1000000}
                            style="width:78px;padding:3px 6px;font-size:0.88rem"
                            value={s.count}
                            onClick={(e) => e.stopPropagation()}
                            onInput={(e) => {
                              const v = Math.max(1, Number((e.target as HTMLInputElement).value) || 1);
                              setProcInputs((prev) => prev.map((it, i) => (i === idx ? { ...it, count: v } : it)));
                            }}
                          />
                          <span class="muted mono-sm" style="width:24px;font-size:0.85rem">{s.unit || (isEn ? 'ea' : '个')}</span>
                          <button
                            type="button"
                            class="btn btn-xs danger"
                            onClick={(e) => {
                              e.stopPropagation();
                              setProcInputs((p) => p.filter((_, i) => i !== idx));
                            }}
                          >
                            ✕
                          </button>
                        </div>
                      ))
                    )}
                  </div>
                </div>

                {/* Industrial Inputs -> Outputs Pipeline Arrow */}
                <div style="display:flex;align-items:center;gap:8px;margin:7px 0" aria-hidden="true">
                  <div style="flex:1;height:1px;background:var(--border)" />
                  <div
                    class="row"
                    style="gap:5px;padding:2px 9px;background:var(--slot-bg);border:1px solid var(--border-strong);border-radius:3px;color:var(--cyan);font-family:var(--mono);font-size:0.85rem;font-weight:700"
                  >
                    <svg width="12" height="12" viewBox="0 0 12 12" fill="none">
                      <path d="M5 1H7V7H10L6 11L2 7H5V1Z" fill="currentColor" />
                    </svg>
                    <span>{isEn ? 'PROCESS OUTPUT' : '加工输出'}</span>
                  </div>
                  <div style="flex:1;height:1px;background:var(--border)" />
                </div>

                {/* PROCESSING OUTPUTS WELL */}
                <div
                  style={`border:1px solid ${pickTarget === 'output' ? 'var(--accent)' : 'var(--border)'};border-radius:3px;padding:7px;background:var(--panel);cursor:pointer`}
                  onClick={() => setPickTarget('output')}
                >
                  <div class="row" style="justify-content:space-between;margin-bottom:5px">
                    <span class="badge b-warn" style="font-size:0.85rem">
                      {isEn ? 'OUTPUTS · Items & Fluids' : '输出产物（物品 / 流体 mB）'}
                    </span>
                    {pickTarget === 'output' && (
                      <span class="mono-sm c-accent" style="font-size:0.85rem;font-weight:700">
                        ● {isEn ? 'ACTIVE TARGET' : '当前填入目标'}
                      </span>
                    )}
                  </div>
                  <div class="ae-proc-list">
                    {procOutputs.length === 0 ? (
                      <div class="muted" style="padding:9px;text-align:center;font-size:0.85rem">
                        {isEn ? 'Click Outputs and pick catalog items below' : '点击此处或上方「产物」后从下方目录添加产物'}
                      </div>
                    ) : (
                      procOutputs.map((s, idx) => (
                        <div key={`out-${s.key}-${idx}`} class="ae-proc-row">
                          <MiniSlotBox
                            iconKey={s.iconKey}
                            label={s.displayName}
                            stackType={s.stackType}
                            boxSize={26}
                            iconSize={20}
                          />
                          <span style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;font-size:0.88rem">
                            {s.displayName}
                          </span>
                          <input
                            type="number"
                            min={1}
                            max={1000000}
                            style="width:78px;padding:3px 6px;font-size:0.88rem"
                            value={s.count}
                            onClick={(e) => e.stopPropagation()}
                            onInput={(e) => {
                              const v = Math.max(1, Number((e.target as HTMLInputElement).value) || 1);
                              setProcOutputs((prev) => prev.map((it, i) => (i === idx ? { ...it, count: v } : it)));
                            }}
                          />
                          <span class="muted mono-sm" style="width:24px;font-size:0.85rem">{s.unit || (isEn ? 'ea' : '个')}</span>
                          <button
                            type="button"
                            class="btn btn-xs danger"
                            onClick={(e) => {
                              e.stopPropagation();
                              setProcOutputs((p) => p.filter((_, i) => i !== idx));
                            }}
                          >
                            ✕
                          </button>
                        </div>
                      ))
                    )}
                  </div>
                </div>
              </div>
            )}
          </div>

          {/* Substitute toggles + Save/Overwrite Actions */}
          <div style="display:flex;flex-direction:column;gap:8px;margin-bottom:12px">
            <div
              class="row"
              style="gap:12px;font-size:0.88rem;background:var(--slot-bg);border:1px solid var(--border);border-radius:3px;padding:6px 9px"
            >
              <label class="row" style="gap:5px;cursor:pointer">
                <input type="checkbox" checked={substitute} onChange={(e) => setSubstitute((e.target as HTMLInputElement).checked)} />
                <span>{isEn ? 'Allow Substitutions' : '允许矿词替换'}</span>
              </label>
              <label class="row" style="gap:5px;cursor:pointer">
                <input type="checkbox" checked={beSubstitute} onChange={(e) => setBeSubstitute((e.target as HTMLInputElement).checked)} />
                <span>{isEn ? 'Be Substituted' : '可作为替换原料'}</span>
              </label>
            </div>

            {canEdit && (
              <div class="row" style="gap:6px">
                {editingTarget ? (
                  <button class="btn accent" style="flex:1" disabled={saving} onClick={handleOverwriteInPlace}>
                    {saving ? '…' : (isEn ? 'Overwrite In-Place (0 Blank Patterns)' : '原槽位保存回写（不消耗空白样板）')}
                  </button>
                ) : (
                  <>
                    <button class="btn accent" style="flex:1" disabled={saving || !selectedInterfaceId} onClick={() => handleEncodeInsert('interface')}>
                      {saving ? '…' : (isEn ? 'Encode & Insert into Interface' : '编码并写入选中 ME 接口')}
                    </button>
                    <button class="btn primary" disabled={saving} onClick={() => handleEncodeInsert('storage')}>
                      {isEn ? 'To ME' : '存入 ME'}
                    </button>
                  </>
                )}
              </div>
            )}
          </div>

          {/* Inline Catalog Picker */}
          <div style="border-top:1px solid var(--border);padding-top:10px">
            <div class="row" style="justify-content:space-between;margin-bottom:6px;gap:6px">
              <span class="muted" style="font-size:0.88rem;font-weight:600">
                {isEn ? 'Catalog Picker (Click to add)' : '物品/流体目录选择器（点击填入）'}
              </span>
              {mode === 'processing' && (
                <div class="gd-seg">
                  <button type="button" class={`gd-seg-btn ${catType === 'all' ? 'active' : ''}`} onClick={() => setCatType('all')}>
                    {isEn ? 'All' : '全'}
                  </button>
                  <button type="button" class={`gd-seg-btn ${catType === 'item' ? 'active' : ''}`} onClick={() => setCatType('item')}>
                    {isEn ? 'Item' : '物'}
                  </button>
                  <button type="button" class={`gd-seg-btn ${catType === 'fluid' ? 'active' : ''}`} onClick={() => setCatType('fluid')}>
                    {isEn ? 'Fluid' : '流'}
                  </button>
                </div>
              )}
            </div>
            <div style="position:relative;margin-bottom:8px">
              <input
                type="text"
                style="width:100%;padding-right:26px"
                placeholder={isEn ? 'Search global item/fluid catalog…' : '搜索全服物品 / 流体（零库存也可编码）…'}
                value={catQuery}
                onInput={(e) => setCatQuery((e.target as HTMLInputElement).value)}
                onCompositionEnd={(e) => setCatQuery((e.target as HTMLInputElement).value)}
              />
              {catQuery && (
                <button
                  type="button"
                  title={isEn ? 'Clear' : '清空'}
                  onClick={() => setCatQuery('')}
                  style="position:absolute;right:5px;top:50%;transform:translateY(-50%);border:none;background:transparent;color:var(--muted);cursor:pointer;font-size:0.88rem;padding:2px 4px"
                >
                  ✕
                </button>
              )}
            </div>
            {searchingCat ? (
              <div class="muted" style={`${RECESSED_WELL};font-size:0.88rem;text-align:center;padding:12px`}>
                {isEn ? 'Searching…' : '检索中…'}
              </div>
            ) : (
              <div
                class="ae-slot-grid"
                style="grid-template-columns:repeat(auto-fill,minmax(54px,54px));max-height:195px;overflow-y:auto"
              >
                {catalog.map((c) => {
                  const isFluid = c.stackType === 'fluid';
                  return (
                    <div
                      key={c.key}
                      class="ae-slot"
                      style={`width:54px;height:54px;${isFluid ? 'background:linear-gradient(180deg, rgba(56,189,248,0.14), var(--slot-bg))' : ''}`}
                      title={`${c.displayName}\n${c.key}`}
                      onClick={() => pickCatalogEntry(c)}
                    >
                      <TinyIcon iconKey={c.iconKey} label={c.displayName} size={30} isFluid={isFluid} isEssentia={c.stackType === 'essentia'} />
                      {isFluid && <span class="ae-badge-craft" style="font-size:9.5px">液</span>}
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </div>

        {/* RIGHT PANE: ME Interface Slot Grid + Swap Mode + 54-Slot Physical Pattern Buffer */}
        <div style="display:flex;flex-direction:column;gap:12px;min-width:0">
          {/* ME Interfaces Panel */}
          <div class="card" style="margin-bottom:0;min-width:0">
            <div class="row" style="justify-content:space-between;margin-bottom:8px;gap:6px">
              <div class="row" style="gap:6px">
                <h3 style="margin:0;font-size:1.04rem">{isEn ? 'ME Interfaces' : 'ME 接口槽位'}</h3>
                <span class="badge b-info">{interfaces.length}</span>
              </div>
              {canEdit && (
                <button
                  type="button"
                  class={`btn btn-xs ${swapMode ? 'accent' : ''}`}
                  onClick={() => {
                    setSwapMode((v) => !v);
                    setSwapSource(null);
                  }}
                >
                  ⇄ {swapMode ? (isEn ? 'Swapping ON' : '对调模式中') : (isEn ? 'Swap Mode' : '槽位对调')}
                </button>
              )}
            </div>

            {swapMode && (
              <div
                style="font-size:0.85rem;margin-bottom:8px;padding:6px 9px;background:var(--accent-dim);border:1px solid var(--accent);border-left:3px solid var(--accent);border-radius:3px;color:var(--text)"
              >
                {swapSource
                  ? (isEn ? `Source: ${swapSource.interfaceName} #${swapSource.slot} → Click any target slot.` : `已选源槽位：${swapSource.interfaceName} #${swapSource.slot} → 点击目标槽位完成对调/移动`)
                  : (isEn ? 'Swap Mode active: click source pattern slot, then click destination slot.' : '已开启对调模式：先点源样板槽位，再点任意目标槽位即可跨接口移动/对调。')}
              </div>
            )}

            <div style="position:relative;margin-bottom:8px">
              <input
                type="text"
                style="width:100%;padding-right:26px"
                placeholder={isEn ? 'Filter ME interfaces…' : '筛选 ME 接口名 / 坐标…'}
                value={ifaceQuery}
                onInput={(e) => setIfaceQuery((e.target as HTMLInputElement).value)}
              />
              {ifaceQuery && (
                <button
                  type="button"
                  title={isEn ? 'Clear' : '清空'}
                  onClick={() => setIfaceQuery('')}
                  style="position:absolute;right:5px;top:50%;transform:translateY(-50%);border:none;background:transparent;color:var(--muted);cursor:pointer;font-size:0.88rem;padding:2px 4px"
                >
                  ✕
                </button>
              )}
            </div>

            <div
              style="max-height:340px;overflow-y:auto;display:flex;flex-direction:column;gap:8px;padding:6px;background:var(--panel-alt);border:1px solid var(--border);border-radius:3px"
            >
              {filteredInterfaces.length === 0 ? (
                <div class="muted" style={`${RECESSED_WELL};text-align:center;padding:20px;font-size:0.88rem`}>
                  {isEn ? 'No ME Interfaces found.' : '未发现 ME 接口'}
                </div>
              ) : (
                filteredInterfaces.map((g) => {
                  const totalSlots = Math.max(9, (g.rows || 1) * (g.rowSize || 9), (g.patterns || []).reduce((m, p) => Math.max(m, p.slot + 1), 0));
                  const patBySlot = new Map<number, PatternInfo>();
                  for (const p of g.patterns || []) patBySlot.set(p.slot, p);
                  const isSelGroup = selectedInterfaceId === g.interfaceId;
                  return (
                    <div
                      key={g.interfaceId}
                      class="ae-iface-group"
                      style={`padding:9px 10px;${isSelGroup ? 'border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel)' : 'background:var(--panel)'}`}
                    >
                      <div class="row" style="justify-content:space-between;margin-bottom:6px;gap:6px">
                        <div style="cursor:pointer;min-width:0;flex:1" onClick={() => setSelectedInterfaceId(g.interfaceId)}>
                          <div class="row" style="gap:6px">
                            <strong style="font-size:0.92rem">{g.name}</strong>
                            {isSelGroup && (
                              <span class="badge b-warn" style="font-size:0.85rem">
                                {isEn ? 'TARGET' : '目标接口'}
                              </span>
                            )}
                          </div>
                          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:2px">
                            {isEn ? `Dim ${g.dim}` : `维度 ${g.dim}`} ({g.x}, {g.y}, {g.z}) · {isEn ? 'Free' : '空槽'} {g.freeSlots}
                          </div>
                        </div>
                        {onFocusInRts && (
                          <button
                            type="button"
                            class="btn btn-xs"
                            title={isEn ? 'Locate in 3D RTS' : '在 3D 沙盘定位'}
                            onClick={() => onFocusInRts({ dim: g.dim, x: g.x, y: g.y, z: g.z, label: g.name })}
                          >
                            🎯
                          </button>
                        )}
                      </div>

                      <div
                        style="display:grid;grid-template-columns:repeat(auto-fill,minmax(46px,46px));gap:4px;padding:5px;background:var(--panel-alt);border:1px solid var(--border);border-radius:3px"
                      >
                        {Array.from({ length: Math.min(36, totalSlots) }, (_, slotIdx) => {
                          const pat = patBySlot.get(slotIdx);
                          const primary = pat?.outputs?.[0];
                          const isSwapSrc = swapSource?.interfaceId === g.interfaceId && swapSource?.slot === slotIdx;
                          const isEditing = editingTarget?.interfaceId === g.interfaceId && editingTarget?.slot === slotIdx;
                          return (
                            <div
                              key={slotIdx}
                              class={`ae-slot ${isSwapSrc || isEditing ? 'selected' : ''}`}
                              style="width:46px;height:46px"
                              title={
                                pat && primary
                                  ? `#${slotIdx}: ${primary.displayName} (${isEn ? 'Click to edit / Right-click to stash' : '点击编辑 · 右键暂存缓存区'})`
                                  : `#${slotIdx} (${isEn ? 'Empty' : '空槽'})`
                              }
                              onClick={() => handleSlotClick(g, slotIdx, pat)}
                              onContextMenu={(e) => {
                                e.preventDefault();
                                if (pat && canEdit) handleStash(g, slotIdx);
                              }}
                            >
                              {pat && primary ? (
                                <>
                                  <TinyIcon
                                    iconKey={primary.iconKey}
                                    label={primary.displayName}
                                    size={26}
                                    isFluid={primary.stackType === 'fluid'}
                                    isEssentia={primary.stackType === 'essentia'}
                                  />
                                  <span
                                    class="ae-badge-craft"
                                    style={`font-size:0.85rem;left:2px;top:0;color:${pat.craftable ? 'var(--accent)' : 'var(--cyan)'}`}
                                  >
                                    {pat.craftable ? '合' : '处'}
                                  </span>
                                  <span class="ae-slot-count" style="font-size:9.5px;right:2px;bottom:1px">
                                    {formatCompactCount(primary.count, primary.unit)}
                                  </span>
                                </>
                              ) : (
                                <span class="muted mono-sm" style="font-size:0.85rem;opacity:0.5">{slotIdx}</span>
                              )}
                            </div>
                          );
                        })}
                      </div>

                      {editingTarget?.interfaceId === g.interfaceId && canEdit && (
                        <div class="row" style="justify-content:flex-end;margin-top:6px">
                          <button
                            type="button"
                            class="btn btn-xs"
                            onClick={() => handleStash(g, editingTarget.slot)}
                          >
                            📦 {isEn ? `Stash #${editingTarget.slot} to Buffer` : `将槽位 #${editingTarget.slot} 移入 54 格缓存`}
                          </button>
                        </div>
                      )}
                    </div>
                  );
                })
              )}
            </div>
          </div>

          {/* 54-Slot Cross-Interface Physical Pattern Buffer */}
          <div class="card" style="margin-bottom:0;min-width:0">
            <div class="row" style="justify-content:space-between;margin-bottom:6px">
              <div class="row" style="gap:6px">
                <h3 style="margin:0;font-size:1.04rem">{isEn ? '54-Slot Physical Pattern Buffer' : '54 格跨接口物理样板缓存区'}</h3>
                <span class={`gd-pill ${bufferEntries.length >= bufferCap ? 'pill-err' : 'pill-ok'}`}>
                  {bufferEntries.length} / {bufferCap}
                </span>
              </div>
            </div>
            <div class="muted" style="font-size:0.85rem;margin-bottom:8px">
              {isEn
                ? `Right-click any interface pattern to Stash physically (no duplication). Click Pop to insert into: ${selectedIfaceObj?.name || 'select interface above'}.`
                : `右键任意接口样板可物理移入此缓存（绝不复制）；点击「写回」将插入当前选中接口：${selectedIfaceObj?.name || '请先在上方选中接口'}。`}
            </div>

            {bufferEntries.length === 0 ? (
              <div class="muted" style={`${RECESSED_WELL};text-align:center;padding:18px;font-size:0.88rem`}>
                {isEn ? 'Buffer is empty (0 / 54).' : '物理缓存区为空（0 / 54）'}
              </div>
            ) : (
              <div
                style="max-height:220px;overflow-y:auto;display:flex;flex-direction:column;gap:5px;padding:6px;background:var(--panel-alt);border:1px solid var(--border);border-radius:3px"
              >
                {bufferEntries.map((buf) => (
                  <div key={buf.bufferId} class="gd-list-row" style="padding:6px 8px">
                    <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                      <MiniSlotBox
                        iconKey={buf.primaryOutputIconKey}
                        label={buf.primaryOutputName}
                        stackType={buf.outputs?.[0]?.stackType}
                        boxSize={28}
                        iconSize={22}
                      />
                      <div style="min-width:0;flex:1">
                        <div style="font-weight:600;font-size:0.88rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {buf.primaryOutputName || buf.primaryOutputKey}
                        </div>
                        <div class="muted mono-sm" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {isEn ? 'From' : '源自'}: {buf.sourceInterfaceName || '?'} #{buf.sourceSlot}
                        </div>
                      </div>
                    </div>
                    {canEdit && (
                      <button
                        type="button"
                        class="btn btn-xs accent"
                        disabled={!selectedInterfaceId}
                        onClick={() => handlePop(buf)}
                      >
                        {isEn ? 'Pop' : '写回接口'}
                      </button>
                    )}
                  </div>
                ))}
              </div>
            )}
          </div>
        </div>
      </div>

      {/* Optional AE2PatternGen Virtual Pattern Bulk Generator (auto-hidden when mod absent) */}
      {hasPatternGen && (
        <div style="margin-top:12px">
          <PatternGenSubTab lang={lang} browsingMode={browsingMode} isGuest={isGuest} />
        </div>
      )}
    </div>
  );
}
