import * as THREE from 'three';
import {
  CAT_AE,
  CAT_BUILDING,
  CAT_FLUID,
  CAT_MACHINE,
  CAT_MULTIBLOCK,
  CAT_NODE,
  CAT_PIPE,
  CAT_TERRAIN,
  RtsAnchorInfo,
  RtsEntityMarker,
  RtsMachineOverlay,
  RtsMarkerInfo,
  RtsPaletteEntry,
  UnloadedChunkInfo
} from './RtsBinaryDecoder';
import { RtsTextureAtlas } from './RtsTextureAtlas';

export type VisualMode = 'textures' | 'tactical';
export type CameraMode = 'ortho' | 'perspective';

export interface RtsDroneOverlay {
  droneId: string;
  vehicleClass?: string;
  name: string;
  tier: number;
  dim: number;
  x: number;
  y: number;
  z: number;
  targetX: number;
  targetY: number;
  targetZ: number;
  yaw?: number;
  mode: string;
  loaded: boolean;
  radius: number;
}

export interface LayerFilter {
  terrain: boolean;
  building: boolean;
  machine: boolean;
  pipe: boolean;
  ae: boolean;
  fluid: boolean;
  entities: boolean;
  unloaded: boolean;
  mobileRings: boolean;
  markers: boolean;
}

export interface MinimapSnapshot {
  originX: number;
  originZ: number;
  radius: number;
  targetRelX: number;
  targetRelZ: number;
  yaw: number;
  viewHalfSpan: number;
  /** Topmost surface color per world column inside loaded chunks: Map<"wx,wz", { y: number; rgb: number }> */
  topColumns: Map<string, { y: number; rgb: number }>;
  machines: RtsMachineOverlay[];
  entities: RtsEntityMarker[];
  markers: RtsMarkerInfo[];
  mobileAnchors: RtsAnchorInfo[];
}

export interface BoxSelectRect {
  x1: number;
  y1: number;
  x2: number;
  y2: number;
}

export interface RtsRendererCallbacks {
  onBlockPick: (wx: number, wy: number, wz: number, shiftKey: boolean, isDoubleClick: boolean) => void;
  onBoxSelect: (machinesInBox: Array<{ x: number; y: number; z: number }>, shiftKey: boolean) => void;
  onRightClickContext: (clientX: number, clientY: number, hitWorld: { x: number; y: number; z: number } | null) => void;
  onBoxDragChange?: (rect: BoxSelectRect | null) => void;
  onCameraMoved?: (relX: number, relZ: number, yaw: number, halfSpan: number) => void;
  onTopColumnsUpdated?: (cols: Map<string, { y: number; rgb: number }>) => void;
  onContextLost: (lost: boolean) => void;
  onStats?: (stats: { chunks: number; visibleVoxels: number; fps: number; loadedTextures: number }) => void;
}

interface ChunkMeshRecord {
  cx: number;
  cz: number;
  rev: number;
  rawVoxels: Uint8Array;
  opaqueMesh: THREE.InstancedMesh | null;
  opaqueCoords: Int32Array;
  transMesh: THREE.InstancedMesh | null;
  transCoords: Int32Array;
  bounds: THREE.Box3;
}

const GT_TINT_RGB = [
  0x1e1e24, 0xc0392b, 0x27ae60, 0x795548,
  0x2980b9, 0x8e44ad, 0x00acc1, 0xb0bec5,
  0x546e7a, 0xec407a, 0x8bc34a, 0xfbc02d,
  0x4fc3f7, 0xab47bc, 0xfb8c00, 0xeceff1
];

const STATUS_COLORS: Record<number, number> = {
  0: 0x38bdf8, // idle
  1: 0x22c55e, // running
  2: 0xf59e0b, // warning
  3: 0xef4444, // error
  4: 0x64748b, // disabled
  5: 0x94a3b8  // pipe
};

/**
 * RTS-2 Three.js 3D Tactical Sandbox Renderer:
 * - Dual visual mode (instant 0ms GLSL uniform switch):
 *   1) Real client-synced 48x16 Minecraft block face texture atlas (NearestFilter pixel-art)
 *   2) Industrial Tactical schematic mode with crisp procedural voxel outlines + glowing status halos
 * - Dual camera: 45-deg Orthographic RTS camera (Reign of Nether style) <-> Free Perspective camera
 * - Classic RTS controls: Left-click select / Left-drag 2D->3D box select / Double-click select same type /
 *   Middle-drag or Space+Left-drag or WASD pan / Right-drag orbit / Right-click context command menu
 * - Multi-machine selection wireframes + persistent 3D tactical markers & planning zones
 * - Guaranteed zero WebGL/listener leaks on dispose()
 */
export class RtsSceneRenderer {
  private readonly container: HTMLElement;
  private readonly cb: RtsRendererCallbacks;

  private readonly renderer: THREE.WebGLRenderer;
  private readonly scene: THREE.Scene;
  private readonly perspCam: THREE.PerspectiveCamera;
  private readonly orthoCam: THREE.OrthographicCamera;
  private cameraMode: CameraMode = 'ortho';
  private visualMode: VisualMode = 'textures';
  private readonly raycaster = new THREE.Raycaster();

  private readonly atlas: RtsTextureAtlas;
  private readonly sharedBoxGeo: THREE.BoxGeometry;
  private readonly sharedOpaqueMat: THREE.MeshLambertMaterial;
  private readonly sharedTransMat: THREE.MeshLambertMaterial;
  private readonly shaderUniforms = {
    uAtlasMap: { value: null as THREE.Texture | null },
    uAtlasCols: { value: 64.0 },
    uUseTextures: { value: 1.0 }
  };

  private readonly haloGeo: THREE.EdgesGeometry;
  private readonly selectionGeo: THREE.EdgesGeometry;
  private readonly selectionMat: THREE.LineBasicMaterial;
  private readonly multiSelectMat: THREE.LineBasicMaterial;
  private readonly selectionMesh: THREE.LineSegments;

  // Scene groups
  private readonly voxelGroup = new THREE.Group();
  private readonly sliceGroup = new THREE.Group();
  private readonly haloGroup = new THREE.Group();
  private readonly multiSelectGroup = new THREE.Group();
  private readonly entityGroup = new THREE.Group();
  private readonly unloadedGroup = new THREE.Group();
  private readonly ringGroup = new THREE.Group();
  private readonly markerGroup = new THREE.Group();
  private readonly droneGroup = new THREE.Group();

  private readonly chunks = new Map<string, ChunkMeshRecord>();
  private readonly sliceChunks = new Map<string, ChunkMeshRecord>();
  private readonly topColumns = new Map<string, { y: number; rgb: number }>();
  private activeSliceSeq = 0;

  private palette = new Map<number, RtsPaletteEntry>();
  private latestMachines: RtsMachineOverlay[] = [];
  private overlayAnchors: RtsAnchorInfo[] = [];
  private markers: RtsMarkerInfo[] = [];

  private originX = 0;
  private originY = 64;
  private originZ = 0;
  private primaryRadius = 16;
  private primaryDim = 0;

  private yMin = 0;
  private yMax = 255;
  private layers: LayerFilter = {
    terrain: true,
    building: true,
    machine: true,
    pipe: true,
    ae: true,
    fluid: true,
    entities: true,
    unloaded: true,
    mobileRings: true,
    markers: true
  };

  // RTS Camera spherical state around ground target
  private target = new THREE.Vector3(0, 0, 0);
  private yaw = Math.PI / 4;
  private pitch = 0.78; // ~45 deg classic RTS angle
  private distance = 44;

  // Input state
  private draggingMode: 'none' | 'pan' | 'orbit' | 'box' = 'none';
  private pointerDownX = 0;
  private pointerDownY = 0;
  private lastPointerX = 0;
  private lastPointerY = 0;
  private pointerMoved = false;
  private lastLeftClickTs = 0;
  private lastLeftClickPos: [number, number, number] | null = null;
  private readonly keysDown = new Set<string>();
  private cameraKeysEnabled = true;

  private rafId = 0;
  private resizeRafId = 0;
  private disposed = false;
  private contextLost = false;
  private resizeObserver: ResizeObserver | null = null;
  private lastFrameTs = performance.now();
  private fpsFrames = 0;
  private fpsWindowStart = performance.now();
  private lastFps = 60;

  private readonly dummyMatrix = new THREE.Matrix4();
  private readonly dummyColor = new THREE.Color();
  private readonly projVec = new THREE.Vector3();

  constructor(container: HTMLElement, cb: RtsRendererCallbacks) {
    this.container = container;
    this.cb = cb;

    this.scene = new THREE.Scene();
    this.scene.background = new THREE.Color(0x09101c);

    const w = Math.max(320, container.clientWidth);
    const h = Math.max(240, container.clientHeight);
    const aspect = w / h;
    this.perspCam = new THREE.PerspectiveCamera(44, aspect, 0.5, 900);
    this.orthoCam = new THREE.OrthographicCamera(-20 * aspect, 20 * aspect, 20, -20, -400, 900);

    this.renderer = new THREE.WebGLRenderer({ antialias: true, powerPreference: 'high-performance' });
    this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    this.renderer.setSize(w, h, false);
    this.renderer.domElement.style.width = '100%';
    this.renderer.domElement.style.height = '100%';
    this.renderer.domElement.style.display = 'block';
    this.container.appendChild(this.renderer.domElement);

    // Balanced daylight-industrial lighting
    const hemi = new THREE.HemisphereLight(0xeef6ff, 0x26344a, 0.92);
    this.scene.add(hemi);
    const dir = new THREE.DirectionalLight(0xffffff, 0.72);
    dir.position.set(50, 95, 40);
    this.scene.add(dir);
    const fill = new THREE.DirectionalLight(0x60a5fa, 0.25);
    fill.position.set(-45, 35, -55);
    this.scene.add(fill);

    this.atlas = new RtsTextureAtlas(() => {
      if (!this.disposed) {
        this.rebuildAllChunkMeshes();
      }
    });
    this.shaderUniforms.uAtlasMap.value = this.atlas.texture;
    this.shaderUniforms.uAtlasCols.value = this.atlas.gridCols;

    this.sharedBoxGeo = new THREE.BoxGeometry(1, 1, 1);
    this.sharedOpaqueMat = this.createDualModeMaterial(false);
    this.sharedTransMat = this.createDualModeMaterial(true);

    const haloBox = new THREE.BoxGeometry(1.12, 1.12, 1.12);
    this.haloGeo = new THREE.EdgesGeometry(haloBox);
    haloBox.dispose();

    const selBox = new THREE.BoxGeometry(1.07, 1.07, 1.07);
    this.selectionGeo = new THREE.EdgesGeometry(selBox);
    selBox.dispose();
    this.selectionMat = new THREE.LineBasicMaterial({ color: 0x22d3ee });
    this.multiSelectMat = new THREE.LineBasicMaterial({ color: 0x34d399 });
    this.selectionMesh = new THREE.LineSegments(this.selectionGeo, this.selectionMat);
    this.selectionMesh.visible = false;

    this.scene.add(this.voxelGroup);
    this.scene.add(this.sliceGroup);
    this.scene.add(this.haloGroup);
    this.scene.add(this.multiSelectGroup);
    this.scene.add(this.entityGroup);
    this.scene.add(this.unloadedGroup);
    this.scene.add(this.ringGroup);
    this.scene.add(this.markerGroup);
    this.scene.add(this.droneGroup);
    this.scene.add(this.selectionMesh);

    this.updateCameraTransform();
    this.bindEvents();
    this.scheduleLoop();
  }

  private createDualModeMaterial(translucent: boolean): THREE.MeshLambertMaterial {
    const mat = new THREE.MeshLambertMaterial({
      color: 0xffffff,
      transparent: translucent,
      opacity: translucent ? 0.56 : 1.0,
      depthWrite: !translucent
    });
    mat.onBeforeCompile = (shader) => {
      shader.uniforms.uAtlasMap = this.shaderUniforms.uAtlasMap;
      shader.uniforms.uAtlasCols = this.shaderUniforms.uAtlasCols;
      shader.uniforms.uUseTextures = this.shaderUniforms.uUseTextures;

      shader.vertexShader = shader.vertexShader
        .replace(
          '#include <common>',
          `#include <common>
          attribute vec3 aTileSlots;
          varying vec2 vAtlasUv;
          varying vec2 vFaceUv;
          varying float vHasTex;
          uniform float uAtlasCols;`
        )
        .replace(
          '#include <begin_vertex>',
          `#include <begin_vertex>
          float slotIdx = normal.y > 0.5 ? aTileSlots.x : (normal.y < -0.5 ? aTileSlots.z : aTileSlots.y);
          vHasTex = step(0.5, slotIdx);
          vFaceUv = uv;
          float col = mod(slotIdx, uAtlasCols);
          float row = floor(slotIdx / uAtlasCols);
          vec2 tileOrigin = vec2(col, row) / uAtlasCols;
          vec2 tileSpan = vec2(1.0 / uAtlasCols);
          vec2 localUv = vec2(uv.x, 1.0 - uv.y);
          vAtlasUv = tileOrigin + (0.04 + 0.92 * localUv) * tileSpan;`
        );

      shader.fragmentShader = shader.fragmentShader
        .replace(
          '#include <common>',
          `#include <common>
          uniform sampler2D uAtlasMap;
          uniform float uUseTextures;
          varying vec2 vAtlasUv;
          varying vec2 vFaceUv;
          varying float vHasTex;`
        )
        .replace(
          '#include <color_fragment>',
          `#include <color_fragment>
          float useTex = uUseTextures * vHasTex;
          vec4 texCol = texture2D(uAtlasMap, vAtlasUv);
          if (useTex > 0.5 && texCol.a > 0.05) {
            diffuseColor.rgb = texCol.rgb;
          } else {
            // Industrial tactical mode: crisp subtle voxel edge wireframe bevel
            float edge = max(
              1.0 - smoothstep(0.0, 0.065, min(vFaceUv.x, 1.0 - vFaceUv.x)),
              1.0 - smoothstep(0.0, 0.065, min(vFaceUv.y, 1.0 - vFaceUv.y))
            );
            diffuseColor.rgb = mix(diffuseColor.rgb, diffuseColor.rgb * 0.58 + vec3(0.06, 0.14, 0.20), edge * 0.65);
          }`
        );
    };
    mat.customProgramCacheKey = () => (translucent ? 'rts-dual-trans-v2' : 'rts-dual-opaque-v2');
    return mat;
  }

  private get activeCamera(): THREE.Camera {
    return this.cameraMode === 'ortho' ? this.orthoCam : this.perspCam;
  }

  public setVisualMode(mode: VisualMode): void {
    this.visualMode = mode;
    this.shaderUniforms.uUseTextures.value = mode === 'textures' ? 1.0 : 0.0;
    if (mode === 'textures' && this.palette.size > 0) {
      this.atlas.ensurePalette(this.palette);
    }
  }

  public setCameraMode(mode: CameraMode): void {
    this.cameraMode = mode;
    this.updateCameraTransform();
  }

  public setCameraKeysEnabled(enabled: boolean): void {
    this.cameraKeysEnabled = enabled;
    if (!enabled) {
      this.keysDown.clear();
    }
  }

  public setRenderQuality(quality: string): void {
    if (this.disposed) return;
    const dpr = window.devicePixelRatio || 1;
    if (quality === 'low') this.renderer.setPixelRatio(Math.min(dpr, 1));
    else if (quality === 'high') this.renderer.setPixelRatio(Math.min(dpr, 2));
    else this.renderer.setPixelRatio(Math.min(dpr, 1.5));
    this.handleResize();
  }

  public setAnchorOrigin(dim: number, x: number, y: number, z: number, effectiveRadius: number): void {
    const moved = dim !== this.primaryDim || x !== this.originX || y !== this.originY || z !== this.originZ;
    this.primaryDim = dim;
    this.originX = x;
    this.originY = y;
    this.originZ = z;
    this.primaryRadius = Math.max(1, effectiveRadius);
    if (moved) {
      this.clearAllWorldMeshes();
      this.resetCamera();
    }
    this.rebuildPrimaryRing();
    this.rebuildMarkers();
  }

  public clearAllWorldMeshes(): void {
    this.chunks.forEach((rec) => this.disposeChunkRecord(rec, this.voxelGroup));
    this.chunks.clear();
    this.topColumns.clear();
    this.latestMachines = [];
    this.clearSliceOverlay();
    this.clearGroup(this.haloGroup, true);
    this.clearGroup(this.multiSelectGroup, true);
    this.clearGroup(this.entityGroup, true);
    this.clearGroup(this.unloadedGroup, true);
    this.clearGroup(this.droneGroup, true);
    this.selectionMesh.visible = false;
  }

  public clearSliceOverlay(): void {
    this.sliceChunks.forEach((rec) => this.disposeChunkRecord(rec, this.sliceGroup));
    this.sliceChunks.clear();
    this.activeSliceSeq = 0;
  }

  public resetCamera(): void {
    this.target.set(0, 0, 0);
    this.yaw = Math.PI / 4;
    this.pitch = 0.78;
    this.distance = Math.max(24, Math.min(130, this.primaryRadius * 1.75));
    this.updateCameraTransform();
  }

  public setTopDownView(): void {
    this.pitch = 1.48;
    this.updateCameraTransform();
  }

  public panToRelative(relX: number, relZ: number): void {
    const maxPan = Math.max(32, this.primaryRadius + 24);
    this.target.x = Math.max(-maxPan, Math.min(maxPan, relX));
    this.target.z = Math.max(-maxPan, Math.min(maxPan, relZ));
    this.updateCameraTransform();
  }

  public focusWorldBlock(wx: number, wy: number, wz: number): void {
    this.target.set(wx - this.originX + 0.5, wy - this.originY + 0.5, wz - this.originZ + 0.5);
    this.distance = Math.min(this.distance, 26);
    this.setSelectedBlock(wx, wy, wz);
    this.updateCameraTransform();
  }

  public setSelectedBlock(wx: number, wy: number, wz: number): void {
    this.selectionMesh.position.set(wx - this.originX + 0.5, wy - this.originY + 0.5, wz - this.originZ + 0.5);
    this.selectionMesh.visible = true;
  }

  public setMultiSelectedBlocks(coords: Array<{ x: number; y: number; z: number }>): void {
    if (this.disposed) return;
    this.clearGroup(this.multiSelectGroup, false);
    for (const c of coords) {
      const seg = new THREE.LineSegments(this.selectionGeo, this.multiSelectMat);
      seg.position.set(c.x - this.originX + 0.5, c.y - this.originY + 0.5, c.z - this.originZ + 0.5);
      this.multiSelectGroup.add(seg);
    }
  }

  public setPalette(palette: Map<number, RtsPaletteEntry>): void {
    this.palette = palette;
    if (this.visualMode === 'textures') {
      this.atlas.ensurePalette(palette);
    }
    this.rebuildAllChunkMeshes();
  }

  public setYRange(yMin: number, yMax: number): void {
    this.yMin = Math.max(0, Math.min(255, yMin));
    this.yMax = Math.max(this.yMin, Math.min(255, yMax));
    if (this.yMin === 0 && this.yMax === 255) {
      this.clearSliceOverlay();
    }
    this.rebuildAllChunkMeshes();
  }

  public setLayers(layers: LayerFilter): void {
    this.layers = { ...layers };
    this.entityGroup.visible = this.layers.entities;
    this.unloadedGroup.visible = this.layers.unloaded;
    this.markerGroup.visible = this.layers.markers;
    this.rebuildAllChunkMeshes();
    this.rebuildPrimaryRing();
  }

  public applyChunkVoxels(cx: number, cz: number, rev: number, packedVoxels: Uint8Array): void {
    if (this.disposed) return;
    const key = `${cx},${cz}`;
    const existing = this.chunks.get(key);
    if (existing) {
      this.disposeChunkRecord(existing, this.voxelGroup);
    }
    const rec = this.buildChunkRecord(cx, cz, rev, packedVoxels, this.voxelGroup, false);
    this.chunks.set(key, rec);
    this.updateTopColumnsForChunk(cx, cz, packedVoxels);
    this.emitStats();
  }

  public applySliceVoxels(sliceSeq: number, _yMin: number, _yMax: number, cx: number, cz: number, packedVoxels: Uint8Array): void {
    if (this.disposed) return;
    if (sliceSeq < this.activeSliceSeq) return;
    if (sliceSeq > this.activeSliceSeq) {
      this.clearSliceOverlay();
      this.activeSliceSeq = sliceSeq;
    }
    const key = `${cx},${cz}`;
    const existing = this.sliceChunks.get(key);
    if (existing) {
      this.disposeChunkRecord(existing, this.sliceGroup);
    }
    const rec = this.buildChunkRecord(cx, cz, sliceSeq, packedVoxels, this.sliceGroup, true);
    this.sliceChunks.set(key, rec);
    this.emitStats();
  }

  private updateTopColumnsForChunk(cx: number, cz: number, raw: Uint8Array): void {
    const baseX = cx << 4;
    const baseZ = cz << 4;
    const chunkTop = new Map<string, { y: number; rgb: number }>();
    const total = Math.floor(raw.byteLength / 6);
    for (let i = 0; i < total; i++) {
      const off = i * 6;
      const lx = raw[off];
      const y = raw[off + 1];
      const lz = raw[off + 2];
      const pid = (raw[off + 3] << 8) | raw[off + 4];
      const tint = raw[off + 5];
      const colKey = `${baseX + lx},${baseZ + lz}`;
      const prev = chunkTop.get(colKey);
      if (!prev || y >= prev.y) {
        let rgb = 0x8b949e;
        if (tint < 16) rgb = GT_TINT_RGB[tint];
        else {
          const pe = this.palette.get(pid);
          if (pe) rgb = (pe.r << 16) | (pe.g << 8) | pe.b;
        }
        chunkTop.set(colKey, { y, rgb });
      }
    }
    chunkTop.forEach((v, k) => this.topColumns.set(k, v));
    this.cb.onTopColumnsUpdated?.(this.topColumns);
  }

  public updateEntitiesAndMachines(entities: RtsEntityMarker[], machines: RtsMachineOverlay[]): void {
    if (this.disposed) return;
    this.latestMachines = machines;

    this.clearGroup(this.entityGroup, true);
    if (this.layers.entities && entities.length > 0) {
      const playerGeo = new THREE.CylinderGeometry(0.28, 0.28, 2.2, 8);
      const mobGeo = new THREE.ConeGeometry(0.42, 1.4, 6);
      const smallGeo = new THREE.SphereGeometry(0.28, 6, 6);
      for (const e of entities) {
        if (e.worldY < this.yMin || e.worldY > this.yMax) continue;
        const rx = e.worldX - this.originX;
        const ry = e.worldY - this.originY;
        const rz = e.worldZ - this.originZ;
        let geo: THREE.BufferGeometry = smallGeo;
        let color = 0x94a3b8;
        let yOff = 0.5;
        if (e.kind === 0) { geo = playerGeo; color = 0x22d3ee; yOff = 1.1; }
        else if (e.kind === 1) { geo = mobGeo; color = 0xf87171; yOff = 0.8; }
        else if (e.kind === 2) { color = 0x4ade80; }
        else if (e.kind === 3) { color = 0xfbbf24; }
        const mat = new THREE.MeshBasicMaterial({ color });
        const mesh = new THREE.Mesh(geo.clone(), mat);
        mesh.position.set(rx, ry + yOff, rz);
        this.entityGroup.add(mesh);
      }
      playerGeo.dispose();
      mobGeo.dispose();
      smallGeo.dispose();
    }

    this.clearGroup(this.haloGroup, true);
    if (this.layers.machine && machines.length > 0) {
      for (const m of machines) {
        if (m.kindCode === 3) continue; // pipes don't need bulky halos
        if (m.kindCode === 4 && !this.layers.ae) continue;
        if (m.worldY < this.yMin || m.worldY > this.yMax) continue;
        const color = STATUS_COLORS[m.statusCode] ?? 0x38bdf8;
        const mat = new THREE.LineBasicMaterial({ color });
        const seg = new THREE.LineSegments(this.haloGeo, mat);
        seg.position.set(m.worldX - this.originX + 0.5, m.worldY - this.originY + 0.5, m.worldZ - this.originZ + 0.5);
        this.haloGroup.add(seg);
      }
    }
  }

  public updateUnloadedChunks(chunks: UnloadedChunkInfo[]): void {
    if (this.disposed) return;
    this.clearGroup(this.unloadedGroup, true);
    if (!this.layers.unloaded || chunks.length === 0) return;

    const baseGeo = new THREE.BoxGeometry(16, 0.35, 16);
    const edges = new THREE.EdgesGeometry(baseGeo);
    baseGeo.dispose();

    for (const c of chunks) {
      const color = c.reasonCode === 3 ? 0xf59e0b : (c.reasonCode === 2 ? 0x22d3ee : 0x475569);
      const mat = new THREE.LineBasicMaterial({ color, transparent: true, opacity: 0.72 });
      const wire = new THREE.LineSegments(edges.clone(), mat);
      const centerX = (c.cx << 4) + 8 - this.originX;
      const centerZ = (c.cz << 4) + 8 - this.originZ;
      wire.position.set(centerX, 0.05, centerZ);
      this.unloadedGroup.add(wire);
    }
    edges.dispose();
  }

  public setOverlayAnchors(anchors: RtsAnchorInfo[]): void {
    this.overlayAnchors = anchors;
    this.rebuildPrimaryRing();
  }

  public setMarkers(markers: RtsMarkerInfo[]): void {
    this.markers = markers;
    this.rebuildMarkers();
  }

  public updateDrones(drones: RtsDroneOverlay[], selectedIds: string[], showFlightPath: boolean): void {
    if (this.disposed) return;
    this.clearGroup(this.droneGroup, true);
    if (!drones || drones.length === 0) return;

    const selSet = new Set(selectedIds);
    for (const d of drones) {
      if (!d.loaded || d.dim !== this.primaryDim) continue;
      const rx = d.x - this.originX;
      const ry = d.y - this.originY;
      const rz = d.z - this.originZ;
      const isSel = selSet.has(d.droneId);
      const isGround = (d.vehicleClass || '').toLowerCase() === 'ground';

      if (isGround) {
        // VEH-2 Armored Tracked Rover silhouette (distinct amber/cyan hull + twin treads + heading arrow)
        const hullCol = isSel ? 0x34d399 : (d.tier >= 2 ? 0x22d3ee : 0xf59e0b);
        const yawRad = -((d.yaw || 0) * Math.PI) / 180;

        const body = new THREE.Mesh(new THREE.BoxGeometry(1.05, 0.55, 1.35), new THREE.MeshBasicMaterial({ color: hullCol }));
        body.position.set(rx, ry + 0.35, rz);
        body.rotation.y = yawRad;
        this.droneGroup.add(body);

        const treadGeo = new THREE.BoxGeometry(0.24, 0.32, 1.5);
        const treadMat = new THREE.MeshBasicMaterial({ color: 0x1e293b });
        const leftTread = new THREE.Mesh(treadGeo, treadMat);
        leftTread.position.set(rx + Math.cos(yawRad) * 0.58, ry + 0.18, rz - Math.sin(yawRad) * 0.58);
        leftTread.rotation.y = yawRad;
        this.droneGroup.add(leftTread);

        const rightTread = new THREE.Mesh(treadGeo.clone(), treadMat.clone());
        rightTread.position.set(rx - Math.cos(yawRad) * 0.58, ry + 0.18, rz + Math.sin(yawRad) * 0.58);
        rightTread.rotation.y = yawRad;
        this.droneGroup.add(rightTread);

        // Forward heading indicator beam
        const fwdX = -Math.sin(((d.yaw || 0) * Math.PI) / 180);
        const fwdZ = Math.cos(((d.yaw || 0) * Math.PI) / 180);
        const hdgGeo = new THREE.BufferGeometry().setFromPoints([
          new THREE.Vector3(rx, ry + 0.68, rz),
          new THREE.Vector3(rx + fwdX * 1.9, ry + 0.68, rz + fwdZ * 1.9)
        ]);
        this.droneGroup.add(new THREE.Line(hdgGeo, new THREE.LineBasicMaterial({ color: 0xfef08a })));

        this.addCircleRingTo(this.droneGroup, d.x - this.originX - 0.5, ry + 0.08, d.z - this.originZ - 0.5, isSel ? 1.8 : 1.25, hullCol, 24);
      } else {
        const accent = isSel ? 0x34d399 : (d.tier >= 2 ? 0xe879f9 : 0x22d3ee);
        // Quad-rotor chassis silhouette (core + X-arms)
        const coreGeo = new THREE.OctahedronGeometry(0.55, 0);
        const coreMesh = new THREE.Mesh(coreGeo, new THREE.MeshBasicMaterial({ color: accent }));
        coreMesh.position.set(rx, ry + 0.35, rz);
        this.droneGroup.add(coreMesh);

        const armGeo = new THREE.BoxGeometry(1.5, 0.08, 0.14);
        const armMat = new THREE.MeshBasicMaterial({ color: 0xe2e8f0 });
        const arm1 = new THREE.Mesh(armGeo, armMat);
        arm1.position.set(rx, ry + 0.35, rz);
        arm1.rotation.y = Math.PI / 4;
        this.droneGroup.add(arm1);

        const arm2 = new THREE.Mesh(armGeo.clone(), armMat.clone());
        arm2.position.set(rx, ry + 0.35, rz);
        arm2.rotation.y = -Math.PI / 4;
        this.droneGroup.add(arm2);

        this.addCircleRingTo(this.droneGroup, d.x - this.originX - 0.5, ry + 0.05, d.z - this.originZ - 0.5, isSel ? 1.5 : 1.0, accent, 20);
      }

      // Flight / Drive path trajectory line while moving/patrolling/returning
      if (showFlightPath && (d.mode === 'moving' || d.mode === 'patrol' || d.mode === 'returning')) {
        const tx = d.targetX - this.originX;
        const ty = d.targetY - this.originY;
        const tz = d.targetZ - this.originZ;
        const lineGeo = new THREE.BufferGeometry().setFromPoints([
          new THREE.Vector3(rx, ry + 0.45, rz),
          new THREE.Vector3(tx, ty + 0.45, tz)
        ]);
        const line = new THREE.Line(lineGeo, new THREE.LineBasicMaterial({ color: isSel ? 0x34d399 : (isGround ? 0xf59e0b : 0x38bdf8) }));
        this.droneGroup.add(line);
      }
    }
  }

  private rebuildMarkers(): void {
    if (this.disposed) return;
    this.clearGroup(this.markerGroup, true);
    if (!this.layers.markers) return;

    for (const mk of this.markers) {
      if (mk.dim !== this.primaryDim) continue;
      const color = parseInt((mk.color || '#22d3ee').replace('#', ''), 16) || 0x22d3ee;
      const rx = mk.x - this.originX + 0.5;
      const ry = mk.y - this.originY;
      const rz = mk.z - this.originZ + 0.5;

      if (mk.kind === 'zone') {
        const w = Math.max(2, Math.abs(mk.x2 - mk.x) + 1);
        const d = Math.max(2, Math.abs(mk.z2 - mk.z) + 1);
        const cx = ((mk.x + mk.x2) / 2) - this.originX + 0.5;
        const cz = ((mk.z + mk.z2) / 2) - this.originZ + 0.5;
        const boxGeo = new THREE.BoxGeometry(w, 0.6, d);
        const edges = new THREE.EdgesGeometry(boxGeo);
        boxGeo.dispose();
        const wire = new THREE.LineSegments(edges, new THREE.LineBasicMaterial({ color }));
        wire.position.set(cx, ry + 0.5, cz);
        this.markerGroup.add(wire);
      } else {
        // Rally or Alert vertical beacon pole + diamond + ground ring
        const poleGeo = new THREE.CylinderGeometry(0.1, 0.1, 5.5, 6);
        const pole = new THREE.Mesh(poleGeo, new THREE.MeshBasicMaterial({ color }));
        pole.position.set(rx, ry + 2.75, rz);
        this.markerGroup.add(pole);

        const headGeo = new THREE.OctahedronGeometry(0.55, 0);
        const head = new THREE.Mesh(headGeo, new THREE.MeshBasicMaterial({ color }));
        head.position.set(rx, ry + 5.8, rz);
        this.markerGroup.add(head);

        this.addCircleRingTo(this.markerGroup, mk.x - this.originX, ry + 0.2, mk.z - this.originZ, Math.max(1.8, mk.radius || 3), color, 32);
      }
    }
  }

  private rebuildPrimaryRing(): void {
    if (this.disposed) return;
    this.clearGroup(this.ringGroup, true);

    this.addCircleRingTo(this.ringGroup, 0, 0.08, 0, this.primaryRadius + 0.5, 0x22d3ee, 96);
    const crossGeo = new THREE.OctahedronGeometry(0.75, 0);
    const crossMat = new THREE.MeshBasicMaterial({ color: 0x22d3ee, wireframe: true });
    const cross = new THREE.Mesh(crossGeo, crossMat);
    cross.position.set(0.5, 1.5, 0.5);
    this.ringGroup.add(cross);

    if (this.layers.mobileRings) {
      for (const a of this.overlayAnchors) {
        if (a.kind !== 'mobile' || a.dim !== this.primaryDim) continue;
        const rx = a.x - this.originX;
        const ry = a.y - this.originY;
        const rz = a.z - this.originZ;
        this.addCircleRingTo(this.ringGroup, rx, ry + 0.25, rz, a.radius + 0.5, 0xe879f9, 64);
        const mGeo = new THREE.OctahedronGeometry(0.65, 0);
        const mMat = new THREE.MeshBasicMaterial({ color: 0xe879f9 });
        const beacon = new THREE.Mesh(mGeo, mMat);
        beacon.position.set(rx + 0.5, ry + 1.2, rz + 0.5);
        this.ringGroup.add(beacon);
      }
    }
  }

  private addCircleRingTo(group: THREE.Group, cx: number, cy: number, cz: number, radius: number, color: number, segments: number): void {
    const pts: THREE.Vector3[] = [];
    for (let i = 0; i < segments; i++) {
      const ang = (i / segments) * Math.PI * 2;
      pts.push(new THREE.Vector3(cx + 0.5 + Math.cos(ang) * radius, cy, cz + 0.5 + Math.sin(ang) * radius));
    }
    const geo = new THREE.BufferGeometry().setFromPoints(pts);
    const mat = new THREE.LineBasicMaterial({ color });
    group.add(new THREE.LineLoop(geo, mat));
  }

  private rebuildAllChunkMeshes(): void {
    const entries = Array.from(this.chunks.entries());
    for (const [k, rec] of entries) {
      this.disposeChunkRecord(rec, this.voxelGroup);
      this.chunks.set(k, this.buildChunkRecord(rec.cx, rec.cz, rec.rev, rec.rawVoxels, this.voxelGroup, false));
    }
    const sliceEntries = Array.from(this.sliceChunks.entries());
    for (const [k, rec] of sliceEntries) {
      this.disposeChunkRecord(rec, this.sliceGroup);
      this.sliceChunks.set(k, this.buildChunkRecord(rec.cx, rec.cz, rec.rev, rec.rawVoxels, this.sliceGroup, true));
    }
    this.emitStats();
  }

  private buildChunkRecord(cx: number, cz: number, rev: number, raw: Uint8Array,
    parent: THREE.Group, isSliceOverlay: boolean): ChunkMeshRecord {

    const total = Math.floor(raw.byteLength / 6);
    const opaqueIdx: number[] = [];
    const transIdx: number[] = [];

    for (let i = 0; i < total; i++) {
      const off = i * 6;
      const y = raw[off + 1];
      if (y < this.yMin || y > this.yMax) continue;
      const pid = (raw[off + 3] << 8) | raw[off + 4];
      const pe = this.palette.get(pid);
      if (!this.isCategoryVisible(pe ? pe.category : CAT_BUILDING)) continue;
      const translucent = pe ? (pe.flags & 1) !== 0 : false;
      if (translucent) transIdx.push(i);
      else opaqueIdx.push(i);
    }

    const baseX = cx << 4;
    const baseZ = cz << 4;
    const bounds = new THREE.Box3();

    const buildInstanced = (indices: number[], mat: THREE.Material): { mesh: THREE.InstancedMesh | null; coords: Int32Array } => {
      if (indices.length === 0) return { mesh: null, coords: new Int32Array(0) };
      // Clone independent base cube attributes (only 24 verts / ~768B) so chunk disposal NEVER deletes shared WebGL buffers!
      const instGeo = this.sharedBoxGeo.clone();
      const tileSlots = new Float32Array(indices.length * 3);
      instGeo.setAttribute('aTileSlots', new THREE.InstancedBufferAttribute(tileSlots, 3));

      const mesh = new THREE.InstancedMesh(instGeo, mat, indices.length);
      mesh.frustumCulled = false;
      const coords = new Int32Array(indices.length * 3);
      const scale = isSliceOverlay ? 0.996 : 1.0;

      for (let idx = 0; idx < indices.length; idx++) {
        const off = indices[idx] * 6;
        const lx = raw[off];
        const y = raw[off + 1];
        const lz = raw[off + 2];
        const pid = (raw[off + 3] << 8) | raw[off + 4];
        const tint = raw[off + 5];

        const wx = baseX + lx;
        const wz = baseZ + lz;
        coords[idx * 3] = wx;
        coords[idx * 3 + 1] = y;
        coords[idx * 3 + 2] = wz;

        const rx = wx - this.originX + 0.5;
        const ry = y - this.originY + 0.5;
        const rz = wz - this.originZ + 0.5;

        this.dummyMatrix.makeScale(scale, scale, scale);
        this.dummyMatrix.setPosition(rx, ry, rz);
        mesh.setMatrixAt(idx, this.dummyMatrix);

        bounds.expandByPoint(new THREE.Vector3(rx - 0.5, ry - 0.5, rz - 0.5));
        bounds.expandByPoint(new THREE.Vector3(rx + 0.5, ry + 0.5, rz + 0.5));

        const pe = this.palette.get(pid);
        const slots = pe ? this.atlas.getSlotsForKey(pe.key) : { top: 0, side: 0, bottom: 0 };
        tileSlots[idx * 3] = slots.top;
        tileSlots[idx * 3 + 1] = slots.side;
        tileSlots[idx * 3 + 2] = slots.bottom;

        if (tint < 16) {
          this.dummyColor.setHex(GT_TINT_RGB[tint]);
        } else if (pe) {
          this.dummyColor.setRGB(pe.r / 255, pe.g / 255, pe.b / 255);
        } else {
          this.dummyColor.setHex(0x8b949e);
        }
        const shade = 0.85 + Math.min(0.22, Math.max(-0.12, (y - this.originY) * 0.004));
        this.dummyColor.multiplyScalar(shade);
        mesh.setColorAt(idx, this.dummyColor);
      }

      mesh.instanceMatrix.needsUpdate = true;
      if (mesh.instanceColor) mesh.instanceColor.needsUpdate = true;
      parent.add(mesh);
      return { mesh, coords };
    };

    const op = buildInstanced(opaqueIdx, this.sharedOpaqueMat);
    const tr = buildInstanced(transIdx, this.sharedTransMat);
    return {
      cx, cz, rev, rawVoxels: raw,
      opaqueMesh: op.mesh, opaqueCoords: op.coords,
      transMesh: tr.mesh, transCoords: tr.coords,
      bounds
    };
  }

  private isCategoryVisible(cat: number): boolean {
    switch (cat) {
      case CAT_TERRAIN: return this.layers.terrain;
      case CAT_BUILDING: return this.layers.building;
      case CAT_MACHINE:
      case CAT_MULTIBLOCK: return this.layers.machine;
      case CAT_PIPE: return this.layers.pipe;
      case CAT_AE: return this.layers.ae;
      case CAT_FLUID: return this.layers.fluid;
      case CAT_NODE: return true;
      default: return this.layers.building;
    }
  }

  private disposeChunkRecord(rec: ChunkMeshRecord, parent: THREE.Group): void {
    if (rec.opaqueMesh) {
      parent.remove(rec.opaqueMesh);
      rec.opaqueMesh.geometry.dispose();
      rec.opaqueMesh.dispose();
    }
    if (rec.transMesh) {
      parent.remove(rec.transMesh);
      rec.transMesh.geometry.dispose();
      rec.transMesh.dispose();
    }
  }

  private clearGroup(group: THREE.Group, disposeGeoAndMat: boolean): void {
    while (group.children.length > 0) {
      const child = group.children[group.children.length - 1];
      group.remove(child);
      if (disposeGeoAndMat) {
        const obj = child as THREE.Mesh | THREE.LineSegments | THREE.LineLoop;
        if (obj.geometry && obj.geometry !== this.sharedBoxGeo && obj.geometry !== this.haloGeo && obj.geometry !== this.selectionGeo) {
          obj.geometry.dispose();
        }
        if (obj.material) {
          if (Array.isArray(obj.material)) obj.material.forEach((m) => m.dispose());
          else if (obj.material !== this.selectionMat && obj.material !== this.multiSelectMat) obj.material.dispose();
        }
      }
    }
  }

  // ---- Raycast Picking & 2D->3D RTS Box Selection ----

  private raycastBlockAtClientPoint(clientX: number, clientY: number): { x: number; y: number; z: number } | null {
    const rect = this.renderer.domElement.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return null;
    const ndcX = ((clientX - rect.left) / rect.width) * 2 - 1;
    const ndcY = -((clientY - rect.top) / rect.height) * 2 + 1;
    this.raycaster.setFromCamera(new THREE.Vector2(ndcX, ndcY), this.activeCamera);

    let bestDist = Infinity;
    let bestHit: { x: number; y: number; z: number } | null = null;

    const testCollection = (map: Map<string, ChunkMeshRecord>) => {
      map.forEach((rec) => {
        if (rec.bounds.isEmpty() || !this.raycaster.ray.intersectsBox(rec.bounds)) return;
        const candidates: Array<[THREE.InstancedMesh | null, Int32Array]> = [
          [rec.opaqueMesh, rec.opaqueCoords],
          [rec.transMesh, rec.transCoords]
        ];
        for (const [mesh, coords] of candidates) {
          if (!mesh) continue;
          const hits = this.raycaster.intersectObject(mesh, false);
          for (const h of hits) {
            if (h.instanceId === undefined || h.distance >= bestDist) continue;
            const base = h.instanceId * 3;
            if (base + 2 >= coords.length) continue;
            bestDist = h.distance;
            bestHit = { x: coords[base], y: coords[base + 1], z: coords[base + 2] };
          }
        }
      });
    };

    testCollection(this.chunks);
    testCollection(this.sliceChunks);
    return bestHit;
  }

  private collectMachinesInScreenBox(x1: number, y1: number, x2: number, y2: number): Array<{ x: number; y: number; z: number }> {
    const rect = this.renderer.domElement.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return [];
    const minX = Math.min(x1, x2) - rect.left;
    const maxX = Math.max(x1, x2) - rect.left;
    const minY = Math.min(y1, y2) - rect.top;
    const maxY = Math.max(y1, y2) - rect.top;

    const cam = this.activeCamera;
    cam.updateMatrixWorld();
    const out: Array<{ x: number; y: number; z: number }> = [];
    for (const m of this.latestMachines) {
      if (m.kindCode === 3) continue; // skip pipes in box selection
      if (m.worldY < this.yMin || m.worldY > this.yMax) continue;
      this.projVec.set(m.worldX - this.originX + 0.5, m.worldY - this.originY + 0.5, m.worldZ - this.originZ + 0.5);
      this.projVec.project(cam);
      if (this.projVec.z < -1 || this.projVec.z > 1) continue;
      const sx = (this.projVec.x * 0.5 + 0.5) * rect.width;
      const sy = (-this.projVec.y * 0.5 + 0.5) * rect.height;
      if (sx >= minX && sx <= maxX && sy >= minY && sy <= maxY) {
        out.push({ x: m.worldX, y: m.worldY, z: m.worldZ });
      }
    }
    return out;
  }

  // ---- Dual Camera Transform & Classic RTS Controls ----

  private updateCameraTransform(): void {
    const dirX = Math.sin(this.yaw) * Math.cos(this.pitch);
    const dirY = Math.sin(this.pitch);
    const dirZ = Math.cos(this.yaw) * Math.cos(this.pitch);

    this.perspCam.position.set(
      this.target.x + dirX * this.distance,
      this.target.y + dirY * this.distance,
      this.target.z + dirZ * this.distance
    );
    this.perspCam.lookAt(this.target);

    const w = Math.max(320, this.container.clientWidth);
    const h = Math.max(240, this.container.clientHeight);
    const aspect = w / h;
    const halfH = Math.max(5, this.distance * 0.44);
    this.orthoCam.left = -halfH * aspect;
    this.orthoCam.right = halfH * aspect;
    this.orthoCam.top = halfH;
    this.orthoCam.bottom = -halfH;
    this.orthoCam.position.set(
      this.target.x + dirX * 220,
      this.target.y + dirY * 220,
      this.target.z + dirZ * 220
    );
    this.orthoCam.lookAt(this.target);
    this.orthoCam.updateProjectionMatrix();

    this.cb.onCameraMoved?.(this.target.x, this.target.z, this.yaw, halfH);
  }

  private panGround(dxScreen: number, dyScreen: number): void {
    const scale = Math.max(0.04, this.distance * 0.0022);
    const forwardX = -Math.sin(this.yaw);
    const forwardZ = -Math.cos(this.yaw);
    const rightX = Math.cos(this.yaw);
    const rightZ = -Math.sin(this.yaw);
    this.target.x += (-dxScreen * rightX + dyScreen * forwardX) * scale;
    this.target.z += (-dxScreen * rightZ + dyScreen * forwardZ) * scale;
    const maxPan = Math.max(32, this.primaryRadius + 24);
    this.target.x = Math.max(-maxPan, Math.min(maxPan, this.target.x));
    this.target.z = Math.max(-maxPan, Math.min(maxPan, this.target.z));
    this.updateCameraTransform();
  }

  private onPointerDown = (e: PointerEvent): void => {
    this.pointerDownX = e.clientX;
    this.pointerDownY = e.clientY;
    this.lastPointerX = e.clientX;
    this.lastPointerY = e.clientY;
    this.pointerMoved = false;

    if (e.button === 1 || (e.button === 0 && this.keysDown.has(' '))) {
      this.draggingMode = 'pan';
    } else if (e.button === 2) {
      this.draggingMode = 'orbit';
    } else if (e.button === 0) {
      this.draggingMode = 'box';
    }
    this.renderer.domElement.setPointerCapture?.(e.pointerId);
  };

  private onPointerMove = (e: PointerEvent): void => {
    if (this.draggingMode === 'none') return;
    const dx = e.clientX - this.lastPointerX;
    const dy = e.clientY - this.lastPointerY;
    this.lastPointerX = e.clientX;
    this.lastPointerY = e.clientY;
    const totalMove = Math.hypot(e.clientX - this.pointerDownX, e.clientY - this.pointerDownY);
    if (totalMove > 6) {
      this.pointerMoved = true;
    }

    if (this.draggingMode === 'orbit') {
      if (this.pointerMoved) {
        this.yaw -= dx * 0.007;
        this.pitch = Math.max(0.24, Math.min(1.52, this.pitch + dy * 0.006));
        this.updateCameraTransform();
      }
    } else if (this.draggingMode === 'pan') {
      this.panGround(dx, dy);
    } else if (this.draggingMode === 'box' && this.pointerMoved) {
      const rect = this.renderer.domElement.getBoundingClientRect();
      this.cb.onBoxDragChange?.({
        x1: this.pointerDownX - rect.left,
        y1: this.pointerDownY - rect.top,
        x2: e.clientX - rect.left,
        y2: e.clientY - rect.top
      });
    }
  };

  private onPointerUp = (e: PointerEvent): void => {
    const mode = this.draggingMode;
    this.draggingMode = 'none';
    this.renderer.domElement.releasePointerCapture?.(e.pointerId);
    this.cb.onBoxDragChange?.(null);

    if (mode === 'box') {
      if (this.pointerMoved) {
        const selected = this.collectMachinesInScreenBox(this.pointerDownX, this.pointerDownY, e.clientX, e.clientY);
        this.cb.onBoxSelect(selected, e.shiftKey);
      } else {
        const hit = this.raycastBlockAtClientPoint(e.clientX, e.clientY);
        if (hit) {
          const now = performance.now();
          const isDbl = Boolean(
            this.lastLeftClickPos
            && now - this.lastLeftClickTs < 360
            && this.lastLeftClickPos[0] === hit.x
            && this.lastLeftClickPos[1] === hit.y
            && this.lastLeftClickPos[2] === hit.z
          );
          this.lastLeftClickTs = now;
          this.lastLeftClickPos = [hit.x, hit.y, hit.z];
          this.setSelectedBlock(hit.x, hit.y, hit.z);
          this.cb.onBlockPick(hit.x, hit.y, hit.z, e.shiftKey, isDbl);
        }
      }
    } else if (mode === 'orbit' && !this.pointerMoved && e.button === 2) {
      // Short right-click (no drag) -> RTS Context Command Menu!
      const hit = this.raycastBlockAtClientPoint(e.clientX, e.clientY);
      this.cb.onRightClickContext(e.clientX, e.clientY, hit);
    }
  };

  private onWheel = (e: WheelEvent): void => {
    e.preventDefault();
    const factor = e.deltaY > 0 ? 1.12 : 0.89;
    this.distance = Math.max(8, Math.min(180, this.distance * factor));
    this.updateCameraTransform();
  };

  private onContextMenu = (e: MouseEvent): void => {
    e.preventDefault();
  };

  private onKeyDown = (e: KeyboardEvent): void => {
    const tag = (e.target as HTMLElement | null)?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
    if (!this.cameraKeysEnabled) return;
    const k = e.key.toLowerCase();
    if (k === 'r') {
      this.resetCamera();
      return;
    }
    if (['w', 'a', 's', 'd', 'q', 'e', ' ', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright'].includes(k)) {
      if (k === ' ') e.preventDefault();
      this.keysDown.add(k);
    }
  };

  private onKeyUp = (e: KeyboardEvent): void => {
    this.keysDown.delete(e.key.toLowerCase());
  };

  private onWindowBlur = (): void => {
    this.keysDown.clear();
  };

  private onVisibilityChange = (): void => {
    if (typeof document !== 'undefined' && document.hidden) {
      this.keysDown.clear();
      this.stopLoop();
    } else {
      this.lastFrameTs = performance.now();
      this.scheduleLoop();
    }
  };

  private onWebGLContextLost = (e: Event): void => {
    e.preventDefault();
    this.contextLost = true;
    this.keysDown.clear();
    this.stopLoop();
    this.cb.onContextLost(true);
  };

  private onWebGLContextRestored = (): void => {
    this.contextLost = false;
    this.cb.onContextLost(false);
    this.rebuildAllChunkMeshes();
    this.rebuildPrimaryRing();
    this.rebuildMarkers();
    this.lastFrameTs = performance.now();
    this.scheduleLoop();
  };

  private handleResize = (): void => {
    if (this.disposed) return;
    const w = Math.max(320, this.container.clientWidth);
    const h = Math.max(240, this.container.clientHeight);
    this.perspCam.aspect = w / h;
    this.perspCam.updateProjectionMatrix();
    this.renderer.setSize(w, h, false);
    this.updateCameraTransform();
  };

  private bindEvents(): void {
    const dom = this.renderer.domElement;
    dom.addEventListener('pointerdown', this.onPointerDown);
    window.addEventListener('pointermove', this.onPointerMove);
    window.addEventListener('pointerup', this.onPointerUp);
    dom.addEventListener('wheel', this.onWheel, { passive: false });
    dom.addEventListener('contextmenu', this.onContextMenu);
    window.addEventListener('keydown', this.onKeyDown);
    window.addEventListener('keyup', this.onKeyUp);
    window.addEventListener('blur', this.onWindowBlur);
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', this.onVisibilityChange);
    }
    dom.addEventListener('webglcontextlost', this.onWebGLContextLost);
    dom.addEventListener('webglcontextrestored', this.onWebGLContextRestored);

    if (typeof ResizeObserver !== 'undefined') {
      this.resizeObserver = new ResizeObserver(() => {
        if (this.resizeRafId || this.disposed) return;
        this.resizeRafId = window.requestAnimationFrame(() => {
          this.resizeRafId = 0;
          this.handleResize();
        });
      });
      this.resizeObserver.observe(this.container);
    }
    window.addEventListener('resize', this.handleResize);
  }

  private stopLoop(): void {
    if (this.rafId) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = 0;
    }
  }

  private scheduleLoop(): void {
    if (this.disposed || this.contextLost || this.rafId) return;
    if (typeof document !== 'undefined' && document.hidden) return;
    this.rafId = window.requestAnimationFrame(this.loop);
  }

  private loop = (): void => {
    this.rafId = 0;
    if (this.disposed || this.contextLost) return;
    if (typeof document !== 'undefined' && document.hidden) return;
    this.rafId = window.requestAnimationFrame(this.loop);

    const now = performance.now();
    const dt = Math.min(0.1, (now - this.lastFrameTs) / 1000);
    this.lastFrameTs = now;

    if (this.keysDown.size > 0) {
      const speed = Math.max(14, this.distance * 0.78) * dt;
      let moveForward = 0;
      let moveRight = 0;
      if (this.keysDown.has('w') || this.keysDown.has('arrowup')) moveForward += 1;
      if (this.keysDown.has('s') || this.keysDown.has('arrowdown')) moveForward -= 1;
      if (this.keysDown.has('d') || this.keysDown.has('arrowright')) moveRight += 1;
      if (this.keysDown.has('a') || this.keysDown.has('arrowleft')) moveRight -= 1;
      if (this.keysDown.has('q')) this.yaw += 1.6 * dt;
      if (this.keysDown.has('e')) this.yaw -= 1.6 * dt;

      if (moveForward !== 0 || moveRight !== 0 || this.keysDown.has('q') || this.keysDown.has('e')) {
        const fx = -Math.sin(this.yaw);
        const fz = -Math.cos(this.yaw);
        const rx = Math.cos(this.yaw);
        const rz = -Math.sin(this.yaw);
        this.target.x += (fx * moveForward + rx * moveRight) * speed;
        this.target.z += (fz * moveForward + rz * moveRight) * speed;
        const maxPan = Math.max(32, this.primaryRadius + 24);
        this.target.x = Math.max(-maxPan, Math.min(maxPan, this.target.x));
        this.target.z = Math.max(-maxPan, Math.min(maxPan, this.target.z));
        this.updateCameraTransform();
      }
    }

    this.renderer.render(this.scene, this.activeCamera);

    this.fpsFrames++;
    if (now - this.fpsWindowStart >= 1000) {
      this.lastFps = Math.round((this.fpsFrames * 1000) / (now - this.fpsWindowStart));
      this.fpsFrames = 0;
      this.fpsWindowStart = now;
      this.emitStats();
    }
  };

  private emitStats(): void {
    if (!this.cb.onStats) return;
    let voxels = 0;
    this.chunks.forEach((c) => {
      if (c.opaqueMesh) voxels += c.opaqueMesh.count;
      if (c.transMesh) voxels += c.transMesh.count;
    });
    this.cb.onStats({
      chunks: this.chunks.size,
      visibleVoxels: voxels,
      fps: this.lastFps,
      loadedTextures: this.atlas.loadedCount
    });
  }

  public dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    if (this.rafId) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = 0;
    }
    if (this.resizeRafId) {
      window.cancelAnimationFrame(this.resizeRafId);
      this.resizeRafId = 0;
    }
    if (this.resizeObserver) {
      this.resizeObserver.disconnect();
      this.resizeObserver = null;
    }
    const dom = this.renderer.domElement;
    dom.removeEventListener('pointerdown', this.onPointerDown);
    window.removeEventListener('pointermove', this.onPointerMove);
    window.removeEventListener('pointerup', this.onPointerUp);
    dom.removeEventListener('wheel', this.onWheel);
    dom.removeEventListener('contextmenu', this.onContextMenu);
    window.removeEventListener('keydown', this.onKeyDown);
    window.removeEventListener('keyup', this.onKeyUp);
    window.removeEventListener('blur', this.onWindowBlur);
    if (typeof document !== 'undefined') {
      document.removeEventListener('visibilitychange', this.onVisibilityChange);
    }
    dom.removeEventListener('webglcontextlost', this.onWebGLContextLost);
    dom.removeEventListener('webglcontextrestored', this.onWebGLContextRestored);
    window.removeEventListener('resize', this.handleResize);

    this.clearAllWorldMeshes();
    this.clearGroup(this.ringGroup, true);
    this.clearGroup(this.markerGroup, true);
    this.clearGroup(this.droneGroup, true);
    this.scene.remove(this.selectionMesh);
    this.atlas.dispose();
    this.sharedBoxGeo.dispose();
    this.sharedOpaqueMat.dispose();
    this.sharedTransMat.dispose();
    this.haloGeo.dispose();
    this.selectionGeo.dispose();
    this.selectionMat.dispose();
    this.multiSelectMat.dispose();
    this.renderer.dispose();
    if (dom.parentNode === this.container) {
      this.container.removeChild(dom);
    }
  }
}
