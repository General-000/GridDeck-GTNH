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
  RtsPaletteEntry,
  UnloadedChunkInfo
} from './RtsBinaryDecoder';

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
}

export interface RtsRendererCallbacks {
  onBlockPick: (wx: number, wy: number, wz: number) => void;
  onContextLost: (lost: boolean) => void;
  onStats?: (stats: { chunks: number; visibleVoxels: number; fps: number }) => void;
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
 * Lazy-loaded Three.js 3D Tactical Sandbox Renderer:
 * - Anchor-relative coordinates (zero float32 jitter even at +/- 30,000,000 coords)
 * - Per-chunk InstancedMesh with shared BoxGeometry & materials
 * - True circular cylinder boundary rings (primary node + live mobile anchors from rts.anchor.v1)
 * - Fast chunk-AABB broad-phase + chunkRev-consistent exact voxel raycasting (excludes sliced/hidden blocks)
 * - Guaranteed full WebGL GPU & DOM listener cleanup on unmount (R4)
 */
export class RtsSceneRenderer {
  private readonly container: HTMLElement;
  private readonly cb: RtsRendererCallbacks;

  private readonly renderer: THREE.WebGLRenderer;
  private readonly scene: THREE.Scene;
  private readonly camera: THREE.PerspectiveCamera;
  private readonly raycaster = new THREE.Raycaster();

  // Shared geometry & materials (disposed cleanly in dispose())
  private readonly sharedBoxGeo: THREE.BoxGeometry;
  private readonly sharedOpaqueMat: THREE.MeshLambertMaterial;
  private readonly sharedTransMat: THREE.MeshLambertMaterial;
  private readonly haloGeo: THREE.EdgesGeometry;
  private readonly selectionMesh: THREE.LineSegments;
  private readonly selectionGeo: THREE.EdgesGeometry;
  private readonly selectionMat: THREE.LineBasicMaterial;

  // Scene groups
  private readonly voxelGroup = new THREE.Group();
  private readonly sliceGroup = new THREE.Group();
  private readonly haloGroup = new THREE.Group();
  private readonly entityGroup = new THREE.Group();
  private readonly unloadedGroup = new THREE.Group();
  private readonly ringGroup = new THREE.Group();

  private readonly chunks = new Map<string, ChunkMeshRecord>();
  private readonly sliceChunks = new Map<string, ChunkMeshRecord>();
  private activeSliceSeq = 0;

  private palette = new Map<number, RtsPaletteEntry>();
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
    mobileRings: true
  };

  // RTS Camera spherical state around ground target
  private target = new THREE.Vector3(0, 0, 0);
  private yaw = Math.PI / 4;
  private pitch = 0.82; // ~47 deg tactical angle
  private distance = 42;

  // Input state
  private draggingMode: 'none' | 'pan' | 'orbit' = 'none';
  private pointerDownX = 0;
  private pointerDownY = 0;
  private lastPointerX = 0;
  private lastPointerY = 0;
  private pointerMoved = false;
  private readonly keysDown = new Set<string>();

  private rafId = 0;
  private disposed = false;
  private resizeObserver: ResizeObserver | null = null;
  private lastFrameTs = performance.now();
  private fpsFrames = 0;
  private fpsWindowStart = performance.now();
  private lastFps = 60;

  // Reusable scratch objects (zero per-frame GC churn)
  private readonly dummyMatrix = new THREE.Matrix4();
  private readonly dummyColor = new THREE.Color();

  constructor(container: HTMLElement, cb: RtsRendererCallbacks) {
    this.container = container;
    this.cb = cb;

    this.scene = new THREE.Scene();
    this.scene.background = new THREE.Color(0x09101c);

    const w = Math.max(320, container.clientWidth);
    const h = Math.max(240, container.clientHeight);
    this.camera = new THREE.PerspectiveCamera(48, w / h, 0.5, 800);

    this.renderer = new THREE.WebGLRenderer({ antialias: true, powerPreference: 'high-performance' });
    this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
    this.renderer.setSize(w, h, false);
    this.renderer.domElement.style.width = '100%';
    this.renderer.domElement.style.height = '100%';
    this.renderer.domElement.style.display = 'block';
    this.container.appendChild(this.renderer.domElement);

    // Balanced tactical lighting
    const hemi = new THREE.HemisphereLight(0xdbeafe, 0x1e293b, 0.85);
    this.scene.add(hemi);
    const dir = new THREE.DirectionalLight(0xffffff, 0.78);
    dir.position.set(45, 90, 35);
    this.scene.add(dir);
    const fill = new THREE.DirectionalLight(0x60a5fa, 0.28);
    fill.position.set(-40, 30, -50);
    this.scene.add(fill);

    this.sharedBoxGeo = new THREE.BoxGeometry(1, 1, 1);
    this.sharedOpaqueMat = new THREE.MeshLambertMaterial({ color: 0xffffff });
    this.sharedTransMat = new THREE.MeshLambertMaterial({
      color: 0xffffff,
      transparent: true,
      opacity: 0.52,
      depthWrite: false
    });
    const haloBox = new THREE.BoxGeometry(1.12, 1.12, 1.12);
    this.haloGeo = new THREE.EdgesGeometry(haloBox);
    haloBox.dispose();

    const selBox = new THREE.BoxGeometry(1.06, 1.06, 1.06);
    this.selectionGeo = new THREE.EdgesGeometry(selBox);
    selBox.dispose();
    this.selectionMat = new THREE.LineBasicMaterial({ color: 0x22d3ee });
    this.selectionMesh = new THREE.LineSegments(this.selectionGeo, this.selectionMat);
    this.selectionMesh.visible = false;

    this.scene.add(this.voxelGroup);
    this.scene.add(this.sliceGroup);
    this.scene.add(this.haloGroup);
    this.scene.add(this.entityGroup);
    this.scene.add(this.unloadedGroup);
    this.scene.add(this.ringGroup);
    this.scene.add(this.selectionMesh);

    this.updateCameraTransform();
    this.bindEvents();
    this.loop();
  }

  public setRenderQuality(quality: string): void {
    if (this.disposed) return;
    const dpr = window.devicePixelRatio || 1;
    if (quality === 'low') {
      this.renderer.setPixelRatio(Math.min(dpr, 1));
    } else if (quality === 'high') {
      this.renderer.setPixelRatio(Math.min(dpr, 2));
    } else {
      this.renderer.setPixelRatio(Math.min(dpr, 1.5));
    }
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
  }

  public clearAllWorldMeshes(): void {
    this.chunks.forEach((rec) => this.disposeChunkRecord(rec, this.voxelGroup));
    this.chunks.clear();
    this.clearSliceOverlay();
    this.clearGroup(this.haloGroup, true);
    this.clearGroup(this.entityGroup, true);
    this.clearGroup(this.unloadedGroup, true);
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
    this.pitch = 0.82;
    this.distance = Math.max(24, Math.min(130, this.primaryRadius * 1.9));
    this.updateCameraTransform();
  }

  public setTopDownView(): void {
    this.pitch = 1.48;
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

  public setPalette(palette: Map<number, RtsPaletteEntry>): void {
    this.palette = palette;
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

  public updateEntitiesAndMachines(entities: RtsEntityMarker[], machines: RtsMachineOverlay[]): void {
    if (this.disposed) return;

    // 1. Rebuild entity beacons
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
        if (e.kind === 0) {
          geo = playerGeo;
          color = 0x22d3ee;
          yOff = 1.1;
        } else if (e.kind === 1) {
          geo = mobGeo;
          color = 0xf87171;
          yOff = 0.8;
        } else if (e.kind === 2) {
          color = 0x4ade80;
        } else if (e.kind === 3) {
          color = 0xfbbf24;
        }
        const mat = new THREE.MeshBasicMaterial({ color });
        const mesh = new THREE.Mesh(geo.clone(), mat);
        mesh.position.set(rx, ry + yOff, rz);
        this.entityGroup.add(mesh);
      }
      playerGeo.dispose();
      mobGeo.dispose();
      smallGeo.dispose();
    }

    // 2. Rebuild GT/AE machine status halos (R5)
    this.clearGroup(this.haloGroup, true);
    if (this.layers.machine && machines.length > 0) {
      for (const m of machines) {
        if (m.kindCode === 3 && !this.layers.pipe) continue;
        if (m.kindCode === 4 && !this.layers.ae) continue;
        if (m.worldY < this.yMin || m.worldY > this.yMax) continue;
        // Show prominent status halos for running/warning/error/disabled/multiblocks
        if (m.kindCode === 3) continue; // Pipes don't need bulky status halos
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

  private overlayAnchors: RtsAnchorInfo[] = [];

  /** Renders primary circular range ring + live same-dimension mobile anchors (D3-B & R8). */
  public setOverlayAnchors(anchors: RtsAnchorInfo[]): void {
    this.overlayAnchors = anchors;
    this.rebuildPrimaryRing();
  }

  private rebuildPrimaryRing(): void {
    if (this.disposed) return;
    this.clearGroup(this.ringGroup, true);

    // 1. Primary anchor true circular horizontal cylinder boundary ring (D3-B)
    this.addCircleRing(0, 0.08, 0, this.primaryRadius + 0.5, 0x22d3ee, 96);
    // Subtle center node crosshair marker
    const crossGeo = new THREE.OctahedronGeometry(0.75, 0);
    const crossMat = new THREE.MeshBasicMaterial({ color: 0x22d3ee, wireframe: true });
    const cross = new THREE.Mesh(crossGeo, crossMat);
    cross.position.set(0.5, 1.5, 0.5);
    this.ringGroup.add(cross);

    // 2. Mobile anchors registered via rts.anchor.v1 in the same dimension (R8)
    if (this.layers.mobileRings) {
      for (const a of this.overlayAnchors) {
        if (a.kind !== 'mobile' || a.dim !== this.primaryDim) continue;
        const rx = a.x - this.originX;
        const ry = a.y - this.originY;
        const rz = a.z - this.originZ;
        this.addCircleRing(rx, ry + 0.25, rz, a.radius + 0.5, 0xe879f9, 64);
        const mGeo = new THREE.OctahedronGeometry(0.65, 0);
        const mMat = new THREE.MeshBasicMaterial({ color: 0xe879f9 });
        const beacon = new THREE.Mesh(mGeo, mMat);
        beacon.position.set(rx + 0.5, ry + 1.2, rz + 0.5);
        this.ringGroup.add(beacon);
      }
    }
  }

  private addCircleRing(cx: number, cy: number, cz: number, radius: number, color: number, segments: number): void {
    const pts: THREE.Vector3[] = [];
    for (let i = 0; i < segments; i++) {
      const ang = (i / segments) * Math.PI * 2;
      pts.push(new THREE.Vector3(cx + 0.5 + Math.cos(ang) * radius, cy, cz + 0.5 + Math.sin(ang) * radius));
    }
    const geo = new THREE.BufferGeometry().setFromPoints(pts);
    const mat = new THREE.LineBasicMaterial({ color });
    const loop = new THREE.LineLoop(geo, mat);
    this.ringGroup.add(loop);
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
      const mesh = new THREE.InstancedMesh(this.sharedBoxGeo, mat, indices.length);
      mesh.frustumCulled = false; // We maintain exact world-relative chunk AABB for broad-phase raycast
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

        if (tint < 16) {
          this.dummyColor.setHex(GT_TINT_RGB[tint]);
        } else {
          const pe = this.palette.get(pid);
          if (pe) {
            this.dummyColor.setRGB(pe.r / 255, pe.g / 255, pe.b / 255);
          } else {
            this.dummyColor.setHex(0x8b949e);
          }
        }
        // Subtle Y-height shading so terraced terrain reads sharply
        const shade = 0.84 + Math.min(0.24, Math.max(-0.12, (y - this.originY) * 0.004));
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
      cx,
      cz,
      rev,
      rawVoxels: raw,
      opaqueMesh: op.mesh,
      opaqueCoords: op.coords,
      transMesh: tr.mesh,
      transCoords: tr.coords,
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
      rec.opaqueMesh.dispose();
    }
    if (rec.transMesh) {
      parent.remove(rec.transMesh);
      rec.transMesh.dispose();
    }
  }

  private clearGroup(group: THREE.Group, disposeGeoAndMat: boolean): void {
    while (group.children.length > 0) {
      const child = group.children[group.children.length - 1];
      group.remove(child);
      if (disposeGeoAndMat) {
        const obj = child as THREE.Mesh | THREE.LineSegments | THREE.LineLoop;
        if (obj.geometry && obj.geometry !== this.sharedBoxGeo && obj.geometry !== this.haloGeo) {
          obj.geometry.dispose();
        }
        if (obj.material) {
          if (Array.isArray(obj.material)) obj.material.forEach((m) => m.dispose());
          else obj.material.dispose();
        }
      }
    }
  }

  // ---- Exact Broad-Phase AABB + InstancedMesh Raycast Picking (R4) ----

  private pickBlockAtClientPoint(clientX: number, clientY: number): void {
    const rect = this.renderer.domElement.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return;
    const ndcX = ((clientX - rect.left) / rect.width) * 2 - 1;
    const ndcY = -((clientY - rect.top) / rect.height) * 2 + 1;
    this.raycaster.setFromCamera(new THREE.Vector2(ndcX, ndcY), this.camera);

    let bestDist = Infinity;
    let bestHit: { x: number; y: number; z: number } | null = null;

    const testCollection = (map: Map<string, ChunkMeshRecord>) => {
      map.forEach((rec) => {
        if (rec.bounds.isEmpty() || !this.raycaster.ray.intersectsBox(rec.bounds)) {
          return;
        }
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

    const hit = bestHit as { x: number; y: number; z: number } | null;
    if (hit) {
      this.setSelectedBlock(hit.x, hit.y, hit.z);
      this.cb.onBlockPick(hit.x, hit.y, hit.z);
    }
  }

  // ---- RTS Camera & Input Handling ----

  private updateCameraTransform(): void {
    const horiz = Math.cos(this.pitch) * this.distance;
    const vert = Math.sin(this.pitch) * this.distance;
    this.camera.position.set(
      this.target.x + Math.sin(this.yaw) * horiz,
      this.target.y + vert,
      this.target.z + Math.cos(this.yaw) * horiz
    );
    this.camera.lookAt(this.target);
  }

  private panGround(dxScreen: number, dyScreen: number): void {
    const scale = Math.max(0.04, this.distance * 0.0022);
    const forwardX = -Math.sin(this.yaw);
    const forwardZ = -Math.cos(this.yaw);
    const rightX = Math.cos(this.yaw);
    const rightZ = -Math.sin(this.yaw);
    this.target.x += (-dxScreen * rightX + dyScreen * forwardX) * scale;
    this.target.z += (-dxScreen * rightZ + dyScreen * forwardZ) * scale;
    const maxPan = Math.max(24, this.primaryRadius + 16);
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
    if (e.button === 2 || (e.button === 0 && e.shiftKey)) {
      this.draggingMode = 'orbit';
    } else if (e.button === 0 || e.button === 1) {
      this.draggingMode = 'pan';
    }
    this.renderer.domElement.setPointerCapture?.(e.pointerId);
  };

  private onPointerMove = (e: PointerEvent): void => {
    if (this.draggingMode === 'none') return;
    const dx = e.clientX - this.lastPointerX;
    const dy = e.clientY - this.lastPointerY;
    this.lastPointerX = e.clientX;
    this.lastPointerY = e.clientY;
    if (Math.hypot(e.clientX - this.pointerDownX, e.clientY - this.pointerDownY) > 5) {
      this.pointerMoved = true;
    }
    if (this.draggingMode === 'orbit') {
      this.yaw -= dx * 0.007;
      this.pitch = Math.max(0.22, Math.min(1.52, this.pitch + dy * 0.006));
      this.updateCameraTransform();
    } else if (this.draggingMode === 'pan') {
      this.panGround(dx, dy);
    }
  };

  private onPointerUp = (e: PointerEvent): void => {
    const wasLeft = e.button === 0 && !e.shiftKey;
    const shouldPick = wasLeft && !this.pointerMoved;
    this.draggingMode = 'none';
    this.renderer.domElement.releasePointerCapture?.(e.pointerId);
    if (shouldPick) {
      this.pickBlockAtClientPoint(e.clientX, e.clientY);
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
    const k = e.key.toLowerCase();
    if (k === 'r') {
      this.resetCamera();
      return;
    }
    if (['w', 'a', 's', 'd', 'q', 'e', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright'].includes(k)) {
      this.keysDown.add(k);
    }
  };

  private onKeyUp = (e: KeyboardEvent): void => {
    this.keysDown.delete(e.key.toLowerCase());
  };

  private onWebGLContextLost = (e: Event): void => {
    e.preventDefault();
    this.cb.onContextLost(true);
  };

  private onWebGLContextRestored = (): void => {
    this.cb.onContextLost(false);
    this.rebuildAllChunkMeshes();
    this.rebuildPrimaryRing();
  };

  private handleResize = (): void => {
    if (this.disposed) return;
    const w = Math.max(320, this.container.clientWidth);
    const h = Math.max(240, this.container.clientHeight);
    this.camera.aspect = w / h;
    this.camera.updateProjectionMatrix();
    this.renderer.setSize(w, h, false);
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
    dom.addEventListener('webglcontextlost', this.onWebGLContextLost);
    dom.addEventListener('webglcontextrestored', this.onWebGLContextRestored);

    if (typeof ResizeObserver !== 'undefined') {
      this.resizeObserver = new ResizeObserver(() => this.handleResize());
      this.resizeObserver.observe(this.container);
    }
    window.addEventListener('resize', this.handleResize);
  }

  private loop = (): void => {
    if (this.disposed) return;
    this.rafId = window.requestAnimationFrame(this.loop);

    const now = performance.now();
    const dt = Math.min(0.1, (now - this.lastFrameTs) / 1000);
    this.lastFrameTs = now;

    if (this.keysDown.size > 0) {
      const speed = Math.max(14, this.distance * 0.75) * dt;
      let moveForward = 0;
      let moveRight = 0;
      if (this.keysDown.has('w') || this.keysDown.has('arrowup')) moveForward += 1;
      if (this.keysDown.has('s') || this.keysDown.has('arrowdown')) moveForward -= 1;
      if (this.keysDown.has('d') || this.keysDown.has('arrowright')) moveRight += 1;
      if (this.keysDown.has('a') || this.keysDown.has('arrowleft')) moveRight -= 1;
      if (this.keysDown.has('q')) this.yaw += 1.6 * dt;
      if (this.keysDown.has('e')) this.yaw -= 1.6 * dt;

      if (moveForward !== 0 || moveRight !== 0) {
        const fx = -Math.sin(this.yaw);
        const fz = -Math.cos(this.yaw);
        const rx = Math.cos(this.yaw);
        const rz = -Math.sin(this.yaw);
        this.target.x += (fx * moveForward + rx * moveRight) * speed;
        this.target.z += (fz * moveForward + rz * moveRight) * speed;
        const maxPan = Math.max(24, this.primaryRadius + 16);
        this.target.x = Math.max(-maxPan, Math.min(maxPan, this.target.x));
        this.target.z = Math.max(-maxPan, Math.min(maxPan, this.target.z));
      }
      this.updateCameraTransform();
    }

    this.renderer.render(this.scene, this.camera);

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
    this.cb.onStats({ chunks: this.chunks.size, visibleVoxels: voxels, fps: this.lastFps });
  }

  /** Complete GPU resource, RAF, ResizeObserver, and DOM event disposal (R4). */
  public dispose(): void {
    if (this.disposed) return;
    this.disposed = true;
    if (this.rafId) {
      window.cancelAnimationFrame(this.rafId);
      this.rafId = 0;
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
    dom.removeEventListener('webglcontextlost', this.onWebGLContextLost);
    dom.removeEventListener('webglcontextrestored', this.onWebGLContextRestored);
    window.removeEventListener('resize', this.handleResize);

    this.clearAllWorldMeshes();
    this.clearGroup(this.ringGroup, true);
    this.scene.remove(this.selectionMesh);
    this.sharedBoxGeo.dispose();
    this.sharedOpaqueMat.dispose();
    this.sharedTransMat.dispose();
    this.haloGeo.dispose();
    this.selectionGeo.dispose();
    this.selectionMat.dispose();
    this.renderer.dispose();
    if (dom.parentNode === this.container) {
      this.container.removeChild(dom);
    }
  }
}
