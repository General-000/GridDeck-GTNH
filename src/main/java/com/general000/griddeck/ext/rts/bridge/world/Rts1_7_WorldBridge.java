package com.general000.griddeck.ext.rts.bridge.world;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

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
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.BlockEvent;
import net.minecraftforge.event.world.ChunkEvent;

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
 * Listens for block & chunk events to mark only affected chunks (and neighbor boundary chunks) dirty.
 */
public final class Rts1_7_WorldBridge implements RtsWorldBridge {

    private final RtsSettingsStore settingsStore;
    private final AssetRegistry assets;
    private final Logger log;
    private final boolean serverOnlyMode;
    private final GtMachineAdapter gtAdapter;
    private final RtsChunkTicketManager ticketManager;
    private final RtsSurfaceScanner scanner;

    private volatile WorldDirtyListener dirtyListener;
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
        this.dirtyListener = listener;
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
            } catch (Throwable ignored) {}
            RtsNodeAnchorTable.ensureDefaultVirtualAnchor(0, sx, sy, sz);
        }
        if (!busRegistered) {
            MinecraftForge.EVENT_BUS.register(this);
            busRegistered = true;
        }
    }

    @Override
    public void onServerStopping() {
        ticketManager.onServerStopping();
    }

    @Override
    public void detach() {
        if (busRegistered) {
            try {
                MinecraftForge.EVENT_BUS.unregister(this);
            } catch (Throwable ignored) {}
            busRegistered = false;
        }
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
    public RtsAnchorInfo createVirtualAnchor(
        String name, int dim, int x, int y, int z, int tier, String ownerPlayer, int maxRadius) {
        RtsNodeAnchorTable.PersistedNodeRecord rec =
            RtsNodeAnchorTable.createVirtualAnchor(name, dim, x, y, z, tier, ownerPlayer);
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
        if (!isOp && rec.ownerPlayer != null && !rec.ownerPlayer.isEmpty()
            && !rec.ownerPlayer.equalsIgnoreCase(callerUser)) {
            throw new SecurityException("仅节点所有者 (" + rec.ownerPlayer + ") 或 OP 可重命名该节点");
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
        RtsNodeAnchorTable.PersistedNodeRecord rec = RtsNodeAnchorTable.getRecord(anchorId);
        if (rec == null) return null;
        if (rec.virtual) {
            if (!ticketManager.ensureVirtualAnchorCenterChunkOnMainThread(rec)) {
                return null;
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
    public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent) {
        ticketManager.updateAnchorLeaseOnMainThread(anchorId, dim, centerX, centerZ, radius, persistent);
    }

    @Override
    public void releaseOnDemandLease(String anchorId) {
        RtsNodeAnchorTable.PersistedNodeRecord rec = RtsNodeAnchorTable.getRecord(anchorId);
        if (rec != null && rec.hasChunkLoader && settingsStore.snapshot().allowPersistentChunkLoading) {
            // Keep persistent lease active if the node has a valid persistent chunk loader card
            int effRadius = Math.min(RtsGeometry.radiusForTier(rec.tier), settingsStore.snapshot().maxRadius);
            ticketManager.updateAnchorLeaseOnMainThread(anchorId, rec.dim, rec.x, rec.z, effRadius, true);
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
        WorldServer ws = DimensionManager.getWorld(dim);
        return ws != null && RtsSurfaceScanner.getLoadedChunkOnly(ws, cx, cz) != null;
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
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return null;
        return scanner.scanChunkSurface(ws, dim, cx, cz, centerX, centerZ, radius, prevRev, prevHash, palette);
    }

    @Override
    public byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
        int yMin, int yMax, PaletteResolver palette) {
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return new byte[0];
        return scanner.scanChunkYSlice(ws, dim, cx, cz, centerX, centerZ, radius, yMin, yMax, palette);
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities) {
        WorldServer ws = DimensionManager.getWorld(dim);
        List<RtsEntityMarker> out = new ArrayList<RtsEntityMarker>();
        if (ws == null || radius < 0 || maxEntities <= 0) return out;

        List<RtsGeometry.ChunkCoord> chunks = RtsGeometry.chunksInCylinderSorted(centerX, centerZ, radius);
        for (RtsGeometry.ChunkCoord cc : chunks) {
            if (out.size() >= maxEntities) break;
            Chunk chunk = RtsSurfaceScanner.getLoadedChunkOnly(ws, cc.cx, cc.cz);
            if (chunk == null || chunk.entityLists == null) continue;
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
        return out;
    }

    @Override
    public RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z) {
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws == null) return null;
        return scanner.inspectLoadedBlock(ws, dim, x, y, z);
    }

    @Override
    public RtsControlResult executeMachineAction(int dim, int x, int y, int z, String action,
        String callerUser, boolean isOp, boolean allowRemoteFix) {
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
        } catch (Throwable ignored) {}
        return null;
    }

    // ---- Forge Event Listeners for Incremental Dirty Marking (ZERO heavy work here) ----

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
        markChunkAndCardinalsDirty(event.world, event.getChunk().xPosition, event.getChunk().zPosition);
    }

    @SubscribeEvent
    public void onChunkUnload(ChunkEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.getChunk() == null) return;
        markChunkAndCardinalsDirty(event.world, event.getChunk().xPosition, event.getChunk().zPosition);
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
            info.loaded = isChunkLoaded(rec.dim, RtsGeometry.blockToChunk(rec.x), RtsGeometry.blockToChunk(rec.z));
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
