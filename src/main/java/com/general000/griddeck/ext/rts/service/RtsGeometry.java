package com.general000.griddeck.ext.rts.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure-Java spatial geometry utilities implementing D3-B:
 * Horizontal cylinder {@code dx^2 + dz^2 <= r^2} (computed in {@code long} to prevent int overflow),
 * vertical bounds {@code 0 <= y <= 255}, negative-safe {@code floor} / bit-shift helpers.
 */
public final class RtsGeometry {

    public static final int MIN_Y = 0;
    public static final int MAX_Y = 255;
    /** Maximum valid Minecraft world coordinate (preventing world-border abuse & integer overflow). */
    public static final int MAX_WORLD_COORD = 29_999_984;

    public static boolean isValidWorldCoord(int x, int z) {
        return Math.abs((long) x) <= MAX_WORLD_COORD && Math.abs((long) z) <= MAX_WORLD_COORD;
    }

    public static final class ChunkCoord {
        public final int cx;
        public final int cz;
        public final long distSqFromCenter;

        public ChunkCoord(int cx, int cz, long distSqFromCenter) {
            this.cx = cx;
            this.cz = cz;
            this.distSqFromCenter = distSqFromCenter;
        }

        public String key() {
            return cx + "," + cz;
        }
    }

    private RtsGeometry() {}

    public static int floorBlock(double v) {
        int i = (int) v;
        return v < (double) i ? i - 1 : i;
    }

    public static int blockToChunk(int blockCoord) {
        return blockCoord >> 4;
    }

    public static int localInChunk(int blockCoord) {
        return blockCoord & 15;
    }

    /**
     * Exact D3-B cylinder containment check using 64-bit arithmetic (safe for extreme coordinates).
     */
    public static boolean isBlockInsideCylinder(int anchorDim, int centerX, int centerZ, int radius,
        int dim, int x, int y, int z) {
        if (dim != anchorDim || radius < 0 || y < MIN_Y || y > MAX_Y) {
            return false;
        }
        long dx = (long) x - (long) centerX;
        long dz = (long) z - (long) centerZ;
        long r = radius;
        return dx * dx + dz * dz <= r * r;
    }

    /**
     * Exact containment check for continuous entity coordinates (floored to block cell first).
     */
    public static boolean isEntityInsideCylinder(int anchorDim, int centerX, int centerZ, int radius,
        int dim, double wx, double wy, double wz) {
        if (Double.isNaN(wx) || Double.isNaN(wy) || Double.isNaN(wz)
            || Double.isInfinite(wx) || Double.isInfinite(wy) || Double.isInfinite(wz)) {
            return false;
        }
        return isBlockInsideCylinder(
            anchorDim, centerX, centerZ, radius,
            dim, floorBlock(wx), floorBlock(wy), floorBlock(wz));
    }

    /**
     * Returns true if at least one block column inside chunk {@code (cx, cz)} falls within the cylinder.
     */
    public static boolean chunkIntersectsCylinder(int centerX, int centerZ, int radius, int cx, int cz) {
        if (radius < 0) return false;
        long minX = ((long) cx) << 4;
        long maxX = minX + 15L;
        long minZ = ((long) cz) << 4;
        long maxZ = minZ + 15L;
        long nearestX = Math.max(minX, Math.min((long) centerX, maxX));
        long nearestZ = Math.max(minZ, Math.min((long) centerZ, maxZ));
        long dx = nearestX - (long) centerX;
        long dz = nearestZ - (long) centerZ;
        long r = radius;
        return dx * dx + dz * dz <= r * r;
    }

    /**
     * Enumerates all chunks intersecting the horizontal cylinder sorted strictly center-outward
     * so both chunk ticket allocation and surface scanning prioritize the center of the base first.
     */
    public static List<ChunkCoord> chunksInCylinderSorted(int centerX, int centerZ, int radius) {
        if (radius < 0) return Collections.emptyList();
        int minCx = (int) (((long) centerX - (long) radius) >> 4);
        int maxCx = (int) (((long) centerX + (long) radius) >> 4);
        int minCz = (int) (((long) centerZ - (long) radius) >> 4);
        int maxCz = (int) (((long) centerZ + (long) radius) >> 4);
        List<ChunkCoord> out = new ArrayList<ChunkCoord>();
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                if (chunkIntersectsCylinder(centerX, centerZ, radius, cx, cz)) {
                    long midX = (((long) cx) << 4) + 8L;
                    long midZ = (((long) cz) << 4) + 8L;
                    long dx = midX - (long) centerX;
                    long dz = midZ - (long) centerZ;
                    out.add(new ChunkCoord(cx, cz, dx * dx + dz * dz));
                }
            }
        }
        Collections.sort(out, new Comparator<ChunkCoord>() {
            @Override
            public int compare(ChunkCoord a, ChunkCoord b) {
                int c = Long.compare(a.distSqFromCenter, b.distSqFromCenter);
                if (c != 0) return c;
                c = Integer.compare(a.cx, b.cx);
                return c != 0 ? c : Integer.compare(a.cz, b.cz);
            }
        });
        return out;
    }

    /** Maps fixed node tier (1/2/3) to base radius (16/32/64). */
    public static int radiusForTier(int tier) {
        if (tier >= 3) return 64;
        if (tier == 2) return 32;
        return 16;
    }
}
