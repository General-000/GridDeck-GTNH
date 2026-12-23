import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import {
  RtsAnchorInfo,
  RtsBinaryDecoder,
  RtsBlockInspect,
  RtsEntityMarker,
  RtsMachineInfo,
  RtsMachineOverlay,
  RtsMarkerInfo,
  RtsSettings
} from './RtsBinaryDecoder';
import {
  BoxSelectRect,
  CameraMode,
  LayerFilter,
  RtsDroneOverlay,
  RtsSceneRenderer,
  VisualMode
} from './RtsSceneRenderer';
import { FogColumn, RtsFogMemory } from './RtsFogMemory';
import { RtsMinimap } from './RtsMinimap';
import { ControlGroupMap, RtsCommandBar } from './RtsCommandBar';
import { RtsAeRestockModal } from './RtsAeRestockModal';
import { RtsInspectDrawer } from './RtsInspectDrawer';

interface ActiveViewHandle {
  viewId: string;
  epoch: number;
  topic: string;
  binaryChannel: number;
  anchorId: string;
  effectiveRadius: number;
  offBinary: () => void;
  decoder: RtsBinaryDecoder;
}

interface ContextMenuState {
  clientX: number;
  clientY: number;
  worldPos: { x: number; y: number; z: number } | null;
}

const GROUPS_STORAGE_PREFIX = 'griddeck_rts_groups_';

function loadGroups(anchorId: string): ControlGroupMap {
  if (!anchorId) return {};
  try {
    const raw = localStorage.getItem(GROUPS_STORAGE_PREFIX + anchorId);
    return raw ? (JSON.parse(raw) as ControlGroupMap) : {};
  } catch {
    return {};
  }
}

function saveGroups(anchorId: string, groups: ControlGroupMap): void {
  if (!anchorId) return;
  try {
    localStorage.setItem(GROUPS_STORAGE_PREFIX + anchorId, JSON.stringify(groups));
  } catch { /* ignore */ }
}

export default function RtsSandboxPanel({ hello, tierPreset, effectiveParams, rtsFocusTarget }: PanelProps) {
  const [anchors, setAnchors] = useState<RtsAnchorInfo[]>([]);
  const [selectedAnchorId, setSelectedAnchorId] = useState<string>('');
  const [activeAnchor, setActiveAnchor] = useState<RtsAnchorInfo | null>(null);
  const [effectiveRadius, setEffectiveRadius] = useState<number>(16);
  const [gtAvailable, setGtAvailable] = useState<boolean>(false);
  const [viewStatus, setViewStatus] = useState<string>('待选择 RTS 节点');
  const [contextLost, setContextLost] = useState<boolean>(false);
  const [stats, setStats] = useState<{ chunks: number; visibleVoxels: number; fps: number; loadedTextures: number }>({
    chunks: 0, visibleVoxels: 0, fps: 0, loadedTextures: 0
  });

  // RTS-2 Visual & Camera Dual Modes
  const rtsTierParams = (effectiveParams?.rts || {}) as Record<string, unknown>;
  const renderQuality = typeof rtsTierParams.renderQuality === 'string' ? rtsTierParams.renderQuality : 'medium';
  const tierVisualMode: VisualMode = rtsTierParams.visualMode === 'tactical' || tierPreset === 'L1' ? 'tactical' : 'textures';
  const [visualMode, setVisualMode] = useState<VisualMode>(tierVisualMode);
  const [cameraMode, setCameraMode] = useState<CameraMode>('ortho');
  const [userVisualOverride, setUserVisualOverride] = useState<boolean>(false);

  // Y-axis slice slider state (D4-A)
  const [yMin, setYMin] = useState<number>(0);
  const [yMax, setYMax] = useState<number>(255);
  const [sliceBusy, setSliceBusy] = useState<boolean>(false);

  // Layer toggles
  const [layers, setLayers] = useState<LayerFilter>({
    terrain: true, building: true, machine: true, pipe: true,
    ae: true, fluid: true, entities: true, unloaded: true, mobileRings: true, markers: true
  });

  // Selection, Control Groups & Context Menu (RTS-2)
  const [selectedMachines, setSelectedMachines] = useState<Array<{ x: number; y: number; z: number }>>([]);
  const [boxDragRect, setBoxDragRect] = useState<BoxSelectRect | null>(null);
  const [controlGroups, setControlGroups] = useState<ControlGroupMap>({});
  const [ctxMenu, setCtxMenu] = useState<ContextMenuState | null>(null);
  const [controlBusy, setControlBusy] = useState<boolean>(false);

  // Inspector, Machine List, Markers & AE Status
  const [inspectedBlock, setInspectedBlock] = useState<RtsBlockInspect | null>(null);
  const [inspectLoading, setInspectLoading] = useState<boolean>(false);
  const [inspectError, setInspectError] = useState<string | null>(null);
  const [machines, setMachines] = useState<RtsMachineInfo[]>([]);
  const [machineTotal, setMachineTotal] = useState<number>(0);
  const [faultCount, setFaultCount] = useState<number>(0);
  const [machineFilter, setMachineFilter] = useState<string>('all');
  const [markers, setMarkers] = useState<RtsMarkerInfo[]>([]);
  const [aeAvailable, setAeAvailable] = useState<boolean>(false);
  const [aeRestockTarget, setAeRestockTarget] = useState<string | null>(null);

  // Minimap & Fog of War state
  const [camState, setCamState] = useState({ relX: 0, relZ: 0, yaw: Math.PI / 4, halfSpan: 20 });
  const [liveEntities, setLiveEntities] = useState<RtsEntityMarker[]>([]);
  const [liveMachineOverlays, setLiveMachineOverlays] = useState<RtsMachineOverlay[]>([]);
  const [minimapTick, setMinimapTick] = useState(0);

  // Settings, Virtual Node Creator & Banner
  const [settingsOpen, setSettingsOpen] = useState<boolean>(false);
  const [settings, setSettings] = useState<RtsSettings | null>(null);
  const [settingsSaving, setSettingsSaving] = useState<boolean>(false);
  const [banner, setBanner] = useState<string>('');
  const lastAppliedFocusRef = useRef<string>('');
  const canCreateVirtualNode =
    hello.user.role !== 'GUEST' && ((hello.capabilities || []).includes('ext.rts.virtual_anchors') || hello.user.op);
  const [createOpen, setCreateOpen] = useState<boolean>(false);
  const [newNodeName, setNewNodeName] = useState<string>('');
  const [newNodeDim, setNewNodeDim] = useState<number>(0);
  const [newNodeX, setNewNodeX] = useState<number>(0);
  const [newNodeY, setNewNodeY] = useState<number>(64);
  const [newNodeZ, setNewNodeZ] = useState<number>(0);
  const [newNodeTier, setNewNodeTier] = useState<number>(2);
  const [creatingNode, setCreatingNode] = useState<boolean>(false);

  // Cross-panel 3D RTS focus linkage (from Power / GT Machines / Link Scanner / Topology)
  useEffect(() => {
    if (!rtsFocusTarget) return;
    const key = `${rtsFocusTarget.dim}:${rtsFocusTarget.x}:${rtsFocusTarget.y}:${rtsFocusTarget.z}:${rtsFocusTarget.label || ''}`;
    if (anchors.length > 0 && lastAppliedFocusRef.current !== key) {
      const sameDim = anchors.filter((a) => a.dim === rtsFocusTarget.dim);
      if (sameDim.length > 0) {
        let nearest = sameDim[0];
        let bestDist = Infinity;
        for (const a of sameDim) {
          const dx = a.x - rtsFocusTarget.x;
          const dz = a.z - rtsFocusTarget.z;
          const d = dx * dx + dz * dz;
          if (d < bestDist) {
            bestDist = d;
            nearest = a;
          }
        }
        if (nearest.anchorId !== selectedAnchorId) {
          setSelectedAnchorId(nearest.anchorId);
        }
      }
    }
    if (rendererRef.current && activeAnchor && activeAnchor.dim === rtsFocusTarget.dim && lastAppliedFocusRef.current !== key) {
      lastAppliedFocusRef.current = key;
      rendererRef.current.focusWorldBlock(rtsFocusTarget.x, rtsFocusTarget.y, rtsFocusTarget.z);
      setBanner(`🎯 已定位至目标: ${rtsFocusTarget.label || '坐标点'} (维度 ${rtsFocusTarget.dim} · ${rtsFocusTarget.x}, ${rtsFocusTarget.y}, ${rtsFocusTarget.z})`);
    }
  }, [rtsFocusTarget, anchors, activeAnchor, selectedAnchorId]);

  // Optional zero-coupling VEH-1 Drone Fleet linkage (active ONLY when ext.vehicle is enabled)
  const vehicleEnabled = hello.extensions.some((e) => e.id === 'vehicle');
  const vehTierParams = (effectiveParams?.vehicle || {}) as Record<string, unknown>;
  const showDronePaths = vehTierParams.showFlightPath !== false;
  const [drones, setDrones] = useState<RtsDroneOverlay[]>([]);
  const [selectedDroneIds, setSelectedDroneIds] = useState<string[]>([]);
  const [followDroneId, setFollowDroneId] = useState<string | null>(null);
  const [directDriveId, setDirectDriveId] = useState<string | null>(null);
  const dronesRef = useRef<RtsDroneOverlay[]>([]);
  const selectedDroneIdsRef = useRef<string[]>([]);
  const followDroneIdRef = useRef<string | null>(null);
  const directDriveIdRef = useRef<string | null>(null);
  const rtsDriveKeysRef = useRef<Set<string>>(new Set());
  const rtsDrivePadRef = useRef<{ throttle: number; steer: number } | null>(null);
  dronesRef.current = drones;
  selectedDroneIdsRef.current = selectedDroneIds;
  followDroneIdRef.current = followDroneId;
  directDriveIdRef.current = directDriveId;

  const viewportRef = useRef<HTMLDivElement | null>(null);
  const rendererRef = useRef<RtsSceneRenderer | null>(null);
  const activeViewRef = useRef<ActiveViewHandle | null>(null);
  const activeAnchorRef = useRef<RtsAnchorInfo | null>(null);
  const machinesRef = useRef<RtsMachineInfo[]>([]);
  const selectedMachinesRef = useRef<Array<{ x: number; y: number; z: number }>>([]);
  const controlGroupsRef = useRef<ControlGroupMap>({});
  const fogMemoryRef = useRef<RtsFogMemory | null>(null);
  const liveColsRef = useRef<Map<string, FogColumn>>(new Map());
  const lastGroupRecallRef = useRef<{ slot: number; ts: number }>({ slot: 0, ts: 0 });

  machinesRef.current = machines;
  selectedMachinesRef.current = selectedMachines;
  controlGroupsRef.current = controlGroups;

  const requireModules = settings ? settings.requireNodeToolModules : true;
  const allowRemoteFix = settings ? settings.allowRemoteMaintenanceFix : false;
  const nodeMods = activeAnchor?.modules || [];
  const hasMallet = !requireModules || nodeMods.includes('mallet');
  const hasTool = !requireModules || nodeMods.includes('tool');
  const hasAeLink = !requireModules || nodeMods.includes('aelink');

  // ---- 1. Mount & Dispose Three.js Renderer + IndexedDB Fog Memory ----
  useEffect(() => {
    const el = viewportRef.current;
    if (!el) return;
    const fog = new RtsFogMemory();
    fogMemoryRef.current = fog;

    const renderer = new RtsSceneRenderer(el, {
      onBlockPick: (wx, wy, wz, shiftKey, isDbl) => {
        setCtxMenu(null);
        void handleSinglePick(wx, wy, wz, shiftKey, isDbl);
      },
      onBoxSelect: (list, shiftKey) => {
        setCtxMenu(null);
        applyMachineSelection(list, shiftKey);
      },
      onRightClickContext: (clientX, clientY, hitWorld) => {
        setCtxMenu({ clientX, clientY, worldPos: hitWorld });
      },
      onBoxDragChange: (rect) => setBoxDragRect(rect),
      onCameraMoved: (relX, relZ, yaw, halfSpan) => setCamState({ relX, relZ, yaw, halfSpan }),
      onTopColumnsUpdated: (cols) => {
        liveColsRef.current = cols;
        fog.mergeLiveColumns(cols);
        setMinimapTick((t) => t + 1);
      },
      onContextLost: (lost) => setContextLost(lost),
      onStats: (s) => setStats(s)
    });
    rendererRef.current = renderer;
    renderer.setRenderQuality(renderQuality);
    renderer.setVisualMode(visualMode);
    renderer.setCameraMode(cameraMode);
    renderer.setLayers(layers);

    return () => {
      void closeCurrentView();
      renderer.dispose();
      rendererRef.current = null;
      fog.dispose();
      fogMemoryRef.current = null;
    };
  }, []);

  // Global RTS hotkeys: O (ortho/persp), V (textures/tactical), Ctrl+1..9 / 1..9 (groups), Esc (clear)
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      const k = e.key.toLowerCase();
      if (k === 'escape') {
        setCtxMenu(null);
        applyMachineSelection([], false);
      } else if (k === 'o') {
        setCameraMode((prev) => {
          const next: CameraMode = prev === 'ortho' ? 'perspective' : 'ortho';
          rendererRef.current?.setCameraMode(next);
          return next;
        });
      } else if (k === 'v') {
        setUserVisualOverride(true);
        setVisualMode((prev) => {
          const next: VisualMode = prev === 'textures' ? 'tactical' : 'textures';
          rendererRef.current?.setVisualMode(next);
          return next;
        });
      } else if (k >= '1' && k <= '9') {
        const slot = Number(k);
        if (e.ctrlKey) {
          e.preventDefault();
          bindControlGroup(slot);
        } else {
          const now = performance.now();
          const isDouble = lastGroupRecallRef.current.slot === slot && (now - lastGroupRecallRef.current.ts < 420);
          lastGroupRecallRef.current = { slot, ts: now };
          recallControlGroup(slot, isDouble);
        }
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  // Sync tier params
  useEffect(() => {
    rendererRef.current?.setRenderQuality(renderQuality);
  }, [renderQuality]);

  useEffect(() => {
    if (!userVisualOverride) {
      setVisualMode(tierVisualMode);
      rendererRef.current?.setVisualMode(tierVisualMode);
    }
  }, [tierVisualMode, userVisualOverride]);

  useEffect(() => {
    const tierMaxR = typeof rtsTierParams.maxVisibleRadius === 'number' ? rtsTierParams.maxVisibleRadius : null;
    const anchor = activeAnchorRef.current;
    if (tierMaxR !== null && anchor) {
      const nextEff = Math.min(anchor.radius, tierMaxR);
      setEffectiveRadius(nextEff);
      rendererRef.current?.setAnchorOrigin(anchor.dim, anchor.x, anchor.y, anchor.z, nextEff);
    }
  }, [tierPreset, rtsTierParams.maxVisibleRadius, rtsTierParams.showPipes]);

  // Optional VEH-1 drone telemetry subscription & follow-camera tracking
  useEffect(() => {
    if (!vehicleEnabled) {
      setDrones([]);
      setSelectedDroneIds([]);
      setFollowDroneId(null);
      rendererRef.current?.updateDrones([], [], false);
      return;
    }
    let subscribed = false;
    void socket.request('ext.vehicle.fleet.list', { payload: {} }, 4000)
      .then((res) => {
        const p = (res.payload || res) as Record<string, unknown>;
        if (p.ok && Array.isArray(p.drones)) {
          setDrones(p.drones as RtsDroneOverlay[]);
        }
      })
      .catch(() => {});
    void socket.request('subscribe', { topic: 'ext.vehicle:fleet:live' }, 4000)
      .then(() => { subscribed = true; })
      .catch(() => {});

    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.vehicle.fleet.telemetry') {
        const p = (msg.payload || msg) as Record<string, unknown>;
        if (Array.isArray(p.drones)) {
          const list = p.drones as RtsDroneOverlay[];
          setDrones(list);
          const fId = followDroneIdRef.current;
          const anchor = activeAnchorRef.current;
          if (fId && anchor) {
            const targetDrone = list.find((d) => d.droneId === fId && d.loaded && d.dim === anchor.dim);
            if (targetDrone) {
              rendererRef.current?.panToRelative(targetDrone.x - anchor.x, targetDrone.z - anchor.z);
            }
          }
        }
      }
    });

    return () => {
      offText();
      if (subscribed) {
        void socket.request('unsubscribe', { topic: 'ext.vehicle:fleet:live' }, 2000).catch(() => {});
      }
    };
  }, [vehicleEnabled]);

  useEffect(() => {
    rendererRef.current?.updateDrones(drones, selectedDroneIds, showDronePaths);
  }, [drones, selectedDroneIds, showDronePaths, selectedAnchorId]);

  // VEH-2 RTS 3D Direct-Drive WASD / Floating D-Pad controller
  function sendRtsDrivePulse(droneId: string, throttle: number, steer: number, brake: boolean) {
    void socket.request('ext.vehicle.vehicle.drive', {
      payload: { droneId, throttle, steer, brake }
    }, 2000).catch(() => {});
  }

  useEffect(() => {
    rendererRef.current?.setCameraKeysEnabled(!directDriveId);
    if (!directDriveId) {
      rtsDriveKeysRef.current.clear();
      rtsDrivePadRef.current = null;
      return;
    }
    const onKeyDown = (e: KeyboardEvent) => {
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      const k = e.key.toLowerCase();
      if (k === 'escape') {
        setDirectDriveId(null);
        sendRtsDrivePulse(directDriveId, 0, 0, true);
        return;
      }
      if (k === ' ') {
        e.preventDefault();
        rtsDriveKeysRef.current.clear();
        sendRtsDrivePulse(directDriveId, 0, 0, true);
        return;
      }
      if (['w', 'a', 's', 'd', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright'].includes(k)) {
        e.preventDefault();
        rtsDriveKeysRef.current.add(k);
      }
    };
    const onKeyUp = (e: KeyboardEvent) => {
      rtsDriveKeysRef.current.delete(e.key.toLowerCase());
    };
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    const timer = window.setInterval(() => {
      const id = directDriveIdRef.current;
      if (!id) return;
      let thr = 0;
      let str = 0;
      const pad = rtsDrivePadRef.current;
      if (pad) {
        thr = pad.throttle;
        str = pad.steer;
      } else {
        const ks = rtsDriveKeysRef.current;
        if (ks.has('w') || ks.has('arrowup')) thr += 1;
        if (ks.has('s') || ks.has('arrowdown')) thr -= 1;
        if (ks.has('a') || ks.has('arrowleft')) str -= 1;
        if (ks.has('d') || ks.has('arrowright')) str += 1;
      }
      if (thr !== 0 || str !== 0) {
        sendRtsDrivePulse(id, thr, str, false);
      }
    }, 160);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
      window.clearInterval(timer);
      rendererRef.current?.setCameraKeysEnabled(true);
    };
  }, [directDriveId]);

  async function dispatchDronesTo(x: number, y: number, z: number, label: string) {
    if (!vehicleEnabled) return;
    const anchor = activeAnchorRef.current;
    let ids = selectedDroneIdsRef.current;
    if (ids.length === 0) {
      const online = dronesRef.current.filter((d) => d.loaded && (!anchor || d.dim === anchor.dim));
      if (online.length === 0) {
        setBanner('当前维度暂无在线无人机可派遣');
        return;
      }
      ids = [online[0].droneId];
      setSelectedDroneIds(ids);
    }
    setCtxMenu(null);
    try {
      const res = await socket.request('ext.vehicle.drone.command', {
        payload: { droneIds: ids, action: 'move', x, y: Math.max(2, Math.min(253, y)), z }
      }, 5000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setBanner(`派遣无人机失败: ${String(p.message || p.code || '')}`);
      } else {
        setBanner(`已派遣 ${Number(p.succeeded || 0)} 架无人机飞往 ${label}`);
      }
    } catch (e: unknown) {
      setBanner(`派遣请求异常: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function quickDroneAction(droneId: string, action: 'hover' | 'rth') {
    if (!vehicleEnabled) return;
    try {
      const res = await socket.request('ext.vehicle.drone.command', {
        payload: { droneIds: [droneId], action }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      setBanner(p.ok ? `无人机指令「${action === 'hover' ? '悬停/驻车' : '返航'}」已下发` : `指令失败: ${String(p.message || '')}`);
    } catch { /* ignore */ }
  }

  // ---- 2. Poll Anchors, Settings & Markers ----
  async function fetchSettingsQuiet() {
    try {
      const res = await socket.request('ext.rts.settings.get', { payload: {} }, 3000);
      const p = (res.payload || res) as unknown as RtsSettings;
      if (p && typeof p.maxRadius === 'number') setSettings(p);
    } catch { /* ignore */ }
  }

  async function fetchAeStatus(anchorId?: string) {
    try {
      const res = await socket.request('ext.rts.ae.status', { payload: { anchorId: anchorId || '' } }, 3000);
      const p = (res.payload || res) as Record<string, unknown>;
      setAeAvailable(Boolean(p.aeAvailable));
    } catch { /* ignore */ }
  }

  async function fetchMarkers(dim?: number) {
    try {
      const payload = dim !== undefined ? { dim } : {};
      const res = await socket.request('ext.rts.markers.list', { payload }, 3000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (p.ok && Array.isArray(p.markers)) {
        const list = p.markers as RtsMarkerInfo[];
        setMarkers(list);
        rendererRef.current?.setMarkers(list);
      }
    } catch { /* ignore */ }
  }

  async function fetchAnchors(autoSelect = false, forceSelectFirst = false) {
    try {
      const res = await socket.request('ext.rts.nodes.list', { payload: {} }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      const list = Array.isArray(p.anchors) ? (p.anchors as RtsAnchorInfo[]) : [];
      setGtAvailable(Boolean(p.gtAvailable));
      setAnchors(list);
      rendererRef.current?.setOverlayAnchors(list);

      if ((forceSelectFirst || (autoSelect && !selectedAnchorId)) && list.length > 0) {
        const preferred = list.find((a) => a.kind === 'fixed' && a.loaded) || list[0];
        setSelectedAnchorId(preferred.anchorId);
      }
      const cur = activeAnchorRef.current;
      if (cur) {
        const fresh = list.find((a) => a.anchorId === cur.anchorId);
        if (fresh) {
          activeAnchorRef.current = fresh;
          setActiveAnchor(fresh);
          const tierMaxR = typeof rtsTierParams.maxVisibleRadius === 'number' ? rtsTierParams.maxVisibleRadius : 64;
          const nextEff = Math.min(fresh.radius, tierMaxR);
          if (nextEff !== effectiveRadius || fresh.x !== cur.x || fresh.y !== cur.y || fresh.z !== cur.z) {
            setEffectiveRadius(nextEff);
            rendererRef.current?.setAnchorOrigin(fresh.dim, fresh.x, fresh.y, fresh.z, nextEff);
          }
        }
      }
    } catch { /* ignore */ }
  }

  useEffect(() => {
    void fetchSettingsQuiet();
    void fetchAnchors(true);
    const timer = window.setInterval(() => {
      void fetchAnchors(false);
    }, 3000);
    return () => window.clearInterval(timer);
  }, []);

  // ---- 3. Open / Close Per-Session Isolated RTS View (D1-A) ----
  async function closeCurrentView(): Promise<void> {
    const h = activeViewRef.current;
    activeViewRef.current = null;
    if (!h) return;
    h.offBinary();
    h.decoder.dispose();
    try { await socket.request('unsubscribe', { topic: h.topic }, 2000); } catch { /* ignore */ }
    try { await socket.request('ext.rts.view.close', { payload: { viewId: h.viewId } }, 2000); } catch { /* ignore */ }
  }

  async function openAnchorView(anchorId: string): Promise<void> {
    await closeCurrentView();
    applyMachineSelection([], false);
    if (!anchorId) {
      setActiveAnchor(null);
      activeAnchorRef.current = null;
      setViewStatus('暂无活跃节点');
      rendererRef.current?.clearAllWorldMeshes();
      return;
    }

    setViewStatus('正在建立隔离观看通道…');
    setInspectedBlock(null);
    setInspectError(null);
    setYMin(0);
    setYMax(255);
    rendererRef.current?.setYRange(0, 255);
    setControlGroups(loadGroups(anchorId));
    void fogMemoryRef.current?.loadForAnchor(anchorId).then(() => setMinimapTick((t) => t + 1));

    try {
      const openRes = await socket.request('ext.rts.view.open', { payload: { anchorId } }, 5000);
      const p = (openRes.payload || openRes) as Record<string, unknown>;
      if (!p.ok) {
        setViewStatus(`打开失败: ${String(p.message || p.code || 'unknown')}`);
        return;
      }

      const viewId = String(p.viewId);
      const epoch = Number(p.epoch);
      const topic = String(p.topic);
      const anchor = p.anchor as RtsAnchorInfo;
      const effR = Number(p.effectiveRadius || anchor.radius || 16);

      activeAnchorRef.current = anchor;
      setActiveAnchor(anchor);
      setEffectiveRadius(effR);
      rendererRef.current?.setAnchorOrigin(anchor.dim, anchor.x, anchor.y, anchor.z, effR);
      rendererRef.current?.setOverlayAnchors(anchors);

      const subRes = await socket.request('subscribe', { topic, wantBinary: true }, 4000);
      const binaryChannel = Number(subRes.binaryChannel || 0);
      if (!binaryChannel) {
        setViewStatus('未能分配二进制通道');
        return;
      }

      const decoder = new RtsBinaryDecoder(viewId, epoch, {
        onPaletteUpdated: (pal) => rendererRef.current?.setPalette(pal),
        onChunkVoxels: (cx, cz, rev, packed) => rendererRef.current?.applyChunkVoxels(cx, cz, rev, packed),
        onSliceVoxels: (sliceSeq, sMin, sMax, cx, cz, packed) => rendererRef.current?.applySliceVoxels(sliceSeq, sMin, sMax, cx, cz, packed),
        onEntities: (ents, machs) => {
          setLiveEntities(ents);
          setLiveMachineOverlays(machs);
          rendererRef.current?.updateEntitiesAndMachines(ents, machs);
        },
        onUnloadedChunks: (list) => rendererRef.current?.updateUnloadedChunks(list),
        onNeedResync: () => { void triggerSync(viewId, epoch, decoder); }
      });

      const offBinary = socket.onBinaryChannel(binaryChannel, decoder.handleFrame);
      activeViewRef.current = {
        viewId, epoch, topic, binaryChannel, anchorId, effectiveRadius: effR, offBinary, decoder
      };

      setViewStatus(`实时流已连接 · CH#${binaryChannel}`);
      await triggerSync(viewId, epoch, decoder);
      void refreshMachinesList(anchorId, viewId, machineFilter);
      void fetchAeStatus(anchorId);
      void fetchMarkers(anchor.dim);
    } catch (e: unknown) {
      setViewStatus(`连接异常: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function triggerSync(viewId: string, epoch: number, decoder: RtsBinaryDecoder): Promise<void> {
    try {
      await socket.request('ext.rts.node.sync', {
        payload: { viewId, epoch, knownPaletteRev: decoder.paletteRev, knownChunks: decoder.getKnownChunksObject() }
      }, 4000);
    } catch { /* ignore */ }
  }

  useEffect(() => {
    if (selectedAnchorId) void openAnchorView(selectedAnchorId);
  }, [selectedAnchorId]);

  // ---- 4. Classic RTS Selection, Double-Click Same-Type & Control Groups ----
  function applyMachineSelection(coords: Array<{ x: number; y: number; z: number }>, additive: boolean) {
    setSelectedMachines((prev) => {
      const map = new Map<string, { x: number; y: number; z: number }>();
      if (additive) {
        for (const c of prev) map.set(`${c.x},${c.y},${c.z}`, c);
      }
      for (const c of coords) {
        const k = `${c.x},${c.y},${c.z}`;
        if (additive && map.has(k) && coords.length === 1) map.delete(k);
        else map.set(k, c);
      }
      const next = Array.from(map.values());
      rendererRef.current?.setMultiSelectedBlocks(next);
      return next;
    });
  }

  async function handleSinglePick(wx: number, wy: number, wz: number, shiftKey: boolean, isDoubleClick: boolean) {
    const block = await inspectCoordinates(wx, wy, wz);
    if (block && block.machine && block.machine.kind !== 'pipe') {
      if (isDoubleClick) {
        // Reign of Nether style: double-click selects all visible machines of the same MetaTileID/displayName!
        const targetMte = block.machine.metaTileId;
        const targetName = block.machine.displayName;
        const matched = machinesRef.current
          .filter((m) => m.kind !== 'pipe' && (targetMte >= 0 ? m.metaTileId === targetMte : m.displayName === targetName))
          .map((m) => ({ x: m.x, y: m.y, z: m.z }));
        applyMachineSelection(matched.length > 0 ? matched : [{ x: wx, y: wy, z: wz }], shiftKey);
        setBanner(`双击选中同类机器 ${matched.length} 台`);
      } else {
        applyMachineSelection([{ x: wx, y: wy, z: wz }], shiftKey);
      }
    } else if (!shiftKey) {
      applyMachineSelection([], false);
    }
  }

  function bindControlGroup(slot: number) {
    const anchor = activeAnchorRef.current;
    if (!anchor) return;
    const sel = selectedMachinesRef.current;
    const next: ControlGroupMap = { ...controlGroupsRef.current, [slot]: sel };
    setControlGroups(next);
    saveGroups(anchor.anchorId, next);
    setBanner(sel.length > 0 ? `已将 ${sel.length} 台机器绑定到编队 [${slot}]` : `已清空编队 [${slot}]`);
  }

  function recallControlGroup(slot: number, focus: boolean) {
    const list = controlGroupsRef.current[slot] || [];
    if (list.length === 0) return;
    applyMachineSelection(list, false);
    if (focus) {
      let sx = 0, sy = 0, sz = 0;
      for (const c of list) { sx += c.x; sy += c.y; sz += c.z; }
      rendererRef.current?.focusWorldBlock(
        Math.round(sx / list.length),
        Math.round(sy / list.length),
        Math.round(sz / list.length)
      );
    }
  }

  // ---- 5. Batch GT5U Control Execution ----
  async function executeBatchAction(action: string, customTargets?: Array<{ x: number; y: number; z: number }>) {
    const anchor = activeAnchorRef.current;
    const targets = customTargets || selectedMachinesRef.current;
    if (!anchor || targets.length === 0) return;
    setCtxMenu(null);
    setControlBusy(true);
    try {
      const res = await socket.request('ext.rts.control.batch', {
        payload: { anchorId: anchor.anchorId, action, targets }
      }, 6000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setBanner(`执行受阻 [${String(p.code || 'err')}]: ${String(p.message || '失败')}`);
      } else {
        const okCount = Number(p.succeeded || 0);
        const failCount = Number(p.failed || 0);
        const actionNames: Record<string, string> = {
          enable: '软锤启动',
          disable: '软锤暂停',
          muffle_on: '开启消音',
          muffle_off: '取消消音',
          next_mode: '切换模式',
          batch_on: '开启批处理',
          batch_off: '关闭批处理',
          check_structure: '复查结构',
          fix_maintenance: '远程修机'
        };
        setBanner(`指令「${actionNames[action] || action}」完成：成功 ${okCount} 台` + (failCount > 0 ? `，失败/跳过 ${failCount} 台` : ''));
        void refreshMachinesList();
        if (targets.length === 1) {
          void inspectCoordinates(targets[0].x, targets[0].y, targets[0].z);
        }
      }
    } catch (e: unknown) {
      setBanner(`控制请求失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setControlBusy(false);
    }
  }

  // ---- 6. Tactical Markers & Zones ----
  async function createTacticalMarker(kind: 'rally' | 'alert' | 'zone', pos?: { x: number; y: number; z: number } | null) {
    const anchor = activeAnchorRef.current;
    if (!anchor) return;
    setCtxMenu(null);
    const p = pos || (inspectedBlock ? { x: inspectedBlock.x, y: inspectedBlock.y, z: inspectedBlock.z } : { x: anchor.x, y: anchor.y, z: anchor.z });
    const defaultLabel = kind === 'rally' ? '集结点' : kind === 'alert' ? '警报/待修' : '规划区';
    const name = window.prompt(`输入${defaultLabel}名称：`, `${defaultLabel} (${p.x},${p.z})`);
    if (!name || !name.trim()) return;
    try {
      const res = await socket.request('ext.rts.markers.upsert', {
        payload: {
          anchorId: anchor.anchorId,
          kind,
          name: name.trim(),
          dim: anchor.dim,
          x: kind === 'zone' ? p.x - 4 : p.x,
          y: p.y,
          z: kind === 'zone' ? p.z - 4 : p.z,
          x2: kind === 'zone' ? p.x + 4 : p.x,
          z2: kind === 'zone' ? p.z + 4 : p.z,
          radius: 4
        }
      }, 4000);
      const out = (res.payload || res) as Record<string, unknown>;
      if (out.ok) {
        setBanner(`已保存战术标记「${name.trim()}」`);
        void fetchMarkers(anchor.dim);
      }
    } catch (e: unknown) {
      setBanner(`保存标记失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function deleteTacticalMarker(id: string) {
    try {
      await socket.request('ext.rts.markers.delete', { payload: { id } }, 4000);
      void fetchMarkers(activeAnchorRef.current?.dim);
    } catch (e: unknown) {
      setBanner(`删除标记失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  // ---- 7. Y-Slice, Inspect, Machines, Rename, OP Settings ----
  function handleYChange(nextMin: number, nextMax: number) {
    const a = Math.max(0, Math.min(255, nextMin));
    const b = Math.max(a, Math.min(255, nextMax));
    setYMin(a);
    setYMax(b);
    rendererRef.current?.setYRange(a, b);
  }

  async function commitYSlice(nextMin: number, nextMax: number) {
    const h = activeViewRef.current;
    if (!h) return;
    if (nextMin === 0 && nextMax === 255) {
      rendererRef.current?.clearSliceOverlay();
      return;
    }
    setSliceBusy(true);
    try {
      await socket.request('ext.rts.view.slice', {
        payload: { viewId: h.viewId, epoch: h.epoch, yMin: nextMin, yMax: nextMax }
      }, 4000);
    } catch { /* ignore */ } finally { setSliceBusy(false); }
  }

  async function inspectCoordinates(wx: number, wy: number, wz: number): Promise<RtsBlockInspect | null> {
    const anchor = activeAnchorRef.current;
    const h = activeViewRef.current;
    if (!anchor) return null;
    setInspectLoading(true);
    setInspectError(null);
    try {
      const res = await socket.request('ext.rts.inspect.block', {
        payload: { anchorId: anchor.anchorId, viewId: h?.viewId || '', dim: anchor.dim, x: wx, y: wy, z: wz }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setInspectedBlock(null);
        setInspectError(`[${String(p.code || 'error')}] ${String(p.message || '检视失败')}`);
        return null;
      }
      const blk = p.block as RtsBlockInspect;
      setInspectedBlock(blk);
      return blk;
    } catch (e: unknown) {
      setInspectError(e instanceof Error ? e.message : String(e));
      return null;
    } finally {
      setInspectLoading(false);
    }
  }

  async function refreshMachinesList(anchorId?: string, viewId?: string, filter?: string): Promise<void> {
    const aid = anchorId || activeAnchorRef.current?.anchorId;
    if (!aid) return;
    const f = filter ?? machineFilter;
    try {
      const res = await socket.request('ext.rts.machines.list', {
        payload: { anchorId: aid, viewId: viewId || activeViewRef.current?.viewId || '', status: f, page: 1, pageSize: 200 }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (p.ok) {
        setMachines((p.machines as RtsMachineInfo[]) || []);
        setMachineTotal(Number(p.total || 0));
        setFaultCount(Number(p.faultCount || 0));
      }
    } catch { /* ignore */ }
  }

  async function handleRenameNode() {
    const anchor = activeAnchorRef.current;
    if (!anchor || anchor.kind !== 'fixed') return;
    const nextName = window.prompt('输入新的 RTS 指挥节点名称：', anchor.name);
    if (!nextName || !nextName.trim()) return;
    try {
      await socket.request('ext.rts.nodes.rename', { payload: { anchorId: anchor.anchorId, name: nextName.trim() } }, 4000);
      setBanner(`已重命名为 ${nextName.trim()}`);
      void fetchAnchors(false);
    } catch (e: unknown) {
      setBanner(`重命名失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function handleCreateVirtualNode() {
    setCreatingNode(true);
    try {
      const res = await socket.request(
        'ext.rts.nodes.create',
        {
          payload: {
            name: newNodeName.trim(),
            dim: Number(newNodeDim) || 0,
            x: Math.round(Number(newNodeX) || 0),
            y: Math.max(0, Math.min(255, Math.round(Number(newNodeY) || 64))),
            z: Math.round(Number(newNodeZ) || 0),
            tier: Math.max(1, Math.min(3, Number(newNodeTier) || 2))
          }
        },
        6000
      );
      const p = (res.payload || res) as { anchor?: RtsAnchorInfo };
      setCreateOpen(false);
      setNewNodeName('');
      await fetchAnchors(false);
      if (p.anchor?.anchorId) {
        setSelectedAnchorId(p.anchor.anchorId);
        setBanner(`已创建虚拟坐标节点「${p.anchor.name}」`);
      }
    } catch (e: unknown) {
      setBanner(`创建虚拟节点失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setCreatingNode(false);
    }
  }

  async function handleDeleteVirtualNode() {
    const anchor = activeAnchorRef.current;
    if (!anchor || !anchor.virtual) return;
    if (!window.confirm(`确认删除虚拟坐标节点「${anchor.name}」？`)) return;
    try {
      await socket.request('ext.rts.nodes.delete', { payload: { anchorId: anchor.anchorId } }, 4000);
      setBanner(`已删除虚拟坐标节点「${anchor.name}」`);
      setSelectedAnchorId('');
      await fetchAnchors(true, true);
    } catch (e: unknown) {
      setBanner(`删除虚拟节点失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function openOpSettings() {
    try {
      const res = await socket.request('ext.rts.settings.get', { payload: {} }, 4000);
      setSettings((res.payload || res) as unknown as RtsSettings);
      setSettingsOpen(true);
    } catch (e: unknown) {
      setBanner(`读取配置失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function saveOpSettings() {
    if (!settings) return;
    setSettingsSaving(true);
    try {
      const res = await socket.request('ext.rts.settings.set', { payload: settings }, 4000);
      setSettings((res.payload || res) as unknown as RtsSettings);
      setSettingsOpen(false);
      setBanner('已保存 RTS 全局配额与模块门禁配置');
      void fetchAnchors(false);
      void fetchAeStatus(activeAnchorRef.current?.anchorId);
    } catch (e: unknown) {
      setBanner(`保存失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setSettingsSaving(false);
    }
  }

  function toggleLayer(k: keyof LayerFilter) {
    setLayers((prev) => {
      const next = { ...prev, [k]: !prev[k] };
      rendererRef.current?.setLayers(next);
      return next;
    });
  }

  const selBoxStyle = boxDragRect
    ? `left:${Math.min(boxDragRect.x1, boxDragRect.x2)}px;top:${Math.min(boxDragRect.y1, boxDragRect.y2)}px;width:${Math.abs(boxDragRect.x2 - boxDragRect.x1)}px;height:${Math.abs(boxDragRect.y2 - boxDragRect.y1)}px;`
    : '';

  return (
    <div class="rts-root" onClick={() => ctxMenu && setCtxMenu(null)}>
      {/* Top Toolbar */}
      <div class="rts-toolbar card">
        <div class="row" style="gap:6px;flex:1;min-width:260px">
          <select
            value={selectedAnchorId}
            onChange={(e) => setSelectedAnchorId((e.target as HTMLSelectElement).value)}
            style="min-width:230px"
          >
            {anchors.length === 0 && (
              <option value="">
                {canCreateVirtualNode ? '暂无节点（可点击右侧「+ 坐标节点」创建）' : '暂无 RTS 节点（请在游戏内放置 RTS 指挥节点）'}
              </option>
            )}
            {anchors.map((a) => (
              <option key={a.anchorId} value={a.anchorId}>
                {a.kind === 'mobile' ? `[移动 · ${a.ownerExt}] ` : a.virtual ? `[虚拟 · T${a.tier}] ` : `[T${a.tier}] `}
                {a.name} · 维度 {a.dim} ({a.x},{a.y},{a.z}) · r={a.radius}
                {a.kind === 'fixed' && !a.loaded && !a.virtual ? ' [离线索引]' : ''}
                {a.hasChunkLoader ? ' ★常驻' : ''}
              </option>
            ))}
          </select>

          <button class="btn" onClick={() => void fetchAnchors(false)}>刷新</button>
          {canCreateVirtualNode && (
            <button
              class={`btn ${createOpen ? 'active' : 'primary'}`}
              title="无方块创建持久化虚拟坐标观测节点（纯服务端模式可用）"
              onClick={() => {
                if (!createOpen && rtsFocusTarget) {
                  setNewNodeDim(rtsFocusTarget.dim);
                  setNewNodeX(rtsFocusTarget.x);
                  setNewNodeY(rtsFocusTarget.y);
                  setNewNodeZ(rtsFocusTarget.z);
                  setNewNodeName(rtsFocusTarget.label || '');
                }
                setCreateOpen((v) => !v);
              }}
            >
              + 坐标节点
            </button>
          )}
          {activeAnchor && activeAnchor.kind === 'fixed' && (
            <button class="btn" onClick={handleRenameNode}>改名</button>
          )}
          {activeAnchor && activeAnchor.virtual && hello.user.role !== 'GUEST' && (
            <button class="btn danger" onClick={handleDeleteVirtualNode}>删除</button>
          )}
          <button
            class={`btn ${cameraMode === 'ortho' ? 'active' : ''}`}
            title="快捷键 O 切换 45° 正交 RTS 视角 / 自由透视"
            onClick={() => {
              const next: CameraMode = cameraMode === 'ortho' ? 'perspective' : 'ortho';
              setCameraMode(next);
              rendererRef.current?.setCameraMode(next);
            }}
          >
            {cameraMode === 'ortho' ? '正交 45° (O)' : '自由透视 (O)'}
          </button>
          <button
            class={`btn ${visualMode === 'textures' ? 'active' : ''}`}
            title={`快捷键 V 切换客户端真实方块贴图 / 工业战术简模（已同步 ${stats.loadedTextures} 种贴图）`}
            onClick={() => {
              setUserVisualOverride(true);
              const next: VisualMode = visualMode === 'textures' ? 'tactical' : 'textures';
              setVisualMode(next);
              rendererRef.current?.setVisualMode(next);
            }}
          >
            {visualMode === 'textures' ? '真实贴图 (V)' : '战术简模 (V)'}
          </button>
          <button class="btn" onClick={() => rendererRef.current?.resetCamera()}>重置 (R)</button>
          {hello.user.op && (
            <button class="btn" onClick={openOpSettings}>沙盘配置</button>
          )}
        </div>

        <div class="row" style="gap:7px;font-size:0.88rem">
          <span class={`badge ${gtAvailable ? 'b-ok' : 'b-warn'}`}>GT5U {gtAvailable ? '已桥接' : '未检测'}</span>
          <span class="badge b-info">圆柱 r={effectiveRadius}</span>
          <span class="muted">区块 {stats.chunks} · 体素 {stats.visibleVoxels.toLocaleString()} · {stats.fps} FPS</span>
          <span class="muted">{viewStatus}</span>
        </div>
      </div>

      {createOpen && canCreateVirtualNode && (
        <div class="card" style="padding:10px 14px;margin-bottom:8px;border-color:var(--cyan)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong>新建虚拟坐标节点（无需游戏内方块 · 按需加载区块）</strong>
            <button class="btn btn-xs" onClick={() => setCreateOpen(false)}>✕</button>
          </div>
          <div class="row" style="gap:8px;flex-wrap:wrap">
            <input
              type="text"
              placeholder="节点名称（如 主基地）"
              value={newNodeName}
              onInput={(e) => setNewNodeName((e.target as HTMLInputElement).value)}
              style="width:165px"
            />
            <label class="row" style="gap:4px">
              <span class="muted">维度</span>
              <input type="number" value={newNodeDim} onInput={(e) => setNewNodeDim(Number((e.target as HTMLInputElement).value))} style="width:68px" />
            </label>
            <label class="row" style="gap:4px">
              <span class="muted">X</span>
              <input type="number" value={newNodeX} onInput={(e) => setNewNodeX(Number((e.target as HTMLInputElement).value))} style="width:80px" />
            </label>
            <label class="row" style="gap:4px">
              <span class="muted">Y</span>
              <input type="number" min={0} max={255} value={newNodeY} onInput={(e) => setNewNodeY(Number((e.target as HTMLInputElement).value))} style="width:68px" />
            </label>
            <label class="row" style="gap:4px">
              <span class="muted">Z</span>
              <input type="number" value={newNodeZ} onInput={(e) => setNewNodeZ(Number((e.target as HTMLInputElement).value))} style="width:80px" />
            </label>
            <select value={newNodeTier} onChange={(e) => setNewNodeTier(Number((e.target as HTMLSelectElement).value))}>
              <option value={1}>T1 (半径 16)</option>
              <option value={2}>T2 (半径 32)</option>
              <option value={3}>T3 (半径 64)</option>
            </select>
            <button class="btn primary" disabled={creatingNode} onClick={handleCreateVirtualNode}>
              {creatingNode ? '创建中…' : '确认创建'}
            </button>
          </div>
        </div>
      )}

      {contextLost && (
        <div class="card error-boundary" style="padding:9px 14px;margin-bottom:8px">
          WebGL 上下文已丢失，正在等待浏览器恢复渲染…
        </div>
      )}

      {/* Main 3-Column Tactical Layout */}
      <div class="rts-workspace">
        {/* Left Control Rail */}
        <aside class="rts-left-rail">
          <div class="rts-section-title">节点插件模块</div>
          <div class="row" style="gap:4px;margin-bottom:12px">
            <span class={`badge ${hasMallet ? 'b-ok' : ''}`} title="RTS 软锤控制模块卡 (meta 3)">
              {hasMallet ? '✓ 软锤' : '✕ 软锤'}
            </span>
            <span class={`badge ${hasTool ? 'b-ok' : ''}`} title="RTS 维护与调校模块卡 (meta 4)">
              {hasTool ? '✓ 维护' : '✕ 维护'}
            </span>
            <span class={`badge ${hasAeLink && aeAvailable ? 'b-ok' : ''}`} title="RTS 物流联动模块卡 (meta 5)">
              {hasAeLink && aeAvailable ? '✓ AE联动' : '✕ AE联动'}
            </span>
            {!requireModules && <span class="badge b-warn">免卡解锁模式</span>}
          </div>

          <div class="rts-section-title">Y 轴剖面切层</div>
          <div class="muted" style="font-family:var(--mono);font-size:0.88rem;margin-bottom:5px">
            Y: {yMin} .. {yMax} {sliceBusy ? '· 扫描中…' : ''}
          </div>
          <div class="field" style="margin-bottom:6px">
            <label class="muted" style="font-size:0.85rem">上限 yMax ({yMax})</label>
            <input type="range" min={0} max={255} value={yMax}
              onInput={(e) => handleYChange(yMin, Number((e.target as HTMLInputElement).value))}
              onChange={(e) => void commitYSlice(yMin, Number((e.target as HTMLInputElement).value))} />
          </div>
          <div class="field" style="margin-bottom:6px">
            <label class="muted" style="font-size:0.85rem">下限 yMin ({yMin})</label>
            <input type="range" min={0} max={255} value={yMin}
              onInput={(e) => handleYChange(Number((e.target as HTMLInputElement).value), yMax)}
              onChange={(e) => void commitYSlice(Number((e.target as HTMLInputElement).value), yMax)} />
          </div>
          <div class="row" style="gap:4px;margin-bottom:12px">
            <button class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => { handleYChange(0, 255); void commitYSlice(0, 255); }}>全高</button>
            <button class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              handleYChange(Math.max(0, ay - 24), Math.min(255, ay + 4));
              void commitYSlice(Math.max(0, ay - 24), Math.min(255, ay + 4));
            }}>地下</button>
            <button class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              handleYChange(Math.max(0, ay - 4), Math.min(255, ay + 40));
              void commitYSlice(Math.max(0, ay - 4), Math.min(255, ay + 40));
            }}>地表</button>
          </div>

          <div class="rts-section-title">沙盘图层</div>
          <div class="rts-layer-list">
            {([
              ['terrain', '地形方块'],
              ['building', '建筑与结构'],
              ['machine', 'GT 机器与多方块'],
              ['pipe', 'GT 管道与线缆'],
              ['ae', 'AE2 设备'],
              ['fluid', '流体'],
              ['entities', '实时实体标记'],
              ['unloaded', '未加载区块框'],
              ['mobileRings', '移动锚点范围圈'],
              ['markers', '战术标记与规划区']
            ] as Array<[keyof LayerFilter, string]>).map(([k, label]) => (
              <label key={k} class="rts-check">
                <input type="checkbox" checked={layers[k]} onChange={() => toggleLayer(k)} />
                <span>{label}</span>
              </label>
            ))}
          </div>

          {vehicleEnabled && (
            <div style="margin-top:12px;padding-top:10px;border-top:1px solid var(--border)">
              <div class="rts-section-title">✈/🚜 载具编队 ({drones.filter((d) => d.loaded).length})</div>
              {drones.length === 0 ? (
                <div class="muted" style="font-size:0.85rem">暂无已部署载具（在“载具与无人机机库”或游戏内投放）</div>
              ) : (
                <div style="display:flex;flex-direction:column;gap:5px">
                  {drones.map((d) => {
                    const sel = selectedDroneIds.includes(d.droneId);
                    const following = followDroneId === d.droneId;
                    const driving = directDriveId === d.droneId;
                    const isGround = (d.vehicleClass || '').toLowerCase() === 'ground';
                    const mobileAid = `mobile:vehicle:${d.droneId}`;
                    const hasMobileAnchor = anchors.some((a) => a.anchorId === mobileAid);
                    return (
                      <div key={d.droneId} class={`rts-drone-item ${sel || driving ? 'selected' : ''}`}>
                        <div class="row" style="justify-content:space-between;gap:4px">
                          <button
                            class="btn"
                            style="flex:1;padding:2px 5px;font-size:0.85rem;text-align:left;border:none;background:transparent"
                            onClick={() => setSelectedDroneIds((prev) => prev.includes(d.droneId) ? prev.filter((x) => x !== d.droneId) : [...prev, d.droneId])}
                          >
                            <span style={`color:${sel ? '#34d399' : (isGround ? '#f59e0b' : '#e879f9')};margin-right:4px`}>{isGround ? '■' : '◆'}</span>
                            <strong>{d.name}</strong>
                          </button>
                          <span class="muted" style="font-size:0.85rem;font-family:var(--mono)">{isGround ? '陆' : '空'}{d.tier}</span>
                        </div>
                        <div class="row" style="gap:3px;margin-top:3px;flex-wrap:wrap">
                          {isGround && (
                            <button
                              class={`btn ${driving ? 'primary' : ''}`}
                              style="padding:2px 5px;font-size:0.85rem"
                              disabled={!d.loaded}
                              title="开启网页 WASD / 方向盘直控驾驶此陆地履带车并自动跟随视角"
                              onClick={() => {
                                if (driving) {
                                  setDirectDriveId(null);
                                  sendRtsDrivePulse(d.droneId, 0, 0, true);
                                } else {
                                  setDirectDriveId(d.droneId);
                                  setFollowDroneId(d.droneId);
                                  setSelectedDroneIds([d.droneId]);
                                  if (activeAnchor) {
                                    rendererRef.current?.panToRelative(d.x - activeAnchor.x, d.z - activeAnchor.z);
                                  }
                                }
                              }}
                            >
                              {driving ? '🎮驾驶中' : '🎮直控'}
                            </button>
                          )}
                          <button
                            class={`btn ${following ? 'active' : ''}`}
                            style="padding:2px 5px;font-size:0.85rem"
                            disabled={!d.loaded}
                            title="锁定镜头实时跟随此载具移动"
                            onClick={() => {
                              const next = following ? null : d.droneId;
                              setFollowDroneId(next);
                              if (next && activeAnchor) {
                                rendererRef.current?.panToRelative(d.x - activeAnchor.x, d.z - activeAnchor.z);
                              }
                            }}
                          >
                            {following ? '🎥跟随中' : '🎥跟随'}
                          </button>
                          {hasMobileAnchor && (
                            <button
                              class={`btn ${selectedAnchorId === mobileAid ? 'active' : ''}`}
                              style="padding:2px 5px;font-size:0.85rem"
                              title="切换沙盘中心为此载具的移动视野锚点"
                              onClick={() => setSelectedAnchorId(mobileAid)}
                            >
                              📡视野
                            </button>
                          )}
                          <button class="btn" style="padding:2px 5px;font-size:0.85rem" disabled={!d.loaded} onClick={() => void quickDroneAction(d.droneId, 'hover')}>停</button>
                          <button class="btn" style="padding:2px 5px;font-size:0.85rem" disabled={!d.loaded} onClick={() => void quickDroneAction(d.droneId, 'rth')}>返</button>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}
            </div>
          )}
        </aside>

        {/* Center 3D WebGL Viewport + Box Selection Marquee + Floating Toast + 2D Tactical Minimap */}
        <div class="rts-viewport-wrap">
          <div ref={viewportRef} class="rts-viewport-canvas" />

          {banner && (
            <div class="rts-floating-toast">
              <span>{banner}</span>
              <button class="btn" style="padding:2px 7px;font-size:0.85rem" onClick={() => setBanner('')}>关闭</button>
            </div>
          )}

          {boxDragRect && <div class="rts-box-select" style={selBoxStyle} />}

          {/* VEH-2 Floating RTS 3D Direct-Drive HUD */}
          {directDriveId && (() => {
            const drv = drones.find((x) => x.droneId === directDriveId);
            if (!drv) return null;
            const hold = (t: number, s: number) => { rtsDrivePadRef.current = { throttle: t, steer: s }; sendRtsDrivePulse(drv.droneId, t, s, false); };
            const rel = () => { rtsDrivePadRef.current = null; sendRtsDrivePulse(drv.droneId, 0, 0, true); };
            return (
              <div class="rts-drive-hud">
                <div class="row" style="justify-content:space-between;gap:6px">
                  <strong style="font-size:0.88rem;color:var(--amber)">🎮 {drv.name}</strong>
                  <button class="btn" style="padding:1px 6px;font-size:0.85rem" onClick={() => { setDirectDriveId(null); sendRtsDrivePulse(drv.droneId, 0, 0, true); }}>退出(Esc)</button>
                </div>
                <div class="muted" style="font-size:0.85rem;font-family:var(--mono);margin-top:2px">
                  ({drv.x.toFixed(1)}, {drv.y.toFixed(0)}, {drv.z.toFixed(1)}) · {Math.round(drv.yaw || 0)}°
                </div>
                <div class="veh-dpad">
                  <div />
                  <button class="btn" onPointerDown={() => hold(1, 0)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 1, 0, false)}>▲ W</button>
                  <div />
                  <button class="btn" onPointerDown={() => hold(0, -1)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 0, -1, false)}>◀ A</button>
                  <button class="btn danger" onClick={() => sendRtsDrivePulse(drv.droneId, 0, 0, true)}>■</button>
                  <button class="btn" onPointerDown={() => hold(0, 1)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 0, 1, false)}>▶ D</button>
                  <div />
                  <button class="btn" onPointerDown={() => hold(-1, 0)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, -1, 0, false)}>▼ S</button>
                  <div />
                </div>
              </div>
            );
          })()}

          <div class="rts-controls-hint">
            左键点选/拖框多选 · 双击选同类 · 右键指令菜单/拖拽旋转 · 中键或WASD平移 · O正交 · V贴图
          </div>

          {activeAnchor && (
            <RtsMinimap
              originX={activeAnchor.x}
              originZ={activeAnchor.z}
              dim={activeAnchor.dim}
              effectiveRadius={effectiveRadius}
              maxRadius={activeAnchor.radius}
              cameraRelX={camState.relX}
              cameraRelZ={camState.relZ}
              cameraYaw={camState.yaw}
              cameraHalfSpan={camState.halfSpan}
              fogMemory={fogMemoryRef.current?.getAll() || new Map()}
              liveColumns={liveColsRef.current}
              machines={liveMachineOverlays}
              entities={liveEntities}
              markers={markers}
              mobileAnchors={anchors}
              drones={drones}
              selectedDroneIds={selectedDroneIds}
              renderTick={minimapTick}
              onJumpToRelative={(rx, rz) => rendererRef.current?.panToRelative(rx, rz)}
            />
          )}

          {anchors.length === 0 && (
            <div class="rts-empty-overlay">
              <div style="font-size:1.14rem;font-weight:700;color:var(--cyan);margin-bottom:6px">尚未发现 RTS 指挥节点</div>
              <div class="muted">请在游戏内放置 <code>RTS 指挥节点（GridDeck）</code> 方块。</div>
            </div>
          )}
        </div>

        {/* Right Inspector, Machine List & Markers Drawer */}
        <RtsInspectDrawer
          block={inspectedBlock}
          inspectLoading={inspectLoading}
          inspectError={inspectError}
          machines={machines}
          machineTotal={machineTotal}
          faultCount={faultCount}
          machineFilter={machineFilter}
          markers={markers}
          hasMallet={hasMallet}
          hasTool={hasTool}
          hasAeLink={hasAeLink}
          aeAvailable={aeAvailable}
          allowRemoteFix={allowRemoteFix}
          controlBusy={controlBusy}
          onChangeFilter={(f) => {
            setMachineFilter(f);
            void refreshMachinesList(undefined, undefined, f);
          }}
          onFocusMachine={(m) => {
            rendererRef.current?.focusWorldBlock(m.x, m.y, m.z);
            applyMachineSelection([{ x: m.x, y: m.y, z: m.z }], false);
            void inspectCoordinates(m.x, m.y, m.z);
          }}
          onRefreshMachines={() => void refreshMachinesList()}
          onQuickMachineAction={(x, y, z, act) => void executeBatchAction(act, [{ x, y, z }])}
          onOpenAeRestockForBlock={(label) => setAeRestockTarget(label)}
          onFocusMarker={(mk) => rendererRef.current?.focusWorldBlock(mk.x, mk.y, mk.z)}
          onDeleteMarker={(id) => void deleteTacticalMarker(id)}
          onDispatchDronesToPos={vehicleEnabled ? (x, y, z, lbl) => void dispatchDronesTo(x, y, z, `标记「${lbl}」`) : undefined}
        />
      </div>

      {/* Bottom Classic RTS Command Bar */}
      <RtsCommandBar
        selectedCount={selectedMachines.length}
        controlGroups={controlGroups}
        hasMallet={hasMallet}
        hasTool={hasTool}
        hasAeLink={hasAeLink}
        aeAvailable={aeAvailable}
        allowRemoteFix={allowRemoteFix}
        busy={controlBusy}
        onAction={(act) => void executeBatchAction(act)}
        onOpenAeRestock={() => setAeRestockTarget(selectedMachines.length > 0 ? `批量选中 ${selectedMachines.length} 台机器` : (activeAnchor?.name || 'RTS 沙盘'))}
        onPlaceMarkerMode={(kind) => void createTacticalMarker(kind)}
        onClearSelection={() => applyMachineSelection([], false)}
        onRecallGroup={recallControlGroup}
        onBindGroup={bindControlGroup}
      />

      {/* Right-Click Tactical Context Menu */}
      {ctxMenu && (
        <div
          class="ae-ctx-menu"
          style={`left:${Math.min(window.innerWidth - 220, ctxMenu.clientX)}px;top:${Math.min(window.innerHeight - 280, ctxMenu.clientY)}px`}
          onClick={(e) => e.stopPropagation()}
        >
          <div class="muted" style="padding:3px 6px;font-size:0.85rem;border-bottom:1px solid var(--border);margin-bottom:3px">
            {selectedMachines.length > 0
              ? `战术指令 · 已选 ${selectedMachines.length} 台机器`
              : ctxMenu.worldPos ? `地图指令 @ (${ctxMenu.worldPos.x},${ctxMenu.worldPos.y},${ctxMenu.worldPos.z})` : '战术菜单'}
          </div>
          {selectedMachines.length > 0 && (
            <>
              <button class="btn" disabled={!hasMallet} onClick={() => void executeBatchAction('enable')}>▶ 批量软锤启动</button>
              <button class="btn danger" disabled={!hasMallet} onClick={() => void executeBatchAction('disable')}>⏸ 批量软锤暂停</button>
              <button class="btn" disabled={!hasTool} onClick={() => void executeBatchAction('muffle_on')}>🔇 批量开启消音</button>
              <button class="btn" disabled={!hasTool} onClick={() => void executeBatchAction('check_structure')}>🔍 批量复查多方块结构</button>
              {aeAvailable && (
                <button class="btn primary" disabled={!hasAeLink} onClick={() => { setCtxMenu(null); setAeRestockTarget(`批量选中 ${selectedMachines.length} 台机器`); }}>✦ 联动 AE 补货下单</button>
              )}
            </>
          )}
          {vehicleEnabled && ctxMenu.worldPos && (
            <button
              class="btn primary"
              onClick={() => void dispatchDronesTo(
                ctxMenu.worldPos!.x + 0.5,
                Math.min(252, ctxMenu.worldPos!.y + 3),
                ctxMenu.worldPos!.z + 0.5,
                `(${ctxMenu.worldPos!.x}, ${ctxMenu.worldPos!.y + 3}, ${ctxMenu.worldPos!.z})`
              )}
            >
              ✈ 派遣{selectedDroneIds.length > 0 ? ` ${selectedDroneIds.length} 架` : ''}无人机飞往此处
            </button>
          )}
          <button class="btn" onClick={() => void createTacticalMarker('rally', ctxMenu.worldPos)}>🚩 在此插集结点</button>
          <button class="btn" onClick={() => void createTacticalMarker('alert', ctxMenu.worldPos)}>⚠ 在此插警报标记</button>
          <button class="btn" onClick={() => void createTacticalMarker('zone', ctxMenu.worldPos)}>▢ 在此创建规划区</button>
          {ctxMenu.worldPos && (
            <button class="btn" onClick={() => { rendererRef.current?.focusWorldBlock(ctxMenu.worldPos!.x, ctxMenu.worldPos!.y, ctxMenu.worldPos!.z); setCtxMenu(null); }}>⌖ 居中镜头到此</button>
          )}
        </div>
      )}

      {/* Cross-Extension AE Restock Modal */}
      {aeRestockTarget !== null && activeAnchor && (
        <RtsAeRestockModal
          anchorId={activeAnchor.anchorId}
          sourceLabel={aeRestockTarget}
          onClose={() => setAeRestockTarget(null)}
          onOrderSuccess={(msg) => setBanner(msg)}
        />
      )}

      {/* OP Settings Modal */}
      {settingsOpen && settings && (
        <div class="ae-modal-backdrop" onClick={() => setSettingsOpen(false)}>
          <div class="ae-modal" style="max-width:480px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">RTS 沙盘全局配额与模块门禁配置（管理员）</h3>
            <div class="field">
              <label>最大水平圆柱半径 (8..64)</label>
              <input type="number" value={settings.maxRadius}
                onInput={(e) => setSettings({ ...settings, maxRadius: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>单节点最大强载区块数 (0..81)</label>
              <input type="number" value={settings.maxForcedChunksPerNode}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksPerNode: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>全局最大强载区块数 (0..256)</label>
              <input type="number" value={settings.maxForcedChunksGlobal}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksGlobal: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>单次批量控制机器上限 (1..128)</label>
              <input type="number" value={settings.maxBatchControlCount}
                onInput={(e) => setSettings({ ...settings, maxBatchControlCount: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>每会话二进制预算 (Bytes/s)</label>
              <input type="number" value={settings.sessionBinaryBudgetBytesPerSec}
                onInput={(e) => setSettings({ ...settings, sessionBinaryBudgetBytesPerSec: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <label class="rts-check" style="margin-bottom:8px">
              <input type="checkbox" checked={settings.allowPersistentChunkLoading}
                onChange={(e) => setSettings({ ...settings, allowPersistentChunkLoading: (e.target as HTMLInputElement).checked })} />
              <span>允许 RTS 区块常驻升级卡生效</span>
            </label>
            <label class="rts-check" style="margin-bottom:8px">
              <input type="checkbox" checked={settings.requireNodeToolModules}
                onChange={(e) => setSettings({ ...settings, requireNodeToolModules: (e.target as HTMLInputElement).checked })} />
              <span>强制校验节点已安装软锤/维护/AE联动模块卡（关闭则全局免卡解锁）</span>
            </label>
            <label class="rts-check" style="margin-bottom:14px">
              <input type="checkbox" checked={settings.allowRemoteMaintenanceFix}
                onChange={(e) => setSettings({ ...settings, allowRemoteMaintenanceFix: (e.target as HTMLInputElement).checked })} />
              <span>允许远程免耗维护修复 fixAllIssues（默认关闭，保护 GTNH 生存平衡）</span>
            </label>
            <div class="row" style="justify-content:flex-end">
              <button class="btn" onClick={() => setSettingsOpen(false)}>取消</button>
              <button class="btn primary" disabled={settingsSaving} onClick={saveOpSettings}>
                {settingsSaving ? '保存中…' : '保存生效'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
