package com.general000.griddeck.ext.storageplus.bridge;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import org.apache.logging.log4j.Logger;

/**
 * Pure-reflection bridge for AE2InfinityCell ({@code cn.dancingsnow.aeinfinitycell.*}) and
 * AE2thing disk storage ({@code com.asdflj.ae2thing.common.storage.StorageManager}).
 * <p>
 * Scans live {@code InfinityCellStorage.getInstance()} cache, inspects {@code <world>/data/AEInfinityCell/*.dat}
 * files (including unmounted/orphan {@code .dat} audit), and summarizes {@code AE2ThingAPI.instance().getStorageManager()}
 * disks &amp; linked grids.
 */
public final class InfinityCellBridge {

    public static final int MAX_CELLS = 500;
    public static final int MAX_AE2THING_DISKS = 300;
    private static final int MAX_ORPHAN_NBT_PARSES = 64;
    private static final long MAX_NBT_FILE_BYTES = 16L * 1024L * 1024L;

    private final StoragePlusModProbe modProbe;
    private final Logger log;

    private final boolean infinityLoaded;
    private final boolean ae2ThingLoaded;

    private final Class<?> clsInfinityStorage;
    private final Class<?> clsAe2ThingApi;
    private final Class<?> clsStorageManager;

    private volatile File lastKnownDatDir;
    private volatile Map<String, Map<String, Object>> cachedDatAudit = Collections.emptyMap();
    private volatile long lastDatAuditAtMs = 0L;

    public InfinityCellBridge(StoragePlusModProbe modProbe, Logger log) {
        this.modProbe = modProbe;
        this.log = log;
        this.infinityLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_AEINFINITYCELL);
        this.ae2ThingLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2THING);

        if (this.infinityLoaded) {
            this.clsInfinityStorage = StoragePlusModProbe.findClass(
                "cn.dancingsnow.aeinfinitycell.storage.InfinityCellStorage",
                "cn.dancingsnow.aeinfinitycell.common.storage.InfinityCellStorage",
                "cn.dancingsnow.aeinfinitycell.data.InfinityCellStorage",
                "cn.dancingsnow.aeinfinitycell.InfinityCellStorage");
        } else {
            this.clsInfinityStorage = null;
        }

        if (this.ae2ThingLoaded) {
            this.clsAe2ThingApi = StoragePlusModProbe.findClass(
                "com.asdflj.ae2thing.api.AE2ThingAPI",
                "com.asdflj.ae2thing.AE2ThingAPI");
            this.clsStorageManager = StoragePlusModProbe.findClass(
                "com.asdflj.ae2thing.common.storage.StorageManager",
                "com.asdflj.ae2thing.storage.StorageManager");
        } else {
            this.clsAe2ThingApi = null;
            this.clsStorageManager = null;
        }
    }

    public boolean isInfinityModLoaded() {
        return infinityLoaded;
    }

    public boolean isAe2ThingModLoaded() {
        return ae2ThingLoaded;
    }

    public boolean isInfinityAvailable() {
        return infinityLoaded && clsInfinityStorage != null;
    }

    public boolean isAe2ThingStorageAvailable() {
        return ae2ThingLoaded && (clsAe2ThingApi != null || clsStorageManager != null);
    }

    public String getInfinityHealthStatus() {
        if (!infinityLoaded) {
            return "SKIPPED";
        }
        return isInfinityAvailable() ? "ACTIVE" : "FALLBACK";
    }

    public String getInfinityDetectedVersion() {
        return modProbe.detectModVersion(StoragePlusModProbe.MOD_AEINFINITYCELL);
    }

    public String getInfinityHealthDetail() {
        if (!infinityLoaded) {
            return "aeinfinitycell not loaded";
        }
        return isInfinityAvailable()
            ? "InfinityCellStorage reflection + .dat file audit active"
            : "aeinfinitycell loaded, running .dat file fallback audit";
    }

    /**
     * Audits live 4-channel AE2InfinityCell cells (in-memory only on main thread), merges cached
     * async {@code .dat} file audit results (zero GZIP/disk I/O on the Minecraft main thread!),
     * and reads AE2thing StorageManager disks/grids. Must be invoked on the server main thread.
     */
    public Map<String, Object> scanInfinityAndDisks() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("infinityAvailable", Boolean.valueOf(infinityLoaded));
        out.put("ae2ThingAvailable", Boolean.valueOf(ae2ThingLoaded));
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        Map<String, Map<String, Object>> cellMap = new LinkedHashMap<String, Map<String, Object>>();
        if (infinityLoaded) {
            readLiveInfinityCache(cellMap);
            File datDir = resolveInfinityCellDir();
            if (datDir != null) {
                this.lastKnownDatDir = datDir;
            }
            mergeCachedDatAudit(cellMap);
        }

        List<Map<String, Object>> cells = new ArrayList<Map<String, Object>>(cellMap.values());
        int mountedCount = 0;
        int orphanCount = 0;
        long totalFileBytes = 0L;
        for (int i = 0; i < cells.size(); i++) {
            Map<String, Object> c = cells.get(i);
            boolean mounted = StoragePlusModProbe.asBool(c.get("mounted"), false);
            if (mounted) mountedCount++;
            else orphanCount++;
            totalFileBytes += StoragePlusModProbe.asLong(c.get("fileBytes"), 0L);
        }

        List<Map<String, Object>> ae2ThingDisks = new ArrayList<Map<String, Object>>();
        int ae2ThingGridCount = 0;
        if (ae2ThingLoaded) {
            ae2ThingGridCount = readAe2ThingStorageManager(ae2ThingDisks);
        }

        out.put("infinityCells", cells);
        out.put("mountedCount", Integer.valueOf(mountedCount));
        out.put("orphanCount", Integer.valueOf(orphanCount));
        out.put("totalFileBytes", Long.valueOf(totalFileBytes));
        out.put("datAuditCachedAtMs", Long.valueOf(lastDatAuditAtMs));
        out.put("ae2ThingDisks", ae2ThingDisks);
        out.put("ae2ThingGridCount", Integer.valueOf(ae2ThingGridCount));
        return out;
    }

    /**
     * Runs the potentially heavy GZIP {@code *.dat} directory scan completely OFF the Minecraft
     * server main thread (scheduled via {@code ctx.scheduleAsync}) and updates the lock-free cache.
     */
    public void refreshDatAuditAsync() {
        if (!infinityLoaded) {
            return;
        }
        File dir = this.lastKnownDatDir;
        if (dir == null) {
            dir = resolveInfinityCellDir();
            if (dir != null) {
                this.lastKnownDatDir = dir;
            }
        }
        refreshDatAuditAsync(dir);
    }

    public void refreshDatAuditAsync(File datDir) {
        if (datDir == null || !datDir.isDirectory()) {
            return;
        }
        Map<String, Map<String, Object>> fresh = new LinkedHashMap<String, Map<String, Object>>();
        scanDatDirectory(datDir, fresh);
        this.cachedDatAudit = Collections.unmodifiableMap(fresh);
        this.lastDatAuditAtMs = System.currentTimeMillis();
    }

    private void mergeCachedDatAudit(Map<String, Map<String, Object>> liveByUuid) {
        Map<String, Map<String, Object>> cached = this.cachedDatAudit;
        if (cached == null || cached.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Map<String, Object>> e : cached.entrySet()) {
            String uuid = e.getKey();
            Map<String, Object> datRec = e.getValue();
            if (uuid == null || datRec == null) continue;
            Map<String, Object> existing = liveByUuid.get(uuid);
            if (existing != null) {
                existing.put("fileBytes", datRec.get("fileBytes"));
            } else if (liveByUuid.size() < MAX_CELLS) {
                liveByUuid.put(uuid, new LinkedHashMap<String, Object>(datRec));
            }
        }
    }

    // ---- AE2InfinityCell Cache + .dat Audit ----

    private void readLiveInfinityCache(Map<String, Map<String, Object>> byUuid) {
        if (clsInfinityStorage == null) {
            return;
        }
        try {
            Object instance = StoragePlusModProbe.resolveSingleton(clsInfinityStorage);
            if (instance == null) {
                return;
            }
            Object cacheObj = StoragePlusModProbe.readProp(
                instance,
                new String[] { "getCache", "getCells", "getStorageMap" },
                new String[] { "cache", "cells", "storageMap", "dataMap" });
            if (!(cacheObj instanceof Map)) {
                return;
            }
            Map<?, ?> cache = (Map<?, ?>) cacheObj;
            for (Map.Entry<?, ?> entry : cache.entrySet()) {
                if (byUuid.size() >= MAX_CELLS) {
                    break;
                }
                if (entry.getKey() == null) {
                    continue;
                }
                String uuid = String.valueOf(entry.getKey()).trim();
                if (uuid.isEmpty()) {
                    continue;
                }
                Map<String, Object> rec = extractCellRecord(uuid, entry.getValue(), true);
                byUuid.put(uuid, rec);
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] InfinityCellStorage cache read failed: {}", t.getMessage());
            }
        }
    }

    private File resolveInfinityCellDir() {
        File dataDir = StoragePlusModProbe.resolveWorldDataDir();
        if (dataDir != null) {
            File d1 = new File(dataDir, "AEInfinityCell");
            if (d1.isDirectory()) return d1;
            File d2 = new File(dataDir, "aeinfinitycell");
            if (d2.isDirectory()) return d2;
        }
        File worldDir = StoragePlusModProbe.resolveWorldDir();
        if (worldDir != null) {
            File d3 = new File(worldDir, "AEInfinityCell");
            if (d3.isDirectory()) return d3;
        }
        return dataDir != null ? new File(dataDir, "AEInfinityCell") : null;
    }

    /**
     * Scans a directory of {@code *.dat} InfinityCell files, updating existing mounted records with
     * exact byte sizes and registering unmounted/orphan {@code .dat} files.
     */
    public void scanDatDirectory(File datDir, Map<String, Map<String, Object>> byUuid) {
        if (datDir == null || !datDir.isDirectory() || byUuid == null) {
            return;
        }
        File[] files = datDir.listFiles();
        if (files == null || files.length == 0) {
            return;
        }
        Arrays.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });

        int parsedOrphans = 0;
        for (int i = 0; i < files.length; i++) {
            File f = files[i];
            if (f == null || !f.isFile()) {
                continue;
            }
            String fname = f.getName();
            if (!fname.toLowerCase(Locale.ROOT).endsWith(".dat")) {
                continue;
            }
            String uuid = fname.substring(0, fname.length() - 4).trim();
            if (uuid.isEmpty()) {
                continue;
            }
            long fileBytes = Math.max(0L, f.length());
            Map<String, Object> existing = byUuid.get(uuid);
            if (existing != null) {
                existing.put("fileBytes", Long.valueOf(fileBytes));
                continue;
            }
            if (byUuid.size() >= MAX_CELLS) {
                break;
            }

            Map<String, Object> orphan = createEmptyCellRecord(uuid, fileBytes, false);
            if (parsedOrphans < MAX_ORPHAN_NBT_PARSES && fileBytes > 0L && fileBytes <= MAX_NBT_FILE_BYTES) {
                parsedOrphans++;
                populateCellFromDatNbt(f, orphan);
            }
            byUuid.put(uuid, orphan);
        }
    }

    private void populateCellFromDatNbt(File f, Map<String, Object> rec) {
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            NBTTagCompound root = CompressedStreamTools.readCompressed(fis);
            if (root == null) {
                return;
            }
            NBTTagCompound data = root.hasKey("data", 10) ? root.getCompoundTag("data") : root;
            long[] itemStats = readChannelFromNbt(data, "items", "itemList", "Items", "item");
            long[] fluidStats = readChannelFromNbt(data, "fluids", "fluidList", "Fluids", "fluid");
            long[] essentiaStats = readChannelFromNbt(data, "essentia", "essentiaList", "aspects", "Essentia");
            long[] euStats = readChannelFromNbt(data, "eu", "energy", "euList", "EU");

            rec.put("itemTypes", Long.valueOf(itemStats[0]));
            rec.put("itemUnits", Long.valueOf(itemStats[1]));
            rec.put("fluidTypes", Long.valueOf(fluidStats[0]));
            rec.put("fluidUnits", Long.valueOf(fluidStats[1]));
            rec.put("essentiaTypes", Long.valueOf(essentiaStats[0]));
            rec.put("essentiaUnits", Long.valueOf(essentiaStats[1]));
            rec.put("euTypes", Long.valueOf(euStats[0]));
            rec.put("euUnits", Long.valueOf(euStats[1]));
        } catch (Throwable ignored) {
            // Unreadable or non-gzip .dat file — keep fileBytes & mounted=false safely
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Throwable ignored) {}
            }
        }
    }

    private static long[] readChannelFromNbt(NBTTagCompound data, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            String k = keys[i];
            if (!data.hasKey(k)) {
                continue;
            }
            if (data.hasKey(k, 9)) { // NBTTagList
                NBTTagList list = data.getTagList(k, 10);
                int count = list.tagCount();
                long units = 0L;
                for (int j = 0; j < count; j++) {
                    NBTTagCompound entry = list.getCompoundTagAt(j);
                    long amt = readNbtAmount(entry);
                    units = safeAdd(units, amt);
                }
                return new long[] { count, units };
            }
            if (data.hasKey(k, 10)) { // NBTTagCompound map
                NBTTagCompound sub = data.getCompoundTag(k);
                Collection<?> subKeys = sub.func_150296_c();
                long types = subKeys != null ? subKeys.size() : 0L;
                long units = 0L;
                if (subKeys != null) {
                    for (Object sk : subKeys) {
                        String keyStr = String.valueOf(sk);
                        if (sub.hasKey(keyStr, 10)) {
                            units = safeAdd(units, readNbtAmount(sub.getCompoundTag(keyStr)));
                        } else {
                            units = safeAdd(units, Math.max(0L, sub.getLong(keyStr)));
                        }
                    }
                }
                return new long[] { types, units };
            }
            if (data.hasKey(k, 4) || data.hasKey(k, 3)) { // long/int scalar (e.g. stored EU)
                long val = Math.max(0L, data.getLong(k));
                return new long[] { val > 0L ? 1L : 0L, val };
            }
        }
        return new long[] { 0L, 0L };
    }

    private static long readNbtAmount(NBTTagCompound entry) {
        if (entry == null) return 0L;
        if (entry.hasKey("Cnt")) return Math.max(0L, entry.getLong("Cnt"));
        if (entry.hasKey("count")) return Math.max(0L, entry.getLong("count"));
        if (entry.hasKey("amount")) return Math.max(0L, entry.getLong("amount"));
        if (entry.hasKey("Amount")) return Math.max(0L, entry.getLong("Amount"));
        if (entry.hasKey("Count")) return Math.max(0L, entry.getLong("Count"));
        if (entry.hasKey("val")) return Math.max(0L, entry.getLong("val"));
        return 0L;
    }

    private static Map<String, Object> extractCellRecord(String uuid, Object cellObj, boolean mounted) {
        Map<String, Object> rec = createEmptyCellRecord(uuid, 0L, mounted);
        if (cellObj == null) {
            return rec;
        }
        if (cellObj instanceof NBTTagCompound) {
            NBTTagCompound tag = (NBTTagCompound) cellObj;
            long[] itemStats = readChannelFromNbt(tag, "items", "itemList", "Items", "item");
            long[] fluidStats = readChannelFromNbt(tag, "fluids", "fluidList", "Fluids", "fluid");
            long[] essentiaStats = readChannelFromNbt(tag, "essentia", "essentiaList", "aspects", "Essentia");
            long[] euStats = readChannelFromNbt(tag, "eu", "energy", "euList", "EU");
            rec.put("itemTypes", Long.valueOf(itemStats[0]));
            rec.put("itemUnits", Long.valueOf(itemStats[1]));
            rec.put("fluidTypes", Long.valueOf(fluidStats[0]));
            rec.put("fluidUnits", Long.valueOf(fluidStats[1]));
            rec.put("essentiaTypes", Long.valueOf(essentiaStats[0]));
            rec.put("essentiaUnits", Long.valueOf(essentiaStats[1]));
            rec.put("euTypes", Long.valueOf(euStats[0]));
            rec.put("euUnits", Long.valueOf(euStats[1]));
            return rec;
        }

        long[] items = readChannelFromObj(
            cellObj,
            new String[] { "getItemTypes", "getItemTypeCount", "getStoredItemTypes" },
            new String[] { "itemTypes" },
            new String[] { "getItemUnits", "getItemCount", "getStoredItemCount" },
            new String[] { "itemUnits", "itemCount" },
            new String[] { "getItems", "getItemList", "getItemMap", "getItemStorage" },
            new String[] { "items", "itemList", "itemMap", "itemStorage" });

        long[] fluids = readChannelFromObj(
            cellObj,
            new String[] { "getFluidTypes", "getFluidTypeCount", "getStoredFluidTypes" },
            new String[] { "fluidTypes" },
            new String[] { "getFluidUnits", "getFluidCount", "getStoredFluidCount" },
            new String[] { "fluidUnits", "fluidCount" },
            new String[] { "getFluids", "getFluidList", "getFluidMap", "getFluidStorage" },
            new String[] { "fluids", "fluidList", "fluidMap", "fluidStorage" });

        long[] essentia = readChannelFromObj(
            cellObj,
            new String[] { "getEssentiaTypes", "getAspectTypes", "getStoredEssentiaTypes" },
            new String[] { "essentiaTypes", "aspectTypes" },
            new String[] { "getEssentiaUnits", "getEssentiaCount", "getStoredEssentiaCount" },
            new String[] { "essentiaUnits", "essentiaCount" },
            new String[] { "getEssentia", "getEssentiaList", "getEssentiaMap", "getAspects" },
            new String[] { "essentia", "essentiaList", "essentiaMap", "aspects" });

        long[] eu = readChannelFromObj(
            cellObj,
            new String[] { "getEuTypes", "getEnergyTypes", "getStoredEuTypes" },
            new String[] { "euTypes", "energyTypes" },
            new String[] { "getEuUnits", "getStoredEu", "getEu", "getEnergy" },
            new String[] { "euUnits", "eu", "storedEu", "energy" },
            new String[] { "getEuList", "getEuMap", "getEnergyMap" },
            new String[] { "euList", "euMap", "energyMap" });

        rec.put("itemTypes", Long.valueOf(items[0]));
        rec.put("fluidTypes", Long.valueOf(fluids[0]));
        rec.put("essentiaTypes", Long.valueOf(essentia[0]));
        rec.put("euTypes", Long.valueOf(eu[0]));
        rec.put("itemUnits", Long.valueOf(items[1]));
        rec.put("fluidUnits", Long.valueOf(fluids[1]));
        rec.put("essentiaUnits", Long.valueOf(essentia[1]));
        rec.put("euUnits", Long.valueOf(eu[1]));
        String owner = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                cellObj,
                new String[] { "getOwnerName", "getOwner", "getPlayerName" },
                new String[] { "ownerName", "owner", "playerName" }),
            "");
        rec.put("owner", owner);
        return rec;
    }

    private static long[] readChannelFromObj(Object target, String[] typeMethods, String[] typeFields,
        String[] unitMethods, String[] unitFields, String[] collMethods, String[] collFields) {
        Object tObj = StoragePlusModProbe.readProp(target, typeMethods, typeFields);
        Object uObj = StoragePlusModProbe.readProp(target, unitMethods, unitFields);
        long types = tObj != null ? Math.max(0L, StoragePlusModProbe.asLong(tObj, 0L)) : -1L;
        long units = uObj != null ? Math.max(0L, StoragePlusModProbe.asLong(uObj, 0L)) : -1L;

        if (types >= 0L && units >= 0L) {
            return new long[] { types, units };
        }

        Object coll = StoragePlusModProbe.readProp(target, collMethods, collFields);
        if (coll instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) coll;
            if (types < 0L) types = m.size();
            if (units < 0L) {
                long sum = 0L;
                int guard = 0;
                for (Object val : m.values()) {
                    if (guard++ >= 50000) break;
                    sum = safeAdd(sum, extractStackUnits(val));
                }
                units = sum;
            }
        } else if (coll instanceof Iterable) {
            long cnt = 0L;
            long sum = 0L;
            for (Object item : (Iterable<?>) coll) {
                if (cnt >= 50000L) break;
                cnt++;
                sum = safeAdd(sum, extractStackUnits(item));
            }
            if (types < 0L) types = cnt;
            if (units < 0L) units = sum;
        } else if (coll instanceof Number) {
            long v = Math.max(0L, StoragePlusModProbe.asLong(coll, 0L));
            if (types < 0L) types = v > 0L ? 1L : 0L;
            if (units < 0L) units = v;
        }

        if (types < 0L) types = (units > 0L) ? 1L : 0L;
        if (units < 0L) units = 0L;
        return new long[] { types, units };
    }

    private static long extractStackUnits(Object obj) {
        if (obj == null) return 0L;
        if (obj instanceof Number) {
            return Math.max(0L, StoragePlusModProbe.asLong(obj, 0L));
        }
        Object sz = StoragePlusModProbe.readProp(
            obj,
            new String[] { "getStackSize", "getAmount", "getCount", "longValue" },
            new String[] { "stackSize", "amount", "count" });
        return Math.max(0L, StoragePlusModProbe.asLong(sz, 0L));
    }

    private static Map<String, Object> createEmptyCellRecord(String uuid, long fileBytes, boolean mounted) {
        Map<String, Object> rec = new LinkedHashMap<String, Object>();
        rec.put("uuid", uuid);
        rec.put("itemTypes", Long.valueOf(0L));
        rec.put("fluidTypes", Long.valueOf(0L));
        rec.put("essentiaTypes", Long.valueOf(0L));
        rec.put("euTypes", Long.valueOf(0L));
        rec.put("itemUnits", Long.valueOf(0L));
        rec.put("fluidUnits", Long.valueOf(0L));
        rec.put("essentiaUnits", Long.valueOf(0L));
        rec.put("euUnits", Long.valueOf(0L));
        rec.put("fileBytes", Long.valueOf(Math.max(0L, fileBytes)));
        rec.put("mounted", Boolean.valueOf(mounted));
        rec.put("owner", "");
        return rec;
    }

    // ---- AE2thing StorageManager ----

    private int readAe2ThingStorageManager(List<Map<String, Object>> outDisks) {
        Object manager = resolveAe2ThingStorageManager();
        if (manager == null) {
            return 0;
        }
        try {
            Object disksObj = StoragePlusModProbe.readProp(
                manager,
                new String[] { "getDisks", "getAllDisks" },
                new String[] { "disks", "diskMap", "storageDisks" });
            Object gridsObj = StoragePlusModProbe.readProp(
                manager,
                new String[] { "getGrids", "getAllGrids" },
                new String[] { "grids", "gridMap" });

            Map<String, Integer> linkedGridsByDisk = new HashMap<String, Integer>();
            int totalGrids = 0;
            if (gridsObj instanceof Map) {
                Map<?, ?> gm = (Map<?, ?>) gridsObj;
                totalGrids = gm.size();
                for (Map.Entry<?, ?> e : gm.entrySet()) {
                    if (e.getKey() == null) continue;
                    String k = String.valueOf(e.getKey());
                    int cnt = Math.max(1, StoragePlusModProbe.sizeOf(e.getValue()));
                    linkedGridsByDisk.put(k, Integer.valueOf(cnt));
                }
            } else if (gridsObj != null) {
                totalGrids = StoragePlusModProbe.sizeOf(gridsObj);
            }

            if (disksObj instanceof Map) {
                Map<?, ?> dm = (Map<?, ?>) disksObj;
                for (Map.Entry<?, ?> entry : dm.entrySet()) {
                    if (outDisks.size() >= MAX_AE2THING_DISKS) {
                        break;
                    }
                    if (entry.getKey() == null) continue;
                    String uuid = String.valueOf(entry.getKey());
                    Object disk = entry.getValue();
                    outDisks.add(extractAe2ThingDisk(uuid, disk, linkedGridsByDisk));
                }
            }
            return totalGrids;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] AE2Thing StorageManager read failed: {}", t.getMessage());
            }
            return 0;
        }
    }

    private Object resolveAe2ThingStorageManager() {
        if (clsAe2ThingApi != null) {
            Object api = StoragePlusModProbe.resolveSingleton(clsAe2ThingApi);
            if (api != null) {
                Object mgr = StoragePlusModProbe.invokeNoArg(api, "getStorageManager", "storageManager");
                if (mgr != null) {
                    return mgr;
                }
            }
        }
        if (clsStorageManager != null) {
            return StoragePlusModProbe.resolveSingleton(clsStorageManager);
        }
        return null;
    }

    private static Map<String, Object> extractAe2ThingDisk(String uuid, Object disk, Map<String, Integer> linkedByUuid) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("uuid", uuid);

        String channel = "item";
        long itemCount = 0L;
        long fluidCount = 0L;
        int linkedGrids = linkedByUuid.containsKey(uuid) ? linkedByUuid.get(uuid).intValue() : 0;

        if (disk != null) {
            Object chObj = StoragePlusModProbe.readProp(
                disk,
                new String[] { "getChannel", "getType", "getStorageChannel" },
                new String[] { "channel", "type", "storageChannel" });
            if (chObj != null) {
                channel = StoragePlusModProbe.asString(chObj, "item");
            } else {
                String clsLower = disk.getClass().getSimpleName().toLowerCase(Locale.ROOT);
                if (clsLower.contains("fluid")) channel = "fluid";
                else if (clsLower.contains("dual") || clsLower.contains("backpack")) channel = "dual";
            }

            Object itemCntObj = StoragePlusModProbe.readProp(
                disk,
                new String[] { "getItemCount", "getStoredItemCount", "getStoredItemTypes", "getItemTypes" },
                new String[] { "itemCount", "storedItems" });
            if (itemCntObj != null) {
                itemCount = Math.max(0L, StoragePlusModProbe.asLong(itemCntObj, 0L));
            } else {
                Object itemColl = StoragePlusModProbe.readProp(
                    disk,
                    new String[] { "getItems", "getItemList", "getItemStorage" },
                    new String[] { "items", "itemList", "itemMap" });
                itemCount = StoragePlusModProbe.sizeOf(itemColl);
            }

            Object fluidCntObj = StoragePlusModProbe.readProp(
                disk,
                new String[] { "getFluidCount", "getStoredFluidCount", "getStoredFluidTypes", "getFluidTypes" },
                new String[] { "fluidCount", "storedFluids" });
            if (fluidCntObj != null) {
                fluidCount = Math.max(0L, StoragePlusModProbe.asLong(fluidCntObj, 0L));
            } else {
                Object fluidColl = StoragePlusModProbe.readProp(
                    disk,
                    new String[] { "getFluids", "getFluidList", "getFluidStorage" },
                    new String[] { "fluids", "fluidList", "fluidMap" });
                fluidCount = StoragePlusModProbe.sizeOf(fluidColl);
            }

            if (linkedGrids <= 0) {
                Object lgObj = StoragePlusModProbe.readProp(
                    disk,
                    new String[] { "getLinkedGrids", "getGrids", "getGridCount" },
                    new String[] { "linkedGrids", "grids" });
                linkedGrids = StoragePlusModProbe.sizeOf(lgObj);
            }
        }

        String owner = disk != null
            ? StoragePlusModProbe.asString(
                StoragePlusModProbe.readProp(
                    disk,
                    new String[] { "getOwnerName", "getOwner", "getPlayerName" },
                    new String[] { "ownerName", "owner", "playerName" }),
                "")
            : "";

        m.put("channel", channel);
        m.put("owner", owner);
        m.put("itemCount", Long.valueOf(itemCount));
        m.put("fluidCount", Long.valueOf(fluidCount));
        m.put("linkedGrids", Integer.valueOf(Math.max(0, linkedGrids)));
        return m;
    }

    private static long safeAdd(long a, long b) {
        if (b <= 0L) return a;
        if (Long.MAX_VALUE - a < b) return Long.MAX_VALUE;
        return a + b;
    }
}
