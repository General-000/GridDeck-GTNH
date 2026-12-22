import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';

type QuestStatus = 'COMPLETED' | 'UNCLAIMED' | 'UNLOCKED' | 'LOCKED';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface QuestLineSummary {
  lineId: string;
  title: string;
  description: string;
  iconKey: string;
  order: number;
  totalCount: number;
  completedCount: number;
  unclaimedCount: number;
  unlockedCount: number;
}

interface QuestGraphNode {
  questId: string;
  title: string;
  iconKey: string;
  x: number;
  y: number;
  sizeX: number;
  sizeY: number;
  isMain: boolean;
  isExternal: boolean;
  sourceLineId?: string;
  sourceLineTitle?: string;
  status: QuestStatus;
  prereqIds: string[];
  progressPct?: number;
}

interface QuestGraphEdge {
  from: string;
  to: string;
  isExternal?: boolean;
}

interface QuestRequirementItem {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: 'item' | 'fluid' | string;
  unit: string;
  required: number;
  submitted: number;
  aeStock: number;
  oreDict?: string;
  consume?: boolean;
}

interface QuestTaskDetail {
  taskIndex: number;
  type: string;
  title: string;
  completed: boolean;
  canSubmitFromAe: boolean;
  submitNote?: string;
  requirements: QuestRequirementItem[];
}

interface QuestRewardItem {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: 'item' | 'fluid' | string;
  unit: string;
  count: number;
}

interface QuestRewardDetail {
  rewardIndex: number;
  type: string; // item | choice | xp | command | loot | other
  title: string;
  isChoice: boolean;
  canClaimToAe: boolean;
  reason?: string;
  items: QuestRewardItem[];
  choices: QuestRewardItem[];
}

interface QuestDetailData {
  questId: string;
  title: string;
  description: string;
  iconKey: string;
  isMain: boolean;
  status: QuestStatus;
  repeatable: boolean;
  prereqs: Array<{ questId: string; title: string; status: QuestStatus; lineId?: string }>;
  tasks: QuestTaskDetail[];
  rewards: QuestRewardDetail[];
  canClaimToAe: boolean;
  claimBlockReason: string;
  canSubmitAny: boolean;
}

const MC_COLORS: Record<string, string> = {
  '0': '#64748b',
  '1': '#3b82f6',
  '2': '#22c55e',
  '3': '#06b6d4',
  '4': '#ef4444',
  '5': '#a855f7',
  '6': '#f59e0b',
  '7': '#cbd5e1',
  '8': '#94a3b8',
  '9': '#60a5fa',
  a: '#4ade80',
  b: '#22d3ee',
  c: '#f87171',
  d: '#e879f9',
  e: '#fde047',
  f: '#f8fafc'
};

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
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return def;
}

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function stripMcCodes(text: string): string {
  return (text || '').replace(/§[0-9a-fk-or]/gi, '').replace(/%n/g, '\n');
}

function renderMcText(raw: string) {
  const text = (raw || '').replace(/%n/g, '\n');
  const lines = text.split('\n');
  return lines.map((line, li) => {
    const parts: Array<{ text: string; color?: string; bold?: boolean; italic?: boolean }> = [];
    let curColor: string | undefined;
    let bold = false;
    let italic = false;
    let buf = '';
    for (let i = 0; i < line.length; i++) {
      if (line[i] === '§' && i + 1 < line.length) {
        if (buf) {
          parts.push({ text: buf, color: curColor, bold, italic });
          buf = '';
        }
        const code = line[i + 1].toLowerCase();
        if (MC_COLORS[code]) {
          curColor = MC_COLORS[code];
        } else if (code === 'l') {
          bold = true;
        } else if (code === 'o') {
          italic = true;
        } else if (code === 'r') {
          curColor = undefined;
          bold = false;
          italic = false;
        }
        i++;
      } else {
        buf += line[i];
      }
    }
    if (buf) parts.push({ text: buf, color: curColor, bold, italic });
    return (
      <div key={li} style="min-height:1.25em">
        {parts.length === 0
          ? '\u00A0'
          : parts.map((p, pi) => (
              <span
                key={pi}
                style={`${p.color ? `color:${p.color};` : ''}${p.bold ? 'font-weight:700;' : ''}${p.italic ? 'font-style:italic;' : ''}`}
              >
                {p.text}
              </span>
            ))}
      </div>
    );
  });
}

function normalizeStatus(raw: unknown): QuestStatus {
  const s = asStr(raw, 'LOCKED').toUpperCase().trim();
  if (s === 'COMPLETED' || s === 'COMPLETE' || s === 'CLAIMED' || s === 'DONE') return 'COMPLETED';
  if (s === 'UNCLAIMED' || s === 'CLAIMABLE' || s === 'PENDING_CLAIM' || s === 'READY_TO_CLAIM') return 'UNCLAIMED';
  if (s === 'UNLOCKED' || s === 'AVAILABLE' || s === 'ACTIVE' || s === 'IN_PROGRESS') return 'UNLOCKED';
  return 'LOCKED';
}

function statusMeta(status: QuestStatus, isEn: boolean): { label: string; stroke: string; fill: string; badgeClass: string; textColor: string } {
  switch (status) {
    case 'COMPLETED':
      return {
        label: isEn ? 'Completed' : '已完成',
        stroke: '#22d39b',
        fill: 'rgba(34, 211, 155, 0.22)',
        badgeClass: 'b-ok',
        textColor: '#4ade80'
      };
    case 'UNCLAIMED':
      return {
        label: isEn ? 'Unclaimed Reward' : '待领取奖励',
        stroke: '#f5b942',
        fill: 'rgba(245, 185, 66, 0.26)',
        badgeClass: 'b-warn',
        textColor: '#fbbf24'
      };
    case 'UNLOCKED':
      return {
        label: isEn ? 'Unlocked' : '已解锁',
        stroke: '#18e0e8',
        fill: 'rgba(24, 224, 232, 0.16)',
        badgeClass: 'b-info',
        textColor: '#18e0e8'
      };
    default:
      return {
        label: isEn ? 'Locked' : '未解锁',
        stroke: '#475569',
        fill: 'rgba(30, 41, 59, 0.72)',
        badgeClass: '',
        textColor: '#94a3b8'
      };
  }
}

function parseLines(payload: unknown): QuestLineSummary[] {
  const p = asRec(payload);
  const arr = asArr(p.lines ?? p.questLines ?? p.chapters ?? p.items);
  return arr
    .map((item, idx) => {
      const r = asRec(item);
      return {
        lineId: asStr(r.lineId ?? r.id ?? r.questLineId, `line-${idx}`),
        title: stripMcCodes(asStr(r.title ?? r.name ?? r.displayName, `Line #${idx + 1}`)),
        description: asStr(r.description ?? r.desc, ''),
        iconKey: asStr(r.iconKey ?? r.icon, ''),
        order: asNum(r.order ?? r.index ?? r.sortOrder, idx),
        totalCount: Math.max(0, asNum(r.totalCount ?? r.total ?? r.questCount, 0)),
        completedCount: Math.max(0, asNum(r.completedCount ?? r.completed ?? r.doneCount, 0)),
        unclaimedCount: Math.max(0, asNum(r.unclaimedCount ?? r.unclaimed, 0)),
        unlockedCount: Math.max(0, asNum(r.unlockedCount ?? r.unlocked, 0))
      };
    })
    .sort((a, b) => a.order - b.order);
}

function parseGraph(payload: unknown): { nodes: QuestGraphNode[]; edges: QuestGraphEdge[] } {
  const p = asRec(payload);
  const rawNodes = asArr(p.nodes ?? p.quests ?? p.entries);
  const rawGhosts = asArr(p.ghostNodes ?? p.externalNodes ?? p.externalPrereqs);

  const nodeMap = new Map<string, QuestGraphNode>();
  const pendingExternals: Array<{ parentId: string; ext: Record<string, unknown> }> = [];

  const ingestNode = (item: unknown, forceExternal: boolean) => {
    const r = asRec(item);
    const questId = asStr(r.questId ?? r.id, '');
    if (!questId) return;
    const prereqIds = asArr(r.prereqIds ?? r.prerequisites ?? r.prereqs).map((x) => {
      if (typeof x === 'object' && x !== null) return asStr(asRec(x).questId ?? asRec(x).id);
      return asStr(x);
    }).filter(Boolean);

    const extArr = asArr(r.externalPrereqs);
    for (const ex of extArr) {
      const er = asRec(ex);
      const eid = asStr(er.questId ?? er.id);
      if (eid) {
        if (!prereqIds.includes(eid)) prereqIds.push(eid);
        pendingExternals.push({ parentId: questId, ext: er });
      }
    }

    const node: QuestGraphNode = {
      questId,
      title: stripMcCodes(asStr(r.title ?? r.name, `#${questId}`)),
      iconKey: asStr(r.iconKey ?? r.icon, ''),
      x: asNum(r.x ?? r.posX, 0),
      y: asNum(r.y ?? r.posY, 0),
      sizeX: Math.max(16, asNum(r.sizeX ?? r.size ?? r.width, 24)),
      sizeY: Math.max(16, asNum(r.sizeY ?? r.size ?? r.height, 24)),
      isMain: asBool(r.isMain ?? r.main ?? r.isMainQuest, false),
      isExternal: forceExternal || asBool(r.isExternal ?? r.external ?? r.ghost ?? r.isGhost, false),
      sourceLineId: asStr(r.sourceLineId ?? r.originLineId ?? r.lineId, '') || undefined,
      sourceLineTitle: stripMcCodes(asStr(r.sourceLineName ?? r.sourceLineTitle ?? r.originLineTitle ?? r.lineName, '')) || undefined,
      status: normalizeStatus(r.status ?? r.state),
      prereqIds,
      progressPct: r.progressPct !== undefined ? asNum(r.progressPct, 0) : undefined
    };
    if (!nodeMap.has(questId) || !node.isExternal) {
      nodeMap.set(questId, node);
    }
  };

  rawNodes.forEach((n) => ingestNode(n, false));
  rawGhosts.forEach((n) => ingestNode(n, true));

  // Synthesize dashed ghost node positions for node.externalPrereqs entries lacking canvas coordinates
  const ghostCountPerParent = new Map<string, number>();
  for (const pe of pendingExternals) {
    const eid = asStr(pe.ext.questId ?? pe.ext.id);
    if (!eid || nodeMap.has(eid)) continue;
    const parent = nodeMap.get(pe.parentId);
    const idx = ghostCountPerParent.get(pe.parentId) || 0;
    ghostCountPerParent.set(pe.parentId, idx + 1);
    const px = parent ? parent.x - Math.max(42, parent.sizeX + 20) : -60;
    const py = parent ? parent.y + (idx === 0 ? 0 : idx % 2 === 1 ? -34 * Math.ceil(idx / 2) : 34 * (idx / 2)) : idx * 34;
    nodeMap.set(eid, {
      questId: eid,
      title: stripMcCodes(asStr(pe.ext.name ?? pe.ext.title, `#${eid}`)),
      iconKey: asStr(pe.ext.iconKey ?? pe.ext.icon, ''),
      x: px,
      y: py,
      sizeX: 22,
      sizeY: 22,
      isMain: false,
      isExternal: true,
      sourceLineId: asStr(pe.ext.sourceLineId, '') || undefined,
      sourceLineTitle: stripMcCodes(asStr(pe.ext.sourceLineName ?? pe.ext.sourceLineTitle, '')) || undefined,
      status: normalizeStatus(pe.ext.state ?? pe.ext.status),
      prereqIds: []
    });
  }

  const nodes = Array.from(nodeMap.values());
  const rawEdges = asArr(p.edges ?? p.links);
  const edgeSet = new Set<string>();
  const edges: QuestGraphEdge[] = [];

  for (const e of rawEdges) {
    const r = asRec(e);
    const from = asStr(r.from ?? r.prereqId ?? r.source);
    const to = asStr(r.to ?? r.questId ?? r.target);
    if (!from || !to) continue;
    const k = `${from}->${to}`;
    if (!edgeSet.has(k)) {
      edgeSet.add(k);
      edges.push({
        from,
        to,
        isExternal: asBool(r.isExternal ?? r.external, Boolean(nodeMap.get(from)?.isExternal))
      });
    }
  }

  // Synthesize missing edges from node.prereqIds
  for (const n of nodes) {
    for (const pid of n.prereqIds) {
      if (!nodeMap.has(pid)) continue;
      const k = `${pid}->${n.questId}`;
      if (!edgeSet.has(k)) {
        edgeSet.add(k);
        edges.push({
          from: pid,
          to: n.questId,
          isExternal: Boolean(nodeMap.get(pid)?.isExternal)
        });
      }
    }
  }

  return { nodes, edges };
}

function parseDetail(payload: unknown): QuestDetailData {
  const p = asRec(payload);
  const q = p.quest && typeof p.quest === 'object' ? asRec(p.quest) : p;

  const rawPrereqs = asArr(q.prereqDetails ?? p.prereqDetails);
  const prereqSource = rawPrereqs.length > 0 ? rawPrereqs : asArr(q.prereqs ?? q.prerequisites ?? p.prereqs);
  const prereqs = prereqSource.map((item) => {
    if (typeof item !== 'object' || item === null) {
      const id = asStr(item);
      return { questId: id, title: `#${id}`, status: 'LOCKED' as QuestStatus };
    }
    const r = asRec(item);
    return {
      questId: asStr(r.questId ?? r.id),
      title: stripMcCodes(asStr(r.title ?? r.name, `#${asStr(r.questId ?? r.id)}`)),
      status: normalizeStatus(r.status ?? r.state),
      lineId: asStr(r.sourceLineId ?? r.lineId, '') || undefined
    };
  }).filter((x) => x.questId);

  const tasks: QuestTaskDetail[] = asArr(q.tasks ?? p.tasks).map((item, idx) => {
    const r = asRec(item);
    const type = asStr(r.type ?? r.taskType ?? r.idName, 'retrieval').toLowerCase();
    const taskConsume = typeof r.consume === 'boolean' ? r.consume : undefined;
    const reqs = asArr(r.requirements ?? r.items ?? r.requiredItems ?? r.fluids ?? r.stacks).map((req) => {
      const rr = asRec(req);
      const rawType = asStr(rr.stackType ?? rr.type ?? (type.includes('fluid') ? 'fluid' : 'item'), 'item').toLowerCase();
      const stackType = rawType === 'fluid' || asStr(rr.unit).toLowerCase() === 'mb' ? 'fluid' : 'item';
      return {
        key: asStr(rr.key ?? rr.itemKey ?? rr.fluidKey ?? rr.id, ''),
        displayName: stripMcCodes(asStr(rr.displayName ?? rr.name ?? rr.fluidName ?? rr.key, '?')),
        enName: asStr(rr.enName, '') || undefined,
        iconKey: asStr(rr.iconKey ?? rr.icon, ''),
        stackType,
        unit: asStr(rr.unit, stackType === 'fluid' ? 'mB' : ''),
        required: Math.max(0, asNum(rr.required ?? rr.requiredCount ?? rr.count ?? rr.amount, 0)),
        submitted: Math.max(0, asNum(rr.submitted ?? rr.progress ?? rr.current ?? rr.delivered, 0)),
        aeStock: Math.max(0, asNum(rr.aeStock ?? rr.inStock ?? rr.aeCount ?? rr.stored, 0)),
        oreDict: asStr(rr.oreDict, '') || undefined,
        consume: typeof rr.consume === 'boolean' ? rr.consume : taskConsume
      };
    });

    const isItemOrFluid = type.includes('retrieval') || type.includes('fluid') || type.includes('item') || reqs.length > 0;
    const completed = asBool(r.completed ?? r.complete ?? r.done, false);
    const canSubmitFromAe = asBool(
      r.submittable ?? r.canSubmitFromAe ?? r.submittableFromAe ?? r.canSubmit,
      !completed && isItemOrFluid && reqs.length > 0
    );

    return {
      taskIndex: asNum(r.taskIndex ?? r.index, idx),
      type,
      title: stripMcCodes(asStr(r.title ?? r.name ?? r.label, `${type} #${idx + 1}`)),
      completed,
      canSubmitFromAe,
      submitNote: asStr(r.submitNote ?? r.reason ?? r.note, '') || undefined,
      requirements: reqs
    };
  });

  const parseRewardItems = (arr: unknown): QuestRewardItem[] =>
    asArr(arr).map((it) => {
      const rr = asRec(it);
      const rawType = asStr(rr.stackType ?? rr.type, 'item').toLowerCase();
      const stackType = rawType === 'fluid' || asStr(rr.unit).toLowerCase() === 'mb' ? 'fluid' : 'item';
      return {
        key: asStr(rr.key ?? rr.itemKey ?? rr.id, ''),
        displayName: stripMcCodes(asStr(rr.displayName ?? rr.name ?? rr.key, '?')),
        enName: asStr(rr.enName, '') || undefined,
        iconKey: asStr(rr.iconKey ?? rr.icon, ''),
        stackType,
        unit: asStr(rr.unit, stackType === 'fluid' ? 'mB' : ''),
        count: Math.max(1, asNum(rr.required ?? rr.count ?? rr.amount ?? rr.qty, 1))
      };
    });

  const rewards: QuestRewardDetail[] = asArr(q.rewards ?? p.rewards).map((item, idx) => {
    const r = asRec(item);
    const type = asStr(r.type ?? r.rewardType ?? r.idName, 'item').toLowerCase();
    const explicitChoices = parseRewardItems(r.choices ?? r.options);
    const itemsList = parseRewardItems(r.items ?? r.stacks ?? r.rewards);
    const isChoice = asBool(r.isChoice, type.includes('choice') || explicitChoices.length > 0);
    // QuestRewardDto stores Choice Reward options in `items` when `type === "choice"`
    const choices = isChoice ? (explicitChoices.length > 0 ? explicitChoices : itemsList) : [];
    const items = isChoice ? [] : itemsList;
    const canClaimToAe = asBool(r.aeClaimable ?? r.canClaimToAe, type.includes('item') || isChoice);
    return {
      rewardIndex: asNum(r.rewardIndex ?? r.index, idx),
      type,
      title: stripMcCodes(asStr(r.title ?? r.name ?? r.label, isChoice ? 'Choice Reward' : `Reward #${idx + 1}`)),
      isChoice,
      canClaimToAe,
      reason: asStr(r.reason ?? r.blockReason ?? r.note, '') || undefined,
      items,
      choices
    };
  });

  const status = normalizeStatus(q.state ?? q.status ?? p.state ?? p.status);
  const canClaimToAe = asBool(
    q.canClaimToAe ?? p.canClaimToAe,
    status === 'UNCLAIMED' && rewards.length > 0 && rewards.every((rw) => rw.canClaimToAe)
  );
  const claimBlockReason = asStr(
    q.claimBlockReason ?? p.claimBlockReason ?? q.claimReason ?? p.claimReason,
    ''
  );

  return {
    questId: asStr(q.questId ?? q.id ?? p.questId),
    title: stripMcCodes(asStr(q.title ?? q.name ?? p.title, '')),
    description: asStr(q.description ?? q.desc ?? p.description, ''),
    iconKey: asStr(q.iconKey ?? q.icon ?? p.iconKey, ''),
    isMain: asBool(q.isMain ?? q.main ?? p.isMain, false),
    status,
    repeatable: asBool(q.repeatable ?? q.isRepeatable, false),
    prereqs,
    tasks,
    rewards,
    canClaimToAe,
    claimBlockReason,
    canSubmitAny: asBool(q.canSubmit ?? p.canSubmit, tasks.some((t) => t.canSubmitFromAe && !t.completed))
  };
}

function SmallIcon({ iconKey, label, size = 22 }: { iconKey: string; label: string; size?: number }) {
  const [failed, setFailed] = useState(false);
  if (!iconKey || failed) {
    return (
      <span
        class="ae-icon-fallback"
        style={`width:${size}px;height:${size}px;font-size:${Math.max(9, Math.round(size * 0.42))}px;background:#1e293b;flex-shrink:0`}
      >
        {(label || '?').slice(0, 2)}
      </span>
    );
  }
  return (
    <img
      src={`/api/assets/icons?key=${encodeURIComponent(iconKey)}`}
      alt=""
      loading="lazy"
      style={`width:${size}px;height:${size}px;image-rendering:pixelated;flex-shrink:0`}
      onError={() => setFailed(true)}
    />
  );
}

export default function QuestbookPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onSelectNetwork
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canMutate = !isGuest && !browsingMode;

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');

  // Left rail: QuestLines
  const [lines, setLines] = useState<QuestLineSummary[]>([]);
  const [lineQuery, setLineQuery] = useState('');
  const [activeLineId, setActiveLineId] = useState('');
  const [loadingLines, setLoadingLines] = useState(false);

  // Center roadmap graph
  const [nodes, setNodes] = useState<QuestGraphNode[]>([]);
  const [edges, setEdges] = useState<QuestGraphEdge[]>([]);
  const [loadingGraph, setLoadingGraph] = useState(false);
  const [hideCompleted, setHideCompleted] = useState(false);
  const [showTitles, setShowTitles] = useState(true);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [drawerQuery, setDrawerQuery] = useState('');
  const [drawerStatus, setDrawerStatus] = useState<string>('ALL');

  // Pan / zoom transform in SVG coordinates
  const [cam, setCam] = useState({ tx: 80, ty: 80, scale: 1.5 });
  const svgRef = useRef<SVGSVGElement | null>(null);
  const dragRef = useRef<{ active: boolean; moved: boolean; startX: number; startY: number; origTx: number; origTy: number }>({
    active: false,
    moved: false,
    startX: 0,
    startY: 0,
    origTx: 0,
    origTy: 0
  });

  // Hover & tooltip
  const [hoveredId, setHoveredId] = useState<string | null>(null);
  const [failedSvgIcons, setFailedSvgIcons] = useState<Record<string, boolean>>({});
  const [tooltipPos, setTooltipPos] = useState({ x: 0, y: 0 });

  // Right fixed detail sidebar
  const [selectedQuestId, setSelectedQuestId] = useState('');
  const [detail, setDetail] = useState<QuestDetailData | null>(null);
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [chainPrereqs, setChainPrereqs] = useState(false);
  const [choiceSelections, setChoiceSelections] = useState<Record<number, number>>({});
  const [submittingTask, setSubmittingTask] = useState<number | null>(null);
  const [claiming, setClaiming] = useState(false);

  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  // Load AE networks for stock check / submission / claiming
  async function loadNetworks() {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks)
        .map((n) => {
          const r = asRec(n);
          return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
        })
        .filter((n) => n.bridgeId);
      setNetworks(list);
      if (list.length > 0) {
        setBridgeId((cur) => {
          if (selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)) return selectedNetworkId;
          if (cur && list.some((n) => n.bridgeId === cur)) return cur;
          return list[0].bridgeId;
        });
      }
    } catch {
      // AE network optional for read-only questbook browsing
    }
  }

  async function loadLines(targetBridge = bridgeId) {
    setLoadingLines(true);
    try {
      const res = await socket.request('ext.quest.lines.list', { payload: targetBridge ? { bridgeId: targetBridge } : {} }, 10000);
      const list = parseLines(res.payload);
      setLines(list);
      setErr('');
      if (list.length > 0) {
        setActiveLineId((cur) => (cur && list.some((l) => l.lineId === cur) ? cur : list[0].lineId));
      } else {
        setActiveLineId('');
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingLines(false);
    }
  }

  async function loadGraph(lineId: string, targetBridge = bridgeId, autoFit = true) {
    if (!lineId) {
      setNodes([]);
      setEdges([]);
      return;
    }
    setLoadingGraph(true);
    try {
      const res = await socket.request(
        'ext.quest.line.graph',
        { payload: { lineId, bridgeId: targetBridge || undefined } },
        10000
      );
      const g = parseGraph(res.payload);
      setNodes(g.nodes);
      setEdges(g.edges);
      setErr('');
      if (autoFit) {
        window.requestAnimationFrame(() => fitViewForNodes(g.nodes));
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingGraph(false);
    }
  }

  async function loadDetail(questId: string, targetBridge = bridgeId) {
    if (!questId) {
      setDetail(null);
      return;
    }
    setLoadingDetail(true);
    try {
      const res = await socket.request(
        'ext.quest.detail',
        { payload: { questId, bridgeId: targetBridge || undefined } },
        10000
      );
      const parsed = parseDetail(res.payload);
      setDetail(parsed);
      // Pre-select option 0 for each choice reward if not already selected
      const defaults: Record<number, number> = {};
      for (const rw of parsed.rewards) {
        if (rw.isChoice && rw.choices.length > 0) {
          defaults[rw.rewardIndex] = 0;
        }
      }
      setChoiceSelections(defaults);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingDetail(false);
    }
  }

  useEffect(() => {
    loadNetworks();
    loadLines();
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  useEffect(() => {
    if (activeLineId) {
      loadGraph(activeLineId, bridgeId, true);
    }
  }, [activeLineId]);

  useEffect(() => {
    if (selectedQuestId) {
      loadDetail(selectedQuestId, bridgeId);
    }
  }, [selectedQuestId, bridgeId]);

  function fitViewForNodes(targetNodes: QuestGraphNode[]) {
    const svg = svgRef.current;
    const vw = svg?.clientWidth || 720;
    const vh = svg?.clientHeight || 560;
    if (!targetNodes || targetNodes.length === 0) {
      setCam({ tx: vw / 2, ty: vh / 2, scale: 1.4 });
      return;
    }
    let minX = Infinity;
    let minY = Infinity;
    let maxX = -Infinity;
    let maxY = -Infinity;
    for (const n of targetNodes) {
      minX = Math.min(minX, n.x - n.sizeX / 2);
      minY = Math.min(minY, n.y - n.sizeY / 2);
      maxX = Math.max(maxX, n.x + n.sizeX / 2);
      maxY = Math.max(maxY, n.y + n.sizeY / 2);
    }
    const contentW = Math.max(60, maxX - minX + 64);
    const contentH = Math.max(60, maxY - minY + 64);
    const scale = Math.max(0.35, Math.min(2.6, Math.min((vw - 48) / contentW, (vh - 48) / contentH)));
    const cx = (minX + maxX) / 2;
    const cy = (minY + maxY) / 2;
    setCam({
      scale,
      tx: vw / 2 - cx * scale,
      ty: vh / 2 - cy * scale
    });
  }

  function focusNodeInCanvas(node: QuestGraphNode) {
    const svg = svgRef.current;
    const vw = svg?.clientWidth || 720;
    const vh = svg?.clientHeight || 560;
    const nextScale = Math.max(cam.scale, 1.45);
    setCam({
      scale: nextScale,
      tx: vw / 2 - node.x * nextScale,
      ty: vh / 2 - node.y * nextScale
    });
  }

  function zoomByFactor(factor: number, clientX?: number, clientY?: number) {
    const svg = svgRef.current;
    const rect = svg?.getBoundingClientRect();
    const cx = clientX !== undefined && rect ? clientX - rect.left : (rect?.width || 720) / 2;
    const cy = clientY !== undefined && rect ? clientY - rect.top : (rect?.height || 560) / 2;
    setCam((prev) => {
      const nextScale = Math.max(0.25, Math.min(4.5, prev.scale * factor));
      const worldX = (cx - prev.tx) / prev.scale;
      const worldY = (cy - prev.ty) / prev.scale;
      return {
        scale: nextScale,
        tx: cx - worldX * nextScale,
        ty: cy - worldY * nextScale
      };
    });
  }

  function handleCanvasWheel(e: WheelEvent) {
    e.preventDefault();
    const factor = e.deltaY < 0 ? 1.14 : 1 / 1.14;
    zoomByFactor(factor, e.clientX, e.clientY);
  }

  function handleCanvasMouseDown(e: MouseEvent) {
    if (e.button !== 0) return;
    dragRef.current = {
      active: true,
      moved: false,
      startX: e.clientX,
      startY: e.clientY,
      origTx: cam.tx,
      origTy: cam.ty
    };
  }

  function handleCanvasMouseMove(e: MouseEvent) {
    setTooltipPos({ x: e.clientX + 14, y: e.clientY + 14 });
    const d = dragRef.current;
    if (!d.active) return;
    const dx = e.clientX - d.startX;
    const dy = e.clientY - d.startY;
    if (Math.abs(dx) > 3 || Math.abs(dy) > 3) {
      d.moved = true;
    }
    setCam((prev) => ({ ...prev, tx: d.origTx + dx, ty: d.origTy + dy }));
  }

  function handleCanvasMouseUp() {
    dragRef.current.active = false;
  }

  function handleNodeClick(node: QuestGraphNode) {
    if (dragRef.current.moved) return;
    if (node.isExternal && node.sourceLineId && node.sourceLineId !== activeLineId) {
      setActiveLineId(node.sourceLineId);
    }
    setSelectedQuestId(node.questId);
  }

  async function handleSubmitTask(taskIndex: number) {
    if (!canMutate || !detail || submittingTask !== null) return;
    setSubmittingTask(taskIndex);
    setErr('');
    try {
      const res = await socket.request(
        'ext.quest.submit',
        {
          payload: {
            questId: detail.questId,
            taskIndex,
            chainPrereqs,
            bridgeId: bridgeId || undefined
          }
        },
        15000
      );
      const p = asRec(res.payload);
      setNotice(
        asStr(
          p.message,
          isEn ? `Submitted task #${taskIndex + 1} from AE network.` : `已从 AE 网络提交任务 #${taskIndex + 1}。`
        )
      );
      await Promise.all([
        loadDetail(detail.questId, bridgeId),
        loadGraph(activeLineId, bridgeId, false),
        loadLines(bridgeId)
      ]);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setSubmittingTask(null);
    }
  }

  async function handleClaimToAe() {
    if (!canMutate || !detail || !detail.canClaimToAe || claiming) return;
    setClaiming(true);
    setErr('');
    try {
      // Build string-keyed map of rewardIndex -> selected option index
      const choicesPayload: Record<string, number> = {};
      for (const [k, v] of Object.entries(choiceSelections)) {
        choicesPayload[String(k)] = v;
      }
      const res = await socket.request(
        'ext.quest.claim',
        {
          payload: {
            questId: detail.questId,
            choiceSelections: choicesPayload,
            bridgeId: bridgeId || undefined
          }
        },
        15000
      );
      const p = asRec(res.payload);
      setNotice(
        asStr(
          p.message,
          isEn ? 'Quest reward claimed directly into AE network!' : '任务奖励已领取并注入 AE 网络！'
        )
      );
      await Promise.all([
        loadDetail(detail.questId, bridgeId),
        loadGraph(activeLineId, bridgeId, false),
        loadLines(bridgeId)
      ]);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setClaiming(false);
    }
  }

  // Visible nodes & quick lookup maps
  const visibleNodes = useMemo(
    () => (hideCompleted ? nodes.filter((n) => n.status !== 'COMPLETED' || n.questId === selectedQuestId) : nodes),
    [nodes, hideCompleted, selectedQuestId]
  );

  const visibleNodeMap = useMemo(() => {
    const m = new Map<string, QuestGraphNode>();
    for (const n of visibleNodes) m.set(n.questId, n);
    return m;
  }, [visibleNodes]);

  const visibleEdges = useMemo(
    () => edges.filter((e) => visibleNodeMap.has(e.from) && visibleNodeMap.has(e.to)),
    [edges, visibleNodeMap]
  );

  const focusNodeId = hoveredId || selectedQuestId || null;

  const connectedSets = useMemo(() => {
    const prereqEdges = new Set<string>();
    const depEdges = new Set<string>();
    const relatedNodes = new Set<string>();
    if (focusNodeId) {
      relatedNodes.add(focusNodeId);
      for (const e of visibleEdges) {
        if (e.to === focusNodeId) {
          prereqEdges.add(`${e.from}->${e.to}`);
          relatedNodes.add(e.from);
        } else if (e.from === focusNodeId) {
          depEdges.add(`${e.from}->${e.to}`);
          relatedNodes.add(e.to);
        }
      }
    }
    return { prereqEdges, depEdges, relatedNodes };
  }, [focusNodeId, visibleEdges]);

  const filteredLines = useMemo(() => {
    const q = lineQuery.trim();
    if (!q) return lines;
    return lines.filter((l) => matchesSearch(q, l.title, l.description, l.lineId));
  }, [lines, lineQuery]);

  const drawerQuests = useMemo(() => {
    return nodes.filter((n) => {
      if (n.isExternal) return false;
      if (drawerStatus !== 'ALL' && n.status !== drawerStatus) return false;
      if (drawerQuery.trim() && !matchesSearch(drawerQuery, n.title, n.questId)) return false;
      return true;
    });
  }, [nodes, drawerQuery, drawerStatus]);

  const totals = useMemo(() => {
    let total = 0;
    let done = 0;
    let unclaimed = 0;
    for (const l of lines) {
      total += l.totalCount;
      done += l.completedCount;
      unclaimed += l.unclaimedCount;
    }
    return { total, done, unclaimed };
  }, [lines]);

  const hoveredNode = hoveredId ? visibleNodeMap.get(hoveredId) || null : null;
  const activeLine = lines.find((l) => l.lineId === activeLineId) || null;

  return (
    <div>
      {/* Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="quests" size={18} />
            <span>{isEn ? 'BetterQuesting Questbook' : 'BetterQuesting 任务书'}</span>
            {totals.total > 0 && (
              <span class={`gd-pill ${totals.done >= totals.total ? 'pill-ok' : 'pill-warn'}`}>
                {totals.done} / {totals.total}
              </span>
            )}
            {totals.unclaimed > 0 && (
              <span class="badge b-warn">
                {totals.unclaimed} {isEn ? 'unclaimed' : '待领奖'}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:12.5px">
            {isEn
              ? 'Vanilla GTNH 2.9.0 BetterQuesting 3-pane roadmap: interactive prerequisite graph, live AE2 stock comparison, chained AE submission & verified AE reward claiming.'
              : '纯原版 BetterQuesting 三栏任务书：交互式前置路线图、AE2 实时库存对照、链式前置从 AE 提交与安全入网领奖。'}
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
            {networks.length === 0 && <option value="">{isEn ? 'No AE Network' : '未绑定 AE 网络'}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>
                {n.name}
              </option>
            ))}
          </select>
          <button
            class="btn primary"
            disabled={loadingLines || loadingGraph}
            onClick={() => {
              loadLines(bridgeId);
              if (activeLineId) loadGraph(activeLineId, bridgeId, false);
              if (selectedQuestId) loadDetail(selectedQuestId, bridgeId);
            }}
          >
            {loadingLines || loadingGraph ? (isEn ? 'Refreshing…' : '刷新中…') : isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* 3-Pane BetterQuesting Workspace */}
      <div style="display:grid;grid-template-columns:250px minmax(0,1fr) 360px;gap:12px;align-items:stretch;min-height:640px">
        {/* LEFT RAIL: QuestLines */}
        <div class="card" style="margin-bottom:0;padding:12px;display:flex;flex-direction:column;max-height:76vh">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong style="color:var(--cyan);font-size:13.5px">{isEn ? 'Quest Chapters' : '任务章节'}</strong>
            <span class="muted mono-sm" style="font-size:11.5px">{lines.length}</span>
          </div>
          <input
            type="text"
            style="width:100%;margin-bottom:8px;padding:6px 8px;font-size:12.5px"
            placeholder={isEn ? 'Filter chapters…' : '搜索章节（支持拼音）…'}
            value={lineQuery}
            onInput={(e) => setLineQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setLineQuery((e.target as HTMLInputElement).value)}
          />
          <div style="flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:5px">
            {loadingLines && lines.length === 0 ? (
              <div class="muted" style="text-align:center;padding:24px">{isEn ? 'Loading chapters…' : '正在加载章节…'}</div>
            ) : filteredLines.length === 0 ? (
              <div class="muted" style="text-align:center;padding:24px">{isEn ? 'No quest chapters found.' : '暂无匹配任务章节'}</div>
            ) : (
              filteredLines.map((line) => {
                const active = line.lineId === activeLineId;
                const allDone = line.totalCount > 0 && line.completedCount >= line.totalCount;
                return (
                  <button
                    key={line.lineId}
                    type="button"
                    class={`gd-list-row ${active ? 'selected' : ''}`}
                    style="width:100%;cursor:pointer;text-align:left;color:var(--text)"
                    onClick={() => {
                      setActiveLineId(line.lineId);
                    }}
                  >
                    <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                      <SmallIcon iconKey={line.iconKey} label={line.title} size={22} />
                      <div style="min-width:0;flex:1">
                        <div style="font-size:12.5px;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                          {line.title}
                        </div>
                        {line.unclaimedCount > 0 && (
                          <div style="font-size:10.5px;color:var(--amber)">
                            ★ {line.unclaimedCount} {isEn ? 'claimable' : '待领奖'}
                          </div>
                        )}
                      </div>
                    </div>
                    <span
                      class={`gd-pill ${allDone ? 'pill-ok' : line.completedCount > 0 ? 'pill-warn' : ''}`}
                      style={!allDone && line.completedCount === 0 ? 'color:var(--muted);border:1px solid var(--border);font-size:11px' : 'font-size:11px'}
                    >
                      {line.completedCount}/{line.totalCount}
                    </span>
                  </button>
                );
              })
            )}
          </div>
        </div>

        {/* CENTER ROADMAP CANVAS */}
        <div
          class="card"
          style="margin-bottom:0;padding:10px;display:flex;flex-direction:column;position:relative;overflow:hidden;max-height:76vh"
        >
          {/* Canvas Toolbar */}
          <div class="row" style="justify-content:space-between;margin-bottom:8px;gap:6px">
            <div class="row" style="gap:5px">
              <strong style="font-size:13.5px;color:var(--text)">
                {activeLine?.title || (isEn ? 'Quest Roadmap' : '任务路线图')}
              </strong>
              <span class="muted mono-sm" style="font-size:11.5px">
                ({visibleNodes.filter((n) => !n.isExternal).length})
              </span>
            </div>

            <div class="row" style="gap:4px">
              <button class="btn btn-xs" title={isEn ? 'Zoom In' : '放大'} onClick={() => zoomByFactor(1.25)}>
                {isEn ? 'Zoom +' : '放大'}
              </button>
              <button class="btn btn-xs" title={isEn ? 'Zoom Out' : '缩小'} onClick={() => zoomByFactor(0.8)}>
                {isEn ? 'Zoom -' : '缩小'}
              </button>
              <span class="muted mono-sm" style="font-size:11px;min-width:42px;text-align:center">
                {Math.round(cam.scale * 100)}%
              </span>
              <button class="btn btn-xs" onClick={() => fitViewForNodes(visibleNodes)}>
                {isEn ? 'Fit View' : '适应窗口'}
              </button>
              <button class={`btn btn-xs ${hideCompleted ? 'active' : ''}`} onClick={() => setHideCompleted((v) => !v)}>
                {isEn ? 'Hide Done' : '隐藏已完成'}
              </button>
              <button class={`btn btn-xs ${showTitles ? 'active' : ''}`} onClick={() => setShowTitles((v) => !v)}>
                {isEn ? 'Show Names' : '显示任务名称'}
              </button>
              <button class={`btn btn-xs ${drawerOpen ? 'active' : ''}`} onClick={() => setDrawerOpen((v) => !v)}>
                {isEn ? 'Quest List' : '任务列表抽屉'}
              </button>
            </div>
          </div>

          {/* Interactive SVG Canvas */}
          <div style="flex:1;position:relative;background:#070d16;border:1px solid var(--border);border-radius:9px;overflow:hidden;min-height:500px">
            <svg
              ref={svgRef}
              style="width:100%;height:100%;display:block;cursor:grab;user-select:none"
              onWheel={handleCanvasWheel}
              onMouseDown={handleCanvasMouseDown}
              onMouseMove={handleCanvasMouseMove}
              onMouseUp={handleCanvasMouseUp}
              onMouseLeave={() => {
                handleCanvasMouseUp();
                setHoveredId(null);
              }}
            >
              <defs>
                <pattern id="bqGridPattern" width="32" height="32" patternUnits="userSpaceOnUse">
                  <path d="M 32 0 L 0 0 0 32" fill="none" stroke="rgba(25,48,71,0.38)" stroke-width="1" />
                </pattern>
                <filter id="bqGoldGlow" x="-45%" y="-45%" width="190%" height="190%">
                  <feGaussianBlur stdDeviation="3.2" result="blur" />
                  <feMerge>
                    <feMergeNode in="blur" />
                    <feMergeNode in="SourceGraphic" />
                  </feMerge>
                </filter>
                <marker id="bqArrowBase" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="5" markerHeight="5" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#475569" />
                </marker>
                <marker id="bqArrowPrereq" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#f5b942" />
                </marker>
                <marker id="bqArrowDep" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#18e0e8" />
                </marker>
              </defs>

              <rect width="100%" height="100%" fill="url(#bqGridPattern)" />

              <g transform={`translate(${cam.tx.toFixed(1)}, ${cam.ty.toFixed(1)}) scale(${cam.scale.toFixed(4)})`}>
                {/* Prerequisite Edges */}
                {visibleEdges.map((edge) => {
                  const src = visibleNodeMap.get(edge.from);
                  const dst = visibleNodeMap.get(edge.to);
                  if (!src || !dst) return null;
                  const key = `${edge.from}->${edge.to}`;
                  const isPrereqHi = connectedSets.prereqEdges.has(key);
                  const isDepHi = connectedSets.depEdges.has(key);
                  const dimmed = Boolean(hoveredId) && !isPrereqHi && !isDepHi;

                  // Shorten endpoint slightly so arrowhead sits right at target node perimeter
                  const dx = dst.x - src.x;
                  const dy = dst.y - src.y;
                  const dist = Math.hypot(dx, dy) || 1;
                  const rDst = Math.max(dst.sizeX, dst.sizeY) * 0.56;
                  const rSrc = Math.max(src.sizeX, src.sizeY) * 0.5;
                  const x1 = src.x + (dx / dist) * Math.min(rSrc, dist * 0.4);
                  const y1 = src.y + (dy / dist) * Math.min(rSrc, dist * 0.4);
                  const x2 = dst.x - (dx / dist) * Math.min(rDst, dist * 0.45);
                  const y2 = dst.y - (dy / dist) * Math.min(rDst, dist * 0.45);

                  const stroke = isPrereqHi
                    ? '#f5b942'
                    : isDepHi
                      ? '#18e0e8'
                      : src.status === 'COMPLETED' && dst.status !== 'LOCKED'
                        ? 'rgba(34,211,155,0.52)'
                        : 'rgba(100,116,139,0.52)';
                  const strokeWidth = isPrereqHi || isDepHi ? 2.4 : 1.35;
                  const markerEnd = isPrereqHi ? 'url(#bqArrowPrereq)' : isDepHi ? 'url(#bqArrowDep)' : 'url(#bqArrowBase)';

                  return (
                    <line
                      key={key}
                      x1={x1}
                      y1={y1}
                      x2={x2}
                      y2={y2}
                      stroke={stroke}
                      stroke-width={strokeWidth}
                      stroke-dasharray={edge.isExternal ? '4 3' : undefined}
                      opacity={dimmed ? 0.2 : 0.95}
                      marker-end={markerEnd}
                    />
                  );
                })}

                {/* Quest Nodes */}
                {visibleNodes.map((node) => {
                  const meta = statusMeta(node.status, isEn);
                  const isSelected = node.questId === selectedQuestId;
                  const isHovered = node.questId === hoveredId;
                  const isRelated = connectedSets.relatedNodes.has(node.questId);
                  const dimmed = Boolean(hoveredId) && !isRelated;
                  const hw = node.sizeX / 2;
                  const hh = node.sizeY / 2;
                  const iconSz = Math.max(12, Math.min(node.sizeX, node.sizeY) * 0.68);
                  const diamondR = Math.max(hw, hh) * 1.24;

                  return (
                    <g
                      key={node.questId}
                      transform={`translate(${node.x}, ${node.y})`}
                      style="cursor:pointer"
                      opacity={dimmed ? 0.28 : node.isExternal ? 0.78 : 1}
                      onMouseEnter={() => setHoveredId(node.questId)}
                      onMouseLeave={() => setHoveredId((cur) => (cur === node.questId ? null : cur))}
                      onClick={(e) => {
                        e.stopPropagation();
                        handleNodeClick(node);
                      }}
                    >
                      {/* Unclaimed gold glow outer ring */}
                      {node.status === 'UNCLAIMED' && !node.isExternal && (
                        node.isMain ? (
                          <polygon
                            points={`0,${-(diamondR + 3)} ${diamondR + 3},0 0,${diamondR + 3} ${-(diamondR + 3)},0`}
                            fill="none"
                            stroke="#f5b942"
                            stroke-width="2"
                            opacity="0.85"
                            filter="url(#bqGoldGlow)"
                          />
                        ) : (
                          <rect
                            x={-(hw + 3)}
                            y={-(hh + 3)}
                            width={node.sizeX + 6}
                            height={node.sizeY + 6}
                            rx="7"
                            fill="none"
                            stroke="#f5b942"
                            stroke-width="2"
                            opacity="0.85"
                            filter="url(#bqGoldGlow)"
                          />
                        )
                      )}

                      {/* Selected highlight ring */}
                      {isSelected && (
                        node.isMain ? (
                          <polygon
                            points={`0,${-(diamondR + 4.5)} ${diamondR + 4.5},0 0,${diamondR + 4.5} ${-(diamondR + 4.5)},0`}
                            fill="none"
                            stroke="#ffffff"
                            stroke-width="1.6"
                            stroke-dasharray="3 2"
                          />
                        ) : (
                          <rect
                            x={-(hw + 4)}
                            y={-(hh + 4)}
                            width={node.sizeX + 8}
                            height={node.sizeY + 8}
                            rx="8"
                            fill="none"
                            stroke="#ffffff"
                            stroke-width="1.6"
                            stroke-dasharray="3 2"
                          />
                        )
                      )}

                      {/* Main Quest = Diamond | Normal Quest = Rounded Rect | External = Dashed Ghost */}
                      {node.isMain ? (
                        <polygon
                          points={`0,${-diamondR} ${diamondR},0 0,${diamondR} ${-diamondR},0`}
                          fill={node.isExternal ? 'rgba(15,23,42,0.72)' : meta.fill}
                          stroke={isHovered ? '#ffffff' : meta.stroke}
                          stroke-width={isHovered || isSelected ? 2.4 : 1.8}
                          stroke-dasharray={node.isExternal ? '4 2.5' : undefined}
                        />
                      ) : (
                        <rect
                          x={-hw}
                          y={-hh}
                          width={node.sizeX}
                          height={node.sizeY}
                          rx="5.5"
                          fill={node.isExternal ? 'rgba(15,23,42,0.72)' : meta.fill}
                          stroke={isHovered ? '#ffffff' : meta.stroke}
                          stroke-width={isHovered || isSelected ? 2.4 : 1.7}
                          stroke-dasharray={node.isExternal ? '4 2.5' : undefined}
                        />
                      )}

                      {/* Quest Icon */}
                      {node.iconKey && !failedSvgIcons[node.iconKey] ? (
                        <image
                          href={`/api/assets/icons?key=${encodeURIComponent(node.iconKey)}`}
                          x={-iconSz / 2}
                          y={-iconSz / 2}
                          width={iconSz}
                          height={iconSz}
                          style="image-rendering:pixelated;pointer-events:none"
                          onError={() => {
                            const k = node.iconKey;
                            setFailedSvgIcons((prev) => (prev[k] ? prev : { ...prev, [k]: true }));
                          }}
                        />
                      ) : (
                        <text
                          x="0"
                          y="3.5"
                          text-anchor="middle"
                          fill={meta.textColor}
                          font-size="9"
                          font-weight="700"
                          style="pointer-events:none"
                        >
                          {node.title.slice(0, 2)}
                        </text>
                      )}

                      {/* Status corner micro-badge */}
                      {node.status === 'COMPLETED' && !node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="4.8" fill="#064e3b" stroke="#22d39b" stroke-width="1.1" />
                          <text y="2.6" text-anchor="middle" fill="#4ade80" font-size="6.8" font-weight="800">
                            ✓
                          </text>
                        </g>
                      )}
                      {node.status === 'UNCLAIMED' && !node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="5" fill="#78350f" stroke="#f5b942" stroke-width="1.1" />
                          <text y="2.8" text-anchor="middle" fill="#fde047" font-size="7.5" font-weight="900">
                            !
                          </text>
                        </g>
                      )}
                      {node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="4.8" fill="#1e293b" stroke="#94a3b8" stroke-width="1" />
                          <text y="2.5" text-anchor="middle" fill="#cbd5e1" font-size="6.5" font-weight="700">
                            ↗
                          </text>
                        </g>
                      )}

                      {/* Optional Quest Title Label */}
                      {showTitles && (
                        <text
                          x="0"
                          y={hh + (node.isMain ? 12 : 9.5)}
                          text-anchor="middle"
                          fill={node.isExternal ? '#94a3b8' : '#e2e8f0'}
                          font-size="7.2"
                          font-weight={node.isMain ? '700' : '500'}
                          style="pointer-events:none;paint-order:stroke;stroke:#070d16;stroke-width:2.4px;stroke-linejoin:round"
                        >
                          {node.title.length > 16 ? `${node.title.slice(0, 15)}…` : node.title}
                        </text>
                      )}
                    </g>
                  );
                })}
              </g>
            </svg>

            {/* Empty / Loading Overlay */}
            {(loadingGraph || visibleNodes.length === 0) && (
              <div
                style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;background:rgba(7,13,22,0.65);pointer-events:none"
              >
                <span class="muted">
                  {loadingGraph
                    ? isEn
                      ? 'Loading quest roadmap…'
                      : '正在加载章节任务路线图…'
                    : isEn
                      ? 'No visible quests in this chapter.'
                      : '当前章节暂无可显示任务'}
                </span>
              </div>
            )}

            {/* Legend Bar */}
            <div
              style="position:absolute;left:8px;bottom:8px;display:flex;align-items:center;gap:10px;padding:5px 9px;background:rgba(9,17,28,0.88);border:1px solid var(--border);border-radius:7px;font-size:11px;pointer-events:none;flex-wrap:wrap"
            >
              <span style="color:#4ade80">● {isEn ? 'Done' : '已完成'}</span>
              <span style="color:#fbbf24">● {isEn ? 'Unclaimed' : '待领奖'}</span>
              <span style="color:#18e0e8">● {isEn ? 'Unlocked' : '已解锁'}</span>
              <span style="color:#94a3b8">● {isEn ? 'Locked' : '未解锁'}</span>
              <span class="muted">◆ {isEn ? 'Main' : '主线'}</span>
              <span class="muted">▢ {isEn ? 'Normal' : '支线'}</span>
              <span class="muted">┄ {isEn ? 'External' : '跨章前置'}</span>
            </div>

            {/* Quest List Drawer Overlay (任务列表抽屉) */}
            {drawerOpen && (
              <div
                style="position:absolute;top:0;right:0;bottom:0;width:280px;max-width:85%;background:rgba(13,22,36,0.97);border-left:1px solid var(--cyan);padding:10px;display:flex;flex-direction:column;gap:7px;z-index:20;box-shadow:-6px 0 24px rgba(0,0,0,0.6)"
              >
                <div class="row" style="justify-content:space-between">
                  <strong style="font-size:13px;color:var(--cyan)">{isEn ? 'Chapter Quest List' : '章节任务列表'}</strong>
                  <button class="btn btn-xs" onClick={() => setDrawerOpen(false)}>✕</button>
                </div>
                <input
                  type="text"
                  style="width:100%;padding:5px 8px;font-size:12px"
                  placeholder={isEn ? 'Search quests…' : '搜索本章节任务…'}
                  value={drawerQuery}
                  onInput={(e) => setDrawerQuery((e.target as HTMLInputElement).value)}
                  onCompositionEnd={(e) => setDrawerQuery((e.target as HTMLInputElement).value)}
                />
                <div class="row" style="gap:4px">
                  {(['ALL', 'UNLOCKED', 'UNCLAIMED', 'COMPLETED', 'LOCKED'] as const).map((st) => (
                    <button
                      key={st}
                      class={`btn btn-xs ${drawerStatus === st ? 'active' : ''}`}
                      style="font-size:10.5px;padding:2px 6px"
                      onClick={() => setDrawerStatus(st)}
                    >
                      {st === 'ALL'
                        ? isEn
                          ? 'All'
                          : '全'
                        : st === 'UNLOCKED'
                          ? isEn
                            ? 'Open'
                            : '解锁'
                          : st === 'UNCLAIMED'
                            ? isEn
                              ? 'Claim'
                              : '领奖'
                            : st === 'COMPLETED'
                              ? isEn
                                ? 'Done'
                                : '完成'
                              : isEn
                                ? 'Lock'
                                : '锁'}
                    </button>
                  ))}
                </div>
                <div style="flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:5px">
                  {drawerQuests.map((q) => {
                    const sm = statusMeta(q.status, isEn);
                    return (
                      <button
                        key={q.questId}
                        type="button"
                        class={`gd-list-row ${selectedQuestId === q.questId ? 'selected' : ''}`}
                        style="width:100%;cursor:pointer;text-align:left;color:var(--text)"
                        onClick={() => {
                          setSelectedQuestId(q.questId);
                          focusNodeInCanvas(q);
                        }}
                      >
                        <div class="row" style="gap:6px;min-width:0;flex:1;flex-wrap:nowrap">
                          <SmallIcon iconKey={q.iconKey} label={q.title} size={20} />
                          <span style="font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                            {q.isMain ? '◆ ' : ''}{q.title}
                          </span>
                        </div>
                        <span class={`badge ${sm.badgeClass}`} style="font-size:10px;padding:1px 5px">
                          {sm.label}
                        </span>
                      </button>
                    );
                  })}
                </div>
              </div>
            )}
          </div>
        </div>

        {/* RIGHT FIXED DETAIL SIDEBAR */}
        <div class="card" style="margin-bottom:0;padding:13px;display:flex;flex-direction:column;max-height:76vh;overflow-y:auto">
          {!selectedQuestId ? (
            <div class="muted" style="text-align:center;padding:48px 16px">
              <div style="font-size:28px;margin-bottom:10px">📖</div>
              <div>
                {isEn
                  ? 'Click any quest node on the roadmap to inspect tasks, live AE2 stock comparison, and claimable rewards.'
                  : '在中间路线图点击任意任务节点，即可查看任务要求、AE2 实时库存对照并执行一键提交/领奖。'}
              </div>
            </div>
          ) : loadingDetail && !detail ? (
            <div class="muted" style="text-align:center;padding:42px">{isEn ? 'Loading quest details…' : '正在加载任务详情…'}</div>
          ) : !detail ? (
            <div class="muted" style="text-align:center;padding:42px">{isEn ? 'Quest detail unavailable.' : '无法读取该任务详情'}</div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:12px">
              {/* Quest Header */}
              <div class="row" style="gap:10px;align-items:flex-start;flex-wrap:nowrap">
                <SmallIcon iconKey={detail.iconKey} label={detail.title} size={36} />
                <div style="min-width:0;flex:1">
                  <div style="font-weight:700;font-size:15px;line-height:1.3">{detail.title}</div>
                  <div class="row" style="gap:5px;margin-top:5px">
                    <span class={`badge ${statusMeta(detail.status, isEn).badgeClass}`}>
                      {statusMeta(detail.status, isEn).label}
                    </span>
                    {detail.isMain && <span class="badge b-warn">{isEn ? 'Main Quest' : '主线任务'}</span>}
                    {detail.repeatable && <span class="badge b-info">{isEn ? 'Repeatable' : '可重复'}</span>}
                    <span class="muted mono-sm" style="font-size:11px">#{detail.questId}</span>
                  </div>
                </div>
              </div>

              {/* Description */}
              {detail.description && (
                <div
                  style="background:#09111d;border:1px solid var(--border);border-radius:8px;padding:9px 11px;font-size:12.5px;line-height:1.55;max-height:170px;overflow-y:auto"
                >
                  {renderMcText(detail.description)}
                </div>
              )}

              {/* Prerequisites */}
              {detail.prereqs.length > 0 && (
                <div>
                  <div class="gd-section-sub" style="font-size:12px;margin-bottom:5px">
                    {isEn ? `Prerequisites (${detail.prereqs.length})` : `前置任务 (${detail.prereqs.length})`}
                  </div>
                  <div class="row" style="gap:5px">
                    {detail.prereqs.map((pr) => {
                      const pm = statusMeta(pr.status, isEn);
                      return (
                        <button
                          key={pr.questId}
                          class="btn btn-xs"
                          style={`border-color:${pm.stroke}66;color:${pm.textColor}`}
                          onClick={() => {
                            if (pr.lineId && pr.lineId !== activeLineId) setActiveLineId(pr.lineId);
                            setSelectedQuestId(pr.questId);
                          }}
                        >
                          {pr.status === 'COMPLETED' ? '✓ ' : ''}{pr.title}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* Tasks Section */}
              <div style="border-top:1px solid var(--border);padding-top:10px">
                <div class="row" style="justify-content:space-between;margin-bottom:8px">
                  <strong style="font-size:13px;color:var(--cyan)">
                    {isEn ? `Tasks (${detail.tasks.length})` : `提交任务 (${detail.tasks.length})`}
                  </strong>
                  {!isGuest && (
                    <label
                      class="row"
                      style="gap:5px;font-size:12px;cursor:pointer"
                      title={
                        isEn
                          ? 'Automatically submit unlocked/missing prerequisite quests in dependency order before this task'
                          : '开启后将按依赖顺序自动链式提交未完成的前置任务'
                      }
                    >
                      <input
                        type="checkbox"
                        checked={chainPrereqs}
                        disabled={browsingMode}
                        onChange={(e) => setChainPrereqs((e.target as HTMLInputElement).checked)}
                      />
                      <span>{isEn ? 'Chain Submit Prereqs' : '链式提交前置'}</span>
                    </label>
                  )}
                </div>

                {detail.tasks.length === 0 ? (
                  <div class="muted" style="font-size:12.5px">{isEn ? 'No tasks defined.' : '该任务无子任务项。'}</div>
                ) : (
                  <div style="display:flex;flex-direction:column;gap:8px">
                    {detail.tasks.map((task) => (
                      <div
                        key={task.taskIndex}
                        style="background:#0a1220;border:1px solid var(--border);border-radius:8px;padding:9px 10px"
                      >
                        <div class="row" style="justify-content:space-between;margin-bottom:6px">
                          <div class="row" style="gap:6px">
                            <strong style="font-size:12.5px">{task.title}</strong>
                            <span class="badge" style="font-size:10.5px">{task.type}</span>
                          </div>
                          <span class={`gd-pill ${task.completed ? 'pill-ok' : 'pill-warn'}`} style="font-size:10.5px">
                            {task.completed ? (isEn ? 'Done' : '已完成') : isEn ? 'Pending' : '进行中'}
                          </span>
                        </div>

                        {task.requirements.length > 0 ? (
                          <div style="display:flex;flex-direction:column;gap:6px;margin-bottom:8px">
                            {task.requirements.map((req, ri) => {
                              const remaining = Math.max(0, req.required - req.submitted);
                              const pct = req.required > 0 ? Math.min(100, Math.round((req.submitted / req.required) * 100)) : 100;
                              const stockEnough = req.aeStock >= remaining;
                              return (
                                <div
                                  key={`${req.key}:${ri}`}
                                  style="background:#070d16;border:1px solid var(--border);border-radius:6px;padding:6px 8px"
                                >
                                  <div class="row" style="justify-content:space-between;gap:6px;margin-bottom:4px;flex-wrap:nowrap">
                                    <div class="row" style="gap:6px;min-width:0;flex:1;flex-wrap:nowrap">
                                      <SmallIcon iconKey={req.iconKey} label={req.displayName} size={20} />
                                      <span style="font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap" title={req.displayName}>
                                        {req.displayName}
                                      </span>
                                    </div>
                                    <span class="mono-sm" style="font-size:11.5px;flex-shrink:0">
                                      {formatCompactCount(req.submitted, req.unit)} / {formatCompactCount(req.required, req.unit)}
                                    </span>
                                  </div>
                                  <div class="ae-progress-track" style="height:5px;margin-bottom:4px">
                                    <div
                                      class="ae-progress-fill"
                                      style={`width:${pct}%;${pct >= 100 ? 'background:var(--green)' : ''}`}
                                    />
                                  </div>
                                  <div class="row" style="justify-content:space-between;font-size:11px">
                                    <span class="muted">
                                      {req.consume === false ? (isEn ? 'Detect only' : '仅检测不消耗') : isEn ? 'Consume' : '提交消耗'}
                                    </span>
                                    <span
                                      class="mono-sm"
                                      style={`color:${remaining === 0 ? 'var(--green)' : stockEnough ? 'var(--green)' : req.aeStock > 0 ? 'var(--amber)' : 'var(--red)'}`}
                                    >
                                      {isEn ? 'AE Stock: ' : 'AE 库存：'}
                                      {formatCompactCount(req.aeStock, req.unit)}
                                    </span>
                                  </div>
                                </div>
                              );
                            })}
                          </div>
                        ) : (
                          <div class="muted" style="font-size:12px;margin-bottom:6px">
                            {task.submitNote || (isEn ? 'Non-item task (complete in-game).' : '非物品/流体类任务，请在游戏内完成。')}
                          </div>
                        )}

                        {!isGuest && (
                          <div class="row" style="justify-content:flex-end">
                            <button
                              class="btn btn-xs primary"
                              disabled={
                                browsingMode ||
                                task.completed ||
                                !task.canSubmitFromAe ||
                                submittingTask !== null ||
                                (!chainPrereqs && detail.status === 'LOCKED')
                              }
                              onClick={() => handleSubmitTask(task.taskIndex)}
                            >
                              {submittingTask === task.taskIndex
                                ? isEn
                                  ? 'Submitting…'
                                  : '提交中…'
                                : isEn
                                  ? 'Submit from AE'
                                  : '从 AE 提交'}
                            </button>
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}
              </div>

              {/* Rewards Section */}
              <div style="border-top:1px solid var(--border);padding-top:10px">
                <div class="row" style="justify-content:space-between;margin-bottom:8px">
                  <strong style="font-size:13px;color:var(--amber)">
                    {isEn ? `Rewards (${detail.rewards.length})` : `任务奖励 (${detail.rewards.length})`}
                  </strong>
                </div>

                {detail.rewards.length === 0 ? (
                  <div class="muted" style="font-size:12.5px">{isEn ? 'No rewards for this quest.' : '该任务无额外奖励。'}</div>
                ) : (
                  <div style="display:flex;flex-direction:column;gap:8px;margin-bottom:10px">
                    {detail.rewards.map((rw) => (
                      <div
                        key={rw.rewardIndex}
                        style="background:#0a1220;border:1px solid var(--border);border-radius:8px;padding:9px 10px"
                      >
                        <div class="row" style="justify-content:space-between;margin-bottom:6px">
                          <strong style="font-size:12.5px">{rw.title}</strong>
                          <span class={`badge ${rw.isChoice ? 'b-warn' : rw.canClaimToAe ? 'b-ok' : ''}`} style="font-size:10.5px">
                            {rw.isChoice
                              ? isEn
                                ? 'Choice Reward'
                                : '多选一奖励'
                              : rw.canClaimToAe
                                ? isEn
                                  ? 'AE Claimable'
                                  : '可入 AE'
                                : isEn
                                  ? 'In-Game Only'
                                  : '需游戏内领取'}
                          </span>
                        </div>

                        {rw.isChoice && rw.choices.length > 0 ? (
                          <div style="display:flex;flex-direction:column;gap:5px">
                            {rw.choices.map((opt, oi) => {
                              const checked = (choiceSelections[rw.rewardIndex] ?? 0) === oi;
                              return (
                                <label
                                  key={`${opt.key}:${oi}`}
                                  class={`gd-list-row ${checked ? 'selected' : ''}`}
                                  style="cursor:pointer;padding:5px 8px"
                                >
                                  <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                                    <input
                                      type="radio"
                                      name={`bq-choice-${detail.questId}-${rw.rewardIndex}`}
                                      checked={checked}
                                      disabled={isGuest || browsingMode}
                                      onChange={() =>
                                        setChoiceSelections((prev) => ({ ...prev, [rw.rewardIndex]: oi }))
                                      }
                                    />
                                    <SmallIcon iconKey={opt.iconKey} label={opt.displayName} size={20} />
                                    <span style="font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                      {opt.displayName}
                                    </span>
                                  </div>
                                  <span class="mono-sm" style="font-size:11.5px;color:var(--cyan)">
                                    ×{formatExactCount(opt.count, opt.unit)}
                                  </span>
                                </label>
                              );
                            })}
                          </div>
                        ) : rw.items.length > 0 ? (
                          <div style="display:flex;flex-direction:column;gap:5px">
                            {rw.items.map((it, ii) => (
                              <div key={`${it.key}:${ii}`} class="gd-list-row" style="padding:5px 8px">
                                <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                                  <SmallIcon iconKey={it.iconKey} label={it.displayName} size={20} />
                                  <span style="font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                    {it.displayName}
                                  </span>
                                </div>
                                <span class="mono-sm" style="font-size:11.5px;color:var(--green)">
                                  ×{formatExactCount(it.count, it.unit)}
                                </span>
                              </div>
                            ))}
                          </div>
                        ) : (
                          <div class="muted" style="font-size:12px">
                            {rw.reason || (isEn ? 'Special / non-item reward (claim in-game).' : '特殊/非物品奖励（需在游戏内领取）。')}
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}

                {/* Claim Explanation + Claim Button */}
                {!detail.canClaimToAe && detail.status === 'UNCLAIMED' && (
                  <div
                    style="background:rgba(245,185,66,0.1);border:1px solid rgba(245,185,66,0.45);border-radius:8px;padding:8px 10px;font-size:12px;color:var(--amber);margin-bottom:8px;line-height:1.45"
                  >
                    {detail.claimBlockReason ||
                      (isEn
                        ? 'This quest includes non-item rewards (such as XP, commands, or special loot) that cannot be safely injected into an AE2 network. Please claim it in-game via the Questbook.'
                        : '该任务包含无法直接注入 AE2 网络的非物品奖励（如经验、指令或特殊奖励箱），请在游戏内打开任务书手动领取。')}
                  </div>
                )}

                {!isGuest && (
                  <button
                    class="btn primary"
                    style="width:100%"
                    disabled={browsingMode || !detail.canClaimToAe || detail.status !== 'UNCLAIMED' || claiming}
                    onClick={handleClaimToAe}
                  >
                    {claiming
                      ? isEn
                        ? 'Claiming into AE Network…'
                        : '正在校验容量并注入 AE 网络…'
                      : isEn
                        ? 'Claim to AE Network'
                        : '领取至 AE 网络'}
                  </button>
                )}
              </div>
            </div>
          )}
        </div>
      </div>

      {/* Floating Hover Tooltip for SVG Nodes */}
      {hoveredNode && (
        <div
          class="ae-tooltip"
          style={`left:${Math.min(window.innerWidth - 290, tooltipPos.x)}px;top:${Math.min(window.innerHeight - 130, tooltipPos.y)}px`}
        >
          <div style="font-weight:700;font-size:13px;margin-bottom:4px">
            {hoveredNode.isMain ? '◆ ' : ''}{hoveredNode.title}
          </div>
          <div class="row" style="gap:6px;margin-bottom:4px">
            <span class={`badge ${statusMeta(hoveredNode.status, isEn).badgeClass}`} style="font-size:10.5px">
              {statusMeta(hoveredNode.status, isEn).label}
            </span>
            {hoveredNode.isMain && <span class="badge b-warn" style="font-size:10.5px">{isEn ? 'Main' : '主线'}</span>}
            {hoveredNode.isExternal && (
              <span class="badge" style="font-size:10.5px">
                {hoveredNode.sourceLineTitle || (isEn ? 'External Chapter' : '跨章前置')}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:11.5px">
            {isEn
              ? `Prereqs: ${hoveredNode.prereqIds.length} · Click to inspect`
              : `前置数：${hoveredNode.prereqIds.length} · 点击查看详情`}
          </div>
        </div>
      )}
    </div>
  );
}
