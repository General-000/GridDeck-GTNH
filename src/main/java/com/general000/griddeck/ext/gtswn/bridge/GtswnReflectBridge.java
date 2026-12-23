package com.general000.griddeck.ext.gtswn.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldSavedData;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fluids.FluidStack;

import org.apache.logging.log4j.Logger;

import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure-reflection bridge for GTSWN ({@code gtswn-v2.1.45.jar}, Forge modid {@code "gtswn"}).
 * <p>
 * Invariants:
 * <ul>
 *   <li>Zero compile-time {@code com.miaokatze.*}, {@code gregtech.*}, or {@code appeng.*} imports.</li>
 *   <li>All Minecraft/Forge references are strictly confined to {@code ext/gtswn/bridge/}.</li>
 *   <li>Gracefully falls back to empty maps/lists when any class, field, method, or world is absent.</li>
 *   <li>All read operations are strictly bounded and avoid implicit chunk loading.</li>
 * </ul>
 */
public final class GtswnReflectBridge implements GtswnBridge {

    public static final String MOD_ID = "gtswn";

    private static final String KEY_MONITOR_PROFILES = "gtswn_monitor_profiles";
    private static final String KEY_DEVICE_TERMINAL_DATA = "gtswn_device_terminal_data";
    private static final String KEY_DEVICE_REGISTRY = "gtswn_device_registry";
    private static final String KEY_QUANTUM_CONTROLLERS = "gtswn_quantum_controllers";
    private static final String KEY_QUANTUM_INCORPORATION = "gtswn_quantum_incorporation";
    private static final String KEY_QUANTUM_SECURITY = "gtswn_quantum_security";
    private static final String KEY_WIRELESS_NODES = "gtswn_wireless_nodes";

    private static final int MAX_HISTORY_POINTS = 120;
    private static final int MAX_PROFILES = 64;
    private static final int MAX_QUANTUM_ASSEMBLE = 64;
    private static final int MAX_QUANTUM_ENTRIES = 200;
    private static final int MAX_NODE_SCAN = 10000;
    private static final int MAX_RECIPE_STACKS = 6;
    private static final int DEFAULT_AVG_WINDOW = 60;

    private static final Pattern COORD_FOUR_PATTERN = Pattern.compile(
        "(-?\\d+)\\s*[:,;/|\\s]\\s*(-?\\d+)\\s*[:,;/|\\s]\\s*(-?\\d+)\\s*[:,;/|\\s]\\s*(-?\\d+)");
    private static final Pattern COORD_THREE_PATTERN = Pattern.compile(
        "(-?\\d+)\\s*[:,;/|\\s]\\s*(-?\\d+)\\s*[:,;/|\\s]\\s*(-?\\d+)");

    private static final Object MISSING_MEMBER = new Object();

    private final Logger log;
    private final String detectedVersion;
    private final boolean modLoaded;

    // Probed GTSWN classes
    private final Class<?> clsGtswnApi;
    private final Method mGetMonitorApi;
    private final Class<?> clsMonitoringProfiles;
    private final Class<?> clsDeviceTerminalDataStore;
    private final Class<?> clsDeviceRegistryData;
    private final Class<?> clsQuantumControllerRegistry;
    private final Class<?> clsQuantumIncorporationRegistry;
    private final Class<?> clsQuantumSecurityRegistry;
    private final Class<?> clsQuantumNetworkData;
    private final Method mQuantumAssembleInt4;
    private final Method mQuantumAssembleWorldInt3;
    private final Class<?> clsWirelessNodeRegistry;
    private final Class<?> clsGtswnConfig;

    private final boolean monitorApiAvailable;
    private final boolean deviceStoreAvailable;
    private final boolean quantumCtrlAvailable;
    private final boolean quantumIncorpAvailable;
    private final boolean wirelessNodeAvailable;
    private final String healthStatus;
    private final String healthDetail;

    private final ConcurrentHashMap<String, Object> memberCache = new ConcurrentHashMap<String, Object>();
    private volatile boolean fallbackSafetyEnabled = true;

    private GtswnReflectBridge(Logger log) {
        this.log = log;
        this.detectedVersion = detectGtswnModVersion();
        this.modLoaded = isGtswnModLoaded();

        this.clsGtswnApi = loadClass("com.miaokatze.gtswn.api.monitor.GtswnApi");
        this.mGetMonitorApi = findMethod(this.clsGtswnApi, "getMonitorApi");
        this.clsMonitoringProfiles = firstLoadedClass(
            "com.miaokatze.gtswn.common.monitor.MonitoringProfiles",
            "com.miaokatze.gtswn.api.monitor.MonitoringProfiles",
            "com.miaokatze.gtswn.common.MonitoringProfiles");
        this.clsDeviceTerminalDataStore = loadClass("com.miaokatze.gtswn.common.device.DeviceTerminalDataStore");
        this.clsDeviceRegistryData = loadClass("com.miaokatze.gtswn.common.device.DeviceRegistryData");
        this.clsQuantumControllerRegistry = loadClass("com.miaokatze.gtswn.common.quantum.QuantumControllerRegistry");
        this.clsQuantumIncorporationRegistry = loadClass(
            "com.miaokatze.gtswn.common.quantum.QuantumIncorporationRegistry");
        this.clsQuantumSecurityRegistry = loadClass(
            "com.miaokatze.gtswn.common.quantum.QuantumNetworkSecurityRegistry");
        this.clsQuantumNetworkData = loadClass("com.miaokatze.gtswn.common.quantum.QuantumNetworkData");
        this.mQuantumAssembleInt4 = findMethod(
            this.clsQuantumNetworkData, "assemble", int.class, int.class, int.class, int.class);
        this.mQuantumAssembleWorldInt3 = findMethod(
            this.clsQuantumNetworkData, "assemble", World.class, int.class, int.class, int.class);
        this.clsWirelessNodeRegistry = loadClass("com.miaokatze.gtswn.common.covers.WirelessNodeRegistry");
        this.clsGtswnConfig = firstLoadedClass(
            "com.miaokatze.gtswn.common.config.GtswnConfig",
            "com.miaokatze.gtswn.config.GtswnConfig",
            "com.miaokatze.gtswn.GtswnConfig",
            "com.miaokatze.gtswn.Config");

        this.monitorApiAvailable = (this.clsGtswnApi != null && this.mGetMonitorApi != null);
        this.deviceStoreAvailable = (this.clsDeviceTerminalDataStore != null || this.clsDeviceRegistryData != null);
        this.quantumCtrlAvailable = (this.clsQuantumControllerRegistry != null);
        this.quantumIncorpAvailable = (this.clsQuantumIncorporationRegistry != null);
        this.wirelessNodeAvailable = (this.clsWirelessNodeRegistry != null);

        int resolved = 0;
        if (this.monitorApiAvailable) resolved++;
        if (this.deviceStoreAvailable) resolved++;
        if (this.quantumCtrlAvailable) resolved++;
        if (this.quantumIncorpAvailable) resolved++;
        if (this.wirelessNodeAvailable) resolved++;

        if (resolved == 5) {
            this.healthStatus = "ACTIVE";
            this.healthDetail = "GTSWN reflection active (monitorApi=true, dit=true, quantum=true, nodes=true)";
        } else if (resolved > 0) {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "Partial GTSWN reflection (" + resolved + "/5 targets: monitorApi="
                + this.monitorApiAvailable + ", dit=" + this.deviceStoreAvailable
                + ", quantumCtrl=" + this.quantumCtrlAvailable + ", quantumIncorp=" + this.quantumIncorpAvailable
                + ", nodes=" + this.wirelessNodeAvailable + ")";
        } else if (this.modLoaded) {
            this.healthStatus = "FAILED";
            this.healthDetail = "Forge mod 'gtswn' loaded (" + this.detectedVersion
                + ") but expected reflection targets were not found";
        } else {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "GTSWN classes not on classpath; running safe fallback mode";
        }

        if (this.log != null) {
            this.log.info("[ext.gtswn] GTSWN reflection probe: status={}, version={}, detail={}",
                this.healthStatus, this.detectedVersion, this.healthDetail);
        }
    }

    public static GtswnBridge create(Logger log) {
        return new GtswnReflectBridge(log);
    }

    public static String detectGtswnModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get(MOD_ID);
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            return Loader.isModLoaded(MOD_ID) ? "unknown" : "not_loaded";
        } catch (Throwable ignored) {
            return "not_loaded";
        }
    }

    private static boolean isGtswnModLoaded() {
        try {
            return Loader.isModLoaded(MOD_ID);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public boolean isAvailable() {
        return monitorApiAvailable || deviceStoreAvailable || quantumCtrlAvailable
            || quantumIncorpAvailable || wirelessNodeAvailable;
    }

    @Override
    public String getHealthStatus() {
        return healthStatus;
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        return healthDetail;
    }

    // =========================================================================
    // 1. Wireless EU & AE Monitor (GtswnApi.getMonitorApi + MonitoringProfiles)
    // =========================================================================

    @Override
    public Map<String, Object> readMonitorSnapshot(
        String requestedOwner,
        String requestedUuid,
        String callerUser,
        int historyLimit) {

        int clampedLimit = Math.max(1, Math.min(MAX_HISTORY_POINTS, historyLimit > 0 ? historyLimit : 60));
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        result.put("available", Boolean.valueOf(monitorApiAvailable));
        result.put("online", Boolean.FALSE);
        result.put("networkUuid", "");
        result.put("owner", "");
        result.put("euStored", "0");
        result.put("eut", Double.valueOf(0.0D));
        result.put("eutStr", "0");
        result.put("avgEut", Double.valueOf(0.0D));
        result.put("avgEutStr", "0");
        result.put("history", new ArrayList<Map<String, Object>>());
        result.put("profiles", new ArrayList<Map<String, Object>>());

        MinecraftServer server = getServerSafe();
        WorldServer overworld = getOverworldSafe(server);

        // Read optional MonitoringProfiles (gtswn_monitor_profiles)
        List<Map<String, Object>> profiles = readMonitoringProfiles(overworld);
        result.put("profiles", profiles);

        if (!monitorApiAvailable) {
            return result;
        }

        Object monitorApi = invokeStatic(mGetMonitorApi);
        if (monitorApi == null) {
            return result;
        }

        // Resolve target UUID (explicit -> requestedOwner -> callerUser -> profiles -> API discovery -> online player)
        OwnerResolution target = resolvePrimaryNetworkOwner(
            server, monitorApi, profiles, requestedOwner, requestedUuid, callerUser);
        if (target == null || target.uuid == null) {
            return result;
        }

        result.put("networkUuid", target.uuid.toString());
        result.put("owner", target.ownerName != null ? target.ownerName : "");

        // 1a. getNetworkSnapshot(UUID)
        Object snapshotObj = invokeOneArg(monitorApi, "getNetworkSnapshot", UUID.class, target.uuid);
        snapshotObj = unwrapOptional(snapshotObj);
        if (snapshotObj != null) {
            Object euVal = readMember(snapshotObj,
                "euStored", "storedEu", "storedEU", "eu", "totalEu", "energy", "wirelessEu");
            Object eutVal = readMember(snapshotObj,
                "eut", "euPerTick", "netEut", "deltaEut", "rate", "currentEut", "powerRate");
            Object onlineVal = readMember(snapshotObj,
                "online", "isOnline", "active", "connected", "available");

            String euStr = extractBigIntString(euVal);
            double eutNum = extractDouble(eutVal, 0.0D);
            String eutStr = extractSignedNumberString(eutVal, eutNum);
            boolean online = extractBoolean(onlineVal, !("0".equals(euStr)) || eutNum != 0.0D);

            result.put("euStored", euStr);
            result.put("eut", Double.valueOf(eutNum));
            result.put("eutStr", eutStr);
            result.put("online", Boolean.valueOf(online));
        }

        // 1b. getNetworkAverageEut(UUID, int)
        Object avgObj = invokeTwoArgs(
            monitorApi, "getNetworkAverageEut", UUID.class, int.class, target.uuid, Integer.valueOf(DEFAULT_AVG_WINDOW));
        avgObj = unwrapOptional(avgObj);
        if (avgObj != null) {
            double avgEut = extractDouble(avgObj, 0.0D);
            result.put("avgEut", Double.valueOf(avgEut));
            result.put("avgEutStr", extractSignedNumberString(avgObj, avgEut));
        } else {
            result.put("avgEut", result.get("eut"));
            result.put("avgEutStr", result.get("eutStr"));
        }

        // 1c. getNetworkHistory(UUID, int) -> sparkline samples
        Object historyObj = invokeTwoArgs(
            monitorApi, "getNetworkHistory", UUID.class, int.class, target.uuid, Integer.valueOf(clampedLimit));
        historyObj = unwrapOptional(historyObj);
        List<Map<String, Object>> historyPoints = parseHistorySamples(historyObj, clampedLimit);
        result.put("history", historyPoints);

        return result;
    }

    private List<Map<String, Object>> readMonitoringProfiles(WorldServer overworld) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (overworld == null && clsMonitoringProfiles == null) {
            return out;
        }
        Object store = loadSavedData(overworld, clsMonitoringProfiles, KEY_MONITOR_PROFILES);
        if (store == null) {
            return out;
        }
        List<KeyedEntry> rawEntries = extractEntries(store, MAX_PROFILES);
        for (int i = 0; i < rawEntries.size() && out.size() < MAX_PROFILES; i++) {
            KeyedEntry ke = rawEntries.get(i);
            Object obj = ke.value;
            if (obj == null) continue;
            Map<String, Object> prof = new LinkedHashMap<String, Object>();
            String id = firstNonEmpty(
                extractString(readMember(obj, "id", "profileId", "uuid", "networkId", "ownerUuid", "owner")),
                ke.key != null ? String.valueOf(ke.key) : ("profile-" + i));
            String name = firstNonEmpty(
                extractString(readMember(obj, "name", "displayName", "label", "profileName", "ownerName")),
                id);
            String uuidStr = extractUuidString(
                readMember(obj, "uuid", "networkUuid", "ownerUuid", "playerUuid", "id"),
                ke.key);
            boolean enabled = extractBoolean(readMember(obj, "enabled", "active", "online"), true);
            double avgEut = extractDouble(readMember(obj, "avgEut", "eut", "rate"), 0.0D);
            String euStored = extractBigIntString(readMember(obj, "euStored", "storedEu", "eu"));

            prof.put("id", id);
            prof.put("name", name);
            prof.put("uuid", uuidStr);
            prof.put("enabled", Boolean.valueOf(enabled));
            prof.put("euStored", euStored);
            prof.put("avgEut", Double.valueOf(avgEut));
            out.add(prof);
        }
        return out;
    }

    private List<Map<String, Object>> parseHistorySamples(Object historyObj, int limit) {
        List<Map<String, Object>> points = new ArrayList<Map<String, Object>>();
        if (historyObj == null) {
            return points;
        }
        List<Object> items = toObjectList(historyObj, limit * 2);
        int start = Math.max(0, items.size() - limit);
        long baseNow = System.currentTimeMillis();
        int total = items.size() - start;
        for (int i = start; i < items.size(); i++) {
            Object item = items.get(i);
            if (item == null) continue;
            Map<String, Object> pt = new LinkedHashMap<String, Object>();
            if (item instanceof Number || item instanceof BigInteger || item instanceof BigDecimal) {
                double val = extractDouble(item, 0.0D);
                long synthTs = baseNow - (long) (total - 1 - (i - start)) * 1000L;
                pt.put("ts", Long.valueOf(synthTs));
                pt.put("eut", Double.valueOf(val));
                pt.put("euStored", "0");
                pt.put("inEut", Double.valueOf(val > 0.0D ? val : 0.0D));
                pt.put("outEut", Double.valueOf(val < 0.0D ? -val : 0.0D));
            } else {
                long ts = extractLong(readMember(item, "timestamp", "ts", "time", "timeMs", "tick", "worldTick"), 0L);
                if (ts <= 0L) {
                    ts = baseNow - (long) (total - 1 - (i - start)) * 1000L;
                }
                double eut = extractDouble(
                    readMember(item, "eut", "deltaEut", "netEut", "euPerTick", "rate", "value"), 0.0D);
                double inEut = extractDouble(readMember(item, "inEut", "inputEut", "in", "income"), 0.0D);
                double outEut = extractDouble(readMember(item, "outEut", "outputEut", "out", "drain"), 0.0D);
                if (eut == 0.0D && (inEut != 0.0D || outEut != 0.0D)) {
                    eut = inEut - outEut;
                }
                String euStored = extractBigIntString(readMember(item, "euStored", "storedEu", "eu", "totalEu"));
                pt.put("ts", Long.valueOf(ts));
                pt.put("eut", Double.valueOf(eut));
                pt.put("euStored", euStored);
                pt.put("inEut", Double.valueOf(inEut));
                pt.put("outEut", Double.valueOf(outEut));
            }
            points.add(pt);
        }
        return points;
    }

    // =========================================================================
    // 2. Factory Device Ledger (DIT: DeviceTerminalDataStore / DeviceRegistryData)
    // =========================================================================

    @Override
    public List<Map<String, Object>> readDeviceLedger(int maxScan) {
        int scanCap = Math.max(1, Math.min(5000, maxScan > 0 ? maxScan : 2000));
        MinecraftServer server = getServerSafe();
        WorldServer overworld = getOverworldSafe(server);
        if (overworld == null && !deviceStoreAvailable) {
            return new ArrayList<Map<String, Object>>();
        }

        Map<String, Map<String, Object>> merged = new LinkedHashMap<String, Map<String, Object>>();

        Object terminalStore = loadSavedData(overworld, clsDeviceTerminalDataStore, KEY_DEVICE_TERMINAL_DATA);
        collectDevicesFromStore(terminalStore, scanCap, merged);

        Object registryStore = loadSavedData(overworld, clsDeviceRegistryData, KEY_DEVICE_REGISTRY);
        collectDevicesFromStore(registryStore, scanCap, merged);

        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>(merged.values());
        Collections.sort(list, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                double scoreA = Math.abs(asDouble(a.get("inAvg"))) + Math.abs(asDouble(a.get("outAvg")));
                double scoreB = Math.abs(asDouble(b.get("inAvg"))) + Math.abs(asDouble(b.get("outAvg")));
                int cmp = Double.compare(scoreB, scoreA);
                if (cmp != 0) return cmp;
                double instA = Math.abs(asDouble(a.get("instIn"))) + Math.abs(asDouble(a.get("instOut")));
                double instB = Math.abs(asDouble(b.get("instIn"))) + Math.abs(asDouble(b.get("instOut")));
                cmp = Double.compare(instB, instA);
                if (cmp != 0) return cmp;
                boolean favA = Boolean.TRUE.equals(a.get("favorite"));
                boolean favB = Boolean.TRUE.equals(b.get("favorite"));
                if (favA != favB) return favA ? -1 : 1;
                String nameA = String.valueOf(a.get("name"));
                String nameB = String.valueOf(b.get("name"));
                return nameA.compareToIgnoreCase(nameB);
            }
        });
        return list;
    }

    private void collectDevicesFromStore(Object store, int scanCap, Map<String, Map<String, Object>> out) {
        if (store == null || out.size() >= scanCap) {
            return;
        }
        List<KeyedEntry> entries = extractEntries(store, scanCap);
        for (int i = 0; i < entries.size() && out.size() < scanCap; i++) {
            KeyedEntry ke = entries.get(i);
            Object entry = ke.value;
            if (entry == null || isPrimitiveLike(entry)) continue;

            // Some stores nest a per-owner or per-dimension map inside the top-level map
            if (entry instanceof Map || entry instanceof Collection) {
                List<KeyedEntry> nested = extractEntries(entry, scanCap - out.size());
                for (int j = 0; j < nested.size() && out.size() < scanCap; j++) {
                    KeyedEntry sub = nested.get(j);
                    if (sub.value != null && !isPrimitiveLike(sub.value)) {
                        mergeDeviceEntry(sub.value, sub.key, out);
                    }
                }
                continue;
            }
            mergeDeviceEntry(entry, ke.key, out);
        }
    }

    private void mergeDeviceEntry(Object obj, Object mapKey, Map<String, Map<String, Object>> out) {
        Coords c = extractCoords(obj, mapKey);
        String name = firstNonEmpty(
            extractString(readMember(obj,
                "name", "displayName", "customName", "machineName", "localName", "label", "title")),
            "");
        int metaTileId = extractInt(
            readMember(obj, "metaTileId", "mteId", "metaId", "machineId", "tileId", "metaTileID"), 0);

        // Skip entries that look neither like a coordinate record nor a machine record
        if (!c.found && name.isEmpty() && metaTileId == 0) {
            return;
        }
        if (name.isEmpty()) {
            name = metaTileId > 0 ? ("MTE #" + metaTileId) : ("Device @" + c.x + "," + c.y + "," + c.z);
        }

        String state = normalizeDeviceState(obj);
        double instIn = extractDouble(
            readMember(obj, "instIn", "instantIn", "inInst", "currentIn", "inputInstant", "instInput"), 0.0D);
        double instOut = extractDouble(
            readMember(obj, "instOut", "instantOut", "outInst", "currentOut", "outputInstant", "instOutput"), 0.0D);
        double inAvg = extractDouble(
            readMember(obj, "inAvg", "avgIn", "inputAvg", "averageIn", "avgInput", "meanIn"), 0.0D);
        double outAvg = extractDouble(
            readMember(obj, "outAvg", "avgOut", "outputAvg", "averageOut", "avgOutput", "meanOut"), 0.0D);
        String recipeIn = extractRecipeSummary(
            readMember(obj, "recipeIn", "recipeInputs", "inputSummary", "inputs", "inItems"));
        String recipeOut = extractRecipeSummary(
            readMember(obj, "recipeOut", "recipeOutputs", "outputSummary", "outputs", "outItems"));
        List<String> tags = extractTags(readMember(obj, "tags", "tagList", "labels", "categories", "group"));
        boolean favorite = extractBoolean(readMember(obj, "favorite", "isFavorite", "starred", "pinned"), false);
        String linkNodeType = normalizeNodeType(extractString(
            readMember(obj, "linkNodeType", "nodeType", "coverType", "wirelessType", "linkType", "mode")));

        String dedupKey = c.found
            ? (c.dim + ":" + c.x + ":" + c.y + ":" + c.z)
            : (name + ":" + metaTileId);

        Map<String, Object> existing = out.get(dedupKey);
        if (existing != null) {
            // Merge non-default fields from secondary store
            if (asDouble(existing.get("inAvg")) == 0.0D && inAvg != 0.0D) existing.put("inAvg", Double.valueOf(inAvg));
            if (asDouble(existing.get("outAvg")) == 0.0D && outAvg != 0.0D) existing.put("outAvg", Double.valueOf(outAvg));
            if (asDouble(existing.get("instIn")) == 0.0D && instIn != 0.0D) existing.put("instIn", Double.valueOf(instIn));
            if (asDouble(existing.get("instOut")) == 0.0D && instOut != 0.0D) existing.put("instOut", Double.valueOf(instOut));
            if (isEmptyStr(existing.get("recipeIn")) && !recipeIn.isEmpty()) existing.put("recipeIn", recipeIn);
            if (isEmptyStr(existing.get("recipeOut")) && !recipeOut.isEmpty()) existing.put("recipeOut", recipeOut);
            if (isEmptyStr(existing.get("linkNodeType")) && !linkNodeType.isEmpty()) {
                existing.put("linkNodeType", linkNodeType);
            }
            if (favorite) existing.put("favorite", Boolean.TRUE);
            if (!tags.isEmpty()) {
                @SuppressWarnings("unchecked")
                List<String> prevTags = (List<String>) existing.get("tags");
                Set<String> mergedTags = new LinkedHashSet<String>(prevTags);
                mergedTags.addAll(tags);
                existing.put("tags", new ArrayList<String>(mergedTags));
            }
            return;
        }

        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("name", name);
        row.put("metaTileId", Integer.valueOf(metaTileId));
        row.put("dim", Integer.valueOf(c.dim));
        row.put("x", Integer.valueOf(c.x));
        row.put("y", Integer.valueOf(c.y));
        row.put("z", Integer.valueOf(c.z));
        row.put("state", state);
        row.put("instIn", Double.valueOf(instIn));
        row.put("instOut", Double.valueOf(instOut));
        row.put("inAvg", Double.valueOf(inAvg));
        row.put("outAvg", Double.valueOf(outAvg));
        row.put("recipeIn", recipeIn);
        row.put("recipeOut", recipeOut);
        row.put("tags", tags);
        row.put("favorite", Boolean.valueOf(favorite));
        row.put("linkNodeType", linkNodeType);
        out.put(dedupKey, row);
    }

    // =========================================================================
    // 3. ME Network Quantumization (Quantum*Registry + QuantumNetworkData)
    // =========================================================================

    @Override
    public Map<String, Object> readQuantumState() {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> controllers = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> incorporations = new ArrayList<Map<String, Object>>();
        int securityCount = 0;

        MinecraftServer server = getServerSafe();
        WorldServer overworld = getOverworldSafe(server);

        // 3a. QuantumControllerRegistry (gtswn_quantum_controllers)
        Object ctrlStore = loadSavedData(overworld, clsQuantumControllerRegistry, KEY_QUANTUM_CONTROLLERS);
        if (ctrlStore != null) {
            List<KeyedEntry> rawCtrls = extractEntries(ctrlStore, MAX_QUANTUM_ENTRIES);
            int assembledCount = 0;
            for (int i = 0; i < rawCtrls.size() && controllers.size() < MAX_QUANTUM_ENTRIES; i++) {
                KeyedEntry ke = rawCtrls.get(i);
                Object entry = ke.value;
                if (entry == null) continue;

                Coords c = extractCoords(entry, ke.key);
                if (!c.found && isPrimitiveLike(entry)) continue;

                Object assembled = null;
                if (c.found && assembledCount < MAX_QUANTUM_ASSEMBLE) {
                    assembled = invokeQuantumAssemble(server, c.dim, c.x, c.y, c.z);
                    if (assembled != null) {
                        assembledCount++;
                    }
                }

                Map<String, Object> ctrl = new LinkedHashMap<String, Object>();
                String id = firstNonEmpty(
                    extractString(readMember(assembled, "id", "networkId", "controllerId")),
                    extractString(readMember(entry, "id", "networkId", "controllerId")),
                    c.found ? (c.dim + ":" + c.x + ":" + c.y + ":" + c.z) : ("qctrl-" + i));
                String name = firstNonEmpty(
                    extractString(readMember(assembled, "name", "displayName", "label", "networkName")),
                    extractString(readMember(entry, "name", "displayName", "label", "networkName")),
                    "Quantum Controller");
                String owner = firstNonEmpty(
                    extractString(readMember(assembled, "ownerName", "owner", "playerName")),
                    extractString(readMember(entry, "ownerName", "owner", "playerName")),
                    "");
                boolean online = extractBoolean(
                    readMember(assembled, "online", "isOnline", "active", "powered", "valid"),
                    extractBoolean(readMember(entry, "online", "isOnline", "active", "powered", "enabled"), true));
                int channelsUsed = extractInt(
                    readMember(assembled, "channelsUsed", "usedChannels", "channels", "activeChannels"),
                    extractInt(readMember(entry, "channelsUsed", "usedChannels", "channels"), 0));
                int channelsMax = extractInt(
                    readMember(assembled, "channelsMax", "maxChannels", "channelCapacity"),
                    extractInt(readMember(entry, "channelsMax", "maxChannels", "channelCapacity"), 0));
                int nodeCount = extractInt(
                    readMember(assembled, "nodeCount", "nodes", "memberCount", "incorporatedCount", "deviceCount"),
                    extractInt(readMember(entry, "nodeCount", "nodes", "memberCount"), 0));
                double powerUsage = extractDouble(
                    readMember(assembled, "powerUsage", "aeUsage", "avgPowerUsage", "energyUsage", "eut"),
                    extractDouble(readMember(entry, "powerUsage", "aeUsage", "energyUsage"), 0.0D));
                String securityMode = firstNonEmpty(
                    extractString(readMember(assembled, "securityMode", "security", "accessMode")),
                    extractString(readMember(entry, "securityMode", "security", "accessMode")),
                    "DEFAULT");
                String status = firstNonEmpty(
                    extractString(readMember(assembled, "status", "state")),
                    extractString(readMember(entry, "status", "state")),
                    online ? "ONLINE" : "OFFLINE");

                ctrl.put("id", id);
                ctrl.put("name", name);
                ctrl.put("dim", Integer.valueOf(c.dim));
                ctrl.put("x", Integer.valueOf(c.x));
                ctrl.put("y", Integer.valueOf(c.y));
                ctrl.put("z", Integer.valueOf(c.z));
                ctrl.put("owner", owner);
                ctrl.put("online", Boolean.valueOf(online));
                ctrl.put("status", status.toUpperCase(Locale.ROOT));
                ctrl.put("channelsUsed", Integer.valueOf(channelsUsed));
                ctrl.put("channelsMax", Integer.valueOf(channelsMax));
                ctrl.put("nodeCount", Integer.valueOf(nodeCount));
                ctrl.put("powerUsage", Double.valueOf(powerUsage));
                ctrl.put("securityMode", securityMode.toUpperCase(Locale.ROOT));
                controllers.add(ctrl);
            }
        }

        // 3b. QuantumIncorporationRegistry (gtswn_quantum_incorporation)
        Object incorpStore = loadSavedData(overworld, clsQuantumIncorporationRegistry, KEY_QUANTUM_INCORPORATION);
        if (incorpStore != null) {
            List<KeyedEntry> rawIncorps = extractEntries(incorpStore, MAX_QUANTUM_ENTRIES);
            for (int i = 0; i < rawIncorps.size() && incorporations.size() < MAX_QUANTUM_ENTRIES; i++) {
                KeyedEntry ke = rawIncorps.get(i);
                Object entry = ke.value;
                if (entry == null) continue;

                Coords c = extractCoords(entry, ke.key);
                if (!c.found && isPrimitiveLike(entry)) continue;

                Coords ctrlCoords = extractCoords(
                    readMember(entry, "controllerPos", "controller", "target", "masterPos", "parentPos"), null);
                String id = firstNonEmpty(
                    extractString(readMember(entry, "id", "networkId", "key")),
                    c.found ? (c.dim + ":" + c.x + ":" + c.y + ":" + c.z) : ("qinc-" + i));
                String name = firstNonEmpty(
                    extractString(readMember(entry, "name", "displayName", "label", "deviceName")),
                    "Quantum Node");
                String owner = firstNonEmpty(
                    extractString(readMember(entry, "ownerName", "owner", "playerName")), "");
                String type = firstNonEmpty(
                    extractString(readMember(entry, "type", "nodeType", "incorporationType", "kind")),
                    "INCORPORATED");
                boolean enabled = extractBoolean(readMember(entry, "enabled", "active", "online"), true);
                String status = firstNonEmpty(
                    extractString(readMember(entry, "status", "state")),
                    enabled ? "INCORPORATED" : "OFFLINE");

                Map<String, Object> inc = new LinkedHashMap<String, Object>();
                inc.put("id", id);
                inc.put("name", name);
                inc.put("dim", Integer.valueOf(c.dim));
                inc.put("x", Integer.valueOf(c.x));
                inc.put("y", Integer.valueOf(c.y));
                inc.put("z", Integer.valueOf(c.z));
                inc.put("controllerDim", Integer.valueOf(ctrlCoords.found ? ctrlCoords.dim : c.dim));
                inc.put("controllerX", Integer.valueOf(ctrlCoords.found ? ctrlCoords.x : 0));
                inc.put("controllerY", Integer.valueOf(ctrlCoords.found ? ctrlCoords.y : 0));
                inc.put("controllerZ", Integer.valueOf(ctrlCoords.found ? ctrlCoords.z : 0));
                inc.put("hasControllerPos", Boolean.valueOf(ctrlCoords.found));
                inc.put("owner", owner);
                inc.put("type", type.toUpperCase(Locale.ROOT));
                inc.put("enabled", Boolean.valueOf(enabled));
                inc.put("status", status.toUpperCase(Locale.ROOT));
                incorporations.add(inc);
            }
        }

        // 3c. QuantumNetworkSecurityRegistry (gtswn_quantum_security)
        Object secStore = loadSavedData(overworld, clsQuantumSecurityRegistry, KEY_QUANTUM_SECURITY);
        if (secStore != null) {
            securityCount = extractEntries(secStore, MAX_QUANTUM_ENTRIES).size();
        }

        int onlineCount = 0;
        for (int i = 0; i < controllers.size(); i++) {
            if (Boolean.TRUE.equals(controllers.get(i).get("online"))) {
                onlineCount++;
            }
        }

        result.put("controllers", controllers);
        result.put("incorporations", incorporations);
        result.put("controllerCount", Integer.valueOf(controllers.size()));
        result.put("onlineControllerCount", Integer.valueOf(onlineCount));
        result.put("incorporationCount", Integer.valueOf(incorporations.size()));
        result.put("securityCount", Integer.valueOf(securityCount));
        result.put("safetyEnabled", Boolean.valueOf(isQuantumSafetyEnabled()));
        return result;
    }

    private Object invokeQuantumAssemble(MinecraftServer server, int dim, int x, int y, int z) {
        if (clsQuantumNetworkData == null) {
            return null;
        }
        try {
            if (mQuantumAssembleInt4 != null) {
                return unwrapOptional(mQuantumAssembleInt4.invoke(
                    null, Integer.valueOf(dim), Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z)));
            }
            if (mQuantumAssembleWorldInt3 != null && server != null) {
                WorldServer ws = getWorldByDimSafe(server, dim);
                if (ws != null && ws.blockExists(x, y, z)) {
                    return unwrapOptional(mQuantumAssembleWorldInt3.invoke(
                        null, ws, Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z)));
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // =========================================================================
    // 4. Wireless Nodes (WirelessNodeRegistry, gtswn_wireless_nodes)
    // =========================================================================

    @Override
    public Map<String, Object> readWirelessNodes(int sampleLimit) {
        int cap = Math.max(1, Math.min(500, sampleLimit > 0 ? sampleLimit : 200));
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>();
        int totalCount = 0;
        int uplinkCount = 0;
        int downlinkCount = 0;
        int otherCount = 0;

        MinecraftServer server = getServerSafe();
        WorldServer overworld = getOverworldSafe(server);
        Object store = loadSavedData(overworld, clsWirelessNodeRegistry, KEY_WIRELESS_NODES);
        if (store != null) {
            List<KeyedEntry> entries = extractEntries(store, MAX_NODE_SCAN);
            for (int i = 0; i < entries.size(); i++) {
                KeyedEntry ke = entries.get(i);
                Object obj = ke.value;
                if (obj == null) continue;

                // Unwrap nested dimension/owner collections if present
                if (obj instanceof Map || obj instanceof Collection) {
                    List<KeyedEntry> nested = extractEntries(obj, MAX_NODE_SCAN - totalCount);
                    for (int j = 0; j < nested.size(); j++) {
                        KeyedEntry sub = nested.get(j);
                        if (sub.value == null) continue;
                        String nType = classifyNodeEntry(sub.value, sub.key, nodes, cap);
                        if (nType != null) {
                            totalCount++;
                            if ("UPLINK".equals(nType)) uplinkCount++;
                            else if ("DOWNLINK".equals(nType)) downlinkCount++;
                            else otherCount++;
                        }
                    }
                    continue;
                }

                String nType = classifyNodeEntry(obj, ke.key, nodes, cap);
                if (nType != null) {
                    totalCount++;
                    if ("UPLINK".equals(nType)) uplinkCount++;
                    else if ("DOWNLINK".equals(nType)) downlinkCount++;
                    else otherCount++;
                }
            }
        }

        result.put("totalCount", Integer.valueOf(totalCount));
        result.put("uplinkCount", Integer.valueOf(uplinkCount));
        result.put("downlinkCount", Integer.valueOf(downlinkCount));
        result.put("otherCount", Integer.valueOf(otherCount));
        result.put("sampled", Boolean.valueOf(totalCount > nodes.size()));
        result.put("nodes", nodes);
        return result;
    }

    private String classifyNodeEntry(Object obj, Object mapKey, List<Map<String, Object>> out, int cap) {
        Coords c = extractCoords(obj, mapKey);
        String rawType = extractString(readMember(obj,
            "type", "nodeType", "linkNodeType", "direction", "mode", "coverType", "kind"));
        if (rawType.isEmpty()) {
            Object upFlag = readMember(obj, "uplink", "isUplink", "isInput", "input");
            Object downFlag = readMember(obj, "downlink", "isDownlink", "isOutput", "output");
            if (Boolean.TRUE.equals(upFlag)) {
                rawType = "UPLINK";
            } else if (Boolean.TRUE.equals(downFlag)) {
                rawType = "DOWNLINK";
            } else if (!isPrimitiveLike(obj)) {
                rawType = obj.getClass().getSimpleName();
            }
        }
        if (!c.found && rawType.isEmpty()) {
            return null;
        }
        String type = normalizeNodeType(rawType);
        if (type.isEmpty()) {
            type = "OTHER";
        }
        if (out.size() < cap) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("dim", Integer.valueOf(c.dim));
            item.put("x", Integer.valueOf(c.x));
            item.put("y", Integer.valueOf(c.y));
            item.put("z", Integer.valueOf(c.z));
            item.put("type", type);
            String side = extractString(readMember(obj, "side", "facing", "forgeDirection"));
            String owner = extractString(readMember(obj, "ownerName", "owner", "playerName"));
            boolean active = extractBoolean(readMember(obj, "active", "enabled", "online"), true);
            double rateEut = extractDouble(readMember(obj, "rateEut", "eut", "avgEut", "throughput"), 0.0D);
            if (!side.isEmpty()) item.put("side", side);
            if (!owner.isEmpty()) item.put("owner", owner);
            item.put("active", Boolean.valueOf(active));
            item.put("rateEut", Double.valueOf(rateEut));
            out.add(item);
        }
        return type;
    }

    // =========================================================================
    // 5. Quantum Safety Inspect & OP-Only Toggle
    // =========================================================================

    @Override
    public boolean isQuantumSafetyEnabled() {
        MinecraftServer server = getServerSafe();
        WorldServer overworld = getOverworldSafe(server);

        // 5a. Check QuantumNetworkSecurityRegistry / QuantumControllerRegistry
        Object secStore = loadSavedData(overworld, clsQuantumSecurityRegistry, KEY_QUANTUM_SECURITY);
        Boolean val = readSafetyFlagFromObject(secStore);
        if (val != null) {
            fallbackSafetyEnabled = val.booleanValue();
            return val.booleanValue();
        }
        Object ctrlStore = loadSavedData(overworld, clsQuantumControllerRegistry, KEY_QUANTUM_CONTROLLERS);
        val = readSafetyFlagFromObject(ctrlStore);
        if (val != null) {
            fallbackSafetyEnabled = val.booleanValue();
            return val.booleanValue();
        }

        // 5b. Check static flag on registries or config class
        val = readSafetyFlagFromClass(clsQuantumSecurityRegistry);
        if (val != null) {
            fallbackSafetyEnabled = val.booleanValue();
            return val.booleanValue();
        }
        val = readSafetyFlagFromClass(clsQuantumControllerRegistry);
        if (val != null) {
            fallbackSafetyEnabled = val.booleanValue();
            return val.booleanValue();
        }
        val = readSafetyFlagFromClass(clsGtswnConfig);
        if (val != null) {
            fallbackSafetyEnabled = val.booleanValue();
            return val.booleanValue();
        }

        return fallbackSafetyEnabled;
    }

    @Override
    public Map<String, Object> setQuantumSafety(boolean enabled, String actor) {
        boolean previous = isQuantumSafetyEnabled();
        String safeActor = (actor != null && !actor.trim().isEmpty()) ? actor.trim() : "OP";
        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("previousEnabled", Boolean.valueOf(previous));

        MinecraftServer server = getServerSafe();
        if (server == null) {
            fallbackSafetyEnabled = enabled;
            res.put("ok", Boolean.TRUE);
            res.put("enabled", Boolean.valueOf(enabled));
            res.put("fallback", Boolean.TRUE);
            res.put("method", "fallback");
            res.put("message", "Server offline/fallback mode; updated local quantum safety state");
            return res;
        }

        // Strategy 1: Execute official GTSWN server command `gtswn safety on|off`
        String cmd = "gtswn safety " + (enabled ? "on" : "off");
        CommandCapture capture = executeServerCommand(server, safeActor, cmd);
        if (capture.succeeded) {
            fallbackSafetyEnabled = enabled;
            res.put("ok", Boolean.TRUE);
            res.put("enabled", Boolean.valueOf(isQuantumSafetyEnabled()));
            res.put("fallback", Boolean.FALSE);
            res.put("method", "command");
            res.put("message", capture.output.isEmpty() ? ("Executed: /" + cmd) : capture.output);
            return res;
        }

        // Strategy 2: Direct reflection setter on GTSWN security/controller registry or config
        WorldServer overworld = getOverworldSafe(server);
        if (tryWriteSafetyFlag(loadSavedData(overworld, clsQuantumSecurityRegistry, KEY_QUANTUM_SECURITY), enabled)
            || tryWriteSafetyFlag(loadSavedData(overworld, clsQuantumControllerRegistry, KEY_QUANTUM_CONTROLLERS), enabled)
            || tryWriteSafetyFlagStatic(clsQuantumSecurityRegistry, enabled)
            || tryWriteSafetyFlagStatic(clsQuantumControllerRegistry, enabled)
            || tryWriteSafetyFlagStatic(clsGtswnConfig, enabled)) {
            fallbackSafetyEnabled = enabled;
            res.put("ok", Boolean.TRUE);
            res.put("enabled", Boolean.valueOf(enabled));
            res.put("fallback", Boolean.FALSE);
            res.put("method", "reflection");
            res.put("message", "Updated GTSWN quantum safety via reflection");
            return res;
        }

        // Neither command nor direct setter succeeded
        res.put("ok", Boolean.FALSE);
        res.put("enabled", Boolean.valueOf(previous));
        res.put("fallback", Boolean.TRUE);
        res.put("method", "unavailable");
        res.put("message", capture.output.isEmpty()
            ? "Unable to toggle GTSWN quantum safety (command & reflection setter unavailable)"
            : capture.output);
        return res;
    }

    private Boolean readSafetyFlagFromObject(Object target) {
        if (target == null) return null;
        Object val = readMember(target,
            "safetyEnabled", "isSafetyEnabled", "quantumSafety", "isQuantumSafetyEnabled",
            "safeMode", "quantumSafeMode", "safety", "enableQuantumSafety");
        return (val instanceof Boolean) ? (Boolean) val : null;
    }

    private Boolean readSafetyFlagFromClass(Class<?> cls) {
        if (cls == null) return null;
        String[] names = new String[] {
            "isSafetyEnabled", "isQuantumSafetyEnabled", "getSafetyEnabled", "getQuantumSafety",
            "safetyEnabled", "quantumSafety", "enableQuantumSafety", "quantumSafeMode", "safeMode"
        };
        for (int i = 0; i < names.length; i++) {
            Method m = findMethod(cls, names[i]);
            if (m != null && Modifier.isStatic(m.getModifiers())) {
                Object v = invokeStatic(m);
                if (v instanceof Boolean) return (Boolean) v;
            }
            Field f = findField(cls, names[i]);
            if (f != null && Modifier.isStatic(f.getModifiers())) {
                try {
                    Object v = f.get(null);
                    if (v instanceof Boolean) return (Boolean) v;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private boolean tryWriteSafetyFlag(Object target, boolean enabled) {
        if (target == null) return false;
        String[] setterNames = new String[] {
            "setSafetyEnabled", "setQuantumSafety", "setQuantumSafetyEnabled", "setSafeMode", "setSafety"
        };
        for (int i = 0; i < setterNames.length; i++) {
            Method m = findMethod(target.getClass(), setterNames[i], boolean.class);
            if (m != null) {
                try {
                    m.invoke(target, Boolean.valueOf(enabled));
                    markDataDirtyIfPossible(target);
                    return true;
                } catch (Throwable ignored) {}
            }
        }
        String[] fieldNames = new String[] {
            "safetyEnabled", "quantumSafety", "enableQuantumSafety", "quantumSafeMode", "safeMode"
        };
        for (int i = 0; i < fieldNames.length; i++) {
            Field f = findField(target.getClass(), fieldNames[i]);
            if (f != null && (f.getType() == boolean.class || f.getType() == Boolean.class)
                && !Modifier.isFinal(f.getModifiers())) {
                try {
                    f.set(target, Boolean.valueOf(enabled));
                    markDataDirtyIfPossible(target);
                    return true;
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private boolean tryWriteSafetyFlagStatic(Class<?> cls, boolean enabled) {
        if (cls == null) return false;
        String[] setterNames = new String[] {
            "setSafetyEnabled", "setQuantumSafety", "setQuantumSafetyEnabled", "setSafeMode", "setSafety"
        };
        for (int i = 0; i < setterNames.length; i++) {
            Method m = findMethod(cls, setterNames[i], boolean.class);
            if (m != null && Modifier.isStatic(m.getModifiers())) {
                try {
                    m.invoke(null, Boolean.valueOf(enabled));
                    return true;
                } catch (Throwable ignored) {}
            }
        }
        String[] fieldNames = new String[] {
            "safetyEnabled", "quantumSafety", "enableQuantumSafety", "quantumSafeMode", "safeMode"
        };
        for (int i = 0; i < fieldNames.length; i++) {
            Field f = findField(cls, fieldNames[i]);
            if (f != null && Modifier.isStatic(f.getModifiers()) && !Modifier.isFinal(f.getModifiers())
                && (f.getType() == boolean.class || f.getType() == Boolean.class)) {
                try {
                    f.set(null, Boolean.valueOf(enabled));
                    return true;
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    private void markDataDirtyIfPossible(Object obj) {
        if (obj instanceof WorldSavedData) {
            try {
                ((WorldSavedData) obj).markDirty();
            } catch (Throwable ignored) {}
        }
    }

    private static final class CommandCapture {
        final boolean succeeded;
        final String output;

        CommandCapture(boolean succeeded, String output) {
            this.succeeded = succeeded;
            this.output = output;
        }
    }

    private CommandCapture executeServerCommand(MinecraftServer server, final String actor, String command) {
        final List<String> lines = new ArrayList<String>();
        final WorldServer overworld = getOverworldSafe(server);
        ICommandSender sender = new ICommandSender() {
            @Override
            public String getCommandSenderName() {
                return "GridDeck:" + actor;
            }

            @Override
            public IChatComponent func_145748_c_() {
                return new ChatComponentText(getCommandSenderName());
            }

            @Override
            public void addChatMessage(IChatComponent component) {
                if (component != null && lines.size() < 20) {
                    String txt = component.getUnformattedText();
                    if (txt != null && !txt.trim().isEmpty()) {
                        lines.add(txt.trim());
                    }
                }
            }

            @Override
            public boolean canCommandSenderUseCommand(int permLevel, String cmdName) {
                return true;
            }

            @Override
            public ChunkCoordinates getPlayerCoordinates() {
                return new ChunkCoordinates(0, 64, 0);
            }

            @Override
            public World getEntityWorld() {
                return overworld;
            }
        };

        try {
            int count = server.getCommandManager().executeCommand(sender, command);
            String joined = joinStrings(lines, " | ");
            String lower = joined.toLowerCase(Locale.ROOT);
            boolean unknown = lower.contains("unknown command") || lower.contains("commands.generic.notfound");
            boolean ok = (count > 0) || (!unknown && !joined.isEmpty() && !lower.contains("error"));
            return new CommandCapture(ok, joined);
        } catch (Throwable t) {
            return new CommandCapture(false, t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    // =========================================================================
    // Owner / UUID Resolution & World Helpers
    // =========================================================================

    private static final class OwnerResolution {
        final UUID uuid;
        final String ownerName;

        OwnerResolution(UUID uuid, String ownerName) {
            this.uuid = uuid;
            this.ownerName = ownerName;
        }
    }

    private OwnerResolution resolvePrimaryNetworkOwner(
        MinecraftServer server,
        Object monitorApi,
        List<Map<String, Object>> profiles,
        String requestedOwner,
        String requestedUuid,
        String callerUser) {

        // 1. Explicit UUID
        UUID parsed = parseUuidSafe(requestedUuid);
        if (parsed != null) {
            return new OwnerResolution(parsed, resolveNameForUuid(server, parsed, requestedOwner));
        }

        // 2. Explicit owner username
        if (requestedOwner != null && !requestedOwner.trim().isEmpty()) {
            UUID u = resolveUuidForName(server, requestedOwner.trim());
            if (u != null) {
                return new OwnerResolution(u, requestedOwner.trim());
            }
        }

        // 3. Authenticated caller username
        if (callerUser != null && !callerUser.trim().isEmpty()) {
            UUID u = resolveUuidForName(server, callerUser.trim());
            if (u != null) {
                return new OwnerResolution(u, callerUser.trim());
            }
        }

        // 4. First valid UUID from MonitoringProfiles
        for (int i = 0; i < profiles.size(); i++) {
            Map<String, Object> p = profiles.get(i);
            UUID u = parseUuidSafe(String.valueOf(p.get("uuid")));
            if (u != null) {
                String name = String.valueOf(p.get("name"));
                return new OwnerResolution(u, name);
            }
        }

        // 5. Discover from monitorApi zero-arg collection methods if available
        Object apiIds = readMember(monitorApi,
            "getNetworkIds", "getAllNetworkIds", "getTrackedNetworks", "getAllNetworks", "getOwners");
        if (apiIds != null) {
            List<Object> list = toObjectList(apiIds, 16);
            for (int i = 0; i < list.size(); i++) {
                UUID u = parseUuidSafe(extractUuidString(list.get(i), null));
                if (u != null) {
                    return new OwnerResolution(u, resolveNameForUuid(server, u, null));
                }
            }
        }

        // 6. First online player on server
        if (server != null && server.getConfigurationManager() != null) {
            @SuppressWarnings("unchecked")
            List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
            if (players != null && !players.isEmpty()) {
                EntityPlayerMP p = players.get(0);
                if (p != null && p.getUniqueID() != null) {
                    return new OwnerResolution(p.getUniqueID(), p.getCommandSenderName());
                }
            }
        }

        return null;
    }

    private UUID resolveUuidForName(MinecraftServer server, String username) {
        if (server == null || username == null || username.trim().isEmpty()) {
            return null;
        }
        try {
            if (server.getConfigurationManager() != null) {
                EntityPlayerMP online = server.getConfigurationManager().func_152612_a(username);
                if (online != null && online.getUniqueID() != null) {
                    return online.getUniqueID();
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (server.func_152358_ax() != null) {
                GameProfile gp = server.func_152358_ax().func_152655_a(username);
                if (gp != null && gp.getId() != null) {
                    return gp.getId();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String resolveNameForUuid(MinecraftServer server, UUID uuid, String fallback) {
        if (fallback != null && !fallback.trim().isEmpty()) {
            return fallback.trim();
        }
        if (server != null && uuid != null) {
            try {
                if (server.getConfigurationManager() != null) {
                    @SuppressWarnings("unchecked")
                    List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
                    if (players != null) {
                        for (int i = 0; i < players.size(); i++) {
                            EntityPlayerMP p = players.get(i);
                            if (p != null && uuid.equals(p.getUniqueID())) {
                                return p.getCommandSenderName();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                Object cache = server.func_152358_ax();
                if (cache != null) {
                    Method mByUuid = findMethod(cache.getClass(), "func_152652_a", UUID.class);
                    if (mByUuid == null) {
                        mByUuid = findMethod(cache.getClass(), "getProfileByUUID", UUID.class);
                    }
                    if (mByUuid != null) {
                        Object gpObj = mByUuid.invoke(cache, uuid);
                        if (gpObj instanceof GameProfile && ((GameProfile) gpObj).getName() != null) {
                            return ((GameProfile) gpObj).getName();
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return "";
    }

    private Object loadSavedData(WorldServer overworld, Class<?> cls, String dataKey) {
        if (cls != null) {
            // Try static get(World) / get(WorldServer) / getOrCreate(World) / getInstance() first
            if (overworld != null) {
                String[] worldMethods = new String[] { "get", "getOrCreate", "load", "getInstance", "forWorld" };
                for (int i = 0; i < worldMethods.length; i++) {
                    Method m = findMethod(cls, worldMethods[i], World.class);
                    if (m != null && Modifier.isStatic(m.getModifiers())) {
                        Object v = invokeStaticArg(m, overworld);
                        if (v != null) return v;
                    }
                    m = findMethod(cls, worldMethods[i], WorldServer.class);
                    if (m != null && Modifier.isStatic(m.getModifiers())) {
                        Object v = invokeStaticArg(m, overworld);
                        if (v != null) return v;
                    }
                }
            }
            String[] zeroArgMethods = new String[] { "getInstance", "get", "instance" };
            for (int i = 0; i < zeroArgMethods.length; i++) {
                Method m = findMethod(cls, zeroArgMethods[i]);
                if (m != null && Modifier.isStatic(m.getModifiers())) {
                    Object v = invokeStatic(m);
                    if (v != null) return v;
                }
            }
        }

        if (overworld == null || dataKey == null || dataKey.isEmpty()) {
            return null;
        }

        // Check MapStorage safely (only invokes loadData when cls is a WorldSavedData subclass)
        try {
            if (overworld.mapStorage != null) {
                if (cls != null && WorldSavedData.class.isAssignableFrom(cls)) {
                    Object loaded = overworld.mapStorage.loadData(cls.asSubclass(WorldSavedData.class), dataKey);
                    if (loaded != null) return loaded;
                }
                Object cached = peekLoadedDataMap(overworld.mapStorage, dataKey);
                if (cached != null) return cached;
            }
        } catch (Throwable ignored) {}

        try {
            if (overworld.perWorldStorage != null) {
                if (cls != null && WorldSavedData.class.isAssignableFrom(cls)) {
                    Object loaded = overworld.perWorldStorage.loadData(cls.asSubclass(WorldSavedData.class), dataKey);
                    if (loaded != null) return loaded;
                }
                Object cached = peekLoadedDataMap(overworld.perWorldStorage, dataKey);
                if (cached != null) return cached;
            }
        } catch (Throwable ignored) {}

        return null;
    }

    private Object peekLoadedDataMap(Object mapStorage, String dataKey) {
        if (mapStorage == null) return null;
        Object mapObj = readMember(mapStorage, "loadedDataMap", "field_75749_b");
        if (mapObj instanceof Map) {
            return ((Map<?, ?>) mapObj).get(dataKey);
        }
        return null;
    }

    private static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static WorldServer getOverworldSafe(MinecraftServer server) {
        if (server == null) return null;
        try {
            WorldServer[] worlds = server.worldServers;
            if (worlds != null) {
                for (int i = 0; i < worlds.length; i++) {
                    WorldServer ws = worlds[i];
                    if (ws != null && ws.provider != null && ws.provider.dimensionId == 0) {
                        return ws;
                    }
                }
                if (worlds.length > 0 && worlds[0] != null) {
                    return worlds[0];
                }
            }
        } catch (Throwable ignored) {}
        try {
            return DimensionManager.getWorld(0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static WorldServer getWorldByDimSafe(MinecraftServer server, int dim) {
        if (server != null && server.worldServers != null) {
            for (int i = 0; i < server.worldServers.length; i++) {
                WorldServer ws = server.worldServers[i];
                if (ws != null && ws.provider != null && ws.provider.dimensionId == dim) {
                    return ws;
                }
            }
        }
        try {
            return DimensionManager.getWorld(dim);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // =========================================================================
    // Generic Reflection Extraction Utilities
    // =========================================================================

    private static final class KeyedEntry {
        final Object key;
        final Object value;

        KeyedEntry(Object key, Object value) {
            this.key = key;
            this.value = value;
        }
    }

    private static final class Coords {
        final boolean found;
        final int dim;
        final int x;
        final int y;
        final int z;

        Coords(boolean found, int dim, int x, int y, int z) {
            this.found = found;
            this.dim = dim;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private List<KeyedEntry> extractEntries(Object container, int maxEntries) {
        List<KeyedEntry> out = new ArrayList<KeyedEntry>();
        if (container == null || maxEntries <= 0) {
            return out;
        }

        if (container instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) container;
            List<Map.Entry<?, ?>> snap = new ArrayList<Map.Entry<?, ?>>(m.entrySet());
            for (int i = 0; i < snap.size() && out.size() < maxEntries; i++) {
                Map.Entry<?, ?> e = snap.get(i);
                out.add(new KeyedEntry(e.getKey(), e.getValue()));
            }
            return out;
        }

        if (container instanceof Collection) {
            List<Object> snap = new ArrayList<Object>((Collection<?>) container);
            for (int i = 0; i < snap.size() && out.size() < maxEntries; i++) {
                out.add(new KeyedEntry(null, snap.get(i)));
            }
            return out;
        }

        if (container.getClass().isArray()) {
            int len = Math.min(Array.getLength(container), maxEntries);
            for (int i = 0; i < len; i++) {
                out.add(new KeyedEntry(null, Array.get(container, i)));
            }
            return out;
        }

        // Try well-known container getter methods on GTSWN registries
        Object col = readMember(container,
            "getAllDevices", "getDevices", "getDeviceMap", "getDeviceList", "getEntries", "getRecords",
            "getAllControllers", "getControllers", "getControllerMap",
            "getAllIncorporations", "getIncorporations", "getIncorporationMap",
            "getAllNodes", "getNodes", "getNodeMap", "getWirelessNodes",
            "getAllProfiles", "getProfiles", "getProfileMap",
            "getSecurityEntries", "getEntriesMap", "getAll", "values", "all");
        if (col != null && col != container) {
            List<KeyedEntry> sub = extractEntries(col, maxEntries);
            if (!sub.isEmpty()) {
                return sub;
            }
        }

        // Fallback: inspect declared Map/Collection fields on the store object (walking superclass chain)
        Class<?> cur = container.getClass();
        while (cur != null && cur != Object.class && cur != WorldSavedData.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (Map.class.isAssignableFrom(ft) || Collection.class.isAssignableFrom(ft)) {
                    try {
                        f.setAccessible(true);
                        Object fv = f.get(container);
                        if (fv != null) {
                            List<KeyedEntry> sub = extractEntries(fv, maxEntries);
                            if (!sub.isEmpty()) {
                                return sub;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }

        return out;
    }

    private Coords extractCoords(Object obj, Object mapKey) {
        if (obj != null && !isPrimitiveLike(obj)) {
            Integer x = extractOptInt(readMember(obj, "x", "xCoord", "posX", "blockX"));
            Integer y = extractOptInt(readMember(obj, "y", "yCoord", "posY", "blockY"));
            Integer z = extractOptInt(readMember(obj, "z", "zCoord", "posZ", "blockZ"));
            Integer dim = extractOptInt(readMember(obj, "dim", "dimension", "dimensionId", "dimId", "worldId"));
            if (x != null && y != null && z != null) {
                return new Coords(true, dim != null ? dim.intValue() : 0, x.intValue(), y.intValue(), z.intValue());
            }

            Object nested = readMember(obj, "pos", "position", "coord", "coords", "dimPos", "location", "blockPos");
            if (nested != null && nested != obj) {
                Coords nc = extractCoords(nested, null);
                if (nc.found) {
                    int resolvedDim = dim != null ? dim.intValue() : nc.dim;
                    return new Coords(true, resolvedDim, nc.x, nc.y, nc.z);
                }
            }
        }

        if (mapKey != null) {
            if (mapKey instanceof CharSequence) {
                Coords parsed = parseCoordsFromString(mapKey.toString());
                if (parsed.found) return parsed;
            } else if (!isPrimitiveLike(mapKey)) {
                Coords kc = extractCoords(mapKey, null);
                if (kc.found) return kc;
            }
        }

        if (obj instanceof CharSequence) {
            return parseCoordsFromString(obj.toString());
        }

        return new Coords(false, 0, 0, 0, 0);
    }

    private static Coords parseCoordsFromString(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new Coords(false, 0, 0, 0, 0);
        }
        Matcher m4 = COORD_FOUR_PATTERN.matcher(raw);
        if (m4.find()) {
            try {
                return new Coords(true,
                    Integer.parseInt(m4.group(1)),
                    Integer.parseInt(m4.group(2)),
                    Integer.parseInt(m4.group(3)),
                    Integer.parseInt(m4.group(4)));
            } catch (NumberFormatException ignored) {}
        }
        Matcher m3 = COORD_THREE_PATTERN.matcher(raw);
        if (m3.find()) {
            try {
                return new Coords(true, 0,
                    Integer.parseInt(m3.group(1)),
                    Integer.parseInt(m3.group(2)),
                    Integer.parseInt(m3.group(3)));
            } catch (NumberFormatException ignored) {}
        }
        return new Coords(false, 0, 0, 0, 0);
    }

    private Object readMember(Object target, String... candidateNames) {
        if (target == null || candidateNames == null || isPrimitiveLike(target)) {
            return null;
        }
        Class<?> cls = target.getClass();
        for (int i = 0; i < candidateNames.length; i++) {
            String name = candidateNames[i];
            if (name == null || name.isEmpty()) continue;
            Object member = resolveMember(cls, name);
            if (member == MISSING_MEMBER) {
                continue;
            }
            try {
                if (member instanceof Method) {
                    Object val = ((Method) member).invoke(target);
                    val = unwrapOptional(val);
                    if (val != null) return val;
                } else if (member instanceof Field) {
                    Object val = ((Field) member).get(target);
                    val = unwrapOptional(val);
                    if (val != null) return val;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private Object resolveMember(Class<?> cls, String name) {
        String cacheKey = cls.getName() + "#" + name;
        Object cached = memberCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        // Prevent unbounded cache growth
        if (memberCache.size() > 4096) {
            memberCache.clear();
        }

        String cap = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        Method m = findMethod(cls, name);
        if (m == null) m = findMethod(cls, "get" + cap);
        if (m == null) m = findMethod(cls, "is" + cap);
        if (m == null) m = findMethod(cls, "has" + cap);
        if (m != null && m.getReturnType() != void.class) {
            memberCache.put(cacheKey, m);
            return m;
        }

        Field f = findField(cls, name);
        if (f != null) {
            memberCache.put(cacheKey, f);
            return f;
        }

        // Case-insensitive field fallback
        Field ci = findFieldIgnoreCase(cls, name);
        if (ci != null) {
            memberCache.put(cacheKey, ci);
            return ci;
        }

        memberCache.put(cacheKey, MISSING_MEMBER);
        return MISSING_MEMBER;
    }

    private static String normalizeDeviceState(Object obj) {
        Object raw = null;
        if (obj != null) {
            // Check explicit state/status first
            try {
                Method mState = findMethod(obj.getClass(), "getState");
                if (mState == null) mState = findMethod(obj.getClass(), "getStatus");
                if (mState == null) mState = findMethod(obj.getClass(), "state");
                if (mState != null) {
                    raw = mState.invoke(obj);
                } else {
                    Field fState = findFieldIgnoreCase(obj.getClass(), "state");
                    if (fState == null) fState = findFieldIgnoreCase(obj.getClass(), "status");
                    if (fState != null) raw = fState.get(obj);
                }
            } catch (Throwable ignored) {}
        }
        String s = raw != null ? String.valueOf(raw).trim().toUpperCase(Locale.ROOT) : "";
        if (!s.isEmpty()) {
            if (s.contains("RUN") || s.contains("WORK") || s.equals("ACTIVE") || s.equals("ON")) return "RUNNING";
            if (s.contains("IDLE") || s.contains("STAND") || s.contains("WAIT")) return "IDLE";
            if (s.contains("MAINT")) return "MAINTENANCE";
            if (s.contains("ERR") || s.contains("FAULT") || s.contains("SHUT") || s.contains("PROB")) return "ERROR";
            if (s.contains("DISAB") || s.contains("STOP") || s.contains("PAUSE")) return "DISABLED";
            if (s.contains("OFF") || s.contains("UNLOAD") || s.contains("DISC")) return "OFFLINE";
            return s;
        }
        if (obj != null) {
            try {
                Method mOnline = findMethod(obj.getClass(), "isOnline");
                if (mOnline != null && Boolean.FALSE.equals(mOnline.invoke(obj))) {
                    return "OFFLINE";
                }
                Method mAct = findMethod(obj.getClass(), "isActive");
                if (mAct == null) mAct = findMethod(obj.getClass(), "isRunning");
                if (mAct != null) {
                    Object v = mAct.invoke(obj);
                    if (Boolean.TRUE.equals(v)) return "RUNNING";
                    if (Boolean.FALSE.equals(v)) return "IDLE";
                }
            } catch (Throwable ignored) {}
        }
        return "UNKNOWN";
    }

    private static String normalizeNodeType(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return "";
        }
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if (u.contains("UPLINK") || u.contains("SENDER") || u.contains("TRANSMIT") || u.contains("SOURCE")) {
            return "UPLINK";
        }
        if (u.contains("DOWNLINK") || u.contains("RECEIV") || u.contains("SINK") || u.contains("DRAIN")) {
            return "DOWNLINK";
        }
        if (u.contains("TRANSCEIV") || u.contains("BIDIR") || u.contains("BOTH") || u.contains("HYBRID")) {
            return "TRANSCEIVER";
        }
        if (u.contains("QUANTUM")) {
            return "QUANTUM";
        }
        return u;
    }

    private String extractRecipeSummary(Object val) {
        val = unwrapOptional(val);
        if (val == null) return "";
        if (val instanceof CharSequence) {
            return val.toString().trim();
        }
        if (val instanceof ItemStack) {
            return describeItemStack((ItemStack) val);
        }
        if (val instanceof FluidStack) {
            return describeFluidStack((FluidStack) val);
        }
        List<Object> items = toObjectList(val, MAX_RECIPE_STACKS);
        if (items.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<String>();
        for (int i = 0; i < items.size() && parts.size() < MAX_RECIPE_STACKS; i++) {
            Object it = items.get(i);
            if (it == null) continue;
            if (it instanceof CharSequence) {
                String s = it.toString().trim();
                if (!s.isEmpty()) parts.add(s);
            } else if (it instanceof ItemStack) {
                String s = describeItemStack((ItemStack) it);
                if (!s.isEmpty()) parts.add(s);
            } else if (it instanceof FluidStack) {
                String s = describeFluidStack((FluidStack) it);
                if (!s.isEmpty()) parts.add(s);
            } else {
                String n = extractString(readMember(it, "displayName", "name", "localizedName", "fluidName"));
                long amt = extractLong(readMember(it, "amount", "count", "stackSize"), 0L);
                if (!n.isEmpty()) {
                    parts.add(amt > 0L ? (amt + "x " + n) : n);
                } else {
                    String s = String.valueOf(it).trim();
                    if (!s.isEmpty() && !s.contains("@")) parts.add(s);
                }
            }
        }
        return joinStrings(parts, ", ");
    }

    private static String describeItemStack(ItemStack stack) {
        if (stack == null) return "";
        try {
            String name = stack.getDisplayName();
            if (name == null || name.isEmpty()) name = stack.getUnlocalizedName();
            return stack.stackSize > 1 ? (stack.stackSize + "x " + name) : name;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String describeFluidStack(FluidStack stack) {
        if (stack == null) return "";
        try {
            String name = stack.getLocalizedName();
            if (name == null || name.isEmpty()) {
                name = stack.getFluid() != null ? stack.getFluid().getName() : "Fluid";
            }
            return stack.amount + "mB " + name;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private List<String> extractTags(Object val) {
        val = unwrapOptional(val);
        List<String> out = new ArrayList<String>();
        if (val == null) return out;
        if (val instanceof CharSequence) {
            String[] parts = val.toString().split("[,;|]");
            for (int i = 0; i < parts.length; i++) {
                String p = parts[i].trim();
                if (!p.isEmpty() && !out.contains(p)) out.add(p);
            }
            return out;
        }
        List<Object> items = toObjectList(val, 24);
        for (int i = 0; i < items.size(); i++) {
            Object it = items.get(i);
            if (it == null) continue;
            String s = String.valueOf(it).trim();
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out;
    }

    private static List<Object> toObjectList(Object val, int cap) {
        List<Object> out = new ArrayList<Object>();
        if (val == null || cap <= 0) return out;
        if (val instanceof Collection) {
            List<Object> snap = new ArrayList<Object>((Collection<?>) val);
            int n = Math.min(snap.size(), cap);
            for (int i = 0; i < n; i++) {
                out.add(snap.get(i));
            }
        } else if (val instanceof Map) {
            List<Object> snap = new ArrayList<Object>(((Map<?, ?>) val).values());
            int n = Math.min(snap.size(), cap);
            for (int i = 0; i < n; i++) {
                out.add(snap.get(i));
            }
        } else if (val.getClass().isArray()) {
            int n = Math.min(Array.getLength(val), cap);
            for (int i = 0; i < n; i++) {
                out.add(Array.get(val, i));
            }
        } else if (val instanceof Iterable) {
            Iterator<?> it = ((Iterable<?>) val).iterator();
            while (it.hasNext() && out.size() < cap) {
                out.add(it.next());
            }
        }
        return out;
    }

    private static Object unwrapOptional(Object val) {
        if (val instanceof Optional) {
            Optional<?> opt = (Optional<?>) val;
            return opt.isPresent() ? opt.get() : null;
        }
        return val;
    }

    private static String extractUuidString(Object primary, Object fallback) {
        UUID u = parseUuidObj(primary);
        if (u != null) return u.toString();
        u = parseUuidObj(fallback);
        return u != null ? u.toString() : "";
    }

    private static UUID parseUuidObj(Object obj) {
        obj = unwrapOptional(obj);
        if (obj instanceof UUID) return (UUID) obj;
        if (obj instanceof CharSequence) return parseUuidSafe(obj.toString());
        return null;
    }

    private static UUID parseUuidSafe(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (t.length() != 36) return null;
        try {
            return UUID.fromString(t);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String extractString(Object val) {
        val = unwrapOptional(val);
        if (val == null) return "";
        String s = String.valueOf(val).trim();
        return s;
    }

    private static String extractBigIntString(Object val) {
        val = unwrapOptional(val);
        if (val == null) return "0";
        if (val instanceof BigInteger) return ((BigInteger) val).toString();
        if (val instanceof BigDecimal) return ((BigDecimal) val).toBigInteger().toString();
        if (val instanceof Long || val instanceof Integer || val instanceof Short || val instanceof Byte) {
            return String.valueOf(((Number) val).longValue());
        }
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (Double.isFinite(d)) {
                return BigDecimal.valueOf(d).toBigInteger().toString();
            }
            return "0";
        }
        String s = String.valueOf(val).trim();
        if (s.isEmpty()) return "0";
        try {
            return new BigInteger(s).toString();
        } catch (NumberFormatException ignored) {
            try {
                return new BigDecimal(s).toBigInteger().toString();
            } catch (NumberFormatException ignored2) {
                return "0";
            }
        }
    }

    private static String extractSignedNumberString(Object val, double fallback) {
        val = unwrapOptional(val);
        if (val instanceof BigInteger) return ((BigInteger) val).toString();
        if (val instanceof BigDecimal) return ((BigDecimal) val).stripTrailingZeros().toPlainString();
        if (val instanceof Long || val instanceof Integer) return String.valueOf(((Number) val).longValue());
        if (Double.isFinite(fallback)) {
            if (Math.rint(fallback) == fallback && Math.abs(fallback) < 9.0e15D) {
                return String.valueOf((long) fallback);
            }
            return String.valueOf(fallback);
        }
        return "0";
    }

    private static double extractDouble(Object val, double def) {
        val = unwrapOptional(val);
        if (val == null) return def;
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            return Double.isFinite(d) ? d : def;
        }
        try {
            double d = Double.parseDouble(String.valueOf(val).trim());
            return Double.isFinite(d) ? d : def;
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static long extractLong(Object val, long def) {
        val = unwrapOptional(val);
        if (val == null) return def;
        if (val instanceof Number) return ((Number) val).longValue();
        try {
            return Long.parseLong(String.valueOf(val).trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static int extractInt(Object val, int def) {
        Integer opt = extractOptInt(val);
        return opt != null ? opt.intValue() : def;
    }

    private static Integer extractOptInt(Object val) {
        val = unwrapOptional(val);
        if (val == null) return null;
        if (val instanceof Number) return Integer.valueOf(((Number) val).intValue());
        try {
            return Integer.valueOf(Integer.parseInt(String.valueOf(val).trim()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean extractBoolean(Object val, boolean def) {
        val = unwrapOptional(val);
        if (val instanceof Boolean) return ((Boolean) val).booleanValue();
        if (val instanceof CharSequence) {
            String s = val.toString().trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s) || "1".equals(s) || "on".equals(s) || "yes".equals(s)) return true;
            if ("false".equals(s) || "0".equals(s) || "off".equals(s) || "no".equals(s)) return false;
        }
        return def;
    }

    private static double asDouble(Object o) {
        return (o instanceof Number) ? ((Number) o).doubleValue() : 0.0D;
    }

    private static boolean isEmptyStr(Object o) {
        return o == null || String.valueOf(o).trim().isEmpty();
    }

    private static boolean isPrimitiveLike(Object o) {
        return o instanceof CharSequence
            || o instanceof Number
            || o instanceof Boolean
            || o instanceof Character
            || o instanceof UUID
            || o.getClass().isEnum();
    }

    private static String firstNonEmpty(String... values) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] != null && !values[i].trim().isEmpty()) {
                return values[i].trim();
            }
        }
        return "";
    }

    private static String joinStrings(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    // =========================================================================
    // Class / Method / Field Lookup Helpers
    // =========================================================================

    private static Class<?> firstLoadedClass(String... names) {
        for (int i = 0; i < names.length; i++) {
            Class<?> c = loadClass(names[i]);
            if (c != null) return c;
        }
        return null;
    }

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null || name == null) return null;
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null || name == null) return null;
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findFieldIgnoreCase(Class<?> cls, String name) {
        if (cls == null || name == null) return null;
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                if (fields[i].getName().equalsIgnoreCase(name)) {
                    try {
                        fields[i].setAccessible(true);
                        return fields[i];
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object invokeStatic(Method m) {
        if (m == null) return null;
        try {
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeStaticArg(Method m, Object arg) {
        if (m == null) return null;
        try {
            return m.invoke(null, arg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeOneArg(Object target, String name, Class<?> p0, Object a0) {
        if (target == null) return null;
        Method m = findMethod(target.getClass(), name, p0);
        if (m == null) return null;
        try {
            return m.invoke(target, a0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeTwoArgs(
        Object target,
        String name,
        Class<?> p0,
        Class<?> p1,
        Object a0,
        Object a1) {

        if (target == null) return null;
        Method m = findMethod(target.getClass(), name, p0, p1);
        if (m == null) return null;
        try {
            return m.invoke(target, a0, a1);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
