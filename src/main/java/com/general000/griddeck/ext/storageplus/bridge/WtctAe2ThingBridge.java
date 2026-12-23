package com.general000.griddeck.ext.storageplus.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;

import org.apache.logging.log4j.Logger;

/**
 * Pure-reflection bridge for WTCT ({@code com.asdflj.wtct.*}) and AE2thing wireless/debug
 * facilities ({@code com.asdflj.ae2thing.*}).
 * <p>
 * Reads {@code NetHubStorage.get(World)}, {@code PatternMappingStore.getRecipeTypeMappings()},
 * loaded {@code TileWirelessDistributor} tiles (bounded {@value #MAX_SCAN_TES} TEs), and
 * {@code CraftingDebugHelper.getHistory()}.
 */
public final class WtctAe2ThingBridge {

    public static final int MAX_SCAN_TES = 20000;
    public static final int MAX_NET_HUBS = 200;
    public static final int MAX_MAPPINGS = 500;
    public static final int MAX_DISTRIBUTORS = 200;
    public static final int MAX_DEBUG_HISTORY = 100;

    private static final String AE2THING_PKG = "com.asdflj.ae2thing.";

    private final StoragePlusModProbe modProbe;
    private final Logger log;

    private final boolean wtctLoaded;
    private final boolean ae2ThingLoaded;

    private final Class<?> clsNetHubStorage;
    private final Method mNetHubGet;
    private final Class<?> clsPatternMappingStore;
    private final Class<?> clsWirelessDistributor;
    private final Class<?> clsCraftingDebugHelper;

    public WtctAe2ThingBridge(StoragePlusModProbe modProbe, Logger log) {
        this.modProbe = modProbe;
        this.log = log;
        this.wtctLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_WTCT);
        this.ae2ThingLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2THING);

        if (this.wtctLoaded) {
            this.clsNetHubStorage = StoragePlusModProbe.findClass(
                "com.asdflj.wtct.common.nethub.NetHubStorage",
                "com.asdflj.wtct.common.storage.NetHubStorage",
                "com.asdflj.wtct.storage.NetHubStorage",
                "com.asdflj.wtct.data.NetHubStorage",
                "com.asdflj.wtct.world.NetHubStorage",
                "com.asdflj.wtct.NetHubStorage");
            Method getM = StoragePlusModProbe.findMethod(this.clsNetHubStorage, "get", World.class);
            if (getM == null) {
                getM = StoragePlusModProbe.findMethod(this.clsNetHubStorage, "getInstance", World.class);
            }
            if (getM == null) {
                getM = StoragePlusModProbe.findMethodByNameAndArity(this.clsNetHubStorage, "get", 1);
            }
            this.mNetHubGet = getM;
        } else {
            this.clsNetHubStorage = null;
            this.mNetHubGet = null;
        }

        if (this.wtctLoaded || this.ae2ThingLoaded) {
            this.clsPatternMappingStore = StoragePlusModProbe.findClass(
                "com.asdflj.wtct.util.PatternMappingStore",
                "com.asdflj.wtct.common.storage.PatternMappingStore",
                "com.asdflj.wtct.storage.PatternMappingStore",
                "com.asdflj.wtct.pattern.PatternMappingStore",
                "com.asdflj.wtct.PatternMappingStore",
                "com.asdflj.ae2thing.common.storage.PatternMappingStore",
                "com.asdflj.ae2thing.util.PatternMappingStore");
        } else {
            this.clsPatternMappingStore = null;
        }

        if (this.ae2ThingLoaded) {
            this.clsWirelessDistributor = StoragePlusModProbe.findClass(
                "com.asdflj.ae2thing.common.tile.TileWirelessDistributor",
                "com.asdflj.ae2thing.tile.TileWirelessDistributor",
                "com.asdflj.ae2thing.common.tile.TileEntityWirelessDistributor");
            this.clsCraftingDebugHelper = StoragePlusModProbe.findClass(
                "com.asdflj.ae2thing.util.CraftingDebugHelper",
                "com.asdflj.ae2thing.common.utils.CraftingDebugHelper",
                "com.asdflj.ae2thing.common.util.CraftingDebugHelper",
                "com.asdflj.ae2thing.CraftingDebugHelper");
        } else {
            this.clsWirelessDistributor = null;
            this.clsCraftingDebugHelper = null;
        }
    }

    public boolean isWtctModLoaded() {
        return wtctLoaded;
    }

    public boolean isAe2ThingModLoaded() {
        return ae2ThingLoaded;
    }

    public boolean isWtctAvailable() {
        return wtctLoaded && (clsNetHubStorage != null || clsPatternMappingStore != null);
    }

    public boolean isAe2ThingWirelessAvailable() {
        return ae2ThingLoaded && (clsWirelessDistributor != null || clsCraftingDebugHelper != null);
    }

    public String getWtctHealthStatus() {
        if (!wtctLoaded) {
            return "SKIPPED";
        }
        return isWtctAvailable() ? "ACTIVE" : "FALLBACK";
    }

    public String getWtctDetectedVersion() {
        return modProbe.detectModVersion(StoragePlusModProbe.MOD_WTCT);
    }

    public String getWtctHealthDetail() {
        if (!wtctLoaded) {
            return "wtct not loaded";
        }
        if (isWtctAvailable()) {
            return "WTCT reflection active (netHub=" + (clsNetHubStorage != null)
                + ", patternMapping=" + (clsPatternMappingStore != null) + ")";
        }
        return "wtct loaded, running fallback probe";
    }

    /**
     * Reads WTCT NetHubs, PatternMappings, AE2thing Wireless Distributors, and CraftingDebug history.
     * Must be invoked on the server main thread.
     */
    public Map<String, Object> scanWirelessAndDebug() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("wtctAvailable", Boolean.valueOf(wtctLoaded));
        out.put("ae2ThingAvailable", Boolean.valueOf(ae2ThingLoaded));
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        List<Map<String, Object>> netHubs = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> patternMappings = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> wirelessDistributors = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> debugHistory = new ArrayList<Map<String, Object>>();

        if (wtctLoaded) {
            readNetHubs(netHubs);
        }
        if (wtctLoaded || ae2ThingLoaded) {
            readPatternMappings(patternMappings);
        }
        int scannedTes = 0;
        boolean truncated = false;
        if (ae2ThingLoaded) {
            int[] scanStats = scanWirelessDistributors(wirelessDistributors);
            scannedTes = scanStats[0];
            truncated = scanStats[1] != 0;
            readCraftingDebugHistory(debugHistory);
        }

        out.put("netHubs", netHubs);
        out.put("patternMappings", patternMappings);
        out.put("wirelessDistributors", wirelessDistributors);
        out.put("debugHistory", debugHistory);
        out.put("scannedTileEntities", Integer.valueOf(scannedTes));
        out.put("truncated", Boolean.valueOf(truncated));
        return out;
    }

    // ---- WTCT NetHubStorage ----

    private void readNetHubs(List<Map<String, Object>> out) {
        if (clsNetHubStorage == null) {
            return;
        }
        try {
            Object storage = null;
            WorldServer overworld = StoragePlusModProbe.getOverworldSafe();
            if (mNetHubGet != null && overworld != null) {
                storage = mNetHubGet.invoke(null, overworld);
            }
            if (storage == null) {
                storage = StoragePlusModProbe.resolveSingleton(clsNetHubStorage);
            }
            if (storage == null) {
                return;
            }

            Object hubsObj = StoragePlusModProbe.readProp(
                storage,
                new String[] { "getHubs", "getNetworks", "getAll", "getNetHubs", "getData", "getMap" },
                new String[] { "hubs", "networks", "netHubs", "data", "map", "storage" });

            if (hubsObj instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) hubsObj;
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (out.size() >= MAX_NET_HUBS) break;
                    if (e.getValue() == null) continue;
                    String fallbackUuid = e.getKey() != null ? String.valueOf(e.getKey()) : "";
                    out.add(extractNetHub(fallbackUuid, e.getValue()));
                }
            } else if (hubsObj instanceof Collection) {
                for (Object item : (Collection<?>) hubsObj) {
                    if (out.size() >= MAX_NET_HUBS) break;
                    if (item == null) continue;
                    out.add(extractNetHub("", item));
                }
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] NetHubStorage read failed: {}", t.getMessage());
            }
        }
    }

    private static Map<String, Object> extractNetHub(String fallbackUuid, Object hub) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        String uuid = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                hub,
                new String[] { "getUuid", "getUUID", "getId" },
                new String[] { "uuid", "id", "hubId" }),
            fallbackUuid);
        String name = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                hub,
                new String[] { "getName", "getDisplayName", "getChannelName" },
                new String[] { "name", "channelName", "displayName" }),
            uuid.isEmpty() ? "NetHub" : uuid);
        String owner = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                hub,
                new String[] { "getOwner", "getOwnerName", "getPlayerName" },
                new String[] { "owner", "ownerName", "playerName" }),
            "");
        boolean overt = StoragePlusModProbe.asBool(
            StoragePlusModProbe.readProp(
                hub,
                new String[] { "isOvert", "getOvert", "isPublic", "isShared" },
                new String[] { "overt", "isOvert", "isPublic" }),
            false);

        Object sendRaw = StoragePlusModProbe.readProp(
            hub,
            new String[] { "getSendPos", "getSenderPos", "getSourcePos", "getSendLocation" },
            new String[] { "sendPos", "senderPos", "sourcePos", "send" });
        Object recvRaw = StoragePlusModProbe.readProp(
            hub,
            new String[] { "getReceivePos", "getReceiverPos", "getTargetPos", "getReceivePositions", "getReceivers" },
            new String[] { "receivePos", "receiverPos", "targetPos", "receive", "receivers" });

        Map<String, Object> sendPos = StoragePlusModProbe.extractCoordMap(sendRaw, 0);
        Map<String, Object> receivePos = null;
        List<Map<String, Object>> receivePositions = new ArrayList<Map<String, Object>>();
        if (recvRaw instanceof Collection) {
            for (Object rp : (Collection<?>) recvRaw) {
                Map<String, Object> cm = StoragePlusModProbe.extractCoordMap(rp, 0);
                if (cm != null) {
                    receivePositions.add(cm);
                    if (receivePos == null) {
                        receivePos = cm;
                    }
                }
            }
        } else {
            receivePos = StoragePlusModProbe.extractCoordMap(recvRaw, 0);
            if (receivePos != null) {
                receivePositions.add(receivePos);
            }
        }

        m.put("uuid", uuid);
        m.put("name", name);
        m.put("owner", owner);
        m.put("overt", Boolean.valueOf(overt));
        m.put("sendPos", sendPos);
        m.put("receivePos", receivePos);
        m.put("receiveCount", Integer.valueOf(receivePositions.size()));
        return m;
    }

    // ---- PatternMappingStore ----

    private void readPatternMappings(List<Map<String, Object>> out) {
        if (clsPatternMappingStore == null) {
            return;
        }
        try {
            Object target = StoragePlusModProbe.resolveSingleton(clsPatternMappingStore);
            if (target == null) {
                target = clsPatternMappingStore;
            }
            Object raw = StoragePlusModProbe.readProp(
                target,
                new String[] { "getRecipeTypeMappings", "getMappings", "getAllMappings" },
                new String[] { "recipeTypeMappings", "mappings" });
            if (!(raw instanceof Map)) {
                return;
            }
            Map<?, ?> map = (Map<?, ?>) raw;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (out.size() >= MAX_MAPPINGS) break;
                if (e.getKey() == null) continue;
                String recipeType = String.valueOf(e.getKey());
                List<String> providers = new ArrayList<String>();
                Object val = e.getValue();
                if (val instanceof Collection) {
                    for (Object p : (Collection<?>) val) {
                        if (p != null) {
                            String ps = StoragePlusModProbe.stripColor(String.valueOf(p));
                            if (!ps.isEmpty()) providers.add(ps);
                        }
                    }
                } else if (val != null && val.getClass().isArray()) {
                    int len = Math.min(32, Array.getLength(val));
                    for (int i = 0; i < len; i++) {
                        Object p = Array.get(val, i);
                        if (p != null) {
                            String ps = StoragePlusModProbe.stripColor(String.valueOf(p));
                            if (!ps.isEmpty()) providers.add(ps);
                        }
                    }
                } else if (val != null) {
                    String ps = StoragePlusModProbe.stripColor(String.valueOf(val));
                    if (!ps.isEmpty()) providers.add(ps);
                }

                String providerName = providers.isEmpty() ? "" : joinStrings(providers, ", ");
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("recipeType", recipeType);
                row.put("providerName", providerName);
                row.put("providers", providers);
                out.add(row);
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] PatternMappingStore read failed: {}", t.getMessage());
            }
        }
    }

    // ---- AE2thing TileWirelessDistributor ----

    private int[] scanWirelessDistributors(List<Map<String, Object>> out) {
        MinecraftServer server = StoragePlusModProbe.getServerSafe();
        if (server == null || server.worldServers == null) {
            return new int[] { 0, 0 };
        }
        int scanned = 0;
        boolean truncated = false;
        WorldServer[] worlds = server.worldServers;
        outer:
        for (int wi = 0; wi < worlds.length; wi++) {
            WorldServer ws = worlds[wi];
            if (ws == null || ws.loadedTileEntityList == null) {
                continue;
            }
            int dim = ws.provider != null ? ws.provider.dimensionId : 0;
            List<Object> snapshot = new ArrayList<Object>(ws.loadedTileEntityList);
            for (int i = 0; i < snapshot.size(); i++) {
                if (scanned >= MAX_SCAN_TES) {
                    truncated = true;
                    break outer;
                }
                scanned++;
                Object obj = snapshot.get(i);
                if (!(obj instanceof TileEntity)) {
                    continue;
                }
                TileEntity te = (TileEntity) obj;
                if (te.isInvalid() || !isWirelessDistributor(te)) {
                    continue;
                }
                if (out.size() >= MAX_DISTRIBUTORS) {
                    truncated = true;
                    break outer;
                }
                Map<String, Object> entry = readWirelessDistributor(dim, te);
                if (entry != null) {
                    out.add(entry);
                }
            }
        }
        return new int[] { scanned, truncated ? 1 : 0 };
    }

    private boolean isWirelessDistributor(TileEntity te) {
        if (clsWirelessDistributor != null && clsWirelessDistributor.isInstance(te)) {
            return true;
        }
        return StoragePlusModProbe.isClassOrSuperName(te.getClass(), AE2THING_PKG, "TileWirelessDistributor")
            || StoragePlusModProbe.isClassOrSuperName(te.getClass(), AE2THING_PKG, "TileEntityWirelessDistributor");
    }

    private static Map<String, Object> readWirelessDistributor(int dim, TileEntity te) {
        try {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("dim", Integer.valueOf(dim));
            m.put("x", Integer.valueOf(te.xCoord));
            m.put("y", Integer.valueOf(te.yCoord));
            m.put("z", Integer.valueOf(te.zCoord));

            Object proxy = StoragePlusModProbe.invokeNoArg(te, "getProxy");
            Object node = proxy != null ? StoragePlusModProbe.invokeNoArg(proxy, "getNode") : null;

            Object usedObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getUsedChannels", "getChannelsUsed" },
                new String[] { "usedChannels", "channelsUsed" });
            if (usedObj == null && node != null) {
                usedObj = StoragePlusModProbe.invokeNoArg(node, "getUsedChannels");
            }
            int usedChannels = Math.max(0, StoragePlusModProbe.asInt(usedObj, 0));

            Object maxObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getMaxChannels", "getChannelCapacity" },
                new String[] { "maxChannels", "channelCapacity" });
            int maxChannels = Math.max(0, StoragePlusModProbe.asInt(maxObj, 32));

            Object radiusObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getRadius", "getRange", "getScanRadius" },
                new String[] { "radius", "range", "scanRadius" });
            double radius = Math.max(0.0D, StoragePlusModProbe.asDouble(radiusObj, 0.0D));

            Object poweredObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "isPowered" },
                new String[] { "powered", "isPowered" });
            if (poweredObj == null && proxy != null) {
                poweredObj = StoragePlusModProbe.invokeNoArg(proxy, "isPowered");
            }
            boolean powered = StoragePlusModProbe.asBool(poweredObj, false);

            Object activeObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "isActive" },
                new String[] { "active", "isActive" });
            if (activeObj == null && proxy != null) {
                activeObj = StoragePlusModProbe.invokeNoArg(proxy, "isActive");
            }
            boolean active = StoragePlusModProbe.asBool(activeObj, false);

            Object scanningObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "isScanning", "isSearching" },
                new String[] { "scanning", "isScanning" });
            boolean scanning = StoragePlusModProbe.asBool(scanningObj, false);

            Object linksObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getLinkCount", "getLinks", "getConnectedNodes", "getTargets", "getConnections" },
                new String[] { "linkCount", "links", "connectedNodes", "targets", "connections" });
            int linkCount = StoragePlusModProbe.sizeOf(linksObj);

            m.put("usedChannels", Integer.valueOf(usedChannels));
            m.put("maxChannels", Integer.valueOf(maxChannels));
            m.put("radius", Double.valueOf(radius));
            m.put("powered", Boolean.valueOf(powered));
            m.put("active", Boolean.valueOf(active));
            m.put("scanning", Boolean.valueOf(scanning));
            m.put("linkCount", Integer.valueOf(linkCount));
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- AE2thing CraftingDebugHelper ----

    private void readCraftingDebugHistory(List<Map<String, Object>> out) {
        if (clsCraftingDebugHelper == null) {
            return;
        }
        try {
            Object target = StoragePlusModProbe.resolveSingleton(clsCraftingDebugHelper);
            if (target == null) {
                target = clsCraftingDebugHelper;
            }
            Object histObj = StoragePlusModProbe.readProp(
                target,
                new String[] { "getHistory", "getRecords", "getEntries" },
                new String[] { "history", "records", "entries" });
            List<Object> rawList = new ArrayList<Object>();
            if (histObj instanceof Collection) {
                rawList.addAll((Collection<?>) histObj);
            } else if (histObj != null && histObj.getClass().isArray()) {
                int len = Array.getLength(histObj);
                for (int i = 0; i < len; i++) {
                    rawList.add(Array.get(histObj, i));
                }
            }
            Collections.reverse(rawList); // newest first
            for (int i = 0; i < rawList.size() && out.size() < MAX_DEBUG_HISTORY; i++) {
                Object entry = rawList.get(i);
                if (entry == null) continue;
                out.add(extractDebugEntry(entry));
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] CraftingDebugHelper read failed: {}", t.getMessage());
            }
        }
    }

    private static Map<String, Object> extractDebugEntry(Object entry) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (entry instanceof CharSequence) {
            m.put("timestamp", Long.valueOf(0L));
            m.put("player", "");
            m.put("item", "");
            m.put("amount", Long.valueOf(0L));
            m.put("cpuName", "");
            m.put("elapsedMs", Long.valueOf(0L));
            m.put("status", "info");
            m.put("summary", StoragePlusModProbe.stripColor(entry.toString()));
            return m;
        }

        long ts = StoragePlusModProbe.asLong(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getTimestamp", "getTime", "getStartTime", "getCreatedAt" },
                new String[] { "timestamp", "time", "startTime", "createdAt" }),
            0L);
        String player = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getPlayer", "getPlayerName", "getActor" },
                new String[] { "player", "playerName", "actor" }),
            "");
        String item = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getItemName", "getOutputName", "getItem", "getTarget" },
                new String[] { "itemName", "outputName", "item", "target" }),
            "");
        long amount = StoragePlusModProbe.asLong(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getAmount", "getCount", "getQuantity" },
                new String[] { "amount", "count", "quantity" }),
            0L);
        String cpuName = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getCpuName", "getCpu" },
                new String[] { "cpuName", "cpu" }),
            "");
        long elapsedMs = StoragePlusModProbe.asLong(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getElapsedMs", "getDurationMs", "getElapsed", "getDuration" },
                new String[] { "elapsedMs", "durationMs", "elapsed", "duration" }),
            0L);
        String status = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getStatus", "getState", "getResult" },
                new String[] { "status", "state", "result" }),
            "logged");
        String summary = StoragePlusModProbe.asString(
            StoragePlusModProbe.readProp(
                entry,
                new String[] { "getMessage", "getSummary", "getDetail" },
                new String[] { "message", "summary", "detail" }),
            StoragePlusModProbe.stripColor(String.valueOf(entry)));

        m.put("timestamp", Long.valueOf(ts));
        m.put("player", player);
        m.put("item", item);
        m.put("amount", Long.valueOf(amount));
        m.put("cpuName", cpuName);
        m.put("elapsedMs", Long.valueOf(elapsedMs));
        m.put("status", status);
        m.put("summary", summary);
        return m;
    }

    private static String joinStrings(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}
