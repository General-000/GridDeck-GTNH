import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { formatTime } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';
import {
  formatBigEu,
  formatRate,
  GtswnOverviewData,
  GtswnPowerCard,
  labelGtswnHealthStatus,
  parseGtswnOverview
} from './GtswnPowerCard';

export { GtswnPowerCard };

type GtswnTab = 'overview' | 'devices' | 'quantum' | 'nodes';

interface GtswnDeviceItem {
  name: string;
  metaTileId: number;
  dim: number;
  x: number;
  y: number;
  z: number;
  state: string;
  instIn: number;
  instOut: number;
  inAvg: number;
  outAvg: number;
  recipeIn: string;
  recipeOut: string;
  tags: string[];
  favorite: boolean;
  linkNodeType: string;
}

interface GtswnDevicesData {
  ts: number;
  available: boolean;
  total: number;
  filtered: number;
  limit: number;
  summary: {
    running: number;
    idle: number;
    offline: number;
    error: number;
    favorites: number;
    totalInAvg: number;
    totalOutAvg: number;
  };
  devices: GtswnDeviceItem[];
}

interface QuantumControllerItem {
  id: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  owner: string;
  online: boolean;
  status: string;
  channelsUsed: number;
  channelsMax: number;
  nodeCount: number;
  powerUsage: number;
  securityMode: string;
}

interface QuantumIncorpItem {
  id: string;
  name: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  controllerDim: number;
  controllerX: number;
  controllerY: number;
  controllerZ: number;
  hasControllerPos: boolean;
  owner: string;
  type: string;
  enabled: boolean;
  status: string;
}

interface WirelessNodeItem {
  dim: number;
  x: number;
  y: number;
  z: number;
  type: string;
  side: string;
  owner: string;
  active: boolean;
  rateEut: number;
}

interface GtswnQuantumData {
  ts: number;
  available: boolean;
  safetyEnabled: boolean;
  controllers: QuantumControllerItem[];
  incorporations: QuantumIncorpItem[];
  controllerCount: number;
  onlineControllerCount: number;
  incorporationCount: number;
  securityCount: number;
  wirelessNodes: {
    totalCount: number;
    uplinkCount: number;
    downlinkCount: number;
    otherCount: number;
    sampled: boolean;
    nodes: WirelessNodeItem[];
  };
}

// ---- Strict Bilingual Translators (Zero raw English enums in Chinese!) ----

function labelVersion(isEn: boolean, ver: string): string {
  const v = (ver || '').trim();
  if (!v || v === 'not_loaded') return isEn ? 'Not Loaded' : '未加载';
  if (v === 'unknown') return isEn ? 'Unknown Version' : '未知版本';
  return v;
}

function labelDeviceState(isEn: boolean, state: string): string {
  const s = (state || '').toUpperCase();
  if (isEn) {
    if (s === 'RUNNING') return 'Running';
    if (s === 'IDLE') return 'Idle';
    if (s === 'MAINTENANCE') return 'Maintenance';
    if (s === 'ERROR') return 'Error';
    if (s === 'DISABLED') return 'Disabled';
    if (s === 'OFFLINE') return 'Offline';
    return 'Unknown';
  }
  if (s === 'RUNNING') return '运行中';
  if (s === 'IDLE') return '空闲';
  if (s === 'MAINTENANCE') return '需维护';
  if (s === 'ERROR') return '异常';
  if (s === 'DISABLED') return '已停用';
  if (s === 'OFFLINE') return '离线';
  return '未知';
}

function stateBadgeClass(state: string): string {
  const s = (state || '').toUpperCase();
  if (s === 'RUNNING' || s === 'ONLINE' || s === 'ACTIVE' || s === 'INCORPORATED') return 'badge b-ok';
  if (s === 'IDLE' || s === 'MAINTENANCE' || s === 'DEGRADED') return 'badge b-warn';
  if (s === 'ERROR' || s === 'FAILED' || s === 'OFFLINE' || s === 'DISABLED') return 'badge b-err';
  return 'badge';
}

function labelNodeType(isEn: boolean, type: string): string {
  const t = (type || '').toUpperCase();
  if (!t) return isEn ? 'Unbound' : '未绑定';
  if (isEn) {
    if (t === 'UPLINK') return 'Uplink';
    if (t === 'DOWNLINK') return 'Downlink';
    if (t === 'TRANSCEIVER') return 'Transceiver';
    if (t === 'QUANTUM') return 'Quantum';
    return 'Wireless Node';
  }
  if (t === 'UPLINK') return '上行发射';
  if (t === 'DOWNLINK') return '下行接收';
  if (t === 'TRANSCEIVER') return '双向收发';
  if (t === 'QUANTUM') return '量子节点';
  return '无线节点';
}

function nodeTypeBadgeClass(type: string): string {
  const t = (type || '').toUpperCase();
  if (t === 'UPLINK') return 'badge b-ok';
  if (t === 'DOWNLINK') return 'badge b-info';
  if (t === 'TRANSCEIVER' || t === 'QUANTUM') return 'badge b-warn';
  return 'badge';
}

function labelQuantumStatus(isEn: boolean, status: string, online?: boolean): string {
  const s = (status || (online ? 'ONLINE' : 'OFFLINE')).toUpperCase();
  if (isEn) {
    if (s === 'ONLINE') return 'Online';
    if (s === 'OFFLINE') return 'Offline';
    if (s === 'ACTIVE') return 'Active';
    if (s === 'INCORPORATED') return 'Incorporated';
    if (s === 'DEGRADED') return 'Degraded';
    if (s === 'ERROR') return 'Error';
    return 'Unknown';
  }
  if (s === 'ONLINE') return '在线';
  if (s === 'OFFLINE') return '离线';
  if (s === 'ACTIVE') return '已激活';
  if (s === 'INCORPORATED') return '已并网';
  if (s === 'DEGRADED') return '已降级';
  if (s === 'ERROR') return '异常';
  return '未知';
}

function labelSecurityMode(isEn: boolean, mode: string): string {
  const m = (mode || '').toUpperCase();
  if (isEn) {
    if (m === 'SECURE' || m === 'LOCKED') return 'Secured';
    if (m === 'PRIVATE') return 'Private';
    if (m === 'TEAM') return 'Team';
    if (m === 'PUBLIC' || m === 'OPEN') return 'Open';
    return 'Default';
  }
  if (m === 'SECURE' || m === 'LOCKED') return '安全锁定';
  if (m === 'PRIVATE') return '私有保护';
  if (m === 'TEAM') return '队伍共享';
  if (m === 'PUBLIC' || m === 'OPEN') return '开放访问';
  return '默认模式';
}

function labelIncorpType(isEn: boolean, type: string): string {
  const t = (type || '').toUpperCase();
  if (isEn) {
    if (t === 'SUBNET') return 'Subnet';
    if (t === 'BRIDGE') return 'Bridge';
    if (t === 'CONTROLLER') return 'Controller';
    if (t === 'TERMINAL') return 'Terminal';
    if (t === 'DEVICE') return 'Device';
    return 'Incorporated';
  }
  if (t === 'SUBNET') return '量子子网';
  if (t === 'BRIDGE') return '量子桥接';
  if (t === 'CONTROLLER') return '控制器';
  if (t === 'TERMINAL') return '接入终端';
  if (t === 'DEVICE') return '并网设备';
  return '并网节点';
}

function labelDim(isEn: boolean, dim: number): string {
  if (dim === 0) return isEn ? 'Overworld (0)' : '主世界 (0)';
  if (dim === -1) return isEn ? 'Nether (-1)' : '下界 (-1)';
  if (dim === 1) return isEn ? 'The End (1)' : '末地 (1)';
  return isEn ? `Dim ${dim}` : `维度 ${dim}`;
}

function labelSide(isEn: boolean, side: string): string {
  const s = (side || '').trim().toUpperCase();
  if (!s) return '';
  if (isEn) {
    if (s === 'UP' || s === '1') return 'Up';
    if (s === 'DOWN' || s === '0') return 'Down';
    if (s === 'NORTH' || s === '2') return 'North';
    if (s === 'SOUTH' || s === '3') return 'South';
    if (s === 'WEST' || s === '4') return 'West';
    if (s === 'EAST' || s === '5') return 'East';
    return side;
  }
  if (s === 'UP' || s === '1') return '顶面';
  if (s === 'DOWN' || s === '0') return '底面';
  if (s === 'NORTH' || s === '2') return '北面';
  if (s === 'SOUTH' || s === '3') return '南面';
  if (s === 'WEST' || s === '4') return '西面';
  if (s === 'EAST' || s === '5') return '东面';
  return side;
}

// ---- Payload Parsers ----

function parseDevices(payload: unknown): GtswnDevicesData {
  const p = asRec(payload);
  const s = asRec(p.summary);
  const devices: GtswnDeviceItem[] = asArr(p.devices).map((item) => {
    const r = asRec(item);
    return {
      name: asStr(r.name, 'GT Machine'),
      metaTileId: asNum(r.metaTileId, 0),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      state: asStr(r.state, 'UNKNOWN'),
      instIn: asNum(r.instIn, 0),
      instOut: asNum(r.instOut, 0),
      inAvg: asNum(r.inAvg, 0),
      outAvg: asNum(r.outAvg, 0),
      recipeIn: asStr(r.recipeIn, ''),
      recipeOut: asStr(r.recipeOut, ''),
      tags: asArr(r.tags).map((x) => asStr(x)).filter(Boolean),
      favorite: asBool(r.favorite, false),
      linkNodeType: asStr(r.linkNodeType, '')
    };
  });

  return {
    ts: asNum(p.ts, Date.now()),
    available: asBool(p.available, false),
    total: asNum(p.total, devices.length),
    filtered: asNum(p.filtered, devices.length),
    limit: asNum(p.limit, 200),
    summary: {
      running: asNum(s.running, 0),
      idle: asNum(s.idle, 0),
      offline: asNum(s.offline, 0),
      error: asNum(s.error, 0),
      favorites: asNum(s.favorites, 0),
      totalInAvg: asNum(s.totalInAvg, 0),
      totalOutAvg: asNum(s.totalOutAvg, 0)
    },
    devices
  };
}

function parseQuantum(payload: unknown): GtswnQuantumData {
  const p = asRec(payload);
  const wn = asRec(p.wirelessNodes);

  const controllers: QuantumControllerItem[] = asArr(p.controllers).map((item, idx) => {
    const r = asRec(item);
    return {
      id: asStr(r.id, `qctrl-${idx}`),
      name: asStr(r.name, 'Quantum Controller'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      owner: asStr(r.owner, ''),
      online: asBool(r.online, false),
      status: asStr(r.status, asBool(r.online, false) ? 'ONLINE' : 'OFFLINE'),
      channelsUsed: asNum(r.channelsUsed, 0),
      channelsMax: asNum(r.channelsMax, 0),
      nodeCount: asNum(r.nodeCount, 0),
      powerUsage: asNum(r.powerUsage, 0),
      securityMode: asStr(r.securityMode, 'DEFAULT')
    };
  });

  const incorporations: QuantumIncorpItem[] = asArr(p.incorporations).map((item, idx) => {
    const r = asRec(item);
    return {
      id: asStr(r.id, `qinc-${idx}`),
      name: asStr(r.name, 'Quantum Node'),
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      controllerDim: asNum(r.controllerDim, 0),
      controllerX: asNum(r.controllerX, 0),
      controllerY: asNum(r.controllerY, 0),
      controllerZ: asNum(r.controllerZ, 0),
      hasControllerPos: asBool(r.hasControllerPos, false),
      owner: asStr(r.owner, ''),
      type: asStr(r.type, 'INCORPORATED'),
      enabled: asBool(r.enabled, true),
      status: asStr(r.status, 'INCORPORATED')
    };
  });

  const nodes: WirelessNodeItem[] = asArr(wn.nodes).map((item) => {
    const r = asRec(item);
    return {
      dim: asNum(r.dim, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      type: asStr(r.type, 'OTHER'),
      side: asStr(r.side, ''),
      owner: asStr(r.owner, ''),
      active: asBool(r.active, true),
      rateEut: asNum(r.rateEut, 0)
    };
  });

  return {
    ts: asNum(p.ts, Date.now()),
    available: asBool(p.available, false),
    safetyEnabled: asBool(p.safetyEnabled, true),
    controllers,
    incorporations,
    controllerCount: asNum(p.controllerCount, controllers.length),
    onlineControllerCount: asNum(p.onlineControllerCount, 0),
    incorporationCount: asNum(p.incorporationCount, incorporations.length),
    securityCount: asNum(p.securityCount, 0),
    wirelessNodes: {
      totalCount: asNum(wn.totalCount, nodes.length),
      uplinkCount: asNum(wn.uplinkCount, 0),
      downlinkCount: asNum(wn.downlinkCount, 0),
      otherCount: asNum(wn.otherCount, 0),
      sampled: asBool(wn.sampled, false),
      nodes
    }
  };
}

// ============================================================================
// Main GTSWN Extension Panel (`export default function GtswnPanel`)
// ============================================================================

export default function GtswnPanel(props: PanelProps) {
  const { hello, lang, browsingMode, routeHint, onFocusInRts } = props;
  const isEn = lang === 'en';
  const canToggleSafety = Boolean(
    !browsingMode && hello?.user?.op && String(hello?.user?.role || '').toUpperCase() !== 'GUEST'
  );

  const [tab, setTab] = useState<GtswnTab>(() => {
    const h = routeHint?.subTab;
    if (h === 'devices' || h === 'quantum' || h === 'nodes' || h === 'overview') return h;
    return 'overview';
  });

  const [overview, setOverview] = useState<GtswnOverviewData | null>(null);
  const [devicesData, setDevicesData] = useState<GtswnDevicesData | null>(null);
  const [quantumData, setQuantumData] = useState<GtswnQuantumData | null>(null);

  const [deviceQuery, setDeviceQuery] = useState('');
  const [debouncedDeviceQuery, setDebouncedDeviceQuery] = useState('');
  const [deviceStateFilter, setDeviceStateFilter] = useState('all');
  const [deviceLimit, setDeviceLimit] = useState(200);
  const [nodeQuery, setNodeQuery] = useState('');
  const [nodeTypeFilter, setNodeTypeFilter] = useState('all');

  const [loading, setLoading] = useState(false);
  const [extAbsent, setExtAbsent] = useState(false);
  const [safetyBusy, setSafetyBusy] = useState(false);
  const [err, setErr] = useState('');
  const [notice, setNotice] = useState('');
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const svgRef = useRef<SVGSVGElement | null>(null);
  const reqSeqRef = useRef(0);

  useEffect(() => {
    const h = routeHint?.subTab;
    if (h === 'devices' || h === 'quantum' || h === 'nodes' || h === 'overview') {
      setTab(h);
    }
  }, [routeHint?.subTab]);

  // 200ms search debounce to prevent firing 3 RPCs per keystroke
  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedDeviceQuery(deviceQuery);
    }, 200);
    return () => window.clearTimeout(timer);
  }, [deviceQuery]);

  async function refreshAll(silent = false) {
    const seq = ++reqSeqRef.current;
    if (!silent) setLoading(true);
    try {
      const [ovRes, devRes, qRes] = await Promise.all([
        socket.request('ext.gtswn.overview', { payload: { historyLimit: 80 } }, 6000),
        socket.request(
          'ext.gtswn.devices',
          {
            payload: {
              query: debouncedDeviceQuery.trim() || undefined,
              stateFilter: deviceStateFilter,
              limit: deviceLimit
            }
          },
          6000
        ),
        socket.request('ext.gtswn.quantum', { payload: { nodeLimit: 200 } }, 6000)
      ]);
      if (seq !== reqSeqRef.current) return;
      setOverview(parseGtswnOverview(ovRes.payload));
      setDevicesData(parseDevices(devRes.payload));
      setQuantumData(parseQuantum(qRes.payload));
      setExtAbsent(false);
      setErr('');
    } catch (e) {
      if (seq !== reqSeqRef.current) return;
      const msg = (e as Error).message || '';
      if (msg.includes('unknown_type') || msg.includes('ext_unavailable') || msg.includes('not_enabled')) {
        setExtAbsent(true);
      }
      setErr(msg);
    } finally {
      if (!silent && seq === reqSeqRef.current) setLoading(false);
    }
  }

  useEffect(() => {
    void refreshAll(false);
  }, [debouncedDeviceQuery, deviceStateFilter, deviceLimit]);

  usePolling(() => refreshAll(true), 4000, {
    enabled: !extAbsent,
    immediate: false,
    socket
  });

  async function handleToggleSafety() {
    if (!canToggleSafety || safetyBusy) return;
    const current = overview?.safetyEnabled ?? quantumData?.safetyEnabled ?? true;
    const nextEnabled = !current;
    setSafetyBusy(true);
    setNotice('');
    try {
      const res = await socket.request('ext.gtswn.safety.set', { payload: { enabled: nextEnabled } }, 6000);
      const p = asRec(res.payload);
      const ok = asBool(p.ok, true);
      const actual = asBool(p.enabled, nextEnabled);
      if (overview) {
        setOverview({ ...overview, safetyEnabled: actual });
      }
      if (quantumData) {
        setQuantumData({ ...quantumData, safetyEnabled: actual });
      }
      setNotice(
        ok
          ? isEn
            ? `Quantum safety is now ${actual ? 'ENABLED' : 'DISABLED'}.`
            : `GTSWN 量子安全保护已切换为：${actual ? '已开启' : '已关闭'}。`
          : isEn
            ? `Failed to change quantum safety: ${asStr(p.message, 'unavailable')}`
            : `切换量子安全保护未生效：${asStr(p.message, '服务端不可用')}`
      );
      refreshAll(true);
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setSafetyBusy(false);
    }
  }

  function focusIn3d(dim: number, x: number, y: number, z: number, label: string) {
    if (onFocusInRts) {
      onFocusInRts({ dim, x, y, z, label });
    }
  }

  // ---- Sparkline Chart Geometry ----
  const history = overview?.wireless.history || [];
  const W = 740;
  const H = 200;
  const PAD = { l: 66, r: 18, t: 16, b: 28 };
  const plotW = W - PAD.l - PAD.r;
  const plotH = H - PAD.t - PAD.b;

  const chartGeom = useMemo(() => {
    const n = history.length;
    if (n < 2) return null;
    const vals = history.map((p) => p.eut);
    let minV = Math.min(0, ...vals);
    let maxV = Math.max(1, ...vals);
    if (minV === maxV) maxV = minV + 10;
    const span = maxV - minV;
    const xAt = (i: number) => PAD.l + (i / (n - 1)) * plotW;
    const yAt = (v: number) => PAD.t + (1 - (v - minV) / span) * plotH;
    const linePts = vals.map((v, i) => `${xAt(i).toFixed(1)},${yAt(v).toFixed(1)}`).join(' ');
    const baseY = yAt(Math.max(minV, 0));
    const areaPts = `${PAD.l},${baseY.toFixed(1)} ${linePts} ${(PAD.l + plotW).toFixed(1)},${baseY.toFixed(1)}`;
    const yTicks = [0, 0.25, 0.5, 0.75, 1].map((f) => {
      const val = minV + span * f;
      return { val, y: yAt(val) };
    });
    const xTickIndices = Array.from(
      new Set([0, Math.floor((n - 1) * 0.25), Math.floor((n - 1) * 0.5), Math.floor((n - 1) * 0.75), n - 1])
    );
    return { n, minV, maxV, xAt, yAt, linePts, areaPts, yTicks, xTickIndices };
  }, [history]);

  function handleChartMove(e: MouseEvent) {
    if (!svgRef.current || !chartGeom) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((e.clientX - rect.left) / Math.max(1, rect.width)) * W;
    const clamped = Math.max(PAD.l, Math.min(PAD.l + plotW, relX));
    const idx = Math.round(((clamped - PAD.l) / plotW) * (chartGeom.n - 1));
    setHoverIdx(Math.max(0, Math.min(chartGeom.n - 1, idx)));
  }

  const filteredNodes = useMemo(() => {
    const all = quantumData?.wirelessNodes.nodes || [];
    const q = nodeQuery.trim().toLowerCase();
    return all.filter((n) => {
      if (nodeTypeFilter !== 'all' && n.type.toUpperCase() !== nodeTypeFilter) return false;
      if (!q) return true;
      const text = `${n.dim}:${n.x},${n.y},${n.z} ${n.type} ${n.owner} ${n.side}`.toLowerCase();
      return text.includes(q);
    });
  }, [quantumData, nodeQuery, nodeTypeFilter]);

  const safetyEnabled = overview?.safetyEnabled ?? quantumData?.safetyEnabled ?? true;

  return (
    <div>
      {/* Industrial Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span
              class="gd-live-dot"
              style={
                overview && overview.healthStatus === 'FAILED'
                  ? 'background:var(--red);box-shadow:0 0 6px var(--red)'
                  : overview && overview.healthStatus === 'FALLBACK'
                    ? 'background:var(--amber);box-shadow:0 0 6px var(--amber)'
                    : ''
              }
            />
            <Icon name="power" size={18} />
            <span>{isEn ? 'GTSWN Wireless Grid & Quantum AE' : 'GTSWN 无线电网与量子 AE'}</span>
            {overview && (
              <span
                class={
                  overview.healthStatus === 'ACTIVE'
                    ? 'gd-pill pill-ok'
                    : overview.healthStatus === 'FAILED'
                      ? 'gd-pill pill-err'
                      : 'gd-pill pill-warn'
                }
              >
                {labelGtswnHealthStatus(isEn, overview.healthStatus)} · {labelVersion(isEn, overview.detectedVersion)}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:0.9rem">
            {isEn
              ? 'Wireless EU telemetry, Factory Device Ledger (DIT), ME Quantumization networks & wireless cover nodes.'
              : '实时监控 GTSWN 无线 EU 电网、工厂设备台账 (DIT)、ME 量子化网络控制器与无线节点状态。'}
          </div>
        </div>

        <div class="row">
          <span class={safetyEnabled ? 'badge b-ok' : 'badge b-warn'} style="font-size:0.88rem">
            {safetyEnabled
              ? isEn ? 'Quantum Safety: ON' : '量子安全保护：已开启'
              : isEn ? 'Quantum Safety: OFF' : '量子安全保护：已关闭'}
          </span>

          {canToggleSafety && (
            <button
              class={`btn ${safetyEnabled ? 'danger' : 'primary'}`}
              disabled={safetyBusy}
              onClick={handleToggleSafety}
            >
              {safetyBusy
                ? isEn ? 'Applying…' : '执行中…'
                : safetyEnabled
                  ? isEn ? 'Disable Safety (OP)' : '关闭安全保护 (OP)'
                  : isEn ? 'Enable Safety (OP)' : '开启安全保护 (OP)'}
            </button>
          )}

          <button class="btn primary" disabled={loading} onClick={() => refreshAll(false)}>
            <Icon name="refresh" size={14} />
            <span>{loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh' : '立即刷新')}</span>
          </button>
        </div>
      </div>

      {err && (
        <div
          class="card"
          style="border-color:var(--red);background:rgba(239,100,97,0.1);color:var(--red);padding:10px 14px;font-size:0.92rem"
        >
          {isEn ? 'GTSWN telemetry error: ' : 'GTSWN 数据拉取失败：'}
          {err}
        </div>
      )}

      {notice && (
        <div
          class="card"
          style="border-color:var(--cyan);background:rgba(86,194,246,0.1);color:var(--text);padding:10px 14px;font-size:0.92rem"
        >
          <div class="row" style="justify-content:space-between">
            <span>{notice}</span>
            <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
          </div>
        </div>
      )}

      {/* 4 Industrial Navigation Tabs */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${tab === 'overview' ? 'active' : ''}`} onClick={() => setTab('overview')}>
          <Icon name="activity" size={15} />
          <span>{isEn ? 'Overview & Wireless Monitor' : '总览与无线监控'}</span>
        </button>
        <button class={`gd-tab ${tab === 'devices' ? 'active' : ''}`} onClick={() => setTab('devices')}>
          <Icon name="gt" size={15} />
          <span>
            {isEn ? 'Device Ledger (DIT)' : '设备台账 (DIT)'}
            {overview ? ` (${overview.counts.devices})` : ''}
          </span>
        </button>
        <button class={`gd-tab ${tab === 'quantum' ? 'active' : ''}`} onClick={() => setTab('quantum')}>
          <Icon name="topology" size={15} />
          <span>
            {isEn ? 'ME Quantum Network' : 'ME 量子化网络'}
            {overview ? ` (${overview.counts.quantumControllers})` : ''}
          </span>
        </button>
        <button class={`gd-tab ${tab === 'nodes' ? 'active' : ''}`} onClick={() => setTab('nodes')}>
          <Icon name="globe" size={15} />
          <span>
            {isEn ? 'Wireless Nodes' : '无线节点'}
            {overview ? ` (${overview.counts.wirelessNodes})` : ''}
          </span>
        </button>
      </div>

      {/* ====================================================================
          TAB 1: Overview & Wireless Monitor
          ==================================================================== */}
      {tab === 'overview' && (
        <div>
          <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
            <div class="gd-kpi-card">
              <div class="row" style="justify-content:space-between;margin-bottom:4px">
                <span class="gd-kpi-label">{isEn ? 'Wireless EU Stored' : '无线电网总储量'}</span>
                <span class={overview?.wireless.online ? 'badge b-ok' : 'badge b-warn'}>
                  {overview?.wireless.online
                    ? isEn ? 'Online' : '在线'
                    : isEn ? 'Offline' : '离线'}
                </span>
              </div>
              <div class="gd-kpi-val c-cyan">{formatBigEu(overview?.wireless.euStored, 'EU')}</div>
              <div class="muted" style="font-size:0.86rem;margin-top:4px">
                {overview?.wireless.owner
                  ? `${isEn ? 'Owner' : '归属'}：${overview.wireless.owner}`
                  : isEn ? 'Primary Wireless EU Network' : '主无线 EU 电网'}
              </div>
            </div>

            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Instant / Avg Power' : '瞬时 / 平均功率'}</div>
              <div
                class={`gd-kpi-val ${(overview?.wireless.eut || 0) >= 0 ? 'c-ok' : 'c-err'}`}
              >
                {formatRate(overview?.wireless.eut || 0, 'EU/t', true)}
              </div>
              <div class="muted" style="font-size:0.86rem;margin-top:4px">
                {isEn ? 'Window Avg: ' : '窗口均值：'}
                <span class="mono-sm">{formatRate(overview?.wireless.avgEut || 0, 'EU/t', true)}</span>
              </div>
            </div>

            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Bound DIT Machines' : '台账绑定设备 (DIT)'}</div>
              <div class="gd-kpi-val">{overview?.counts.devices ?? 0}</div>
              <div class="row" style="gap:6px;margin-top:5px">
                <span class="badge b-ok">
                  {isEn ? 'Run ' : '运行 '}
                  {overview?.counts.devicesRunning ?? 0}
                </span>
                <span class="badge b-warn">
                  {isEn ? 'Idle ' : '空闲 '}
                  {overview?.counts.devicesIdle ?? 0}
                </span>
                {(overview?.counts.devicesError ?? 0) > 0 && (
                  <span class="badge b-err">
                    {isEn ? 'Err ' : '异常 '}
                    {overview?.counts.devicesError}
                  </span>
                )}
              </div>
            </div>

            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Quantum AE & Nodes' : '量子网络与无线节点'}</div>
              <div class="gd-kpi-val">
                {overview?.counts.quantumControllers ?? 0}
                <span class="gd-kpi-unit">{isEn ? 'ctrl' : '控制器'}</span>
              </div>
              <div class="muted" style="font-size:0.86rem;margin-top:4px">
                {isEn
                  ? `${overview?.counts.quantumIncorporations ?? 0} incorp · ${overview?.counts.wirelessNodes ?? 0} nodes`
                  : `${overview?.counts.quantumIncorporations ?? 0} 已并网 · ${overview?.counts.wirelessNodes ?? 0} 无线节点`}
              </div>
            </div>
          </div>

          {/* Wireless EU Sparkline Card */}
          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <h3 style="margin:0">
                {isEn ? 'Wireless Network EU/t Trend' : '无线电网 EU/t 历史走势'}
              </h3>
              <div class="row" style="font-size:0.88rem">
                <span class="muted">
                  {isEn ? `Samples: ${history.length}` : `采样点数：${history.length}`}
                </span>
                {hoverIdx !== null && history[hoverIdx] && (
                  <span class="badge b-info">
                    {formatTime(history[hoverIdx].ts)} · {formatRate(history[hoverIdx].eut, 'EU/t', true)}
                  </span>
                )}
              </div>
            </div>

            {!chartGeom ? (
              <div
                style="padding:28px 16px;text-align:center;background:var(--slot-bg);border:1px dashed var(--border);border-radius:3px"
              >
                <div class="muted" style="font-size:0.92rem">
                  {isEn
                    ? 'Waiting for GTSWN monitor history samples (at least 2 points required).'
                    : '暂无足够的历史采样点（需至少 2 条无线电网监控记录）。'}
                </div>
              </div>
            ) : (
              <div style="width:100%;overflow-x:auto">
                <svg
                  ref={svgRef}
                  viewBox={`0 0 ${W} ${H}`}
                  style="width:100%;height:auto;max-height:220px;display:block;background:var(--slot-bg);border:1px solid var(--border);border-radius:3px"
                  onMouseMove={handleChartMove}
                  onMouseLeave={() => setHoverIdx(null)}
                >
                  {chartGeom.yTicks.map((tk, idx) => (
                    <g key={idx}>
                      <line
                        x1={PAD.l}
                        y1={tk.y}
                        x2={W - PAD.r}
                        y2={tk.y}
                        stroke="var(--border)"
                        stroke-dasharray="3,3"
                        stroke-width="1"
                      />
                      <text
                        x={PAD.l - 6}
                        y={tk.y + 4}
                        text-anchor="end"
                        fill="var(--muted)"
                        style="font-size:0.85rem;font-family:var(--mono)"
                      >
                        {formatRate(tk.val, '', false).trim()}
                      </text>
                    </g>
                  ))}

                  <polygon points={chartGeom.areaPts} fill="rgba(86, 194, 246, 0.14)" />
                  <polyline
                    fill="none"
                    stroke="var(--cyan)"
                    stroke-width="2"
                    stroke-linejoin="round"
                    points={chartGeom.linePts}
                  />

                  {chartGeom.xTickIndices.map((idx) => (
                    <text
                      key={idx}
                      x={chartGeom.xAt(idx)}
                      y={H - 8}
                      text-anchor="middle"
                      fill="var(--muted)"
                      style="font-size:0.85rem;font-family:var(--mono)"
                    >
                      {formatTime(history[idx].ts)}
                    </text>
                  ))}

                  {hoverIdx !== null && history[hoverIdx] && (
                    <g>
                      <line
                        x1={chartGeom.xAt(hoverIdx)}
                        y1={PAD.t}
                        x2={chartGeom.xAt(hoverIdx)}
                        y2={PAD.t + plotH}
                        stroke="var(--accent)"
                        stroke-dasharray="3,2"
                        stroke-width="1.2"
                      />
                      <circle
                        cx={chartGeom.xAt(hoverIdx)}
                        cy={chartGeom.yAt(history[hoverIdx].eut)}
                        r="4"
                        fill="var(--accent)"
                      />
                    </g>
                  )}
                </svg>
              </div>
            )}
          </div>

          {/* Aggregate DIT Power Totals & Bridge Diagnostics */}
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="card" style="margin-bottom:0">
              <h3>{isEn ? 'DIT Aggregate Power Flow' : '设备台账 (DIT) 聚合吞吐'}</h3>
              <div class="gd-kpi-grid gd-kpi-2" style="margin-bottom:8px">
                <div class="gd-kpi-mini">
                  <div class="gd-kpi-label">{isEn ? 'Total Avg Input' : '总平均输入'}</div>
                  <div class="mono-sm c-ok" style="font-size:1.05rem;font-weight:700">
                    {formatRate(overview?.totals.inAvgEut || 0, 'EU/t')}
                  </div>
                </div>
                <div class="gd-kpi-mini">
                  <div class="gd-kpi-label">{isEn ? 'Total Avg Output' : '总平均输出'}</div>
                  <div class="mono-sm c-warn" style="font-size:1.05rem;font-weight:700">
                    {formatRate(overview?.totals.outAvgEut || 0, 'EU/t')}
                  </div>
                </div>
              </div>
              <div class="muted" style="font-size:0.88rem">
                {isEn ? 'Net Ledger Flow: ' : '台账净功率：'}
                <span
                  class={`mono-sm ${(overview?.totals.netAvgEut || 0) >= 0 ? 'c-ok' : 'c-err'}`}
                  style="font-weight:700"
                >
                  {formatRate(overview?.totals.netAvgEut || 0, 'EU/t', true)}
                </span>
              </div>
            </div>

            <div class="card" style="margin-bottom:0">
              <h3>{isEn ? 'Bridge Diagnostics & Profiles' : '反射桥接与监控配置'}</h3>
              <div class="row" style="gap:8px;margin-bottom:6px;font-size:0.9rem">
                <span class="muted">{isEn ? 'Status:' : '状态：'}</span>
                <span class="badge b-info">{labelGtswnHealthStatus(isEn, overview?.healthStatus || 'FALLBACK')}</span>
                <span class="muted">{isEn ? 'Mod Version:' : '模组版本：'}</span>
                <span class="mono-sm">{labelVersion(isEn, overview?.detectedVersion || '')}</span>
              </div>
              <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
                {overview?.healthDetail ||
                  (isEn ? 'No GTSWN diagnostic detail reported.' : '尚未上报桥接诊断信息。')}
              </div>
              <div class="row" style="gap:8px;font-size:0.88rem">
                <span class="badge">
                  {isEn ? `Profiles: ${overview?.counts.profiles ?? 0}` : `监控方案：${overview?.counts.profiles ?? 0}`}
                </span>
                <span class="badge b-ok">
                  {isEn ? `Uplink: ${overview?.counts.uplinkNodes ?? 0}` : `上行节点：${overview?.counts.uplinkNodes ?? 0}`}
                </span>
                <span class="badge b-info">
                  {isEn ? `Downlink: ${overview?.counts.downlinkNodes ?? 0}` : `下行节点：${overview?.counts.downlinkNodes ?? 0}`}
                </span>
              </div>
            </div>
          </div>

          {overview && overview.wireless.profiles.length > 0 && (
            <div class="card" style="margin-top:12px">
              <h3>{isEn ? 'Monitoring Profiles' : '无线电网监控方案'}</h3>
              <div class="gd-table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>{isEn ? 'Profile Name' : '方案名称'}</th>
                      <th>{isEn ? 'Network UUID' : '网络 UUID'}</th>
                      <th>{isEn ? 'Stored EU' : '储量'}</th>
                      <th>{isEn ? 'Avg EU/t' : '平均功率'}</th>
                      <th>{isEn ? 'Status' : '状态'}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {overview.wireless.profiles.map((prof) => (
                      <tr key={prof.id}>
                        <td style="font-weight:600">{prof.name}</td>
                        <td class="mono-sm">{prof.uuid || '-'}</td>
                        <td class="mono-sm c-cyan">{formatBigEu(prof.euStored, 'EU')}</td>
                        <td class="mono-sm">{formatRate(prof.avgEut, 'EU/t', true)}</td>
                        <td>
                          <span class={prof.enabled ? 'badge b-ok' : 'badge'}>
                            {prof.enabled ? (isEn ? 'Enabled' : '已启用') : (isEn ? 'Disabled' : '已停用')}
                          </span>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </div>
          )}
        </div>
      )}

      {/* ====================================================================
          TAB 2: Factory Device Ledger (DIT)
          ==================================================================== */}
      {tab === 'devices' && (
        <div class="card">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div class="row" style="gap:8px;flex:1">
              <input
                type="search"
                style="min-width:220px;flex:1;max-width:360px"
                placeholder={isEn ? 'Search machine, tag, recipe, coords…' : '搜索机器名、标签、配方或坐标…'}
                value={deviceQuery}
                onInput={(e) => setDeviceQuery((e.target as HTMLInputElement).value)}
              />
              <select
                value={deviceStateFilter}
                onChange={(e) => setDeviceStateFilter((e.target as HTMLSelectElement).value)}
              >
                <option value="all">{isEn ? 'All States' : '全部状态'}</option>
                <option value="running">{isEn ? 'Running' : '运行中'}</option>
                <option value="idle">{isEn ? 'Idle' : '空闲'}</option>
                <option value="error">{isEn ? 'Error / Maintenance' : '异常 / 需维护'}</option>
                <option value="offline">{isEn ? 'Offline / Disabled' : '离线 / 已停用'}</option>
                <option value="favorite">{isEn ? 'Favorites Only' : '仅看收藏'}</option>
              </select>
              <select
                value={deviceLimit}
                onChange={(e) => setDeviceLimit(Number((e.target as HTMLSelectElement).value) || 200)}
              >
                <option value={50}>{isEn ? 'Top 50' : '前 50 台'}</option>
                <option value={100}>{isEn ? 'Top 100' : '前 100 台'}</option>
                <option value={200}>{isEn ? 'Top 200' : '前 200 台'}</option>
              </select>
            </div>
            <div class="row" style="gap:6px">
              <span class="badge">
                {isEn
                  ? `Showing ${devicesData?.devices.length ?? 0} / ${devicesData?.total ?? 0}`
                  : `显示 ${devicesData?.devices.length ?? 0} / 总计 ${devicesData?.total ?? 0}`}
              </span>
              <span class="badge b-ok">
                {isEn ? 'In ' : '输入 '}
                {formatRate(devicesData?.summary.totalInAvg || 0, 'EU/t')}
              </span>
              <span class="badge b-warn">
                {isEn ? 'Out ' : '输出 '}
                {formatRate(devicesData?.summary.totalOutAvg || 0, 'EU/t')}
              </span>
            </div>
          </div>

          <div class="gd-table-wrap">
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'Machine / Tags' : '机器与标签'}</th>
                  <th>{isEn ? 'State' : '状态'}</th>
                  <th>{isEn ? 'Dimension & Coords' : '维度与坐标'}</th>
                  <th>{isEn ? 'Avg In / Out' : '平均输入 / 输出'}</th>
                  <th>{isEn ? 'Inst In / Out' : '瞬时输入 / 输出'}</th>
                  <th>{isEn ? 'Recipe I/O' : '配方输入 / 输出'}</th>
                  <th>{isEn ? 'Link Node' : '链接节点'}</th>
                  <th>{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {(!devicesData || devicesData.devices.length === 0) && (
                  <tr>
                    <td colspan={8} style="text-align:center;padding:24px" class="muted">
                      {isEn
                        ? 'No bound DIT machines match the current filter.'
                        : '当前筛选条件下没有已绑定的设备台账 (DIT) 机器。'}
                    </td>
                  </tr>
                )}
                {devicesData?.devices.map((dev, idx) => (
                  <tr key={`${dev.dim}:${dev.x}:${dev.y}:${dev.z}:${idx}`}>
                    <td>
                      <div class="row" style="gap:5px">
                        {dev.favorite && <span class="c-accent" title={isEn ? 'Favorite' : '收藏'}>★</span>}
                        <strong>{dev.name}</strong>
                        {dev.metaTileId > 0 && <span class="muted mono-sm">#{dev.metaTileId}</span>}
                      </div>
                      {dev.tags.length > 0 && (
                        <div class="row" style="gap:4px;margin-top:4px">
                          {dev.tags.map((tg) => (
                            <span key={tg} class="badge" style="font-size:0.85rem">
                              {tg}
                            </span>
                          ))}
                        </div>
                      )}
                    </td>
                    <td>
                      <span class={stateBadgeClass(dev.state)}>{labelDeviceState(isEn, dev.state)}</span>
                    </td>
                    <td class="mono-sm">
                      <div>{labelDim(isEn, dev.dim)}</div>
                      <div class="muted" style="font-size:0.86rem">
                        {dev.x}, {dev.y}, {dev.z}
                      </div>
                    </td>
                    <td class="mono-sm">
                      <div class="c-ok">+{formatRate(dev.inAvg, 'EU/t')}</div>
                      <div class="c-warn">-{formatRate(dev.outAvg, 'EU/t')}</div>
                    </td>
                    <td class="mono-sm">
                      <div>+{formatRate(dev.instIn, 'EU/t')}</div>
                      <div class="muted" style="font-size:0.86rem">-{formatRate(dev.instOut, 'EU/t')}</div>
                    </td>
                    <td style="max-width:220px;font-size:0.88rem">
                      {dev.recipeIn && (
                        <div class="muted" style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis" title={dev.recipeIn}>
                          {isEn ? 'In: ' : '入：'}
                          {dev.recipeIn}
                        </div>
                      )}
                      {dev.recipeOut && (
                        <div style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis" title={dev.recipeOut}>
                          {isEn ? 'Out: ' : '出：'}
                          {dev.recipeOut}
                        </div>
                      )}
                      {!dev.recipeIn && !dev.recipeOut && <span class="muted">-</span>}
                    </td>
                    <td>
                      <span class={nodeTypeBadgeClass(dev.linkNodeType)}>
                        {labelNodeType(isEn, dev.linkNodeType)}
                      </span>
                    </td>
                    <td>
                      {onFocusInRts ? (
                        <button
                          class="btn btn-xs"
                          onClick={() => focusIn3d(dev.dim, dev.x, dev.y, dev.z, dev.name)}
                        >
                          {isEn ? '🎯 3D Focus' : '🎯 3D 定位'}
                        </button>
                      ) : (
                        <span class="muted">-</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* ====================================================================
          TAB 3: ME Quantumization Network
          ==================================================================== */}
      {tab === 'quantum' && (
        <div>
          <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Quantum Controllers' : 'ME 量子控制器'}</div>
              <div class="gd-kpi-val c-cyan">{quantumData?.controllerCount ?? 0}</div>
              <div class="muted" style="font-size:0.86rem">
                {isEn
                  ? `${quantumData?.onlineControllerCount ?? 0} online`
                  : `${quantumData?.onlineControllerCount ?? 0} 台在线`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Quantum Incorporations' : '已并网子网 / 设备'}</div>
              <div class="gd-kpi-val c-ok">{quantumData?.incorporationCount ?? 0}</div>
              <div class="muted" style="font-size:0.86rem">
                {isEn ? 'Incorporated ME nodes' : '已量子化并网条目'}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Security Bindings' : '安全注册条目'}</div>
              <div class="gd-kpi-val">{quantumData?.securityCount ?? 0}</div>
              <div class="muted" style="font-size:0.86rem">
                {isEn ? 'Quantum security registry' : '量子网络安全规则'}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Quantum Safety Guard' : '量子安全保护开关'}</div>
              <div class={`gd-kpi-val ${safetyEnabled ? 'c-ok' : 'c-warn'}`}>
                {safetyEnabled ? (isEn ? 'ENABLED' : '已开启') : (isEn ? 'DISABLED' : '已关闭')}
              </div>
              <div class="muted" style="font-size:0.86rem">
                {canToggleSafety
                  ? isEn ? 'OP toggle available in header' : '可在页首栏切换 (OP)'
                  : isEn ? 'OP permission required' : '仅管理员可修改'}
              </div>
            </div>
          </div>

          <div class="card">
            <h3>{isEn ? 'Quantum Controllers' : 'ME 量子控制器列表'}</h3>
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Controller' : '控制器名称'}</th>
                    <th>{isEn ? 'Status' : '状态'}</th>
                    <th>{isEn ? 'Dimension & Coords' : '维度与坐标'}</th>
                    <th>{isEn ? 'Owner' : '归属'}</th>
                    <th>{isEn ? 'Channels' : '频道占用'}</th>
                    <th>{isEn ? 'Nodes / Power' : '节点与功耗'}</th>
                    <th>{isEn ? 'Security' : '安全模式'}</th>
                    <th>{isEn ? 'Action' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {(!quantumData || quantumData.controllers.length === 0) && (
                    <tr>
                      <td colspan={8} style="text-align:center;padding:22px" class="muted">
                        {isEn ? 'No ME quantum controllers detected.' : '暂未发现已注册的 ME 量子控制器。'}
                      </td>
                    </tr>
                  )}
                  {quantumData?.controllers.map((ctrl) => (
                    <tr key={ctrl.id}>
                      <td>
                        <strong>{ctrl.name}</strong>
                        <div class="muted mono-sm" style="font-size:0.85rem">{ctrl.id}</div>
                      </td>
                      <td>
                        <span class={stateBadgeClass(ctrl.online ? 'ONLINE' : ctrl.status)}>
                          {labelQuantumStatus(isEn, ctrl.status, ctrl.online)}
                        </span>
                      </td>
                      <td class="mono-sm">
                        <div>{labelDim(isEn, ctrl.dim)}</div>
                        <div class="muted" style="font-size:0.86rem">
                          {ctrl.x}, {ctrl.y}, {ctrl.z}
                        </div>
                      </td>
                      <td>{ctrl.owner || '-'}</td>
                      <td class="mono-sm">
                        {ctrl.channelsMax > 0
                          ? `${ctrl.channelsUsed} / ${ctrl.channelsMax}`
                          : String(ctrl.channelsUsed)}
                      </td>
                      <td class="mono-sm">
                        <div>
                          {ctrl.nodeCount} {isEn ? 'nodes' : '节点'}
                        </div>
                        {ctrl.powerUsage > 0 && (
                          <div class="muted" style="font-size:0.86rem">
                            {formatRate(ctrl.powerUsage, 'AE/t')}
                          </div>
                        )}
                      </td>
                      <td>
                        <span class="badge b-info">{labelSecurityMode(isEn, ctrl.securityMode)}</span>
                      </td>
                      <td>
                        {onFocusInRts ? (
                          <button
                            class="btn btn-xs"
                            onClick={() => focusIn3d(ctrl.dim, ctrl.x, ctrl.y, ctrl.z, ctrl.name)}
                          >
                            {isEn ? '🎯 3D Focus' : '🎯 3D 定位'}
                          </button>
                        ) : (
                          <span class="muted">-</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          <div class="card">
            <h3>{isEn ? 'Quantum Incorporations' : '量子并网节点列表'}</h3>
            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Name' : '名称'}</th>
                    <th>{isEn ? 'Type' : '类型'}</th>
                    <th>{isEn ? 'Status' : '状态'}</th>
                    <th>{isEn ? 'Coords' : '坐标'}</th>
                    <th>{isEn ? 'Linked Controller' : '归属控制器坐标'}</th>
                    <th>{isEn ? 'Owner' : '归属'}</th>
                    <th>{isEn ? 'Action' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {(!quantumData || quantumData.incorporations.length === 0) && (
                    <tr>
                      <td colspan={7} style="text-align:center;padding:22px" class="muted">
                        {isEn ? 'No quantum incorporations registered.' : '暂未发现已登记的量子并网节点。'}
                      </td>
                    </tr>
                  )}
                  {quantumData?.incorporations.map((inc) => (
                    <tr key={inc.id}>
                      <td><strong>{inc.name}</strong></td>
                      <td><span class="badge">{labelIncorpType(isEn, inc.type)}</span></td>
                      <td>
                        <span class={stateBadgeClass(inc.enabled ? inc.status : 'OFFLINE')}>
                          {labelQuantumStatus(isEn, inc.status, inc.enabled)}
                        </span>
                      </td>
                      <td class="mono-sm">
                        {labelDim(isEn, inc.dim)} · {inc.x}, {inc.y}, {inc.z}
                      </td>
                      <td class="mono-sm">
                        {inc.hasControllerPos
                          ? `${labelDim(isEn, inc.controllerDim)} · ${inc.controllerX}, ${inc.controllerY}, ${inc.controllerZ}`
                          : '-'}
                      </td>
                      <td>{inc.owner || '-'}</td>
                      <td>
                        {onFocusInRts ? (
                          <button
                            class="btn btn-xs"
                            onClick={() => focusIn3d(inc.dim, inc.x, inc.y, inc.z, inc.name)}
                          >
                            {isEn ? '🎯 3D Focus' : '🎯 3D 定位'}
                          </button>
                        ) : (
                          <span class="muted">-</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </div>
      )}

      {/* ====================================================================
          TAB 4: Wireless Nodes
          ==================================================================== */}
      {tab === 'nodes' && (
        <div>
          <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:12px">
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Total Wireless Nodes' : '无线覆盖节点总数'}</div>
              <div class="gd-kpi-val">{quantumData?.wirelessNodes.totalCount ?? 0}</div>
              {quantumData?.wirelessNodes.sampled && (
                <div class="muted" style="font-size:0.85rem">
                  {isEn
                    ? `Sampled ${quantumData.wirelessNodes.nodes.length} entries`
                    : `已采样显示 ${quantumData.wirelessNodes.nodes.length} 条`}
                </div>
              )}
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Uplink Nodes' : '上行发射节点'}</div>
              <div class="gd-kpi-val c-ok">{quantumData?.wirelessNodes.uplinkCount ?? 0}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Downlink Nodes' : '下行接收节点'}</div>
              <div class="gd-kpi-val c-cyan">{quantumData?.wirelessNodes.downlinkCount ?? 0}</div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Other / Transceiver' : '其他 / 双向节点'}</div>
              <div class="gd-kpi-val c-warn">{quantumData?.wirelessNodes.otherCount ?? 0}</div>
            </div>
          </div>

          <div class="card">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <div class="row" style="gap:8px;flex:1">
                <input
                  type="search"
                  style="min-width:220px;flex:1;max-width:340px"
                  placeholder={isEn ? 'Search coords, dim, owner…' : '搜索坐标、维度或归属玩家…'}
                  value={nodeQuery}
                  onInput={(e) => setNodeQuery((e.target as HTMLInputElement).value)}
                />
                <select
                  value={nodeTypeFilter}
                  onChange={(e) => setNodeTypeFilter((e.target as HTMLSelectElement).value)}
                >
                  <option value="all">{isEn ? 'All Node Types' : '全部节点类型'}</option>
                  <option value="UPLINK">{isEn ? 'Uplink' : '上行发射'}</option>
                  <option value="DOWNLINK">{isEn ? 'Downlink' : '下行接收'}</option>
                  <option value="TRANSCEIVER">{isEn ? 'Transceiver' : '双向收发'}</option>
                  <option value="OTHER">{isEn ? 'Other' : '其他节点'}</option>
                </select>
              </div>
              <span class="badge">
                {isEn
                  ? `Matched ${filteredNodes.length}`
                  : `匹配 ${filteredNodes.length} 个节点`}
              </span>
            </div>

            <div class="gd-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>{isEn ? 'Node Type' : '节点类型'}</th>
                    <th>{isEn ? 'Dimension & Coords' : '维度与坐标'}</th>
                    <th>{isEn ? 'Owner / Side' : '归属 / 朝向'}</th>
                    <th>{isEn ? 'Throughput' : '吞吐率'}</th>
                    <th>{isEn ? 'Status' : '状态'}</th>
                    <th>{isEn ? 'Action' : '操作'}</th>
                  </tr>
                </thead>
                <tbody>
                  {filteredNodes.length === 0 && (
                    <tr>
                      <td colspan={6} style="text-align:center;padding:22px" class="muted">
                        {isEn
                          ? 'No wireless cover nodes match the current filter.'
                          : '当前筛选条件下没有无线覆盖节点。'}
                      </td>
                    </tr>
                  )}
                  {filteredNodes.map((node, idx) => (
                    <tr key={`${node.dim}:${node.x}:${node.y}:${node.z}:${idx}`}>
                      <td>
                        <span class={nodeTypeBadgeClass(node.type)}>
                          {labelNodeType(isEn, node.type)}
                        </span>
                      </td>
                      <td class="mono-sm">
                        {labelDim(isEn, node.dim)} · {node.x}, {node.y}, {node.z}
                      </td>
                      <td>
                        <span>{node.owner || '-'}</span>
                        {node.side && (
                          <span class="muted mono-sm" style="margin-left:6px">
                            ({labelSide(isEn, node.side)})
                          </span>
                        )}
                      </td>
                      <td class="mono-sm">
                        {node.rateEut !== 0 ? formatRate(node.rateEut, 'EU/t', true) : '-'}
                      </td>
                      <td>
                        <span class={node.active ? 'badge b-ok' : 'badge b-err'}>
                          {node.active ? (isEn ? 'Active' : '在线') : (isEn ? 'Inactive' : '离线')}
                        </span>
                      </td>
                      <td>
                        {onFocusInRts ? (
                          <button
                            class="btn btn-xs"
                            onClick={() =>
                              focusIn3d(
                                node.dim,
                                node.x,
                                node.y,
                                node.z,
                                `${labelNodeType(isEn, node.type)} (${node.x},${node.y},${node.z})`
                              )
                            }
                          >
                            {isEn ? '🎯 3D Focus' : '🎯 3D 定位'}
                          </button>
                        ) : (
                          <span class="muted">-</span>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
