package com.general000.griddeck.ext.rts.model;

import java.util.Collections;
import java.util.List;

/**
 * Immutable cached scan snapshot for a single 16x16 chunk column.
 * Each surface voxel is packed into 6 bytes: {@code [lx(u8), y(u8), lz(u8), paletteId(u16 BE), tint(u8)]}.
 */
public final class RtsChunkSnapshot {

    public static final int REASON_LOADED = 0;
    public static final int REASON_UNLOADED = 1;
    public static final int REASON_LOADING = 2;
    public static final int REASON_QUOTA_DENIED = 3;

    public final int dim;
    public final int chunkX;
    public final int chunkZ;
    public final long contentHash;
    public final int rev;
    public final int requiredPaletteRev;
    public final byte[] packedVoxels; // 6 * voxelCount bytes
    public final int voxelCount;
    public final List<RtsMachineInfo> machines;
    public final int unloadedReason;
    public final long scannedAtMs;

    public RtsChunkSnapshot(int dim, int chunkX, int chunkZ, long contentHash, int rev, int requiredPaletteRev,
        byte[] packedVoxels, int voxelCount, List<RtsMachineInfo> machines, int unloadedReason, long scannedAtMs) {
        this.dim = dim;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
        this.contentHash = contentHash;
        this.rev = rev;
        this.requiredPaletteRev = requiredPaletteRev;
        this.packedVoxels = packedVoxels == null ? new byte[0] : packedVoxels;
        this.voxelCount = Math.max(0, voxelCount);
        this.machines = machines == null ? Collections.<RtsMachineInfo>emptyList() : Collections.unmodifiableList(machines);
        this.unloadedReason = unloadedReason;
        this.scannedAtMs = scannedAtMs;
    }

    public static String chunkKey(int cx, int cz) {
        return cx + "," + cz;
    }
}
