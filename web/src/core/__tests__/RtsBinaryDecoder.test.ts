import { describe, expect, it, vi } from 'vitest';
import { BinaryFrame } from '../protocol';
import {
  OP_CHUNK_UNLOADED,
  OP_CHUNK_VOXELS,
  OP_ENTITIES,
  OP_PALETTE,
  OP_SLICE_VOXELS,
  RTS_PROTO_VER,
  RtsBinaryDecoder,
  RtsDecoderCallbacks,
  RtsEntityMarker,
  RtsMachineOverlay,
  RtsPaletteEntry,
  UnloadedChunkInfo
} from '../../panels/rts/RtsBinaryDecoder';

const textEncoder = new TextEncoder();

function makeFrame(op: number, seq: number, payload: Uint8Array): BinaryFrame {
  return {
    version: 1,
    op,
    channel: 1,
    seq,
    flags: 0,
    deflated: false,
    lastChunk: true,
    payload
  };
}

function writeHeader(dv: DataView, epoch: number, protoVer = RTS_PROTO_VER): void {
  dv.setUint8(0, protoVer);
  dv.setUint32(1, epoch, false);
  dv.setUint8(5, 0);
}

function buildPalettePayload(
  epoch: number,
  rev: number,
  isFullReset: boolean,
  entries: Array<{ id: number; cat: number; flags: number; r: number; g: number; b: number; key: string; name: string }>
): Uint8Array {
  const encoded = entries.map((e) => ({
    ...e,
    keyBytes: textEncoder.encode(e.key),
    nameBytes: textEncoder.encode(e.name)
  }));
  let size = 13;
  for (const e of encoded) {
    size += 7 + 2 + e.keyBytes.byteLength + 2 + e.nameBytes.byteLength;
  }
  const out = new Uint8Array(size);
  const dv = new DataView(out.buffer);
  writeHeader(dv, epoch);
  let off = 6;
  dv.setUint32(off, rev, false); off += 4;
  dv.setUint8(off, isFullReset ? 1 : 0); off += 1;
  dv.setUint16(off, encoded.length, false); off += 2;
  for (const e of encoded) {
    dv.setUint16(off, e.id, false); off += 2;
    dv.setUint8(off++, e.cat);
    dv.setUint8(off++, e.flags);
    dv.setUint8(off++, e.r);
    dv.setUint8(off++, e.g);
    dv.setUint8(off++, e.b);
    dv.setUint16(off, e.keyBytes.byteLength, false); off += 2;
    out.set(e.keyBytes, off); off += e.keyBytes.byteLength;
    dv.setUint16(off, e.nameBytes.byteLength, false); off += 2;
    out.set(e.nameBytes, off); off += e.nameBytes.byteLength;
  }
  return out;
}

function buildChunkPayload(
  epoch: number,
  cx: number,
  cz: number,
  chunkRev: number,
  reqPalRev: number,
  partIdx: number,
  partCount: number,
  voxelBytes: Uint8Array
): Uint8Array {
  const voxelCount = Math.floor(voxelBytes.byteLength / 6);
  const out = new Uint8Array(28 + voxelBytes.byteLength);
  const dv = new DataView(out.buffer);
  writeHeader(dv, epoch);
  let off = 6;
  dv.setInt32(off, cx, false); off += 4;
  dv.setInt32(off, cz, false); off += 4;
  dv.setUint32(off, chunkRev, false); off += 4;
  dv.setUint32(off, reqPalRev, false); off += 4;
  dv.setUint16(off, partIdx, false); off += 2;
  dv.setUint16(off, partCount, false); off += 2;
  dv.setUint16(off, voxelCount, false); off += 2;
  out.set(voxelBytes, off);
  return out;
}

function buildSlicePayload(
  epoch: number,
  sliceSeq: number,
  yMin: number,
  yMax: number,
  cx: number,
  cz: number,
  reqPalRev: number,
  partIdx: number,
  partCount: number,
  voxelBytes: Uint8Array
): Uint8Array {
  const voxelCount = Math.floor(voxelBytes.byteLength / 6);
  const out = new Uint8Array(30 + voxelBytes.byteLength);
  const dv = new DataView(out.buffer);
  writeHeader(dv, epoch);
  let off = 6;
  dv.setUint32(off, sliceSeq, false); off += 4;
  dv.setUint8(off++, yMin);
  dv.setUint8(off++, yMax);
  dv.setInt32(off, cx, false); off += 4;
  dv.setInt32(off, cz, false); off += 4;
  dv.setUint32(off, reqPalRev, false); off += 4;
  dv.setUint16(off, partIdx, false); off += 2;
  dv.setUint16(off, partCount, false); off += 2;
  dv.setUint16(off, voxelCount, false); off += 2;
  out.set(voxelBytes, off);
  return out;
}

function createCallbacks() {
  return {
    onPaletteUpdated: vi.fn<(palette: Map<number, RtsPaletteEntry>, rev: number, fullReset: boolean) => void>(),
    onChunkVoxels: vi.fn<(cx: number, cz: number, chunkRev: number, packedVoxels: Uint8Array) => void>(),
    onSliceVoxels: vi.fn<(sliceSeq: number, yMin: number, yMax: number, cx: number, cz: number, packedVoxels: Uint8Array) => void>(),
    onEntities: vi.fn<(entities: RtsEntityMarker[], machines: RtsMachineOverlay[]) => void>(),
    onUnloadedChunks: vi.fn<(chunks: UnloadedChunkInfo[]) => void>(),
    onNeedResync: vi.fn<() => void>()
  } satisfies RtsDecoderCallbacks;
}

describe('RtsBinaryDecoder', () => {
  it('ignores truncated frames, wrong protocol versions, and stale epochs', () => {
    const cb = createCallbacks();
    const decoder = new RtsBinaryDecoder('view-1', 42, cb);

    // Too short (< 6 bytes)
    decoder.handleFrame(makeFrame(OP_PALETTE, 1, new Uint8Array([1, 2, 3])));
    // Wrong epoch (99 != 42)
    decoder.handleFrame(makeFrame(OP_PALETTE, 2, buildPalettePayload(99, 1, true, [])));
    // Wrong protoVer (0x01 != 0x02)
    const badProto = buildPalettePayload(42, 1, true, []);
    badProto[0] = 0x01;
    decoder.handleFrame(makeFrame(OP_PALETTE, 3, badProto));
    // Truncated palette frame (< 13 bytes)
    const shortPal = new Uint8Array(10);
    writeHeader(new DataView(shortPal.buffer), 42);
    decoder.handleFrame(makeFrame(OP_PALETTE, 4, shortPal));

    expect(cb.onPaletteUpdated).not.toHaveBeenCalled();
    expect(cb.onChunkVoxels).not.toHaveBeenCalled();
  });

  it('decodes UTF-8 palette entries and gates chunks waiting for newer palette revisions', () => {
    const cb = createCallbacks();
    const decoder = new RtsBinaryDecoder('view-1', 7, cb);

    // Chunk arrives BEFORE palette rev 2 -> buffered & requests resync
    const vox = new Uint8Array([1, 2, 3, 4, 5, 6]);
    decoder.handleFrame(makeFrame(OP_CHUNK_VOXELS, 1, buildChunkPayload(7, -3, 5, 10, 2, 0, 1, vox)));
    expect(cb.onChunkVoxels).not.toHaveBeenCalled();
    expect(cb.onNeedResync).toHaveBeenCalledTimes(1);

    // Palette rev 2 arrives -> flushes buffered chunk immediately
    const palPayload = buildPalettePayload(7, 2, true, [
      { id: 1, cat: 3, flags: 1, r: 229, g: 169, b: 60, key: 'gt:ebf', name: '电力高炉' }
    ]);
    decoder.handleFrame(makeFrame(OP_PALETTE, 2, palPayload));

    expect(cb.onPaletteUpdated).toHaveBeenCalledTimes(1);
    expect(decoder.palette.get(1)?.displayName).toBe('电力高炉');
    expect(cb.onChunkVoxels).toHaveBeenCalledTimes(1);
    expect(cb.onChunkVoxels).toHaveBeenCalledWith(-3, 5, 10, vox);
    expect(decoder.getKnownChunksObject()).toEqual({ '-3,5': 10 });

    // Older chunk revision (rev 9 < 10) must be ignored
    decoder.handleFrame(makeFrame(OP_CHUNK_VOXELS, 3, buildChunkPayload(7, -3, 5, 9, 2, 0, 1, vox)));
    expect(cb.onChunkVoxels).toHaveBeenCalledTimes(1);
  });

  it('reassembles multi-part chunks atomically even when parts arrive out of order', () => {
    const cb = createCallbacks();
    const decoder = new RtsBinaryDecoder('view-mp', 11, cb);

    decoder.handleFrame(makeFrame(OP_PALETTE, 1, buildPalettePayload(11, 1, true, [])));

    const part1 = new Uint8Array([10, 11, 12, 13, 14, 15]);
    const part0 = new Uint8Array([1, 2, 3, 4, 5, 6]);

    // Part 1 arrives before Part 0
    decoder.handleFrame(makeFrame(OP_CHUNK_VOXELS, 2, buildChunkPayload(11, 2, -4, 5, 1, 1, 2, part1)));
    expect(cb.onChunkVoxels).not.toHaveBeenCalled();

    decoder.handleFrame(makeFrame(OP_CHUNK_VOXELS, 3, buildChunkPayload(11, 2, -4, 5, 1, 0, 2, part0)));
    expect(cb.onChunkVoxels).toHaveBeenCalledTimes(1);
    const merged = cb.onChunkVoxels.mock.calls[0][3];
    expect(Array.from(merged)).toEqual([1, 2, 3, 4, 5, 6, 10, 11, 12, 13, 14, 15]);
  });

  it('decodes entities + machine overlays, unloaded chunks, slices, and detects sequence gaps', () => {
    const cb = createCallbacks();
    const decoder = new RtsBinaryDecoder('view-all', 5, cb);

    // Entities + machine overlay frame at origin (100, 64, -200)
    const nameBytes = textEncoder.encode('Steve');
    const entPayload = new Uint8Array(6 + 16 + 2 + 21 + 2 + nameBytes.byteLength + 2 + 9);
    const edv = new DataView(entPayload.buffer);
    writeHeader(edv, 5);
    let off = 6;
    edv.setUint32(off, 1, false); off += 4;
    edv.setInt32(off, 100, false); off += 4;
    edv.setInt32(off, 64, false); off += 4;
    edv.setInt32(off, -200, false); off += 4;
    edv.setUint16(off, 1, false); off += 2; // 1 entity
    edv.setInt32(off, 9001, false); off += 4;
    edv.setUint8(off++, 0); // player
    edv.setFloat32(off, 2.5, false); off += 4;
    edv.setFloat32(off, 1.0, false); off += 4;
    edv.setFloat32(off, -3.5, false); off += 4;
    edv.setFloat32(off, 90.0, false); off += 4;
    edv.setUint16(off, nameBytes.byteLength, false); off += 2;
    entPayload.set(nameBytes, off); off += nameBytes.byteLength;
    edv.setUint16(off, 1, false); off += 2; // 1 machine
    edv.setInt16(off, -10, false); off += 2;
    edv.setInt16(off, 3, false); off += 2;
    edv.setInt16(off, 4, false); off += 2;
    edv.setUint8(off++, 1); // multiblock
    edv.setUint8(off++, 1); // running
    edv.setUint8(off++, 75); // progressPct

    decoder.handleFrame(makeFrame(OP_ENTITIES, 1, entPayload));
    expect(cb.onEntities).toHaveBeenCalledTimes(1);
    const [entities, machines] = cb.onEntities.mock.calls[0];
    expect(entities[0]).toMatchObject({ id: 9001, name: 'Steve', worldX: 102.5, worldY: 65, worldZ: -203.5 });
    expect(machines[0]).toEqual({
      worldX: 90,
      worldY: 67,
      worldZ: -196,
      kindCode: 1,
      statusCode: 1,
      progressPct: 75
    });

    // Unloaded chunks with a sequence gap (seq 1 -> 5 triggers onNeedResync)
    const unl = new Uint8Array(12 + 9);
    const udv = new DataView(unl.buffer);
    writeHeader(udv, 5);
    udv.setUint32(6, 1, false);
    udv.setUint16(10, 1, false);
    udv.setInt32(12, -8, false);
    udv.setInt32(16, 12, false);
    udv.setUint8(20, 3); // quota_denied
    decoder.handleFrame(makeFrame(OP_CHUNK_UNLOADED, 5, unl));
    expect(cb.onNeedResync).toHaveBeenCalledTimes(1);
    expect(cb.onUnloadedChunks).toHaveBeenCalledWith([{ cx: -8, cz: 12, reasonCode: 3 }]);

    // Slice voxels: newer sliceSeq 2 commits, older sliceSeq 1 is dropped
    const sVox = new Uint8Array([9, 8, 7, 6, 5, 4]);
    decoder.handleFrame(makeFrame(OP_SLICE_VOXELS, 6, buildSlicePayload(5, 2, 50, 70, 0, 0, 0, 0, 1, sVox)));
    decoder.handleFrame(makeFrame(OP_SLICE_VOXELS, 7, buildSlicePayload(5, 1, 50, 70, 0, 0, 0, 0, 1, sVox)));
    expect(cb.onSliceVoxels).toHaveBeenCalledTimes(1);
    expect(cb.onSliceVoxels).toHaveBeenCalledWith(2, 50, 70, 0, 0, sVox);

    decoder.dispose();
    expect(decoder.palette.size).toBe(0);
    expect(decoder.knownChunks.size).toBe(0);
  });
});
