import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';

type PlanPriority = 'low' | 'normal' | 'high' | 'critical';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface CatalogPickItem {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: 'item' | 'fluid' | string;
  unit: string;
  inStock: number;
}

interface PlanTarget {
  targetId: string;
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: 'item' | 'fluid' | string;
  unit: string;
  targetAmount: number;
  aeStock: number;
  shortage: number;
  stockAvailable: boolean;
  craftable?: boolean;
}

interface PlanItem {
  id: string;
  title: string;
  group: string;
  priority: PlanPriority;
  notes: string;
  completed: boolean;
  owner: string;
  createdAt: number;
  updatedAt: number;
  targets: PlanTarget[];
}

const PRESET_GROUPS = ['默认', 'LV/MV', 'HV/EV', 'IV/LuV', 'ZPM/UV', '能源与基础设施', '产线扩建'];

function normalizePriority(raw: unknown): PlanPriority {
  const s = asStr(raw, 'normal').toLowerCase().trim();
  if (s === 'critical' || s === 'urgent' || s === 'p0') return 'critical';
  if (s === 'high' || s === 'p1') return 'high';
  if (s === 'low' || s === 'p3') return 'low';
  return 'normal';
}

function priorityMeta(p: PlanPriority, isEn: boolean): { label: string; cls: string; weight: number } {
  switch (p) {
    case 'critical':
      return { label: isEn ? 'CRITICAL' : '紧急', cls: 'b-err', weight: 4 };
    case 'high':
      return { label: isEn ? 'HIGH' : '高优', cls: 'b-warn', weight: 3 };
    case 'low':
      return { label: isEn ? 'LOW' : '低优', cls: '', weight: 1 };
    default:
      return { label: isEn ? 'NORMAL' : '常规', cls: 'b-info', weight: 2 };
  }
}

function parsePlans(payload: unknown): PlanItem[] {
  const p = asRec(payload);
  const topAeAvailable = p.aeAvailable === undefined ? true : asBool(p.aeAvailable, true);
  const rawList = asArr(p.plans ?? p.items ?? p.list ?? payload);
  return rawList.map((item, idx) => {
    const r = asRec(item);
    const id = asStr(r.id ?? r.planId, `plan-${idx}`);
    const targets: PlanTarget[] = asArr(r.targets ?? r.materials ?? r.requirements).map((t, ti) => {
      const tr = asRec(t);
      const rawType = asStr(tr.stackType ?? tr.type, 'item').toLowerCase();
      const isFluid = tr.fluid === true || rawType === 'fluid' || asStr(tr.unit).toLowerCase() === 'mb';
      const stackType = isFluid ? 'fluid' : 'item';
      const targetAmount = Math.max(1, asNum(tr.targetAmount ?? tr.target ?? tr.amount ?? tr.required, 1));
      const rawStockStatus = asStr(tr.stockStatus, '').toLowerCase();
      const targetAvailFlag = tr.aeAvailable === undefined ? topAeAvailable : asBool(tr.aeAvailable, false);
      const stockAvailable = targetAvailFlag && rawStockStatus !== 'unknown';
      const aeStock = stockAvailable
        ? Math.max(0, asNum(tr.have ?? tr.aeStock ?? tr.inStock ?? tr.stored ?? tr.current, 0))
        : 0;
      const shortage = stockAvailable
        ? Math.max(0, asNum(tr.deficit ?? tr.shortage ?? tr.missing, Math.max(0, targetAmount - aeStock)))
        : 0;
      const key = asStr(tr.key ?? tr.itemKey ?? tr.fluidKey ?? tr.id, `target-${ti}`);
      return {
        targetId: asStr(tr.targetId ?? tr.id, key),
        key,
        displayName: asStr(tr.name ?? tr.displayName ?? key, key),
        enName: asStr(tr.enName, '') || undefined,
        iconKey: asStr(tr.iconKey ?? tr.icon, ''),
        stackType,
        unit: asStr(tr.unit, stackType === 'fluid' ? 'mB' : ''),
        targetAmount,
        aeStock,
        shortage,
        stockAvailable,
        craftable: asBool(tr.craftable, false)
      };
    });

    return {
      id,
      title: asStr(r.title ?? r.name, `Plan #${idx + 1}`),
      group: asStr(r.group ?? r.category ?? r.stage, '默认') || '默认',
      priority: normalizePriority(r.priority),
      notes: asStr(r.notes ?? r.note ?? r.description, ''),
      completed: asBool(r.done ?? r.completed, false),
      owner: asStr(r.owner ?? r.author, ''),
      createdAt: asNum(r.createdAt, 0),
      updatedAt: asNum(r.updatedAt, 0),
      targets
    };
  });
}

function StackIcon({ iconKey, label, size = 22 }: { iconKey: string; label: string; size?: number }) {
  return <GameIcon iconKey={iconKey} label={label} size={size} />;
}

export default function PlannerPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onNavigate,
  onSelectNetwork
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canEdit = !isGuest && !browsingMode;

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');

  const [plans, setPlans] = useState<PlanItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [activeGroup, setActiveGroup] = useState<string>('ALL');
  const [statusFilter, setStatusFilter] = useState<'all' | 'active' | 'done'>('all');
  const [query, setQuery] = useState('');

  // Create New Plan form
  const [showCreate, setShowCreate] = useState(false);
  const [newTitle, setNewTitle] = useState('');
  const [newGroup, setNewGroup] = useState('默认');
  const [newPriority, setNewPriority] = useState<PlanPriority>('normal');
  const [newNotes, setNewNotes] = useState('');
  const [creating, setCreating] = useState(false);

  // Edit Plan state
  const [editingPlanId, setEditingPlanId] = useState<string | null>(null);
  const [editTitle, setEditTitle] = useState('');
  const [editGroup, setEditGroup] = useState('');
  const [editPriority, setEditPriority] = useState<PlanPriority>('normal');
  const [editNotes, setEditNotes] = useState('');
  const [savingEdit, setSavingEdit] = useState(false);

  // Inline Add Target Material per plan card
  const [addTargetPlanId, setAddTargetPlanId] = useState<string | null>(null);
  const [targetType, setTargetType] = useState<'item' | 'fluid'>('item');
  const [targetKey, setTargetKey] = useState('');
  const [targetDisplayName, setTargetDisplayName] = useState('');
  const [targetIconKey, setTargetIconKey] = useState('');
  const [targetAmount, setTargetAmount] = useState(64);
  const [catQuery, setCatQuery] = useState('');
  const [catResults, setCatResults] = useState<CatalogPickItem[]>([]);
  const [searchingCat, setSearchingCat] = useState(false);
  const [addingTarget, setAddingTarget] = useState(false);

  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');
  const catReqSeqRef = useRef(0);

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
      // AE optional
    }
  }

  async function loadPlans(targetBridge = bridgeId) {
    setLoading(true);
    try {
      const res = await socket.request(
        'ext.planner.list',
        { payload: targetBridge ? { bridgeId: targetBridge } : {} },
        8000
      );
      setPlans(parsePlans(res.payload));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    loadNetworks();
    loadPlans();
    try {
      const rawImp = sessionStorage.getItem('griddeck_planner_import');
      if (rawImp) {
        sessionStorage.removeItem('griddeck_planner_import');
        const imp = asRec(JSON.parse(rawImp));
        const impTitle = asStr(imp.title ?? imp.displayName ?? imp.name);
        const impNotes = asStr(imp.notes ?? imp.summary);
        if (impTitle) {
          setNewTitle(impTitle);
          if (impNotes) setNewNotes(impNotes);
          setShowCreate(true);
          setNotice(
            isEn
              ? `Prefilled new plan from recipe "${impTitle}".`
              : `已从配方库预填生产计划「${impTitle}」，确认后即可创建。`
          );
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

  useEffect(() => {
    if (bridgeId) loadPlans(bridgeId);
  }, [bridgeId]);

  // Inline AE catalog search when adding target material (with sequence guard)
  useEffect(() => {
    if (!addTargetPlanId || !bridgeId || !catQuery.trim()) {
      catReqSeqRef.current++;
      setCatResults([]);
      return;
    }
    const timer = window.setTimeout(async () => {
      const seq = ++catReqSeqRef.current;
      setSearchingCat(true);
      try {
        const res = await socket.request(
          'ext.ae.catalog.search',
          { payload: { bridgeId, query: catQuery.trim(), stackType: targetType, limit: 18 } },
          6000
        );
        if (seq !== catReqSeqRef.current) return;
        const p = asRec(res.payload);
        const list: CatalogPickItem[] = asArr(p.entries).map((it) => {
          const r = asRec(it);
          return {
            key: asStr(r.key),
            displayName: asStr(r.displayName, asStr(r.key)),
            enName: asStr(r.enName, '') || undefined,
            iconKey: asStr(r.iconKey),
            stackType: asStr(r.stackType, targetType),
            unit: asStr(r.unit, targetType === 'fluid' ? 'mB' : ''),
            inStock: asNum(r.inStock, 0)
          };
        });
        setCatResults(list);
      } catch {
        if (seq === catReqSeqRef.current) {
          setCatResults([]);
        }
      } finally {
        if (seq === catReqSeqRef.current) {
          setSearchingCat(false);
        }
      }
    }, 220);
    return () => window.clearTimeout(timer);
  }, [addTargetPlanId, bridgeId, catQuery, targetType]);

  async function handleCreatePlan(e: Event) {
    e.preventDefault();
    if (!canEdit || creating) return;
    const title = newTitle.trim();
    if (!title) {
      setNotice(isEn ? 'Please enter a plan title.' : '请填写计划标题。');
      return;
    }
    setCreating(true);
    setErr('');
    try {
      await socket.request(
        'ext.planner.create',
        {
          payload: {
            title,
            group: newGroup.trim() || '默认',
            priority: newPriority,
            notes: newNotes.trim(),
            bridgeId: bridgeId || undefined
          }
        },
        8000
      );
      setNewTitle('');
      setNewNotes('');
      setShowCreate(false);
      setNotice(isEn ? `Created plan "${title}".` : `已创建生产计划「${title}」。`);
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setCreating(false);
    }
  }

  function startEditPlan(plan: PlanItem) {
    setEditingPlanId(plan.id);
    setEditTitle(plan.title);
    setEditGroup(plan.group);
    setEditPriority(plan.priority);
    setEditNotes(plan.notes);
  }

  async function handleSaveEdit(planId: string) {
    if (!canEdit || savingEdit) return;
    const title = editTitle.trim();
    if (!title) return;
    setSavingEdit(true);
    setErr('');
    try {
      await socket.request(
        'ext.planner.update',
        {
          payload: {
            id: planId,
            planId,
            title,
            group: editGroup.trim() || '默认',
            priority: editPriority,
            notes: editNotes.trim()
          }
        },
        8000
      );
      setEditingPlanId(null);
      setNotice(isEn ? 'Plan updated.' : '计划已更新。');
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSavingEdit(false);
    }
  }

  async function handleTogglePlan(plan: PlanItem) {
    if (!canEdit) return;
    try {
      await socket.request(
        'ext.planner.toggle',
        { payload: { id: plan.id, planId: plan.id, done: !plan.completed, completed: !plan.completed } },
        8000
      );
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleDeletePlan(plan: PlanItem) {
    if (!canEdit) return;
    try {
      await socket.request('ext.planner.delete', { payload: { id: plan.id, planId: plan.id } }, 8000);
      setNotice(isEn ? `Deleted plan "${plan.title}".` : `已删除计划「${plan.title}」。`);
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  function openAddTarget(planId: string) {
    setAddTargetPlanId(planId);
    setTargetType('item');
    setTargetKey('');
    setTargetDisplayName('');
    setTargetIconKey('');
    setTargetAmount(64);
    setCatQuery('');
    setCatResults([]);
  }

  function pickCatalogItem(it: CatalogPickItem) {
    setTargetKey(it.key);
    setTargetDisplayName(it.displayName);
    setTargetIconKey(it.iconKey);
    const isFluid = it.stackType === 'fluid';
    setTargetType(isFluid ? 'fluid' : 'item');
    setTargetAmount(isFluid ? 16000 : 64);
    setCatResults([]);
  }

  async function handleAddTarget(planId: string) {
    if (!canEdit || addingTarget) return;
    const key = targetKey.trim() || targetDisplayName.trim();
    if (!key) {
      setNotice(isEn ? 'Pick an item/fluid or enter a stack key.' : '请从目录选择或填写目标物品/流体 Key。');
      return;
    }
    const amt = Math.max(1, Math.floor(Number(targetAmount) || 1));
    setAddingTarget(true);
    setErr('');
    try {
      await socket.request(
        'ext.planner.target.add',
        {
          payload: {
            planId,
            id: planId,
            key,
            name: targetDisplayName.trim() || key,
            displayName: targetDisplayName.trim() || key,
            iconKey: targetIconKey,
            stackType: targetType,
            fluid: targetType === 'fluid',
            unit: targetType === 'fluid' ? 'mB' : '',
            targetAmount: amt,
            amount: amt,
            bridgeId: bridgeId || undefined
          }
        },
        8000
      );
      setAddTargetPlanId(null);
      setNotice(isEn ? 'Added target material.' : '已添加目标材料。');
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setAddingTarget(false);
    }
  }

  async function handleRemoveTarget(planId: string, target: PlanTarget) {
    if (!canEdit) return;
    try {
      await socket.request(
        'ext.planner.target.remove',
        { payload: { planId, id: planId, targetId: target.targetId, key: target.key } },
        8000
      );
      await loadPlans(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  function handleJumpToOrdering(target: PlanTarget) {
    try {
      sessionStorage.setItem(
        'griddeck_order_prefill',
        JSON.stringify({
          key: target.key,
          displayName: target.displayName,
          stackType: target.stackType,
          amount: Math.max(1, target.shortage || target.targetAmount)
        })
      );
    } catch {
      // ignore
    }
    onNavigate?.('ordering', { stackFilter: target.stackType === 'fluid' ? 'fluid' : 'all' });
  }

  // Group counts & tabs
  const groups = useMemo(() => {
    const map = new Map<string, number>();
    for (const pl of plans) {
      const g = pl.group || '默认';
      map.set(g, (map.get(g) || 0) + 1);
    }
    return Array.from(map.entries()).map(([name, count]) => ({ name, count }));
  }, [plans]);

  const filteredPlans = useMemo(() => {
    const q = query.trim();
    return plans
      .filter((pl) => {
        if (activeGroup !== 'ALL' && pl.group !== activeGroup) return false;
        if (statusFilter === 'active' && pl.completed) return false;
        if (statusFilter === 'done' && !pl.completed) return false;
        if (q) {
          const hitPlan = matchesSearch(q, pl.title, pl.group, pl.notes, pl.owner);
          const hitTarget = pl.targets.some((t) => matchesSearch(q, t.displayName, t.enName, t.key));
          if (!hitPlan && !hitTarget) return false;
        }
        return true;
      })
      .sort((a, b) => {
        if (a.completed !== b.completed) return a.completed ? 1 : -1;
        const pw = priorityMeta(b.priority, isEn).weight - priorityMeta(a.priority, isEn).weight;
        if (pw !== 0) return pw;
        return (b.updatedAt || b.createdAt) - (a.updatedAt || a.createdAt);
      });
  }, [plans, activeGroup, statusFilter, query, isEn]);

  const kpi = useMemo(() => {
    let active = 0;
    let done = 0;
    let shortageTargets = 0;
    let unknownTargets = 0;
    let totalTargets = 0;
    for (const pl of plans) {
      if (pl.completed) done++;
      else active++;
      for (const t of pl.targets) {
        totalTargets++;
        if (!pl.completed) {
          if (!t.stockAvailable) unknownTargets++;
          else if (t.shortage > 0) shortageTargets++;
        }
      }
    }
    return { total: plans.length, active, done, shortageTargets, unknownTargets, totalTargets };
  }, [plans]);

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="planner" size={18} />
            <span>{isEn ? 'Production Planner & Material Tracker' : '生产计划器与缺口追踪'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Persistent stage checklists with live AE2 stock vs target deficit comparison and 1-click jump to AE Ordering.'
              : '分阶段生产计划清单、AE2 实时库存与目标缺口进度对比，支持一键跳转 AE 下单补齐缺口。'}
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
          {canEdit && (
            <button class={`btn ${showCreate ? 'active' : 'primary'}`} onClick={() => setShowCreate((v) => !v)}>
              {showCreate ? (isEn ? 'Close Form' : '收起表单') : isEn ? '+ New Plan' : '+ 新建计划'}
            </button>
          )}
          <button class="btn" disabled={loading} onClick={() => loadPlans(bridgeId)}>
            {loading ? (isEn ? 'Refreshing…' : '刷新中…') : isEn ? 'Refresh' : '刷新'}
          </button>
        </div>
      </div>

      {/* KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total Plans' : '计划总数'}</div>
          <div class="gd-kpi-big c-cyan">{kpi.total}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'In Progress' : '进行中'}</div>
          <div class="gd-kpi-big c-warn">{kpi.active}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Completed' : '已完成'}</div>
          <div class="gd-kpi-big c-ok">{kpi.done}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Shortage Targets' : '缺口材料项'}</div>
          <div class={`gd-kpi-big ${kpi.shortageTargets > 0 ? 'c-err' : 'c-ok'}`}>
            {kpi.shortageTargets}
            <span class="gd-kpi-unit">/ {kpi.totalTargets}</span>
          </div>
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

      {/* Create New Plan Form */}
      {showCreate && canEdit && (
        <form class="card" style="border-color:rgba(24,224,232,0.5)" onSubmit={handleCreatePlan}>
          <h3 style="margin-top:0">{isEn ? 'Create Production Plan' : '新建生产计划'}</h3>
          <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(200px,1fr));gap:10px;margin-bottom:10px">
            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Title *' : '计划标题 *'}</label>
              <input
                type="text"
                placeholder={isEn ? 'e.g. Build Cleanroom + IV Assembly Line' : '例如：搭建无尘室与 IV 组装机产线'}
                value={newTitle}
                onInput={(e) => setNewTitle((e.target as HTMLInputElement).value)}
              />
            </div>
            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Group / Stage' : '分组 / 阶段'}</label>
              <input
                type="text"
                list="gd-planner-group-list"
                value={newGroup}
                onInput={(e) => setNewGroup((e.target as HTMLInputElement).value)}
              />
              <datalist id="gd-planner-group-list">
                {Array.from(new Set([...PRESET_GROUPS, ...groups.map((g) => g.name)])).map((g) => (
                  <option key={g} value={g} />
                ))}
              </datalist>
            </div>
            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Priority' : '优先级'}</label>
              <select
                value={newPriority}
                onChange={(e) => setNewPriority((e.target as HTMLSelectElement).value as PlanPriority)}
              >
                <option value="low">{isEn ? 'Low' : '低优先级'}</option>
                <option value="normal">{isEn ? 'Normal' : '常规优先级'}</option>
                <option value="high">{isEn ? 'High' : '高优先级'}</option>
                <option value="critical">{isEn ? 'Critical' : '紧急优先级'}</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label class="muted" style="font-size:0.88rem">{isEn ? 'Notes' : '备注说明'}</label>
            <textarea
              class="gd-note-area"
              rows={2}
              placeholder={isEn ? 'Optional dependencies, machine counts, voltage tier notes…' : '可选备注：机器数量、电压等级、前置产线说明…'}
              value={newNotes}
              onInput={(e) => setNewNotes((e.target as HTMLTextAreaElement).value)}
            />
          </div>
          <div class="row" style="justify-content:flex-end">
            <button type="button" class="btn" onClick={() => setShowCreate(false)}>
              {isEn ? 'Cancel' : '取消'}
            </button>
            <button type="submit" class="btn primary" disabled={creating}>
              {creating ? (isEn ? 'Creating…' : '创建中…') : isEn ? 'Create Plan' : '创建计划'}
            </button>
          </div>
        </form>
      )}

      {/* Group Tabs + Search Toolbar */}
      <div class="card" style="padding:12px 14px">
        <div class="gd-tabbar" style="margin-bottom:10px">
          <button class={`gd-tab ${activeGroup === 'ALL' ? 'active' : ''}`} onClick={() => setActiveGroup('ALL')}>
            <span>{isEn ? 'All Groups' : '全部分组'}</span>
            <span class="badge" style="font-size:0.85rem">{plans.length}</span>
          </button>
          {groups.map((g) => (
            <button
              key={g.name}
              class={`gd-tab ${activeGroup === g.name ? 'active' : ''}`}
              onClick={() => setActiveGroup(g.name)}
            >
              <span>{g.name}</span>
              <span class="badge" style="font-size:0.85rem">{g.count}</span>
            </button>
          ))}
        </div>

        <div class="row" style="gap:8px">
          <input
            type="text"
            style="flex:1;min-width:200px"
            placeholder={isEn ? 'Search plans, notes, or target materials…' : '搜索计划标题、备注或目标材料（支持拼音）…'}
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
          <div class="gd-seg">
            <button class={`gd-seg-btn ${statusFilter === 'all' ? 'active' : ''}`} onClick={() => setStatusFilter('all')}>
              {isEn ? 'All' : '全部'}
            </button>
            <button class={`gd-seg-btn ${statusFilter === 'active' ? 'active' : ''}`} onClick={() => setStatusFilter('active')}>
              {isEn ? 'Active' : '未完成'}
            </button>
            <button class={`gd-seg-btn ${statusFilter === 'done' ? 'active' : ''}`} onClick={() => setStatusFilter('done')}>
              {isEn ? 'Completed' : '已完成'}
            </button>
          </div>
        </div>
      </div>

      {/* Plan Cards */}
      {filteredPlans.length === 0 ? (
        <div class="card muted" style="text-align:center;padding:36px">
          {plans.length === 0
            ? isEn
              ? 'No production plans yet. Click "+ New Plan" to track your next GTNH milestone.'
              : '暂无生产计划，点击右上角「+ 新建计划」开始追踪你的 GTNH 产线目标。'
            : isEn
              ? 'No plans match current group / search filter.'
              : '没有符合当前分组或搜索条件的计划。'}
        </div>
      ) : (
        <div style="display:flex;flex-direction:column;gap:12px">
          {filteredPlans.map((plan) => {
            const pMeta = priorityMeta(plan.priority, isEn);
            const isEditing = editingPlanId === plan.id;
            const isAddingTarget = addTargetPlanId === plan.id;
            const metCount = plan.targets.filter((t) => t.stockAvailable && t.shortage <= 0).length;

            return (
              <div
                key={plan.id}
                class="card"
                style={`margin-bottom:0;${plan.completed ? 'opacity:0.72;border-color:rgba(34,211,155,0.35)' : plan.priority === 'critical' ? 'border-color:rgba(248,113,113,0.55)' : ''}`}
              >
                {isEditing ? (
                  /* Inline Edit Plan Form */
                  <div style="display:flex;flex-direction:column;gap:9px">
                    <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(180px,1fr));gap:8px">
                      <input
                        type="text"
                        value={editTitle}
                        onInput={(e) => setEditTitle((e.target as HTMLInputElement).value)}
                      />
                      <input
                        type="text"
                        value={editGroup}
                        onInput={(e) => setEditGroup((e.target as HTMLInputElement).value)}
                      />
                      <select
                        value={editPriority}
                        onChange={(e) => setEditPriority((e.target as HTMLSelectElement).value as PlanPriority)}
                      >
                        <option value="low">{isEn ? 'Low' : '低优先级'}</option>
                        <option value="normal">{isEn ? 'Normal' : '常规优先级'}</option>
                        <option value="high">{isEn ? 'High' : '高优先级'}</option>
                        <option value="critical">{isEn ? 'Critical' : '紧急优先级'}</option>
                      </select>
                    </div>
                    <textarea
                      class="gd-note-area"
                      rows={2}
                      value={editNotes}
                      onInput={(e) => setEditNotes((e.target as HTMLTextAreaElement).value)}
                    />
                    <div class="row" style="justify-content:flex-end">
                      <button class="btn btn-xs" onClick={() => setEditingPlanId(null)}>
                        {isEn ? 'Cancel' : '取消'}
                      </button>
                      <button class="btn btn-xs primary" disabled={savingEdit} onClick={() => handleSaveEdit(plan.id)}>
                        {savingEdit ? '…' : isEn ? 'Save' : '保存修改'}
                      </button>
                    </div>
                  </div>
                ) : (
                  /* Plan Card Header */
                  <div>
                    <div class="row" style="justify-content:space-between;align-items:flex-start;margin-bottom:6px">
                      <div class="row" style="gap:9px;align-items:center">
                        <input
                          type="checkbox"
                          checked={plan.completed}
                          disabled={!canEdit}
                          style="width:17px;height:17px;cursor:pointer"
                          onChange={() => handleTogglePlan(plan)}
                        />
                        <span
                          style={`font-size:1.11rem;font-weight:700;${plan.completed ? 'text-decoration:line-through;color:var(--muted)' : ''}`}
                        >
                          {plan.title}
                        </span>
                        <span class={`badge ${pMeta.cls}`}>{pMeta.label}</span>
                        <span class="badge" style="color:var(--cyan);border-color:rgba(24,224,232,0.35)">
                          {plan.group}
                        </span>
                        {plan.targets.length > 0 && (
                          <span class={`gd-pill ${metCount >= plan.targets.length ? 'pill-ok' : 'pill-warn'}`}>
                            {metCount}/{plan.targets.length} {isEn ? 'Ready' : '备齐'}
                          </span>
                        )}
                      </div>

                      {canEdit && (
                        <div class="row" style="gap:5px">
                          <button
                            class="btn btn-xs"
                            onClick={() => (isAddingTarget ? setAddTargetPlanId(null) : openAddTarget(plan.id))}
                          >
                            {isAddingTarget ? (isEn ? 'Close' : '取消添加') : isEn ? '+ Material' : '+ 添加材料'}
                          </button>
                          <button class="btn btn-xs" onClick={() => startEditPlan(plan)}>
                            {isEn ? 'Edit' : '编辑'}
                          </button>
                          <button class="btn btn-xs danger" onClick={() => handleDeletePlan(plan)}>
                            {isEn ? 'Delete' : '删除'}
                          </button>
                        </div>
                      )}
                    </div>

                    {plan.notes && (
                      <div class="muted" style="font-size:0.92rem;margin:0 0 10px 26px;white-space:pre-wrap;line-height:1.5">
                        {plan.notes}
                      </div>
                    )}
                  </div>
                )}

                {/* Inline Add Target Material Form */}
                {isAddingTarget && canEdit && (
                  <div
                    style="background:var(--slot-bg);border:1px solid rgba(24,224,232,0.45);border-radius:9px;padding:10px 12px;margin:8px 0 10px"
                  >
                    <div class="row" style="justify-content:space-between;margin-bottom:8px">
                      <strong style="font-size:0.92rem;color:var(--cyan)">
                        {isEn ? 'Add Target Material (Item / Fluid)' : '添加目标材料（物品 / 流体）'}
                      </strong>
                      <div class="gd-seg">
                        <button
                          type="button"
                          class={`gd-seg-btn ${targetType === 'item' ? 'active' : ''}`}
                          onClick={() => setTargetType('item')}
                        >
                          {isEn ? 'Item' : '物品'}
                        </button>
                        <button
                          type="button"
                          class={`gd-seg-btn ${targetType === 'fluid' ? 'active' : ''}`}
                          onClick={() => {
                            setTargetType('fluid');
                            if (targetAmount < 1000) setTargetAmount(16000);
                          }}
                        >
                          {isEn ? 'Fluid (mB)' : '流体 (mB)'}
                        </button>
                      </div>
                    </div>

                    {bridgeId && (
                      <div style="margin-bottom:8px">
                        <input
                          type="text"
                          style="width:100%;padding:6px 9px;font-size:0.92rem"
                          placeholder={isEn ? 'Search AE2 catalog to auto-fill…' : '搜索 AE2 物品/流体目录快速点选（支持拼音）…'}
                          value={catQuery}
                          onInput={(e) => setCatQuery((e.target as HTMLInputElement).value)}
                          onCompositionEnd={(e) => setCatQuery((e.target as HTMLInputElement).value)}
                        />
                        {searchingCat && <div class="muted" style="font-size:0.85rem;margin-top:4px">{isEn ? 'Searching catalog…' : '检索目录中…'}</div>}
                        {catResults.length > 0 && (
                          <div class="row" style="gap:5px;margin-top:6px;max-height:120px;overflow-y:auto">
                            {catResults.map((it) => (
                              <button
                                key={it.key}
                                type="button"
                                class="btn btn-xs"
                                style="display:inline-flex;align-items:center;gap:5px"
                                onClick={() => pickCatalogItem(it)}
                              >
                                <StackIcon iconKey={it.iconKey} label={it.displayName} size={18} />
                                <span>{it.displayName}</span>
                                <span class="muted mono-sm" style="font-size:0.85rem">
                                  ({formatCompactCount(it.inStock, it.unit)})
                                </span>
                              </button>
                            ))}
                          </div>
                        )}
                      </div>
                    )}

                    <div class="row" style="gap:8px">
                      <input
                        type="text"
                        style="flex:1.2;min-width:150px"
                        placeholder={isEn ? 'Item/Fluid Key (e.g. minecraft:iron_ingot@0)' : '物品/流体 Key（如 minecraft:iron_ingot@0）'}
                        value={targetKey}
                        onInput={(e) => setTargetKey((e.target as HTMLInputElement).value)}
                      />
                      <input
                        type="text"
                        style="flex:1;min-width:140px"
                        placeholder={isEn ? 'Display Name' : '显示名称'}
                        value={targetDisplayName}
                        onInput={(e) => setTargetDisplayName((e.target as HTMLInputElement).value)}
                      />
                      <input
                        type="number"
                        min={1}
                        style="width:110px"
                        value={targetAmount}
                        onInput={(e) => setTargetAmount(Math.max(1, Number((e.target as HTMLInputElement).value) || 1))}
                      />
                      <span class="muted" style="font-size:0.88rem">{targetType === 'fluid' ? 'mB' : isEn ? 'pcs' : '个'}</span>
                      <button
                        type="button"
                        class="btn btn-xs primary"
                        disabled={addingTarget}
                        onClick={() => handleAddTarget(plan.id)}
                      >
                        {addingTarget ? '…' : isEn ? 'Add' : '确认添加'}
                      </button>
                    </div>
                  </div>
                )}

                {/* Target Materials List */}
                {plan.targets.length > 0 && (
                  <div style="display:flex;flex-direction:column;gap:7px;margin-top:8px;padding-top:8px;border-top:1px solid var(--border)">
                    {plan.targets.map((target) => {
                      const pct = !target.stockAvailable
                        ? 0
                        : target.targetAmount > 0
                          ? Math.min(100, Math.round((target.aeStock / target.targetAmount) * 100))
                          : 100;
                      const met = target.stockAvailable && target.shortage <= 0;
                      const barColor = !target.stockAvailable
                        ? 'var(--amber)'
                        : met
                          ? 'var(--green)'
                          : pct >= 50
                            ? 'var(--cyan)'
                            : pct > 0
                              ? 'var(--amber)'
                              : 'var(--red)';

                      return (
                        <div
                          key={target.targetId}
                          style="background:var(--panel-alt);border:1px solid var(--border);border-radius:8px;padding:8px 10px"
                        >
                          <div class="row" style="justify-content:space-between;gap:8px;margin-bottom:6px">
                            <div class="row" style="gap:8px;min-width:0;flex:1;flex-wrap:nowrap">
                              <StackIcon iconKey={target.iconKey} label={target.displayName} size={24} />
                              <div style="min-width:0">
                                <div style="font-weight:600;font-size:0.95rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                  {target.displayName}
                                </div>
                                <div class="muted mono-sm" style="font-size:0.85rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                                  {target.stackType === 'fluid' ? (isEn ? 'Fluid' : '流体') : isEn ? 'Item' : '物品'} · {target.key}
                                </div>
                              </div>
                            </div>

                            <div class="row" style="gap:8px;font-size:0.88rem">
                              <span class="badge b-info mono-sm">
                                {isEn ? 'Target' : '目标'} {formatExactCount(target.targetAmount, target.unit)}
                              </span>
                              {target.stockAvailable ? (
                                <>
                                  <span class="badge mono-sm" style="color:var(--green);border-color:rgba(34,211,155,0.35)">
                                    {isEn ? 'AE Stock' : 'AE 库存'} {formatCompactCount(target.aeStock, target.unit)}
                                  </span>
                                  {met ? (
                                    <span class="gd-pill pill-ok">{isEn ? 'Ready' : '已备齐'}</span>
                                  ) : (
                                    <span class="gd-pill pill-err">
                                      {isEn ? 'Shortage' : '缺口'} {formatExactCount(target.shortage, target.unit)}
                                    </span>
                                  )}
                                </>
                              ) : (
                                <>
                                  <span class="badge b-warn mono-sm">
                                    {isEn ? 'AE Stock Unknown' : 'AE 库存 未知'}
                                  </span>
                                  <span class="gd-pill pill-warn">{isEn ? 'Stock Unknown' : '库存未知'}</span>
                                </>
                              )}

                              <button
                                class="btn btn-xs primary"
                                onClick={() => handleJumpToOrdering(target)}
                              >
                                {isEn ? 'Order in AE' : '去 AE 下单'}
                              </button>

                              {canEdit && (
                                <button
                                  class="btn btn-xs danger"
                                  title={isEn ? 'Remove target' : '移除目标材料'}
                                  onClick={() => handleRemoveTarget(plan.id, target)}
                                >
                                  ✕
                                </button>
                              )}
                            </div>
                          </div>

                          <div class="row" style="gap:8px;align-items:center">
                            <div class="ae-progress-track" style="flex:1;height:6px">
                              <div class="ae-progress-fill" style={`width:${pct}%;background:${barColor}`} />
                            </div>
                            <span class="mono-sm muted" style="font-size:0.85rem;min-width:38px;text-align:right">
                              {target.stockAvailable ? `${pct}%` : '—'}
                            </span>
                          </div>
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
