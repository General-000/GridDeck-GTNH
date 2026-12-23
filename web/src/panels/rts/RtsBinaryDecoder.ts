import { BinaryFrame } from '../../core/protocol';

export const RTS_PROTO_VER = 0x02;
export const OP_PALETTE = 0x01;
export const OP_CHUNK_VOXELS = 0x02;
export const OP_ENTITIES = 0x03;
export const OP_CHUNK_UNLOADED = 0x04;
export const OP_SLICE_VOXELS = 0x05;

export const CAT_TERRAIN = 0;
export const CAT_BUILDING = 1;
export const CAT_MACHINE = 2;
export const CAT_MULTIBLOCK = 3;
export const CAT_PIPE = 4;
export const CAT_AE = 5;
export const CAT_FLUID = 6;
export const CAT_NODE = 7;

export interface RtsAnchorInfo {
  anchorId: string;
  kind: 'fixed' | 'mobile';
  ownerExt: string;
  ownerPlayer?: string;
  name: string;
  tier: number;
  radius: number;
  dim: number;
  x: number;
  y: number;
  z: number;
  hasChunkLoader: boolean;
  virtual?: boolean;
  loaded: boolean;
  active: boolean;
  loadedChunks: number;
  forcedChunks: number;
  unloadedChunks: number;
  voxelCount: number;
  machineCount: number;
  faultCount: number;
  generation?: number;
  updatedAt?: number;
  modules?: string[]; // ["mallet", "tool", "aelink"]
}

export interface RtsMachineInfo {
  x: number;
  y: number;
  z: number;
  kind: 'multiblock' | 'machine' | 'hatch' | 'pipe' | 'ae' | string;
  metaTileId: number;
  displayName: string;
  enName: string;
  iconKey?: string;
  facing: string;
  color: number;
  status: 'running' | 'idle' | 'warning' | 'error' | 'disabled' | 'pipe' | string;
  statusCode: number;
  progress: number;
  maxProgress: number;
  progressPct: number;
  storedEU: string;
  euCapacity: string;
  eut: string;
  multiblock: boolean;
  structureValid: boolean;
  repairStatus: number;
  idealStatus: number;
  errorDisplayId: number;
  recipeMessage?: string;
  shutDownReason?: string;
  wasShutdown: boolean;
  ownerName?: string;
  // RTS-2 fields
  muffled?: boolean;
  privateAccess?: boolean;
  supportsBatch?: boolean;
  batchMode?: boolean;
  supportsModeSwitch?: boolean;
  machineMode?: number;
  voidingMode?: string;
  hasMaintenanceChecks?: boolean;
  maintMissing?: string[];
}

export interface RtsControlResult {
  x: number;
  y: number;
  z: number;
  ok: boolean;
  code: string;
  message: string;
  newStatus?: string;
}

export interface RtsMarkerInfo {
  id: string;
  anchorId?: string;
  kind: 'rally' | 'alert' | 'zone';
  name: string;
  color: string;
  dim: number;
  x: number;
  y: number;
  z: number;
  x2: number;
  z2: number;
  radius: number;
  owner?: string;
  ownerExt?: string;
  createdAt?: number;
}

export interface RtsBlockInspect {
  dim: number;
  x: number;
  y: number;
  z: number;
  regName: string;
  meta: number;
  displayName: string;
  enName: string;
  iconKey?: string;
  category: string;
  rgb: number;
  air: boolean;
  machine?: RtsMachineInfo | null;
}

export interface RtsSettings {
  maxRadius: number;
  maxMobileRadius: number;
  maxForcedChunksPerNode: number;
  maxForcedChunksGlobal: number;
  allowPersistentChunkLoading: boolean;
  sessionBinaryBudgetBytesPerSec: number;
  requireNodeToolModules: boolean;
  allowRemoteMaintenanceFix: boolean;
  maxBatchControlCount: number;
}

export interface RtsPaletteEntry {
  id: number;
  category: number;
  flags: number;
  r: number;
  g: number;
  b: number;
  key: string;
  displayName: string;
}

export interface RtsEntityMarker {
  id: number;
  kind: number; // 0=player, 1=mob, 2=animal, 3=item, 4=other
  worldX: number;
  worldY: number;
  worldZ: number;
  yaw: number;
  name: string;
}

export interface RtsMachineOverlay {
  worldX: number;
  worldY: number;
  worldZ: number;
  kindCode: number; // 0=machine, 1=multiblock, 2=hatch, 3=pipe, 4=ae
  statusCode: number; // 0=idle, 1=running, 2=warning, 3=error, 4=disabled, 5=pipe
  progressPct: number;
}

export interface UnloadedChunkInfo {
  cx: number;
  cz: number;
  reasonCode: number; // 1=unloaded, 2=loading, 3=quota_denied
}

export interface RtsDecoderCallbacks {
  onPaletteUpdated: (palette: Map<number, RtsPaletteEntry>, rev: number, fullReset: boolean) => void;
  onChunkVoxels: (cx: number, cz: number, chunkRev: number, packedVoxels: Uint8Array) => void;
  onSliceVoxels: (sliceSeq: number, yMin: number, yMax: number, cx: number, cz: number, packedVoxels: Uint8Array) => void;
  onEntities: (entities: RtsEntityMarker[], machines: RtsMachineOverlay[]) => void;
  onUnloadedChunks: (chunks: UnloadedChunkInfo[]) => void;
  onNeedResync: () => void;
}

interface PartBuffer {
  cx: number;
  cz: number;
  rev: number;
  requiredPaletteRev: number;
  partCount: number;
  parts: Map<number, Uint8Array>;
  createdAt: number;
  // Slice-only fields
  sliceSeq?: number;
  yMin?: number;
  yMax?: number;
}

const textDecoder = new TextDecoder('utf-8');

function readUtf16Len(dv: DataView, bytes: Uint8Array, offset: number): [string, number] {
  const len = dv.getUint16(offset, false);
  const start = offset + 2;
  const end = Math.min(bytes.byteLength, start + len);
  const str = len > 0 ? textDecoder.decode(bytes.subarray(start, end)) : '';
  return [str, end];
}

function concatParts(partCount: number, parts: Map<number, Uint8Array>): Uint8Array {
  let total = 0;
  for (let i = 0; i < partCount; i++) {
    const p = parts.get(i);
    if (p) total += p.byteLength;
  }
  const out = new Uint8Array(total);
  let pos = 0;
  for (let i = 0; i < partCount; i++) {
    const p = parts.get(i);
    if (p && p.byteLength > 0) {
      out.set(p, pos);
      pos += p.byteLength;
    }
  }
  return out;
}

/**
 * Decodes GridDeck RTS binary protocol v2 frames (Op 0x01..0x05), enforces epoch & palette ordering,
 * reassembles multi-part chunks atomically, and triggers self-healing reconciliation on sequence gaps.
 */
export class RtsBinaryDecoder {
  public readonly viewId: string;
  public readonly epoch: number;
  public paletteRev = 0;
  public readonly palette = new Map<number, RtsPaletteEntry>();
  public readonly knownChunks = new Map<string, number>();

  private readonly cb: RtsDecoderCallbacks;
  private lastSeq = -1;
  private lastResyncReqMs = 0;
  private latestSliceSeq = 0;
  private readonly chunkPartBuffers = new Map<string, PartBuffer>();
  private readonly waitingPaletteChunks: Array<{ cx: number; cz: number; rev: number; reqPal: number; data: Uint8Array }> = [];
  private readonly slicePartBuffers = new Map<string, PartBuffer>();

  constructor(viewId: string, epoch: number, cb: RtsDecoderCallbacks) {
    this.viewId = viewId;
    this.epoch = epoch;
    this.cb = cb;
  }

  public getKnownChunksObject(): Record<string, number> {
    const obj: Record<string, number> = {};
    this.knownChunks.forEach((rev, k) => { obj[k] = rev; });
    return obj;
  }

  public handleFrame = (frame: BinaryFrame): void => {
    const payload = frame.payload;
    if (!payload || payload.byteLength < 6) return;

    // Sequence gap detection for automatic reconciliation (R9)
    if (this.lastSeq >= 0 && frame.seq > this.lastSeq + 1) {
      this.requestResyncThrottled();
    }
    if (frame.seq > this.lastSeq) {
      this.lastSeq = frame.seq;
    }

    const dv = new DataView(payload.buffer, payload.byteOffset, payload.byteLength);
    const protoVer = dv.getUint8(0);
    const frameEpoch = dv.getUint32(1, false);
    if (protoVer !== RTS_PROTO_VER || frameEpoch !== this.epoch) {
      return; // Discard stale-epoch or incompatible frames cleanly
    }

    switch (frame.op) {
      case OP_PALETTE:
        this.decodePalette(dv, payload);
        break;
      case OP_CHUNK_VOXELS:
        this.decodeChunkVoxels(dv, payload);
        break;
      case OP_ENTITIES:
        this.decodeEntities(dv, payload);
        break;
      case OP_CHUNK_UNLOADED:
        this.decodeUnloaded(dv);
        break;
      case OP_SLICE_VOXELS:
        this.decodeSliceVoxels(dv, payload);
        break;
      default:
        break;
    }
  };

  private decodePalette(dv: DataView, bytes: Uint8Array): void {
    if (bytes.byteLength < 13) return;
    let off = 6;
    const rev = dv.getUint32(off, false); off += 4;
    const isFullReset = dv.getUint8(off) !== 0; off += 1;
    const count = dv.getUint16(off, false); off += 2;

    if (isFullReset) {
      this.palette.clear();
    }
    for (let i = 0; i < count; i++) {
      if (off + 7 > bytes.byteLength) break;
      const id = dv.getUint16(off, false); off += 2;
      const category = dv.getUint8(off++);
      const flags = dv.getUint8(off++);
      const r = dv.getUint8(off++);
      const g = dv.getUint8(off++);
      const b = dv.getUint8(off++);
      const [key, next1] = readUtf16Len(dv, bytes, off);
      off = next1;
      const [displayName, next2] = readUtf16Len(dv, bytes, off);
      off = next2;
      this.palette.set(id, { id, category, flags, r, g, b, key, displayName });
    }
    if (rev > this.paletteRev || isFullReset) {
      this.paletteRev = rev;
    }
    this.cb.onPaletteUpdated(this.palette, this.paletteRev, isFullReset);

    // Flush any chunks waiting on this palette revision
    if (this.waitingPaletteChunks.length > 0) {
      const remaining: typeof this.waitingPaletteChunks = [];
      for (const item of this.waitingPaletteChunks) {
        if (item.reqPal <= this.paletteRev) {
          this.commitChunk(item.cx, item.cz, item.rev, item.data);
        } else {
          remaining.push(item);
        }
      }
      this.waitingPaletteChunks.length = 0;
      this.waitingPaletteChunks.push(...remaining);
    }
  }

  private decodeChunkVoxels(dv: DataView, bytes: Uint8Array): void {
    if (bytes.byteLength < 28) return;
    let off = 6;
    const cx = dv.getInt32(off, false); off += 4;
    const cz = dv.getInt32(off, false); off += 4;
    const chunkRev = dv.getUint32(off, false); off += 4;
    const reqPalRev = dv.getUint32(off, false); off += 4;
    const partIdx = dv.getUint16(off, false); off += 2;
    const partCount = dv.getUint16(off, false); off += 2;
    const voxelCount = dv.getUint16(off, false); off += 2;

    const neededBytes = voxelCount * 6;
    if (off + neededBytes > bytes.byteLength || partCount <= 0) return;

    const slice = bytes.slice(off, off + neededBytes);
    let merged: Uint8Array | null = null;

    if (partCount === 1) {
      merged = slice;
    } else {
      const bufKey = `${cx},${cz}@${chunkRev}`;
      let buf = this.chunkPartBuffers.get(bufKey);
      if (!buf) {
        buf = { cx, cz, rev: chunkRev, requiredPaletteRev: reqPalRev, partCount, parts: new Map(), createdAt: Date.now() };
        this.chunkPartBuffers.set(bufKey, buf);
      }
      buf.parts.set(partIdx, slice);
      if (buf.parts.size >= buf.partCount) {
        this.chunkPartBuffers.delete(bufKey);
        merged = concatParts(buf.partCount, buf.parts);
      }
      this.pruneStaleBuffers(this.chunkPartBuffers);
    }

    if (merged !== null) {
      if (reqPalRev > this.paletteRev) {
        this.waitingPaletteChunks.push({ cx, cz, rev: chunkRev, reqPal: reqPalRev, data: merged });
        this.requestResyncThrottled();
      } else {
        this.commitChunk(cx, cz, chunkRev, merged);
      }
    }
  }

  private commitChunk(cx: number, cz: number, rev: number, data: Uint8Array): void {
    const key = `${cx},${cz}`;
    const prevRev = this.knownChunks.get(key) || 0;
    if (rev < prevRev) return;
    this.knownChunks.set(key, rev);
    this.cb.onChunkVoxels(cx, cz, rev, data);
  }

  private decodeEntities(dv: DataView, bytes: Uint8Array): void {
    if (bytes.byteLength < 24) return;
    let off = 6;
    off += 4; // tickSeq
    const originX = dv.getInt32(off, false); off += 4;
    const originY = dv.getInt32(off, false); off += 4;
    const originZ = dv.getInt32(off, false); off += 4;

    const entCount = dv.getUint16(off, false); off += 2;
    const entities: RtsEntityMarker[] = [];
    for (let i = 0; i < entCount; i++) {
      if (off + 23 > bytes.byteLength) break;
      const id = dv.getInt32(off, false); off += 4;
      const kind = dv.getUint8(off++);
      const relX = dv.getFloat32(off, false); off += 4;
      const relY = dv.getFloat32(off, false); off += 4;
      const relZ = dv.getFloat32(off, false); off += 4;
      const yaw = dv.getFloat32(off, false); off += 4;
      const [name, next] = readUtf16Len(dv, bytes, off);
      off = next;
      entities.push({
        id,
        kind,
        worldX: originX + relX,
        worldY: originY + relY,
        worldZ: originZ + relZ,
        yaw,
        name
      });
    }

    const machines: RtsMachineOverlay[] = [];
    if (off + 2 <= bytes.byteLength) {
      const machCount = dv.getUint16(off, false); off += 2;
      for (let i = 0; i < machCount; i++) {
        if (off + 9 > bytes.byteLength) break;
        const rx = dv.getInt16(off, false); off += 2;
        const ry = dv.getInt16(off, false); off += 2;
        const rz = dv.getInt16(off, false); off += 2;
        const kindCode = dv.getUint8(off++);
        const statusCode = dv.getUint8(off++);
        const progressPct = dv.getUint8(off++);
        machines.push({
          worldX: originX + rx,
          worldY: originY + ry,
          worldZ: originZ + rz,
          kindCode,
          statusCode,
          progressPct
        });
      }
    }
    this.cb.onEntities(entities, machines);
  }

  private decodeUnloaded(dv: DataView): void {
    if (dv.byteLength < 12) return;
    let off = 6;
    off += 4; // stateRev
    const count = dv.getUint16(off, false); off += 2;
    const list: UnloadedChunkInfo[] = [];
    for (let i = 0; i < count; i++) {
      if (off + 9 > dv.byteLength) break;
      const cx = dv.getInt32(off, false); off += 4;
      const cz = dv.getInt32(off, false); off += 4;
      const reasonCode = dv.getUint8(off++);
      list.push({ cx, cz, reasonCode });
    }
    this.cb.onUnloadedChunks(list);
  }

  private decodeSliceVoxels(dv: DataView, bytes: Uint8Array): void {
    if (bytes.byteLength < 30) return;
    let off = 6;
    const sliceSeq = dv.getUint32(off, false); off += 4;
    const yMin = dv.getUint8(off++);
    const yMax = dv.getUint8(off++);
    const cx = dv.getInt32(off, false); off += 4;
    const cz = dv.getInt32(off, false); off += 4;
    const reqPalRev = dv.getUint32(off, false); off += 4;
    const partIdx = dv.getUint16(off, false); off += 2;
    const partCount = dv.getUint16(off, false); off += 2;
    const voxelCount = dv.getUint16(off, false); off += 2;

    if (sliceSeq < this.latestSliceSeq) return;
    if (sliceSeq > this.latestSliceSeq) {
      this.latestSliceSeq = sliceSeq;
      this.slicePartBuffers.clear();
    }

    const neededBytes = voxelCount * 6;
    if (off + neededBytes > bytes.byteLength || partCount <= 0) return;
    const slice = bytes.slice(off, off + neededBytes);

    let merged: Uint8Array | null = null;
    if (partCount === 1) {
      merged = slice;
    } else {
      const bufKey = `${sliceSeq}:${cx},${cz}`;
      let buf = this.slicePartBuffers.get(bufKey);
      if (!buf) {
        buf = {
          cx, cz, rev: sliceSeq, requiredPaletteRev: reqPalRev, partCount,
          parts: new Map(), createdAt: Date.now(), sliceSeq, yMin, yMax
        };
        this.slicePartBuffers.set(bufKey, buf);
      }
      buf.parts.set(partIdx, slice);
      if (buf.parts.size >= buf.partCount) {
        this.slicePartBuffers.delete(bufKey);
        merged = concatParts(buf.partCount, buf.parts);
      }
    }

    if (merged !== null) {
      if (reqPalRev > this.paletteRev) {
        this.requestResyncThrottled();
      }
      this.cb.onSliceVoxels(sliceSeq, yMin, yMax, cx, cz, merged);
    }
  }

  private pruneStaleBuffers(map: Map<string, PartBuffer>): void {
    const now = Date.now();
    map.forEach((buf, k) => {
      if (now - buf.createdAt > 8000) {
        map.delete(k);
        this.requestResyncThrottled();
      }
    });
  }

  private requestResyncThrottled(): void {
    const now = Date.now();
    if (now - this.lastResyncReqMs > 1500) {
      this.lastResyncReqMs = now;
      this.cb.onNeedResync();
    }
  }

  public dispose(): void {
    this.chunkPartBuffers.clear();
    this.slicePartBuffers.clear();
    this.waitingPaletteChunks.length = 0;
    this.palette.clear();
    this.knownChunks.clear();
  }
}
