package com.general000.griddeck.ext.rts.service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;
import com.general000.griddeck.ext.rts.model.RtsPaletteEntry;

/**
 * Pure-Java Big-Endian binary protocol v2 codec for {@code ext.rts} (Spec §4.2).
 * <p>
 * Every frame begins with a uniform 6-byte business header:
 * {@code u8 protoVer(0x02) + u32 epoch + u8 reserved(0)}.
 * Core's {@code publishBinary(..., compress=true)} handles Deflate compression once on the async pool.
 */
public final class RtsBinaryCodec {

    public static final int PROTO_VERSION = 0x02;

    public static final byte OP_PALETTE = 0x01;
    public static final byte OP_CHUNK_VOXELS = 0x02;
    public static final byte OP_ENTITIES = 0x03;
    public static final byte OP_CHUNK_UNLOADED = 0x04;
    public static final byte OP_SLICE_VOXELS = 0x05;

    public static final int VOXEL_BYTES = 6;
    public static final int MAX_VOXELS_PER_PART = 4096;

    public static final class UnloadedChunkEntry {
        public final int cx;
        public final int cz;
        public final int reasonCode; // 1=unloaded, 2=loading, 3=quota_denied

        public UnloadedChunkEntry(int cx, int cz, int reasonCode) {
            this.cx = cx;
            this.cz = cz;
            this.reasonCode = reasonCode;
        }
    }

    public static final class DecodedHeader {
        public int protoVer;
        public int epoch;
        public int reserved;
    }

    private RtsBinaryCodec() {}

    private static void writeHeader(DataOutputStream dos, int epoch) throws IOException {
        dos.writeByte(PROTO_VERSION);
        dos.writeInt(epoch);
        dos.writeByte(0);
    }

    public static DecodedHeader readHeader(DataInputStream dis) throws IOException {
        DecodedHeader h = new DecodedHeader();
        h.protoVer = dis.readUnsignedByte();
        h.epoch = dis.readInt();
        h.reserved = dis.readUnsignedByte();
        return h;
    }

    /**
     * Encodes {@code OP_PALETTE (0x01)}:
     * {@code [6B header] u32 paletteRev, u8 isFullReset, u16 count, count * [u16 id, u8 cat, u8 flags, u8 r, u8 g, u8 b, u16 keyLen, utf8 key, u16 nameLen, utf8 displayName]}.
     */
    public static byte[] encodePalette(int epoch, int paletteRev, boolean isFullReset, List<RtsPaletteEntry> entries) {
        List<RtsPaletteEntry> list = entries == null ? Collections.<RtsPaletteEntry>emptyList() : entries;
        int count = Math.min(list.size(), 65535);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + count * 40);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            writeHeader(dos, epoch);
            dos.writeInt(paletteRev);
            dos.writeByte(isFullReset ? 1 : 0);
            dos.writeShort(count);
            for (int i = 0; i < count; i++) {
                RtsPaletteEntry e = list.get(i);
                dos.writeShort(e.id & 0xFFFF);
                dos.writeByte(e.category & 0xFF);
                dos.writeByte(e.flags & 0xFF);
                dos.writeByte((e.rgb >>> 16) & 0xFF);
                dos.writeByte((e.rgb >>> 8) & 0xFF);
                dos.writeByte(e.rgb & 0xFF);
                writeUtf16Len(dos, e.key);
                writeUtf16Len(dos, e.displayName);
            }
            dos.flush();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode OP_PALETTE", e);
        }
        return baos.toByteArray();
    }

    /**
     * Encodes {@code OP_CHUNK_VOXELS (0x02)} split losslessly into parts of at most {@value #MAX_VOXELS_PER_PART}
     * voxels each. Empty chunks still emit 1 part ({@code partIdx=0, partCount=1, voxelCount=0}) so the frontend
     * clears stale geometry atomically.
     */
    public static List<byte[]> encodeChunkVoxelsSplit(int epoch, int cx, int cz, int chunkRev,
        int requiredPaletteRev, byte[] packedVoxels) {

        int totalVoxels = packedVoxels == null ? 0 : (packedVoxels.length / VOXEL_BYTES);
        int partCount = Math.max(1, (totalVoxels + MAX_VOXELS_PER_PART - 1) / MAX_VOXELS_PER_PART);
        List<byte[]> parts = new ArrayList<byte[]>(partCount);

        for (int partIdx = 0; partIdx < partCount; partIdx++) {
            int startVoxel = partIdx * MAX_VOXELS_PER_PART;
            int count = Math.min(MAX_VOXELS_PER_PART, Math.max(0, totalVoxels - startVoxel));
            ByteArrayOutputStream baos = new ByteArrayOutputStream(28 + count * VOXEL_BYTES);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                writeHeader(dos, epoch);
                dos.writeInt(cx);
                dos.writeInt(cz);
                dos.writeInt(chunkRev);
                dos.writeInt(requiredPaletteRev);
                dos.writeShort(partIdx & 0xFFFF);
                dos.writeShort(partCount & 0xFFFF);
                dos.writeShort(count & 0xFFFF);
                if (count > 0) {
                    dos.write(packedVoxels, startVoxel * VOXEL_BYTES, count * VOXEL_BYTES);
                }
                dos.flush();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to encode OP_CHUNK_VOXELS", e);
            }
            parts.add(baos.toByteArray());
        }
        return parts;
    }

    /**
     * Encodes {@code OP_ENTITIES (0x03)} using integer anchor origin + relative float32 entity offsets and
     * relative int16 machine offsets to eliminate IEEE-754 float32 precision loss at large world coordinates.
     */
    public static byte[] encodeEntities(int epoch, int tickSeq, int originX, int originY, int originZ,
        List<RtsEntityMarker> entities, List<RtsMachineInfo> machines) {

        List<RtsEntityMarker> entList = entities == null ? Collections.<RtsEntityMarker>emptyList() : entities;
        List<RtsMachineInfo> machList = machines == null ? Collections.<RtsMachineInfo>emptyList() : machines;
        int entCount = Math.min(entList.size(), 65535);
        int machCount = Math.min(machList.size(), 65535);

        ByteArrayOutputStream baos = new ByteArrayOutputStream(32 + entCount * 36 + machCount * 9);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            writeHeader(dos, epoch);
            dos.writeInt(tickSeq);
            dos.writeInt(originX);
            dos.writeInt(originY);
            dos.writeInt(originZ);

            dos.writeShort(entCount);
            for (int i = 0; i < entCount; i++) {
                RtsEntityMarker e = entList.get(i);
                dos.writeInt(e.id);
                dos.writeByte(e.kind & 0xFF);
                dos.writeFloat((float) (e.worldX - originX));
                dos.writeFloat((float) (e.worldY - originY));
                dos.writeFloat((float) (e.worldZ - originZ));
                dos.writeFloat(e.yaw);
                writeUtf16Len(dos, e.name);
            }

            dos.writeShort(machCount);
            for (int i = 0; i < machCount; i++) {
                RtsMachineInfo m = machList.get(i);
                dos.writeShort(clampShort(m.x - originX));
                dos.writeShort(clampShort(m.y - originY));
                dos.writeShort(clampShort(m.z - originZ));
                dos.writeByte(machineKindCode(m.kind));
                dos.writeByte(m.statusCode & 0xFF);
                dos.writeByte(Math.max(0, Math.min(100, m.progressPct)));
            }
            dos.flush();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode OP_ENTITIES", e);
        }
        return baos.toByteArray();
    }

    /**
     * Encodes {@code OP_CHUNK_UNLOADED (0x04)} (sent Raw without compression):
     * authoritative full list of currently unloaded/loading/quota_denied chunks inside the session's cylinder.
     */
    public static byte[] encodeChunkUnloaded(int epoch, int stateRev, List<UnloadedChunkEntry> entries) {
        List<UnloadedChunkEntry> list = entries == null ? Collections.<UnloadedChunkEntry>emptyList() : entries;
        int count = Math.min(list.size(), 65535);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(16 + count * 9);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            writeHeader(dos, epoch);
            dos.writeInt(stateRev);
            dos.writeShort(count);
            for (int i = 0; i < count; i++) {
                UnloadedChunkEntry u = list.get(i);
                dos.writeInt(u.cx);
                dos.writeInt(u.cz);
                dos.writeByte(u.reasonCode & 0xFF);
            }
            dos.flush();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode OP_CHUNK_UNLOADED", e);
        }
        return baos.toByteArray();
    }

    /**
     * Encodes {@code OP_SLICE_VOXELS (0x05)} (D4-A on-demand Y-band cut fill) split into parts of <= 4096 voxels.
     */
    public static List<byte[]> encodeSliceVoxelsSplit(int epoch, int sliceSeq, int yMin, int yMax,
        int cx, int cz, int requiredPaletteRev, byte[] packedVoxels) {

        int totalVoxels = packedVoxels == null ? 0 : (packedVoxels.length / VOXEL_BYTES);
        int partCount = Math.max(1, (totalVoxels + MAX_VOXELS_PER_PART - 1) / MAX_VOXELS_PER_PART);
        List<byte[]> parts = new ArrayList<byte[]>(partCount);

        for (int partIdx = 0; partIdx < partCount; partIdx++) {
            int startVoxel = partIdx * MAX_VOXELS_PER_PART;
            int count = Math.min(MAX_VOXELS_PER_PART, Math.max(0, totalVoxels - startVoxel));
            ByteArrayOutputStream baos = new ByteArrayOutputStream(30 + count * VOXEL_BYTES);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                writeHeader(dos, epoch);
                dos.writeInt(sliceSeq);
                dos.writeByte(yMin & 0xFF);
                dos.writeByte(yMax & 0xFF);
                dos.writeInt(cx);
                dos.writeInt(cz);
                dos.writeInt(requiredPaletteRev);
                dos.writeShort(partIdx & 0xFFFF);
                dos.writeShort(partCount & 0xFFFF);
                dos.writeShort(count & 0xFFFF);
                if (count > 0) {
                    dos.write(packedVoxels, startVoxel * VOXEL_BYTES, count * VOXEL_BYTES);
                }
                dos.flush();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to encode OP_SLICE_VOXELS", e);
            }
            parts.add(baos.toByteArray());
        }
        return parts;
    }

    /** Filters a packed 6B-per-voxel chunk array to a tighter horizontal radius and optional pipe exclusion. */
    public static byte[] filterVoxelsForSession(byte[] packedVoxels, int dim, int cx, int cz,
        int centerX, int centerZ, int sessionRadius, boolean showPipes, RtsPaletteManager palette) {

        if (packedVoxels == null || packedVoxels.length < VOXEL_BYTES) {
            return new byte[0];
        }
        int count = packedVoxels.length / VOXEL_BYTES;
        ByteArrayOutputStream out = new ByteArrayOutputStream(packedVoxels.length);
        int baseX = cx << 4;
        int baseZ = cz << 4;
        for (int i = 0; i < count; i++) {
            int off = i * VOXEL_BYTES;
            int lx = packedVoxels[off] & 0xFF;
            int y = packedVoxels[off + 1] & 0xFF;
            int lz = packedVoxels[off + 2] & 0xFF;
            int paletteId = ((packedVoxels[off + 3] & 0xFF) << 8) | (packedVoxels[off + 4] & 0xFF);

            if (!RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, sessionRadius, dim, baseX + lx, y, baseZ + lz)) {
                continue;
            }
            if (!showPipes && palette != null && palette.isPipePaletteId(paletteId)) {
                continue;
            }
            out.write(packedVoxels, off, VOXEL_BYTES);
        }
        return out.toByteArray();
    }

    public static String readUtf16Len(DataInputStream dis) throws IOException {
        int len = dis.readUnsignedShort();
        if (len == 0) return "";
        byte[] buf = new byte[len];
        dis.readFully(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static void writeUtf16Len(DataOutputStream dos, String s) throws IOException {
        if (s == null || s.isEmpty()) {
            dos.writeShort(0);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(b.length, 65535);
        dos.writeShort(len);
        dos.write(b, 0, len);
    }

    public static int machineKindCode(String kind) {
        if ("multiblock".equals(kind)) return 1;
        if ("hatch".equals(kind)) return 2;
        if ("pipe".equals(kind)) return 3;
        if ("ae".equals(kind)) return 4;
        return 0;
    }

    private static int clampShort(int v) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
    }

    public static DataInputStream openReader(byte[] data) {
        return new DataInputStream(new ByteArrayInputStream(data));
    }
}
