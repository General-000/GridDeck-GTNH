import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

interface ControllerEntry {
  dim: number;
  x: number;
  y: number;
  z: number;
  drawerCount: number;
  linkingRange: number;
}

interface AdaptiveMatrixEntry {
  dim: number;
  x: number;
  y: number;
  z: number;
  powered: boolean;
  energyStored: number;
  maxEnergy: number;
  costPerTick: number;
  linkedControllers: number;
  unassignedDisplayCount: number;
}

interface DrawerSlotEntry {
  kind: 'item' | 'fluid' | 'essentia' | string;
  name: string;
  amountLong: number;
  capacityLong: number;
  fillPct: number;
}

interface DrawerEntry {
  dim: number;
  x: number;
  y: number;
  z: number;
  type: string;
  locked: boolean;
  voidOverflow: boolean;
  creative: boolean;
  maxStorage: number;
  priority: number;
  slots: DrawerSlotEntry[];
}

interface EnderFrequencyEntry {
  frequency: string;
  locked: boolean;
  voidOverflow: boolean;
  slots: DrawerSlotEntry[];
}

interface DrawersPayload {
  available: boolean;
  timestamp: number;
  controllers: ControllerEntry[];
  adaptiveMatrices: AdaptiveMatrixEntry[];
  drawers: DrawerEntry[];
  enderFrequencies: EnderFrequencyEntry[];
  scannedTileEntities: number;
  truncated: boolean;
  drawersTruncated: boolean;
}

type DrawerTab = 'controllers' | 'drawers' | 'ender';

const INT32_MAX = 2147483647;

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

function formatBigCount(val: number): string {
  if (!Number.isFinite(val)) return '0';
  const abs = Math.abs(val);
  if (abs >= 1e15) return `${(val / 1e15).toFixed(2)}P`;
  if (abs >= 1e12) return `${(val / 1e12).toFixed(2)}T`;
  if (abs >= 1e9) return `${(val / 1e9).toFixed(2)}B`;
  if (abs >= 1e6) return `${(val / 1e6).toFixed(2)}M`;
  if (abs >= 1e4) return `${(val / 1e3).toFixed(1)}K`;
  return Math.trunc(val).toLocaleString();
}

function parseSlots(raw: unknown): DrawerSlotEntry[] {
  return asArr(raw).map((item) => {
    const r = asRec(item);
    return {
      kind: asStr(r.kind, 'item'),
      name: asStr(r.name, ''),
      amountLong: asNum(r.amountLong, 0),
      capacityLong: asNum(r.capacityLong, 0),
      fillPct: asNum(r.fillPct, 0)
    };
  });
}

function parseDrawersPayload(raw: unknown): DrawersPayload {
  const p = asRec(raw);
  return {
    available: Boolean(p.available),
    timestamp: asNum(p.timestamp, Date.now()),
    controllers: asArr(p.controllers).map((it) => {
      const r = asRec(it);
      return {
        dim: asNum(r.dim, 0),
        x: asNum(r.x, 0),
        y: asNum(r.y, 0),
        z: asNum(r.z, 0),
        drawerCount: asNum(r.drawerCount, 0),
        linkingRange: asNum(r.linkingRange, 8)
      };
    }),
    adaptiveMatrices: asArr(p.adaptiveMatrices).map((it) => {
      const r = asRec(it);
      return {
        dim: asNum(r.dim, 0),
        x: asNum(r.x, 0),
        y: asNum(r.y, 0),
        z: asNum(r.z, 0),
        powered: Boolean(r.powered),
        energyStored: asNum(r.energyStored, 0),
        maxEnergy: asNum(r.maxEnergy, 0),
        costPerTick: asNum(r.costPerTick, 0),
        linkedControllers: asNum(r.linkedControllers, 0),
        unassignedDisplayCount: asNum(r.unassignedDisplayCount, 0)
      };
    }),
    drawers: asArr(p.drawers).map((it) => {
      const r = asRec(it);
      return {
        dim: asNum(r.dim, 0),
        x: asNum(r.x, 0),
        y: asNum(r.y, 0),
        z: asNum(r.z, 0),
        type: asStr(r.type, 'Drawer'),
        locked: Boolean(r.locked),
        voidOverflow: Boolean(r.voidOverflow),
        creative: Boolean(r.creative),
        maxStorage: asNum(r.maxStorage, 0),
        priority: asNum(r.priority, 0),
        slots: parseSlots(r.slots)
      };
    }),
    enderFrequencies: asArr(p.enderFrequencies).map((it) => {
      const r = asRec(it);
      return {
        frequency: asStr(r.frequency, ''),
        locked: Boolean(r.locked),
        voidOverflow: Boolean(r.voidOverflow),
        slots: parseSlots(r.slots)
      };
    }),
    scannedTileEntities: asNum(p.scannedTileEntities, 0),
    truncated: Boolean(p.truncated),
    drawersTruncated: Boolean(p.drawersTruncated)
  };
}

function coordKey(dim: number, x: number, y: number, z: number): string {
  return `${dim}:${x}:${y}:${z}`;
}

function slotUnit(kind: string): string {
  if (kind === 'fluid') return ' mB';
  if (kind === 'essentia') return ' Ess';
  return '';
}

function kindBadgeClass(kind: string): string {
  if (kind === 'fluid') return 'badge b-info';
  if (kind === 'essentia') return 'badge b-warn';
  return 'badge';
}

function kindLabel(kind: string, isEn: boolean): string {
  if (kind === 'fluid') return isEn ? 'Fluid' : '流体';
  if (kind === 'essentia') return isEn ? 'Essentia' : '源质';
  return isEn ? 'Item' : '物品';
}

export default function StoragePlusPanel({ hello, lang, browsingMode, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canWrite = !isGuest && !browsingMode;

  const [tab, setTab] = useState<DrawerTab>('controllers');
  const [data, setData] = useState<DrawersPayload | null>(null);
  const [loading, setLoading] = useState(false);
  const [lockingKey, setLockingKey] = useState('');
  const [query, setQuery] = useState('');
  const [kindFilter, setKindFilter] = useState<'all' | 'item' | 'fluid' | 'essentia'>('all');
  const [lockedFilter, setLockedFilter] = useState<'all' | 'locked' | 'unlocked'>('all');
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.storage_plus.drawers', { payload: {} }, 8000);
      setData(parseDrawersPayload(res.payload));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, []);

  async function toggleDrawerLock(d: DrawerEntry) {
    if (!canWrite) return;
    const key = coordKey(d.dim, d.x, d.y, d.z);
    const nextLocked = !d.locked;
    setLockingKey(key);
    setErr('');
    setNotice('');
    try {
      const res = await socket.request(
        'ext.storage_plus.drawer.lock',
        { payload: { dim: d.dim, x: d.x, y: d.y, z: d.z, locked: nextLocked } },
        8000
      );
      const p = asRec(res.payload);
      if (p.ok) {
        const actual = p.locked !== undefined ? Boolean(p.locked) : nextLocked;
        setData((prev) => {
          if (!prev) return prev;
          return {
            ...prev,
            drawers: prev.drawers.map((item) =>
              coordKey(item.dim, item.x, item.y, item.z) === key ? { ...item, locked: actual } : item
            )
          };
        });
        setNotice(
          asStr(p.message) ||
            (isEn
              ? `Drawer D${d.dim} (${d.x}, ${d.y}, ${d.z}) ${actual ? 'locked' : 'unlocked'}.`
              : `抽屉 D${d.dim} (${d.x}, ${d.y}, ${d.z}) 已${actual ? '锁定' : '解锁'}。`)
        );
      } else {
        setErr(asStr(p.message, isEn ? 'Lock operation failed' : '锁定操作失败'));
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLockingKey('');
    }
  }

  const q = query.trim().toLowerCase();

  const filteredControllers = useMemo(() => {
    if (!data) return [];
    if (!q) return data.controllers;
    return data.controllers.filter((c) =>
      `d${c.dim} ${c.x} ${c.y} ${c.z} ${c.drawerCount} ${c.linkingRange}`.toLowerCase().includes(q)
    );
  }, [data, q]);

  const filteredMatrices = useMemo(() => {
    if (!data) return [];
    if (!q) return data.adaptiveMatrices;
    return data.adaptiveMatrices.filter((m) =>
      `d${m.dim} ${m.x} ${m.y} ${m.z} ${m.powered ? 'powered' : 'offline'}`.toLowerCase().includes(q)
    );
  }, [data, q]);

  const filteredDrawers = useMemo(() => {
    if (!data) return [];
    return data.drawers.filter((d) => {
      if (lockedFilter === 'locked' && !d.locked) return false;
      if (lockedFilter === 'unlocked' && d.locked) return false;
      if (kindFilter !== 'all') {
        const hasKind = d.slots.some((s) => s.kind === kindFilter);
        if (!hasKind) return false;
      }
      if (!q) return true;
      const coord = `d${d.dim} ${d.x} ${d.y} ${d.z} ${d.type}`.toLowerCase();
      if (coord.includes(q)) return true;
      return d.slots.some((s) => s.name.toLowerCase().includes(q) || s.kind.toLowerCase().includes(q));
    });
  }, [data, q, kindFilter, lockedFilter]);

  const filteredEnder = useMemo(() => {
    if (!data) return [];
    if (!q) return data.enderFrequencies;
    return data.enderFrequencies.filter((ef) => {
      if (ef.frequency.toLowerCase().includes(q)) return true;
      return ef.slots.some((s) => s.name.toLowerCase().includes(q));
    });
  }, [data, q]);

  const poweredMatrixCount = useMemo(
    () => (data ? data.adaptiveMatrices.filter((m) => m.powered).length : 0),
    [data]
  );

  const big64FluidCount = useMemo(() => {
    if (!data) return 0;
    let cnt = 0;
    for (const d of data.drawers) {
      for (const s of d.slots) {
        if (s.kind === 'fluid' && s.amountLong > INT32_MAX) cnt++;
      }
    }
    return cnt;
  }, [data]);

  return (
    <div>
      {/* Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="storage" size={18} />
            <span>{isEn ? 'Drawers & Adaptive Storage (FunctionalStorage)' : '抽屉与自适应仓储（FunctionalStorage）'}</span>
          </div>
          <div class="muted" style="font-size:0.9rem">
            {isEn
              ? 'Drawer controllers, adaptive matrices, 64-bit long fluid/item/essentia drawers, remote lock control, and global Ender Drawer frequencies.'
              : '抽屉控制器、自适应矩阵、64 位长整型流体/物品/源质抽屉（突破 AE2 存储总线 32 位上限）、远程锁定与全局末影抽屉频率。'}
          </div>
        </div>
        <div class="row">
          <input
            type="search"
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            placeholder={isEn ? 'Search item, fluid, coord, UUID…' : '搜索物品/流体/坐标/末影频率…'}
            style="min-width:210px;font-size:0.9rem"
          />
          <button class="btn primary" disabled={loading} onClick={refresh}>
            <Icon name="refresh" size={14} />
            <span>{loading ? (isEn ? 'Scanning…' : '扫描中…') : isEn ? 'Refresh' : '刷新扫描'}</span>
          </button>
        </div>
      </div>

      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px;font-size:0.9rem">
          {err}
        </div>
      )}
      {notice && (
        <div class="card" style="border-color:var(--green);color:var(--green);padding:9px 14px;font-size:0.9rem">
          {notice}
        </div>
      )}
      {data && !data.available && (
        <div class="card" style="border-color:var(--amber);color:var(--amber);padding:10px 14px;font-size:0.9rem">
          {isEn
            ? 'FunctionalStorage mod is not loaded on this server.'
            : '服务端未加载 FunctionalStorage 模组，抽屉监控处于空闲状态。'}
        </div>
      )}
      {data && (data.truncated || data.drawersTruncated) && (
        <div class="card" style="border-color:var(--amber);color:var(--amber);padding:8px 14px;font-size:0.88rem">
          {isEn
            ? `Safety scan cap reached (scanned ${data.scannedTileEntities} TEs, showing up to 300 drawers).`
            : `已触发单次扫描安全上限（已扫描 ${data.scannedTileEntities} 个方块实体，最多展示 300 个抽屉）。`}
        </div>
      )}

      {/* Top KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Drawer Controllers' : '抽屉控制器'}</div>
          <div class="gd-kpi-big c-cyan">{data?.controllers.length ?? 0}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Adaptive Matrices (Powered)' : '自适应矩阵（已供电）'}</div>
          <div class="gd-kpi-big c-ok">
            {poweredMatrixCount}
            <span class="gd-kpi-unit">/ {data?.adaptiveMatrices.length ?? 0}</span>
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Loaded Drawers (64-bit Fluid)' : '已加载抽屉（超 32 位流体）'}</div>
          <div class="gd-kpi-big">
            {data?.drawers.length ?? 0}
            {big64FluidCount > 0 && <span class="gd-kpi-unit c-accent">({big64FluidCount} 64-bit)</span>}
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Global Ender Frequencies' : '全局末影频率'}</div>
          <div class="gd-kpi-big" style="color:var(--indigo)">{data?.enderFrequencies.length ?? 0}</div>
        </div>
      </div>

      {/* Tabs */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${tab === 'controllers' ? 'active' : ''}`} onClick={() => setTab('controllers')}>
          {isEn ? 'Controllers & Matrices' : '抽屉控制器与矩阵'} (
          {(data?.controllers.length ?? 0) + (data?.adaptiveMatrices.length ?? 0)})
        </button>
        <button class={`gd-tab ${tab === 'drawers' ? 'active' : ''}`} onClick={() => setTab('drawers')}>
          {isEn ? '64-Bit Item / Fluid / Essentia Drawers' : '64 位物品/流体/源质抽屉'} ({data?.drawers.length ?? 0})
        </button>
        <button class={`gd-tab ${tab === 'ender' ? 'active' : ''}`} onClick={() => setTab('ender')}>
          {isEn ? 'Global Ender Drawers' : '全局末影抽屉'} ({data?.enderFrequencies.length ?? 0})
        </button>
      </div>

      {/* TAB 1: Controllers & Adaptive Matrices */}
      {tab === 'controllers' && (
        <div>
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Drawer Controllers' : '抽屉控制器'}</h3>
              <span class="badge b-info">{filteredControllers.length}</span>
            </div>
            {filteredControllers.length === 0 ? (
              <div class="muted" style="padding:18px;text-align:center;font-size:0.9rem">
                {loading
                  ? isEn ? 'Scanning loaded worlds…' : '正在扫描已加载世界…'
                  : isEn ? 'No loaded Drawer Controllers found.' : '当前未检测到已加载的抽屉控制器'}
              </div>
            ) : (
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Coordinate' : '坐标'}</th>
                      <th>{isEn ? 'Linked Drawers' : '已连接抽屉数'}</th>
                      <th>{isEn ? 'Linking Range' : '连接半径'}</th>
                      <th>{isEn ? 'Actions' : '操作'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filteredControllers.map((c) => (
                      <tr key={coordKey(c.dim, c.x, c.y, c.z)}>
                        <td class="mono-sm">
                          D{c.dim} ({c.x}, {c.y}, {c.z})
                        </td>
                        <td class="mono-sm c-cyan">{c.drawerCount}</td>
                        <td class="mono-sm">±{c.linkingRange}</td>
                        <td>
                          {onFocusInRts && (
                            <button
                              class="btn btn-xs"
                              onClick={() =>
                                onFocusInRts({
                                  dim: c.dim,
                                  x: c.x,
                                  y: c.y,
                                  z: c.z,
                                  label: isEn ? `Drawer Controller (${c.drawerCount})` : `抽屉控制器 (${c.drawerCount})`
                                })
                              }
                            >
                              🎯 {isEn ? '3D Locate' : '3D 定位'}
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

          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? 'Adaptive Matrices' : '自适应矩阵（Adaptive Matrix）'}</h3>
              <span class="badge b-ok">{filteredMatrices.length}</span>
            </div>
            {filteredMatrices.length === 0 ? (
              <div class="muted" style="padding:18px;text-align:center;font-size:0.9rem">
                {isEn ? 'No loaded Adaptive Matrices found.' : '当前未检测到已加载的自适应矩阵'}
              </div>
            ) : (
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Coordinate' : '坐标'}</th>
                      <th>{isEn ? 'Power' : '供电状态'}</th>
                      <th>{isEn ? 'Energy Buffer' : '能量缓冲'}</th>
                      <th>{isEn ? 'Cost / t' : '耗电 / t'}</th>
                      <th>{isEn ? 'Linked Controllers' : '已绑控制器'}</th>
                      <th>{isEn ? 'Unassigned Displays' : '未分配展示槽'}</th>
                      <th>{isEn ? 'Actions' : '操作'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {filteredMatrices.map((m) => {
                      const pct = m.maxEnergy > 0 ? Math.min(100, Math.round((m.energyStored * 100) / m.maxEnergy)) : 0;
                      return (
                        <tr key={coordKey(m.dim, m.x, m.y, m.z)}>
                          <td class="mono-sm">
                            D{m.dim} ({m.x}, {m.y}, {m.z})
                          </td>
                          <td>
                            <span class={`badge ${m.powered ? 'b-ok' : 'b-err'}`}>
                              {m.powered ? (isEn ? 'Powered' : '已供电') : isEn ? 'Offline' : '断电'}
                            </span>
                          </td>
                          <td class="mono-sm" title={`${m.energyStored.toLocaleString()} / ${m.maxEnergy.toLocaleString()}`}>
                            {formatBigCount(m.energyStored)} / {formatBigCount(m.maxEnergy)} ({pct}%)
                          </td>
                          <td class="mono-sm">{formatBigCount(m.costPerTick)} /t</td>
                          <td class="mono-sm c-cyan">{m.linkedControllers}</td>
                          <td class="mono-sm">{m.unassignedDisplayCount}</td>
                          <td>
                            {onFocusInRts && (
                              <button
                                class="btn btn-xs"
                                onClick={() =>
                                  onFocusInRts({
                                    dim: m.dim,
                                    x: m.x,
                                    y: m.y,
                                    z: m.z,
                                    label: isEn ? 'Adaptive Matrix' : '自适应矩阵'
                                  })
                                }
                              >
                                🎯 {isEn ? '3D Locate' : '3D 定位'}
                              </button>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </div>
      )}

      {/* TAB 2: 64-Bit Item / Fluid / Essentia Drawers */}
      {tab === 'drawers' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div class="row">
              <h3 style="margin:0">{isEn ? 'Loaded Controllable Drawers' : '64 位物品 / 流体 / 源质抽屉'}</h3>
              <span class="badge b-info">{filteredDrawers.length}</span>
            </div>
            <div class="row">
              <select
                value={kindFilter}
                onChange={(e) => setKindFilter((e.target as HTMLSelectElement).value as 'all' | 'item' | 'fluid' | 'essentia')}
                style="font-size:0.88rem"
              >
                <option value="all">{isEn ? 'All Kinds' : '全部类型'}</option>
                <option value="item">{isEn ? 'Items' : '物品'}</option>
                <option value="fluid">{isEn ? 'Fluids (64-bit)' : '流体 (64 位)'}</option>
                <option value="essentia">{isEn ? 'Essentia' : '源质'}</option>
              </select>
              <select
                value={lockedFilter}
                onChange={(e) => setLockedFilter((e.target as HTMLSelectElement).value as 'all' | 'locked' | 'unlocked')}
                style="font-size:0.88rem"
              >
                <option value="all">{isEn ? 'Lock: All' : '锁定: 全部'}</option>
                <option value="locked">{isEn ? 'Locked Only' : '仅已锁定'}</option>
                <option value="unlocked">{isEn ? 'Unlocked Only' : '仅未锁定'}</option>
              </select>
            </div>
          </div>

          {filteredDrawers.length === 0 ? (
            <div class="muted" style="padding:20px;text-align:center;font-size:0.9rem">
              {isEn ? 'No drawers match the current filter.' : '没有符合当前筛选条件的抽屉'}
            </div>
          ) : (
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Coordinate & Type' : '坐标与型号'}</th>
                    <th>{isEn ? 'Flags' : '属性标记'}</th>
                    <th>{isEn ? 'Stored Slots (64-bit Long)' : '槽位内容（64 位精确容量）'}</th>
                    <th>{isEn ? 'Priority' : '优先级'}</th>
                    <th>{isEn ? 'Actions' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredDrawers.map((d) => {
                    const key = coordKey(d.dim, d.x, d.y, d.z);
                    const busy = lockingKey === key;
                    return (
                      <tr key={key}>
                        <td>
                          <div class="mono-sm">
                            D{d.dim} ({d.x}, {d.y}, {d.z})
                          </div>
                          <div class="muted" style="font-size:0.85rem">
                            {d.type}
                          </div>
                        </td>
                        <td>
                          <div class="row" style="gap:4px">
                            <span class={`badge ${d.locked ? 'b-warn' : ''}`}>
                              {d.locked ? (isEn ? 'Locked' : '已锁定') : isEn ? 'Unlocked' : '未锁定'}
                            </span>
                            {d.voidOverflow && <span class="badge b-err">{isEn ? 'Void' : '虚空销毁'}</span>}
                            {d.creative && <span class="badge b-ok">{isEn ? 'Creative' : '创造'}</span>}
                          </div>
                        </td>
                        <td>
                          {d.slots.length === 0 ? (
                            <span class="muted" style="font-size:0.86rem">
                              {isEn ? '(Empty)' : '（空）'}
                            </span>
                          ) : (
                            <div style="display:flex;flex-direction:column;gap:4px">
                              {d.slots.map((s, idx) => (
                                <div key={idx} class="row" style="gap:6px;font-size:0.88rem">
                                  <span class={kindBadgeClass(s.kind)}>{kindLabel(s.kind, isEn)}</span>
                                  <span style="font-weight:600">{s.name || (isEn ? '(Empty)' : '（空）')}</span>
                                  <span
                                    class="mono-sm c-cyan"
                                    title={`${s.amountLong.toLocaleString()} / ${s.capacityLong.toLocaleString()}${slotUnit(s.kind)}`}
                                  >
                                    {formatBigCount(s.amountLong)}
                                    {s.capacityLong > 0 ? ` / ${formatBigCount(s.capacityLong)}` : ''}
                                    {slotUnit(s.kind)}
                                  </span>
                                  {s.capacityLong > 0 && <span class="muted" style="font-size:0.85rem">({s.fillPct.toFixed(1)}%)</span>}
                                  {s.kind === 'fluid' && s.amountLong > INT32_MAX && (
                                    <span class="badge b-ok">64-bit</span>
                                  )}
                                </div>
                              ))}
                            </div>
                          )}
                        </td>
                        <td class="mono-sm">{d.priority}</td>
                        <td>
                          <div class="row" style="gap:5px">
                            <button
                              class={`btn btn-xs ${d.locked ? 'accent' : ''}`}
                              disabled={!canWrite || busy}
                              title={
                                !canWrite
                                  ? isEn ? 'Read-only mode (guest or browsing)' : '只读模式（访客或浏览模式禁止修改）'
                                  : ''
                              }
                              onClick={() => toggleDrawerLock(d)}
                            >
                              {busy ? '…' : d.locked ? (isEn ? 'Unlock' : '解锁') : isEn ? 'Lock' : '锁定'}
                            </button>
                            {onFocusInRts && (
                              <button
                                class="btn btn-xs"
                                onClick={() =>
                                  onFocusInRts({
                                    dim: d.dim,
                                    x: d.x,
                                    y: d.y,
                                    z: d.z,
                                    label: d.slots[0]?.name ? `${d.type}: ${d.slots[0].name}` : d.type
                                  })
                                }
                              >
                                🎯 {isEn ? '3D Locate' : '3D 定位'}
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

      {/* TAB 3: Global Ender Drawers */}
      {tab === 'ender' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <h3 style="margin:0">{isEn ? 'Global Ender Drawer Frequencies' : '全局末影抽屉频率库存'}</h3>
            <span class="badge b-info">{filteredEnder.length}</span>
          </div>
          {filteredEnder.length === 0 ? (
            <div class="muted" style="padding:20px;text-align:center;font-size:0.9rem">
              {isEn ? 'No Ender Drawer frequencies recorded in world save.' : '当前世界存档中未检测到末影抽屉频率'}
            </div>
          ) : (
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Frequency UUID' : '末影频率 UUID'}</th>
                    <th>{isEn ? 'Flags' : '标记'}</th>
                    <th>{isEn ? 'Stored Contents' : '库存内容'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredEnder.map((ef) => (
                    <tr key={ef.frequency}>
                      <td class="mono-sm" title={ef.frequency}>
                        {ef.frequency}
                      </td>
                      <td>
                        <div class="row" style="gap:4px">
                          {ef.locked && <span class="badge b-warn">{isEn ? 'Locked' : '锁定'}</span>}
                          {ef.voidOverflow && <span class="badge b-err">{isEn ? 'Void' : '虚空'}</span>}
                          {!ef.locked && !ef.voidOverflow && <span class="muted">—</span>}
                        </div>
                      </td>
                      <td>
                        {ef.slots.length === 0 ? (
                          <span class="muted" style="font-size:0.86rem">
                            {isEn ? '(Empty)' : '（空）'}
                          </span>
                        ) : (
                          <div style="display:flex;flex-direction:column;gap:4px">
                            {ef.slots.map((s, idx) => (
                              <div key={idx} class="row" style="gap:6px;font-size:0.88rem">
                                <span class={kindBadgeClass(s.kind)}>{kindLabel(s.kind, isEn)}</span>
                                <span style="font-weight:600">{s.name}</span>
                                <span
                                  class="mono-sm c-cyan"
                                  title={`${s.amountLong.toLocaleString()} / ${s.capacityLong.toLocaleString()}${slotUnit(s.kind)}`}
                                >
                                  {formatBigCount(s.amountLong)}
                                  {s.capacityLong > 0 ? ` / ${formatBigCount(s.capacityLong)}` : ''}
                                  {slotUnit(s.kind)}
                                </span>
                                {s.capacityLong > 0 && <span class="muted" style="font-size:0.85rem">({s.fillPct.toFixed(1)}%)</span>}
                              </div>
                            ))}
                          </div>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
