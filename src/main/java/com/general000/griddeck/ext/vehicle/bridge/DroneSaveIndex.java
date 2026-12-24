package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Per-save isolated mixed fleet index ({@code <worldDir>/data/griddeck_vehicles.json}) unifying
 * both flying {@link EntityScoutDrone} and tracked {@link EntityGroundRover} live references.
 * <p>
 * Concurrency &amp; safety guarantees (P0-7, P0-9):
 * <ul>
 *   <li>All off-main-thread reads ({@link #listAll}, {@link #find}) read strictly from immutable
 *       {@link #SNAPSHOTS} published on the server main thread — ZERO concurrent reads of live Minecraft
 *       {@code Entity} fields or mutable waypoint lists.</li>
 *   <li>Persists recalled offline vehicle IDs into {@code recalledTombstones} via {@link AtomicJsonStore}
 *       so unloaded vehicles recalled from Web UI self-destruct immediately on chunk reload instead of resurrecting.</li>
 *   <li>Detects and regenerates duplicate live IDs on load (e.g. WorldEdit/NBT copies).</li>
 *   <li>Enforces global &amp; per-player spawn quotas for both in-world item use and Web RPC spawning.</li>
 * </ul>
 */
public final class DroneSaveIndex {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "griddeck_vehicles.json";
    private static final int MAX_TOMBSTONES = 2048;

    private static final ConcurrentHashMap<String, GridDeckVehicleEntity> LIVE_ENTITIES =
        new ConcurrentHashMap<String, GridDeckVehicleEntity>();
    /** Thread-safe main-thread-published snapshots read by Netty/async threads without touching live Entities. */
    private static final ConcurrentHashMap<String, DroneInfo> SNAPSHOTS =
        new ConcurrentHashMap<String, DroneInfo>();
    private static final Map<String, DroneInfo> PERSISTED = new LinkedHashMap<String, DroneInfo>();
    private static final LinkedHashSet<String> RECALLED_TOMBSTONES = new LinkedHashSet<String>();

    private static volatile boolean infiniteEnergyGlobal = false;
    private static volatile int maxDronesPerPlayerLimit = 4;
    private static volatile int maxDronesGlobalLimit = 16;
    private static volatile File activeFile;
    private static volatile Logger activeLog;
    private static volatile long lastSaveMs = 0L;

    public static final class FilePayload {
        public int schemaVersion = 3;
        public List<DroneInfo> drones = new ArrayList<DroneInfo>();
        public List<String> recalledTombstones = new ArrayList<String>();
    }

    private DroneSaveIndex() {}

    public static String newDroneId() {
        return newDroneId("drn");
    }

    public static String newDroneId(String prefix) {
        String p = (prefix != null && !prefix.isEmpty()) ? prefix : "drn";
        return p + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    public static boolean isInfiniteEnergy() {
        return infiniteEnergyGlobal;
    }

    public static void setInfiniteEnergy(boolean infinite) {
        infiniteEnergyGlobal = infinite;
    }

    public static void setQuotaLimits(int maxPerPlayer, int maxGlobal) {
        maxDronesPerPlayerLimit = Math.max(1, maxPerPlayer);
        maxDronesGlobalLimit = Math.max(1, maxGlobal);
    }

    /**
     * Checks global &amp; per-player vehicle quotas before spawning a vehicle (in-world item or Web RPC).
     * Returns {@code null} when within quota, or a descriptive error message when quota is exceeded.
     */
    public static String checkSpawnQuota(String ownerName) {
        int total = 0;
        int ownCount = 0;
        String cleanOwner = ownerName != null ? ownerName.trim() : "";
        for (DroneInfo d : SNAPSHOTS.values()) {
            if (d == null) continue;
            total++;
            if (!cleanOwner.isEmpty() && d.owner != null && d.owner.trim().equalsIgnoreCase(cleanOwner)) {
                ownCount++;
            }
        }
        if (total >= maxDronesGlobalLimit) {
            return "全局载具数量已达上限 (" + maxDronesGlobalLimit + ")";
        }
        if (!cleanOwner.isEmpty() && ownCount >= maxDronesPerPlayerLimit) {
            return "个人载具数量已达上限 (" + maxDronesPerPlayerLimit + ")";
        }
        return null;
    }

    /** Returns true if an ID is currently in use (live or persisted) or permanently tombstoned. */
    public static synchronized boolean hasIdConflict(String droneId) {
        if (droneId == null || droneId.isEmpty()) return false;
        return LIVE_ENTITIES.containsKey(droneId)
            || PERSISTED.containsKey(droneId)
            || RECALLED_TOMBSTONES.contains(droneId);
    }

    public static synchronized void initForWorld(File saveDataDir, Logger log) {
        activeLog = log;
        LIVE_ENTITIES.clear();
        SNAPSHOTS.clear();
        PERSISTED.clear();
        RECALLED_TOMBSTONES.clear();
        lastSaveMs = 0L;
        if (saveDataDir == null) {
            activeFile = null;
            return;
        }
        if (!saveDataDir.exists()) {
            saveDataDir.mkdirs();
        }
        activeFile = new File(saveDataDir, FILE_NAME);
        loadLocked();
    }

    public static synchronized void flushAndClear() {
        saveLocked(true);
        LIVE_ENTITIES.clear();
        for (Map.Entry<String, DroneInfo> e : SNAPSHOTS.entrySet()) {
            DroneInfo c = e.getValue().copy();
            c.loaded = false;
            c.charging = false;
            SNAPSHOTS.put(e.getKey(), c);
        }
    }

    public static synchronized boolean isTombstoned(String droneId) {
        return droneId != null && !droneId.isEmpty() && RECALLED_TOMBSTONES.contains(droneId);
    }

    /**
     * Permanently removes a vehicle record and records a persisted tombstone so that if an unloaded
     * chunk containing the old entity later reloads, the entity immediately self-destructs without resurrecting.
     */
    public static synchronized void recordTombstone(String droneId) {
        if (droneId == null || droneId.trim().isEmpty()) return;
        String id = droneId.trim();
        LIVE_ENTITIES.remove(id);
        SNAPSHOTS.remove(id);
        PERSISTED.remove(id);
        RECALLED_TOMBSTONES.add(id);
        while (RECALLED_TOMBSTONES.size() > MAX_TOMBSTONES) {
            String oldest = RECALLED_TOMBSTONES.iterator().next();
            RECALLED_TOMBSTONES.remove(oldest);
        }
        saveLocked(true);
    }

    public static boolean isRegisteredLive(GridDeckVehicleEntity entity) {
        if (entity == null) return false;
        String id = entity.getDroneId();
        return id != null && !id.isEmpty() && LIVE_ENTITIES.get(id) == entity;
    }

    /**
     * Registers a loaded vehicle on the server main thread.
     * Refuses tombstoned vehicles (returns {@code false} so caller calls {@code setDead()}) and
     * automatically regenerates a unique ID if another live entity already owns the same ID.
     */
    public static boolean registerLive(GridDeckVehicleEntity entity) {
        if (entity == null) return false;
        String id = entity.getDroneId();
        if (id == null || id.isEmpty()) return false;
        synchronized (DroneSaveIndex.class) {
            if (RECALLED_TOMBSTONES.contains(id)) {
                return false;
            }
            GridDeckVehicleEntity existing = LIVE_ENTITIES.get(id);
            if (existing != null && existing != entity && existing.isAliveAndLoaded()) {
                String prefix = "ground".equalsIgnoreCase(entity.getVehicleClass()) ? "rov" : "drn";
                String freshId = newUniqueIdLocked(prefix);
                entity.setDroneId(freshId);
                id = freshId;
            }
            LIVE_ENTITIES.put(id, entity);
        }
        updateSnapshot(entity, false);
        return true;
    }

    public static void unregisterLive(GridDeckVehicleEntity entity, boolean permanentlyRemoved) {
        if (entity == null) return;
        String id = entity.getDroneId();
        if (id == null || id.isEmpty()) return;
        LIVE_ENTITIES.remove(id, entity);
        synchronized (DroneSaveIndex.class) {
            if (permanentlyRemoved) {
                PERSISTED.remove(id);
                SNAPSHOTS.remove(id);
                saveLocked(true);
            } else {
                DroneInfo snap = entity.toDroneInfo(32);
                snap.loaded = false;
                snap.charging = false;
                PERSISTED.put(id, snap);
                SNAPSHOTS.put(id, snap.copy());
                saveLocked(false);
            }
        }
    }

    /** Marks all live vehicles currently in the unloaded dimension as offline ({@code loaded=false}). Main thread. */
    public static void markDimensionUnloaded(int dim) {
        List<GridDeckVehicleEntity> affected = new ArrayList<GridDeckVehicleEntity>();
        for (GridDeckVehicleEntity e : LIVE_ENTITIES.values()) {
            if (e != null && e.getDimensionId() == dim) {
                affected.add(e);
            }
        }
        for (GridDeckVehicleEntity e : affected) {
            unregisterLive(e, false);
        }
    }

    /** Publishes an immutable {@link DroneInfo} snapshot on the server main thread. */
    public static void updateSnapshot(GridDeckVehicleEntity entity, boolean forceSave) {
        if (entity == null) return;
        String id = entity.getDroneId();
        if (id == null || id.isEmpty()) return;
        DroneInfo snap = entity.toDroneInfo(32);
        synchronized (DroneSaveIndex.class) {
            if (RECALLED_TOMBSTONES.contains(id)) {
                return;
            }
            PERSISTED.put(snap.droneId, snap);
            SNAPSHOTS.put(snap.droneId, snap.copy());
            saveLocked(forceSave);
        }
    }

    /** Main-thread-only live entity lookup for issuing movement/control/recall commands. */
    public static GridDeckVehicleEntity getLive(String droneId) {
        if (droneId == null || droneId.isEmpty()) return null;
        GridDeckVehicleEntity e = LIVE_ENTITIES.get(droneId);
        if (e != null && !e.isAliveAndLoaded()) {
            LIVE_ENTITIES.remove(droneId, e);
            synchronized (DroneSaveIndex.class) {
                DroneInfo cur = PERSISTED.get(droneId);
                if (cur != null && cur.loaded) {
                    DroneInfo off = cur.copy();
                    off.loaded = false;
                    off.charging = false;
                    PERSISTED.put(droneId, off);
                    SNAPSHOTS.put(droneId, off.copy());
                }
            }
            return null;
        }
        return e;
    }

    /**
     * Thread-safe snapshot listing safe to invoke from ANY thread (Netty/async/main).
     * Never accesses live {@code Entity} instances directly.
     */
    public static List<DroneInfo> listAll(int maxMobileRadius) {
        List<DroneInfo> out = new ArrayList<DroneInfo>(SNAPSHOTS.size());
        for (DroneInfo snap : SNAPSHOTS.values()) {
            if (snap == null) continue;
            DroneInfo copy = snap.copy();
            copy.radius = Math.max(4, Math.min(copy.radius > 0 ? copy.radius : 12, maxMobileRadius));
            out.add(copy);
        }
        return out;
    }

    /**
     * Thread-safe single-vehicle snapshot lookup safe to invoke from ANY thread.
     * Never accesses live {@code Entity} instances directly.
     */
    public static DroneInfo find(String droneId, int maxMobileRadius) {
        if (droneId == null || droneId.isEmpty()) return null;
        DroneInfo snap = SNAPSHOTS.get(droneId);
        if (snap == null) return null;
        DroneInfo c = snap.copy();
        c.radius = Math.max(4, Math.min(c.radius > 0 ? c.radius : 12, maxMobileRadius));
        return c;
    }

    public static synchronized void removeRecord(String droneId) {
        if (droneId == null) return;
        LIVE_ENTITIES.remove(droneId);
        SNAPSHOTS.remove(droneId);
        PERSISTED.remove(droneId);
        saveLocked(true);
    }

    /** Package-private/public helper for tests to seed persisted snapshots cleanly without live Minecraft entities. */
    public static synchronized void putSnapshotForTest(DroneInfo info) {
        if (info == null || info.droneId == null || info.droneId.isEmpty()) return;
        PERSISTED.put(info.droneId, info.copy());
        SNAPSHOTS.put(info.droneId, info.copy());
        saveLocked(true);
    }

    public static synchronized Set<String> tombstonesSnapshot() {
        return new LinkedHashSet<String>(RECALLED_TOMBSTONES);
    }

    private static String newUniqueIdLocked(String prefix) {
        for (int i = 0; i < 16; i++) {
            String candidate = newDroneId(prefix);
            if (!LIVE_ENTITIES.containsKey(candidate)
                && !PERSISTED.containsKey(candidate)
                && !RECALLED_TOMBSTONES.contains(candidate)) {
                return candidate;
            }
        }
        return newDroneId(prefix);
    }

    private static void loadLocked() {
        if (activeFile == null) return;
        try {
            FilePayload fp = AtomicJsonStore.readJsonWithFallback(activeFile, FilePayload.class, GSON);
            if (fp != null) {
                if (fp.recalledTombstones != null) {
                    for (String tid : fp.recalledTombstones) {
                        if (tid != null && !tid.trim().isEmpty()) {
                            RECALLED_TOMBSTONES.add(tid.trim());
                        }
                    }
                }
                if (fp.drones != null) {
                    for (DroneInfo d : fp.drones) {
                        if (d != null && d.droneId != null && !d.droneId.isEmpty()
                            && !RECALLED_TOMBSTONES.contains(d.droneId)) {
                            if (d.vehicleClass == null || d.vehicleClass.isEmpty()) {
                                d.vehicleClass = "air";
                            }
                            d.loaded = false;
                            d.charging = false;
                            PERSISTED.put(d.droneId, d);
                            SNAPSHOTS.put(d.droneId, d.copy());
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (activeLog != null) activeLog.warn("[ext.vehicle] Failed to load {}: {}", FILE_NAME, t.getMessage());
        }
    }

    private static void saveLocked(boolean force) {
        if (activeFile == null) return;
        long now = System.currentTimeMillis();
        if (!force && (now - lastSaveMs) < 3_000L) {
            return;
        }
        lastSaveMs = now;
        FilePayload fp = new FilePayload();
        fp.drones = new ArrayList<DroneInfo>(PERSISTED.values());
        fp.recalledTombstones = new ArrayList<String>(RECALLED_TOMBSTONES);
        try {
            AtomicJsonStore.writeJsonAtomic(activeFile, fp, GSON);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (activeLog != null) activeLog.warn("[ext.vehicle] Failed to write {}: {}", FILE_NAME, t.getMessage());
        }
    }
}
