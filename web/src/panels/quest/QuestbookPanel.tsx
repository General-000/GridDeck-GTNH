import { VNode } from 'preact';
import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { GameIcon, SvgGameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';

type QuestStatus = 'COMPLETED' | 'UNCLAIMED' | 'UNLOCKED' | 'LOCKED';
type QuickFilter = 'ALL' | 'UNLOCKED' | 'UNCLAIMED' | 'COMPLETED' | 'MAIN' | 'BOOKMARKED';

const BOOKMARKS_KEY = 'griddeck_quest_bookmarks';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface QuestLineSummary {
  lineId: string;
  title: string;
  enTitle?: string;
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
  enTitle?: string;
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

interface QuestSearchHit {
  questId: string;
  title: string;
  enTitle?: string;
  iconKey: string;
  lineId: string;
  lineTitle: string;
  status: QuestStatus;
  isMain: boolean;
}

interface QuestLinkRef {
  questId: string;
  title: string;
  status: QuestStatus;
  lineId?: string;
  lineTitle?: string;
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
  craftableInAe: boolean;
  oreDict?: string;
  consume?: boolean;
}

interface QuestTaskDetail {
  taskIndex: number;
  type: string;
  title: string;
  completed: boolean;
  isCheckbox: boolean;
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
  type: string;
  title: string;
  isChoice: boolean;
  canClaimToAe: boolean;
  reason?: string;
  items: QuestRewardItem[];
  choices: QuestRewardItem[];
}

interface SelectedRewardChoice {
  index: number;
  optionId: string;
  displayName: string;
}

function rewardChoiceOptionId(opt: QuestRewardItem): string {
  const key = opt.key.trim();
  if (key) {
    return `${key}|${opt.stackType || 'item'}|${opt.count}|${opt.unit || ''}`;
  }
  return `name:${opt.displayName.trim()}|${opt.count}|${opt.unit || ''}`;
}

function reconcileChoiceSelections(
  prevQuestId: string,
  prevMap: Record<number, SelectedRewardChoice>,
  prevInvalidGroups: Record<number, boolean>,
  nextDetail: QuestDetailData
): {
  selections: Record<number, SelectedRewardChoice>;
  invalidGroups: Record<number, boolean>;
} {
  const sameQuest = Boolean(prevQuestId && prevQuestId === nextDetail.questId);
  const selections: Record<number, SelectedRewardChoice> = {};
  const invalidGroups: Record<number, boolean> = {};

  for (const rw of nextDetail.rewards) {
    if (!rw.isChoice || rw.choices.length === 0) continue;
    if (!sameQuest) {
      const first = rw.choices[0];
      selections[rw.rewardIndex] = {
        index: 0,
        optionId: rewardChoiceOptionId(first),
        displayName: first.displayName
      };
      continue;
    }

    const prev = prevMap[rw.rewardIndex];
    if (!prev) {
      if (prevInvalidGroups[rw.rewardIndex]) {
        invalidGroups[rw.rewardIndex] = true;
      } else {
        const first = rw.choices[0];
        selections[rw.rewardIndex] = {
          index: 0,
          optionId: rewardChoiceOptionId(first),
          displayName: first.displayName
        };
      }
      continue;
    }

    const matchingIndices: number[] = [];
    for (let i = 0; i < rw.choices.length; i++) {
      if (rewardChoiceOptionId(rw.choices[i]) === prev.optionId) {
        matchingIndices.push(i);
      }
    }
    if (matchingIndices.length === 1) {
      const idx = matchingIndices[0];
      const opt = rw.choices[idx];
      selections[rw.rewardIndex] = {
        index: idx,
        optionId: rewardChoiceOptionId(opt),
        displayName: opt.displayName
      };
    } else if (
      matchingIndices.length > 1 &&
      prev.index >= 0 &&
      prev.index < rw.choices.length &&
      rewardChoiceOptionId(rw.choices[prev.index]) === prev.optionId
    ) {
      const opt = rw.choices[prev.index];
      selections[rw.rewardIndex] = {
        index: prev.index,
        optionId: rewardChoiceOptionId(opt),
        displayName: opt.displayName
      };
    } else {
      invalidGroups[rw.rewardIndex] = true;
    }
  }

  return { selections, invalidGroups };
}

interface QuestDetailData {
  questId: string;
  title: string;
  enTitle?: string;
  description: string;
  iconKey: string;
  isMain: boolean;
  status: QuestStatus;
  repeatable: boolean;
  partyName?: string;
  prereqs: QuestLinkRef[];
  dependents: QuestLinkRef[];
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

function stripMcCodes(text: string): string {
  return (text || '')
    .replace(/§[0-9a-fk-or]/gi, '')
    .replace(/\[\/?(note|warn|url(?:=[^\]]+)?)\]/gi, '')
    .replace(/%n/g, ' ')
    .trim();
}

// Pure Preact VNode parser for Minecraft § formatting codes (zero dangerouslySetInnerHTML)
function renderMcInline(segment: string, keyPrefix: string): VNode[] {
  const parts: Array<{
    text: string;
    color?: string;
    bold?: boolean;
    italic?: boolean;
    underline?: boolean;
    strike?: boolean;
  }> = [];
  let curColor: string | undefined;
  let bold = false;
  let italic = false;
  let underline = false;
  let strike = false;
  let buf = '';

  for (let i = 0; i < segment.length; i++) {
    if (segment[i] === '§' && i + 1 < segment.length) {
      if (buf) {
        parts.push({ text: buf, color: curColor, bold, italic, underline, strike });
        buf = '';
      }
      const code = segment[i + 1].toLowerCase();
      if (MC_COLORS[code]) {
        curColor = MC_COLORS[code];
      } else if (code === 'l') {
        bold = true;
      } else if (code === 'o') {
        italic = true;
      } else if (code === 'n') {
        underline = true;
      } else if (code === 'm') {
        strike = true;
      } else if (code === 'r') {
        curColor = undefined;
        bold = false;
        italic = false;
        underline = false;
        strike = false;
      }
      i++;
    } else {
      buf += segment[i];
    }
  }
  if (buf) {
    parts.push({ text: buf, color: curColor, bold, italic, underline, strike });
  }

  return parts.map((p, idx) => {
    const decs: string[] = [];
    if (p.underline) decs.push('underline');
    if (p.strike) decs.push('line-through');
    const styleStr = [
      p.color ? `color:${p.color}` : '',
      p.bold ? 'font-weight:700' : '',
      p.italic ? 'font-style:italic' : '',
      decs.length > 0 ? `text-decoration:${decs.join(' ')}` : ''
    ]
      .filter(Boolean)
      .join(';');
    return (
      <span key={`${keyPrefix}-${idx}`} style={styleStr || undefined}>
        {p.text}
      </span>
    );
  });
}

// Parse inline [url]...[/url] and [url=https://...]label[/url] inside a single line
function renderBqLine(line: string, lineKey: string): VNode {
  if (!line) {
    return (
      <div key={lineKey} style="min-height:1.15em">
        {'\u00A0'}
      </div>
    );
  }
  const nodes: VNode[] = [];
  const urlRe = /\[url(?:=([^\]]+))?\]([\s\S]*?)\[\/url\]/gi;
  let lastIdx = 0;
  let match: RegExpExecArray | null;
  let chunkIdx = 0;

  while ((match = urlRe.exec(line)) !== null) {
    if (match.index > lastIdx) {
      nodes.push(...renderMcInline(line.slice(lastIdx, match.index), `${lineKey}-t${chunkIdx++}`));
    }
    const rawHref = (match[1] || match[2] || '').replace(/§[0-9a-fk-or]/gi, '').trim();
    const rawLabel = (match[2] || rawHref).trim();
    const isSafeHttp = /^https?:\/\//i.test(rawHref);
    if (isSafeHttp) {
      nodes.push(
        <a
          key={`${lineKey}-u${chunkIdx++}`}
          href={rawHref}
          target="_blank"
          rel="noopener noreferrer"
          style="color:var(--cyan);text-decoration:underline;word-break:break-all"
        >
          {renderMcInline(rawLabel, `${lineKey}-ul${chunkIdx}`)}
        </a>
      );
    } else {
      nodes.push(
        <span key={`${lineKey}-u${chunkIdx++}`} style="color:var(--cyan);text-decoration:underline">
          {renderMcInline(rawLabel, `${lineKey}-ul${chunkIdx}`)}
        </span>
      );
    }
    lastIdx = urlRe.lastIndex;
  }

  if (lastIdx < line.length) {
    nodes.push(...renderMcInline(line.slice(lastIdx), `${lineKey}-t${chunkIdx++}`));
  }

  return (
    <div key={lineKey} style="min-height:1.25em;word-break:break-word">
      {nodes}
    </div>
  );
}

// Pure Preact VNode BetterQuesting Rich Text Renderer ([note], [warn], [url], %n, § codes)
function renderBqRichText(raw: string, isEn = false): VNode[] {
  const normalized = (raw || '').replace(/\r\n/g, '\n').replace(/%n/g, '\n');
  const out: VNode[] = [];
  const blockRe = /\[(note|warn)\]([\s\S]*?)\[\/\1\]/gi;
  let lastIdx = 0;
  let match: RegExpExecArray | null;
  let blockIdx = 0;

  const pushPlain = (chunk: string, prefix: string) => {
    const lines = chunk.split('\n');
    lines.forEach((ln, li) => {
      // Avoid spurious trailing empty line right before/after a callout block
      if (lines.length > 1 && ln === '' && (li === 0 || li === lines.length - 1)) return;
      out.push(renderBqLine(ln, `${prefix}-l${li}`));
    });
  };

  while ((match = blockRe.exec(normalized)) !== null) {
    if (match.index > lastIdx) {
      pushPlain(normalized.slice(lastIdx, match.index), `p${blockIdx++}`);
    }
    const kind = match[1].toLowerCase();
    const inner = match[2].trim();
    const innerLines = inner.split('\n');
    const curId = `b${blockIdx++}`;
    out.push(
      <div key={curId} class={kind === 'warn' ? 'bq-callout-warn' : 'bq-callout-note'}>
        <div style="font-size:0.85rem;font-weight:700;margin-bottom:2px;opacity:0.9">
          {kind === 'warn' ? (isEn ? '⚠ WARNING' : '⚠ 注意') : isEn ? 'ℹ NOTE' : 'ℹ 提示'}
        </div>
        {innerLines.map((ln, li) => renderBqLine(ln, `${curId}-l${li}`))}
      </div>
    );
    lastIdx = blockRe.lastIndex;
  }

  if (lastIdx < normalized.length) {
    const tail = normalized.slice(lastIdx);
    tail.split('\n').forEach((ln, li) => {
      out.push(renderBqLine(ln, `tail-${blockIdx}-l${li}`));
    });
  }

  return out;
}

function clampSvgLabel(title: string): { text: string; visualLen: number } {
  const maxUnits = 14.5;
  let units = 0;
  let out = '';
  let truncated = false;
  for (let i = 0; i < title.length; i++) {
    const ch = title[i];
    const w = ch.charCodeAt(0) > 255 ? 1.8 : 1.0;
    if (units + w > maxUnits) {
      truncated = true;
      break;
    }
    units += w;
    out += ch;
  }
  return {
    text: truncated ? `${out}…` : out,
    visualLen: truncated ? units + 1.2 : units
  };
}

function taskTypeLabel(rawType: string, isEn: boolean): string {
  const s = (rawType || '').toLowerCase();
  if (s.includes('checkbox')) return isEn ? 'Checkbox' : '勾选确认';
  if (s.includes('retrieval')) return isEn ? 'Retrieval' : '物品提交';
  if (s.includes('fluid')) return isEn ? 'Fluid' : '流体提交';
  if (s.includes('crafting')) return isEn ? 'Crafting' : '合成制作';
  if (s.includes('hunt')) return isEn ? 'Hunt' : '击杀目标';
  if (s.includes('location')) return isEn ? 'Location' : '探索到达';
  if (s.includes('meeting')) return isEn ? 'Meeting' : '遇见实体';
  if (s.includes('block_break')) return isEn ? 'Break Block' : '挖掘方块';
  if (s.includes('interact')) return isEn ? 'Interact' : '交互目标';
  if (s.includes('xp')) return isEn ? 'XP' : '经验提交';
  if (s.includes('trigger')) return isEn ? 'Trigger' : '触发条件';
  if (s.includes('optional')) return isEn ? 'Optional' : '可选任务';
  const stripped = rawType.includes(':') ? rawType.slice(rawType.indexOf(':') + 1) : rawType;
  return stripped || (isEn ? 'Task' : '任务项');
}

function normalizeStatus(raw: unknown): QuestStatus {
  const s = asStr(raw, 'LOCKED').toUpperCase().trim();
  if (s === 'COMPLETED' || s === 'COMPLETE' || s === 'CLAIMED' || s === 'DONE') return 'COMPLETED';
  if (s === 'UNCLAIMED' || s === 'CLAIMABLE' || s === 'PENDING_CLAIM' || s === 'READY_TO_CLAIM') return 'UNCLAIMED';
  if (s === 'UNLOCKED' || s === 'AVAILABLE' || s === 'ACTIVE' || s === 'IN_PROGRESS') return 'UNLOCKED';
  return 'LOCKED';
}

function statusMeta(
  status: QuestStatus,
  isEn: boolean
): {
  label: string;
  stroke: string;
  fill: string;
  border: string;
  badgeClass: string;
  textColor: string;
  svgTextColor: string;
} {
  switch (status) {
    case 'COMPLETED':
      return {
        label: isEn ? 'Completed' : '已完成',
        stroke: '#3dd68c',
        fill: 'rgba(61, 214, 140, 0.22)',
        border: 'rgba(61, 214, 140, 0.55)',
        badgeClass: 'b-ok',
        textColor: 'var(--green)',
        svgTextColor: '#3dd68c'
      };
    case 'UNCLAIMED':
      return {
        label: isEn ? 'Unclaimed' : '待领奖',
        stroke: '#facc15',
        fill: 'rgba(250, 204, 21, 0.25)',
        border: 'rgba(250, 204, 21, 0.65)',
        badgeClass: 'b-warn',
        textColor: '#facc15',
        svgTextColor: '#facc15'
      };
    case 'UNLOCKED':
      return {
        label: isEn ? 'Unlocked' : '可提交',
        stroke: '#38bdf8',
        fill: 'rgba(56, 189, 248, 0.18)',
        border: 'rgba(56, 189, 248, 0.55)',
        badgeClass: 'b-info',
        textColor: 'var(--cyan)',
        svgTextColor: '#38bdf8'
      };
    default:
      return {
        label: isEn ? 'Locked' : '未解锁',
        stroke: '#495264',
        fill: '#2a303c',
        border: 'var(--border-strong)',
        badgeClass: '',
        textColor: 'var(--muted)',
        svgTextColor: '#939eae'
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
        enTitle: stripMcCodes(asStr(r.enTitle ?? r.enName, '')) || undefined,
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
    const prereqIds = asArr(r.prereqIds ?? r.prerequisites ?? r.prereqs)
      .map((x) => {
        if (typeof x === 'object' && x !== null) return asStr(asRec(x).questId ?? asRec(x).id);
        return asStr(x);
      })
      .filter(Boolean);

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
      enTitle: stripMcCodes(asStr(r.enTitle ?? r.enName, '')) || undefined,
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

  const ghostCountPerParent = new Map<string, number>();
  for (const pe of pendingExternals) {
    const eid = asStr(pe.ext.questId ?? pe.ext.id);
    if (!eid || nodeMap.has(eid)) continue;
    const parent = nodeMap.get(pe.parentId);
    const idx = ghostCountPerParent.get(pe.parentId) || 0;
    ghostCountPerParent.set(pe.parentId, idx + 1);
    const px = parent ? parent.x - Math.max(42, parent.sizeX + 20) : -60;
    const py = parent
      ? parent.y + (idx === 0 ? 0 : idx % 2 === 1 ? -34 * Math.ceil(idx / 2) : 34 * (idx / 2))
      : idx * 34;
    nodeMap.set(eid, {
      questId: eid,
      title: stripMcCodes(asStr(pe.ext.name ?? pe.ext.title, `#${eid}`)),
      enTitle: stripMcCodes(asStr(pe.ext.enName ?? pe.ext.enTitle, '')) || undefined,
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

function parseLinkList(raw: unknown): QuestLinkRef[] {
  return asArr(raw)
    .map((item) => {
      if (typeof item !== 'object' || item === null) {
        const id = asStr(item);
        return { questId: id, title: `#${id}`, status: 'LOCKED' as QuestStatus };
      }
      const r = asRec(item);
      const qid = asStr(r.questId ?? r.id);
      return {
        questId: qid,
        title: stripMcCodes(asStr(r.title ?? r.name, `#${qid}`)),
        status: normalizeStatus(r.status ?? r.state),
        lineId: asStr(r.sourceLineId ?? r.lineId, '') || undefined,
        lineTitle: stripMcCodes(asStr(r.sourceLineName ?? r.lineTitle ?? r.lineName, '')) || undefined
      };
    })
    .filter((x) => x.questId);
}

function parseDetail(payload: unknown): QuestDetailData {
  const p = asRec(payload);
  const q = p.quest && typeof p.quest === 'object' ? asRec(p.quest) : p;

  const rawPrereqs = asArr(q.prereqDetails ?? p.prereqDetails);
  const prereqs = parseLinkList(rawPrereqs.length > 0 ? rawPrereqs : q.prereqs ?? q.prerequisites ?? p.prereqs);

  const rawDeps = asArr(q.dependents ?? q.dependentDetails ?? p.dependents ?? p.dependentDetails ?? q.unlocks ?? p.unlocks);
  const dependents = parseLinkList(rawDeps);

  const tasks: QuestTaskDetail[] = asArr(q.tasks ?? p.tasks).map((item, idx) => {
    const r = asRec(item);
    const type = asStr(r.type ?? r.taskType ?? r.idName, 'retrieval').toLowerCase();
    const isCheckbox = type.includes('checkbox');
    const taskConsume = typeof r.consume === 'boolean' ? r.consume : undefined;
    const reqs: QuestRequirementItem[] = asArr(r.requirements ?? r.items ?? r.requiredItems ?? r.fluids ?? r.stacks).map((req) => {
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
        craftableInAe: asBool(rr.craftableInAe ?? rr.craftable ?? rr.aeCraftable, false),
        oreDict: asStr(rr.oreDict, '') || undefined,
        consume: typeof rr.consume === 'boolean' ? rr.consume : taskConsume
      };
    });

    const isItemOrFluid = type.includes('retrieval') || type.includes('fluid') || type.includes('item') || reqs.length > 0;
    const completed = asBool(r.completed ?? r.complete ?? r.done, false);
    const canSubmitFromAe = asBool(
      r.submittable ?? r.canSubmitFromAe ?? r.submittableFromAe ?? r.canSubmit,
      !completed && (isCheckbox || (isItemOrFluid && reqs.length > 0))
    );

    return {
      taskIndex: asNum(r.taskIndex ?? r.index, idx),
      type,
      title: stripMcCodes(asStr(r.title ?? r.name ?? r.label, isCheckbox ? 'Checkbox' : `${type} #${idx + 1}`)),
      completed,
      isCheckbox,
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
    enTitle: stripMcCodes(asStr(q.enTitle ?? q.enName ?? p.enTitle ?? p.enName, '')) || undefined,
    description: asStr(q.description ?? q.desc ?? p.description, ''),
    iconKey: asStr(q.iconKey ?? q.icon ?? p.iconKey, ''),
    isMain: asBool(q.isMain ?? q.main ?? p.isMain, false),
    status,
    repeatable: asBool(q.repeatable ?? q.isRepeatable, false),
    partyName: asStr(p.partyName ?? q.partyName, '') || undefined,
    prereqs,
    dependents,
    tasks,
    rewards,
    canClaimToAe,
    claimBlockReason,
    canSubmitAny: asBool(q.canSubmit ?? p.canSubmit, tasks.some((t) => t.canSubmitFromAe && !t.completed))
  };
}

function loadBookmarks(): Set<string> {
  try {
    const raw = localStorage.getItem(BOOKMARKS_KEY);
    const parsed = raw ? JSON.parse(raw) : [];
    return new Set(Array.isArray(parsed) ? parsed.map(String) : []);
  } catch {
    return new Set();
  }
}

export default function QuestbookPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onNavigate,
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

  // Global cross-chapter quest search
  const [globalQuery, setGlobalQuery] = useState('');
  const [globalResults, setGlobalResults] = useState<QuestSearchHit[]>([]);
  const [globalSearching, setGlobalSearching] = useState(false);
  const [globalDropOpen, setGlobalDropOpen] = useState(false);
  const searchWrapRef = useRef<HTMLDivElement | null>(null);

  // Quick filters & Bookmarks
  const [quickFilter, setQuickFilter] = useState<QuickFilter>('ALL');
  const [bookmarks, setBookmarks] = useState<Set<string>>(() => loadBookmarks());

  // Center roadmap graph
  const [nodes, setNodes] = useState<QuestGraphNode[]>([]);
  const [edges, setEdges] = useState<QuestGraphEdge[]>([]);
  const [loadingGraph, setLoadingGraph] = useState(false);
  const [hideCompleted, setHideCompleted] = useState(false);
  const [forceAllLabels, setForceAllLabels] = useState(false);
  const [descExpanded, setDescExpanded] = useState(false);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [drawerQuery, setDrawerQuery] = useState('');
  const [drawerStatus, setDrawerStatus] = useState<string>('ALL');

  // Pan / zoom transform in SVG coordinates
  const [cam, setCam] = useState({ tx: 80, ty: 80, scale: 1.5 });
  const svgRef = useRef<SVGSVGElement | null>(null);
  const pendingFocusQuestRef = useRef<string | null>(null);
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
  const [tooltipPos, setTooltipPos] = useState({ x: 0, y: 0 });

  // Right fixed detail sidebar
  const [selectedQuestId, setSelectedQuestId] = useState('');
  const [detail, setDetail] = useState<QuestDetailData | null>(null);
  const [detailContext, setDetailContext] = useState<{ questId: string; bridgeId: string } | null>(null);
  const [detailError, setDetailError] = useState('');
  const [loadingDetail, setLoadingDetail] = useState(false);
  const [chainPrereqs, setChainPrereqs] = useState(false);
  const [choiceSelectionQuestId, setChoiceSelectionQuestId] = useState('');
  const [choiceSelections, setChoiceSelections] = useState<Record<number, SelectedRewardChoice>>({});
  const [invalidChoiceGroups, setInvalidChoiceGroups] = useState<Record<number, boolean>>({});
  const choiceStateRef = useRef<{
    questId: string;
    selections: Record<number, SelectedRewardChoice>;
    invalidGroups: Record<number, boolean>;
  }>({ questId: '', selections: {}, invalidGroups: {} });
  choiceStateRef.current = {
    questId: choiceSelectionQuestId,
    selections: choiceSelections,
    invalidGroups: invalidChoiceGroups
  };
  const [submittingTask, setSubmittingTask] = useState<number | null>(null);
  const [claiming, setClaiming] = useState(false);
  const [claimingAll, setClaimingAll] = useState(false);

  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  // Live refs for WebSocket `lang.updated` handler & request sequence guards
  const bridgeIdRef = useRef(bridgeId);
  const activeLineIdRef = useRef(activeLineId);
  const selectedQuestIdRef = useRef(selectedQuestId);
  const graphReqSeqRef = useRef(0);
  const detailReqSeqRef = useRef(0);
  bridgeIdRef.current = bridgeId;
  activeLineIdRef.current = activeLineId;
  selectedQuestIdRef.current = selectedQuestId;

  function toggleBookmark(questId: string) {
    setBookmarks((prev) => {
      const next = new Set(prev);
      if (next.has(questId)) next.delete(questId);
      else next.add(questId);
      try {
        localStorage.setItem(BOOKMARKS_KEY, JSON.stringify(Array.from(next)));
      } catch {
        // ignore storage quota errors
      }
      return next;
    });
  }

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
      // AE network optional for read-only browsing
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
    const seq = ++graphReqSeqRef.current;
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
      if (seq !== graphReqSeqRef.current) return;
      const g = parseGraph(res.payload);
      setNodes(g.nodes);
      setEdges(g.edges);
      setErr('');

      const pendingId = pendingFocusQuestRef.current;
      if (pendingId) {
        const hit = g.nodes.find((n) => n.questId === pendingId);
        pendingFocusQuestRef.current = null;
        if (hit) {
          setSelectedQuestId(hit.questId);
          window.requestAnimationFrame(() => focusNodeInCanvas(hit));
          return;
        }
      }
      if (autoFit) {
        window.requestAnimationFrame(() => fitViewForNodes(g.nodes));
      }
    } catch (e) {
      if (seq === graphReqSeqRef.current) {
        setErr((e as Error).message);
      }
    } finally {
      if (seq === graphReqSeqRef.current) {
        setLoadingGraph(false);
      }
    }
  }

  async function loadDetail(questId: string, targetBridge = bridgeId) {
    const seq = ++detailReqSeqRef.current;
    const normalizedBridge = targetBridge || '';
    if (!questId) {
      setDetail(null);
      setDetailContext(null);
      setDetailError('');
      setChoiceSelectionQuestId('');
      setChoiceSelections({});
      setInvalidChoiceGroups({});
      return;
    }
    setLoadingDetail(true);
    setDetailContext(null);
    setDetailError('');
    try {
      const res = await socket.request(
        'ext.quest.detail',
        { payload: { questId, bridgeId: normalizedBridge || undefined } },
        10000
      );
      if (seq !== detailReqSeqRef.current) return;
      const parsed = parseDetail(res.payload);
      const prevChoice = choiceStateRef.current;
      const reconciled = reconcileChoiceSelections(
        prevChoice.questId,
        prevChoice.selections,
        prevChoice.invalidGroups,
        parsed
      );
      setDetail(parsed);
      setDetailContext({ questId: parsed.questId, bridgeId: normalizedBridge });
      setDetailError('');
      setChoiceSelectionQuestId(parsed.questId);
      setChoiceSelections(reconciled.selections);
      setInvalidChoiceGroups(reconciled.invalidGroups);
    } catch (e) {
      if (seq === detailReqSeqRef.current) {
        const msg = (e as Error).message || String(e);
        setDetailContext(null);
        setDetailError(msg);
        setErr(msg);
      }
    } finally {
      if (seq === detailReqSeqRef.current) {
        setLoadingDetail(false);
      }
    }
  }

  useEffect(() => {
    loadNetworks();
    loadLines();
  }, []);

  // Live `lang.updated` auto-refresh (debounced 700ms)
  useEffect(() => {
    let timer: number | null = null;
    const off = socket.onText((msg) => {
      if (msg.type === 'lang.updated') {
        if (timer !== null) window.clearTimeout(timer);
        timer = window.setTimeout(() => {
          timer = null;
          const b = bridgeIdRef.current;
          loadLines(b);
          if (activeLineIdRef.current) loadGraph(activeLineIdRef.current, b, false);
          if (selectedQuestIdRef.current) loadDetail(selectedQuestIdRef.current, b);
        }, 700);
      }
    });
    return () => {
      off();
      if (timer !== null) window.clearTimeout(timer);
    };
  }, []);

  // Close global search dropdown on outside click
  useEffect(() => {
    const onDocDown = (e: MouseEvent) => {
      if (searchWrapRef.current && !searchWrapRef.current.contains(e.target as Node)) {
        setGlobalDropOpen(false);
      }
    };
    document.addEventListener('mousedown', onDocDown);
    return () => document.removeEventListener('mousedown', onDocDown);
  }, []);

  // Global cross-chapter debounced search via `ext.quest.search`
  useEffect(() => {
    const q = globalQuery.trim();
    if (!q) {
      setGlobalResults([]);
      setGlobalSearching(false);
      return;
    }
    let alive = true;
    setGlobalSearching(true);
    const timer = window.setTimeout(async () => {
      try {
        const stateParam =
          quickFilter === 'UNLOCKED' || quickFilter === 'UNCLAIMED' || quickFilter === 'COMPLETED'
            ? quickFilter
            : '';
        const res = await socket.request(
          'ext.quest.search',
          {
            payload: {
              query: q,
              state: stateParam,
              mainOnly: quickFilter === 'MAIN',
              limit: 40,
              bridgeId: bridgeId || undefined
            }
          },
          8000
        );
        if (!alive) return;
        const p = asRec(res.payload);
        const raw = asArr(p.results ?? p.quests ?? p.items);
        const parsed: QuestSearchHit[] = raw
          .map((item) => {
            const r = asRec(item);
            const qid = asStr(r.questId ?? r.id);
            if (!qid) return null;
            return {
              questId: qid,
              title: stripMcCodes(asStr(r.title ?? r.name, `#${qid}`)),
              enTitle: stripMcCodes(asStr(r.enTitle ?? r.enName, '')) || undefined,
              iconKey: asStr(r.iconKey ?? r.icon, ''),
              lineId: asStr(r.lineId ?? r.sourceLineId ?? r.chapterId, ''),
              lineTitle: stripMcCodes(asStr(r.lineTitle ?? r.lineName ?? r.chapterTitle ?? r.sourceLineName, '')),
              status: normalizeStatus(r.state ?? r.status),
              isMain: asBool(r.isMain ?? r.main, false)
            } as QuestSearchHit;
          })
          .filter((x): x is QuestSearchHit => x !== null);
        setGlobalResults(parsed);
        setGlobalDropOpen(true);
      } catch {
        if (!alive) return;
        // Fallback: search loaded nodes in current chapter
        const localHits: QuestSearchHit[] = nodes
          .filter((n) => !n.isExternal && matchesSearch(q, n.title, n.enTitle, n.questId))
          .slice(0, 25)
          .map((n) => ({
            questId: n.questId,
            title: n.title,
            enTitle: n.enTitle,
            iconKey: n.iconKey,
            lineId: activeLineId,
            lineTitle: lines.find((l) => l.lineId === activeLineId)?.title || '',
            status: n.status,
            isMain: n.isMain
          }));
        setGlobalResults(localHits);
        setGlobalDropOpen(true);
      } finally {
        if (alive) setGlobalSearching(false);
      }
    }, 250);

    return () => {
      alive = false;
      window.clearTimeout(timer);
    };
  }, [globalQuery, quickFilter, bridgeId]);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  useEffect(() => {
    if (activeLineId) {
      setDescExpanded(false);
      loadGraph(activeLineId, bridgeId, true);
    }
  }, [activeLineId]);

  useEffect(() => {
    if (selectedQuestId) {
      if (choiceStateRef.current.questId && choiceStateRef.current.questId !== selectedQuestId) {
        setDetail(null);
        setChoiceSelectionQuestId('');
        setChoiceSelections({});
        setInvalidChoiceGroups({});
      }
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

  function navigateToQuest(questId: string, targetLineId?: string) {
    if (!questId) return;
    setGlobalDropOpen(false);
    if (targetLineId && targetLineId !== activeLineId) {
      pendingFocusQuestRef.current = questId;
      setSelectedQuestId(questId);
      setActiveLineId(targetLineId);
      return;
    }
    setSelectedQuestId(questId);
    const localNode = nodes.find((n) => n.questId === questId);
    if (localNode) {
      focusNodeInCanvas(localNode);
    }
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
      navigateToQuest(node.questId, node.sourceLineId);
      return;
    }
    setSelectedQuestId(node.questId);
  }

  const isDetailActionable = Boolean(
    detail &&
      !loadingDetail &&
      !detailError &&
      detailContext !== null &&
      detail.questId === selectedQuestId &&
      detailContext.questId === selectedQuestId &&
      detailContext.bridgeId === (bridgeId || '')
  );

  async function handleSubmitTask(taskIndex: number, isCheckbox = false) {
    if (!canMutate || !isDetailActionable || !detail || submittingTask !== null) return;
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
            bridgeId: isCheckbox ? undefined : bridgeId || undefined
          }
        },
        15000
      );
      const p = asRec(res.payload);
      setNotice(
        asStr(
          p.message,
          isCheckbox
            ? isEn
              ? `Checked off task #${taskIndex + 1}!`
              : `已勾选完成任务 #${taskIndex + 1}！`
            : isEn
              ? `Submitted task #${taskIndex + 1} from AE network.`
              : `已从 AE 网络提交任务 #${taskIndex + 1}。`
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

  const hasMissingChoiceSelection = Boolean(
    detail &&
      detail.rewards.some((rw) => {
        if (!rw.isChoice || rw.choices.length === 0) return false;
        const picked = choiceSelections[rw.rewardIndex];
        return !picked || picked.index < 0 || picked.index >= rw.choices.length;
      })
  );

  async function handleClaimToAe() {
    if (
      !canMutate ||
      !isDetailActionable ||
      !detail ||
      !detail.canClaimToAe ||
      hasMissingChoiceSelection ||
      claiming
    ) {
      return;
    }
    setClaiming(true);
    setErr('');
    try {
      const choicesPayload: Record<string, number> = {};
      for (const rw of detail.rewards) {
        if (!rw.isChoice || rw.choices.length === 0) continue;
        const picked = choiceSelections[rw.rewardIndex];
        if (!picked || picked.index < 0 || picked.index >= rw.choices.length) {
          setErr(isEn ? 'Please re-select an available choice reward.' : '请先重新选择有效的多选一奖励。');
          return;
        }
        choicesPayload[String(rw.rewardIndex)] = picked.index;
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

  async function handleClaimAll(targetLineId?: string) {
    if (!canMutate || claimingAll) return;
    setClaimingAll(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.quest.claim.all',
        {
          payload: {
            bridgeId: bridgeId || undefined,
            lineId: targetLineId || undefined
          }
        },
        30000
      );
      const p = asRec(res.payload);
      const claimed = asNum(p.claimedCount ?? p.claimed ?? p.count, 0);
      const skippedChoice = asNum(p.skippedChoiceCount ?? p.skippedChoice ?? p.choiceSkipped, 0);
      const skippedOther = asNum(p.skippedNonItemCount ?? p.skippedOther ?? p.skipped, 0);
      const msg = asStr(p.message, '');
      if (msg) {
        setNotice(msg);
      } else {
        const parts: string[] = [
          isEn ? `Claimed ${claimed} quest rewards into AE` : `已一键领取 ${claimed} 项奖励入 AE`
        ];
        if (skippedChoice > 0) {
          parts.push(isEn ? `skipped ${skippedChoice} choice reward(s)` : `跳过 ${skippedChoice} 项多选一奖励`);
        }
        if (skippedOther > 0) {
          parts.push(isEn ? `skipped ${skippedOther} non-item reward(s)` : `跳过 ${skippedOther} 项非物品奖励`);
        }
        setNotice(parts.join('；'));
      }
      await Promise.all([
        loadLines(bridgeId),
        activeLineId ? loadGraph(activeLineId, bridgeId, false) : Promise.resolve(),
        selectedQuestId ? loadDetail(selectedQuestId, bridgeId) : Promise.resolve()
      ]);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setClaimingAll(false);
    }
  }

  function jumpToNei(
    mode: 'output' | 'input',
    item: { key: string; displayName: string; iconKey: string; stackType: string }
  ) {
    try {
      sessionStorage.setItem(
        'griddeck_recipe_jump',
        JSON.stringify({
          mode,
          itemKey: item.key,
          query: item.displayName,
          label: item.displayName,
          iconKey: item.iconKey,
          isFluid: item.stackType === 'fluid'
        })
      );
    } catch {
      // ignore
    }
    onNavigate?.('recipes');
  }

  function jumpToAeOrder(req: QuestRequirementItem) {
    try {
      sessionStorage.setItem('griddeck_ae_order_search', req.displayName);
    } catch {
      // ignore
    }
    onNavigate?.('ordering', {
      stackFilter: req.stackType === 'fluid' ? 'fluid' : 'all',
      craftableOnly: req.craftableInAe
    });
  }

  function matchesQuickFilter(node: QuestGraphNode): boolean {
    if (quickFilter === 'ALL') return true;
    if (quickFilter === 'MAIN') return node.isMain;
    if (quickFilter === 'BOOKMARKED') return bookmarks.has(node.questId);
    return node.status === quickFilter;
  }

  // Visible nodes & quick lookup maps
  const visibleNodes = useMemo(
    () => (hideCompleted ? nodes.filter((n) => n.status !== 'COMPLETED' || n.questId === selectedQuestId) : nodes),
    [nodes, hideCompleted, selectedQuestId]
  );

  // Paint hovered/selected nodes last so their rings & labels sit on top
  const orderedSvgNodes = useMemo(() => {
    return [...visibleNodes].sort((a, b) => {
      const wa = a.questId === hoveredId ? 3 : a.questId === selectedQuestId ? 2 : bookmarks.has(a.questId) ? 1 : 0;
      const wb = b.questId === hoveredId ? 3 : b.questId === selectedQuestId ? 2 : bookmarks.has(b.questId) ? 1 : 0;
      return wa - wb;
    });
  }, [visibleNodes, hoveredId, selectedQuestId, bookmarks]);

  const visibleNodeMap = useMemo(() => {
    const m = new Map<string, QuestGraphNode>();
    for (const n of visibleNodes) m.set(n.questId, n);
    return m;
  }, [visibleNodes]);

  const visibleEdges = useMemo(
    () => edges.filter((e) => visibleNodeMap.has(e.from) && visibleNodeMap.has(e.to)),
    [edges, visibleNodeMap]
  );

  // Synthesize dependents from current chapter edges if backend didn't populate them
  const resolvedDependents = useMemo<QuestLinkRef[]>(() => {
    if (!detail) return [];
    if (detail.dependents.length > 0) return detail.dependents;
    const out: QuestLinkRef[] = [];
    const seen = new Set<string>();
    for (const e of edges) {
      if (e.from !== detail.questId || seen.has(e.to)) continue;
      seen.add(e.to);
      const target = nodes.find((n) => n.questId === e.to);
      if (target) {
        out.push({
          questId: target.questId,
          title: target.title,
          status: target.status,
          lineId: target.sourceLineId || activeLineId,
          lineTitle: target.sourceLineTitle
        });
      }
    }
    return out;
  }, [detail, edges, nodes, activeLineId]);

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
    return lines.filter((l) => matchesSearch(q, l.title, l.enTitle, l.description, l.lineId));
  }, [lines, lineQuery]);

  const drawerQuests = useMemo(() => {
    return nodes.filter((n) => {
      if (n.isExternal) return false;
      if (drawerStatus !== 'ALL' && n.status !== drawerStatus) return false;
      if (!matchesQuickFilter(n)) return false;
      if (drawerQuery.trim() && !matchesSearch(drawerQuery, n.title, n.enTitle, n.questId)) return false;
      return true;
    });
  }, [nodes, drawerQuery, drawerStatus, quickFilter, bookmarks]);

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
  const activeDescPlain = activeLine?.description ? stripMcCodes(activeLine.description) : '';

  return (
    <div style="width:100%;max-width:100%;min-width:0;overflow-x:hidden;box-sizing:border-box">
      {/* Page Banner + Claim All + AE Selector */}
      <div class="gd-page-banner" style="flex-wrap:wrap;gap:10px">
        <div style="flex:1 1 320px;min-width:0">
          <div class="gd-page-title" style="flex-wrap:wrap">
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
                ★ {totals.unclaimed} {isEn ? 'unclaimed' : '待领奖'}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Full BetterQuesting roadmap: cross-chapter search, one-click Claim All, BQ rich lore, live AE2 stock & NEI recipe jump.'
              : '仿游戏内 BetterQuesting 完整体验：全章跨页搜索、一键领取全部奖励、BQ 富文本说明、AE2 实时库存与 NEI 配方直达。'}
          </div>
        </div>

        <div style="display:flex;flex-wrap:wrap;align-items:center;gap:6px;max-width:100%">
          {!isGuest && (
            <button
              class={`btn ${totals.unclaimed > 0 ? 'accent' : ''}`}
              disabled={!canMutate || claimingAll || totals.unclaimed === 0}
              onClick={() => handleClaimAll()}
            >
              {claimingAll
                ? isEn
                  ? 'Claiming All…'
                  : '批量领奖中…'
                : isEn
                  ? `Claim All (${totals.unclaimed})`
                  : `一键领取全部奖励 (${totals.unclaimed})`}
            </button>
          )}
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
            class="btn"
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

      {/* Global Cross-Chapter Search & Status Filter Strip */}
      <div class="card" style="padding:10px 12px;margin-bottom:12px">
        <div style="display:flex;flex-wrap:wrap;align-items:center;gap:8px;width:100%">
          {/* Global Search with Floating Results Dropdown */}
          <div ref={searchWrapRef} style="position:relative;flex:1 1 280px;min-width:0">
            <div style="display:flex;align-items:center;gap:6px">
              <input
                type="text"
                style="flex:1;min-width:0;width:100%;padding:6px 10px;font-size:0.95rem"
                placeholder={
                  isEn
                    ? `Search all ${lines.length || 49} chapters (CN / EN / Pinyin)…`
                    : `搜索全部 ${lines.length || 49} 章任务（中/英/拼音）…`
                }
                value={globalQuery}
                onFocus={() => {
                  if (globalQuery.trim()) setGlobalDropOpen(true);
                }}
                onInput={(e) => setGlobalQuery((e.target as HTMLInputElement).value)}
                onCompositionEnd={(e) => setGlobalQuery((e.target as HTMLInputElement).value)}
                onKeyDown={(e) => {
                  if (e.key === 'Escape') setGlobalDropOpen(false);
                }}
              />
              {globalQuery && (
                <button
                  class="btn btn-xs"
                  onClick={() => {
                    setGlobalQuery('');
                    setGlobalResults([]);
                    setGlobalDropOpen(false);
                  }}
                >
                  ✕
                </button>
              )}
            </div>

            {globalDropOpen && globalQuery.trim() && (
              <div class="bq-search-dropdown">
                <div class="row" style="justify-content:space-between;padding:2px 6px 5px;border-bottom:1px solid var(--border)">
                  <span class="muted" style="font-size:0.85rem">
                    {globalSearching
                      ? isEn
                        ? 'Searching across all chapters…'
                        : '正在全章搜索…'
                      : isEn
                        ? `${globalResults.length} matching quest(s)`
                        : `找到 ${globalResults.length} 个跨章任务`}
                  </span>
                  <button class="btn btn-xs" onClick={() => setGlobalDropOpen(false)}>✕</button>
                </div>
                {globalResults.length === 0 && !globalSearching ? (
                  <div class="muted" style="padding:14px;text-align:center;font-size:0.88rem">
                    {isEn ? 'No matching quests found.' : '未找到匹配任务，请尝试其他关键词或拼音首字母。'}
                  </div>
                ) : (
                  globalResults.map((hit) => {
                    const sm = statusMeta(hit.status, isEn);
                    return (
                      <button
                        key={`${hit.lineId}:${hit.questId}`}
                        type="button"
                        class="gd-list-row"
                        style="width:100%;cursor:pointer;text-align:left;color:var(--text);padding:6px 8px"
                        onClick={() => navigateToQuest(hit.questId, hit.lineId)}
                      >
                        <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                          <GameIcon iconKey={hit.iconKey} label={hit.title} size={22} />
                          <div style="min-width:0;flex:1">
                            <div style="font-size:0.92rem;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                              {hit.isMain ? '◆ ' : ''}
                              {hit.title}
                            </div>
                            <div class="row" style="gap:5px;margin-top:2px">
                              {hit.lineTitle && (
                                <span class="badge" style="font-size:0.85rem;padding:0 5px">
                                  {hit.lineTitle}
                                </span>
                              )}
                              {hit.enTitle && hit.enTitle !== hit.title && (
                                <span class="muted" style="font-size:0.85rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:160px">
                                  {hit.enTitle}
                                </span>
                              )}
                            </div>
                          </div>
                        </div>
                        <span class={`badge ${sm.badgeClass}`} style="font-size:0.85rem;flex-shrink:0">
                          {sm.label}
                        </span>
                      </button>
                    );
                  })
                )}
              </div>
            )}
          </div>

          {/* Quick Status Filter Pills */}
          <div style="display:flex;flex-wrap:wrap;align-items:center;gap:5px">
            {(
              [
                { id: 'ALL', zh: '全部', en: 'All' },
                { id: 'UNLOCKED', zh: '可提交', en: 'Open' },
                { id: 'UNCLAIMED', zh: '待领奖', en: 'Claimable' },
                { id: 'COMPLETED', zh: '已完成', en: 'Done' },
                { id: 'MAIN', zh: '仅主线', en: 'Main Only' },
                { id: 'BOOKMARKED', zh: `★ 追踪 (${bookmarks.size})`, en: `★ Tracked (${bookmarks.size})` }
              ] as Array<{ id: QuickFilter; zh: string; en: string }>
            ).map((f) => (
              <button
                key={f.id}
                class={`btn btn-xs ${quickFilter === f.id ? 'active' : ''}`}
                onClick={() => setQuickFilter(f.id)}
              >
                {isEn ? f.en : f.zh}
              </button>
            ))}
          </div>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent);background:var(--panel-alt);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);border-left:3px solid var(--red);background:var(--panel-alt);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:8px">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* 3-Pane BetterQuesting Workspace */}
      <div class="bq-workspace">
        {/* LEFT RAIL: QuestLines */}
        <div class="card" style="margin-bottom:0;padding:11px;display:flex;flex-direction:column;max-height:76vh;min-width:0">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong style="color:var(--accent);font-size:1rem">{isEn ? 'Quest Chapters' : '任务章节'}</strong>
            <span class="muted mono-sm" style="font-size:0.85rem">{lines.length}</span>
          </div>
          <input
            type="text"
            style="width:100%;margin-bottom:8px;padding:6px 8px;font-size:0.92rem"
            placeholder={isEn ? 'Filter chapters…' : '筛选章节（支持拼音）…'}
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
                    style={`width:100%;cursor:pointer;text-align:left;color:var(--text);border-radius:3px;border-left:3px solid ${active ? 'var(--accent)' : allDone ? 'var(--green)' : line.unclaimedCount > 0 ? '#facc15' : 'var(--border)'}`}
                    onClick={() => setActiveLineId(line.lineId)}
                  >
                    <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                      <GameIcon iconKey={line.iconKey} label={line.title} size={22} />
                      <div style="min-width:0;flex:1">
                        <div style="font-size:0.92rem;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                          {line.title}
                        </div>
                        {line.unclaimedCount > 0 && (
                          <div style="font-size:0.85rem;color:var(--amber)">
                            ★ {line.unclaimedCount} {isEn ? 'claimable' : '待领奖'}
                          </div>
                        )}
                      </div>
                    </div>
                    <span
                      class={`gd-pill ${allDone ? 'pill-ok' : line.completedCount > 0 ? 'pill-warn' : ''}`}
                      style={!allDone && line.completedCount === 0 ? 'color:var(--muted);border:1px solid var(--border);font-size:0.85rem;flex-shrink:0' : 'font-size:0.85rem;flex-shrink:0'}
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
          style="margin-bottom:0;padding:10px;display:flex;flex-direction:column;position:relative;overflow:hidden;max-height:76vh;min-width:0"
        >
          {/* Canvas Toolbar */}
          <div class="row" style="justify-content:space-between;margin-bottom:7px;gap:6px">
            <div class="row" style="gap:5px;min-width:0">
              {activeLine?.iconKey && <GameIcon iconKey={activeLine.iconKey} label={activeLine.title} size={20} />}
              <strong style="font-size:1rem;color:var(--text);overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                {activeLine?.title || (isEn ? 'Quest Roadmap' : '任务路线图')}
              </strong>
              <span class="muted mono-sm" style="font-size:0.85rem">
                ({visibleNodes.filter((n) => !n.isExternal).length})
              </span>
              {activeLine && activeLine.unclaimedCount > 0 && canMutate && (
                <button
                  class="btn btn-xs accent"
                  disabled={claimingAll}
                  onClick={() => handleClaimAll(activeLine.lineId)}
                >
                  {isEn ? `Claim Chapter (${activeLine.unclaimedCount})` : `领取本章 (${activeLine.unclaimedCount})`}
                </button>
              )}
            </div>

            <div class="row" style="gap:4px">
              <button class="btn btn-xs" title={isEn ? 'Zoom In' : '放大'} onClick={() => zoomByFactor(1.25)}>
                +
              </button>
              <button class="btn btn-xs" title={isEn ? 'Zoom Out' : '缩小'} onClick={() => zoomByFactor(0.8)}>
                −
              </button>
              <span class="muted mono-sm" style="font-size:0.85rem;min-width:38px;text-align:center">
                {Math.round(cam.scale * 100)}%
              </span>
              <button class="btn btn-xs" onClick={() => fitViewForNodes(visibleNodes)}>
                {isEn ? 'Fit' : '适应窗口'}
              </button>
              <button class={`btn btn-xs ${hideCompleted ? 'active' : ''}`} onClick={() => setHideCompleted((v) => !v)}>
                {isEn ? 'Hide Done' : '隐藏已完成'}
              </button>
              <button
                class={`btn btn-xs ${forceAllLabels ? 'active' : ''}`}
                title={isEn ? 'Smart labels auto-show when zoomed >= 92% or hovered' : '默认缩小时仅显示选中/悬停/追踪标签，放大≥92%自动显示全部'}
                onClick={() => setForceAllLabels((v) => !v)}
              >
                {isEn ? 'All Labels' : '显示全部标签'}
              </button>
              <button class={`btn btn-xs ${drawerOpen ? 'active' : ''}`} onClick={() => setDrawerOpen((v) => !v)}>
                {isEn ? 'List' : '任务抽屉'}
              </button>
            </div>
          </div>

          {/* Collapsible Translated Chapter Description Subtitle */}
          {activeLine && activeDescPlain && (
            <div
              style="background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:6px 10px;margin-bottom:7px;font-size:0.88rem;line-height:1.45"
            >
              <div class="row" style="justify-content:space-between;align-items:flex-start;gap:8px;flex-wrap:nowrap">
                <div style="flex:1;min-width:0;color:var(--muted)">
                  {descExpanded || activeDescPlain.length <= 100 ? (
                    <div style="max-height:110px;overflow-y:auto">{renderBqRichText(activeLine.description, isEn)}</div>
                  ) : (
                    <div style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{activeDescPlain}</div>
                  )}
                </div>
                {activeDescPlain.length > 100 && (
                  <button class="btn btn-xs" style="flex-shrink:0" onClick={() => setDescExpanded((v) => !v)}>
                    {descExpanded ? (isEn ? 'Less' : '收起') : isEn ? 'More' : '展开简介'}
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Interactive SVG Canvas */}
          <div style="flex:1;position:relative;background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;overflow:hidden;min-height:480px">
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
                <pattern id="bqGridPattern" width="24" height="24" patternUnits="userSpaceOnUse">
                  <path d="M 24 0 L 0 0 0 24" fill="none" stroke="rgba(148,163,184,0.09)" stroke-width="1" />
                </pattern>
                <filter id="bqGoldGlow" x="-45%" y="-45%" width="190%" height="190%">
                  <feGaussianBlur stdDeviation="3.2" result="blur" />
                  <feMerge>
                    <feMergeNode in="blur" />
                    <feMergeNode in="SourceGraphic" />
                  </feMerge>
                </filter>
                <marker id="bqArrowBase" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="5" markerHeight="5" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#525c70" />
                </marker>
                <marker id="bqArrowPrereq" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#facc15" />
                </marker>
                <marker id="bqArrowDep" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
                  <path d="M 0 1.5 L 10 5 L 0 8.5 z" fill="#38bdf8" />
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
                  const filterDim = quickFilter !== 'ALL' && !matchesQuickFilter(src) && !matchesQuickFilter(dst);
                  const dimmed = (Boolean(hoveredId) && !isPrereqHi && !isDepHi) || filterDim;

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
                    ? '#facc15'
                    : isDepHi
                      ? '#38bdf8'
                      : src.status === 'COMPLETED' && dst.status !== 'LOCKED'
                        ? 'rgba(61,214,140,0.55)'
                        : 'rgba(115,126,148,0.48)';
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
                      opacity={dimmed ? 0.16 : 0.95}
                      marker-end={markerEnd}
                    />
                  );
                })}

                {/* Quest Nodes (hovered/selected sorted last so they sit cleanly on top) */}
                {orderedSvgNodes.map((node) => {
                  const meta = statusMeta(node.status, isEn);
                  const isSelected = node.questId === selectedQuestId;
                  const isHovered = node.questId === hoveredId;
                  const isBookmarked = bookmarks.has(node.questId);
                  const isRelated = connectedSets.relatedNodes.has(node.questId);
                  const filterMatch = matchesQuickFilter(node);
                  const dimmed = (Boolean(hoveredId) && !isRelated) || (quickFilter !== 'ALL' && !filterMatch && !isSelected);
                  const hw = node.sizeX / 2;
                  const hh = node.sizeY / 2;
                  const iconSz = Math.max(12, Math.min(node.sizeX, node.sizeY) * 0.72);
                  const diamondR = Math.max(hw, hh) * 1.24;

                  // Anti-overlap smart label visibility:
                  // When zoomed out (< 0.92), show labels ONLY for selected/hovered/bookmarked unless user toggles All Labels
                  const showLabel =
                    forceAllLabels || cam.scale >= 0.92 || isSelected || isHovered || isBookmarked;
                  const clamped = showLabel ? clampSvgLabel(node.title) : null;
                  const pillW = clamped ? Math.max(26, clamped.visualLen * 4.5 + 8) : 0;
                  const pillY = hh + (node.isMain ? 7 : 4.5);

                  return (
                    <g
                      key={node.questId}
                      transform={`translate(${node.x}, ${node.y})`}
                      style="cursor:pointer"
                      opacity={dimmed ? 0.2 : node.isExternal ? 0.8 : 1}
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
                            stroke="#facc15"
                            stroke-width="2"
                            opacity="0.9"
                            filter="url(#bqGoldGlow)"
                          />
                        ) : (
                          <rect
                            x={-(hw + 3)}
                            y={-(hh + 3)}
                            width={node.sizeX + 6}
                            height={node.sizeY + 6}
                            rx="4"
                            fill="none"
                            stroke="#facc15"
                            stroke-width="2"
                            opacity="0.9"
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
                            stroke="#e6ebf2"
                            stroke-width="1.6"
                            stroke-dasharray="3 2"
                          />
                        ) : (
                          <rect
                            x={-(hw + 4)}
                            y={-(hh + 4)}
                            width={node.sizeX + 8}
                            height={node.sizeY + 8}
                            rx="4.5"
                            fill="none"
                            stroke="#e6ebf2"
                            stroke-width="1.6"
                            stroke-dasharray="3 2"
                          />
                        )
                      )}

                      {/* Main Quest = Diamond | Normal Quest = Crisp Stone Tile | External = Dashed Ghost */}
                      {node.isMain ? (
                        <polygon
                          points={`0,${-diamondR} ${diamondR},0 0,${diamondR} ${-diamondR},0`}
                          fill={node.isExternal ? 'var(--panel-alt)' : meta.fill}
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
                          rx="3"
                          fill={node.isExternal ? 'var(--panel-alt)' : meta.fill}
                          stroke={isHovered ? '#ffffff' : meta.stroke}
                          stroke-width={isHovered || isSelected ? 2.4 : 1.7}
                          stroke-dasharray={node.isExternal ? '4 2.5' : undefined}
                        />
                      )}

                      {/* Live 32x32 Pixel Quest Icon with `icons.ready` hot-reload */}
                      <SvgGameIcon
                        iconKey={node.iconKey}
                        label={node.title}
                        x={-iconSz / 2}
                        y={-iconSz / 2}
                        size={iconSz}
                        textColor={meta.svgTextColor}
                      />

                      {/* Status corner micro-badge */}
                      {node.status === 'COMPLETED' && !node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="4.8" fill="#0f2e22" stroke="#3dd68c" stroke-width="1.1" />
                          <text y="2.6" text-anchor="middle" fill="#3dd68c" font-size="6.8" font-weight="800">
                            ✓
                          </text>
                        </g>
                      )}
                      {node.status === 'UNCLAIMED' && !node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="5" fill="#422a08" stroke="#facc15" stroke-width="1.1" />
                          <text y="2.8" text-anchor="middle" fill="#fef08a" font-size="7.5" font-weight="900">
                            !
                          </text>
                        </g>
                      )}
                      {node.isExternal && (
                        <g transform={`translate(${hw - 2}, ${-hh + 2})`}>
                          <circle r="4.8" fill="#242933" stroke="#939eae" stroke-width="1" />
                          <text y="2.5" text-anchor="middle" fill="#e6ebf2" font-size="6.5" font-weight="700">
                            ↗
                          </text>
                        </g>
                      )}
                      {isBookmarked && (
                        <g transform={`translate(${-hw + 2}, ${-hh + 2})`}>
                          <circle r="4.6" fill="#422a08" stroke="#facc15" stroke-width="1" />
                          <text y="2.5" text-anchor="middle" fill="#fef08a" font-size="6.8" font-weight="800">
                            ★
                          </text>
                        </g>
                      )}

                      {/* Pill-Backed Clamped Label (never blurs into neighboring icons!) */}
                      {clamped && (
                        <g style="pointer-events:none">
                          <rect
                            x={-pillW / 2}
                            y={pillY}
                            width={pillW}
                            height="10.8"
                            rx="2"
                            fill={isSelected || isHovered ? 'var(--panel-elev)' : 'var(--slot-bg)'}
                            fill-opacity={isSelected || isHovered ? '0.96' : '0.9'}
                            stroke={isSelected ? 'var(--accent)' : isBookmarked ? '#facc15' : 'var(--border-strong)'}
                            stroke-width={isSelected || isHovered ? '0.8' : '0.55'}
                          />
                          <text
                            x="0"
                            y={pillY + 7.6}
                            text-anchor="middle"
                            fill={node.isExternal ? 'var(--muted)' : isSelected || isHovered ? '#ffffff' : 'var(--text)'}
                            font-size="6.6"
                            font-weight={node.isMain || isSelected ? '700' : '500'}
                          >
                            {clamped.text}
                          </text>
                        </g>
                      )}
                    </g>
                  );
                })}
              </g>
            </svg>

            {/* Empty / Loading Overlay */}
            {(loadingGraph || visibleNodes.length === 0) && (
              <div
                style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;background:var(--slot-bg);opacity:0.86;pointer-events:none"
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
              style="position:absolute;left:8px;bottom:8px;display:flex;align-items:center;gap:10px;padding:5px 9px;background:var(--panel-alt);border:1px solid var(--border-strong);border-radius:3px;box-shadow:0 2px 8px rgba(0,0,0,0.45);font-size:0.85rem;pointer-events:none;flex-wrap:wrap"
            >
              <span style="color:#3dd68c">● {isEn ? 'Done' : '已完成'}</span>
              <span style="color:#facc15">● {isEn ? 'Unclaimed' : '待领奖'}</span>
              <span style="color:var(--cyan)">● {isEn ? 'Open' : '可提交'}</span>
              <span style="color:var(--muted)">● {isEn ? 'Locked' : '未解锁'}</span>
              <span class="muted">◆ {isEn ? 'Main' : '主线'}</span>
              <span class="muted">▢ {isEn ? 'Side' : '支线'}</span>
              <span class="muted">┄ {isEn ? 'External' : '跨章'}</span>
              {!forceAllLabels && cam.scale < 0.92 && (
                <span style="color:var(--accent)">
                  {isEn ? 'Zoom ≥92% or hover for names' : '放大≥92%或悬停查看名称'}
                </span>
              )}
            </div>

            {/* Quest List Drawer Overlay (任务列表抽屉) */}
            {drawerOpen && (
              <div
                style="position:absolute;top:0;right:0;bottom:0;width:280px;max-width:85%;background:var(--panel);border-left:2px solid var(--accent);padding:10px;display:flex;flex-direction:column;gap:7px;z-index:20;box-shadow:-8px 0 24px rgba(0,0,0,0.65)"
              >
                <div class="row" style="justify-content:space-between">
                  <strong style="font-size:0.95rem;color:var(--accent)">{isEn ? 'Chapter Quest List' : '章节任务列表'}</strong>
                  <button class="btn btn-xs" onClick={() => setDrawerOpen(false)}>✕</button>
                </div>
                <input
                  type="text"
                  style="width:100%;padding:5px 8px;font-size:0.88rem"
                  placeholder={isEn ? 'Search chapter quests…' : '搜索本章节任务…'}
                  value={drawerQuery}
                  onInput={(e) => setDrawerQuery((e.target as HTMLInputElement).value)}
                  onCompositionEnd={(e) => setDrawerQuery((e.target as HTMLInputElement).value)}
                />
                <div class="row" style="gap:4px">
                  {(['ALL', 'UNLOCKED', 'UNCLAIMED', 'COMPLETED', 'LOCKED'] as const).map((st) => (
                    <button
                      key={st}
                      class={`btn btn-xs ${drawerStatus === st ? 'active' : ''}`}
                      style="font-size:0.85rem;padding:2px 6px"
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
                          <GameIcon iconKey={q.iconKey} label={q.title} size={20} />
                          <span style="font-size:0.88rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                            {bookmarks.has(q.questId) ? '★ ' : ''}
                            {q.isMain ? '◆ ' : ''}
                            {q.title}
                          </span>
                        </div>
                        <span class={`badge ${sm.badgeClass}`} style="font-size:0.85rem;padding:1px 5px;flex-shrink:0">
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
        <div class="card" style="margin-bottom:0;padding:13px;display:flex;flex-direction:column;max-height:76vh;overflow-y:auto;min-width:0">
          {!selectedQuestId ? (
            <div class="muted" style="text-align:center;padding:48px 16px">
              <div style="font-size:2rem;margin-bottom:10px">📖</div>
              <div>
                {isEn
                  ? 'Click any quest node or use global search above to inspect tasks, jump to NEI recipes, submit via AE2, or claim rewards.'
                  : '点击路线图节点或使用顶部全章搜索，即可查看任务详情、直达 NEI 查配方、从 AE 提交或一键领奖。'}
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
                <GameIcon iconKey={detail.iconKey} label={detail.title} size={38} />
                <div style="min-width:0;flex:1">
                  <div style="display:flex;align-items:flex-start;justify-content:space-between;gap:6px">
                    <div style="font-weight:700;font-size:1.07rem;line-height:1.3;word-break:break-word">
                      {detail.title}
                    </div>
                    <button
                      type="button"
                      class={`btn btn-xs ${bookmarks.has(detail.questId) ? 'active' : ''}`}
                      style="flex-shrink:0"
                      title={isEn ? 'Track / Bookmark Quest' : '加入/取消任务追踪'}
                      onClick={() => toggleBookmark(detail.questId)}
                    >
                      {bookmarks.has(detail.questId) ? '★ 已追踪' : '☆ 追踪'}
                    </button>
                  </div>
                  {detail.enTitle && detail.enTitle !== detail.title && (
                    <div class="muted" style="font-size:0.85rem;margin-top:2px;word-break:break-word">
                      {detail.enTitle}
                    </div>
                  )}
                  <div class="row" style="gap:5px;margin-top:5px">
                    <span class={`badge ${statusMeta(detail.status, isEn).badgeClass}`}>
                      {statusMeta(detail.status, isEn).label}
                    </span>
                    {detail.isMain && <span class="badge b-warn">{isEn ? 'Main Quest' : '主线'}</span>}
                    {detail.repeatable && <span class="badge b-info">{isEn ? 'Repeatable' : '可重复'}</span>}
                    {detail.partyName && (
                      <span class="badge b-ok" title={isEn ? 'BetterQuesting Party' : '所属任务小队'}>
                        👥 {detail.partyName}
                      </span>
                    )}
                    <span class="muted mono-sm" style="font-size:0.85rem">#{detail.questId}</span>
                  </div>
                </div>
              </div>

              {/* BQ Rich Text Description */}
              {detail.description && (
                <div
                  style="background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:9px 11px;font-size:0.92rem;line-height:1.55;max-height:200px;overflow-y:auto"
                >
                  {renderBqRichText(detail.description, isEn)}
                </div>
              )}

              {/* Clickable Prerequisites (前置任务) */}
              {detail.prereqs.length > 0 && (
                <div>
                  <div class="gd-section-sub" style="font-size:0.88rem;margin-bottom:5px">
                    {isEn ? `Prerequisites (${detail.prereqs.length})` : `前置任务 (${detail.prereqs.length})`}
                  </div>
                  <div class="row" style="gap:5px">
                    {detail.prereqs.map((pr) => {
                      const pm = statusMeta(pr.status, isEn);
                      return (
                        <button
                          key={pr.questId}
                          type="button"
                          class="btn btn-xs"
                          style={`border-color:${pm.border};color:${pm.textColor};display:inline-flex;align-items:center;gap:4px;max-width:100%`}
                          onClick={() => navigateToQuest(pr.questId, pr.lineId)}
                        >
                          <span>{pr.status === 'COMPLETED' ? '✓' : '●'}</span>
                          <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{pr.title}</span>
                          {pr.lineTitle && pr.lineId && pr.lineId !== activeLineId && (
                            <span class="muted" style="font-size:0.85rem">({pr.lineTitle})</span>
                          )}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* Clickable Dependents (后续解锁) */}
              {resolvedDependents.length > 0 && (
                <div>
                  <div class="gd-section-sub" style="font-size:0.88rem;margin-bottom:5px">
                    {isEn ? `Unlocks Next (${resolvedDependents.length})` : `后续解锁 (${resolvedDependents.length})`}
                  </div>
                  <div class="row" style="gap:5px">
                    {resolvedDependents.map((dep) => {
                      const dm = statusMeta(dep.status, isEn);
                      return (
                        <button
                          key={dep.questId}
                          type="button"
                          class="btn btn-xs"
                          style={`border-color:${dm.border};color:${dm.textColor};display:inline-flex;align-items:center;gap:4px;max-width:100%`}
                          onClick={() => navigateToQuest(dep.questId, dep.lineId)}
                        >
                          <span>→</span>
                          <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">{dep.title}</span>
                          {dep.lineTitle && dep.lineId && dep.lineId !== activeLineId && (
                            <span class="muted" style="font-size:0.85rem">({dep.lineTitle})</span>
                          )}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* Tasks Section */}
              <div style="border-top:1px solid var(--border);padding-top:10px">
                <div class="row" style="justify-content:space-between;margin-bottom:8px">
                  <strong style="font-size:0.95rem;color:var(--accent)">
                    {isEn ? `Tasks (${detail.tasks.length})` : `提交任务 (${detail.tasks.length})`}
                  </strong>
                  {!isGuest && (
                    <label
                      class="row"
                      style="gap:5px;font-size:0.88rem;cursor:pointer"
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
                      <span>{isEn ? 'Chain Prereqs' : '链式提交前置'}</span>
                    </label>
                  )}
                </div>

                {detail.tasks.length === 0 ? (
                  <div class="muted" style="font-size:0.92rem">{isEn ? 'No tasks defined.' : '该任务无子任务项。'}</div>
                ) : (
                  <div style="display:flex;flex-direction:column;gap:8px">
                    {detail.tasks.map((task) => (
                      <div
                        key={task.taskIndex}
                        style="background:var(--panel-alt);border:1px solid var(--border);border-radius:3px;padding:9px 10px"
                      >
                        <div class="row" style="justify-content:space-between;margin-bottom:6px">
                          <div class="row" style="gap:6px">
                            <strong style="font-size:0.92rem">{task.title}</strong>
                            <span class="badge" style="font-size:0.85rem">{taskTypeLabel(task.type, isEn)}</span>
                          </div>
                          <span class={`gd-pill ${task.completed ? 'pill-ok' : 'pill-warn'}`} style="font-size:0.85rem">
                            {task.completed ? (isEn ? 'Done' : '已完成') : isEn ? 'Pending' : '进行中'}
                          </span>
                        </div>

                        {task.isCheckbox ? (
                          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;margin-top:4px">
                            <span class="muted" style="font-size:0.88rem">
                              {task.completed
                                ? isEn
                                  ? 'Checkbox task completed.'
                                  : '已勾选确认完成。'
                                : isEn
                                  ? 'Click to mark this checkbox task complete.'
                                  : '阅读说明后即可一键勾选完成，无需连接 AE。'}
                            </span>
                            {!isGuest && (
                              <button
                                class="btn btn-xs primary"
                                style="background:linear-gradient(180deg,#15803d,#166534);border-color:var(--green);color:#f0fdf4;flex-shrink:0"
                                disabled={
                                  browsingMode ||
                                  !isDetailActionable ||
                                  task.completed ||
                                  submittingTask !== null ||
                                  (!chainPrereqs && detail.status === 'LOCKED')
                                }
                                onClick={() => handleSubmitTask(task.taskIndex, true)}
                              >
                                {submittingTask === task.taskIndex
                                  ? '…'
                                  : task.completed
                                    ? isEn
                                      ? '✓ Checked'
                                      : '✓ 已勾选'
                                    : isEn
                                      ? '✓ Check Complete'
                                      : '✓ 勾选完成'}
                              </button>
                            )}
                          </div>
                        ) : task.requirements.length > 0 ? (
                          <>
                            <div style="display:flex;flex-direction:column;gap:6px;margin-bottom:8px">
                              {task.requirements.map((req, ri) => {
                                const remaining = Math.max(0, req.required - req.submitted);
                                const pct = req.required > 0 ? Math.min(100, Math.round((req.submitted / req.required) * 100)) : 100;
                                const stockEnough = req.aeStock >= remaining;
                                return (
                                  <div
                                    key={`${req.key}:${ri}`}
                                    style="background:var(--slot-bg);border:1px solid var(--border);border-radius:3px;padding:7px 8px"
                                  >
                                    <div class="row" style="justify-content:space-between;gap:6px;margin-bottom:4px;flex-wrap:nowrap">
                                      <div class="row" style="gap:6px;min-width:0;flex:1;flex-wrap:nowrap">
                                        <GameIcon
                                          iconKey={req.iconKey}
                                          label={req.displayName}
                                          size={22}
                                          isFluid={req.stackType === 'fluid'}
                                        />
                                        <span
                                          style="font-size:0.88rem;font-weight:600;overflow:hidden;text-overflow:ellipsis;white-space:nowrap"
                                          title={req.displayName}
                                        >
                                          {req.displayName}
                                        </span>
                                      </div>
                                      <span class="mono-sm" style="font-size:0.85rem;flex-shrink:0">
                                        {formatCompactCount(req.submitted, req.unit)} / {formatCompactCount(req.required, req.unit)}
                                      </span>
                                    </div>
                                    <div class="ae-progress-track" style="height:5px;margin-bottom:5px">
                                      <div
                                        class="ae-progress-fill"
                                        style={`width:${pct}%;${pct >= 100 ? 'background:var(--green)' : ''}`}
                                      />
                                    </div>
                                    <div class="row" style="justify-content:space-between;font-size:0.85rem;margin-bottom:5px">
                                      <span class="muted">
                                        {req.consume === false ? (isEn ? 'Detect only' : '仅检测不消耗') : isEn ? 'Consume' : '提交消耗'}
                                      </span>
                                      <span
                                        class="mono-sm"
                                        style={`color:${remaining === 0 ? 'var(--green)' : stockEnough ? 'var(--green)' : req.aeStock > 0 ? 'var(--amber)' : 'var(--red)'}`}
                                      >
                                        {isEn ? 'AE: ' : 'AE 库存：'}
                                        {formatCompactCount(req.aeStock, req.unit)}
                                      </span>
                                    </div>
                                    {/* Inline NEI R/U + AE Order Quick Actions */}
                                    <div class="row" style="gap:4px;justify-content:flex-end">
                                      <button
                                        type="button"
                                        class="btn btn-xs"
                                        style="padding:1px 6px;font-size:0.85rem;border-color:rgba(56,189,248,0.5);color:var(--cyan)"
                                        onClick={() => jumpToNei('output', req)}
                                      >
                                        {isEn ? 'R Recipe' : 'R 查配方'}
                                      </button>
                                      <button
                                        type="button"
                                        class="btn btn-xs"
                                        style="padding:1px 5px;font-size:0.85rem;border-color:rgba(240,173,56,0.5);color:var(--amber)"
                                        title={isEn ? 'Find recipes using this item (U)' : '查看该物品的用途 (U)'}
                                        onClick={() => jumpToNei('input', req)}
                                      >
                                        U
                                      </button>
                                      {(req.craftableInAe || networks.length > 0) && (
                                        <button
                                          type="button"
                                          class={`btn btn-xs ${req.craftableInAe ? 'primary' : ''}`}
                                          style="padding:1px 6px;font-size:0.85rem"
                                          onClick={() => jumpToAeOrder(req)}
                                        >
                                          {isEn ? 'AE Order' : 'AE 下单'}
                                        </button>
                                      )}
                                    </div>
                                  </div>
                                );
                              })}
                            </div>
                            {!isGuest && (
                              <div class="row" style="justify-content:flex-end">
                                <button
                                  class="btn btn-xs primary"
                                  disabled={
                                    browsingMode ||
                                    !isDetailActionable ||
                                    task.completed ||
                                    !task.canSubmitFromAe ||
                                    submittingTask !== null ||
                                    (!chainPrereqs && detail.status === 'LOCKED')
                                  }
                                  onClick={() => handleSubmitTask(task.taskIndex, false)}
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
                          </>
                        ) : (
                          <div class="muted" style="font-size:0.88rem">
                            {task.submitNote || (isEn ? 'Non-item task (complete in-game).' : '非物品/流体类任务，请在游戏内完成。')}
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
                  <strong style="font-size:0.95rem;color:var(--amber)">
                    {isEn ? `Rewards (${detail.rewards.length})` : `任务奖励 (${detail.rewards.length})`}
                  </strong>
                </div>

                {detail.rewards.length === 0 ? (
                  <div class="muted" style="font-size:0.92rem">{isEn ? 'No rewards for this quest.' : '该任务无额外奖励。'}</div>
                ) : (
                  <div style="display:flex;flex-direction:column;gap:8px;margin-bottom:10px">
                    {detail.rewards.map((rw) => (
                      <div
                        key={rw.rewardIndex}
                        style="background:var(--panel-alt);border:1px solid var(--border);border-radius:3px;padding:9px 10px"
                      >
                        <div class="row" style="justify-content:space-between;margin-bottom:6px">
                          <strong style="font-size:0.92rem">{rw.title}</strong>
                          <span class={`badge ${rw.isChoice ? 'b-warn' : rw.canClaimToAe ? 'b-ok' : ''}`} style="font-size:0.85rem">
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
                            {invalidChoiceGroups[rw.rewardIndex] && (
                              <div
                                class="muted"
                                style="font-size:0.84rem;color:var(--amber);padding:4px 7px;border-radius:3px;background:var(--accent-dim);border:1px solid rgba(240,173,56,0.45)"
                              >
                                {isEn
                                  ? 'Previously selected reward is no longer available — please choose again.'
                                  : '原选奖励已变更或失效，请重新选择一项。'}
                              </div>
                            )}
                            {rw.choices.map((opt, oi) => {
                              const checked = choiceSelections[rw.rewardIndex]?.index === oi;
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
                                      disabled={isGuest || browsingMode || loadingDetail}
                                      onChange={() => {
                                        setChoiceSelectionQuestId(detail.questId);
                                        setChoiceSelections((prev) => ({
                                          ...prev,
                                          [rw.rewardIndex]: {
                                            index: oi,
                                            optionId: rewardChoiceOptionId(opt),
                                            displayName: opt.displayName
                                          }
                                        }));
                                        setInvalidChoiceGroups((prev) => {
                                          if (!prev[rw.rewardIndex]) return prev;
                                          const next = { ...prev };
                                          delete next[rw.rewardIndex];
                                          return next;
                                        });
                                      }}
                                    />
                                    <GameIcon
                                      iconKey={opt.iconKey}
                                      label={opt.displayName}
                                      size={20}
                                      isFluid={opt.stackType === 'fluid'}
                                    />
                                    <span style="font-size:0.88rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                      {opt.displayName}
                                    </span>
                                  </div>
                                  <div class="row" style="gap:4px;flex-shrink:0">
                                    <span class="mono-sm" style="font-size:0.85rem;color:var(--cyan)">
                                      ×{formatExactCount(opt.count, opt.unit)}
                                    </span>
                                    <button
                                      type="button"
                                      class="btn btn-xs"
                                      style="padding:0 4px;font-size:0.85rem"
                                      title="R 查配方"
                                      onClick={(e) => {
                                        e.preventDefault();
                                        e.stopPropagation();
                                        jumpToNei('output', opt);
                                      }}
                                    >
                                      R
                                    </button>
                                  </div>
                                </label>
                              );
                            })}
                          </div>
                        ) : rw.items.length > 0 ? (
                          <div style="display:flex;flex-direction:column;gap:5px">
                            {rw.items.map((it, ii) => (
                              <div key={`${it.key}:${ii}`} class="gd-list-row" style="padding:5px 8px">
                                <div class="row" style="gap:7px;min-width:0;flex:1;flex-wrap:nowrap">
                                  <GameIcon
                                    iconKey={it.iconKey}
                                    label={it.displayName}
                                    size={20}
                                    isFluid={it.stackType === 'fluid'}
                                  />
                                  <span style="font-size:0.88rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                    {it.displayName}
                                  </span>
                                </div>
                                <div class="row" style="gap:4px;flex-shrink:0">
                                  <span class="mono-sm" style="font-size:0.85rem;color:var(--green)">
                                    ×{formatExactCount(it.count, it.unit)}
                                  </span>
                                  <button
                                    type="button"
                                    class="btn btn-xs"
                                    style="padding:0 4px;font-size:0.85rem"
                                    title="R 查配方"
                                    onClick={() => jumpToNei('output', it)}
                                  >
                                    R
                                  </button>
                                </div>
                              </div>
                            ))}
                          </div>
                        ) : (
                          <div class="muted" style="font-size:0.88rem">
                            {rw.reason || (isEn ? 'Special / non-item reward (claim in-game).' : '特殊/非物品奖励（需在游戏内领取）。')}
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                )}

                {!detail.canClaimToAe && detail.status === 'UNCLAIMED' && (
                  <div
                    style="background:var(--accent-dim);border:1px solid rgba(240,173,56,0.5);border-left:3px solid var(--amber);border-radius:3px;padding:8px 10px;font-size:0.88rem;color:var(--amber);margin-bottom:8px;line-height:1.45"
                  >
                    {detail.claimBlockReason ||
                      (isEn
                        ? 'This quest includes non-item rewards (such as XP, commands, or special loot) that cannot be safely injected into an AE2 network. Please claim it in-game via the Questbook.'
                        : '该任务包含无法直接注入 AE2 网络的非物品奖励（如经验、指令或特殊奖励箱），请在游戏内打开任务书手动领取。')}
                  </div>
                )}

                {!isGuest && (
                  <button
                    class={`btn ${detail.canClaimToAe && detail.status === 'UNCLAIMED' ? 'accent' : 'primary'}`}
                    style="width:100%"
                    disabled={
                      browsingMode ||
                      !isDetailActionable ||
                      !detail.canClaimToAe ||
                      detail.status !== 'UNCLAIMED' ||
                      hasMissingChoiceSelection ||
                      claiming
                    }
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

      {/* Floating Crisp Hover HUD Card for SVG Nodes */}
      {hoveredNode && (
        <div
          class="ae-tooltip"
          style={`left:${Math.max(8, Math.min(window.innerWidth - 300, tooltipPos.x))}px;top:${Math.max(8, Math.min(window.innerHeight - 150, tooltipPos.y))}px;max-width:290px`}
        >
          <div class="row" style="gap:8px;flex-wrap:nowrap;margin-bottom:5px">
            <GameIcon iconKey={hoveredNode.iconKey} label={hoveredNode.title} size={28} />
            <div style="min-width:0;flex:1">
              <div style="font-weight:700;font-size:0.95rem;color:#fff;word-break:break-word">
                {hoveredNode.isMain ? '◆ ' : ''}
                {hoveredNode.title}
              </div>
              {hoveredNode.enTitle && hoveredNode.enTitle !== hoveredNode.title && (
                <div class="muted" style="font-size:0.85rem;word-break:break-word">{hoveredNode.enTitle}</div>
              )}
            </div>
          </div>
          <div class="row" style="gap:5px;margin-bottom:4px">
            <span class={`badge ${statusMeta(hoveredNode.status, isEn).badgeClass}`} style="font-size:0.85rem">
              {statusMeta(hoveredNode.status, isEn).label}
            </span>
            {hoveredNode.isMain && <span class="badge b-warn" style="font-size:0.85rem">{isEn ? 'Main' : '主线'}</span>}
            {bookmarks.has(hoveredNode.questId) && (
              <span class="badge b-warn" style="font-size:0.85rem">★ {isEn ? 'Tracked' : '已追踪'}</span>
            )}
            {hoveredNode.isExternal && (
              <span class="badge" style="font-size:0.85rem">
                {hoveredNode.sourceLineTitle || (isEn ? 'External' : '跨章前置')}
              </span>
            )}
          </div>
          {hoveredNode.progressPct !== undefined && hoveredNode.progressPct > 0 && hoveredNode.status !== 'COMPLETED' && (
            <div class="ae-progress-track" style="height:4px;margin-bottom:4px">
              <div class="ae-progress-fill" style={`width:${Math.min(100, Math.round(hoveredNode.progressPct))}%`} />
            </div>
          )}
          <div class="muted" style="font-size:0.85rem">
            {isEn
              ? `#${hoveredNode.questId} · Prereqs: ${hoveredNode.prereqIds.length} · Click to inspect`
              : `#${hoveredNode.questId} · 前置数：${hoveredNode.prereqIds.length} · 点击查看详情`}
          </div>
        </div>
      )}
    </div>
  );
}
