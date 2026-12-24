package com.general000.griddeck.core.util;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;

/**
 * Fair, dimension-balanced TileEntity scanner over loaded chunks ({@code ChunkProviderServer.loadedChunks}
 * -&gt; {@code chunk.chunkTileEntityMap.values()}).
 *
 * <p>Unlike {@code world.loadedTileEntityList}, scanning chunk TileEntity maps discovers ALL loaded
 * TileEntities including non-ticking ({@code canUpdate() == false}) AE2 {@code TileCableBus},
 * {@code AEBaseTile}, and passive Storage Drawers / Functional Storage tiles.
 *
 * <p>Uses water-filling per-dimension budgeting ({@code maxPerDim = remainingBudget / activeDimCount},
 * automatically redistributing unused budget from sparse dimensions) so Personal Dimensions (e.g. DIM 180)
 * and space stations are never starved by a heavily populated Overworld.
 */
public final class LoadedChunkTeScanner {

    public static final class ScanResult {
        public final List<TileEntity> tiles;
        public final int scannedCount;
        public final boolean truncated;

        public ScanResult(List<TileEntity> tiles, int scannedCount, boolean truncated) {
            this.tiles = tiles == null
                ? Collections.<TileEntity>emptyList()
                : Collections.unmodifiableList(tiles);
            this.scannedCount = Math.max(0, scannedCount);
            this.truncated = truncated;
        }
    }

    private static final class DimCursor {
        final List<Chunk> chunks;
        final List<?> fallbackList;
        int chunkIndex = 0;
        Iterator<?> currentIterator;

        @SuppressWarnings("unchecked")
        DimCursor(WorldServer world) {
            ChunkProviderServer cps = world.theChunkProviderServer;
            if (cps != null && cps.loadedChunks != null) {
                this.chunks = new ArrayList<Chunk>(cps.loadedChunks);
                this.fallbackList = null;
            } else if (world.loadedTileEntityList != null) {
                this.chunks = null;
                this.fallbackList = new ArrayList<Object>(world.loadedTileEntityList);
                this.currentIterator = this.fallbackList.iterator();
            } else {
                this.chunks = Collections.emptyList();
                this.fallbackList = null;
            }
        }

        boolean hasNext() {
            if (currentIterator != null && currentIterator.hasNext()) {
                return true;
            }
            if (chunks == null) {
                return false;
            }
            while (chunkIndex < chunks.size()) {
                Chunk ch = chunks.get(chunkIndex++);
                if (ch == null || ch.chunkTileEntityMap == null || ch.chunkTileEntityMap.isEmpty()) {
                    continue;
                }
                Collection<?> values = ch.chunkTileEntityMap.values();
                if (values != null && !values.isEmpty()) {
                    currentIterator = values.iterator();
                    if (currentIterator.hasNext()) {
                        return true;
                    }
                }
            }
            currentIterator = null;
            return false;
        }

        TileEntity nextTile() {
            while (hasNext()) {
                Object obj = currentIterator.next();
                if (obj instanceof TileEntity) {
                    TileEntity te = (TileEntity) obj;
                    if (!te.isInvalid()) {
                        return te;
                    }
                }
            }
            return null;
        }
    }

    private LoadedChunkTeScanner() {}

    public static ScanResult scan(MinecraftServer server, int maxTotal) {
        return scan(server, maxTotal, null);
    }

    public static ScanResult scan(MinecraftServer server, int maxTotal, Predicate<TileEntity> filter) {
        if (server == null || server.worldServers == null || maxTotal <= 0) {
            return new ScanResult(Collections.<TileEntity>emptyList(), 0, false);
        }
        return scanWorlds(server.worldServers, maxTotal, filter);
    }

    public static ScanResult scanWorlds(WorldServer[] worlds, int maxTotal, Predicate<TileEntity> filter) {
        if (worlds == null || worlds.length == 0 || maxTotal <= 0) {
            return new ScanResult(Collections.<TileEntity>emptyList(), 0, false);
        }

        List<DimCursor> active = new ArrayList<DimCursor>(worlds.length);
        for (WorldServer w : worlds) {
            if (w == null) {
                continue;
            }
            DimCursor cursor = new DimCursor(w);
            if (cursor.hasNext()) {
                active.add(cursor);
            }
        }

        if (active.isEmpty()) {
            return new ScanResult(Collections.<TileEntity>emptyList(), 0, false);
        }

        List<TileEntity> collected = new ArrayList<TileEntity>(Math.min(maxTotal, 512));
        int remainingBudget = maxTotal;
        int scannedCount = 0;

        while (remainingBudget > 0 && !active.isEmpty()) {
            int share = Math.max(1, remainingBudget / active.size());
            Iterator<DimCursor> it = active.iterator();
            while (it.hasNext() && remainingBudget > 0) {
                DimCursor cursor = it.next();
                int dimQuota = Math.min(share, remainingBudget);
                int taken = 0;
                while (taken < dimQuota) {
                    TileEntity te = cursor.nextTile();
                    if (te == null) {
                        break;
                    }
                    taken++;
                    scannedCount++;
                    remainingBudget--;
                    if (filter == null || filter.test(te)) {
                        collected.add(te);
                    }
                }
                if (!cursor.hasNext()) {
                    it.remove();
                }
            }
        }

        boolean truncated = false;
        for (DimCursor cursor : active) {
            if (cursor.hasNext()) {
                truncated = true;
                break;
            }
        }

        return new ScanResult(collected, scannedCount, truncated);
    }
}
