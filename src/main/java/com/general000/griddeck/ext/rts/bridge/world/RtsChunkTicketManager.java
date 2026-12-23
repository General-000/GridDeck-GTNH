package com.general000.griddeck.ext.rts.bridge.world;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.ForgeChunkManager;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.ext.rts.bridge.block.RtsNodeAnchorTable;
import com.general000.griddeck.ext.rts.bridge.block.TileRtsNode;
import com.general000.griddeck.ext.rts.service.RtsGeometry;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;

import cpw.mods.fml.common.eventhandler.SubscribeEvent;

/**
 * Multi-ticket, physical-chunk reference-counted {@link ForgeChunkManager} governance engine for {@code ext.rts}.
 * <p>
 * Hardened against H01–H03:
 * <ul>
 *   <li>Registers ONE callback on {@code GridDeckMod.instance} during {@code preInit} ({@code onRegister()}).</li>
 *   <li>Forge {@code ticketsLoaded} runs before {@code FMLServerStartingEvent}; therefore all persisted tickets
 *       coming back from disk are cleanly released there, and {@link #rebuildPersistentTicketsOnEnable} re-acquires
 *       ONLY validated persistent-card nodes from the active save index once {@code ext.rts} is enabled.</li>
 *   <li>Checks {@code getChunkListDepth()}, {@code getMaxChunkListDepth()}, {@code ticketCountAvailableFor()}, and
 *       null {@code requestTicket()} returns; splits across multiple tickets seamlessly when needed.</li>
 *   <li>Enforces both {@code maxForcedChunksPerNode} and {@code maxForcedChunksGlobal} with shared physical-chunk
 *       reference counting across overlapping nodes.</li>
 *   <li>Releases tickets cleanly on {@code WorldEvent.Unload}, {@code onServerStopping()} (before world save),
 *       and {@code onDisable()}.</li>
 * </ul>
 */
public final class RtsChunkTicketManager {

    public static final class ChunkKey {
        public final int dim;
        public final int cx;
        public final int cz;

        public ChunkKey(int dim, int cx, int cz) {
            this.dim = dim;
            this.cx = cx;
            this.cz = cz;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ChunkKey)) return false;
            ChunkKey other = (ChunkKey) o;
            return dim == other.dim && cx == other.cx && cz == other.cz;
        }

        @Override
        public int hashCode() {
            int h = dim;
            h = 31 * h + cx;
            h = 31 * h + cz;
            return h;
        }
    }

    private static final class AnchorLease {
        final String anchorId;
        int dim;
        boolean persistent;
        final Set<ChunkKey> granted = new LinkedHashSet<ChunkKey>();
        final Set<ChunkKey> denied = new LinkedHashSet<ChunkKey>();

        AnchorLease(String anchorId, int dim, boolean persistent) {
            this.anchorId = anchorId;
            this.dim = dim;
            this.persistent = persistent;
        }
    }

    private static final class PhysicalChunkRef {
        final ChunkKey key;
        final ForgeChunkManager.Ticket ticket;
        final Set<String> holders = new HashSet<String>();

        PhysicalChunkRef(ChunkKey key, ForgeChunkManager.Ticket ticket) {
            this.key = key;
            this.ticket = ticket;
        }
    }

    private static final String MODDATA_MODULE = "module";
    private static final String MODDATA_VERSION = "version";
    private static final String MODDATA_KIND = "kind";
    private static final String MODDATA_DIM = "dim";

    private static final AtomicBoolean CALLBACK_REGISTERED = new AtomicBoolean(false);
    private static volatile RtsChunkTicketManager activeInstance;

    private final RtsSettingsStore settingsStore;
    private final Logger log;
    private final Object lock = new Object();

    private final Map<String, AnchorLease> anchorLeases = new HashMap<String, AnchorLease>();
    private final Map<ChunkKey, PhysicalChunkRef> physicalChunks = new HashMap<ChunkKey, PhysicalChunkRef>();
    private final Map<Integer, List<ForgeChunkManager.Ticket>> dimTickets = new HashMap<Integer, List<ForgeChunkManager.Ticket>>();
    private boolean eventBusRegistered = false;

    /**
     * Registers the single {@code griddeck} ForgeChunkManager callback during {@code onRegister()} ({@code preInit}).
     * Safe to invoke multiple times; only registers once per JVM.
     */
    public static void ensureForgeCallbackRegistered() {
        if (!CALLBACK_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        if (GridDeckMod.instance == null) {
            return;
        }
        ForgeChunkManager.setForcedChunkLoadingCallback(GridDeckMod.instance, new ForgeChunkManager.LoadingCallback() {
            @Override
            public void ticketsLoaded(List<ForgeChunkManager.Ticket> tickets, World world) {
                if (tickets == null || tickets.isEmpty()) return;
                for (ForgeChunkManager.Ticket t : tickets) {
                    if (t == null) continue;
                    NBTTagCompound data = t.getModData();
                    String module = data != null && data.hasKey(MODDATA_MODULE) ? data.getString(MODDATA_MODULE) : "rts";
                    if ("rts".equals(module) || module.isEmpty()) {
                        // Always release loaded tickets here: Forge fires this BEFORE FMLServerStartingEvent enables
                        // extensions. RtsChunkTicketManager.rebuildPersistentTicketsOnEnable() will re-verify real
                        // TileRtsNodes and re-acquire validated persistent tickets once ext.rts is enabled.
                        ForgeChunkManager.releaseTicket(t);
                    }
                }
            }
        });
    }

    public RtsChunkTicketManager(RtsSettingsStore settingsStore, Logger log) {
        this.settingsStore = settingsStore;
        this.log = log;
    }

    public void attach() {
        synchronized (lock) {
            activeInstance = this;
            if (!eventBusRegistered) {
                MinecraftForge.EVENT_BUS.register(this);
                eventBusRegistered = true;
            }
        }
    }

    public void detachAndReleaseAll() {
        synchronized (lock) {
            if (activeInstance == this) {
                activeInstance = null;
            }
            if (eventBusRegistered) {
                try {
                    MinecraftForge.EVENT_BUS.unregister(this);
                } catch (Throwable ignored) {}
                eventBusRegistered = false;
            }
            releaseAllTicketsInternal();
        }
    }

    /**
     * Called on server main thread during {@code FMLServerStoppingEvent} (BEFORE world save) so zero stale
     * on-demand or unmanaged tickets are persisted to {@code forcedchunks.dat}.
     */
    public void onServerStopping() {
        synchronized (lock) {
            releaseAllTicketsInternal();
        }
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event == null || event.world == null || event.world.isRemote || event.world.provider == null) {
            return;
        }
        int dim = event.world.provider.dimensionId;
        synchronized (lock) {
            releaseDimensionTicketsInternal(dim);
        }
    }

    /**
     * Rebuilds persistent chunk-loading tickets on server startup ONLY for persisted fixed nodes whose
     * center chunk verifies a genuine {@link TileRtsNode} still holding {@code hasChunkLoader == true}.
     * Must run on the server main thread.
     */
    public void rebuildPersistentTicketsOnEnable() {
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        if (!cfg.allowPersistentChunkLoading) {
            return;
        }
        List<RtsNodeAnchorTable.PersistedNodeRecord> records = RtsNodeAnchorTable.listAllRecords();
        for (RtsNodeAnchorTable.PersistedNodeRecord rec : records) {
            if (rec == null || rec.virtual || !rec.hasChunkLoader) continue;
            TileRtsNode verified = verifyOrRestoreFixedNodeOnMainThread(rec);
            if (verified != null && verified.hasChunkLoader()) {
                int effRadius = Math.min(verified.getBaseRadius(), cfg.maxRadius);
                updateAnchorLeaseOnMainThread(
                    verified.getAnchorId(),
                    verified.getDimensionId(),
                    verified.xCoord,
                    verified.zCoord,
                    effRadius,
                    true);
            }
        }
    }

    /**
     * Attempts to load a fixed node's center chunk (if unloaded) to verify that the physical {@link TileRtsNode}
     * still exists. If the node was destroyed externally while unloaded/disabled, removes its stale index entry.
     * Must run on the server main thread.
     */
    public TileRtsNode verifyOrRestoreFixedNodeOnMainThread(RtsNodeAnchorTable.PersistedNodeRecord rec) {
        if (rec == null) return null;
        TileRtsNode loaded = RtsNodeAnchorTable.getLoaded(rec.anchorId);
        if (loaded != null && !loaded.isInvalid()) {
            return loaded;
        }
        WorldServer ws = getLoadedOrInitWorld(rec.dim);
        if (ws == null) return null;

        int cx = RtsGeometry.blockToChunk(rec.x);
        int cz = RtsGeometry.blockToChunk(rec.z);
        // Check quota before loading a completely unloaded center chunk
        boolean alreadyLoaded = ws.getChunkProvider().chunkExists(cx, cz);
        if (!alreadyLoaded) {
            RtsSettingsStore.Data cfg = settingsStore.snapshot();
            synchronized (lock) {
                if (cfg.maxForcedChunksPerNode <= 0 || cfg.maxForcedChunksGlobal <= 0) {
                    return null;
                }
                if (physicalChunks.size() >= cfg.maxForcedChunksGlobal
                    && !physicalChunks.containsKey(new ChunkKey(rec.dim, cx, cz))) {
                    return null;
                }
            }
            // Load only the single center chunk to verify TileRtsNode existence
            ws.getChunkProvider().provideChunk(cx, cz);
        }

        TileEntity te = ws.getTileEntity(rec.x, rec.y, rec.z);
        if (te instanceof TileRtsNode && !te.isInvalid()) {
            TileRtsNode node = (TileRtsNode) te;
            RtsNodeAnchorTable.onTileLoadedOrUpdated(node);
            return node;
        }

        // Physical node no longer exists -> purge stale record from per-save index!
        if (log != null) {
            log.info("[ext.rts] Purged stale fixed node {} at D{} ({},{},{}) - block no longer exists",
                rec.anchorId, Integer.valueOf(rec.dim), Integer.valueOf(rec.x),
                Integer.valueOf(rec.y), Integer.valueOf(rec.z));
        }
        RtsNodeAnchorTable.removeStaleIndexEntry(rec.anchorId);
        releaseAnchorLeaseOnMainThread(rec.anchorId);
        return null;
    }

    /**
     * Ensures the target dimension and center chunk of a virtual coordinate anchor are accessible
     * under chunk-loading quotas without requiring any physical {@link TileRtsNode} block.
     * Must run on the server main thread.
     */
    public boolean ensureVirtualAnchorCenterChunkOnMainThread(RtsNodeAnchorTable.PersistedNodeRecord rec) {
        if (rec == null || !rec.virtual) return false;
        WorldServer ws = getLoadedOrInitWorld(rec.dim);
        if (ws == null) return false;
        int cx = RtsGeometry.blockToChunk(rec.x);
        int cz = RtsGeometry.blockToChunk(rec.z);
        if (ws.getChunkProvider().chunkExists(cx, cz)) {
            return true;
        }
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        synchronized (lock) {
            if (cfg.maxForcedChunksPerNode <= 0 || cfg.maxForcedChunksGlobal <= 0) {
                return false;
            }
            if (physicalChunks.size() >= cfg.maxForcedChunksGlobal
                && !physicalChunks.containsKey(new ChunkKey(rec.dim, cx, cz))) {
                return false;
            }
        }
        ws.getChunkProvider().provideChunk(cx, cz);
        return true;
    }

    /**
     * Ensures chunk-loading tickets cover the horizontal cylinder of a fixed node up to
     * {@code maxForcedChunksPerNode} and {@code maxForcedChunksGlobal} (sorted center-outward).
     * Never used for mobile anchors (mobile anchors strictly read already-loaded chunks).
     * Must run on the server main thread.
     */
    public void updateAnchorLeaseOnMainThread(String anchorId, int dim, int centerX, int centerZ,
        int radius, boolean persistent) {
        if (anchorId == null || !anchorId.startsWith(TileRtsNode.FIXED_PREFIX)) {
            return;
        }
        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        if (persistent && !cfg.allowPersistentChunkLoading) {
            releaseAnchorLeaseOnMainThread(anchorId);
            return;
        }
        WorldServer ws = getLoadedOrInitWorld(dim);
        if (ws == null) {
            return;
        }

        List<RtsGeometry.ChunkCoord> targetChunks = RtsGeometry.chunksInCylinderSorted(centerX, centerZ, radius);
        Set<ChunkKey> desiredSet = new LinkedHashSet<ChunkKey>(targetChunks.size());
        for (RtsGeometry.ChunkCoord cc : targetChunks) {
            desiredSet.add(new ChunkKey(dim, cc.cx, cc.cz));
        }

        synchronized (lock) {
            AnchorLease lease = anchorLeases.get(anchorId);
            if (lease == null) {
                lease = new AnchorLease(anchorId, dim, persistent);
                anchorLeases.put(anchorId, lease);
            } else {
                if (lease.dim != dim) {
                    releaseAnchorLeaseLocked(anchorId);
                    lease = new AnchorLease(anchorId, dim, persistent);
                    anchorLeases.put(anchorId, lease);
                } else {
                    lease.persistent = persistent;
                }
            }

            // 1. Release chunks no longer desired or exceeding per-node cap
            Iterator<ChunkKey> it = lease.granted.iterator();
            while (it.hasNext()) {
                ChunkKey ck = it.next();
                if (!desiredSet.contains(ck) || lease.granted.size() > cfg.maxForcedChunksPerNode) {
                    it.remove();
                    releasePhysicalRefLocked(ck, anchorId);
                }
            }

            lease.denied.clear();

            // 2. Grant desired chunks center-outward respecting both per-node and global caps
            for (ChunkKey ck : desiredSet) {
                if (lease.granted.contains(ck)) {
                    continue;
                }
                if (lease.granted.size() >= cfg.maxForcedChunksPerNode) {
                    lease.denied.add(ck);
                    continue;
                }
                if (acquirePhysicalRefLocked(ws, ck, anchorId, persistent, cfg.maxForcedChunksGlobal)) {
                    lease.granted.add(ck);
                } else {
                    lease.denied.add(ck);
                }
            }
        }
    }

    public void releaseAnchorLeaseOnMainThread(String anchorId) {
        if (anchorId == null) return;
        synchronized (lock) {
            releaseAnchorLeaseLocked(anchorId);
        }
    }

    public boolean isChunkForcedForAnchor(String anchorId, int dim, int cx, int cz) {
        synchronized (lock) {
            AnchorLease lease = anchorLeases.get(anchorId);
            return lease != null && lease.granted.contains(new ChunkKey(dim, cx, cz));
        }
    }

    public boolean isChunkQuotaDeniedForAnchor(String anchorId, int dim, int cx, int cz) {
        synchronized (lock) {
            AnchorLease lease = anchorLeases.get(anchorId);
            return lease != null && lease.denied.contains(new ChunkKey(dim, cx, cz));
        }
    }

    public int getForcedCountForAnchor(String anchorId) {
        synchronized (lock) {
            AnchorLease lease = anchorLeases.get(anchorId);
            return lease != null ? lease.granted.size() : 0;
        }
    }

    public int getTotalForcedPhysicalChunks() {
        synchronized (lock) {
            return physicalChunks.size();
        }
    }

    public boolean hasPersistentLease(String anchorId) {
        synchronized (lock) {
            AnchorLease lease = anchorLeases.get(anchorId);
            return lease != null && lease.persistent;
        }
    }

    private boolean acquirePhysicalRefLocked(WorldServer ws, ChunkKey ck, String anchorId,
        boolean persistent, int maxGlobal) {
        PhysicalChunkRef existing = physicalChunks.get(ck);
        if (existing != null) {
            existing.holders.add(anchorId);
            return true;
        }
        if (physicalChunks.size() >= maxGlobal) {
            return false;
        }
        ForgeChunkManager.Ticket ticket = obtainTicketWithCapacityLocked(ws, ck.dim, persistent);
        if (ticket == null) {
            return false;
        }
        try {
            ForgeChunkManager.forceChunk(ticket, new ChunkCoordIntPair(ck.cx, ck.cz));
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[ext.rts] forceChunk({}, {}, {}) failed: {}",
                    Integer.valueOf(ck.dim), Integer.valueOf(ck.cx), Integer.valueOf(ck.cz), t.getMessage());
            }
            return false;
        }
        PhysicalChunkRef ref = new PhysicalChunkRef(ck, ticket);
        ref.holders.add(anchorId);
        physicalChunks.put(ck, ref);
        return true;
    }

    private void releasePhysicalRefLocked(ChunkKey ck, String anchorId) {
        PhysicalChunkRef ref = physicalChunks.get(ck);
        if (ref == null) return;
        ref.holders.remove(anchorId);
        if (!ref.holders.isEmpty()) {
            return;
        }
        physicalChunks.remove(ck);
        try {
            ForgeChunkManager.unforceChunk(ref.ticket, new ChunkCoordIntPair(ck.cx, ck.cz));
        } catch (Throwable ignored) {}

        // Release ticket back to Forge pool once it holds 0 forced chunks
        if (ref.ticket.getChunkList().isEmpty()) {
            try {
                ForgeChunkManager.releaseTicket(ref.ticket);
            } catch (Throwable ignored) {}
            List<ForgeChunkManager.Ticket> list = dimTickets.get(Integer.valueOf(ck.dim));
            if (list != null) {
                list.remove(ref.ticket);
                if (list.isEmpty()) {
                    dimTickets.remove(Integer.valueOf(ck.dim));
                }
            }
        }
    }

    private ForgeChunkManager.Ticket obtainTicketWithCapacityLocked(WorldServer ws, int dim, boolean persistent) {
        Integer dimKey = Integer.valueOf(dim);
        List<ForgeChunkManager.Ticket> list = dimTickets.get(dimKey);
        if (list == null) {
            list = new ArrayList<ForgeChunkManager.Ticket>();
            dimTickets.put(dimKey, list);
        }
        for (ForgeChunkManager.Ticket t : list) {
            if (t == null) continue;
            int cap = t.getChunkListDepth() > 0
                ? Math.min(t.getChunkListDepth(), t.getMaxChunkListDepth())
                : t.getMaxChunkListDepth();
            if (t.getChunkList().size() < cap) {
                return t;
            }
        }
        if (GridDeckMod.instance == null) {
            return null;
        }
        int avail = ForgeChunkManager.ticketCountAvailableFor(GridDeckMod.instance, ws);
        if (avail <= 0) {
            return null;
        }
        ForgeChunkManager.Ticket created = ForgeChunkManager.requestTicket(
            GridDeckMod.instance, ws, ForgeChunkManager.Type.NORMAL);
        if (created == null) {
            return null;
        }
        NBTTagCompound modData = created.getModData();
        if (modData != null) {
            modData.setString(MODDATA_MODULE, "rts");
            modData.setInteger(MODDATA_VERSION, 1);
            modData.setString(MODDATA_KIND, persistent ? "persistent" : "ondemand");
            modData.setInteger(MODDATA_DIM, dim);
        }
        list.add(created);
        return created;
    }

    private void releaseAnchorLeaseLocked(String anchorId) {
        AnchorLease lease = anchorLeases.remove(anchorId);
        if (lease == null) return;
        for (ChunkKey ck : new ArrayList<ChunkKey>(lease.granted)) {
            releasePhysicalRefLocked(ck, anchorId);
        }
        lease.granted.clear();
        lease.denied.clear();
    }

    private void releaseDimensionTicketsInternal(int dim) {
        List<String> affectedAnchors = new ArrayList<String>();
        for (AnchorLease lease : anchorLeases.values()) {
            if (lease.dim == dim) {
                affectedAnchors.add(lease.anchorId);
            }
        }
        for (String id : affectedAnchors) {
            releaseAnchorLeaseLocked(id);
        }
        List<ForgeChunkManager.Ticket> leftover = dimTickets.remove(Integer.valueOf(dim));
        if (leftover != null) {
            for (ForgeChunkManager.Ticket t : leftover) {
                try {
                    ForgeChunkManager.releaseTicket(t);
                } catch (Throwable ignored) {}
            }
        }
        Iterator<Map.Entry<ChunkKey, PhysicalChunkRef>> it = physicalChunks.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getKey().dim == dim) {
                it.remove();
            }
        }
    }

    private void releaseAllTicketsInternal() {
        for (String id : new ArrayList<String>(anchorLeases.keySet())) {
            releaseAnchorLeaseLocked(id);
        }
        anchorLeases.clear();
        for (List<ForgeChunkManager.Ticket> list : dimTickets.values()) {
            if (list == null) continue;
            for (ForgeChunkManager.Ticket t : list) {
                try {
                    ForgeChunkManager.releaseTicket(t);
                } catch (Throwable ignored) {}
            }
        }
        dimTickets.clear();
        physicalChunks.clear();
    }

    private static WorldServer getLoadedOrInitWorld(int dim) {
        WorldServer ws = DimensionManager.getWorld(dim);
        if (ws != null) return ws;
        try {
            if (DimensionManager.isDimensionRegistered(dim)) {
                DimensionManager.initDimension(dim);
                return DimensionManager.getWorld(dim);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public Map<String, Object> debugSummary() {
        synchronized (lock) {
            Map<String, Object> m = new HashMap<String, Object>();
            m.put("activeLeases", Integer.valueOf(anchorLeases.size()));
            m.put("forcedPhysicalChunks", Integer.valueOf(physicalChunks.size()));
            int totalTickets = 0;
            for (List<ForgeChunkManager.Ticket> list : dimTickets.values()) {
                totalTickets += list != null ? list.size() : 0;
            }
            m.put("activeTickets", Integer.valueOf(totalTickets));
            return Collections.unmodifiableMap(m);
        }
    }
}
