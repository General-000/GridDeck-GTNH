import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import type * as ThreeNS from 'three';
import { GameIcon } from '../../components/GameIcon';
import { formatBytes, formatDateTime } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from '../ae/format';
import { matchesSearch } from '../ae/pinyin';

type MainTab = 'library' | 'jobs' | 'config';
type PreviewMode = '3d' | '2d';
type SortMode = 'name' | 'cells' | 'bytes';

interface BlueprintCard {
  id: string;
  name: string;
  author: string;
  uploadedBy: string;
  version: string;
  gtnhVersion: string;
  cells: number;
  structures: number;
  elementCount: number;
  sizeX: number;
  sizeY: number;
  sizeZ: number;
  layerCount: number;
  bytes: number;
  revision: string;
  hash: string;
  source: string;
  thumbnailDataUrl: string;
}

interface LibraryStats {
  totalBlueprints: number;
  matchedBlueprints: number;
  totalBytes: number;
  totalCells: number;
  liveBackend: boolean;
  libraryReady: boolean;
  activeUploads: number;
  activeDownloads: number;
  catalogRevision: number;
  storedBytes: number;
}

interface LibraryConfig {
  uploadKiBPerSecond: number;
  downloadKiBPerSecond: number;
  maxUploadsPerPlayer: number;
  privateNativeCacheSlots: number;
  revision: number;
  source: string;
  dedicatedEnabled: boolean;
}

interface BlueprintFrame {
  minX: number;
  minY: number;
  minZ: number;
  anchorX: number;
  anchorY: number;
  anchorZ: number;
  sizeX: number;
  sizeY: number;
  sizeZ: number;
}

interface BomRow {
  name: string;
  itemKey: string;
  iconKey: string;
  blockId: string;
  meta: number;
  role: string;
  colorHex: string;
  required: number;
  stock: number;
  shortage: number;
  craftable: boolean;
}

interface VoxelPoint {
  x: number;
  y: number;
  z: number;
  colorHex: string;
  label: string;
}

interface BlueprintDetail {
  id: string;
  found: boolean;
  nativeParsed: boolean;
  revision: string;
  elementCount: number;
  cells: number;
  metadata: Record<string, unknown>;
  frame: BlueprintFrame;
  layerYs: number[];
  selectedLayerY: number | null;
  thumbnailDataUrl: string;
  bom: BomRow[];
  voxels: VoxelPoint[];
  voxelTotalInScope: number;
  voxelSampled: boolean;
  aeStockAvailable: boolean;
  bomSummary: {
    totalTypes: number;
    totalRequired: number;
    checkedTypes: number;
    shortageTypes: number;
    totalShortage: number;
  };
  message: string;
}

interface PlacementJobRow {
  player: string;
  sessionId: string;
  jobId: number;
  active: boolean;
  open: boolean;
  dim: number;
  x: number;
  y: number;
  z: number;
  phase: string;
  completed: number;
  total: number;
  progressPct: number;
  missingCells: number;
  protectedCells: number;
  unsupportedCells: number;
  skippedCells: number;
  resourceMissing: string;
}

interface DemolitionJobRow {
  player: string;
  dim: number;
  removed: number;
  protectedCount: number;
  x: number;
  y: number;
  z: number;
  done: boolean;
}

interface AeOrderRow {
  id: string;
  player: string;
  session: string;
  active: boolean;
  state: string;
  status: string;
  total: number;
  done: number;
  received: number;
  waiting: number;
  progressPct: number;
  uncertainDelivery: boolean;
  requestCount: number;
  requestLabels: string[];
}

interface RecoveryReceiptRow {
  source: string;
  player: string;
  playerUuid: string;
  id: string;
  revision: number;
  phase: string;
  settled: boolean;
  pending: boolean;
  online: boolean;
  scopeUncertainReason: string;
  failure: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  itemCount: number;
  fileName: string;
  fileSizeBytes: number;
  lastModifiedMs: number;
}

function parseCard(raw: unknown): BlueprintCard {
  const r = asRec(raw);
  const thumb = asStr(r.thumbnailDataUrl);
  return {
    id: asStr(r.id),
    name: asStr(r.name, asStr(r.id)),
    author: asStr(r.author),
    uploadedBy: asStr(r.uploadedBy),
    version: asStr(r.version),
    gtnhVersion: asStr(r.gtnhVersion),
    cells: asNum(r.cells, 0),
    structures: asNum(r.structures, 0),
    elementCount: asNum(r.elementCount, 0),
    sizeX: asNum(r.sizeX, 0),
    sizeY: asNum(r.sizeY, 0),
    sizeZ: asNum(r.sizeZ, 0),
    layerCount: asNum(r.layerCount, 0),
    bytes: asNum(r.bytes, 0),
    revision: asStr(r.revision),
    hash: asStr(r.hash),
    source: asStr(r.source, 'public_native'),
    thumbnailDataUrl: thumb.startsWith('data:image/png;base64,') ? thumb : ''
  };
}

function parseConfig(raw: unknown): LibraryConfig {
  const r = asRec(raw);
  return {
    uploadKiBPerSecond: asNum(r.uploadKiBPerSecond, 128),
    downloadKiBPerSecond: asNum(r.downloadKiBPerSecond, 512),
    maxUploadsPerPlayer: asNum(r.maxUploadsPerPlayer, 10),
    privateNativeCacheSlots: asNum(r.privateNativeCacheSlots, 5),
    revision: asNum(r.revision, 0),
    source: asStr(r.source, 'default'),
    dedicatedEnabled: asBool(r.dedicatedEnabled, false)
  };
}

function parseDetail(raw: unknown): BlueprintDetail {
  const r = asRec(raw);
  const f = asRec(r.frame);
  const bs = asRec(r.bomSummary);
  const thumb = asStr(r.thumbnailDataUrl);
  const bom: BomRow[] = asArr(r.bom).map((item) => {
    const b = asRec(item);
    return {
      name: asStr(b.name, asStr(b.itemKey, 'Unknown')),
      itemKey: asStr(b.itemKey),
      iconKey: asStr(b.iconKey, asStr(b.itemKey)),
      blockId: asStr(b.blockId),
      meta: asNum(b.meta, 0),
      role: asStr(b.role),
      colorHex: asStr(b.colorHex, '#60a5fa'),
      required: asNum(b.required, 0),
      stock: asNum(b.stock, -1),
      shortage: asNum(b.shortage, -1),
      craftable: asBool(b.craftable, false)
    };
  });
  const voxels: VoxelPoint[] = asArr(r.voxels).map((item) => {
    const v = asRec(item);
    return {
      x: asNum(v.x, 0),
      y: asNum(v.y, 0),
      z: asNum(v.z, 0),
      colorHex: asStr(v.colorHex, '#60a5fa'),
      label: asStr(v.label)
    };
  });
  const layerYs = asArr(r.layerYs)
    .map((n) => asNum(n, NaN))
    .filter((n) => Number.isFinite(n));
  const selY = r.selectedLayerY === null || r.selectedLayerY === undefined ? null : asNum(r.selectedLayerY, NaN);

  return {
    id: asStr(r.id),
    found: asBool(r.found, true),
    nativeParsed: asBool(r.nativeParsed, true),
    revision: asStr(r.revision),
    elementCount: asNum(r.elementCount, 0),
    cells: asNum(r.cells, 0),
    metadata: asRec(r.metadata),
    frame: {
      minX: asNum(f.minX, 0),
      minY: asNum(f.minY, 0),
      minZ: asNum(f.minZ, 0),
      anchorX: asNum(f.anchorX, 0),
      anchorY: asNum(f.anchorY, 0),
      anchorZ: asNum(f.anchorZ, 0),
      sizeX: asNum(f.sizeX, 0),
      sizeY: asNum(f.sizeY, 0),
      sizeZ: asNum(f.sizeZ, 0)
    },
    layerYs,
    selectedLayerY: selY !== null && Number.isFinite(selY) ? selY : null,
    thumbnailDataUrl: thumb.startsWith('data:image/png;base64,') ? thumb : '',
    bom,
    voxels,
    voxelTotalInScope: asNum(r.voxelTotalInScope, voxels.length),
    voxelSampled: asBool(r.voxelSampled, false),
    aeStockAvailable: asBool(r.aeStockAvailable, false),
    bomSummary: {
      totalTypes: asNum(bs.totalTypes, bom.length),
      totalRequired: asNum(bs.totalRequired, bom.reduce((acc, x) => acc + x.required, 0)),
      checkedTypes: asNum(bs.checkedTypes, 0),
      shortageTypes: asNum(bs.shortageTypes, 0),
      totalShortage: asNum(bs.totalShortage, 0)
    },
    message: asStr(r.message)
  };
}

/** Crisp inline SVG blueprint placeholder (zero external assets, CSP clean). */
function BlueprintPlaceholderSvg({ sizeX, sizeY, sizeZ }: { sizeX: number; sizeY: number; sizeZ: number }) {
  const hasDim = sizeX > 0 && sizeY > 0 && sizeZ > 0;
  return (
    <svg
      width="100%"
      height="100%"
      viewBox="0 0 220 120"
      aria-hidden="true"
      style="display:block;background:linear-gradient(135deg, rgba(14,116,144,0.22), rgba(15,23,42,0.55))"
    >
      <defs>
        <pattern id="gtmb-bp-grid" width="16" height="16" patternUnits="userSpaceOnUse">
          <path d="M 16 0 L 0 0 0 16" fill="none" stroke="rgba(56,189,248,0.16)" stroke-width="0.8" />
        </pattern>
      </defs>
      <rect width="220" height="120" fill="url(#gtmb-bp-grid)" />
      <g transform="translate(110,58)" fill="none" stroke="rgba(56,189,248,0.75)" stroke-width="1.4">
        <polygon points="0,-32 34,-14 0,4 -34,-14" fill="rgba(56,189,248,0.12)" />
        <polygon points="-34,-14 0,4 0,34 -34,16" fill="rgba(14,165,233,0.10)" />
        <polygon points="34,-14 0,4 0,34 34,16" fill="rgba(56,189,248,0.18)" />
        <line x1="0" y1="-32" x2="0" y2="4" stroke-dasharray="3 2" opacity="0.5" />
      </g>
      {hasDim && (
        <text
          x="110"
          y="109"
          text-anchor="middle"
          fill="rgba(224,242,254,0.85)"
          font-family="monospace"
          font-size="11"
        >
          {sizeX} × {sizeY} × {sizeZ}
        </text>
      )}
    </svg>
  );
}

interface ThreeViewportHandle {
  THREE: typeof ThreeNS;
  renderer: ThreeNS.WebGLRenderer;
  scene: ThreeNS.Scene;
  camera: ThreeNS.PerspectiveCamera;
  grid: ThreeNS.GridHelper | null;
  wire: ThreeNS.LineSegments | null;
  wireBoxGeo: ThreeNS.BoxGeometry | null;
  wireEdgesGeo: ThreeNS.EdgesGeometry | null;
  wireMat: ThreeNS.LineBasicMaterial | null;
  instMesh: ThreeNS.InstancedMesh | null;
  voxelGeo: ThreeNS.BoxGeometry;
  voxelMat: ThreeNS.MeshLambertMaterial;
  yaw: number;
  pitch: number;
  dist: number;
  maxSpan: number;
  lastResetTick: number;
  lastFrameKey: string;
  scheduleRender: () => void;
}

/**
 * Lightweight interactive Three.js 3D (lazy-loaded, persistent WebGL context, single-draw-call InstancedMesh)
 * + 2D Canvas top-down layer slice previewer for GTMB blueprints (capped at <= 4000 points).
 */
function GtmbVoxelViewport({
  voxels,
  frame,
  mode,
  isEn,
  onFallback2d
}: {
  voxels: VoxelPoint[];
  frame: BlueprintFrame;
  mode: PreviewMode;
  isEn: boolean;
  onFallback2d: () => void;
}) {
  const threeHostRef = useRef<HTMLDivElement | null>(null);
  const threeStateRef = useRef<ThreeViewportHandle | null>(null);
  const canvas2dRef = useRef<HTMLCanvasElement | null>(null);
  const onFallback2dRef = useRef(onFallback2d);
  onFallback2dRef.current = onFallback2d;

  const [threeReady, setThreeReady] = useState(false);
  const [hoverInfo, setHoverInfo] = useState<string>('');
  const [resetTick, setResetTick] = useState(0);

  // Compute normalized bounds from frame or voxel extents
  const bounds = useMemo(() => {
    if (voxels.length === 0) {
      return {
        minX: frame.minX,
        maxX: frame.minX + Math.max(1, frame.sizeX) - 1,
        minY: frame.minY,
        maxY: frame.minY + Math.max(1, frame.sizeY) - 1,
        minZ: frame.minZ,
        maxZ: frame.minZ + Math.max(1, frame.sizeZ) - 1
      };
    }
    let minX = Infinity;
    let maxX = -Infinity;
    let minY = Infinity;
    let maxY = -Infinity;
    let minZ = Infinity;
    let maxZ = -Infinity;
    for (let i = 0; i < voxels.length; i++) {
      const p = voxels[i];
      if (p.x < minX) minX = p.x;
      if (p.x > maxX) maxX = p.x;
      if (p.y < minY) minY = p.y;
      if (p.y > maxY) maxY = p.y;
      if (p.z < minZ) minZ = p.z;
      if (p.z > maxZ) maxZ = p.z;
    }
    return { minX, maxX, minY, maxY, minZ, maxZ };
  }, [voxels, frame]);

  // Persistent WebGLRenderer / Scene / Camera lifecycle (lazy-loads Three.js ONLY when mode === '3d')
  useEffect(() => {
    if (mode !== '3d') {
      setThreeReady(false);
      return;
    }
    const host = threeHostRef.current;
    if (!host) return;

    let cancelled = false;
    let cleanupFn: (() => void) | null = null;

    void import('three')
      .then((THREE) => {
        if (cancelled) return;
        const currentHost = threeHostRef.current;
        if (!currentHost) return;

        let renderer: ThreeNS.WebGLRenderer;
        try {
          renderer = new THREE.WebGLRenderer({ antialias: true, alpha: true, powerPreference: 'low-power' });
        } catch {
          onFallback2dRef.current();
          return;
        }

        const width = Math.max(260, currentHost.clientWidth || 420);
        const height = Math.max(240, currentHost.clientHeight || 310);
        renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
        renderer.setSize(width, height);
        currentHost.innerHTML = '';
        currentHost.appendChild(renderer.domElement);

        const scene = new THREE.Scene();
        const camera = new THREE.PerspectiveCamera(45, width / height, 0.1, 2000);

        const ambient = new THREE.AmbientLight(0xffffff, 0.72);
        scene.add(ambient);
        const dir1 = new THREE.DirectionalLight(0xffffff, 0.65);
        dir1.position.set(40, 80, 50);
        scene.add(dir1);
        const dir2 = new THREE.DirectionalLight(0x93c5fd, 0.35);
        dir2.position.set(-50, 30, -40);
        scene.add(dir2);

        const voxelGeo = new THREE.BoxGeometry(0.92, 0.92, 0.92);
        const voxelMat = new THREE.MeshLambertMaterial({ color: 0xffffff });

        let dragging = false;
        let lastX = 0;
        let lastY = 0;
        let rafId = 0;

        const handle: ThreeViewportHandle = {
          THREE,
          renderer,
          scene,
          camera,
          grid: null,
          wire: null,
          wireBoxGeo: null,
          wireEdgesGeo: null,
          wireMat: null,
          instMesh: null,
          voxelGeo,
          voxelMat,
          yaw: Math.PI * 0.25,
          pitch: 0.55,
          dist: 12,
          maxSpan: 8,
          lastResetTick: -1,
          lastFrameKey: '',
          scheduleRender: () => {
            if (!rafId) {
              rafId = window.requestAnimationFrame(renderFrame);
            }
          }
        };

        const renderFrame = () => {
          rafId = 0;
          const cosP = Math.cos(handle.pitch);
          camera.position.set(
            Math.sin(handle.yaw) * cosP * handle.dist,
            Math.sin(handle.pitch) * handle.dist,
            Math.cos(handle.yaw) * cosP * handle.dist
          );
          camera.lookAt(0, 0, 0);
          renderer.render(scene, camera);
        };

        const dom = renderer.domElement;
        dom.style.cursor = 'grab';
        dom.style.display = 'block';
        dom.style.width = '100%';
        dom.style.height = '100%';

        const onDown = (e: PointerEvent) => {
          dragging = true;
          lastX = e.clientX;
          lastY = e.clientY;
          dom.style.cursor = 'grabbing';
          try {
            dom.setPointerCapture(e.pointerId);
          } catch {
            /* ignore */
          }
        };
        const onMove = (e: PointerEvent) => {
          if (!dragging) return;
          const dx = e.clientX - lastX;
          const dy = e.clientY - lastY;
          lastX = e.clientX;
          lastY = e.clientY;
          handle.yaw -= dx * 0.009;
          handle.pitch = Math.max(-1.38, Math.min(1.38, handle.pitch + dy * 0.008));
          handle.scheduleRender();
        };
        const onUp = () => {
          dragging = false;
          dom.style.cursor = 'grab';
        };
        const onWheel = (e: WheelEvent) => {
          e.preventDefault();
          const factor = e.deltaY > 0 ? 1.12 : 0.89;
          handle.dist = Math.max(3, Math.min(handle.maxSpan * 6, handle.dist * factor));
          handle.scheduleRender();
        };

        dom.addEventListener('pointerdown', onDown);
        window.addEventListener('pointermove', onMove);
        window.addEventListener('pointerup', onUp);
        dom.addEventListener('wheel', onWheel, { passive: false });

        const ro = new ResizeObserver(() => {
          const w = Math.max(240, currentHost.clientWidth || 420);
          const h = Math.max(220, currentHost.clientHeight || 310);
          camera.aspect = w / h;
          camera.updateProjectionMatrix();
          renderer.setSize(w, h);
          handle.scheduleRender();
        });
        ro.observe(currentHost);

        threeStateRef.current = handle;
        setThreeReady(true);

        cleanupFn = () => {
          if (rafId) window.cancelAnimationFrame(rafId);
          ro.disconnect();
          dom.removeEventListener('pointerdown', onDown);
          window.removeEventListener('pointermove', onMove);
          window.removeEventListener('pointerup', onUp);
          dom.removeEventListener('wheel', onWheel);

          if (handle.grid) {
            scene.remove(handle.grid);
            handle.grid.dispose();
            handle.grid = null;
          }
          if (handle.wire) {
            scene.remove(handle.wire);
            handle.wire = null;
          }
          handle.wireBoxGeo?.dispose();
          handle.wireEdgesGeo?.dispose();
          handle.wireMat?.dispose();
          if (handle.instMesh) {
            scene.remove(handle.instMesh);
            handle.instMesh.dispose();
            handle.instMesh = null;
          }
          voxelGeo.dispose();
          voxelMat.dispose();
          renderer.dispose();
          currentHost.innerHTML = '';
          if (threeStateRef.current === handle) {
            threeStateRef.current = null;
          }
        };
      })
      .catch(() => {
        if (!cancelled) {
          onFallback2dRef.current();
        }
      });

    return () => {
      cancelled = true;
      setThreeReady(false);
      if (cleanupFn) {
        cleanupFn();
      }
    };
  }, [mode]);

  // Swap voxel InstancedMesh / wireframe / grid inside the persistent scene without recreating WebGL context
  useEffect(() => {
    if (mode !== '3d' || !threeReady) return;
    const handle = threeStateRef.current;
    if (!handle) return;

    const { THREE, scene, voxelGeo, voxelMat } = handle;

    // Dispose previous dynamic meshes
    if (handle.grid) {
      scene.remove(handle.grid);
      handle.grid.dispose();
      handle.grid = null;
    }
    if (handle.wire) {
      scene.remove(handle.wire);
      handle.wire = null;
    }
    if (handle.wireBoxGeo) {
      handle.wireBoxGeo.dispose();
      handle.wireBoxGeo = null;
    }
    if (handle.wireEdgesGeo) {
      handle.wireEdgesGeo.dispose();
      handle.wireEdgesGeo = null;
    }
    if (handle.wireMat) {
      handle.wireMat.dispose();
      handle.wireMat = null;
    }
    if (handle.instMesh) {
      scene.remove(handle.instMesh);
      handle.instMesh.dispose();
      handle.instMesh = null;
    }

    const cx = (bounds.minX + bounds.maxX) * 0.5;
    const cy = (bounds.minY + bounds.maxY) * 0.5;
    const cz = (bounds.minZ + bounds.maxZ) * 0.5;
    const spanX = Math.max(1, frame.sizeX || bounds.maxX - bounds.minX + 1);
    const spanY = Math.max(1, frame.sizeY || bounds.maxY - bounds.minY + 1);
    const spanZ = Math.max(1, frame.sizeZ || bounds.maxZ - bounds.minZ + 1);
    const maxSpan = Math.max(spanX, spanY, spanZ, 4);
    handle.maxSpan = maxSpan;

    const frameKey = `${frame.minX}:${frame.minY}:${frame.minZ}:${spanX}:${spanY}:${spanZ}`;
    if (handle.lastResetTick !== resetTick || handle.lastFrameKey !== frameKey) {
      handle.yaw = Math.PI * 0.25;
      handle.pitch = 0.55;
      handle.dist = Math.max(6, maxSpan * 1.65);
      handle.lastResetTick = resetTick;
      handle.lastFrameKey = frameKey;
    }

    // Ground grid
    const gridSize = Math.min(256, Math.max(8, Math.ceil(Math.max(spanX, spanZ) * 1.4)));
    const gridDiv = Math.min(32, Math.max(4, Math.round(gridSize / 2)));
    const grid = new THREE.GridHelper(gridSize, gridDiv, 0x38bdf8, 0x334155);
    grid.position.set(0, -spanY * 0.5 - 0.52, 0);
    scene.add(grid);
    handle.grid = grid;

    // Blueprint wireframe bounding box
    const boxGeo = new THREE.BoxGeometry(spanX, spanY, spanZ);
    const edgesGeo = new THREE.EdgesGeometry(boxGeo);
    const edgesMat = new THREE.LineBasicMaterial({ color: 0x38bdf8, transparent: true, opacity: 0.45 });
    const wire = new THREE.LineSegments(edgesGeo, edgesMat);
    scene.add(wire);
    handle.wireBoxGeo = boxGeo;
    handle.wireEdgesGeo = edgesGeo;
    handle.wireMat = edgesMat;
    handle.wire = wire;

    // Single InstancedMesh for all voxels (<= 4000)
    if (voxels.length > 0) {
      const instMesh = new THREE.InstancedMesh(voxelGeo, voxelMat, voxels.length);
      const dummy = new THREE.Object3D();
      const color = new THREE.Color();
      for (let i = 0; i < voxels.length; i++) {
        const p = voxels[i];
        dummy.position.set(p.x - cx, p.y - cy, p.z - cz);
        dummy.updateMatrix();
        instMesh.setMatrixAt(i, dummy.matrix);
        color.set(p.colorHex || '#60a5fa');
        instMesh.setColorAt(i, color);
      }
      instMesh.instanceMatrix.needsUpdate = true;
      if (instMesh.instanceColor) instMesh.instanceColor.needsUpdate = true;
      scene.add(instMesh);
      handle.instMesh = instMesh;
    }

    handle.scheduleRender();
  }, [threeReady, mode, voxels, bounds, frame, resetTick]);

  // 2D Top-Down Canvas slice renderer
  useEffect(() => {
    if (mode !== '2d') return;
    const canvas = canvas2dRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const w = canvas.width;
    const h = canvas.height;
    ctx.clearRect(0, 0, w, h);
    ctx.fillStyle = '#0f172a';
    ctx.fillRect(0, 0, w, h);

    const spanX = Math.max(1, bounds.maxX - bounds.minX + 1);
    const spanZ = Math.max(1, bounds.maxZ - bounds.minZ + 1);
    const pad = 20;
    const cell = Math.max(2, Math.min((w - pad * 2) / spanX, (h - pad * 2) / spanZ));
    const drawW = spanX * cell;
    const drawH = spanZ * cell;
    const offX = (w - drawW) * 0.5;
    const offZ = (h - drawH) * 0.5;

    // Frame outline
    ctx.strokeStyle = 'rgba(56,189,248,0.45)';
    ctx.lineWidth = 1;
    ctx.strokeRect(offX - 1, offZ - 1, drawW + 2, drawH + 2);

    // Subtle grid lines when zoomed in
    if (cell >= 6) {
      ctx.strokeStyle = 'rgba(148,163,184,0.14)';
      for (let gx = 0; gx <= spanX; gx++) {
        ctx.beginPath();
        ctx.moveTo(offX + gx * cell, offZ);
        ctx.lineTo(offX + gx * cell, offZ + drawH);
        ctx.stroke();
      }
      for (let gz = 0; gz <= spanZ; gz++) {
        ctx.beginPath();
        ctx.moveTo(offX, offZ + gz * cell);
        ctx.lineTo(offX + drawW, offZ + gz * cell);
        ctx.stroke();
      }
    }

    // Draw voxels (higher Y drawn later so top surface wins in all-layers 2D view)
    const sorted = voxels.slice().sort((a, b) => a.y - b.y);
    for (let i = 0; i < sorted.length; i++) {
      const p = sorted[i];
      const px = offX + (p.x - bounds.minX) * cell;
      const pz = offZ + (p.z - bounds.minZ) * cell;
      ctx.fillStyle = p.colorHex || '#60a5fa';
      const inset = cell >= 5 ? 0.8 : 0;
      ctx.fillRect(px + inset, pz + inset, Math.max(1.5, cell - inset * 2), Math.max(1.5, cell - inset * 2));
    }

    // Store layout geometry on canvas dataset for hover lookup
    canvas.dataset.layout = JSON.stringify({ offX, offZ, cell, minX: bounds.minX, minZ: bounds.minZ });
  }, [mode, voxels, bounds]);

  function handleCanvasMove(e: MouseEvent) {
    const canvas = canvas2dRef.current;
    if (!canvas || !canvas.dataset.layout) return;
    const rect = canvas.getBoundingClientRect();
    const scaleX = canvas.width / Math.max(1, rect.width);
    const scaleY = canvas.height / Math.max(1, rect.height);
    const mx = (e.clientX - rect.left) * scaleX;
    const my = (e.clientY - rect.top) * scaleY;
    try {
      const layout = JSON.parse(canvas.dataset.layout) as {
        offX: number;
        offZ: number;
        cell: number;
        minX: number;
        minZ: number;
      };
      const gx = Math.floor((mx - layout.offX) / layout.cell) + layout.minX;
      const gz = Math.floor((my - layout.offZ) / layout.cell) + layout.minZ;
      let match: VoxelPoint | null = null;
      for (let i = voxels.length - 1; i >= 0; i--) {
        if (voxels[i].x === gx && voxels[i].z === gz) {
          match = voxels[i];
          break;
        }
      }
      if (match) {
        setHoverInfo(`(${match.x}, ${match.y}, ${match.z}) · ${match.label}`);
      } else {
        setHoverInfo('');
      }
    } catch {
      setHoverInfo('');
    }
  }

  return (
    <div
      style="position:relative;width:100%;height:310px;background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;overflow:hidden"
    >
      {mode === '3d' ? (
        <div ref={threeHostRef} style="width:100%;height:100%" />
      ) : (
        <canvas
          ref={canvas2dRef}
          width={560}
          height={310}
          style="width:100%;height:100%;display:block"
          onMouseMove={handleCanvasMove}
          onMouseLeave={() => setHoverInfo('')}
        />
      )}
      {mode === '3d' && !threeReady && (
        <div
          class="muted"
          style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;font-size:0.9rem;pointer-events:none"
        >
          {isEn ? 'Loading 3D WebGL viewport…' : '正在按需加载 3D WebGL 预览引擎…'}
        </div>
      )}
      {voxels.length === 0 && (
        <div
          class="muted"
          style="position:absolute;inset:0;display:flex;align-items:center;justify-content:center;font-size:0.9rem;pointer-events:none"
        >
          {isEn ? 'No voxel preview points in current slice' : '当前切片暂无可预览体素点'}
        </div>
      )}
      {mode === '3d' && voxels.length > 0 && (
        <div style="position:absolute;top:8px;right:8px;display:flex;gap:6px">
          <button
            class="btn btn-xs"
            style="font-size:0.85rem;background:rgba(15,23,42,0.78);color:#e2e8f0"
            onClick={() => setResetTick((n) => n + 1)}
          >
            {isEn ? 'Reset View' : '重置视角'}
          </button>
        </div>
      )}
      <div
        style="position:absolute;left:8px;bottom:6px;right:8px;display:flex;justify-content:space-between;align-items:center;pointer-events:none;font-size:0.85rem"
      >
        <span style="background:rgba(15,23,42,0.78);color:#cbd5e1;padding:2px 7px;border-radius:3px">
          {mode === '3d'
            ? isEn
              ? 'Drag to orbit · Scroll to zoom'
              : '拖拽旋转 · 滚轮缩放'
            : hoverInfo || (isEn ? 'Hover grid cells to inspect block' : '悬停俯视网格查看方块')}
        </span>
      </div>
    </div>
  );
}

export default function GtmbBlueprintPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onNavigate
}: PanelProps) {
  const isEn = lang === 'en';
  const isOp = Boolean(hello?.user?.op);
  const isGuest = hello?.user?.role === 'GUEST';
  const canOpWrite = isOp && !isGuest && !browsingMode;

  const [tab, setTab] = useState<MainTab>('library');
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  // Tab 1: Public Library state
  const [libLoading, setLibLoading] = useState(false);
  const [libAvailable, setLibAvailable] = useState(true);
  const [modVersion, setModVersion] = useState('');
  const [healthStatus, setHealthStatus] = useState('');
  const [unavailMsg, setUnavailMsg] = useState('');
  const [blueprints, setBlueprints] = useState<BlueprintCard[]>([]);
  const [stats, setStats] = useState<LibraryStats>({
    totalBlueprints: 0,
    matchedBlueprints: 0,
    totalBytes: 0,
    totalCells: 0,
    liveBackend: false,
    libraryReady: false,
    activeUploads: 0,
    activeDownloads: 0,
    catalogRevision: 0,
    storedBytes: 0
  });
  const [config, setConfig] = useState<LibraryConfig>(() => parseConfig({}));
  const [query, setQuery] = useState('');
  const [sortBy, setSortBy] = useState<SortMode>('name');

  // Detail & Slice preview state
  const [selectedId, setSelectedId] = useState<string>('');
  const [detail, setDetail] = useState<BlueprintDetail | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [previewMode, setPreviewMode] = useState<PreviewMode>('3d');
  const [sliceMode, setSliceMode] = useState<'all' | 'layer'>('all');
  const [selectedLayerY, setSelectedLayerY] = useState<number | null>(null);
  const [bomQuery, setBomQuery] = useState('');
  const [onlyShortages, setOnlyShortages] = useState(false);

  // Tab 2: Jobs & Metrics state
  const [jobsLoading, setJobsLoading] = useState(false);
  const [placementJobs, setPlacementJobs] = useState<PlacementJobRow[]>([]);
  const [demolitionJobs, setDemolitionJobs] = useState<DemolitionJobRow[]>([]);
  const [aeOrders, setAeOrders] = useState<AeOrderRow[]>([]);
  const [runtimeMetrics, setRuntimeMetrics] = useState<Record<string, unknown>>({});
  const [transferStats, setTransferStats] = useState<Record<string, unknown>>({});

  // Tab 3: Config & Recovery (OP) state
  const [cfgUpload, setCfgUpload] = useState(128);
  const [cfgDownload, setCfgDownload] = useState(512);
  const [cfgQuota, setCfgQuota] = useState(10);
  const [cfgSaving, setCfgSaving] = useState(false);
  const [cfgOutputLines, setCfgOutputLines] = useState<string[]>([]);
  const [recoveryLoading, setRecoveryLoading] = useState(false);
  const [recoveryReceipts, setRecoveryReceipts] = useState<RecoveryReceiptRow[]>([]);
  const [recoveryDir, setRecoveryDir] = useState('');

  async function fetchLibrary(silent = false) {
    if (!silent) setLibLoading(true);
    try {
      const res = await socket.request('ext.gtmb.library', { payload: {} }, 8000);
      const p = asRec(res.payload || res);
      setLibAvailable(asBool(p.available, true));
      setModVersion(asStr(p.version));
      setHealthStatus(asStr(p.healthStatus));
      setUnavailMsg(asStr(p.unavailableMessage));
      const list = asArr(p.blueprints).map(parseCard);
      setBlueprints(list);
      const st = asRec(p.stats);
      setStats({
        totalBlueprints: asNum(st.totalBlueprints, list.length),
        matchedBlueprints: asNum(st.matchedBlueprints, list.length),
        totalBytes: asNum(st.totalBytes, 0),
        totalCells: asNum(st.totalCells, 0),
        liveBackend: asBool(st.liveBackend, false),
        libraryReady: asBool(st.libraryReady, false),
        activeUploads: asNum(st.activeUploads, 0),
        activeDownloads: asNum(st.activeDownloads, 0),
        catalogRevision: asNum(st.catalogRevision, 0),
        storedBytes: asNum(st.storedBytes, 0)
      });
      const parsedCfg = parseConfig(p.config);
      setConfig(parsedCfg);
      setCfgUpload(parsedCfg.uploadKiBPerSecond);
      setCfgDownload(parsedCfg.downloadKiBPerSecond);
      setCfgQuota(parsedCfg.maxUploadsPerPlayer);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLibLoading(false);
    }
  }

  async function fetchDetail(bpId: string, layerY: number | null) {
    if (!bpId) return;
    setDetailLoading(true);
    try {
      const payload: Record<string, unknown> = { id: bpId };
      if (layerY !== null) payload.layerY = layerY;
      if (selectedNetworkId) payload.bridgeId = selectedNetworkId;
      const res = await socket.request('ext.gtmb.blueprint.detail', { payload }, 10000);
      const parsed = parseDetail(res.payload || res);
      setDetail(parsed);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setDetailLoading(false);
    }
  }

  async function fetchJobs(silent = false) {
    if (!silent) setJobsLoading(true);
    try {
      const res = await socket.request('ext.gtmb.jobs', { payload: {} }, 6000);
      const p = asRec(res.payload || res);
      setPlacementJobs(
        asArr(p.placementJobs).map((item) => {
          const r = asRec(item);
          return {
            player: asStr(r.player, '?'),
            sessionId: asStr(r.sessionId),
            jobId: asNum(r.jobId, 0),
            active: asBool(r.active, false),
            open: asBool(r.open, false),
            dim: asNum(r.dim, 0),
            x: asNum(r.x, 0),
            y: asNum(r.y, 0),
            z: asNum(r.z, 0),
            phase: asStr(r.phase, 'idle'),
            completed: asNum(r.completed, 0),
            total: asNum(r.total, 0),
            progressPct: asNum(r.progressPct, 0),
            missingCells: asNum(r.missingCells, 0),
            protectedCells: asNum(r.protectedCells, 0),
            unsupportedCells: asNum(r.unsupportedCells, 0),
            skippedCells: asNum(r.skippedCells, 0),
            resourceMissing: asStr(r.resourceMissing)
          };
        })
      );
      setDemolitionJobs(
        asArr(p.demolitionJobs).map((item) => {
          const r = asRec(item);
          return {
            player: asStr(r.player, '?'),
            dim: asNum(r.dim, 0),
            removed: asNum(r.removed, 0),
            protectedCount: asNum(r.protectedCount, 0),
            x: asNum(r.x, 0),
            y: asNum(r.y, 0),
            z: asNum(r.z, 0),
            done: asBool(r.done, false)
          };
        })
      );
      setAeOrders(
        asArr(p.aeOrders).map((item) => {
          const r = asRec(item);
          return {
            id: asStr(r.id),
            player: asStr(r.player, '?'),
            session: asStr(r.session),
            active: asBool(r.active, false),
            state: asStr(r.state),
            status: asStr(r.status),
            total: asNum(r.total, 0),
            done: asNum(r.done, 0),
            received: asNum(r.received, 0),
            waiting: asNum(r.waiting, 0),
            progressPct: asNum(r.progressPct, 0),
            uncertainDelivery: asBool(r.uncertainDelivery, false),
            requestCount: asNum(r.requestCount, 0),
            requestLabels: asArr(r.requestLabels).map((x) => asStr(x)).filter(Boolean)
          };
        })
      );
      setRuntimeMetrics(asRec(p.runtimeMetrics));
      setTransferStats(asRec(p.libraryTransferStats));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setJobsLoading(false);
    }
  }

  async function fetchRecovery() {
    if (!isOp || isGuest) return;
    setRecoveryLoading(true);
    try {
      const res = await socket.request('ext.gtmb.recovery', { payload: {} }, 6000);
      const p = asRec(res.payload || res);
      setRecoveryDir(asStr(p.recoveryDir));
      setRecoveryReceipts(
        asArr(p.receipts).map((item) => {
          const r = asRec(item);
          return {
            source: asStr(r.source, 'disk_file'),
            player: asStr(r.player, '?'),
            playerUuid: asStr(r.playerUuid),
            id: asStr(r.id),
            revision: asNum(r.revision, 0),
            phase: asStr(r.phase, 'pending'),
            settled: asBool(r.settled, false),
            pending: asBool(r.pending, true),
            online: asBool(r.online, false),
            scopeUncertainReason: asStr(r.scopeUncertainReason),
            failure: asStr(r.failure),
            dim: asNum(r.dim, 0),
            x: asNum(r.x, 0),
            y: asNum(r.y, 0),
            z: asNum(r.z, 0),
            itemCount: asNum(r.itemCount, 0),
            fileName: asStr(r.fileName),
            fileSizeBytes: asNum(r.fileSizeBytes, 0),
            lastModifiedMs: asNum(r.lastModifiedMs, 0)
          };
        })
      );
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setRecoveryLoading(false);
    }
  }

  async function saveLibraryConfig() {
    if (!canOpWrite) return;
    if (cfgUpload < 1 || cfgUpload > 1024 || cfgDownload < 1 || cfgDownload > 1024 || cfgQuota < 1 || cfgQuota > 1000) {
      setErr(
        isEn
          ? 'Bandwidth must be 1–1024 KiB/s and quota must be 1–1000.'
          : '上传/下载限速范围为 1–1024 KiB/s，单人配额范围为 1–1000。'
      );
      return;
    }
    setCfgSaving(true);
    setErr('');
    setNotice('');
    try {
      const res = await socket.request(
        'ext.gtmb.config.set',
        {
          payload: {
            uploadKiB: Math.round(cfgUpload),
            downloadKiB: Math.round(cfgDownload),
            quota: Math.round(cfgQuota)
          }
        },
        7000
      );
      const p = asRec(res.payload || res);
      setCfgOutputLines(asArr(p.lines).map((x) => asStr(x)).filter(Boolean));
      if (p.config) {
        setConfig(parseConfig(p.config));
      }
      if (asBool(p.ok, false)) {
        setNotice(
          isEn
            ? `Updated library limits (${cfgUpload} / ${cfgDownload} KiB/s, quota ${cfgQuota})`
            : `已保存蓝图库配置：上传 ${cfgUpload} KiB/s · 下载 ${cfgDownload} KiB/s · 配额 ${cfgQuota}`
        );
      } else {
        setErr(isEn ? 'Library config update did not complete.' : '蓝图库配置未能生效，请检查服务端输出。');
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setCfgSaving(false);
    }
  }

  // Initial load & tab-scoped visibility-aware polling
  useEffect(() => {
    void fetchLibrary(false);
  }, []);

  useEffect(() => {
    if (tab === 'jobs') {
      void fetchJobs(false);
    } else if (tab === 'config') {
      void fetchLibrary(true);
      if (isOp && !isGuest) void fetchRecovery();
    }
  }, [tab, isOp, isGuest]);

  usePolling(() => fetchJobs(true), 4000, {
    enabled: tab === 'jobs',
    immediate: false,
    socket
  });

  // Reload detail when AE network selector changes
  useEffect(() => {
    if (selectedId) {
      void fetchDetail(selectedId, sliceMode === 'layer' ? selectedLayerY : null);
    }
  }, [selectedNetworkId]);

  function openBlueprint(id: string) {
    setSelectedId(id);
    setSliceMode('all');
    setSelectedLayerY(null);
    setBomQuery('');
    setOnlyShortages(false);
    void fetchDetail(id, null);
  }

  function handleSliceModeChange(next: 'all' | 'layer') {
    if (!detail) return;
    setSliceMode(next);
    if (next === 'all') {
      setSelectedLayerY(null);
      void fetchDetail(detail.id, null);
    } else {
      const y = selectedLayerY !== null && detail.layerYs.includes(selectedLayerY)
        ? selectedLayerY
        : detail.layerYs.length > 0
          ? detail.layerYs[0]
          : null;
      setSelectedLayerY(y);
      void fetchDetail(detail.id, y);
    }
  }

  function handleLayerIndexChange(idx: number) {
    if (!detail || detail.layerYs.length === 0) return;
    const clamped = Math.max(0, Math.min(detail.layerYs.length - 1, idx));
    const y = detail.layerYs[clamped];
    setSliceMode('layer');
    setSelectedLayerY(y);
    void fetchDetail(detail.id, y);
  }

  function copyBomText() {
    if (!detail) return;
    const header = `# ${asStr(detail.metadata.name, detail.id)} (${detail.frame.sizeX}x${detail.frame.sizeY}x${detail.frame.sizeZ})`;
    const lines = detail.bom.map((b) => {
      const shortTxt = b.stock >= 0 ? ` | stock=${b.stock} | missing=${b.shortage}` : '';
      return `- ${b.name} (${b.itemKey || b.blockId}): x${b.required}${shortTxt}`;
    });
    const text = [header, ...lines].join('\n');
    if (navigator.clipboard && navigator.clipboard.writeText) {
      void navigator.clipboard.writeText(text).then(() => {
        setNotice(isEn ? 'Copied BOM list to clipboard.' : '已复制 BOM 材料清单到剪贴板。');
      });
    }
  }

  const displayedBlueprints = useMemo(() => {
    const filtered = blueprints.filter((bp) => {
      if (!query.trim()) return true;
      return matchesSearch(query, bp.name, bp.id, bp.author, bp.uploadedBy, bp.version);
    });
    const copy = filtered.slice();
    copy.sort((a, b) => {
      if (sortBy === 'cells') return b.cells - a.cells;
      if (sortBy === 'bytes') return b.bytes - a.bytes;
      return a.name.localeCompare(b.name);
    });
    return copy;
  }, [blueprints, query, sortBy]);

  const displayedBom = useMemo(() => {
    if (!detail) return [];
    return detail.bom.filter((row) => {
      if (onlyShortages && !(row.stock >= 0 && row.shortage > 0)) return false;
      if (bomQuery.trim() && !matchesSearch(bomQuery, row.name, row.itemKey, row.blockId, row.role)) return false;
      return true;
    });
  }, [detail, bomQuery, onlyShortages]);

  const activeJobsTotal =
    placementJobs.filter((j) => j.active).length +
    demolitionJobs.filter((j) => !j.done).length +
    aeOrders.filter((o) => o.active).length;

  const currentLayerIdx = useMemo(() => {
    if (!detail || selectedLayerY === null) return 0;
    const idx = detail.layerYs.indexOf(selectedLayerY);
    return idx >= 0 ? idx : 0;
  }, [detail, selectedLayerY]);

  return (
    <div style="display:flex;flex-direction:column;gap:12px">
      {/* Page Header Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <Icon name="recipes" size={18} />
            <span>{isEn ? 'GTMB Server Blueprint Library' : '喵蓝图服务器蓝图库 (GTMB)'}</span>
            {modVersion && <span class="badge b-info">{modVersion}</span>}
            {healthStatus && (
              <span class={`gd-pill ${healthStatus === 'ACTIVE' ? 'pill-ok' : 'pill-warn'}`}>
                {healthStatus}
              </span>
            )}
          </div>
          <div class="muted" style="font-size:0.88rem">
            {isEn
              ? 'Public blueprint gallery, AE2 live BOM shortage check, 3D/2D layer slice preview, construction telemetry & OP library quota.'
              : '公共蓝图检索与缩略图画廊、AE2 实时缺料对照、3D/2D 逐层结构切片预览、施工拆除监控与 OP 配额/恢复凭证管理。'}
          </div>
        </div>
        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
          <span class="badge b-ok" style="font-size:0.85rem">
            {isEn ? 'Read-Only Preview · No Web World Placement' : '只读预览 · 禁网页盲放保护'}
          </span>
          <button
            class="btn"
            style="font-size:0.88rem"
            onClick={() => {
              if (tab === 'library') {
                void fetchLibrary(false);
                if (selectedId) void fetchDetail(selectedId, sliceMode === 'layer' ? selectedLayerY : null);
              } else if (tab === 'jobs') {
                void fetchJobs(false);
              } else {
                void fetchLibrary(false);
                if (isOp && !isGuest) void fetchRecovery();
              }
            }}
          >
            <Icon name="refresh" size={14} />
            <span>{isEn ? 'Refresh' : '刷新'}</span>
          </button>
        </div>
      </div>

      {/* Industrial 3-Tab Bar */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${tab === 'library' ? 'active' : ''}`} onClick={() => setTab('library')}>
          <Icon name="recipes" size={15} />
          <span>{isEn ? 'Public Library' : '公共蓝图库'}</span>
          <span class="badge">{stats.totalBlueprints}</span>
        </button>
        <button class={`gd-tab ${tab === 'jobs' ? 'active' : ''}`} onClick={() => setTab('jobs')}>
          <Icon name="activity" size={15} />
          <span>{isEn ? 'Construction & Demolition' : '施工与拆除监控'}</span>
          {activeJobsTotal > 0 && <span class="gd-pill pill-ok">{activeJobsTotal}</span>}
        </button>
        <button class={`gd-tab ${tab === 'config' ? 'active' : ''}`} onClick={() => setTab('config')}>
          <Icon name="settings" size={15} />
          <span>{isEn ? 'Library Config & Recovery (OP)' : '库配置与回滚（OP）'}</span>
        </button>
      </div>

      {/* Feedback banners */}
      {err && (
        <div
          class="card"
          style="border-left:3px solid var(--red);background:rgba(239,100,97,0.1);padding:9px 12px;font-size:0.9rem"
        >
          {err}
        </div>
      )}
      {notice && (
        <div
          class="card"
          style="border-left:3px solid var(--green);background:rgba(61,214,140,0.1);padding:9px 12px;font-size:0.9rem"
        >
          {notice}
        </div>
      )}
      {unavailMsg && (
        <div
          class="card"
          style="border-left:3px solid var(--amber);background:rgba(240,173,56,0.12);padding:9px 12px;font-size:0.88rem"
        >
          {unavailMsg}
        </div>
      )}

      {/* ==================== TAB 1: PUBLIC BLUEPRINT LIBRARY ==================== */}
      {tab === 'library' && (
        <div style="display:flex;flex-direction:column;gap:12px">
          {/* Library KPI Strip */}
          <div class="gd-kpi-grid gd-kpi-4">
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Public Blueprints' : '公共蓝图总数'}</div>
              <div class="gd-kpi-val">{stats.totalBlueprints}</div>
              <div class="muted" style="font-size:0.85rem">
                {stats.liveBackend
                  ? isEn
                    ? `Live Library · Rev #${stats.catalogRevision}`
                    : `在线公共库 · 修订 #${stats.catalogRevision}`
                  : isEn
                    ? 'Disk Snapshot Scan'
                    : '本地目录扫描'}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Indexed Blocks' : '累计索引方块'}</div>
              <div class="gd-kpi-val">{formatCompactCount(stats.totalCells)}</div>
              <div class="muted" style="font-size:0.85rem">
                {isEn ? `Storage: ${formatBytes(stats.storedBytes || stats.totalBytes)}` : `占用空间：${formatBytes(stats.storedBytes || stats.totalBytes)}`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Bandwidth Limits' : '上传 / 下载限速'}</div>
              <div class="gd-kpi-val" style="font-size:1.18rem">
                {config.uploadKiBPerSecond} / {config.downloadKiBPerSecond}
                <span class="gd-kpi-unit">KiB/s</span>
              </div>
              <div class="muted" style="font-size:0.85rem">
                {isEn ? `Per-Player Quota: ${config.maxUploadsPerPlayer}` : `单人上传配额：${config.maxUploadsPerPlayer} 份`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Active Transfers' : '实时传输并发'}</div>
              <div class="gd-kpi-val" style="font-size:1.18rem">
                ↑ {stats.activeUploads} · ↓ {stats.activeDownloads}
              </div>
              <div class="muted" style="font-size:0.85rem">
                {libAvailable
                  ? isEn
                    ? 'GTMB Bridge Connected'
                    : 'GTMB 反射桥已就绪'
                  : isEn
                    ? 'Disk Fallback Mode'
                    : '磁盘降级扫描模式'}
              </div>
            </div>
          </div>

          {/* Search & Sort Bar */}
          <div class="card" style="padding:10px 12px;display:flex;align-items:center;gap:10px;flex-wrap:wrap">
            <input
              type="text"
              value={query}
              placeholder={isEn ? 'Search blueprints by name, author, ID or version...' : '按蓝图名称、拼音首字母、作者或版本搜索…'}
              style="flex:1 1 240px;min-width:180px;font-size:0.9rem"
              onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            />
            <select
              value={sortBy}
              style="font-size:0.88rem"
              onChange={(e) => setSortBy((e.target as HTMLSelectElement).value as SortMode)}
            >
              <option value="name">{isEn ? 'Sort: Name' : '排序：名称'}</option>
              <option value="cells">{isEn ? 'Sort: Block Count' : '排序：方块数'}</option>
              <option value="bytes">{isEn ? 'Sort: File Size' : '排序：文件体积'}</option>
            </select>
            <span class="muted" style="font-size:0.86rem">
              {isEn
                ? `Showing ${displayedBlueprints.length} of ${blueprints.length}`
                : `显示 ${displayedBlueprints.length} / ${blueprints.length} 份蓝图`}
            </span>
          </div>

          {/* Thumbnail Gallery Grid */}
          {libLoading ? (
            <div class="card muted" style="padding:24px;text-align:center;font-size:0.92rem">
              {isEn ? 'Scanning GTMB public blueprint library...' : '正在扫描服务器公共蓝图库…'}
            </div>
          ) : displayedBlueprints.length === 0 ? (
            <div class="card" style="padding:24px;text-align:center">
              <div style="font-size:1rem;font-weight:700;margin-bottom:6px">
                {blueprints.length === 0
                  ? isEn
                    ? 'No Public Blueprints Found Yet'
                    : '公共蓝图库暂无已发布蓝图'
                  : isEn
                    ? 'No Blueprints Match Your Filter'
                    : '未找到匹配的公共蓝图'}
              </div>
              <div class="muted" style="font-size:0.88rem">
                {blueprints.length === 0
                  ? isEn
                    ? 'Publish blueprints in-game via GTMB Projector into MiaoBlueprints/.gtmb-public-native-v2/ to browse them here.'
                    : '玩家在游戏内使用喵蓝图投影器上传至服务器公共库（MiaoBlueprints/.gtmb-public-native-v2/）后，将自动展示在此处。'
                  : isEn
                    ? 'Try clearing the search query.'
                    : '请尝试调整或清空搜索关键词。'}
              </div>
            </div>
          ) : (
            <div style="display:grid;grid-template-columns:repeat(auto-fill, minmax(235px, 1fr));gap:10px">
              {displayedBlueprints.map((bp) => {
                const isSelected = bp.id === selectedId;
                const hasDims = bp.sizeX > 0 && bp.sizeY > 0 && bp.sizeZ > 0;
                return (
                  <div
                    key={bp.id}
                    role="button"
                    tabIndex={0}
                    class="card"
                    style={`padding:0;overflow:hidden;cursor:pointer;display:flex;flex-direction:column;border-color:${
                      isSelected ? 'var(--accent)' : 'var(--border)'
                    };box-shadow:${isSelected ? '0 0 0 1px var(--accent)' : 'none'}`}
                    onClick={() => openBlueprint(bp.id)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault();
                        openBlueprint(bp.id);
                      }
                    }}
                  >
                    <div style="height:126px;background:var(--slot-bg);border-bottom:1px solid var(--border);position:relative;overflow:hidden">
                      {bp.thumbnailDataUrl ? (
                        <img
                          src={bp.thumbnailDataUrl}
                          alt={bp.name}
                          style="width:100%;height:100%;object-fit:cover;display:block"
                        />
                      ) : (
                        <BlueprintPlaceholderSvg sizeX={bp.sizeX} sizeY={bp.sizeY} sizeZ={bp.sizeZ} />
                      )}
                      {hasDims && (
                        <span
                          style="position:absolute;right:6px;bottom:6px;background:rgba(15,23,42,0.82);color:#e2e8f0;padding:2px 6px;border-radius:3px;font-family:var(--mono);font-size:0.85rem"
                        >
                          {bp.sizeX}×{bp.sizeY}×{bp.sizeZ}
                        </span>
                      )}
                    </div>
                    <div style="padding:10px 11px;display:flex;flex-direction:column;gap:5px;flex:1">
                      <div
                        style="font-size:0.96rem;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis"
                        title={bp.name}
                      >
                        {bp.name}
                      </div>
                      <div style="display:flex;flex-wrap:wrap;gap:5px;font-size:0.85rem">
                        <span class="badge b-info">
                          {formatCompactCount(bp.cells)} {isEn ? 'blocks' : '方块'}
                        </span>
                        {bp.version && <span class="badge">{bp.version}</span>}
                        {bp.bytes > 0 && <span class="badge">{formatBytes(bp.bytes)}</span>}
                      </div>
                      <div
                        class="muted"
                        style="font-size:0.85rem;margin-top:auto;display:flex;justify-content:space-between;gap:6px"
                      >
                        <span style="overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                          {bp.author || bp.uploadedBy || (isEn ? 'Unknown Author' : '未知作者')}
                        </span>
                        <span style="color:var(--accent);font-weight:600;flex-shrink:0">
                          {isEn ? 'BOM & 3D →' : '详情/BOM →'}
                        </span>
                      </div>
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          {/* Blueprint Detail + 3D/2D Layer Preview + AE2 BOM Diff */}
          {selectedId && (
            <div class="card" style="padding:14px;border-top:2px solid var(--accent)">
              <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap;margin-bottom:12px">
                <div>
                  <div style="font-size:1.08rem;font-weight:700;display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                    <span>{detail ? asStr(detail.metadata.name, detail.id) : selectedId}</span>
                    {detail && detail.frame.sizeX > 0 && (
                      <span class="badge b-info">
                        {detail.frame.sizeX} × {detail.frame.sizeY} × {detail.frame.sizeZ}
                      </span>
                    )}
                    {detail && detail.cells > 0 && (
                      <span class="badge">
                        {formatExactCount(detail.cells)} {isEn ? 'blocks' : '方块'}
                      </span>
                    )}
                    {detail && detail.revision && <span class="badge">rev {detail.revision.slice(0, 10)}</span>}
                  </div>
                  {detail && (
                    <div class="muted" style="font-size:0.86rem;margin-top:2px">
                      {isEn ? 'Author' : '作者'}：{asStr(detail.metadata.authorName, asStr(detail.metadata.uploadedBy, '—'))}
                      {' · '}
                      {isEn ? 'GTMB' : 'GTMB 版本'}：{asStr(detail.metadata.gtmbVersion, '—')}
                      {detail.metadata.gtnhVersion ? ` · GTNH ${asStr(detail.metadata.gtnhVersion)}` : ''}
                      {' · '}
                      {isEn ? 'Layers' : '层数'}：{detail.layerYs.length}
                    </div>
                  )}
                </div>
                <div style="display:flex;gap:6px;flex-wrap:wrap">
                  <button
                    class="btn btn-xs"
                    style="font-size:0.86rem"
                    onClick={() => void fetchDetail(selectedId, sliceMode === 'layer' ? selectedLayerY : null)}
                  >
                    {isEn ? 'Recheck AE Stock' : '复查 AE 库存'}
                  </button>
                  <button
                    class="btn btn-xs"
                    style="font-size:0.86rem"
                    onClick={() => {
                      setSelectedId('');
                      setDetail(null);
                    }}
                  >
                    {isEn ? 'Close' : '收起详情'}
                  </button>
                </div>
              </div>

              {detailLoading && !detail ? (
                <div class="muted" style="padding:20px;text-align:center;font-size:0.9rem">
                  {isEn ? 'Loading blueprint structure & BOM...' : '正在解析蓝图结构、逐层切片与 AE2 库存对照…'}
                </div>
              ) : detail && !detail.found ? (
                <div class="muted" style="padding:16px;font-size:0.9rem">
                  {detail.message || (isEn ? 'Blueprint not found.' : '未找到指定蓝图。')}
                </div>
              ) : detail ? (
                <div style="display:grid;grid-template-columns:repeat(auto-fit, minmax(360px, 1fr));gap:14px;align-items:start">
                  {/* Left: 3D / 2D Layer Slice Preview */}
                  <div style="display:flex;flex-direction:column;gap:8px;min-width:0">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                      <strong style="font-size:0.94rem">
                        {isEn ? 'Structure Layer Preview' : '轻量结构逐层预览'}
                      </strong>
                      <div style="display:flex;gap:6px;align-items:center;flex-wrap:wrap">
                        <div class="gd-seg">
                          <button
                            class={`gd-seg-btn ${previewMode === '3d' ? 'active' : ''}`}
                            onClick={() => setPreviewMode('3d')}
                          >
                            3D
                          </button>
                          <button
                            class={`gd-seg-btn ${previewMode === '2d' ? 'active' : ''}`}
                            onClick={() => setPreviewMode('2d')}
                          >
                            2D
                          </button>
                        </div>
                        <div class="gd-seg">
                          <button
                            class={`gd-seg-btn ${sliceMode === 'all' ? 'active' : ''}`}
                            onClick={() => handleSliceModeChange('all')}
                          >
                            {isEn ? 'Full' : '全景'}
                          </button>
                          <button
                            class={`gd-seg-btn ${sliceMode === 'layer' ? 'active' : ''}`}
                            disabled={detail.layerYs.length === 0}
                            onClick={() => handleSliceModeChange('layer')}
                          >
                            {isEn ? 'Layer' : '单层'}
                          </button>
                        </div>
                      </div>
                    </div>

                    {/* layerYs Slider */}
                    {detail.layerYs.length > 0 && (
                      <div
                        style="display:flex;align-items:center;gap:8px;padding:7px 10px;background:var(--slot-bg);border:1px solid var(--border);border-radius:3px"
                      >
                        <span style="font-size:0.86rem;font-family:var(--mono);white-space:nowrap">
                          {sliceMode === 'layer' && selectedLayerY !== null
                            ? `Y = ${selectedLayerY}`
                            : isEn
                              ? `All (${detail.layerYs[0]}..${detail.layerYs[detail.layerYs.length - 1]})`
                              : `全层 (${detail.layerYs[0]}..${detail.layerYs[detail.layerYs.length - 1]})`}
                        </span>
                        <button
                          class="btn btn-xs"
                          style="font-size:0.85rem"
                          disabled={sliceMode === 'layer' && currentLayerIdx <= 0}
                          onClick={() => handleLayerIndexChange(sliceMode === 'all' ? 0 : currentLayerIdx - 1)}
                        >
                          −
                        </button>
                        <input
                          type="range"
                          min={0}
                          max={Math.max(0, detail.layerYs.length - 1)}
                          step={1}
                          value={currentLayerIdx}
                          style="flex:1"
                          onInput={(e) => handleLayerIndexChange(Number((e.target as HTMLInputElement).value))}
                        />
                        <button
                          class="btn btn-xs"
                          style="font-size:0.85rem"
                          disabled={sliceMode === 'layer' && currentLayerIdx >= detail.layerYs.length - 1}
                          onClick={() => handleLayerIndexChange(sliceMode === 'all' ? 0 : currentLayerIdx + 1)}
                        >
                          +
                        </button>
                      </div>
                    )}

                    <GtmbVoxelViewport
                      voxels={detail.voxels}
                      frame={detail.frame}
                      mode={previewMode}
                      isEn={isEn}
                      onFallback2d={() => setPreviewMode('2d')}
                    />

                    <div style="display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap;font-size:0.85rem">
                      <span class="muted">
                        {isEn
                          ? `Rendered ${detail.voxels.length} / ${formatExactCount(detail.voxelTotalInScope)} voxels`
                          : `当前显示 ${detail.voxels.length} / ${formatExactCount(detail.voxelTotalInScope)} 体素点`}
                        {detail.voxelSampled ? (isEn ? ' (sampled ≤ 4000)' : '（自动抽样 ≤ 4000）') : ''}
                      </span>
                      {detailLoading && <span class="badge b-info">{isEn ? 'Updating slice...' : '正在切层…'}</span>}
                    </div>
                  </div>

                  {/* Right: BOM Material Table & AE2 Stock Comparison */}
                  <div style="display:flex;flex-direction:column;gap:8px;min-width:0">
                    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap">
                      <strong style="font-size:0.94rem">
                        {isEn ? 'Material BOM & AE2 Stock' : 'BOM 料表与 AE2 库存对照'}
                      </strong>
                      <div style="display:flex;gap:6px;flex-wrap:wrap">
                        {detail.aeStockAvailable ? (
                          detail.bomSummary.shortageTypes > 0 ? (
                            <span class="gd-pill pill-err">
                              {isEn
                                ? `Missing ${detail.bomSummary.shortageTypes} types (${formatCompactCount(detail.bomSummary.totalShortage)})`
                                : `缺料 ${detail.bomSummary.shortageTypes} 种（共缺 ${formatCompactCount(detail.bomSummary.totalShortage)}）`}
                            </span>
                          ) : (
                            <span class="gd-pill pill-ok">
                              {isEn ? 'All Materials In Stock' : 'AE 库存充足'}
                            </span>
                          )
                        ) : (
                          <span class="badge">
                            {isEn ? 'AE2 Stock Unavailable' : '未连接 AE2 网络'}
                          </span>
                        )}
                      </div>
                    </div>

                    {/* BOM Action Toolbar */}
                    <div style="display:flex;gap:6px;align-items:center;flex-wrap:wrap">
                      <input
                        type="text"
                        value={bomQuery}
                        placeholder={isEn ? 'Filter materials...' : '筛选材料名称或 ID…'}
                        style="flex:1 1 150px;min-width:120px;font-size:0.86rem"
                        onInput={(e) => setBomQuery((e.target as HTMLInputElement).value)}
                      />
                      <label style="display:inline-flex;align-items:center;gap:4px;font-size:0.86rem;cursor:pointer">
                        <input
                          type="checkbox"
                          checked={onlyShortages}
                          disabled={!detail.aeStockAvailable}
                          onChange={(e) => setOnlyShortages((e.target as HTMLInputElement).checked)}
                        />
                        <span>{isEn ? 'Shortages Only' : '仅看缺料'}</span>
                      </label>
                      {onNavigate && (
                        <button
                          class="btn btn-xs accent"
                          style="font-size:0.85rem"
                          onClick={() => onNavigate('ordering', { craftableOnly: true })}
                        >
                          <Icon name="ordering" size={13} />
                          <span>{isEn ? 'AE Ordering' : '前往 AE 下单'}</span>
                        </button>
                      )}
                      {onNavigate && (
                        <button
                          class="btn btn-xs"
                          style="font-size:0.85rem"
                          onClick={() => onNavigate('planner')}
                        >
                          <Icon name="planner" size={13} />
                          <span>{isEn ? 'Planner' : '前往计划器'}</span>
                        </button>
                      )}
                      <button class="btn btn-xs" style="font-size:0.85rem" onClick={copyBomText}>
                        {isEn ? 'Copy BOM' : '复制清单'}
                      </button>
                    </div>

                    {/* BOM Table */}
                    <div class="gd-table-wrap" style="max-height:310px;overflow-y:auto">
                      <table style="width:100%;font-size:0.88rem">
                        <thead>
                          <tr>
                            <th style="text-align:left">{isEn ? 'Material' : '材料'}</th>
                            <th style="text-align:right">{isEn ? 'Required' : '需求'}</th>
                            <th style="text-align:right">{isEn ? 'AE Stock' : 'AE 库存'}</th>
                            <th style="text-align:center">{isEn ? 'Status' : '缺料状态'}</th>
                            {onNavigate && <th style="text-align:right">{isEn ? 'Action' : '快捷跳转'}</th>}
                          </tr>
                        </thead>
                        <tbody>
                          {displayedBom.length === 0 ? (
                            <tr>
                              <td colSpan={onNavigate ? 5 : 4} class="muted" style="text-align:center;padding:16px">
                                {detail.message || (isEn ? 'No BOM rows match current filter.' : '暂无符合条件的材料行。')}
                              </td>
                            </tr>
                          ) : (
                            displayedBom.map((row, idx) => {
                              const hasStock = row.stock >= 0;
                              const isShort = hasStock && row.shortage > 0;
                              return (
                                <tr key={`${row.itemKey || row.blockId}:${idx}`}>
                                  <td>
                                    <div style="display:flex;align-items:center;gap:7px">
                                      <span
                                        style={`width:9px;height:9px;border-radius:2px;background:${row.colorHex};flex-shrink:0`}
                                      />
                                      <GameIcon iconKey={row.iconKey} label={row.name} size={20} />
                                      <div style="min-width:0">
                                        <div style="font-weight:600;line-height:1.25">{row.name}</div>
                                        <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                                          {row.itemKey || row.blockId}
                                        </div>
                                      </div>
                                    </div>
                                  </td>
                                  <td style="text-align:right;font-family:var(--mono);font-weight:700">
                                    {formatExactCount(row.required)}
                                  </td>
                                  <td style="text-align:right;font-family:var(--mono)">
                                    {hasStock ? formatExactCount(row.stock) : '—'}
                                  </td>
                                  <td style="text-align:center">
                                    {!hasStock ? (
                                      <span class="badge">{isEn ? 'N/A' : '未对照'}</span>
                                    ) : isShort ? (
                                      <span class="gd-pill pill-err">
                                        {isEn ? `-${formatCompactCount(row.shortage)}` : `缺 ${formatCompactCount(row.shortage)}`}
                                      </span>
                                    ) : (
                                      <span class="gd-pill pill-ok">{isEn ? 'OK' : '充足'}</span>
                                    )}
                                  </td>
                                  {onNavigate && (
                                    <td style="text-align:right;white-space:nowrap">
                                      {isShort && (
                                        <button
                                          class={`btn btn-xs ${row.craftable ? 'accent' : ''}`}
                                          style="font-size:0.85rem"
                                          onClick={() =>
                                            onNavigate('ordering', { craftableOnly: row.craftable })
                                          }
                                        >
                                          {row.craftable
                                            ? isEn
                                              ? 'AE Order'
                                              : 'AE 下单'
                                            : isEn
                                              ? 'AE Check'
                                              : '查 AE'}
                                        </button>
                                      )}
                                    </td>
                                  )}
                                </tr>
                              );
                            })
                          )}
                        </tbody>
                      </table>
                    </div>
                  </div>
                </div>
              ) : null}
            </div>
          )}
        </div>
      )}

      {/* ==================== TAB 2: CONSTRUCTION, DEMOLITION & AE ORDERS ==================== */}
      {tab === 'jobs' && (
        <div style="display:flex;flex-direction:column;gap:12px">
          <div class="gd-kpi-grid gd-kpi-4">
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Placement Sessions' : '施工 / 投影会话'}</div>
              <div class="gd-kpi-val">{placementJobs.length}</div>
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `${placementJobs.filter((j) => j.active).length} actively placing`
                  : `进行中 ${placementJobs.filter((j) => j.active).length} 项`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Demolition Jobs' : '拆除任务'}</div>
              <div class="gd-kpi-val">{demolitionJobs.length}</div>
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `${demolitionJobs.reduce((a, b) => a + b.removed, 0)} blocks removed`
                  : `累计拆除 ${formatCompactCount(demolitionJobs.reduce((a, b) => a + b.removed, 0))} 格`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'GTMB AE Orders' : '蓝图 AE 缺料订单'}</div>
              <div class="gd-kpi-val">{aeOrders.length}</div>
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `${aeOrders.filter((o) => o.active).length} active`
                  : `进行中 ${aeOrders.filter((o) => o.active).length} 单`}
              </div>
            </div>
            <div class="gd-kpi-card">
              <div class="gd-kpi-label">{isEn ? 'Library Transfers' : '蓝图库传输队列'}</div>
              <div class="gd-kpi-val" style="font-size:1.18rem">
                ↑ {asNum(transferStats.activeUploads, 0)} · ↓ {asNum(transferStats.activeDownloads, 0)}
              </div>
              <div class="muted" style="font-size:0.85rem">
                {jobsLoading ? (isEn ? 'Refreshing...' : '刷新中…') : isEn ? 'Auto-refresh 4s' : '每 4 秒自动刷新'}
              </div>
            </div>
          </div>

          {/* Placement Jobs Table */}
          <div class="card" style="padding:12px">
            <div class="gd-section-sub">{isEn ? 'Active Placement & Projection Jobs' : '实时施工与投影任务'}</div>
            <div class="gd-table-wrap">
              <table style="width:100%;font-size:0.88rem">
                <thead>
                  <tr>
                    <th style="text-align:left">{isEn ? 'Player' : '玩家'}</th>
                    <th style="text-align:left">{isEn ? 'Phase / Job' : '阶段 / 任务'}</th>
                    <th style="text-align:left">{isEn ? 'Location' : '坐标'}</th>
                    <th style="text-align:right">{isEn ? 'Progress' : '进度'}</th>
                    <th style="text-align:left">{isEn ? 'Cell Diagnostics' : '方块状态与缺料'}</th>
                  </tr>
                </thead>
                <tbody>
                  {placementJobs.length === 0 ? (
                    <tr>
                      <td colSpan={5} class="muted" style="text-align:center;padding:16px">
                        {isEn ? 'No active GTMB placement sessions.' : '当前无进行中的喵蓝图施工或投影任务。'}
                      </td>
                    </tr>
                  ) : (
                    placementJobs.map((job, idx) => (
                      <tr key={`${job.player}:${job.sessionId}:${idx}`}>
                        <td>
                          <strong>{job.player}</strong>
                        </td>
                        <td>
                          <span class={`gd-pill ${job.active ? 'pill-ok' : 'pill-warn'}`}>
                            {job.phase || (job.active ? 'placing' : 'preview')}
                          </span>
                          {job.jobId > 0 && <span class="badge" style="margin-left:5px">#{job.jobId}</span>}
                        </td>
                        <td style="font-family:var(--mono)">
                          DIM {job.dim} ({job.x}, {job.y}, {job.z})
                        </td>
                        <td style="text-align:right;font-family:var(--mono)">
                          {job.completed} / {job.total} ({job.progressPct.toFixed(1)}%)
                        </td>
                        <td>
                          <div style="display:flex;gap:5px;flex-wrap:wrap">
                            {job.missingCells > 0 && (
                              <span class="gd-pill pill-err">
                                {isEn ? `Missing ${job.missingCells}` : `缺料 ${job.missingCells}`}
                              </span>
                            )}
                            {job.protectedCells > 0 && (
                              <span class="gd-pill pill-warn">
                                {isEn ? `Protected ${job.protectedCells}` : `受保护 ${job.protectedCells}`}
                              </span>
                            )}
                            {job.skippedCells > 0 && (
                              <span class="badge">
                                {isEn ? `Skipped ${job.skippedCells}` : `跳过 ${job.skippedCells}`}
                              </span>
                            )}
                            {job.resourceMissing && (
                              <span class="muted" style="font-size:0.85rem">{job.resourceMissing}</span>
                            )}
                            {job.missingCells === 0 && job.protectedCells === 0 && !job.resourceMissing && (
                              <span class="muted">—</span>
                            )}
                          </div>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          </div>

          {/* Demolition Jobs Table */}
          <div class="card" style="padding:12px">
            <div class="gd-section-sub">{isEn ? 'Active Demolition Jobs' : '区域拆除任务'}</div>
            <div class="gd-table-wrap">
              <table style="width:100%;font-size:0.88rem">
                <thead>
                  <tr>
                    <th style="text-align:left">{isEn ? 'Player' : '玩家'}</th>
                    <th style="text-align:left">{isEn ? 'Cursor Position' : '当前拆除游标'}</th>
                    <th style="text-align:right">{isEn ? 'Removed' : '已拆除'}</th>
                    <th style="text-align:right">{isEn ? 'Protected' : '跳过保护'}</th>
                    <th style="text-align:center">{isEn ? 'State' : '状态'}</th>
                  </tr>
                </thead>
                <tbody>
                  {demolitionJobs.length === 0 ? (
                    <tr>
                      <td colSpan={5} class="muted" style="text-align:center;padding:16px">
                        {isEn ? 'No active GTMB demolition jobs.' : '当前无进行中的区域拆除任务。'}
                      </td>
                    </tr>
                  ) : (
                    demolitionJobs.map((job, idx) => (
                      <tr key={`${job.player}:${idx}`}>
                        <td><strong>{job.player}</strong></td>
                        <td style="font-family:var(--mono)">DIM {job.dim} ({job.x}, {job.y}, {job.z})</td>
                        <td style="text-align:right;font-family:var(--mono)">{formatExactCount(job.removed)}</td>
                        <td style="text-align:right;font-family:var(--mono)">{formatExactCount(job.protectedCount)}</td>
                        <td style="text-align:center">
                          <span class={`gd-pill ${job.done ? 'pill-ok' : 'pill-warn'}`}>
                            {job.done ? (isEn ? 'Done' : '完成') : isEn ? 'Running' : '拆除中'}
                          </span>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          </div>

          {/* AE Crafting Orders Table */}
          <div class="card" style="padding:12px">
            <div class="gd-section-sub">{isEn ? 'GTMB AE2 Shortage Crafting Orders' : '蓝图 AE2 缺料合成订单'}</div>
            <div class="gd-table-wrap">
              <table style="width:100%;font-size:0.88rem">
                <thead>
                  <tr>
                    <th style="text-align:left">{isEn ? 'Player / Order' : '玩家 / 订单号'}</th>
                    <th style="text-align:left">{isEn ? 'State' : '状态'}</th>
                    <th style="text-align:right">{isEn ? 'Progress' : '完成进度'}</th>
                    <th style="text-align:left">{isEn ? 'Items' : '涉及物品'}</th>
                  </tr>
                </thead>
                <tbody>
                  {aeOrders.length === 0 ? (
                    <tr>
                      <td colSpan={4} class="muted" style="text-align:center;padding:16px">
                        {isEn ? 'No active GTMB AE crafting orders.' : '当前无活跃的蓝图 AE 缺料下单任务。'}
                      </td>
                    </tr>
                  ) : (
                    aeOrders.map((ord, idx) => (
                      <tr key={`${ord.id}:${idx}`}>
                        <td>
                          <strong>{ord.player}</strong>
                          <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">{ord.id || '—'}</div>
                        </td>
                        <td>
                          <span class={`gd-pill ${ord.uncertainDelivery ? 'pill-err' : ord.active ? 'pill-ok' : 'pill-warn'}`}>
                            {ord.state || (ord.active ? 'active' : 'finished')}
                          </span>
                          {ord.status && <div class="muted" style="font-size:0.85rem">{ord.status}</div>}
                        </td>
                        <td style="text-align:right;font-family:var(--mono)">
                          {ord.done} / {ord.total} ({ord.progressPct.toFixed(1)}%)
                          <div class="muted" style="font-size:0.85rem">
                            {isEn ? `Recv ${ord.received} · Wait ${ord.waiting}` : `已收 ${ord.received} · 等待 ${ord.waiting}`}
                          </div>
                        </td>
                        <td>
                          <div style="display:flex;gap:4px;flex-wrap:wrap">
                            {ord.requestLabels.slice(0, 5).map((lbl, i) => (
                              <span key={i} class="badge">{lbl}</span>
                            ))}
                            {ord.requestCount > 5 && (
                              <span class="badge">+{ord.requestCount - 5}</span>
                            )}
                          </div>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>
          </div>

          {/* Runtime Metrics Strip */}
          {Object.keys(asRec(runtimeMetrics.snapshot)).length > 0 && (
            <div class="card" style="padding:12px">
              <div class="gd-section-sub">
                {isEn ? 'GTMB Runtime Metrics Snapshot' : 'GTMB 运行时指标快照'}
                <span class="badge" style="margin-left:8px">
                  {asBool(runtimeMetrics.enabled, false) ? 'ENABLED' : 'IDLE'}
                </span>
              </div>
              <div style="display:grid;grid-template-columns:repeat(auto-fill, minmax(190px, 1fr));gap:8px">
                {Object.entries(asRec(runtimeMetrics.snapshot))
                  .slice(0, 12)
                  .map(([k, v]) => (
                    <div key={k} class="gd-kpi-mini">
                      <div class="gd-kpi-label">{k}</div>
                      <div style="font-family:var(--mono);font-weight:700;font-size:0.92rem;overflow:hidden;text-overflow:ellipsis">
                        {typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v)}
                      </div>
                    </div>
                  ))}
              </div>
            </div>
          )}
        </div>
      )}

      {/* ==================== TAB 3: LIBRARY CONFIG & CRASH RECOVERY (OP) ==================== */}
      {tab === 'config' && (
        <div style="display:flex;flex-direction:column;gap:12px">
          {/* Bandwidth & Quota Form */}
          <div class="card" style="padding:14px">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin-bottom:10px">
              <div>
                <div class="gd-section-sub" style="margin-bottom:2px">
                  {isEn ? 'Server Blueprint Library Rate Limits & Quota' : '服务器蓝图库限速与配额配置'}
                </div>
                <div class="muted" style="font-size:0.86rem">
                  {isEn
                    ? 'Maps directly to /gtmblibrary set <uploadKiB> <downloadKiB> <quota> and config/gtmb/server-blueprint-library.cfg.'
                    : '等价于服务端命令 /gtmblibrary set <uploadKiB> <downloadKiB> <quota>，同步写入 server-blueprint-library.cfg 并记入审计日志。'}
                </div>
              </div>
              <span class={`gd-pill ${canOpWrite ? 'pill-ok' : 'pill-warn'}`}>
                {canOpWrite
                  ? isEn
                    ? 'OP Write Enabled'
                    : 'OP 可写'
                  : isEn
                    ? 'Read-Only (OP Required)'
                    : '只读（需 OP 权限）'}
              </span>
            </div>

            <div style="display:grid;grid-template-columns:repeat(auto-fit, minmax(200px, 1fr));gap:10px;margin-bottom:12px">
              <label style="display:flex;flex-direction:column;gap:4px;font-size:0.88rem">
                <span class="muted">{isEn ? 'Global Upload Limit (1–1024 KiB/s)' : '全局上传限速 (1–1024 KiB/s)'}</span>
                <input
                  type="number"
                  min={1}
                  max={1024}
                  value={cfgUpload}
                  disabled={!canOpWrite || cfgSaving}
                  onInput={(e) => setCfgUpload(Number((e.target as HTMLInputElement).value))}
                />
              </label>
              <label style="display:flex;flex-direction:column;gap:4px;font-size:0.88rem">
                <span class="muted">{isEn ? 'Global Download Limit (1–1024 KiB/s)' : '全局下载限速 (1–1024 KiB/s)'}</span>
                <input
                  type="number"
                  min={1}
                  max={1024}
                  value={cfgDownload}
                  disabled={!canOpWrite || cfgSaving}
                  onInput={(e) => setCfgDownload(Number((e.target as HTMLInputElement).value))}
                />
              </label>
              <label style="display:flex;flex-direction:column;gap:4px;font-size:0.88rem">
                <span class="muted">{isEn ? 'Max Public Uploads / Player (1–1000)' : '单人公库上传配额 (1–1000)'}</span>
                <input
                  type="number"
                  min={1}
                  max={1000}
                  value={cfgQuota}
                  disabled={!canOpWrite || cfgSaving}
                  onInput={(e) => setCfgQuota(Number((e.target as HTMLInputElement).value))}
                />
              </label>
            </div>

            <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap">
              <div class="muted" style="font-size:0.85rem">
                {isEn
                  ? `Source: ${config.source} · Revision: ${config.revision} · Private Cache Slots: ${config.privateNativeCacheSlots}`
                  : `配置来源：${config.source} · 修订号：${config.revision} · 私有原生缓存槽位：${config.privateNativeCacheSlots}`}
              </div>
              <button
                class="btn accent"
                style="font-size:0.9rem"
                disabled={!canOpWrite || cfgSaving}
                onClick={() => void saveLibraryConfig()}
              >
                {cfgSaving
                  ? isEn
                    ? 'Saving...'
                    : '正在应用…'
                  : isEn
                    ? 'Apply Limits (/gtmblibrary set)'
                    : '应用限速与配额'}
              </button>
            </div>

            {cfgOutputLines.length > 0 && (
              <pre
                style="margin-top:10px;padding:8px 10px;background:var(--slot-bg);border:1px solid var(--border);border-radius:3px;font-size:0.85rem;white-space:pre-wrap"
              >
                {cfgOutputLines.join('\n')}
              </pre>
            )}
          </div>

          {/* Crash-Recovery Journal Receipts (OP-only) */}
          <div class="card" style="padding:14px">
            <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;margin-bottom:10px">
              <div>
                <div class="gd-section-sub" style="margin-bottom:2px">
                  {isEn ? 'Crash-Recovery Construction Receipts (OP)' : '崩服施工恢复凭证 (gtmbConstructionRecovery · OP)'}
                </div>
                <div class="muted" style="font-size:0.86rem">
                  {isEn
                    ? 'Inspects PlayerPersisted NBT and world gtmb-construction-recovery/ files for interrupted builds.'
                    : '扫描在线玩家 PlayerPersisted NBT 与存档 gtmb-construction-recovery/ 目录中的待恢复凭证。'}
                </div>
              </div>
              {isOp && !isGuest && (
                <button
                  class="btn btn-xs"
                  style="font-size:0.86rem"
                  disabled={recoveryLoading}
                  onClick={() => void fetchRecovery()}
                >
                  <Icon name="refresh" size={13} />
                  <span>{isEn ? 'Rescan Receipts' : '重新扫描凭证'}</span>
                </button>
              )}
            </div>

            {!isOp || isGuest ? (
              <div class="muted" style="padding:18px;text-align:center;font-size:0.9rem">
                {isEn
                  ? 'Operator permissions are required to inspect crash-recovery journal receipts.'
                  : '仅 OP 管理员可查看崩服恢复日志与施工回滚凭证。'}
              </div>
            ) : (
              <>
                {recoveryDir && (
                  <div class="muted" style="font-size:0.85rem;font-family:var(--mono);margin-bottom:8px">
                    {isEn ? 'Recovery Dir:' : '凭证目录：'} {recoveryDir}
                  </div>
                )}
                <div class="gd-table-wrap">
                  <table style="width:100%;font-size:0.88rem">
                    <thead>
                      <tr>
                        <th style="text-align:left">{isEn ? 'Player' : '玩家'}</th>
                        <th style="text-align:left">{isEn ? 'Source / File' : '来源 / 文件'}</th>
                        <th style="text-align:left">{isEn ? 'Receipt / Phase' : '凭证 / 阶段'}</th>
                        <th style="text-align:left">{isEn ? 'Coordinates' : '坐标'}</th>
                        <th style="text-align:right">{isEn ? 'Items / Size' : '物品数 / 体积'}</th>
                        <th style="text-align:left">{isEn ? 'Diagnostics' : '异常原因 / 备注'}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {recoveryReceipts.length === 0 ? (
                        <tr>
                          <td colSpan={6} class="muted" style="text-align:center;padding:18px">
                            {recoveryLoading
                              ? isEn
                                ? 'Scanning recovery receipts...'
                                : '正在扫描崩服恢复凭证…'
                              : isEn
                                ? 'No pending crash-recovery receipts found. Server construction journal is clean.'
                                : '未发现待处理的崩服恢复凭证，施工日志状态健康。'}
                          </td>
                        </tr>
                      ) : (
                        recoveryReceipts.map((r, idx) => (
                          <tr key={`${r.source}:${r.playerUuid}:${r.id}:${idx}`}>
                            <td>
                              <strong>{r.player || '—'}</strong>
                              {r.online && <span class="badge b-ok" style="margin-left:5px">{isEn ? 'Online' : '在线'}</span>}
                            </td>
                            <td>
                              <span class="badge">{r.source === 'player_nbt' ? 'Player NBT' : 'Disk File'}</span>
                              {r.fileName && (
                                <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">{r.fileName}</div>
                              )}
                            </td>
                            <td>
                              <span class={`gd-pill ${r.settled ? 'pill-ok' : 'pill-warn'}`}>
                                {r.phase}
                              </span>
                              <div class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                                {r.id || '—'} {r.revision > 0 ? `#${r.revision}` : ''}
                              </div>
                            </td>
                            <td style="font-family:var(--mono)">
                              DIM {r.dim} ({r.x}, {r.y}, {r.z})
                            </td>
                            <td style="text-align:right;font-family:var(--mono)">
                              {r.itemCount} {isEn ? 'stacks' : '组'}
                              {r.fileSizeBytes > 0 && (
                                <div class="muted" style="font-size:0.85rem">
                                  {formatBytes(r.fileSizeBytes)} · {formatDateTime(r.lastModifiedMs)}
                                </div>
                              )}
                            </td>
                            <td>
                              {r.failure ? (
                                <span class="gd-pill pill-err">{r.failure}</span>
                              ) : r.scopeUncertainReason ? (
                                <span class="gd-pill pill-warn">{r.scopeUncertainReason}</span>
                              ) : (
                                <span class="muted">—</span>
                              )}
                            </td>
                          </tr>
                        ))
                      )}
                    </tbody>
                  </table>
                </div>
              </>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
