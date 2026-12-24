import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { PanelProps, UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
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

export default function RtsSandboxPanel({ hello, tierPreset, effectiveParams, lang, rtsFocusTarget }: PanelProps) {
  const langRef = useRef<UiLang | undefined>(lang);
  langRef.current = lang;
  const mountedRef = useRef(true);
  const openSeqRef = useRef(0);

  const [anchors, setAnchors] = useState<RtsAnchorInfo[]>([]);
  const [selectedAnchorId, setSelectedAnchorId] = useState<string>('');
  const [activeAnchor, setActiveAnchor] = useState<RtsAnchorInfo | null>(null);
  const [effectiveRadius, setEffectiveRadius] = useState<number>(16);
  const [gtAvailable, setGtAvailable] = useState<boolean>(false);
  const [viewStatus, setViewStatus] = useState<string>(() => tr(lang, '待选择 RTS 节点', 'Select an RTS node'));
  const [contextLost, setContextLost] = useState<boolean>(false);
  const [stats, setStats] = useState<{ chunks: number; visibleVoxels: number; fps: number; loadedTextures: number }>({
    chunks: 0, visibleVoxels: 0, fps: 0, loadedTextures: 0
  });

  // RTS-2 Visual & Camera Dual Modes
  const rtsTierParams = asRec(effectiveParams?.rts);
  const renderQuality = typeof rtsTierParams.renderQuality === 'string' ? rtsTierParams.renderQuality : 'medium';
  const tierVisualMode: VisualMode = rtsTierParams.visualMode === 'tactical' || tierPreset === 'L1' ? 'tactical' : 'textures';
  const [visualMode, setVisualMode] = useState<VisualMode>(tierVisualMode);
  const [cameraMode, setCameraMode] = useState<CameraMode>('ortho');
  const [userVisualOverride, setUserVisualOverride] = useState<boolean>(false);

  const anchorsRef = useRef<RtsAnchorInfo[]>([]);
  anchorsRef.current = anchors;
  const selectedAnchorIdRef = useRef<string>('');
  selectedAnchorIdRef.current = selectedAnchorId;
  const effectiveRadiusRef = useRef<number>(16);
  effectiveRadiusRef.current = effectiveRadius;
  const rtsTierMaxRRef = useRef<number>(64);
  rtsTierMaxRRef.current = typeof rtsTierParams.maxVisibleRadius === 'number' ? rtsTierParams.maxVisibleRadius : 64;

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
      setBanner(
        tr(
          lang,
          `🎯 已定位至目标: ${rtsFocusTarget.label || '坐标点'} (维度 ${rtsFocusTarget.dim} · ${rtsFocusTarget.x}, ${rtsFocusTarget.y}, ${rtsFocusTarget.z})`,
          `🎯 Focused target: ${rtsFocusTarget.label || 'Point'} (Dim ${rtsFocusTarget.dim} · ${rtsFocusTarget.x}, ${rtsFocusTarget.y}, ${rtsFocusTarget.z})`
        )
      );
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
      mountedRef.current = false;
      openSeqRef.current += 1;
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
      effectiveRadiusRef.current = nextEff;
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
    void socket.request('ext.vehicle.fleet.list', { payload: {} }, 4000)
      .then((res) => {
        const p = asRec(res.payload ?? res);
        if (asBool(p.ok, true)) {
          const list = asArr(p.drones ?? p.vehicles) as RtsDroneOverlay[];
          setDrones(list);
        }
      })
      .catch(() => {});
    const offTopic = socket.subscribeTopic('ext.vehicle:fleet:live');

    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.vehicle.fleet.telemetry') {
        const p = asRec(msg.payload ?? msg);
        if (Array.isArray(p.drones) || Array.isArray(p.vehicles)) {
          const list = asArr(p.drones ?? p.vehicles) as RtsDroneOverlay[];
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
      offTopic();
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
    const onBlur = () => {
      rtsDriveKeysRef.current.clear();
      rtsDrivePadRef.current = null;
      if (directDriveIdRef.current) sendRtsDrivePulse(directDriveIdRef.current, 0, 0, true);
    };
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    window.addEventListener('blur', onBlur);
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
      window.removeEventListener('blur', onBlur);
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
        setBanner(tr(langRef.current, '当前维度暂无在线无人机可派遣', 'No online drones in this dimension'));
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
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setBanner(
          tr(
            langRef.current,
            `派遣无人机失败: ${asStr(p.message ?? p.code)}`,
            `Drone dispatch failed: ${asStr(p.message ?? p.code)}`
          )
        );
      } else {
        const n = asNum(p.succeeded, 0);
        setBanner(tr(langRef.current, `已派遣 ${n} 架无人机飞往 ${label}`, `Dispatched ${n} drone(s) to ${label}`));
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `派遣请求异常: ${e instanceof Error ? e.message : String(e)}`,
          `Dispatch error: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    }
  }

  async function quickDroneAction(droneId: string, action: 'hover' | 'rth') {
    if (!vehicleEnabled) return;
    try {
      const res = await socket.request('ext.vehicle.drone.command', {
        payload: { droneIds: [droneId], action }
      }, 4000);
      const p = asRec(res.payload ?? res);
      const actLbl = action === 'hover' ? tr(langRef.current, '悬停/驻车', 'Hover/Park') : tr(langRef.current, '返航', 'RTH');
      setBanner(
        asBool(p.ok)
          ? tr(langRef.current, `无人机指令「${actLbl}」已下发`, `Drone command "${actLbl}" dispatched`)
          : tr(langRef.current, `指令失败: ${asStr(p.message)}`, `Command failed: ${asStr(p.message)}`)
      );
    } catch { /* ignore */ }
  }

  // ---- 2. Poll Anchors, Settings & Markers ----
  async function fetchSettingsQuiet() {
    try {
      const res = await socket.request('ext.rts.settings.get', { payload: {} }, 3000);
      const p = asRec(res.payload ?? res);
      if (typeof p.maxRadius === 'number') setSettings(p as unknown as RtsSettings);
    } catch { /* ignore */ }
  }

  async function fetchAeStatus(anchorId?: string) {
    try {
      const res = await socket.request('ext.rts.ae.status', { payload: { anchorId: anchorId || '' } }, 3000);
      const p = asRec(res.payload ?? res);
      setAeAvailable(asBool(p.aeAvailable));
    } catch { /* ignore */ }
  }

  async function fetchMarkers(dim?: number) {
    try {
      const payload = dim !== undefined ? { dim } : {};
      const res = await socket.request('ext.rts.markers.list', { payload }, 3000);
      const p = asRec(res.payload ?? res);
      if (asBool(p.ok) && Array.isArray(p.markers)) {
        const list = p.markers as RtsMarkerInfo[];
        setMarkers(list);
        rendererRef.current?.setMarkers(list);
      }
    } catch { /* ignore */ }
  }

  async function fetchAnchors(autoSelect = false, forceSelectFirst = false) {
    try {
      const res = await socket.request('ext.rts.nodes.list', { payload: {} }, 4000);
      const p = asRec(res.payload ?? res);
      const list = asArr(p.anchors ?? p.nodes) as RtsAnchorInfo[];
      setGtAvailable(asBool(p.gtAvailable));
      setAnchors(list);
      rendererRef.current?.setOverlayAnchors(list);

      if ((forceSelectFirst || (autoSelect && !selectedAnchorIdRef.current)) && list.length > 0) {
        const preferred = list.find((a) => a.kind === 'fixed' && a.loaded) || list[0];
        setSelectedAnchorId(preferred.anchorId);
      }
      const cur = activeAnchorRef.current;
      if (cur) {
        const fresh = list.find((a) => a.anchorId === cur.anchorId);
        if (fresh) {
          activeAnchorRef.current = fresh;
          setActiveAnchor(fresh);
          const nextEff = Math.min(fresh.radius, rtsTierMaxRRef.current);
          if (nextEff !== effectiveRadiusRef.current || fresh.x !== cur.x || fresh.y !== cur.y || fresh.z !== cur.z) {
            effectiveRadiusRef.current = nextEff;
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
  }, []);

  usePolling(() => fetchAnchors(false), 3000, { socket, enabled: true, immediate: false });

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
    const mySeq = ++openSeqRef.current;
    await closeCurrentView();
    if (!mountedRef.current || mySeq !== openSeqRef.current) return;

    applyMachineSelection([], false);
    if (!anchorId) {
      setActiveAnchor(null);
      activeAnchorRef.current = null;
      setViewStatus(tr(langRef.current, '暂无活跃节点', 'No active node'));
      rendererRef.current?.clearAllWorldMeshes();
      return;
    }

    setViewStatus(tr(langRef.current, '正在建立隔离观看通道…', 'Opening isolated RTS stream…'));
    setInspectedBlock(null);
    setInspectError(null);
    setYMin(0);
    setYMax(255);
    rendererRef.current?.setYRange(0, 255);
    setControlGroups(loadGroups(anchorId));
    void fogMemoryRef.current?.loadForAnchor(anchorId).then(() => setMinimapTick((t) => t + 1));

    try {
      const openRes = await socket.request('ext.rts.view.open', { payload: { anchorId } }, 5000);
      const p = asRec(openRes.payload ?? openRes);
      if (!asBool(p.ok)) {
        if (mountedRef.current && mySeq === openSeqRef.current) {
          setViewStatus(
            tr(
              langRef.current,
              `打开失败: ${asStr(p.message ?? p.code, 'unknown')}`,
              `Open failed: ${asStr(p.message ?? p.code, 'unknown')}`
            )
          );
        }
        return;
      }

      const viewId = asStr(p.viewId);
      const epoch = asNum(p.epoch, 0);
      const topic = asStr(p.topic);
      if (!mountedRef.current || mySeq !== openSeqRef.current) {
        // Superseded while async open was in-flight: close leaked server view immediately
        if (viewId) {
          socket.request('ext.rts.view.close', { payload: { viewId } }, 2000).catch(() => {});
        }
        return;
      }

      const anchor = p.anchor as RtsAnchorInfo;
      const effR = asNum(p.effectiveRadius, anchor.radius || 16);

      activeAnchorRef.current = anchor;
      effectiveRadiusRef.current = effR;
      setActiveAnchor(anchor);
      setEffectiveRadius(effR);
      rendererRef.current?.setAnchorOrigin(anchor.dim, anchor.x, anchor.y, anchor.z, effR);
      rendererRef.current?.setOverlayAnchors(anchorsRef.current);

      const subRes = await socket.request('subscribe', { topic, wantBinary: true }, 4000);
      if (!mountedRef.current || mySeq !== openSeqRef.current) {
        socket.request('unsubscribe', { topic }, 2000).catch(() => {});
        socket.request('ext.rts.view.close', { payload: { viewId } }, 2000).catch(() => {});
        return;
      }

      const binaryChannel = asNum(subRes.binaryChannel, 0);
      if (!binaryChannel) {
        socket.request('unsubscribe', { topic }, 2000).catch(() => {});
        socket.request('ext.rts.view.close', { payload: { viewId } }, 2000).catch(() => {});
        setViewStatus(tr(langRef.current, '未能分配二进制通道', 'Failed to allocate binary channel'));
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

      setViewStatus(tr(langRef.current, `实时流已连接 · CH#${binaryChannel}`, `Live Stream · CH#${binaryChannel}`));
      await triggerSync(viewId, epoch, decoder);
      if (!mountedRef.current || mySeq !== openSeqRef.current) return;
      void refreshMachinesList(anchorId, viewId, machineFilter);
      void fetchAeStatus(anchorId);
      void fetchMarkers(anchor.dim);
    } catch (e: unknown) {
      if (mountedRef.current && mySeq === openSeqRef.current) {
        setViewStatus(
          tr(
            langRef.current,
            `连接异常: ${e instanceof Error ? e.message : String(e)}`,
            `Connection error: ${e instanceof Error ? e.message : String(e)}`
          )
        );
      }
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

  // Auto-reopen active RTS view when WebSocket reconnects
  useEffect(() => {
    let sawClosed = false;
    const offStatus = socket.onStatus((status) => {
      if (status === 'closed') {
        sawClosed = true;
        const prev = activeViewRef.current;
        if (prev) {
          activeViewRef.current = null;
          prev.offBinary();
          prev.decoder.dispose();
        }
        if (mountedRef.current) {
          setViewStatus(tr(langRef.current, '连接已断开，等待重连…', 'Disconnected, waiting to reconnect…'));
        }
      } else if (status === 'open') {
        if (sawClosed || (!activeViewRef.current && selectedAnchorIdRef.current)) {
          sawClosed = false;
          void fetchSettingsQuiet();
          void fetchAnchors(!selectedAnchorIdRef.current);
          if (selectedAnchorIdRef.current) {
            void openAnchorView(selectedAnchorIdRef.current);
          }
        }
      }
    });
    return () => offStatus();
  }, []);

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
        setBanner(tr(langRef.current, `双击选中同类机器 ${matched.length} 台`, `Double-click selected ${matched.length} matching unit(s)`));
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
    setBanner(
      sel.length > 0
        ? tr(langRef.current, `已将 ${sel.length} 台机器绑定到编队 [${slot}]`, `Bound ${sel.length} machine(s) to Group [${slot}]`)
        : tr(langRef.current, `已清空编队 [${slot}]`, `Cleared Group [${slot}]`)
    );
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
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setBanner(
          tr(
            langRef.current,
            `执行受阻 [${asStr(p.code, 'err')}]: ${asStr(p.message, '失败')}`,
            `Action blocked [${asStr(p.code, 'err')}]: ${asStr(p.message, 'failed')}`
          )
        );
      } else {
        const okCount = asNum(p.succeeded, 0);
        const failCount = asNum(p.failed, 0);
        const actionNames: Record<string, string> = {
          enable: tr(langRef.current, '软锤启动', 'Enable'),
          disable: tr(langRef.current, '软锤暂停', 'Pause'),
          muffle_on: tr(langRef.current, '开启消音', 'Muffle'),
          muffle_off: tr(langRef.current, '取消消音', 'Unmuffle'),
          next_mode: tr(langRef.current, '切换模式', 'Next Mode'),
          batch_on: tr(langRef.current, '开启批处理', 'Enable Batch'),
          batch_off: tr(langRef.current, '关闭批处理', 'Disable Batch'),
          check_structure: tr(langRef.current, '复查结构', 'Check Structure'),
          fix_maintenance: tr(langRef.current, '远程修机', 'Remote Fix')
        };
        const lbl = actionNames[action] || action;
        setBanner(
          tr(
            langRef.current,
            `指令「${lbl}」完成：成功 ${okCount} 台` + (failCount > 0 ? `，失败/跳过 ${failCount} 台` : ''),
            `Command "${lbl}" done: ${okCount} succeeded` + (failCount > 0 ? `, ${failCount} failed/skipped` : '')
          )
        );
        void refreshMachinesList();
        if (targets.length === 1) {
          void inspectCoordinates(targets[0].x, targets[0].y, targets[0].z);
        }
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `控制请求失败: ${e instanceof Error ? e.message : String(e)}`,
          `Control request failed: ${e instanceof Error ? e.message : String(e)}`
        )
      );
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
    const defaultLabel =
      kind === 'rally'
        ? tr(langRef.current, '集结点', 'Rally')
        : kind === 'alert'
          ? tr(langRef.current, '警报/待修', 'Alert')
          : tr(langRef.current, '规划区', 'Zone');
    const name = window.prompt(
      tr(langRef.current, `输入${defaultLabel}名称：`, `Enter ${defaultLabel} name:`),
      `${defaultLabel} (${p.x},${p.z})`
    );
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
      const out = asRec(res.payload ?? res);
      if (asBool(out.ok)) {
        setBanner(tr(langRef.current, `已保存战术标记「${name.trim()}」`, `Saved marker "${name.trim()}"`));
        void fetchMarkers(anchor.dim);
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `保存标记失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to save marker: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    }
  }

  async function deleteTacticalMarker(id: string) {
    try {
      await socket.request('ext.rts.markers.delete', { payload: { id } }, 4000);
      void fetchMarkers(activeAnchorRef.current?.dim);
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `删除标记失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to delete marker: ${e instanceof Error ? e.message : String(e)}`
        )
      );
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
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setInspectedBlock(null);
        setInspectError(`[${asStr(p.code, 'error')}] ${asStr(p.message, tr(langRef.current, '检视失败', 'Inspect failed'))}`);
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
      const p = asRec(res.payload ?? res);
      if (asBool(p.ok)) {
        setMachines(asArr(p.machines) as RtsMachineInfo[]);
        setMachineTotal(asNum(p.total, 0));
        setFaultCount(asNum(p.faultCount, 0));
      }
    } catch { /* ignore */ }
  }

  async function handleRenameNode() {
    const anchor = activeAnchorRef.current;
    if (!anchor || anchor.kind !== 'fixed') return;
    const nextName = window.prompt(tr(langRef.current, '输入新的 RTS 指挥节点名称：', 'Enter new RTS Node name:'), anchor.name);
    if (!nextName || !nextName.trim()) return;
    try {
      await socket.request('ext.rts.nodes.rename', { payload: { anchorId: anchor.anchorId, name: nextName.trim() } }, 4000);
      setBanner(tr(langRef.current, `已重命名为 ${nextName.trim()}`, `Renamed to ${nextName.trim()}`));
      void fetchAnchors(false);
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `重命名失败: ${e instanceof Error ? e.message : String(e)}`,
          `Rename failed: ${e instanceof Error ? e.message : String(e)}`
        )
      );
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
      const p = asRec(res.payload ?? res);
      const created = p.anchor as RtsAnchorInfo | undefined;
      setCreateOpen(false);
      setNewNodeName('');
      await fetchAnchors(false);
      if (created?.anchorId) {
        setSelectedAnchorId(created.anchorId);
        setBanner(tr(langRef.current, `已创建虚拟坐标节点「${created.name}」`, `Created virtual node "${created.name}"`));
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `创建虚拟节点失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to create virtual node: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    } finally {
      setCreatingNode(false);
    }
  }

  async function handleDeleteVirtualNode() {
    const anchor = activeAnchorRef.current;
    if (!anchor || !anchor.virtual) return;
    if (!window.confirm(tr(langRef.current, `确认删除虚拟坐标节点「${anchor.name}」？`, `Delete virtual node "${anchor.name}"?`))) return;
    try {
      await socket.request('ext.rts.nodes.delete', { payload: { anchorId: anchor.anchorId } }, 4000);
      setBanner(tr(langRef.current, `已删除虚拟坐标节点「${anchor.name}」`, `Deleted virtual node "${anchor.name}"`));
      setSelectedAnchorId('');
      await fetchAnchors(true, true);
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `删除虚拟节点失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to delete virtual node: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    }
  }

  async function openOpSettings() {
    try {
      const res = await socket.request('ext.rts.settings.get', { payload: {} }, 4000);
      setSettings(asRec(res.payload ?? res) as unknown as RtsSettings);
      setSettingsOpen(true);
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `读取配置失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to load settings: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    }
  }

  async function saveOpSettings() {
    if (!settings) return;
    setSettingsSaving(true);
    try {
      const res = await socket.request('ext.rts.settings.set', { payload: settings }, 4000);
      setSettings(asRec(res.payload ?? res) as unknown as RtsSettings);
      setSettingsOpen(false);
      setBanner(tr(langRef.current, '已保存 RTS 全局配额与模块门禁配置', 'Saved RTS global quotas and module policy'));
      void fetchAnchors(false);
      void fetchAeStatus(activeAnchorRef.current?.anchorId);
    } catch (e: unknown) {
      setBanner(
        tr(
          langRef.current,
          `保存失败: ${e instanceof Error ? e.message : String(e)}`,
          `Save failed: ${e instanceof Error ? e.message : String(e)}`
        )
      );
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
                {canCreateVirtualNode
                  ? tr(lang, '暂无节点（可点击右侧「+ 坐标节点」创建）', 'No nodes (click "+ Coord Node" to create)')
                  : tr(lang, '暂无 RTS 节点（请在游戏内放置 RTS 指挥节点）', 'No RTS nodes (place an RTS Command Node in-game)')}
              </option>
            )}
            {anchors.map((a) => (
              <option key={a.anchorId} value={a.anchorId}>
                {a.kind === 'mobile'
                  ? tr(lang, `[移动 · ${a.ownerExt}] `, `[Mobile · ${a.ownerExt}] `)
                  : a.virtual
                    ? tr(lang, `[虚拟 · T${a.tier}] `, `[Virtual · T${a.tier}] `)
                    : `[T${a.tier}] `}
                {a.name} · {tr(lang, '维度', 'Dim')} {a.dim} ({a.x},{a.y},{a.z}) · r={a.radius}
                {a.kind === 'fixed' && !a.loaded && !a.virtual ? tr(lang, ' [离线索引]', ' [Offline]') : ''}
                {a.hasChunkLoader ? tr(lang, ' ★常驻', ' ★Loaded') : ''}
              </option>
            ))}
          </select>

          <button type="button" class="btn" onClick={() => void fetchAnchors(false)}>{tr(lang, '刷新', 'Refresh')}</button>
          {canCreateVirtualNode && (
            <button
              type="button"
              class={`btn ${createOpen ? 'active' : 'primary'}`}
              title={tr(lang, '无方块创建持久化虚拟坐标观测节点（纯服务端模式可用）', 'Create a persistent virtual coordinate anchor (server-only compatible)')}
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
              + {tr(lang, '坐标节点', 'Coord Node')}
            </button>
          )}
          {activeAnchor && activeAnchor.kind === 'fixed' && (
            <button type="button" class="btn" onClick={handleRenameNode}>{tr(lang, '改名', 'Rename')}</button>
          )}
          {activeAnchor && activeAnchor.virtual && hello.user.role !== 'GUEST' && (
            <button type="button" class="btn danger" onClick={handleDeleteVirtualNode}>{tr(lang, '删除', 'Delete')}</button>
          )}
          <button
            type="button"
            class={`btn ${cameraMode === 'ortho' ? 'active' : ''}`}
            title={tr(lang, '快捷键 O 切换 45° 正交 RTS 视角 / 自由透视', 'Hotkey O: toggle 45° Orthographic RTS / Perspective camera')}
            onClick={() => {
              const next: CameraMode = cameraMode === 'ortho' ? 'perspective' : 'ortho';
              setCameraMode(next);
              rendererRef.current?.setCameraMode(next);
            }}
          >
            {cameraMode === 'ortho' ? tr(lang, '正交 45° (O)', 'Ortho 45° (O)') : tr(lang, '自由透视 (O)', 'Perspective (O)')}
          </button>
          <button
            type="button"
            class={`btn ${visualMode === 'textures' ? 'active' : ''}`}
            title={tr(
              lang,
              `快捷键 V 切换客户端真实方块贴图 / 工业战术简模（已同步 ${stats.loadedTextures} 种贴图）`,
              `Hotkey V: toggle real block textures / tactical schematic (${stats.loadedTextures} textures loaded)`
            )}
            onClick={() => {
              setUserVisualOverride(true);
              const next: VisualMode = visualMode === 'textures' ? 'tactical' : 'textures';
              setVisualMode(next);
              rendererRef.current?.setVisualMode(next);
            }}
          >
            {visualMode === 'textures' ? tr(lang, '真实贴图 (V)', 'Textures (V)') : tr(lang, '战术简模 (V)', 'Tactical (V)')}
          </button>
          <button type="button" class="btn" onClick={() => rendererRef.current?.resetCamera()}>{tr(lang, '重置 (R)', 'Reset (R)')}</button>
          {hello.user.op && (
            <button type="button" class="btn" onClick={openOpSettings}>{tr(lang, '沙盘配置', 'RTS Settings')}</button>
          )}
        </div>

        <div class="row" style="gap:7px;font-size:0.88rem">
          <span class={`badge ${gtAvailable ? 'b-ok' : 'b-warn'}`}>
            GT5U {gtAvailable ? tr(lang, '已桥接', 'Linked') : tr(lang, '未检测', 'N/A')}
          </span>
          <span class="badge b-info">{tr(lang, `圆柱 r=${effectiveRadius}`, `Radius r=${effectiveRadius}`)}</span>
          <span class="muted">
            {tr(lang, `区块 ${stats.chunks} · 体素 ${stats.visibleVoxels.toLocaleString()} · ${stats.fps} FPS`, `Chunks ${stats.chunks} · Voxels ${stats.visibleVoxels.toLocaleString()} · ${stats.fps} FPS`)}
          </span>
          <span class="muted">{viewStatus}</span>
        </div>
      </div>

      {createOpen && canCreateVirtualNode && (
        <div class="card" style="padding:10px 14px;margin-bottom:8px;border-color:var(--cyan)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong>{tr(lang, '新建虚拟坐标节点（无需游戏内方块 · 按需加载区块）', 'New Virtual Coordinate Node (No In-Game Block Required)')}</strong>
            <button type="button" class="btn btn-xs" onClick={() => setCreateOpen(false)}>✕</button>
          </div>
          <div class="row" style="gap:8px;flex-wrap:wrap">
            <input
              type="text"
              placeholder={tr(lang, '节点名称（如 主基地）', 'Node name (e.g. Main Base)')}
              value={newNodeName}
              onInput={(e) => setNewNodeName((e.target as HTMLInputElement).value)}
              style="width:165px"
            />
            <label class="row" style="gap:4px">
              <span class="muted">{tr(lang, '维度', 'Dim')}</span>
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
              <option value={1}>{tr(lang, 'T1 (半径 16)', 'T1 (Radius 16)')}</option>
              <option value={2}>{tr(lang, 'T2 (半径 32)', 'T2 (Radius 32)')}</option>
              <option value={3}>{tr(lang, 'T3 (半径 64)', 'T3 (Radius 64)')}</option>
            </select>
            <button type="button" class="btn primary" disabled={creatingNode} onClick={handleCreateVirtualNode}>
              {creatingNode ? tr(lang, '创建中…', 'Creating…') : tr(lang, '确认创建', 'Create')}
            </button>
          </div>
        </div>
      )}

      {contextLost && (
        <div class="card error-boundary" style="padding:9px 14px;margin-bottom:8px">
          {tr(lang, 'WebGL 上下文已丢失，正在等待浏览器恢复渲染…', 'WebGL context lost — waiting for browser to restore rendering…')}
        </div>
      )}

      {/* Main 3-Column Tactical Layout */}
      <div class="rts-workspace">
        {/* Left Control Rail */}
        <aside class="rts-left-rail">
          <div class="rts-section-title">{tr(lang, '节点插件模块', 'Node Modules')}</div>
          <div class="row" style="gap:4px;margin-bottom:12px">
            <span class={`badge ${hasMallet ? 'b-ok' : ''}`} title={tr(lang, 'RTS 软锤控制模块卡 (meta 3)', 'RTS Soft Mallet Module Card (meta 3)')}>
              {hasMallet ? tr(lang, '✓ 软锤', '✓ Mallet') : tr(lang, '✕ 软锤', '✕ Mallet')}
            </span>
            <span class={`badge ${hasTool ? 'b-ok' : ''}`} title={tr(lang, 'RTS 维护与调校模块卡 (meta 4)', 'RTS Maintenance & Tool Module Card (meta 4)')}>
              {hasTool ? tr(lang, '✓ 维护', '✓ Tool') : tr(lang, '✕ 维护', '✕ Tool')}
            </span>
            <span class={`badge ${hasAeLink && aeAvailable ? 'b-ok' : ''}`} title={tr(lang, 'RTS 物流联动模块卡 (meta 5)', 'RTS AE Logistics Module Card (meta 5)')}>
              {hasAeLink && aeAvailable ? tr(lang, '✓ AE联动', '✓ AE Link') : tr(lang, '✕ AE联动', '✕ AE Link')}
            </span>
            {!requireModules && <span class="badge b-warn">{tr(lang, '免卡解锁模式', 'No-Card Mode')}</span>}
          </div>

          <div class="rts-section-title">{tr(lang, 'Y 轴剖面切层', 'Y-Axis Slice')}</div>
          <div class="muted" style="font-family:var(--mono);font-size:0.88rem;margin-bottom:5px">
            Y: {yMin} .. {yMax} {sliceBusy ? tr(lang, '· 扫描中…', '· Scanning…') : ''}
          </div>
          <div class="field" style="margin-bottom:6px">
            <label class="muted" style="font-size:0.85rem">{tr(lang, `上限 yMax (${yMax})`, `Max Y (${yMax})`)}</label>
            <input type="range" min={0} max={255} value={yMax}
              onInput={(e) => handleYChange(yMin, Number((e.target as HTMLInputElement).value))}
              onChange={(e) => void commitYSlice(yMin, Number((e.target as HTMLInputElement).value))} />
          </div>
          <div class="field" style="margin-bottom:6px">
            <label class="muted" style="font-size:0.85rem">{tr(lang, `下限 yMin (${yMin})`, `Min Y (${yMin})`)}</label>
            <input type="range" min={0} max={255} value={yMin}
              onInput={(e) => handleYChange(Number((e.target as HTMLInputElement).value), yMax)}
              onChange={(e) => void commitYSlice(Number((e.target as HTMLInputElement).value), yMax)} />
          </div>
          <div class="row" style="gap:4px;margin-bottom:12px">
            <button type="button" class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => { handleYChange(0, 255); void commitYSlice(0, 255); }}>
              {tr(lang, '全高', 'Full')}
            </button>
            <button type="button" class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              handleYChange(Math.max(0, ay - 24), Math.min(255, ay + 4));
              void commitYSlice(Math.max(0, ay - 24), Math.min(255, ay + 4));
            }}>{tr(lang, '地下', 'Sub')}</button>
            <button type="button" class="btn" style="padding:3px 6px;font-size:0.85rem" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              handleYChange(Math.max(0, ay - 4), Math.min(255, ay + 40));
              void commitYSlice(Math.max(0, ay - 4), Math.min(255, ay + 40));
            }}>{tr(lang, '地表', 'Surface')}</button>
          </div>

          <div class="rts-section-title">{tr(lang, '沙盘图层', 'Layers')}</div>
          <div class="rts-layer-list">
            {([
              ['terrain', tr(lang, '地形方块', 'Terrain')],
              ['building', tr(lang, '建筑与结构', 'Structures')],
              ['machine', tr(lang, 'GT 机器与多方块', 'GT Machines')],
              ['pipe', tr(lang, 'GT 管道与线缆', 'GT Pipes & Cables')],
              ['ae', tr(lang, 'AE2 设备', 'AE2 Devices')],
              ['fluid', tr(lang, '流体', 'Fluids')],
              ['entities', tr(lang, '实时实体标记', 'Live Entities')],
              ['unloaded', tr(lang, '未加载区块框', 'Unloaded Chunks')],
              ['mobileRings', tr(lang, '移动锚点范围圈', 'Mobile Anchor Rings')],
              ['markers', tr(lang, '战术标记与规划区', 'Markers & Zones')]
            ] as Array<[keyof LayerFilter, string]>).map(([k, label]) => (
              <label key={k} class="rts-check">
                <input type="checkbox" checked={layers[k]} onChange={() => toggleLayer(k)} />
                <span>{label}</span>
              </label>
            ))}
          </div>

          {vehicleEnabled && (
            <div style="margin-top:12px;padding-top:10px;border-top:1px solid var(--border)">
              <div class="rts-section-title">
                ✈/🚜 {tr(lang, '载具编队', 'Vehicle Fleet')} ({drones.filter((d) => d.loaded).length})
              </div>
              {drones.length === 0 ? (
                <div class="muted" style="font-size:0.85rem">
                  {tr(lang, '暂无已部署载具（在“载具与无人机机库”或游戏内投放）', 'No deployed vehicles (deploy in-game or via Vehicle Hangar)')}
                </div>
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
                            type="button"
                            class="btn"
                            style="flex:1;padding:2px 5px;font-size:0.85rem;text-align:left;border:none;background:transparent"
                            onClick={() => setSelectedDroneIds((prev) => prev.includes(d.droneId) ? prev.filter((x) => x !== d.droneId) : [...prev, d.droneId])}
                          >
                            <span style={`color:${sel ? '#34d399' : (isGround ? '#f59e0b' : '#e879f9')};margin-right:4px`}>{isGround ? '■' : '◆'}</span>
                            <strong>{d.name}</strong>
                          </button>
                          <span class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                            {isGround ? tr(lang, '陆', 'G') : tr(lang, '空', 'A')}{d.tier}
                          </span>
                        </div>
                        <div class="row" style="gap:3px;margin-top:3px;flex-wrap:wrap">
                          {isGround && (
                            <button
                              type="button"
                              class={`btn ${driving ? 'primary' : ''}`}
                              style="padding:2px 5px;font-size:0.85rem"
                              disabled={!d.loaded}
                              title={tr(lang, '开启网页 WASD / 方向盘直控驾驶此陆地履带车并自动跟随视角', 'Enable WASD / D-Pad direct drive with auto-follow camera')}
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
                              {driving ? tr(lang, '🎮驾驶中', '🎮Driving') : tr(lang, '🎮直控', '🎮Drive')}
                            </button>
                          )}
                          <button
                            type="button"
                            class={`btn ${following ? 'active' : ''}`}
                            style="padding:2px 5px;font-size:0.85rem"
                            disabled={!d.loaded}
                            title={tr(lang, '锁定镜头实时跟随此载具移动', 'Lock camera to follow this vehicle')}
                            onClick={() => {
                              const next = following ? null : d.droneId;
                              setFollowDroneId(next);
                              if (next && activeAnchor) {
                                rendererRef.current?.panToRelative(d.x - activeAnchor.x, d.z - activeAnchor.z);
                              }
                            }}
                          >
                            {following ? tr(lang, '🎥跟随中', '🎥Following') : tr(lang, '🎥跟随', '🎥Follow')}
                          </button>
                          {hasMobileAnchor && (
                            <button
                              type="button"
                              class={`btn ${selectedAnchorId === mobileAid ? 'active' : ''}`}
                              style="padding:2px 5px;font-size:0.85rem"
                              title={tr(lang, '切换沙盘中心为此载具的移动视野锚点', 'Center sandbox on this vehicle mobile anchor')}
                              onClick={() => setSelectedAnchorId(mobileAid)}
                            >
                              📡{tr(lang, '视野', 'View')}
                            </button>
                          )}
                          <button type="button" class="btn" style="padding:2px 5px;font-size:0.85rem" disabled={!d.loaded} onClick={() => void quickDroneAction(d.droneId, 'hover')}>
                            {tr(lang, '停', 'Hold')}
                          </button>
                          <button type="button" class="btn" style="padding:2px 5px;font-size:0.85rem" disabled={!d.loaded} onClick={() => void quickDroneAction(d.droneId, 'rth')}>
                            {tr(lang, '返', 'RTH')}
                          </button>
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
              <button type="button" class="btn" style="padding:2px 7px;font-size:0.85rem" onClick={() => setBanner('')}>
                {tr(lang, '关闭', 'Close')}
              </button>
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
                  <button
                    type="button"
                    class="btn"
                    style="padding:1px 6px;font-size:0.85rem"
                    onClick={() => { setDirectDriveId(null); sendRtsDrivePulse(drv.droneId, 0, 0, true); }}
                  >
                    {tr(lang, '退出(Esc)', 'Exit (Esc)')}
                  </button>
                </div>
                <div class="muted" style="font-size:0.85rem;font-family:var(--mono);margin-top:2px">
                  ({drv.x.toFixed(1)}, {drv.y.toFixed(0)}, {drv.z.toFixed(1)}) · {Math.round(drv.yaw || 0)}°
                </div>
                <div class="veh-dpad">
                  <div />
                  <button type="button" class="btn" onPointerDown={() => hold(1, 0)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 1, 0, false)}>▲ W</button>
                  <div />
                  <button type="button" class="btn" onPointerDown={() => hold(0, -1)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 0, -1, false)}>◀ A</button>
                  <button type="button" class="btn danger" onClick={() => sendRtsDrivePulse(drv.droneId, 0, 0, true)}>■</button>
                  <button type="button" class="btn" onPointerDown={() => hold(0, 1)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, 0, 1, false)}>▶ D</button>
                  <div />
                  <button type="button" class="btn" onPointerDown={() => hold(-1, 0)} onPointerUp={rel} onPointerLeave={rel} onClick={() => sendRtsDrivePulse(drv.droneId, -1, 0, false)}>▼ S</button>
                  <div />
                </div>
              </div>
            );
          })()}

          <div class="rts-controls-hint">
            {tr(
              lang,
              '左键点选/拖框多选 · 双击选同类 · 右键指令菜单/拖拽旋转 · 中键或WASD平移 · O正交 · V贴图',
              'L-Click select / Drag box · Dbl-Click same type · R-Click menu / Drag orbit · Mid/WASD pan · O Ortho · V Textures'
            )}
          </div>

          {activeAnchor && (
            <RtsMinimap
              lang={lang}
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
              <div style="font-size:1.14rem;font-weight:700;color:var(--cyan);margin-bottom:6px">
                {tr(lang, '尚未发现 RTS 指挥节点', 'No RTS Command Nodes Found')}
              </div>
              <div class="muted">
                {tr(
                  lang,
                  '请在游戏内放置 RTS 指挥节点（GridDeck）方块，或点击上方「+ 坐标节点」。',
                  'Place a GridDeck RTS Command Node block in-game, or click "+ Coord Node" above.'
                )}
              </div>
            </div>
          )}
        </div>

        {/* Right Inspector, Machine List & Markers Drawer */}
        <RtsInspectDrawer
          lang={lang}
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
          onDispatchDronesToPos={
            vehicleEnabled
              ? (x, y, z, lbl) => void dispatchDronesTo(x, y, z, tr(lang, `标记「${lbl}」`, `Marker "${lbl}"`))
              : undefined
          }
        />
      </div>

      {/* Bottom Classic RTS Command Bar */}
      <RtsCommandBar
        lang={lang}
        selectedCount={selectedMachines.length}
        controlGroups={controlGroups}
        hasMallet={hasMallet}
        hasTool={hasTool}
        hasAeLink={hasAeLink}
        aeAvailable={aeAvailable}
        allowRemoteFix={allowRemoteFix}
        busy={controlBusy}
        onAction={(act) => void executeBatchAction(act)}
        onOpenAeRestock={() =>
          setAeRestockTarget(
            selectedMachines.length > 0
              ? tr(lang, `批量选中 ${selectedMachines.length} 台机器`, `${selectedMachines.length} selected machines`)
              : activeAnchor?.name || tr(lang, 'RTS 沙盘', 'RTS Sandbox')
          )
        }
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
              ? tr(lang, `战术指令 · 已选 ${selectedMachines.length} 台机器`, `Tactical · ${selectedMachines.length} Selected`)
              : ctxMenu.worldPos
                ? `${tr(lang, '地图指令', 'Map')} @ (${ctxMenu.worldPos.x},${ctxMenu.worldPos.y},${ctxMenu.worldPos.z})`
                : tr(lang, '战术菜单', 'Tactical Menu')}
          </div>
          {selectedMachines.length > 0 && (
            <>
              <button type="button" class="btn" disabled={!hasMallet} onClick={() => void executeBatchAction('enable')}>
                ▶ {tr(lang, '批量软锤启动', 'Batch Enable')}
              </button>
              <button type="button" class="btn danger" disabled={!hasMallet} onClick={() => void executeBatchAction('disable')}>
                ⏸ {tr(lang, '批量软锤暂停', 'Batch Pause')}
              </button>
              <button type="button" class="btn" disabled={!hasTool} onClick={() => void executeBatchAction('muffle_on')}>
                🔇 {tr(lang, '批量开启消音', 'Batch Muffle')}
              </button>
              <button type="button" class="btn" disabled={!hasTool} onClick={() => void executeBatchAction('check_structure')}>
                🔍 {tr(lang, '批量复查多方块结构', 'Batch Check Structure')}
              </button>
              {aeAvailable && (
                <button
                  type="button"
                  class="btn primary"
                  disabled={!hasAeLink}
                  onClick={() => {
                    setCtxMenu(null);
                    setAeRestockTarget(
                      tr(lang, `批量选中 ${selectedMachines.length} 台机器`, `${selectedMachines.length} selected machines`)
                    );
                  }}
                >
                  ✦ {tr(lang, '联动 AE 补货下单', 'AE Restock Order')}
                </button>
              )}
            </>
          )}
          {vehicleEnabled && ctxMenu.worldPos && (
            <button
              type="button"
              class="btn primary"
              onClick={() => void dispatchDronesTo(
                ctxMenu.worldPos!.x + 0.5,
                Math.min(252, ctxMenu.worldPos!.y + 3),
                ctxMenu.worldPos!.z + 0.5,
                `(${ctxMenu.worldPos!.x}, ${ctxMenu.worldPos!.y + 3}, ${ctxMenu.worldPos!.z})`
              )}
            >
              ✈ {selectedDroneIds.length > 0
                ? tr(lang, `派遣 ${selectedDroneIds.length} 架无人机飞往此处`, `Dispatch ${selectedDroneIds.length} Drone(s) Here`)
                : tr(lang, '派遣无人机飞往此处', 'Dispatch Drone Here')}
            </button>
          )}
          <button type="button" class="btn" onClick={() => void createTacticalMarker('rally', ctxMenu.worldPos)}>
            🚩 {tr(lang, '在此插集结点', 'Place Rally Marker')}
          </button>
          <button type="button" class="btn" onClick={() => void createTacticalMarker('alert', ctxMenu.worldPos)}>
            ⚠ {tr(lang, '在此插警报标记', 'Place Alert Marker')}
          </button>
          <button type="button" class="btn" onClick={() => void createTacticalMarker('zone', ctxMenu.worldPos)}>
            ▢ {tr(lang, '在此创建规划区', 'Create Planning Zone')}
          </button>
          {ctxMenu.worldPos && (
            <button
              type="button"
              class="btn"
              onClick={() => { rendererRef.current?.focusWorldBlock(ctxMenu.worldPos!.x, ctxMenu.worldPos!.y, ctxMenu.worldPos!.z); setCtxMenu(null); }}
            >
              ⌖ {tr(lang, '居中镜头到此', 'Center Camera Here')}
            </button>
          )}
        </div>
      )}

      {/* Cross-Extension AE Restock Modal */}
      {aeRestockTarget !== null && activeAnchor && (
        <RtsAeRestockModal
          lang={lang}
          anchorId={activeAnchor.anchorId}
          sourceLabel={aeRestockTarget}
          onClose={() => setAeRestockTarget(null)}
          onOrderSuccess={(msg) => setBanner(msg)}
        />
      )}

      {/* OP Settings Modal */}
      {settingsOpen && settings && (
        <div
          class="ae-modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label={tr(lang, 'RTS 沙盘全局配额与模块门禁配置', 'RTS Global Quotas & Module Policy')}
          onClick={() => setSettingsOpen(false)}
        >
          <div class="ae-modal" style="max-width:480px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">
              {tr(lang, 'RTS 沙盘全局配额与模块门禁配置（管理员）', 'RTS Global Quotas & Module Policy (OP)')}
            </h3>
            <div class="field">
              <label>{tr(lang, '最大水平圆柱半径 (8..64)', 'Max Horizontal Cylinder Radius (8..64)')}</label>
              <input type="number" value={settings.maxRadius}
                onInput={(e) => setSettings({ ...settings, maxRadius: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '单节点最大强载区块数 (0..81)', 'Max Forced Chunks per Node (0..81)')}</label>
              <input type="number" value={settings.maxForcedChunksPerNode}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksPerNode: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '全局最大强载区块数 (0..256)', 'Max Global Forced Chunks (0..256)')}</label>
              <input type="number" value={settings.maxForcedChunksGlobal}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksGlobal: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '单次批量控制机器上限 (1..128)', 'Max Batch Control Units (1..128)')}</label>
              <input type="number" value={settings.maxBatchControlCount}
                onInput={(e) => setSettings({ ...settings, maxBatchControlCount: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '每会话二进制预算 (Bytes/s)', 'Per-Session Binary Budget (Bytes/s)')}</label>
              <input type="number" value={settings.sessionBinaryBudgetBytesPerSec}
                onInput={(e) => setSettings({ ...settings, sessionBinaryBudgetBytesPerSec: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <label class="rts-check" style="margin-bottom:8px">
              <input type="checkbox" checked={settings.allowPersistentChunkLoading}
                onChange={(e) => setSettings({ ...settings, allowPersistentChunkLoading: (e.target as HTMLInputElement).checked })} />
              <span>{tr(lang, '允许 RTS 区块常驻升级卡生效', 'Allow RTS persistent chunk-loading upgrade card')}</span>
            </label>
            <label class="rts-check" style="margin-bottom:8px">
              <input type="checkbox" checked={settings.requireNodeToolModules}
                onChange={(e) => setSettings({ ...settings, requireNodeToolModules: (e.target as HTMLInputElement).checked })} />
              <span>{tr(lang, '强制校验节点已安装软锤/维护/AE联动模块卡（关闭则全局免卡解锁）', 'Require installed Mallet/Tool/AE Link module cards (uncheck to unlock globally)')}</span>
            </label>
            <label class="rts-check" style="margin-bottom:14px">
              <input type="checkbox" checked={settings.allowRemoteMaintenanceFix}
                onChange={(e) => setSettings({ ...settings, allowRemoteMaintenanceFix: (e.target as HTMLInputElement).checked })} />
              <span>{tr(lang, '允许远程免耗维护修复 fixAllIssues（默认关闭，保护 GTNH 生存平衡）', 'Allow remote free maintenance fix (off by default to preserve GTNH survival balance)')}</span>
            </label>
            <div class="row" style="justify-content:flex-end">
              <button type="button" class="btn" onClick={() => setSettingsOpen(false)}>{tr(lang, '取消', 'Cancel')}</button>
              <button type="button" class="btn primary" disabled={settingsSaving} onClick={saveOpSettings}>
                {settingsSaving ? tr(lang, '保存中…', 'Saving…') : tr(lang, '保存生效', 'Save & Apply')}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
