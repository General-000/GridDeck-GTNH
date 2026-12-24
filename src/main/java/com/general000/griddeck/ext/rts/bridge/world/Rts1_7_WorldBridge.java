package com.general000.griddeck.ext.rts.bridge.world;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.monster.IMob;
import net.minecraft.entity.passive.IAnimals;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.bridge.block.RtsNodeAnchorTable;
import com.general000.griddeck.ext.rts.bridge.block.TileRtsNode;
import com.general000.griddeck.ext.rts.bridge.gt.GtApiProbe;
import com.general000.griddeck.ext.rts.bridge.gt.GtMachineAdapter;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.service.RtsGeometry;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/**
 * MC 1.7.10 / GTNH 2.9.0 implementation of {@link RtsWorldBridge}, strictly caged inside {@code ext/rts/bridge/}.
 * <ul>
 *   <li>Listens for block, chunk &amp; world events to mark affected chunks dirty and maintain a thread-safe
 *       {@link ConcurrentHashMap} of loaded chunks — ZERO off-main-thread reads of {@code loadedChunkHashMap}.</li>
 *   <li>Supports cooperative section-sliced chunk surface scanning and multi-tick entity scanning.</li>
 * </ul>
 */
public final class Rts1_7_WorldBridge implements RtsWorldBridge {

    private static final int MAX_LOADED_CACHE_ENTRIES = 65_536;

    private static final class PartialEntityScan {
        final int dim;
        final int centerX;
        final int centerZ;
        final int radius;
        final int maxEntities;
        final List<RtsGeometry.ChunkCoord> chunks;
        final List<RtsEntityMarker> results = new ArrayList<RtsEntityMarker>();
        int cursor = 0;

        PartialEntityScan(int dim, int centerX, int centerZ, int radius, int maxEntities,
            List<RtsGeometry.ChunkCoord> chunks) {
            this.dim = dim;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.maxEntities = maxEntities;
            this.chunks = chunks;
        }

        boolean matches(int dim, int centerX, int centerZ, int radius, int maxEntities) {
            return this.dim == dim && this.centerX == centerX && this.centerZ == centerZ
                && this.radius == radius && this.maxEntities == maxEntities;
        }
    }

    private final RtsSettingsStore settingsStore;
    private final AssetRegistry assets;
    private final Logger log;
    private final boolean serverOnlyMode;
    private final GtMachineAdapter gtAdapter;
    private final RtsChunkTicketManager ticketManager;
    private final RtsSurfaceScanner scanner;

    /** Thread-safe cache of loaded chunk coordinates updated strictly on the server main thread. */
    private final ConcurrentHashMap<String, Boolean> loadedChunksCache = new ConcurrentHashMap<String, Boolean>();
    /** Main-thread-only resumable chunk surface scans keyed by anchorId. */
    private final Map<String, RtsSurfaceScanner.PartialChunkScan> partialSurfaceScans =
        new HashMap<String, RtsSurfaceScanner.PartialChunkScan>();
    /** Main-thread-only resumable entity cylinder scans keyed by anchorId. */
    private final Map<String, PartialEntityScan> partialEntityScans =
        new HashMap<String, PartialEntityScan>();

    private volatile WorldDirtyListener dirtyListener;
    private volatile Thread mainServerThread;
    private boolean busRegistered = false;

    public Rts1_7_WorldBridge(RtsSettingsStore settingsStore, AssetRegistry assets, Logger log) {
        this(settingsStore, assets, log, false);
    }

    public Rts1_7_WorldBridge(RtsSettingsStore settingsStore, AssetRegistry assets, Logger log, boolean serverOnlyMode) {
        this.settingsStore = settingsStore;
        this.assets = assets;
        this.log = log;
        this.serverOnlyMode = serverOnlyMode;
        this.gtAdapter = GtApiProbe.createAdapter(log);
        this.ticketManager = new RtsChunkTicketManager(settingsStore, log);
        this.scanner = new RtsSurfaceScanner(gtAdapter, assets);
    }

    @Override
    public void attach(final WorldDirtyListener listener) {
        this.mainServerThread = Thread.currentThread();
        this.dirtyListener = listener;
        loadedChunksCache.clear();
        seedLoadedChunksCacheOnMainThread();
        RtsNodeAnchorTable.onWorldSessionStart(log);
        RtsNodeAnchorTable.setListener(new RtsNodeAnchorTable.LifecycleListener() {
            @Override
            public void onFixedNodeUpdated(RtsNodeAnchorTable.PersistedNodeRecord record, boolean loaded) {
                WorldDirtyListener l = dirtyListener;
                if (l != null) l.onFixedNodesChanged();
            }

            @Override
            public void onFixedNodeDestroyed(String anchorId, int dim, int x, int y, int z) {
                ticketManager.releaseAnchorLeaseOnMainThread(anchorId);
                WorldDirtyListener l = dirtyListener;
                if (l != null) l.onFixedNodesChanged();
            }
        });
        ticketManager.attach();
        if (serverOnlyMode) {
            int sx = 0;
            int sy = 64;
            int sz = 0;
            try {
                WorldServer ow = DimensionManager.getWorld(0);
                if (ow != null && ow.getSpawnPoint() != null) {
                    sx = ow.getSpawnPoint().posX;
                    sy = Math.max(1, Math.min(254, ow.getSpawnPoint().posY));
                    sz = ow.getSpawnPoint().posZ;
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            RtsNodeAnchorTable.ensureDefaultVirtualAnchor(0, sx, sy, sz);
        }
        if (!busRegistered) {
            MinecraftForge.EVENT_BUS.register(this);
            busRegistered = true;
        }
    }

    @Override
    public void onServerStopping() {
        partialSurfaceScans.clear();
        partialEntityScans.clear();
        ticketManager.onServerStopping();
    }

    @Override
    public void detach() {
        if (busRegistered) {
            try {
                MinecraftForge.EVENT_BUS.unregister(this);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            busRegistered = false;
        }
        partialSurfaceScans.clear();
        partialEntityScans.clear();
        loadedChunksCache.clear();
        mainServerThread = null;
        ticketManager.detachAndReleaseAll();
        RtsNodeAnchorTable.onWorldSessionStop();
        dirtyListener = null;
    }

    @Override
    public boolean isGtAvailable() {
        return gtAdapter != null && gtAdapter.isAvailable();
    }

    @Override
    public Set<String> probedCapabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.rts.sandbox.readonly");
        caps.add("ext.rts.sandbox.control");
        caps.add("ext.rts.anchor.v1");
        caps.add("ext.rts.marker.v1");
        caps.add("ext.rts.chunk_tickets");
        if (serverOnlyMode) {
            caps.add("ext.rts.virtual_anchors");
        }
        if (isGtAvailable()) {
            caps.add("ext.rts.gt5u.reflect");
            caps.add("ext.rts.gt5u.control");
        }
        return caps;
    }

    @Override
    public List<RtsAnchorInfo> listFixedNodes(int maxRadius) {
        List<RtsNodeAnchorTable.PersistedNodeRecord> records = RtsNodeAnchorTable.listAllRecords();
        List<RtsAnchorInfo> out = new ArrayList<RtsAnchorInfo>(records.size());
        for (RtsNodeAnchorTable.PersistedNodeRecord rec : records) {
            if (rec == null) continue;
            if (serverOnlyMode && !rec.virtual) continue;
            out.add(toAnchorInfo(rec, maxRadius));
        }
        return out;
    }

    @Override
    public boolean isDimensionLoaded(int dim) {
        return DimensionManager.getWorld(dim) != null;
    }

    @Override
    public RtsAnchorInfo createVirtualAnchor(
        String name, int dim, int x, int y, int z, int tier, String ownerPlayer, int maxRadius) {
        return createVirtualAnchor(name, dim, x, y, z, tier, ownerPlayer, false, maxRadius);
    }

    @Override
    public RtsAnchorInfo createVirtualAnchor(
        String name, int dim, int x, int y, int z, int tier, String ownerPlayer, boolean isOp, int maxRadius) {
        if (!isOp && DimensionManager.getWorld(dim) == null) {
            throw new IllegalArgumentException("目标维度 D" + dim + " 未加载，非 OP 无法在未加载维度创建虚拟节点");
        }
        RtsNodeAnchorTable.PersistedNodeRecord rec =
            RtsNodeAnchorTable.createVirtualAnchor(name, dim, x, y, z, tier, ownerPlayer, isOp);
        return toAnchorInfo(rec, maxRadius);
    }

    @Override
    public boolean deleteVirtualAnchor(String anchorId, String callerUser, boolean isOp) {
        return RtsNodeAnchorTable.deleteVirtualAnchor(anchorId, callerUser, isOp);
    }

    @Override
    public boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp) {
        RtsNodeAnchorTable.PersistedNodeRecord rec = RtsNodeAnchorTable.getRecord(anchorId);
        if (rec == null) return false;
        if (rec.virtual) {
            return RtsNodeAnchorTable.renameVirtualAnchor(anchorId, newName, callerUser, isOp);
        }
        boolean unowned = rec.ownerPlayer == null || rec.ownerPlayer.trim().isEmpty();
        boolean ownerMatches = !unowned && callerUser != null
            && rec.ownerPlayer.trim().equalsIgnoreCase(callerUser.trim());
        if (!isOp && !ownerMatches) {
            throw new SecurityException("仅节点所有者或 OP 可重命名该节点");
        }
        TileRtsNode te = RtsNodeAnchorTable.getLoaded(anchorId);
        if (te == null) {
            te = ticketManager.verifyOrRestoreFixedNodeOnMainThread(rec);
        }
        if (te == null) return false;
        te.setCustomName(newName);
        return true;
    }

    @Override
    public RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius) {
        return restoreAndVerifyFixedNode(anchorId, maxRadius, false);
    }

    @Override
    public RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius, boolean isOp) {
        RtsNodeAnchorTable.PersistedNodeRecord rec = RtsNodeAnchorTable.getRecord(anchorId);
        if (rec == null) return null;
        if (rec.virtual) {
            if (!ticketManager.ensureVirtualAnchorCenterChunkOnMainThread(rec, isOp)) {
                return null;
            }
            int cx = RtsGeometry.blockToChunk(rec.x);
            int cz = RtsGeometry.blockToChunk(rec.z);
            WorldServer ws = DimensionManager.getWorld(rec.dim);
            if (ws != null && RtsSurfaceScanner.getLoadedChunkOnly(ws, cx, cz) != null) {
                markChunkLoadedInCache(rec.dim, cx, cz, true);
            }
            return toAnchorInfo(rec, maxRadius);
        }
        TileRtsNode te = ticketManager.verifyOrRestoreFixedNodeOnMainThread(rec);
        if (te == null) return null;
        RtsNodeAnchorTable.PersistedNodeRecord fresh = RtsNodeAnchorTable.getRecord(te.getAnchorId());
        return fresh != null ? toAnchorInfo(fresh, maxRadius) : null;
    }

    @Override
    public void rebuildPersistentTickets() {
        ticketManager.rebuildPersistentTicketsOnEnable();
    }

    @Override
    public void reconcileAllLeases() {
        ticketManager.reconcileAllLeases();
    }

    @Override
    public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent) {
        updateFixedNodeChunkLease(anchorId, dim, centerX, centerZ, radius, persistent, true);
    }

    @Override
    public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius,
        boolean persistent, boolean allowWorldgen) {
        ticketManager.updateAnchorLeaseOnMainThread(anchorId, dim, centerX, centerZ, radius, persistent, allowWorldgen);
    }

    @Override
    public void releaseOnDemandLease(String anchorId) {
        RtsNodeAnchorTable.PersistedNodeRecord rec = RtsNodeAnchorTable.getRecord(anchorId);
        if (rec != null && !rec.virtual && rec.hasChunkLoader && settingsStore.snapshot().allowPersistentChunkLoading) {
            // Keep persistent lease active if the physical node has a valid persistent chunk loader card
            int effRadius = Math.min(RtsGeometry.radiusForTier(rec.tier), settingsStore.snapshot().maxRadius);
            ticketManager.updateAnchorLeaseOnMainThread(anchorId, rec.dim, rec.x, rec.z, effRadius, true, true);
            return;
        }
        ticketManager.releaseAnchorLeaseOnMainThread(anchorId);
    }

    @Override
    public int getForcedChunkCount(String anchorId) {
        return ticketManager.getForcedCountForAnchor(anchorId);
    }

    @Override
    public boolean isChunkLoaded(int dim, int cx, int cz) {
        // NEVER read ChunkProviderServer.loadedChunkHashMap off the Minecraft server main thread!
        Thread main = this.mainServerThread;
        if (main == null || Thread.currentThread() != main) {
            return Boolean.TRUE.equals(loadedChunksCache.get(chunkCacheKey(dim, cx, cz)));
        }
        WorldServer ws = DimensionManager.getWorld(dim);
        boolean loaded = ws != null && RtsSurfaceScanner.getLoadedChunkOnly(ws, cx, cz) != null;
        markChunkLoadedInCache(dim, cx, cz, loaded);
        return loaded;
    }

    @Override
    public int getUnloadedChunkReason(String anchorId, int dim, int cx, int cz) {
        if (ticketManager.isChunkQuotaDeniedForAnchor(anchorId, dim, cx, cz)) {
            return RtsChunkSnapshot.REASON_QUOTA_DENIED;
        }
        if (ticketManager.isChunkForcedForAnchor(anchorId, dim, cx, cz)) {
            return RtsChunkSnapshot.REASON_LOADING;
        }
        return RtsChunkSnapshot.REASON_UNLOADED;
    }

    @Override
    public RtsChunkSnapshot scanLoadedChunkSurface(int dim, int cx, int cz, int centerX, int centerZ, int radius,
        int prevRev, long prevHash, PaletteResolver palette) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return null;
        RtsChunkSnapshot snap = scanner.scanChunkSurface(ws, dim, cx, cz, centerX, centerZ, radius, prevRev, prevHash, palette);
        markChunkLoadedInCache(dim, cx, cz, snap != null);
        return snap;
    }

    @Override
    public SurfaceScanStep scanLoadedChunkSurfaceStep(String anchorId, int dim, int cx, int cz,
        int centerX, int centerZ, int radius, int prevRev, long prevHash,
        PaletteResolver palette, long deadlineNs) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) {
            if (anchorId != null) partialSurfaceScans.remove(anchorId);
            return SurfaceScanStep.done(null);
        }
        String key = anchorId != null ? anchorId : (dim + ":" + cx + ":" + cz);
        RtsSurfaceScanner.PartialChunkScan state = partialSurfaceScans.get(key);
        if (state == null || !state.matches(dim, cx, cz, centerX, centerZ, radius)) {
            state = new RtsSurfaceScanner.PartialChunkScan(dim, cx, cz, centerX, centerZ, radius, prevRev, prevHash);
            partialSurfaceScans.put(key, state);
        }
        SurfaceScanStep step = scanner.scanChunkSurfaceSliced(ws, state, palette, deadlineNs);
        if (step.completed) {
            partialSurfaceScans.remove(key);
            markChunkLoadedInCache(dim, cx, cz, step.snapshot != null);
        }
        return step;
    }

    @Override
    public void cancelPartialScans(String anchorId) {
        if (anchorId != null) {
            partialSurfaceScans.remove(anchorId);
            partialEntityScans.remove(anchorId);
        }
    }

    @Override
    public byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
        int yMin, int yMax, PaletteResolver palette) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return new byte[0];
        return scanner.scanChunkYSlice(ws, dim, cx, cz, centerX, centerZ, radius, yMin, yMax, palette);
    }

    @Override
    public List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        List<RtsEntityMarker> out = new ArrayList<RtsEntityMarker>();
        if (ws == null || radius < 0 || maxEntities <= 0) return out;

        List<RtsGeometry.ChunkCoord> chunks = RtsGeometry.chunksInCylinderSorted(centerX, centerZ, radius);
        for (RtsGeometry.ChunkCoord cc : chunks) {
            if (out.size() >= maxEntities) break;
            scanEntitiesInSingleChunk(ws, dim, cc.cx, cc.cz, centerX, centerZ, radius, maxEntities, out);
        }
        return out;
    }

    @Override
    public List<RtsEntityMarker> scanEntitiesInCylinderBudgeted(String anchorId, int dim,
        int centerX, int centerZ, int radius, int maxEntities, long deadlineNs) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null || radius < 0 || maxEntities <= 0) {
            if (anchorId != null) partialEntityScans.remove(anchorId);
            return new ArrayList<RtsEntityMarker>();
        }
        String key = anchorId != null ? anchorId : ("d" + dim);
        PartialEntityScan state = partialEntityScans.get(key);
        if (state == null || !state.matches(dim, centerX, centerZ, radius, maxEntities)) {
            List<RtsGeometry.ChunkCoord> chunks = RtsGeometry.chunksInCylinderSorted(centerX, centerZ, radius);
            state = new PartialEntityScan(dim, centerX, centerZ, radius, maxEntities, chunks);
            partialEntityScans.put(key, state);
        }

        while (state.cursor < state.chunks.size() && state.results.size() < state.maxEntities) {
            RtsGeometry.ChunkCoord cc = state.chunks.get(state.cursor++);
            scanEntitiesInSingleChunk(ws, dim, cc.cx, cc.cz, centerX, centerZ, radius, state.maxEntities, state.results);
            if (deadlineNs > 0L && state.cursor < state.chunks.size() && state.results.size() < state.maxEntities
                && System.nanoTime() >= deadlineNs) {
                return null; // Yield and resume on next tick slice
            }
        }
        partialEntityScans.remove(key);
        return state.results;
    }

    @SuppressWarnings("unchecked")
    private static void scanEntitiesInSingleChunk(WorldServer ws, int dim, int cx, int cz,
        int centerX, int centerZ, int radius, int maxEntities, List<RtsEntityMarker> out) {
        Chunk chunk = RtsSurfaceScanner.getLoadedChunkOnly(ws, cx, cz);
        if (chunk == null || chunk.entityLists == null) return;
        for (int i = 0; i < chunk.entityLists.length && out.size() < maxEntities; i++) {
            List<Entity> list = chunk.entityLists[i];
            if (list == null || list.isEmpty()) continue;
            for (Entity e : list) {
                if (e == null || e.isDead) continue;
                if (!RtsGeometry.isEntityInsideCylinder(dim, centerX, centerZ, radius, dim, e.posX, e.posY, e.posZ)) {
                    continue;
                }
                RtsEntityMarker m = new RtsEntityMarker();
                m.id = e.getEntityId();
                m.worldX = e.posX;
                m.worldY = e.posY;
                m.worldZ = e.posZ;
                m.yaw = e.rotationYaw;
                if (e instanceof EntityPlayer) {
                    m.kind = RtsEntityMarker.KIND_PLAYER;
                    m.name = ((EntityPlayer) e).getCommandSenderName();
                } else if (e instanceof IMob) {
                    m.kind = RtsEntityMarker.KIND_MOB;
                    m.name = e.getCommandSenderName();
                } else if (e instanceof IAnimals) {
                    m.kind = RtsEntityMarker.KIND_ANIMAL;
                    m.name = e.getCommandSenderName();
                } else if (e instanceof EntityItem) {
                    m.kind = RtsEntityMarker.KIND_ITEM;
                    EntityItem ei = (EntityItem) e;
                    m.name = ei.getEntityItem() != null ? ei.getEntityItem().getDisplayName() : "Item";
                } else {
                    m.kind = RtsEntityMarker.KIND_OTHER;
                    m.name = e.getCommandSenderName();
                }
                out.add(m);
                if (out.size() >= maxEntities) break;
            }
        }
    }

    @Override
    public RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z) {
        this.mainServerThread = Thread.currentThread();
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return null;
        return scanner.inspectLoadedBlock(ws, dim, x, y, z);
    }

    @Override
    public RtsControlResult executeMachineAction(int dim, int x, int y, int z, String action,
        String callerUser, boolean isOp, boolean allowRemoteFix) {
        this.mainServerThread = Thread.currentThread();
        if (y < RtsGeometry.MIN_Y || y > RtsGeometry.MAX_Y) {
            return RtsControlResult.error(x, y, z, "out_of_bounds", "Y 坐标越界");
        }
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) {
            return RtsControlResult.error(x, y, z, "unloaded", "目标维度未加载");
        }
        int cx = RtsGeometry.blockToChunk(x);
        int cz = RtsGeometry.blockToChunk(z);
        Chunk chunk = RtsSurfaceScanner.getLoadedChunkOnly(ws, cx, cz);
        if (chunk == null) {
            return RtsControlResult.error(x, y, z, "unloaded", "目标区块未加载");
        }
        int lx = RtsGeometry.localInChunk(x);
        int lz = RtsGeometry.localInChunk(z);
        Object rawTe = chunk.chunkTileEntityMap != null
            ? chunk.chunkTileEntityMap.get(new ChunkPosition(lx, y, lz))
            : null;
        if (!(rawTe instanceof TileEntity) || ((TileEntity) rawTe).isInvalid()) {
            return RtsControlResult.error(x, y, z, "not_gt_machine", "目标方块没有有效的 TileEntity");
        }
        RtsControlResult res = gtAdapter.executeAction(
            (TileEntity) rawTe, x, y, z, action, callerUser, isOp, allowRemoteFix);
        if (res.ok) {
            WorldDirtyListener l = dirtyListener;
            if (l != null) {
                l.onChunkDirty(dim, cx, cz);
            }
        }
        return res;
    }

    @Override
    public File getWorldSaveDataDir() {
        try {
            File root = DimensionManager.getCurrentSaveRootDirectory();
            if (root == null) {
                MinecraftServer srv = MinecraftServer.getServer();
                if (srv != null) {
                    World w = srv.getEntityWorld();
                    if (w != null && w.getSaveHandler() != null) {
                        root = w.getSaveHandler().getWorldDirectory();
                    }
                }
            }
            if (root != null) {
                File dataDir = new File(root, "data");
                if (!dataDir.exists()) dataDir.mkdirs();
                return dataDir;
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return null;
    }

    // ---- Forge Event Listeners for Incremental Dirty Marking & Thread-Safe Loaded Chunk Cache ----

    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event == null || event.world == null || event.world.isRemote) return;
        markBlockAndEdgeNeighborsDirty(event.world, event.x, event.z);
    }

    @SubscribeEvent
    public void onBlockPlace(BlockEvent.PlaceEvent event) {
        if (event == null || event.world == null || event.world.isRemote) return;
        markBlockAndEdgeNeighborsDirty(event.world, event.x, event.z);
    }

    @SubscribeEvent
    public void onChunkLoad(ChunkEvent.Load event) {
        if (event == null || event.world == null || event.world.isRemote || event.getChunk() == null) return;
        this.mainServerThread = Thread.currentThread();
        if (event.world.provider != null) {
            markChunkLoadedInCache(
                event.world.provider.dimensionId,
                event.getChunk().xPosition,
                event.getChunk().zPosition,
                true);
        }
        markChunkAndCardinalsDirty(event.world, event.getChunk().xPosition, event.getChunk().zPosition);
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.getChunk() == null) return;
        this.mainServerThread = Thread.currentThread();
        if (event.world.provider != null) {
            markChunkLoadedInCache(
                event.world.provider.dimensionId,
                event.getChunk().xPosition,
                event.getChunk().zPosition,
                false);
        }
        markChunkAndCardinalsDirty(event.world, event.getChunk().xPosition, event.getChunk().zPosition);
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.world.provider == null) return;
        String prefix = event.world.provider.dimensionId + ":";
        Iterator<String> it = loadedChunksCache.keySet().iterator();
        while (it.hasNext()) {
            if (it.next().startsWith(prefix)) {
                it.remove();
            }
        }
    }

    private void seedLoadedChunksCacheOnMainThread() {
        try {
            WorldServer[] worlds = DimensionManager.getWorlds();
            if (worlds == null) return;
            for (WorldServer ws : worlds) {
                if (ws == null || ws.provider == null) continue;
                int dim = ws.provider.dimensionId;
                IChunkProvider cp = ws.getChunkProvider();
                if (cp instanceof ChunkProviderServer) {
                    ChunkProviderServer cps = (ChunkProviderServer) cp;
                    if (cps.loadedChunks != null) {
                        for (Object obj : cps.loadedChunks) {
                            if (obj instanceof Chunk) {
                                Chunk c = (Chunk) obj;
                                if (!c.isEmpty()) {
                                    markChunkLoadedInCache(dim, c.xPosition, c.zPosition, true);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
    }

    private void markChunkLoadedInCache(int dim, int cx, int cz, boolean loaded) {
        String key = chunkCacheKey(dim, cx, cz);
        if (loaded) {
            if (loadedChunksCache.size() >= MAX_LOADED_CACHE_ENTRIES) {
                loadedChunksCache.clear();
            }
            loadedChunksCache.put(key, Boolean.TRUE);
        } else {
            loadedChunksCache.remove(key);
        }
    }

    private static String chunkCacheKey(int dim, int cx, int cz) {
        return dim + ":" + cx + ":" + cz;
    }

    private void markBlockAndEdgeNeighborsDirty(World world, int x, int z) {
        WorldDirtyListener l = dirtyListener;
        if (l == null || world.provider == null) return;
        int dim = world.provider.dimensionId;
        int cx = RtsGeometry.blockToChunk(x);
        int cz = RtsGeometry.blockToChunk(z);
        int lx = RtsGeometry.localInChunk(x);
        int lz = RtsGeometry.localInChunk(z);
        l.onChunkDirty(dim, cx, cz);
        if (lx == 0) l.onChunkDirty(dim, cx - 1, cz);
        else if (lx == 15) l.onChunkDirty(dim, cx + 1, cz);
        if (lz == 0) l.onChunkDirty(dim, cx, cz - 1);
        else if (lz == 15) l.onChunkDirty(dim, cx, cz + 1);
    }

    private void markChunkAndCardinalsDirty(World world, int cx, int cz) {
        WorldDirtyListener l = dirtyListener;
        if (l == null || world.provider == null) return;
        int dim = world.provider.dimensionId;
        l.onChunkDirty(dim, cx, cz);
        l.onChunkDirty(dim, cx - 1, cz);
        l.onChunkDirty(dim, cx + 1, cz);
        l.onChunkDirty(dim, cx, cz - 1);
        l.onChunkDirty(dim, cx, cz + 1);
    }

    private RtsAnchorInfo toAnchorInfo(RtsNodeAnchorTable.PersistedNodeRecord rec, int maxRadius) {
        RtsAnchorInfo info = new RtsAnchorInfo();
        info.anchorId = rec.anchorId;
        info.kind = "fixed";
        info.ownerExt = "rts";
        info.ownerPlayer = rec.ownerPlayer != null ? rec.ownerPlayer : "";
        info.name = rec.displayName();
        info.tier = Math.max(1, Math.min(3, rec.tier));
        info.radius = Math.min(RtsGeometry.radiusForTier(info.tier), maxRadius);
        info.dim = rec.dim;
        info.x = rec.x;
        info.y = rec.y;
        info.z = rec.z;
        info.hasChunkLoader = rec.hasChunkLoader;
        info.virtual = rec.virtual;
        if (rec.virtual) {
            // Read strictly from thread-safe loadedChunksCache (ZERO off-main-thread loadedChunkHashMap access!)
            info.loaded = Boolean.TRUE.equals(
                loadedChunksCache.get(chunkCacheKey(rec.dim, RtsGeometry.blockToChunk(rec.x), RtsGeometry.blockToChunk(rec.z))));
            info.active = true;
        } else {
            info.loaded = RtsNodeAnchorTable.isLoaded(rec.anchorId);
            info.active = info.loaded;
        }
        info.forcedChunks = ticketManager.getForcedCountForAnchor(rec.anchorId);
        info.modules = rec.modules != null ? new ArrayList<String>(rec.modules) : new ArrayList<String>();
        info.updatedAt = rec.updatedAt;
        return info;
    }
}
