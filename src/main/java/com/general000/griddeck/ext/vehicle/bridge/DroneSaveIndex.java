package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Per-save isolated mixed fleet index ({@code <worldDir>/data/griddeck_vehicles.json}) unifying
 * both flying {@link EntityScoutDrone} and tracked {@link EntityGroundRover} live references.
 */
public final class DroneSaveIndex {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "griddeck_vehicles.json";

    private static final ConcurrentHashMap<String, GridDeckVehicleEntity> LIVE_ENTITIES = new ConcurrentHashMap<String, GridDeckVehicleEntity>();
    private static final Map<String, DroneInfo> PERSISTED = new LinkedHashMap<String, DroneInfo>();
    private static volatile boolean infiniteEnergyGlobal = false;
    private static volatile File activeFile;
    private static volatile Logger activeLog;
    private static volatile long lastSaveMs = 0L;

    public static final class FilePayload {
        public int schemaVersion = 2;
        public List<DroneInfo> drones = new ArrayList<DroneInfo>();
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

    public static synchronized void initForWorld(File saveDataDir, Logger log) {
        activeLog = log;
        LIVE_ENTITIES.clear();
        PERSISTED.clear();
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
    }

    public static void registerLive(GridDeckVehicleEntity entity) {
        if (entity == null) return;
        String id = entity.getDroneId();
        if (id == null || id.isEmpty()) return;
        LIVE_ENTITIES.put(id, entity);
        updateSnapshot(entity, false);
    }

    public static void unregisterLive(GridDeckVehicleEntity entity, boolean permanentlyRemoved) {
        if (entity == null) return;
        String id = entity.getDroneId();
        if (id == null || id.isEmpty()) return;
        LIVE_ENTITIES.remove(id, entity);
        synchronized (DroneSaveIndex.class) {
            if (permanentlyRemoved) {
                PERSISTED.remove(id);
                saveLocked(true);
            } else {
                DroneInfo snap = entity.toDroneInfo(32);
                snap.loaded = false;
                PERSISTED.put(id, snap);
                saveLocked(false);
            }
        }
    }

    public static void updateSnapshot(GridDeckVehicleEntity entity, boolean forceSave) {
        if (entity == null) return;
        DroneInfo snap = entity.toDroneInfo(32);
        synchronized (DroneSaveIndex.class) {
            PERSISTED.put(snap.droneId, snap);
            saveLocked(forceSave);
        }
    }

    public static GridDeckVehicleEntity getLive(String droneId) {
        if (droneId == null || droneId.isEmpty()) return null;
        GridDeckVehicleEntity e = LIVE_ENTITIES.get(droneId);
        if (e != null && !e.isAliveAndLoaded()) {
            LIVE_ENTITIES.remove(droneId, e);
            return null;
        }
        return e;
    }

    public static synchronized List<DroneInfo> listAll(int maxMobileRadius) {
        List<DroneInfo> out = new ArrayList<DroneInfo>(PERSISTED.size());
        for (Map.Entry<String, DroneInfo> entry : PERSISTED.entrySet()) {
            String id = entry.getKey();
            GridDeckVehicleEntity live = getLive(id);
            if (live != null) {
                DroneInfo snap = live.toDroneInfo(maxMobileRadius);
                PERSISTED.put(id, snap);
                out.add(snap.copy());
            } else {
                DroneInfo off = entry.getValue().copy();
                off.loaded = false;
                off.charging = false;
                off.radius = Math.max(4, Math.min(off.radius > 0 ? off.radius : 12, maxMobileRadius));
                out.add(off);
            }
        }
        return out;
    }

    public static synchronized DroneInfo find(String droneId, int maxMobileRadius) {
        if (droneId == null || droneId.isEmpty()) return null;
        GridDeckVehicleEntity live = getLive(droneId);
        if (live != null) {
            DroneInfo snap = live.toDroneInfo(maxMobileRadius);
            PERSISTED.put(droneId, snap);
            return snap.copy();
        }
        DroneInfo off = PERSISTED.get(droneId);
        if (off == null) return null;
        DroneInfo c = off.copy();
        c.loaded = false;
        c.charging = false;
        c.radius = Math.max(4, Math.min(c.radius > 0 ? c.radius : 12, maxMobileRadius));
        return c;
    }

    public static synchronized void removeRecord(String droneId) {
        if (droneId == null) return;
        LIVE_ENTITIES.remove(droneId);
        PERSISTED.remove(droneId);
        saveLocked(true);
    }

    private static void loadLocked() {
        if (activeFile == null || !activeFile.isFile()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(activeFile), StandardCharsets.UTF_8)) {
            FilePayload fp = GSON.fromJson(r, FilePayload.class);
            if (fp != null && fp.drones != null) {
                for (DroneInfo d : fp.drones) {
                    if (d != null && d.droneId != null && !d.droneId.isEmpty()) {
                        if (d.vehicleClass == null || d.vehicleClass.isEmpty()) {
                            d.vehicleClass = "air";
                        }
                        d.loaded = false;
                        PERSISTED.put(d.droneId, d);
                    }
                }
            }
        } catch (Exception e) {
            if (activeLog != null) activeLog.warn("[ext.vehicle] Failed to load {}: {}", FILE_NAME, e.getMessage());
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
        File parent = activeFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, activeFile.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception e) {
            if (activeLog != null) activeLog.warn("[ext.vehicle] Failed to write {}: {}", FILE_NAME, e.getMessage());
            return;
        }
        if (activeFile.exists() && !activeFile.delete()) {
            writeDirect(fp);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(activeFile)) {
            writeDirect(fp);
            tmp.delete();
        }
    }

    private static void writeDirect(FilePayload fp) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(activeFile), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception ignored) {}
    }
}
