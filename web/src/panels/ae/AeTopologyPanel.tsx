import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { labelNetStatus } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { GtnlWirelessMeCard } from '../addons/GtnlWidgets';
import { AeAddonsTopologyCard, InfinityCellAuditCard } from '../addons/StoragePlusWidgets';
import { ProgHatchesDiagnosticsCard } from '../addons/AddonsWidgets';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface DevicePoint {
  name: string;
  role: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  side: number;
  active: boolean;
  meetsChannel: boolean;
  usedChannels: number;
  maxChannels: number;
}

interface RolePod {
  role: string;
  label: string;
  count: number;
  onlineCount: number;
  channelIssues: number;
  usedChannels: number;
  devices: DevicePoint[];
}

interface SpatialZone {
  zoneId: string;
  dim: number;
  chunkX: number;
  chunkZ: number;
  centerX: number;
  centerY: number;
  centerZ: number;
  deviceCount: number;
  channels: number;
  channelIssues: number;
  summary: string;
  roleCounts: Record<string, number>;
}

interface P2pEndpoint {
  dim: number;
  x: number;
  y: number;
  z: number;
  side: number;
  customName: string;
  active: boolean;
  meetsChannel: boolean;
  usedChannels: number;
}

interface P2pTunnelPair {
  freq: string;
  type: string;
  customName: string;
  bound: boolean;
  inputs: P2pEndpoint[];
  outputs: P2pEndpoint[];
}

interface MapDevice {
  id: string;
  role: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  blockCount: number;
  coords: Array<{ x: number; y: number; z: number }>;
  active: boolean;
  meetsChannel: boolean;
  usedChannels: number;
}

interface TopologyData {
  bridgeId: string;
  name: string;
  active: boolean;
  powered: boolean;
  controllerState: string;
  networkBooting: boolean;
  totalNodes: number;
  scannedNodes: number;
  truncated: boolean;
  cableCount: number;
  channelIssueCount: number;
  totalUsedChannels: number;
  bounds: { minX: number; maxX: number; minZ: number; maxZ: number };
  pods: RolePod[];
  spatialZones: SpatialZone[];
  p2pTunnels: P2pTunnelPair[];
  mapDevices: MapDevice[];
  updatedAt: number;
}

type TopoView = 'budget' | 'spatial' | 'p2p' | 'map2d';

const ROLE_META: Record<string, { zh: string; en: string; color: string }> = {
  controllers: { zh: 'ME 控制器', en: 'Controllers', color: '#c084fc' },
  interfaces: { zh: 'ME 接口', en: 'ME Interfaces', color: '#18e0e8' },
  drives: { zh: '驱动器', en: 'ME Drives', color: '#22d39b' },
  cpus: { zh: '合成处理器', en: 'Crafting CPUs', color: '#f5b942' },
  buses: { zh: '总线', en: 'I/O Buses', color: '#60a5fa' },
  terminals: { zh: '终端', en: 'Terminals', color: '#38bdf8' },
  p2p: { zh: 'P2P 通道', en: 'P2P Tunnels', color: '#fb7185' },
  storage: { zh: '存储单元', en: 'Storage', color: '#34d399' },
  power: { zh: '能源节点', en: 'Power', color: '#facc15' },
  other: { zh: '其他节点', en: 'Other', color: '#94a3b8' }
};

function roleLabel(role: string, isEn: boolean): string {
  const m = ROLE_META[role];
  return m ? (isEn ? m.en : m.zh) : role;
}

function roleColor(role: string): string {
  return ROLE_META[role]?.color || '#94a3b8';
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

function parseTopology(payload: unknown): TopologyData {
  const p = asRec(payload);
  const b = asRec(p.bounds);
  const pods: RolePod[] = asArr(p.pods).map((it) => {
    const r = asRec(it);
    return {
      role: asStr(r.role, 'other'),
      label: asStr(r.label, asStr(r.role, 'other')),
      count: asNum(r.count, 0),
      onlineCount: asNum(r.onlineCount, 0),
      channelIssues: asNum(r.channelIssues, 0),
      usedChannels: asNum(r.usedChannels, 0),
      devices: asArr(r.devices).map((d) => {
        const dr = asRec(d);
        return {
          name: asStr(dr.name, 'ME Node'),
          role: asStr(dr.role, asStr(r.role, 'other')),
          dim: asNum(dr.dim, 0),
          x: asNum(dr.x, 0),
          y: asNum(dr.y, 0),
          z: asNum(dr.z, 0),
          side: asNum(dr.side, -1),
          active: Boolean(dr.active),
          meetsChannel: dr.meetsChannel !== undefined ? Boolean(dr.meetsChannel) : true,
          usedChannels: asNum(dr.usedChannels, 0),
          maxChannels: asNum(dr.maxChannels, 0)
        };
      })
    };
  });

  const spatialZones: SpatialZone[] = asArr(p.spatialZones).map((it, idx) => {
    const r = asRec(it);
    const rcRaw = asRec(r.roleCounts);
    const roleCounts: Record<string, number> = {};
    for (const [k, v] of Object.entries(rcRaw)) roleCounts[k] = asNum(v, 0);
    return {
      zoneId: asStr(r.zoneId, `z-${idx}`),
      dim: asNum(r.dim, 0),
      chunkX: asNum(r.chunkX, 0),
      chunkZ: asNum(r.chunkZ, 0),
      centerX: asNum(r.centerX, 0),
      centerY: asNum(r.centerY, 64),
      centerZ: asNum(r.centerZ, 0),
      deviceCount: asNum(r.deviceCount, 0),
      channels: asNum(r.channels, 0),
      channelIssues: asNum(r.channelIssues, 0),
      summary: asStr(r.summary, ''),
      roleCounts
    };
  });

  const parseEp = (arr: unknown): P2pEndpoint[] =>
    asArr(arr).map((e) => {
      const r = asRec(e);
      return {
        dim: asNum(r.dim, 0),
        x: asNum(r.x, 0),
        y: asNum(r.y, 0),
        z: asNum(r.z, 0),
        side: asNum(r.side, -1),
        customName: asStr(r.customName, ''),
        active: Boolean(r.active),
        meetsChannel: r.meetsChannel !== undefined ? Boolean(r.meetsChannel) : true,
        usedChannels: asNum(r.usedChannels, 0)
      };
    });

  const p2pTunnels: P2pTunnelPair[] = asArr(p.p2pTunnels).map((it) => {
    const r = asRec(it);
    return {
      freq: asStr(r.freq, '0x0000'),
      type: asStr(r.type, 'ME'),
      customName: asStr(r.customName, ''),
      bound: Boolean(r.bound),
      inputs: parseEp(r.inputs),
      outputs: parseEp(r.outputs)
    };
  });

  const mapDevices: MapDevice[] = asArr(p.mapDevices).map((it, idx) => {
    const r = asRec(it);
    return {
      id: asStr(r.id, `md-${idx}`),
      role: asStr(r.role, 'other'),
      name: asStr(r.name, 'ME Device'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      blockCount: Math.max(1, asNum(r.blockCount, 1)),
      coords: asArr(r.coords).map((c) => {
        const cr = asRec(c);
        return { x: asNum(cr.x, 0), y: asNum(cr.y, 0), z: asNum(cr.z, 0) };
      }),
      active: Boolean(r.active),
      meetsChannel: r.meetsChannel !== undefined ? Boolean(r.meetsChannel) : true,
      usedChannels: asNum(r.usedChannels, 0)
    };
  });

  return {
    bridgeId: asStr(p.bridgeId, ''),
    name: asStr(p.name, ''),
    active: Boolean(p.active),
    powered: Boolean(p.powered),
    controllerState: asStr(p.controllerState, 'UNKNOWN'),
    networkBooting: Boolean(p.networkBooting),
    totalNodes: asNum(p.totalNodes, 0),
    scannedNodes: asNum(p.scannedNodes, 0),
    truncated: Boolean(p.truncated),
    cableCount: asNum(p.cableCount, 0),
    channelIssueCount: asNum(p.channelIssueCount, 0),
    totalUsedChannels: asNum(p.totalUsedChannels, 0),
    bounds: {
      minX: asNum(b.minX, -32),
      maxX: asNum(b.maxX, 32),
      minZ: asNum(b.minZ, -32),
      maxZ: asNum(b.maxZ, 32)
    },
    pods,
    spatialZones,
    p2pTunnels,
    mapDevices,
    updatedAt: asNum(p.updatedAt, Date.now())
  };
}

function csvEscape(v: unknown): string {
  const s = String(v ?? '');
  if (s.includes(',') || s.includes('"') || s.includes('\n')) {
    return `"${s.replace(/"/g, '""')}"`;
  }
  return s;
}

export default function AeTopologyPanel({ hello, lang, browsingMode, selectedNetworkId, onSelectNetwork, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const caps = useMemo(() => new Set(hello?.capabilities || []), [hello?.capabilities]);
  const hasGtnlWirelessMe = caps.has('ext.gtnl.wireless_me');
  const hasInfinityCell = caps.has('ext.storage_plus.infinitycell');
  const hasAeWireless = caps.has('ext.storage_plus.wireless');
  const hasProgHatch = caps.has('ext.addons.proghatch');
  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [topo, setTopo] = useState<TopologyData | null>(null);
  const [view, setView] = useState<TopoView>('budget');
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');

  // Drawer state
  const [selectedPod, setSelectedPod] = useState<RolePod | null>(null);
  const [selectedMapDev, setSelectedMapDev] = useState<MapDevice | null>(null);

  // P2P search
  const [p2pQuery, setP2pQuery] = useState('');

  // 2D Map interactive pan / zoom / overlay opacity / filters
  const [mapZoom, setMapZoom] = useState(1);
  const [mapPan, setMapPan] = useState<{ x: number; y: number }>({ x: 0, y: 0 });
  const [overlayOpacity, setOverlayOpacity] = useState(85);
  const [selectedDim, setSelectedDim] = useState<number | 'all'>('all');
  const [hiddenRoles, setHiddenRoles] = useState<Set<string>>(() => new Set());
  const draggingRef = useRef<{ active: boolean; startX: number; startY: number; origX: number; origY: number }>({
    active: false,
    startX: 0,
    startY: 0,
    origX: 0,
    origY: 0
  });
  const mapWrapRef = useRef<HTMLDivElement | null>(null);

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
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  async function refresh(targetBridge = bridgeId) {
    if (!targetBridge) return;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.topology.snapshot', { payload: { bridgeId: targetBridge } }, 10000);
      const parsed = parseTopology(res.payload);
      setTopo(parsed);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    setSelectedPod(null);
    setSelectedMapDev(null);
    setMapZoom(1);
    setMapPan({ x: 0, y: 0 });
    refresh(bridgeId);
  }, [bridgeId]);

  // Attach non-passive wheel listener to prevent page scrolling when zooming 2D map!
  useEffect(() => {
    const el = mapWrapRef.current;
    if (!el || view !== 'map2d') return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const factor = e.deltaY < 0 ? 1.18 : 1 / 1.18;
      setMapZoom((z) => Math.max(0.35, Math.min(12, z * factor)));
    };
    el.addEventListener('wheel', onWheel, { passive: false });
    return () => el.removeEventListener('wheel', onWheel);
  }, [view]);

  const controllerBlocks = useMemo(() => {
    if (!topo) return 0;
    const pod = topo.pods.find((p) => p.role === 'controllers');
    if (pod) return pod.count;
    return topo.mapDevices.filter((d) => d.role === 'controllers').reduce((a, d) => a + d.blockCount, 0);
  }, [topo]);

  // View 1: Role Pods to render in Channel Budget SVG
  const budgetPods = useMemo(() => {
    if (!topo) return [];
    const preferredOrder = ['interfaces', 'drives', 'cpus', 'buses', 'terminals', 'p2p', 'storage', 'power', 'other'];
    const byRole = new Map<string, RolePod>();
    for (const p of topo.pods) {
      if (p.role === 'controllers') continue;
      byRole.set(p.role, p);
    }
    const list: RolePod[] = [];
    for (const r of preferredOrder) {
      const pod = byRole.get(r);
      if (pod && pod.count > 0) list.push(pod);
    }
    for (const p of topo.pods) {
      if (p.role !== 'controllers' && !preferredOrder.includes(p.role) && p.count > 0) list.push(p);
    }
    return list;
  }, [topo]);

  // View 3: Filtered P2P tunnels + CSV export
  const filteredP2p = useMemo(() => {
    if (!topo) return [];
    const q = p2pQuery.trim().toLowerCase();
    if (!q) return topo.p2pTunnels;
    return topo.p2pTunnels.filter((t) => {
      if (t.freq.toLowerCase().includes(q) || t.type.toLowerCase().includes(q) || t.customName.toLowerCase().includes(q)) return true;
      for (const ep of [...t.inputs, ...t.outputs]) {
        if (`${ep.dim} ${ep.x} ${ep.y} ${ep.z} ${ep.customName}`.toLowerCase().includes(q)) return true;
      }
      return false;
    });
  }, [topo, p2pQuery]);

  function exportP2pCsv() {
    if (!topo) return;
    const rows: string[] = [
      ['Frequency', 'Type', 'CustomName', 'Bound', 'Direction', 'Dim', 'X', 'Y', 'Z', 'Side', 'Active', 'UsedChannels'].join(',')
    ];
    for (const pair of filteredP2p) {
      const emit = (dir: string, eps: P2pEndpoint[]) => {
        for (const ep of eps) {
          rows.push(
            [
              pair.freq,
              pair.type,
              ep.customName || pair.customName,
              pair.bound ? 'true' : 'false',
              dir,
              ep.dim,
              ep.x,
              ep.y,
              ep.z,
              ep.side,
              ep.active ? 'true' : 'false',
              ep.usedChannels
            ].map(csvEscape).join(',')
          );
        }
      };
      emit('INPUT', pair.inputs);
      emit('OUTPUT', pair.outputs);
      if (pair.inputs.length === 0 && pair.outputs.length === 0) {
        rows.push([pair.freq, pair.type, pair.customName, 'false', 'NONE', '', '', '', '', '', '', ''].map(csvEscape).join(','));
      }
    }
    const blob = new Blob(['\uFEFF' + rows.join('\n')], { type: 'text/csv;charset=utf-8;' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `ae-p2p-tunnels-${bridgeId || 'network'}.csv`;
    a.click();
    URL.revokeObjectURL(url);
  }

  // View 4: 2D Map dimensions & devices
  const mapDims = useMemo(() => {
    if (!topo) return [];
    const s = new Set<number>();
    for (const d of topo.mapDevices) s.add(d.dim);
    return Array.from(s).sort((a, b) => a - b);
  }, [topo]);

  const visibleMapDevices = useMemo(() => {
    if (!topo) return [];
    return topo.mapDevices.filter((d) => {
      if (selectedDim !== 'all' && d.dim !== selectedDim) return false;
      if (hiddenRoles.has(d.role)) return false;
      return true;
    });
  }, [topo, selectedDim, hiddenRoles]);

  const mapBounds = useMemo(() => {
    if (visibleMapDevices.length === 0) {
      return { minX: -32, maxX: 32, minZ: -32, maxZ: 32 };
    }
    let minX = Infinity, maxX = -Infinity, minZ = Infinity, maxZ = -Infinity;
    for (const d of visibleMapDevices) {
      if (d.x < minX) minX = d.x;
      if (d.x > maxX) maxX = d.x;
      if (d.z < minZ) minZ = d.z;
      if (d.z > maxZ) maxZ = d.z;
    }
    const padX = Math.max(8, Math.round((maxX - minX) * 0.14));
    const padZ = Math.max(8, Math.round((maxZ - minZ) * 0.14));
    return { minX: minX - padX, maxX: maxX + padX, minZ: minZ - padZ, maxZ: maxZ + padZ };
  }, [visibleMapDevices]);

  const MAP_W = 820;
  const MAP_H = 480;

  function worldToMap(wx: number, wz: number): { sx: number; sy: number } {
    const spanX = Math.max(16, mapBounds.maxX - mapBounds.minX);
    const spanZ = Math.max(16, mapBounds.maxZ - mapBounds.minZ);
    const scale = Math.min((MAP_W - 80) / spanX, (MAP_H - 80) / spanZ);
    const cx = (mapBounds.minX + mapBounds.maxX) / 2;
    const cz = (mapBounds.minZ + mapBounds.maxZ) / 2;
    const sx = MAP_W / 2 + (wx - cx) * scale * mapZoom + mapPan.x;
    const sy = MAP_H / 2 + (wz - cz) * scale * mapZoom + mapPan.y;
    return { sx, sy };
  }

  function handleMapMouseDown(e: MouseEvent) {
    if (e.button !== 0) return;
    draggingRef.current = {
      active: true,
      startX: e.clientX,
      startY: e.clientY,
      origX: mapPan.x,
      origY: mapPan.y
    };
  }

  function handleMapMouseMove(e: MouseEvent) {
    if (!draggingRef.current.active) return;
    const dx = e.clientX - draggingRef.current.startX;
    const dy = e.clientY - draggingRef.current.startY;
    setMapPan({ x: draggingRef.current.origX + dx, y: draggingRef.current.origY + dy });
  }

  function handleMapMouseUp() {
    draggingRef.current.active = false;
  }

  function controllerBadgeClass(st: string): string {
    const u = (st || '').toUpperCase();
    if (u.includes('CONFLICT') || u.includes('ERROR')) return 'gd-pill pill-err';
    if (u.includes('NO_CONTROLLER') || u.includes('BOOT')) return 'gd-pill pill-warn';
    if (u.includes('NORMAL') || u.includes('ONLINE') || u.includes('ACTIVE')) return 'gd-pill pill-ok';
    return 'badge b-info';
  }

  function controllerStateLabel(st: string): string {
    if (isEn) return st || 'UNKNOWN';
    const u = (st || '').toUpperCase();
    if (u === 'NORMAL' || u === 'ONLINE' || u === 'ACTIVE' || u === 'CONTROLLER_ONLINE') return '正常在线';
    if (u === 'NO_CONTROLLER') return '无控制器';
    if (u.includes('CONFLICT')) return '控制器冲突';
    if (u.includes('BOOT')) return '网络启动中';
    if (u === 'OFFLINE') return '离线';
    if (!u || u === 'UNKNOWN') return '未知';
    return labelNetStatus(lang, st);
  }

  // Channel Budget SVG layout calculation
  const budgetSvg = useMemo(() => {
    const pods = budgetPods;
    const trunkCount = Math.max(1, Math.min(6, Math.ceil((topo?.totalUsedChannels || 1) / 32)));
    const laneCount = Math.min(8, Math.max(4, pods.length));
    const podCount = Math.max(1, pods.length);
    const svgH = Math.max(380, podCount * 60 + 70);
    const svgW = 860;
    const midY = svgH / 2 + 10;

    const trunks = Array.from({ length: trunkCount }, (_, i) => {
      const y = trunkCount === 1 ? midY : 76 + (i / (trunkCount - 1)) * (svgH - 136);
      const load = Math.max(0, Math.min(32, (topo?.totalUsedChannels || 0) - i * 32));
      return { id: i, x: 245, y, load };
    });

    const lanes = Array.from({ length: laneCount }, (_, i) => {
      const y = laneCount === 1 ? midY : 60 + (i / (laneCount - 1)) * (svgH - 104);
      return { id: i, x: 455, y, parentIdx: i % trunkCount };
    });

    const podNodes = pods.map((pod, i) => {
      const y = podCount === 1 ? midY : 60 + (i / Math.max(1, podCount - 1)) * (svgH - 104);
      return { pod, x: 645, y, laneIdx: i % laneCount };
    });

    return { svgW, svgH, midY, trunks, lanes, podNodes };
  }, [budgetPods, topo]);

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="topology" size={18} />
            <span>{isEn ? 'AE2 Network Topology (4-View Inspector)' : 'AE2 网络拓扑分析中心（4 视图）'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Channel budget diagram, chunk spatial zones, P2P tunnel frequency table (CSV export), and 2D AE overlay map with 3D RTS jump.'
              : '频道预算逻辑图、区块空间分区、P2P 频率配对表（支持 CSV 导出）与 2D 世界地图 AE 透视层，全视图支持一键 3D RTS 定位。'}
          </div>
        </div>
        <div class="row">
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
          <button class="btn primary" disabled={loading || !bridgeId} onClick={() => refresh(bridgeId)}>
            {loading ? (isEn ? 'Scanning…' : '扫描中…') : (isEn ? 'Scan Topology' : '重新扫描拓扑')}
          </button>
        </div>
      </div>

      {err && <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>}
      {topo?.truncated && (
        <div class="card" style="border-color:var(--amber);color:var(--amber);padding:9px 14px">
          {isEn
            ? `Topology snapshot scanned ${topo.scannedNodes} of ${topo.totalNodes} grid nodes (safety cap applied).`
            : `拓扑扫描触发单次安全上限：已采样 ${topo.scannedNodes} / ${topo.totalNodes} 个节点。`}
        </div>
      )}

      {/* Top Summary KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-6" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Controller State' : '控制器状态'}</div>
          <div style="margin-top:4px">
            <span class={controllerBadgeClass(topo?.controllerState || 'UNKNOWN')}>
              {controllerStateLabel(topo?.controllerState || 'UNKNOWN')}
            </span>
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total Grid Nodes' : '总网络节点'}</div>
          <div class="gd-kpi-big c-cyan">{topo?.totalNodes ?? 0}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Used Channels' : '已用频道总计'}</div>
          <div class="gd-kpi-big">{topo?.totalUsedChannels ?? 0}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Controller Blocks' : '控制器方块数'}</div>
          <div class="gd-kpi-big" style="color:#c084fc">{controllerBlocks}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'P2P Frequencies' : 'P2P 频率对数'}</div>
          <div class="gd-kpi-big" style="color:#fb7185">{topo?.p2pTunnels.length ?? 0}</div>
        </div>
        <div class="gd-kpi-card" style={(topo?.channelIssueCount || 0) > 0 ? 'border-color:var(--red)' : ''}>
          <div class="gd-kpi-label">{isEn ? 'Channel Issues' : '频道异常设备'}</div>
          <div class={`gd-kpi-big ${(topo?.channelIssueCount || 0) > 0 ? 'c-err' : 'c-ok'}`}>
            {topo?.channelIssueCount ?? 0}
          </div>
        </div>
      </div>

      {/* 4 View Tabs */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${view === 'budget' ? 'active' : ''}`} onClick={() => setView('budget')}>
          ① {isEn ? 'Channel Budget Diagram' : '频道预算逻辑图'}
        </button>
        <button class={`gd-tab ${view === 'spatial' ? 'active' : ''}`} onClick={() => setView('spatial')}>
          ② {isEn ? 'Spatial Zones' : '空间分区'} ({topo?.spatialZones.length || 0})
        </button>
        <button class={`gd-tab ${view === 'p2p' ? 'active' : ''}`} onClick={() => setView('p2p')}>
          ③ {isEn ? 'P2P Frequencies' : 'P2P 频道表'} ({topo?.p2pTunnels.length || 0})
        </button>
        <button class={`gd-tab ${view === 'map2d' ? 'active' : ''}`} onClick={() => setView('map2d')}>
          ④ {isEn ? '2D World Map & AE Overlay' : '2D 世界地图与 AE 透视层'} ({topo?.mapDevices.length || 0})
        </button>
      </div>

      {/* VIEW 1: Channel Budget Logical Diagram SVG */}
      {view === 'budget' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div>
              <h3 style="margin:0">{isEn ? 'Channel Budget Logical Hierarchy' : 'ME 频道预算逻辑流向图'}</h3>
              <div class="muted" style="font-size:0.88rem">
                {isEn
                  ? 'Controller Core → 32-Ch Dense Trunks → 4×8 Smart Lanes → Role Pods. Click any Role Pod to inspect devices & jump to 3D RTS.'
                  : 'ME 控制器核心 → 32 频道致密干线 → 4×8 智能车道 → 设备角色舱。点击任意角色舱展开右侧设备清单并支持 3D 定位。'}
              </div>
            </div>
            <span class="badge b-info">{topo?.cableCount || 0} {isEn ? 'cables' : '根线缆'}</span>
          </div>

          {!topo || budgetPods.length === 0 ? (
            <div class="muted" style="text-align:center;padding:36px">
              {loading ? (isEn ? 'Scanning grid topology…' : '正在扫描网络拓扑…') : (isEn ? 'No active ME device pods found.' : '当前网络未检测到活跃设备角色舱')}
            </div>
          ) : (
            <div style="overflow-x:auto">
              <svg
                viewBox={`0 0 ${budgetSvg.svgW} ${budgetSvg.svgH}`}
                style="width:100%;min-width:720px;height:auto;display:block;background:#080e1a;border:1px solid var(--border);border-radius:10px"
              >
                {/* Column Headers */}
                <text x="88" y="22" text-anchor="middle" fill="#7f9bb8" font-size="11" font-weight="700">
                  {isEn ? 'CONTROLLER CORE' : 'ME 控制器核心'}
                </text>
                <text x="285" y="22" text-anchor="middle" fill="#7f9bb8" font-size="11" font-weight="700">
                  {isEn ? '32-CH DENSE TRUNKS' : '32 频道致密干线'}
                </text>
                <text x="495" y="22" text-anchor="middle" fill="#7f9bb8" font-size="11" font-weight="700">
                  {isEn ? '4×8 SMART LANES' : '4×8 智能车道'}
                </text>
                <text x="735" y="22" text-anchor="middle" fill="#7f9bb8" font-size="11" font-weight="700">
                  {isEn ? 'ROLE PODS (CLICK)' : '设备角色舱 (点击查看)'}
                </text>

                {/* Curves: Core -> Trunks */}
                {budgetSvg.trunks.map((tr) => (
                  <path
                    key={`c-t-${tr.id}`}
                    d={`M 156 ${budgetSvg.midY} C 195 ${budgetSvg.midY}, 205 ${tr.y}, 235 ${tr.y}`}
                    fill="none"
                    stroke="#c084fc"
                    stroke-width="2.4"
                    stroke-opacity="0.65"
                  />
                ))}

                {/* Curves: Trunks -> Lanes */}
                {budgetSvg.lanes.map((ln) => {
                  const parent = budgetSvg.trunks[ln.parentIdx] || budgetSvg.trunks[0];
                  return (
                    <path
                      key={`t-l-${ln.id}`}
                      d={`M 340 ${parent.y} C 385 ${parent.y}, 395 ${ln.y}, 442 ${ln.y}`}
                      fill="none"
                      stroke="#18e0e8"
                      stroke-width="1.6"
                      stroke-opacity="0.55"
                    />
                  );
                })}

                {/* Curves: Lanes -> Role Pods */}
                {budgetSvg.podNodes.map((pn) => {
                  const ln = budgetSvg.lanes[pn.laneIdx] || budgetSvg.lanes[0];
                  const col = roleColor(pn.pod.role);
                  return (
                    <path
                      key={`l-p-${pn.pod.role}`}
                      d={`M 545 ${ln.y} C 588 ${ln.y}, 595 ${pn.y}, 635 ${pn.y}`}
                      fill="none"
                      stroke={col}
                      stroke-width="1.8"
                      stroke-opacity="0.7"
                    />
                  );
                })}

                {/* Core Hub Node */}
                <g
                  style="cursor:pointer"
                  onClick={() => {
                    const cPod = topo.pods.find((p) => p.role === 'controllers');
                    if (cPod) {
                      setSelectedMapDev(null);
                      setSelectedPod(cPod);
                    }
                  }}
                >
                  <rect
                    x="20"
                    y={budgetSvg.midY - 46}
                    width="136"
                    height="92"
                    rx="12"
                    fill="#12172b"
                    stroke="#c084fc"
                    stroke-width="2"
                  />
                  <text x="88" y={budgetSvg.midY - 18} text-anchor="middle" fill="#e6f1fa" font-size="13" font-weight="700">
                    {isEn ? 'ME Controller' : 'ME 控制器'}
                  </text>
                  <text x="88" y={budgetSvg.midY + 2} text-anchor="middle" fill="#c084fc" font-size="11" font-family="ui-monospace, Consolas, monospace">
                    {controllerBlocks} {isEn ? 'blocks' : '方块'}
                  </text>
                  <text x="88" y={budgetSvg.midY + 22} text-anchor="middle" fill="#22d39b" font-size="11" font-family="ui-monospace, Consolas, monospace">
                    {topo.totalUsedChannels} {isEn ? 'ch' : '频道'}
                  </text>
                </g>

                {/* Dense 32 Trunks */}
                {budgetSvg.trunks.map((tr) => {
                  const pct = Math.min(1, tr.load / 32);
                  return (
                    <g key={`tr-${tr.id}`}>
                      <rect x="235" y={tr.y - 18} width="105" height="36" rx="7" fill="#0d1624" stroke="#18e0e8" stroke-width="1.3" />
                      <text x="287" y={tr.y - 3} text-anchor="middle" fill="#e6f1fa" font-size="11" font-weight="600">
                        {isEn ? `Dense #${tr.id + 1}` : `致密干 #${tr.id + 1}`}
                      </text>
                      <rect x="245" y={tr.y + 5} width="85" height="6" rx="3" fill="#193047" />
                      <rect x="245" y={tr.y + 5} width={Math.max(4, pct * 85)} height="6" rx="3" fill={pct > 0.9 ? '#f5b942' : '#18e0e8'} />
                    </g>
                  );
                })}

                {/* 4x8 Smart Lanes */}
                {budgetSvg.lanes.map((ln) => (
                  <g key={`ln-${ln.id}`}>
                    <rect x="442" y={ln.y - 14} width="103" height="28" rx="6" fill="#0b1322" stroke="#304569" stroke-width="1.2" />
                    <text x="493" y={ln.y + 4} text-anchor="middle" fill="#94a3b8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                      {isEn ? `8-ch Lane ${ln.id + 1}` : `8 频道车道 #${ln.id + 1}`}
                    </text>
                  </g>
                ))}

                {/* Clickable Role Pods */}
                {budgetSvg.podNodes.map((pn) => {
                  const col = roleColor(pn.pod.role);
                  const isSel = selectedPod?.role === pn.pod.role;
                  const hasErr = pn.pod.channelIssues > 0;
                  return (
                    <g
                      key={pn.pod.role}
                      style="cursor:pointer"
                      onClick={() => {
                        setSelectedMapDev(null);
                        setSelectedPod(pn.pod);
                      }}
                    >
                      <rect
                        x="635"
                        y={pn.y - 22}
                        width="206"
                        height="44"
                        rx="9"
                        fill={isSel ? '#15253e' : '#0d1624'}
                        stroke={hasErr ? '#f87171' : isSel ? '#18e0e8' : col}
                        stroke-width={isSel ? '2.4' : '1.5'}
                      />
                      <circle cx="651" cy={pn.y} r="5" fill={col} />
                      <text x="664" y={pn.y - 4} fill="#e6f1fa" font-size="12" font-weight="700">
                        {roleLabel(pn.pod.role, isEn)}
                      </text>
                      <text x="664" y={pn.y + 12} fill="#7f9bb8" font-size="10.5" font-family="ui-monospace, Consolas, monospace">
                        {pn.pod.count} {isEn ? 'dev' : '台'} · {pn.pod.usedChannels} {isEn ? 'ch' : '频道'}
                        {hasErr ? ` · ⚠${pn.pod.channelIssues}` : ''}
                      </text>
                      <text x="828" y={pn.y + 4} text-anchor="end" fill={col} font-size="12" font-weight="700">
                        ▸
                      </text>
                    </g>
                  );
                })}
              </svg>
            </div>
          )}
        </div>
      )}

      {/* VIEW 2: Spatial Zones */}
      {view === 'spatial' && (
        <div>
          {!topo || topo.spatialZones.length === 0 ? (
            <div class="card muted" style="text-align:center;padding:36px">
              {isEn ? 'No chunk spatial zones found.' : '当前网络暂无空间分区数据'}
            </div>
          ) : (
            <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(310px,1fr));gap:12px">
              {topo.spatialZones.map((z) => (
                <div
                  key={z.zoneId}
                  class="card"
                  style={`margin-bottom:0;${z.channelIssues > 0 ? 'border-color:var(--red)' : ''}`}
                >
                  <div class="row" style="justify-content:space-between;margin-bottom:8px">
                    <div>
                      <strong class="mono-sm" style="color:var(--cyan)">
                        {isEn ? `Dim ${z.dim} · Chunk (${z.chunkX}, ${z.chunkZ})` : `维度 ${z.dim} · 区块 (${z.chunkX}, ${z.chunkZ})`}
                      </strong>
                      <div class="muted mono-sm" style="font-size:0.85rem">
                        {isEn ? 'Center' : '中心'}: ({z.centerX}, {z.centerY}, {z.centerZ})
                      </div>
                    </div>
                    <div class="row" style="gap:5px">
                      <span class="badge b-info">{z.deviceCount} {isEn ? 'dev' : '设备'}</span>
                      <span class="badge">{z.channels} {isEn ? 'ch' : '频道'}</span>
                      {z.channelIssues > 0 && <span class="gd-pill pill-err">⚠ {z.channelIssues}</span>}
                    </div>
                  </div>

                  <div class="row" style="gap:5px;margin-bottom:10px">
                    {Object.entries(z.roleCounts).map(([role, cnt]) => (
                      <span
                        key={role}
                        class="badge"
                        style={`font-size:0.85rem;border-color:${roleColor(role)}66;color:${roleColor(role)}`}
                      >
                        {roleLabel(role, isEn)} ×{cnt}
                      </span>
                    ))}
                  </div>

                  {z.summary && <div class="muted" style="font-size:0.88rem;margin-bottom:8px">{z.summary}</div>}

                  <div class="row" style="justify-content:flex-end">
                    {onFocusInRts && (
                      <button
                        class="btn btn-xs primary"
                        onClick={() => onFocusInRts({
                          dim: z.dim,
                          x: z.centerX,
                          y: z.centerY,
                          z: z.centerZ,
                          label: `AE Chunk (${z.chunkX}, ${z.chunkZ})`
                        })}
                      >
                        🎯 {isEn ? '3D Focus' : '3D 定位'}
                      </button>
                    )}
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* VIEW 3: P2P Frequencies Table + CSV Export */}
      {view === 'p2p' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:12px">
            <div class="row">
              <h3 style="margin:0">{isEn ? 'P2P Tunnel Frequency Pairs' : 'P2P 频率配对总表'}</h3>
              <span class="badge b-info">{filteredP2p.length} {isEn ? 'pairs' : '组频率'}</span>
            </div>
            <div class="row" style="gap:8px">
              <input
                type="text"
                style="width:220px"
                placeholder={isEn ? 'Filter freq / name / coord…' : '搜索频率十六进制 / 备注 / 坐标…'}
                value={p2pQuery}
                onInput={(e) => setP2pQuery((e.target as HTMLInputElement).value)}
              />
              <button class="btn primary" disabled={filteredP2p.length === 0} onClick={exportP2pCsv}>
                ⬇ {isEn ? 'Export CSV' : '导出 CSV'}
              </button>
            </div>
          </div>

          {filteredP2p.length === 0 ? (
            <div class="muted" style="text-align:center;padding:30px">
              {isEn ? 'No P2P tunnels detected on this AE network.' : '当前 AE 网络未检测到 P2P 通道'}
            </div>
          ) : (
            <div style="overflow-x:auto">
              <table>
                <thead>
                  <tr>
                    <th style="width:120px">{isEn ? 'Frequency' : '频率'}</th>
                    <th style="width:110px">{isEn ? 'Type' : '类型'}</th>
                    <th>{isEn ? 'Input Endpoints' : '输入端'}</th>
                    <th>{isEn ? 'Output Endpoints' : '输出端'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredP2p.map((pair, idx) => (
                    <tr key={`${pair.freq}-${idx}`}>
                      <td>
                        <code class="c-cyan" style="font-weight:700">{pair.freq}</code>
                        {pair.customName && <div class="muted" style="font-size:0.85rem;margin-top:2px">{pair.customName}</div>}
                        <div style="margin-top:4px">
                          <span class={`gd-pill ${pair.bound ? 'pill-ok' : 'pill-warn'}`}>
                            {pair.bound ? (isEn ? 'Paired' : '已配对') : (isEn ? 'Unpaired' : '单端未配对')}
                          </span>
                        </div>
                      </td>
                      <td><span class="badge b-info">{pair.type}</span></td>
                      <td>
                        {pair.inputs.length === 0 ? (
                          <span class="muted">—</span>
                        ) : (
                          <div style="display:flex;flex-direction:column;gap:5px">
                            {pair.inputs.map((ep, ei) => (
                              <div key={ei} class="row" style="justify-content:space-between;font-size:0.88rem">
                                <span class="mono-sm">
                                  {isEn ? `Dim ${ep.dim}` : `维度 ${ep.dim}`} ({ep.x}, {ep.y}, {ep.z})
                                  {ep.customName ? ` · ${ep.customName}` : ''}
                                  <span class="muted"> [{ep.usedChannels} {isEn ? 'ch' : '频道'}]</span>
                                </span>
                                {onFocusInRts && (
                                  <button
                                    class="btn btn-xs"
                                    onClick={() => onFocusInRts({ dim: ep.dim, x: ep.x, y: ep.y, z: ep.z, label: `P2P IN ${pair.freq}` })}
                                  >
                                    🎯 {isEn ? '3D' : '3D 定位'}
                                  </button>
                                )}
                              </div>
                            ))}
                          </div>
                        )}
                      </td>
                      <td>
                        {pair.outputs.length === 0 ? (
                          <span class="muted">—</span>
                        ) : (
                          <div style="display:flex;flex-direction:column;gap:5px">
                            {pair.outputs.map((ep, ei) => (
                              <div key={ei} class="row" style="justify-content:space-between;font-size:0.88rem">
                                <span class="mono-sm">
                                  {isEn ? `Dim ${ep.dim}` : `维度 ${ep.dim}`} ({ep.x}, {ep.y}, {ep.z})
                                  {ep.customName ? ` · ${ep.customName}` : ''}
                                  <span class="muted"> [{ep.usedChannels} {isEn ? 'ch' : '频道'}]</span>
                                </span>
                                {onFocusInRts && (
                                  <button
                                    class="btn btn-xs"
                                    onClick={() => onFocusInRts({ dim: ep.dim, x: ep.x, y: ep.y, z: ep.z, label: `P2P OUT ${pair.freq}` })}
                                  >
                                    🎯 {isEn ? '3D' : '3D 定位'}
                                  </button>
                                )}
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

      {/* VIEW 4: 2D World Map & AE Overlay */}
      {view === 'map2d' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px;gap:10px">
            <div class="row" style="gap:8px">
              <h3 style="margin:0">{isEn ? '2D Coordinate Map + AE Overlay' : '2D 世界坐标地图与 AE 透视层'}</h3>
              {mapDims.length > 1 && (
                <select
                  value={selectedDim === 'all' ? 'all' : String(selectedDim)}
                  onChange={(e) => {
                    const v = (e.target as HTMLSelectElement).value;
                    setSelectedDim(v === 'all' ? 'all' : Number(v));
                  }}
                >
                  <option value="all">{isEn ? 'All Dims' : '全部维度'}</option>
                  {mapDims.map((d) => (
                    <option key={d} value={d}>{isEn ? `Dim ${d}` : `维度 ${d}`}</option>
                  ))}
                </select>
              )}
            </div>

            <div class="row" style="gap:10px;font-size:0.92rem">
              <label class="row" style="gap:6px">
                <span class="muted">{isEn ? 'AE Overlay Opacity' : 'AE 透视层透明度'}: {overlayOpacity}%</span>
                <input
                  type="range"
                  min={10}
                  max={100}
                  value={overlayOpacity}
                  onInput={(e) => setOverlayOpacity(Number((e.target as HTMLInputElement).value))}
                />
              </label>
              <button class="btn btn-xs" onClick={() => setMapZoom((z) => Math.min(12, z * 1.25))}>+</button>
              <button class="btn btn-xs" onClick={() => setMapZoom((z) => Math.max(0.35, z / 1.25))}>−</button>
              <button class="btn btn-xs" onClick={() => { setMapZoom(1); setMapPan({ x: 0, y: 0 }); }}>
                {isEn ? 'Reset View' : '重置视角'}
              </button>
            </div>
          </div>

          {/* Role filter pills */}
          <div class="row" style="gap:5px;margin-bottom:10px">
            {Object.keys(ROLE_META).map((role) => {
              const count = (topo?.mapDevices || []).filter((d) => d.role === role).length;
              if (count === 0) return null;
              const hidden = hiddenRoles.has(role);
              return (
                <button
                  key={role}
                  class="btn btn-xs"
                  style={`opacity:${hidden ? 0.4 : 1};border-color:${hidden ? 'var(--border)' : roleColor(role)};color:${roleColor(role)}`}
                  onClick={() => {
                    setHiddenRoles((prev) => {
                      const next = new Set(prev);
                      if (next.has(role)) next.delete(role);
                      else next.add(role);
                      return next;
                    });
                  }}
                >
                  ● {roleLabel(role, isEn)} ({count})
                </button>
              );
            })}
          </div>

          <div
            ref={mapWrapRef}
            style="position:relative;border:1px solid var(--border);border-radius:10px;overflow:hidden;background:#060c16;user-select:none;cursor:grab"
            onMouseDown={handleMapMouseDown}
            onMouseMove={handleMapMouseMove}
            onMouseUp={handleMapMouseUp}
            onMouseLeave={handleMapMouseUp}
          >
            <svg viewBox={`0 0 ${MAP_W} ${MAP_H}`} style="width:100%;height:460px;display:block">
              {/* Subtle Chunk Coordinate Grid */}
              <g opacity="0.32">
                {Array.from({ length: 13 }, (_, i) => (
                  <line key={`vg-${i}`} x1={(i * MAP_W) / 12} y1="0" x2={(i * MAP_W) / 12} y2={MAP_H} stroke="#193047" stroke-width="1" />
                ))}
                {Array.from({ length: 9 }, (_, i) => (
                  <line key={`hg-${i}`} x1="0" y1={(i * MAP_H) / 8} x2={MAP_W} y2={(i * MAP_H) / 8} stroke="#193047" stroke-width="1" />
                ))}
              </g>

              {/* AE Overlay Layer (opacity controlled by slider) */}
              <g opacity={overlayOpacity / 100}>
                {/* Logical radial backbone lines from primary controller to devices */}
                {(() => {
                  const ctrl = visibleMapDevices.find((d) => d.role === 'controllers');
                  if (!ctrl) return null;
                  const cPos = worldToMap(ctrl.x, ctrl.z);
                  return visibleMapDevices.slice(0, 120).map((d) => {
                    if (d.id === ctrl.id) return null;
                    const p = worldToMap(d.x, d.z);
                    return (
                      <line
                        key={`ray-${d.id}`}
                        x1={cPos.sx}
                        y1={cPos.sy}
                        x2={p.sx}
                        y2={p.sy}
                        stroke={roleColor(d.role)}
                        stroke-width="1"
                        stroke-opacity="0.22"
                      />
                    );
                  });
                })()}

                {/* Coalesced Device Markers */}
                {visibleMapDevices.map((d) => {
                  const { sx, sy } = worldToMap(d.x, d.z);
                  const col = roleColor(d.role);
                  const isSel = selectedMapDev?.id === d.id;
                  const baseR = d.role === 'controllers' ? 11 : d.role === 'cpus' ? 9 : d.blockCount > 1 ? 8 : 6;
                  return (
                    <g
                      key={d.id}
                      style="cursor:pointer"
                      onClick={(e) => {
                        e.stopPropagation();
                        setSelectedPod(null);
                        setSelectedMapDev(d);
                      }}
                    >
                      <circle cx={sx} cy={sy} r={baseR + 5} fill={col} fill-opacity={isSel ? '0.32' : '0.13'} />
                      <circle
                        cx={sx}
                        cy={sy}
                        r={baseR}
                        fill={col}
                        stroke={!d.meetsChannel ? '#f87171' : isSel ? '#ffffff' : '#070d16'}
                        stroke-width={isSel ? '2.5' : '1.5'}
                      />
                      {d.blockCount > 1 && (
                        <g>
                          <rect x={sx + baseR - 2} y={sy - baseR - 9} width="26" height="14" rx="5" fill="#09111c" stroke={col} stroke-width="1" />
                          <text
                            x={sx + baseR + 11}
                            y={sy - baseR + 1}
                            text-anchor="middle"
                            fill="#ffffff"
                            font-size="9.5"
                            font-weight="700"
                            font-family="ui-monospace, Consolas, monospace"
                          >
                            ×{d.blockCount}
                          </text>
                        </g>
                      )}
                    </g>
                  );
                })}
              </g>

              {/* Map HUD Info */}
              <text x="12" y={MAP_H - 10} fill="#7f9bb8" font-size="11" font-family="ui-monospace, Consolas, monospace">
                {isEn
                  ? `Zoom ${mapZoom.toFixed(2)}× · Drag to pan · Wheel to zoom · ${visibleMapDevices.length} markers`
                  : `缩放 ${mapZoom.toFixed(2)}× · 左键拖拽平移 · 滚轮缩放 · ${visibleMapDevices.length} 个聚合标记`}
              </text>
            </svg>
          </div>
        </div>
      )}

      {/* Right Detail Drawer: Role Pod Devices OR 2D Map Device */}
      {(selectedPod || selectedMapDev) && (
        <div class="drawer">
          <div class="row" style="justify-content:space-between;margin-bottom:12px;padding-bottom:10px;border-bottom:1px solid var(--border)">
            <strong style="font-size:1.07rem;color:var(--cyan)">
              {selectedPod
                ? `${roleLabel(selectedPod.role, isEn)} (${selectedPod.count})`
                : selectedMapDev!.name}
            </strong>
            <button class="btn btn-xs" onClick={() => { setSelectedPod(null); setSelectedMapDev(null); }}>✕</button>
          </div>

          {selectedPod && (
            <div style="display:flex;flex-direction:column;gap:8px">
              <div class="row" style="gap:6px;margin-bottom:4px">
                <span class="badge b-info">{selectedPod.usedChannels} {isEn ? 'ch' : '频道'}</span>
                <span class="badge b-ok">{isEn ? 'Online' : '在线'} {selectedPod.onlineCount}</span>
                {selectedPod.channelIssues > 0 && (
                  <span class="gd-pill pill-err">{isEn ? 'Channel Issues' : '缺频道'} {selectedPod.channelIssues}</span>
                )}
              </div>

              {selectedPod.devices.length === 0 ? (
                <div class="muted">{isEn ? 'No device records.' : '暂无设备明细'}</div>
              ) : (
                selectedPod.devices.map((dev, idx) => (
                  <div key={`${dev.dim}:${dev.x}:${dev.y}:${dev.z}:${idx}`} class="gd-list-row" style="flex-direction:column;align-items:stretch;gap:5px">
                    <div class="row" style="justify-content:space-between">
                      <strong style="font-size:0.95rem">{dev.name}</strong>
                      <span class={`gd-pill ${dev.meetsChannel ? (dev.active ? 'pill-ok' : 'pill-warn') : 'pill-err'}`}>
                        {!dev.meetsChannel ? (isEn ? 'No Ch' : '缺频道') : dev.active ? `${dev.usedChannels} ${isEn ? 'ch' : '频道'}` : (isEn ? 'Offline' : '离线')}
                      </span>
                    </div>
                    <div class="row" style="justify-content:space-between">
                      <code class="muted" style="font-size:0.85rem">{isEn ? `Dim ${dev.dim}` : `维度 ${dev.dim}`} ({dev.x}, {dev.y}, {dev.z})</code>
                      {onFocusInRts && (
                        <button
                          class="btn btn-xs primary"
                          onClick={() => onFocusInRts({ dim: dev.dim, x: dev.x, y: dev.y, z: dev.z, label: dev.name })}
                        >
                          🎯 {isEn ? '3D Focus' : '3D 定位'}
                        </button>
                      )}
                    </div>
                  </div>
                ))
              )}
            </div>
          )}

          {selectedMapDev && (
            <div style="display:flex;flex-direction:column;gap:10px;font-size:0.95rem">
              <div class="row" style="gap:6px">
                <span class="badge" style={`border-color:${roleColor(selectedMapDev.role)};color:${roleColor(selectedMapDev.role)}`}>
                  {roleLabel(selectedMapDev.role, isEn)}
                </span>
                {selectedMapDev.blockCount > 1 && (
                  <span class="badge b-info">{isEn ? 'Coalesced' : '多方块聚合'} ×{selectedMapDev.blockCount}</span>
                )}
                <span class={`gd-pill ${selectedMapDev.meetsChannel ? 'pill-ok' : 'pill-err'}`}>
                  {selectedMapDev.meetsChannel ? (isEn ? 'Channels OK' : '频道正常') : (isEn ? 'Missing Channel' : '频道不足')}
                </span>
              </div>

              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Coordinates' : '主坐标'}</span>
                <code class="c-cyan">{isEn ? `Dim ${selectedMapDev.dim}` : `维度 ${selectedMapDev.dim}`} ({selectedMapDev.x}, {selectedMapDev.y}, {selectedMapDev.z})</code>
              </div>
              <div class="gd-list-row">
                <span class="muted">{isEn ? 'Used Channels' : '占用频道'}</span>
                <code>{selectedMapDev.usedChannels} {isEn ? 'ch' : '频道'}</code>
              </div>

              {onFocusInRts && (
                <button
                  class="btn primary"
                  style="width:100%"
                  onClick={() => onFocusInRts({
                    dim: selectedMapDev.dim,
                    x: selectedMapDev.x,
                    y: selectedMapDev.y,
                    z: selectedMapDev.z,
                    label: selectedMapDev.name
                  })}
                >
                  🎯 {isEn ? 'Open in 3D RTS Sandbox' : '在 3D RTS 沙盘中打开'}
                </button>
              )}

              {selectedMapDev.coords.length > 1 && (
                <div>
                  <div class="muted" style="font-size:0.88rem;margin-bottom:6px">
                    {isEn ? `Cluster Blocks (${selectedMapDev.coords.length})` : `聚合方块明细 (${selectedMapDev.coords.length})`}
                  </div>
                  <div style="max-height:220px;overflow-y:auto;display:flex;flex-direction:column;gap:4px">
                    {selectedMapDev.coords.slice(0, 40).map((c, idx) => (
                      <div key={idx} class="gd-list-row" style="font-size:0.85rem;padding:4px 8px">
                        <code class="muted">({c.x}, {c.y}, {c.z})</code>
                        {onFocusInRts && (
                          <button
                            class="btn btn-xs"
                            onClick={() => onFocusInRts({ dim: selectedMapDev.dim, x: c.x, y: c.y, z: c.z, label: selectedMapDev.name })}
                          >
                            🎯
                          </button>
                        )}
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {/* Optional Mod Expansion Topology Cards (auto-hidden on vanilla GTNH 2.9.0) */}
      {hasGtnlWirelessMe && <GtnlWirelessMeCard lang={lang} browsingMode={browsingMode} isGuest={isGuest} />}
      {hasInfinityCell && <InfinityCellAuditCard lang={lang} />}
      {hasAeWireless && <AeAddonsTopologyCard lang={lang} onFocusInRts={onFocusInRts} />}
      {hasProgHatch && <ProgHatchesDiagnosticsCard lang={lang} onFocusInRts={onFocusInRts} />}
    </div>
  );
}
