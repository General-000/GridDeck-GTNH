package com.general000.griddeck.ext.gtnl.bridge;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorRow;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.PauseActionResult;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamTeamBalance;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarBranchSummary;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarUpgradeEntry;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeFrequencyRow;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeSnapshot;
import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure-Java reflection bridge for GTNotLeisure ({@code sciencenotleisure-0.2.7.jar}).
 * <p>
 * Invariants:
 * <ul>
 *   <li>Zero compile-time {@code com.science.gtnl.*}, {@code gregtech.*}, or {@code appeng.*} imports.</li>
 *   <li>Graceful fallback when GTNL classes are absent (vanilla GTNH 2.9.0 / unit tests).</li>
 *   <li>All world/server data reads are designed for fast bounded main-thread execution.</li>
 * </ul>
 */
public final class GtnlReflectBridge implements GtnlBridge {

    public static final String GTNL_MOD_ID = "sciencenotleisure";
    private static final int MAX_ENERGY_ROWS = 256;
    private static final int MAX_FREQUENCIES = 1024;
    private static final int MAX_UPGRADES = 512;

    private static final String CLS_STEAM_MGR = "com.science.gtnl.common.steam.SteamWirelessNetworkManager";
    private static final String CLS_FREQ_DATA = "com.science.gtnl.common.wireless.WirelessFrequencyWorldSavedData";
    private static final String CLS_CHANNEL_MGR = "com.science.gtnl.common.wireless.WirelessChannelManager";
    private static final String CLS_CLUSTER_MGR = "com.science.gtnl.common.wireless.WirelessClusterManager";
    private static final String CLS_ENERGY_COLLECTOR = "com.science.gtnl.common.machine.monitor.EnergyMonitorCollector";
    private static final String CLS_STELLAR_MGR = "com.science.gtnl.common.stellar.StellarIrisUpgradeManager";
    private static final String CLS_STELLAR_DATA = "com.science.gtnl.common.stellar.StellarIrisWorldSavedData";

    private static final BigInteger MAX_LONG_BI = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger MIN_LONG_BI = BigInteger.valueOf(Long.MIN_VALUE);

    private static final Comparator<SteamTeamBalance> STEAM_SORT = new Comparator<SteamTeamBalance>() {
        @Override
        public int compare(SteamTeamBalance a, SteamTeamBalance b) {
            BigInteger sa = parseBigInt(a.steam);
            BigInteger sb = parseBigInt(b.steam);
            int cmp = sb.compareTo(sa);
            if (cmp != 0) {
                return cmp;
            }
            return safeStr(a.teamName).compareToIgnoreCase(safeStr(b.teamName));
        }
    };

    private static final Comparator<WirelessMeFrequencyRow> WIRELESS_ME_SORT = new Comparator<WirelessMeFrequencyRow>() {
        @Override
        public int compare(WirelessMeFrequencyRow a, WirelessMeFrequencyRow b) {
            if (a.missing != b.missing) {
                return Integer.compare(b.missing, a.missing);
            }
            if (a.paused != b.paused) {
                return a.paused ? -1 : 1;
            }
            if (a.entrances != b.entrances) {
                return Integer.compare(b.entrances, a.entrances);
            }
            return safeStr(a.freq).compareToIgnoreCase(safeStr(b.freq));
        }
    };

    private static final Comparator<EnergyMonitorRow> ENERGY_ROW_SORT = new Comparator<EnergyMonitorRow>() {
        @Override
        public int compare(EnergyMonitorRow a, EnergyMonitorRow b) {
            BigInteger ea = parseBigInt(a.eutStr).abs();
            BigInteger eb = parseBigInt(b.eutStr).abs();
            int cmp = eb.compareTo(ea);
            if (cmp != 0) {
                return cmp;
            }
            return safeStr(a.name).compareToIgnoreCase(safeStr(b.name));
        }
    };

    private static final class RawFreqEntry {
        Object rawKey;
        String freqStr;
        String groupName = "";
        String clusterTitle = "";
        int entrancesFallback;
        Object statsFallback;
        Object freqDataObj;
    }

    private final Logger log;

    // Subsystem 1: Global Wireless Steam
    private final Class<?> clsSteamMgr;
    private final Field fGlobalSteam;
    private final Method mGetUserSteam;
    private final boolean steamAvailable;

    // Subsystem 2: Global Wireless ME
    private final Class<?> clsFreqData;
    private final Class<?> clsChannelMgr;
    private final Method mChannelEntrances;
    private final Method mChannelEntranceCount;
    private final Method mChannelEntranceLimit;
    private final Class<?> clsClusterMgr;
    private final Method mClusterLinks;
    private final Method mClusterSummary;
    private final Method mClusterSetPaused3;
    private final Method mClusterSetPaused2;
    private final Field fClusterStatistics;
    private final boolean wirelessMeAvailable;

    // Subsystem 3: GTNL Energy Monitor Collector
    private final Class<?> clsEnergyCollector;
    private final Method mEnergyCollect1;
    private final Method mEnergyCollect2;
    private final boolean energyMonitorAvailable;

    // Subsystem 4: Stellar Iris Upgrade Tree
    private final Class<?> clsStellarMgr;
    private final Method mStellarGetSnapshot2;
    private final Method mStellarGetSnapshot1;
    private final Class<?> clsStellarData;
    private final boolean stellarAvailable;

    private final String detectedVersion;
    private final boolean modLoaded;

    public GtnlReflectBridge(Logger log) {
        this.log = log;
        this.modLoaded = detectModLoaded();
        this.detectedVersion = detectGtnlVersion();

        // 1. Steam
        this.clsSteamMgr = loadClass(CLS_STEAM_MGR);
        this.fGlobalSteam = findField(this.clsSteamMgr, "GLOBAL_STEAM", "GlobalSteam", "globalSteam");
        Method userSteam = findMethodExact(this.clsSteamMgr, "getUserSteam", UUID.class);
        if (userSteam == null) {
            userSteam = findMethodByName(this.clsSteamMgr, "getUserSteam", 1);
        }
        this.mGetUserSteam = userSteam;
        this.steamAvailable = this.clsSteamMgr != null && (this.fGlobalSteam != null || this.mGetUserSteam != null);

        // 2. Wireless ME
        this.clsFreqData = loadClass(CLS_FREQ_DATA);
        this.clsChannelMgr = loadClass(CLS_CHANNEL_MGR);
        this.mChannelEntrances = findMethodByName(this.clsChannelMgr, "entrances", 0);
        this.mChannelEntranceCount = findMethodByName(this.clsChannelMgr, "entranceCount", 1);
        this.mChannelEntranceLimit = findMethodByName(this.clsChannelMgr, "entranceLimit", 0);

        this.clsClusterMgr = loadClass(CLS_CLUSTER_MGR);
        this.mClusterLinks = findMethodByName(this.clsClusterMgr, "links", 1);
        this.mClusterSummary = findMethodByName(this.clsClusterMgr, "summary", 1);
        this.mClusterSetPaused3 = findMethodByName(this.clsClusterMgr, "setPaused", 3);
        this.mClusterSetPaused2 = findMethodByName(this.clsClusterMgr, "setPaused", 2);
        this.fClusterStatistics = findField(this.clsClusterMgr, "STATISTICS", "statistics");

        this.wirelessMeAvailable = (this.clsChannelMgr != null || this.clsClusterMgr != null || this.clsFreqData != null)
            && (this.mChannelEntrances != null
                || this.mClusterSummary != null
                || this.fClusterStatistics != null
                || this.clsFreqData != null);

        // 3. Energy Monitor Collector
        this.clsEnergyCollector = loadClass(CLS_ENERGY_COLLECTOR);
        Method collect1 = findMethodExact(this.clsEnergyCollector, "collect", UUID.class);
        if (collect1 == null) {
            collect1 = findMethodByName(this.clsEnergyCollector, "collect", 1);
        }
        this.mEnergyCollect1 = collect1;
        this.mEnergyCollect2 = findMethodByName(this.clsEnergyCollector, "collect", 2);
        this.energyMonitorAvailable = this.clsEnergyCollector != null
            && (this.mEnergyCollect1 != null || this.mEnergyCollect2 != null);

        // 4. Stellar Iris
        this.clsStellarMgr = loadClass(CLS_STELLAR_MGR);
        Method snap2 = findMethodExact(this.clsStellarMgr, "getSnapshot", World.class, UUID.class);
        if (snap2 == null) {
            snap2 = findMethodByName(this.clsStellarMgr, "getSnapshot", 2);
        }
        this.mStellarGetSnapshot2 = snap2;
        this.mStellarGetSnapshot1 = findMethodByName(this.clsStellarMgr, "getSnapshot", 1);
        this.clsStellarData = loadClass(CLS_STELLAR_DATA);
        this.stellarAvailable = (this.clsStellarMgr != null
            && (this.mStellarGetSnapshot2 != null || this.mStellarGetSnapshot1 != null))
            || this.clsStellarData != null;

        if (this.log != null) {
            this.log.info(
                "[ext.gtnl] Reflection probe (version={}): steam={}, wirelessMe={}, energyMonitor={}, stellar={}",
                this.detectedVersion,
                Boolean.valueOf(this.steamAvailable),
                Boolean.valueOf(this.wirelessMeAvailable),
                Boolean.valueOf(this.energyMonitorAvailable),
                Boolean.valueOf(this.stellarAvailable));
        }
    }

    @Override
    public boolean isSteamAvailable() {
        return steamAvailable;
    }

    @Override
    public boolean isWirelessMeAvailable() {
        return wirelessMeAvailable;
    }

    @Override
    public boolean isEnergyMonitorAvailable() {
        return energyMonitorAvailable;
    }

    @Override
    public boolean isStellarAvailable() {
        return stellarAvailable;
    }

    @Override
    public String getHealthStatus() {
        int ok = 0;
        if (steamAvailable) ok++;
        if (wirelessMeAvailable) ok++;
        if (energyMonitorAvailable) ok++;
        if (stellarAvailable) ok++;
        if (ok == 4) {
            return "ACTIVE";
        }
        if (ok > 0) {
            return "FALLBACK";
        }
        return modLoaded ? "FAILED" : "SKIPPED";
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        if (!isAnyAvailable()) {
            return modLoaded
                ? "sciencenotleisure loaded but expected GTNL classes could not be resolved"
                : "sciencenotleisure classes not present; running graceful empty fallback";
        }
        return "GTNL reflection probe: steam=" + steamAvailable
            + ", wirelessMe=" + wirelessMeAvailable
            + ", energyMonitor=" + energyMonitorAvailable
            + ", stellar=" + stellarAvailable;
    }

    // =========================================================================
    // 1. Global Wireless Steam Network
    // =========================================================================

    @Override
    public SteamSnapshot readSteamBalances(String requestedOwner) {
        SteamSnapshot out = new SteamSnapshot();
        out.available = steamAvailable;
        if (!steamAvailable) {
            return out;
        }

        MinecraftServer server = getServerSafe();
        Map<UUID, BigInteger> rawBalances = new LinkedHashMap<UUID, BigInteger>();

        if (fGlobalSteam != null) {
            try {
                Object mapObj = readStaticOrSingletonField(clsSteamMgr, fGlobalSteam);
                if (mapObj instanceof Map) {
                    Map<?, ?> rawMap = (Map<?, ?>) mapObj;
                    for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                        UUID uid = toUuid(entry.getKey());
                        if (uid == null) {
                            continue;
                        }
                        BigInteger val = toBigInteger(entry.getValue());
                        rawBalances.put(uid, val);
                    }
                }
            } catch (Throwable t) {
                debugLog("Failed to read GLOBAL_STEAM: " + t.getMessage());
            }
        }

        // Supplement with getUserSteam(UUID) for requested owner or online players if map absent/incomplete
        if (mGetUserSteam != null) {
            if (notBlank(requestedOwner)) {
                UUID reqUuid = resolveUuidForName(server, requestedOwner.trim());
                if (reqUuid != null && !rawBalances.containsKey(reqUuid)) {
                    BigInteger val = invokeGetUserSteam(reqUuid);
                    if (val != null) {
                        rawBalances.put(reqUuid, val);
                    }
                }
            }
            if (rawBalances.isEmpty() && server != null && server.getConfigurationManager() != null) {
                List<EntityPlayerMP> online = getOnlinePlayers(server);
                for (int i = 0; i < online.size(); i++) {
                    EntityPlayerMP p = online.get(i);
                    if (p != null && p.getUniqueID() != null && !rawBalances.containsKey(p.getUniqueID())) {
                        BigInteger val = invokeGetUserSteam(p.getUniqueID());
                        if (val != null) {
                            rawBalances.put(p.getUniqueID(), val);
                        }
                    }
                }
            }
        }

        BigInteger total = BigInteger.ZERO;
        SteamTeamBalance matchedOwner = null;
        String reqTrim = notBlank(requestedOwner) ? requestedOwner.trim() : null;
        UUID reqUuid = reqTrim != null ? resolveUuidForName(server, reqTrim) : null;

        for (Map.Entry<UUID, BigInteger> e : rawBalances.entrySet()) {
            UUID uid = e.getKey();
            BigInteger amount = e.getValue() != null ? e.getValue() : BigInteger.ZERO;
            String name = resolveNameForUuid(server, uid);
            SteamTeamBalance bal = new SteamTeamBalance(uid.toString(), name, amount.toString());
            out.teams.add(bal);
            total = total.add(amount);

            if (matchedOwner == null && reqTrim != null) {
                if ((reqUuid != null && reqUuid.equals(uid))
                    || reqTrim.equalsIgnoreCase(name)
                    || reqTrim.equalsIgnoreCase(uid.toString())) {
                    matchedOwner = bal;
                }
            }
        }

        Collections.sort(out.teams, STEAM_SORT);
        out.totalSteam = total.toString();

        if (matchedOwner != null) {
            out.primaryTeamId = matchedOwner.teamId;
            out.primaryTeamName = matchedOwner.teamName;
            out.primarySteam = matchedOwner.steam;
        } else if (!out.teams.isEmpty()) {
            SteamTeamBalance top = out.teams.get(0);
            out.primaryTeamId = top.teamId;
            out.primaryTeamName = top.teamName;
            out.primarySteam = top.steam;
        }
        return out;
    }

    private BigInteger invokeGetUserSteam(UUID uuid) {
        if (uuid == null || mGetUserSteam == null) {
            return null;
        }
        try {
            Object val = invokeStaticOrSingleton(clsSteamMgr, mGetUserSteam, uuid);
            return val != null ? toBigInteger(val) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // =========================================================================
    // 2. Global Wireless ME Network & Pause Control
    // =========================================================================

    @Override
    public WirelessMeSnapshot readWirelessMe() {
        WirelessMeSnapshot out = new WirelessMeSnapshot();
        out.available = wirelessMeAvailable;
        out.entranceLimit = WirelessMeSnapshot.DEFAULT_ENTRANCE_LIMIT;
        if (!wirelessMeAvailable) {
            return out;
        }

        // Entrance limit
        if (mChannelEntranceLimit != null) {
            try {
                Object lim = invokeStaticOrSingleton(clsChannelMgr, mChannelEntranceLimit);
                int v = toInt(lim, WirelessMeSnapshot.DEFAULT_ENTRANCE_LIMIT);
                if (v > 0) {
                    out.entranceLimit = v;
                }
            } catch (Throwable t) {
                debugLog("Failed to read entranceLimit(): " + t.getMessage());
            }
        }

        Map<String, RawFreqEntry> freqMap = collectWirelessMeFrequencies();

        int totalEntrances = 0;
        int totalOnline = 0;
        int totalMissing = 0;
        int pausedCount = 0;

        for (RawFreqEntry raw : freqMap.values()) {
            if (out.frequencies.size() >= MAX_FREQUENCIES) {
                break;
            }
            WirelessMeFrequencyRow row = buildFrequencyRow(raw);
            out.frequencies.add(row);
            totalEntrances += Math.max(0, row.entrances);
            totalOnline += Math.max(0, row.online);
            totalMissing += Math.max(0, row.missing);
            if (row.paused) {
                pausedCount++;
            }
        }

        Collections.sort(out.frequencies, WIRELESS_ME_SORT);
        out.totalEntrances = totalEntrances;
        out.totalFrequencies = out.frequencies.size();
        out.totalOnline = totalOnline;
        out.totalMissing = totalMissing;
        out.pausedCount = pausedCount;
        return out;
    }

    @Override
    public PauseActionResult setWirelessMePaused(String frequency, boolean paused) {
        String freqClean = frequency != null ? frequency.trim() : "";
        if (freqClean.isEmpty()) {
            return PauseActionResult.error("invalid_frequency", "", paused, "无线 ME 频率标识不能为空");
        }
        if (!wirelessMeAvailable) {
            return PauseActionResult.error("gtnl_unavailable", freqClean, paused, "未检测到 GTNL 无线 ME 管理模块");
        }

        Map<String, RawFreqEntry> freqMap = collectWirelessMeFrequencies();
        RawFreqEntry matched = findRawFreq(freqMap, freqClean);
        if (matched == null && !freqMap.isEmpty()) {
            return PauseActionResult.error("cluster_not_found", freqClean, paused, "未找到频率为 " + freqClean + " 的无线 ME 集群");
        }

        Object rawKey = matched != null ? matched.rawKey : freqClean;
        String effectiveFreq = matched != null ? matched.freqStr : freqClean;

        // Path A: WirelessClusterManager.setPaused(freq, view, boolean)
        if (mClusterSetPaused3 != null) {
            Class<?>[] params = mClusterSetPaused3.getParameterTypes();
            Object freqArg = coerceFreqArg(rawKey, effectiveFreq, params[0]);
            if (freqArg != null) {
                Object viewArg = resolveClusterViewArg(rawKey, effectiveFreq, matched, params[1]);
                try {
                    Object res = invokeStaticOrSingleton(
                        clsClusterMgr, mClusterSetPaused3, freqArg, viewArg, Boolean.valueOf(paused));
                    if (res instanceof Boolean && !((Boolean) res).booleanValue()) {
                        return PauseActionResult.error("cluster_not_found", effectiveFreq, paused, "目标无线 ME 集群拒绝变更暂停状态");
                    }
                    return PauseActionResult.ok(effectiveFreq, paused, paused ? "无线 ME 集群已暂停" : "无线 ME 集群已恢复");
                } catch (Throwable t) {
                    debugLog("setPaused(3) failed for " + effectiveFreq + ": " + t.getMessage());
                }
            }
        }

        // Path B: WirelessClusterManager.setPaused(freq, boolean)
        if (mClusterSetPaused2 != null) {
            Class<?>[] params = mClusterSetPaused2.getParameterTypes();
            Object freqArg = coerceFreqArg(rawKey, effectiveFreq, params[0]);
            if (freqArg != null) {
                try {
                    Object res = invokeStaticOrSingleton(
                        clsClusterMgr, mClusterSetPaused2, freqArg, Boolean.valueOf(paused));
                    if (res instanceof Boolean && !((Boolean) res).booleanValue()) {
                        return PauseActionResult.error("cluster_not_found", effectiveFreq, paused, "目标无线 ME 集群拒绝变更暂停状态");
                    }
                    return PauseActionResult.ok(effectiveFreq, paused, paused ? "无线 ME 集群已暂停" : "无线 ME 集群已恢复");
                } catch (Throwable t) {
                    debugLog("setPaused(2) failed for " + effectiveFreq + ": " + t.getMessage());
                }
            }
        }

        // Path C: Fallback direct setter on summary/cluster object if exposed
        if (matched != null && mClusterSummary != null) {
            Object summaryObj = invokeClusterSingleArg(mClusterSummary, rawKey, effectiveFreq);
            if (summaryObj != null) {
                Method mDirect = findMethodByName(summaryObj.getClass(), "setPaused", 1);
                if (mDirect != null) {
                    try {
                        mDirect.invoke(summaryObj, Boolean.valueOf(paused));
                        return PauseActionResult.ok(effectiveFreq, paused, paused ? "无线 ME 集群已暂停" : "无线 ME 集群已恢复");
                    } catch (Throwable t) {
                        debugLog("direct summary.setPaused failed: " + t.getMessage());
                    }
                }
            }
        }

        return PauseActionResult.error("pause_unsupported", effectiveFreq, paused, "当前 GTNL 版本未暴露可调用的集群暂停接口");
    }

    private Map<String, RawFreqEntry> collectWirelessMeFrequencies() {
        Map<String, RawFreqEntry> result = new LinkedHashMap<String, RawFreqEntry>();

        // Source 1: WirelessFrequencyWorldSavedData (frequency metadata & group names)
        if (clsFreqData != null) {
            Object savedData = loadWorldSavedData(clsFreqData, "gtnl_wireless_frequency", "WirelessFrequencyWorldSavedData");
            if (savedData != null) {
                extractFrequenciesFromSavedData(savedData, result);
            }
        }

        // Source 2: WirelessChannelManager.entrances()
        if (mChannelEntrances != null) {
            try {
                Object entrancesObj = invokeStaticOrSingleton(clsChannelMgr, mChannelEntrances);
                extractFrequenciesFromEntrances(entrancesObj, result);
            } catch (Throwable t) {
                debugLog("Failed to read WirelessChannelManager.entrances(): " + t.getMessage());
            }
        }

        // Source 3: WirelessClusterManager.STATISTICS
        if (fClusterStatistics != null) {
            try {
                Object statsObj = readStaticOrSingletonField(clsClusterMgr, fClusterStatistics);
                extractFrequenciesFromStatistics(statsObj, result);
            } catch (Throwable t) {
                debugLog("Failed to read WirelessClusterManager.STATISTICS: " + t.getMessage());
            }
        }

        return result;
    }

    private void extractFrequenciesFromSavedData(Object savedData, Map<String, RawFreqEntry> out) {
        Object container = readProp(savedData, "frequencies", "groups", "entries", "all", "map", "data", "frequencyMap");
        if (container == null) {
            container = findFirstMapOrCollectionField(savedData);
        }
        if (container instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) container;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                Object key = e.getKey();
                Object val = e.getValue();
                if (key == null) continue;
                RawFreqEntry r = getOrCreateFreq(out, key);
                r.freqDataObj = val;
                if (val != null) {
                    String g = firstNonBlank(
                        readStrProp(val, "groupName", "group", "ownerName", "teamName", "label"),
                        val instanceof String ? (String) val : "");
                    if (notBlank(g)) r.groupName = g;
                    String title = readStrProp(val, "clusterTitle", "title", "displayName", "name");
                    if (notBlank(title)) r.clusterTitle = title;
                }
            }
        } else if (container instanceof Iterable) {
            for (Object item : (Iterable<?>) container) {
                if (item == null) continue;
                Object fk = readProp(item, "freq", "frequency", "channel", "id", "key");
                if (fk == null) continue;
                RawFreqEntry r = getOrCreateFreq(out, fk);
                r.freqDataObj = item;
                String g = readStrProp(item, "groupName", "group", "ownerName", "teamName", "label");
                if (notBlank(g)) r.groupName = g;
                String title = readStrProp(item, "clusterTitle", "title", "displayName", "name");
                if (notBlank(title)) r.clusterTitle = title;
            }
        }
    }

    private void extractFrequenciesFromEntrances(Object entrancesObj, Map<String, RawFreqEntry> out) {
        if (entrancesObj == null) {
            return;
        }
        if (entrancesObj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) entrancesObj;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                Object key = e.getKey();
                Object val = e.getValue();
                if (key == null) continue;
                // Map could be Map<Freq, Collection<Entrance>> or Map<Freq, Integer> or Map<EntranceId, Entrance>
                Object nestedFreq = val != null && !(val instanceof Collection) && !(val instanceof Number)
                    ? readProp(val, "freq", "frequency", "channel")
                    : null;
                if (nestedFreq != null) {
                    RawFreqEntry r = getOrCreateFreq(out, nestedFreq);
                    r.entrancesFallback++;
                    String g = readStrProp(val, "groupName", "group", "ownerName");
                    if (notBlank(g) && !notBlank(r.groupName)) r.groupName = g;
                } else {
                    RawFreqEntry r = getOrCreateFreq(out, key);
                    if (val instanceof Collection) {
                        r.entrancesFallback = Math.max(r.entrancesFallback, ((Collection<?>) val).size());
                    } else if (val instanceof Number) {
                        r.entrancesFallback = Math.max(r.entrancesFallback, ((Number) val).intValue());
                    } else if (val != null) {
                        r.entrancesFallback = Math.max(r.entrancesFallback, 1);
                    }
                }
            }
        } else if (entrancesObj instanceof Iterable) {
            for (Object item : (Iterable<?>) entrancesObj) {
                if (item == null) continue;
                Object fk = readProp(item, "freq", "frequency", "channel", "frequencyKey", "id");
                if (fk == null) {
                    fk = item;
                }
                RawFreqEntry r = getOrCreateFreq(out, fk);
                r.entrancesFallback++;
                if (fk != item) {
                    String g = readStrProp(item, "groupName", "group", "ownerName");
                    if (notBlank(g) && !notBlank(r.groupName)) r.groupName = g;
                    String title = readStrProp(item, "clusterTitle", "title", "name");
                    if (notBlank(title) && !notBlank(r.clusterTitle)) r.clusterTitle = title;
                }
            }
        }
    }

    private void extractFrequenciesFromStatistics(Object statsObj, Map<String, RawFreqEntry> out) {
        if (statsObj == null) {
            return;
        }
        Map<?, ?> statsMap = null;
        if (statsObj instanceof Map) {
            statsMap = (Map<?, ?>) statsObj;
        } else {
            Object inner = readProp(statsObj, "clusters", "frequencies", "entries", "map", "all", "stats");
            if (inner instanceof Map) {
                statsMap = (Map<?, ?>) inner;
            } else {
                Object found = findFirstMapOrCollectionField(statsObj);
                if (found instanceof Map) {
                    statsMap = (Map<?, ?>) found;
                }
            }
        }
        if (statsMap != null) {
            for (Map.Entry<?, ?> e : statsMap.entrySet()) {
                if (e.getKey() == null) continue;
                RawFreqEntry r = getOrCreateFreq(out, e.getKey());
                r.statsFallback = e.getValue();
            }
        }
    }

    private WirelessMeFrequencyRow buildFrequencyRow(RawFreqEntry raw) {
        WirelessMeFrequencyRow row = new WirelessMeFrequencyRow();
        row.freq = raw.freqStr;
        row.groupName = raw.groupName;
        row.clusterTitle = raw.clusterTitle;
        row.entrances = raw.entrancesFallback;

        // 1. Exact entrance count via WirelessChannelManager.entranceCount(freq)
        if (mChannelEntranceCount != null) {
            Class<?>[] params = mChannelEntranceCount.getParameterTypes();
            Object freqArg = coerceFreqArg(raw.rawKey, raw.freqStr, params[0]);
            if (freqArg != null) {
                try {
                    Object cnt = invokeStaticOrSingleton(clsChannelMgr, mChannelEntranceCount, freqArg);
                    int parsed = toInt(cnt, -1);
                    if (parsed >= 0) {
                        row.entrances = parsed;
                    }
                } catch (Throwable ignored) {}
            }
        }

        // 2. Cluster summary via WirelessClusterManager.summary(freq)
        Object summaryObj = mClusterSummary != null
            ? invokeClusterSingleArg(mClusterSummary, raw.rawKey, raw.freqStr)
            : null;

        // 3. Links via WirelessClusterManager.links(freq)
        Object linksObj = mClusterLinks != null
            ? invokeClusterSingleArg(mClusterLinks, raw.rawKey, raw.freqStr)
            : null;

        Object primary = summaryObj != null ? summaryObj : raw.statsFallback;
        Object secondary = summaryObj != null ? raw.statsFallback : raw.freqDataObj;

        row.groupName = firstNonBlank(
            row.groupName,
            readStrProp(primary, "groupName", "group", "ownerName", "teamName"),
            readStrProp(secondary, "groupName", "group", "ownerName", "teamName"));
        row.clusterTitle = firstNonBlank(
            readStrProp(primary, "clusterTitle", "title", "displayName", "clusterName", "name"),
            row.clusterTitle,
            readStrProp(secondary, "clusterTitle", "title", "displayName", "name"),
            row.freq);

        int linksSize = countElements(linksObj);
        row.nodes = firstNonNegInt(
            readIntProp(primary, "nodes", "nodeCount", "totalNodes", "linkCount", "links"),
            readIntProp(secondary, "nodes", "nodeCount", "totalNodes", "linkCount"),
            linksSize);
        row.devices = firstNonNegInt(
            readIntProp(primary, "devices", "deviceCount", "totalDevices", "machineCount"),
            readIntProp(secondary, "devices", "deviceCount", "totalDevices"),
            row.nodes);
        row.online = firstNonNegInt(
            readIntProp(primary, "online", "onlineCount", "active", "activeCount", "connected"),
            readIntProp(secondary, "online", "onlineCount", "active"),
            0);
        row.missing = firstNonNegInt(
            readIntProp(primary, "missing", "missingCount", "offline", "offlineCount", "unloaded"),
            readIntProp(secondary, "missing", "missingCount", "offline"),
            0);

        Boolean pausedObj = readBoolProp(primary, "paused", "isPaused", "suspended");
        if (pausedObj == null) {
            pausedObj = readBoolProp(secondary, "paused", "isPaused", "suspended");
        }
        row.paused = pausedObj != null && pausedObj.booleanValue();

        Boolean stableObj = readBoolProp(primary, "stable", "isStable", "healthy");
        if (stableObj == null) {
            stableObj = readBoolProp(secondary, "stable", "isStable", "healthy");
        }
        row.stable = stableObj != null ? stableObj.booleanValue() : (row.missing == 0 && !row.paused);

        if (row.entrances == 0 && row.nodes > 0) {
            int sumEntrances = readIntProp(primary, "entrances", "entranceCount");
            if (sumEntrances > 0) {
                row.entrances = sumEntrances;
            }
        }

        return row;
    }

    private Object invokeClusterSingleArg(Method method, Object rawKey, String freqStr) {
        if (method == null) {
            return null;
        }
        Class<?>[] params = method.getParameterTypes();
        if (params.length != 1) {
            return null;
        }
        Object freqArg = coerceFreqArg(rawKey, freqStr, params[0]);
        if (freqArg == null) {
            return null;
        }
        try {
            return invokeStaticOrSingleton(clsClusterMgr, method, freqArg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object resolveClusterViewArg(Object rawKey, String freqStr, RawFreqEntry matched, Class<?> viewType) {
        if (viewType == null) {
            return null;
        }
        if (mClusterSummary != null) {
            Object summary = invokeClusterSingleArg(mClusterSummary, rawKey, freqStr);
            if (summary != null && viewType.isInstance(summary)) {
                return summary;
            }
            if (summary != null) {
                Object nested = readProp(summary, "view", "clusterView", "cluster", "target");
                if (nested != null && viewType.isInstance(nested)) {
                    return nested;
                }
            }
        }
        if (mClusterLinks != null) {
            Object links = invokeClusterSingleArg(mClusterLinks, rawKey, freqStr);
            if (links != null && viewType.isInstance(links)) {
                return links;
            }
            if (links instanceof Iterable) {
                for (Object item : (Iterable<?>) links) {
                    if (item != null && viewType.isInstance(item)) {
                        return item;
                    }
                    if (item != null) {
                        Object nested = readProp(item, "view", "clusterView");
                        if (nested != null && viewType.isInstance(nested)) {
                            return nested;
                        }
                    }
                }
            }
        }
        if (matched != null) {
            if (matched.statsFallback != null && viewType.isInstance(matched.statsFallback)) {
                return matched.statsFallback;
            }
            if (matched.freqDataObj != null && viewType.isInstance(matched.freqDataObj)) {
                return matched.freqDataObj;
            }
        }
        if (viewType.isEnum()) {
            Object[] constants = viewType.getEnumConstants();
            if (constants != null && constants.length > 0) {
                for (int i = 0; i < constants.length; i++) {
                    String n = String.valueOf(constants[i]).toUpperCase(Locale.ROOT);
                    if ("ALL".equals(n) || "CLUSTER".equals(n) || "DEFAULT".equals(n) || "GLOBAL".equals(n)) {
                        return constants[i];
                    }
                }
                return constants[0];
            }
        }
        if (viewType == String.class) {
            return matched != null ? safeStr(matched.clusterTitle) : "";
        }
        return null;
    }

    // =========================================================================
    // 3. GTNL Energy Monitor Collector
    // =========================================================================

    @Override
    public EnergyMonitorSnapshot readEnergyMonitor(String requestedOwner) {
        EnergyMonitorSnapshot out = new EnergyMonitorSnapshot();
        out.available = energyMonitorAvailable;
        if (!energyMonitorAvailable) {
            return out;
        }

        MinecraftServer server = getServerSafe();
        UUID targetUuid = resolveTargetUuid(server, requestedOwner);
        if (targetUuid == null) {
            return out;
        }
        out.ownerUuid = targetUuid.toString();
        out.owner = resolveNameForUuid(server, targetUuid);

        Object rawSnap = invokeEnergyCollect(targetUuid, getOverworldSafe(server));
        if (rawSnap == null) {
            return out;
        }

        out.wiredStored = toBigIntStr(readProp(rawSnap, "wiredStored", "localStored", "lscStored", "storedWired"));
        out.wiredCapacity = toBigIntStr(readProp(rawSnap, "wiredCapacity", "localCapacity", "lscCapacity", "capacityWired"));
        out.wirelessStored = toBigIntStr(readProp(rawSnap, "wirelessStored", "wirelessEu", "globalStored", "storedWireless"));

        Object rowsObj = readProp(rawSnap, "rows", "entries", "machines", "devices", "items", "monitors");
        BigInteger sumWirelessEut = BigInteger.ZERO;
        BigInteger sumWiredEut = BigInteger.ZERO;

        if (rowsObj instanceof Iterable) {
            for (Object item : (Iterable<?>) rowsObj) {
                if (item == null || out.rows.size() >= MAX_ENERGY_ROWS) {
                    continue;
                }
                EnergyMonitorRow row = parseEnergyRow(item);
                out.rows.add(row);
                BigInteger rowEut = parseBigInt(row.eutStr);
                if ("wireless".equalsIgnoreCase(row.mode)) {
                    sumWirelessEut = sumWirelessEut.add(rowEut);
                } else {
                    sumWiredEut = sumWiredEut.add(rowEut);
                }
            }
        }

        // Check snapshot-level EU/t override if rows were empty or totals are directly exposed
        Object directWirelessEut = readProp(rawSnap, "totalWirelessEut", "wirelessEut", "wirelessRate", "wirelessNetEut");
        if (directWirelessEut != null && sumWirelessEut.signum() == 0) {
            sumWirelessEut = toBigInteger(directWirelessEut);
        }
        Object directWiredEut = readProp(rawSnap, "totalWiredEut", "wiredEut", "wiredRate", "wiredNetEut");
        if (directWiredEut != null && sumWiredEut.signum() == 0) {
            sumWiredEut = toBigInteger(directWiredEut);
        }

        Collections.sort(out.rows, ENERGY_ROW_SORT);
        out.totalWirelessEutStr = sumWirelessEut.toString();
        out.totalWirelessEut = clampToLong(sumWirelessEut);
        out.totalWiredEutStr = sumWiredEut.toString();
        out.totalWiredEut = clampToLong(sumWiredEut);
        return out;
    }

    private Object invokeEnergyCollect(UUID uuid, World overworld) {
        if (mEnergyCollect1 != null) {
            Class<?>[] params = mEnergyCollect1.getParameterTypes();
            if (params.length == 1) {
                Object arg = params[0] == String.class ? uuid.toString() : uuid;
                try {
                    return invokeStaticOrSingleton(clsEnergyCollector, mEnergyCollect1, arg);
                } catch (Throwable t) {
                    debugLog("EnergyMonitorCollector.collect(1) failed: " + t.getMessage());
                }
            }
        }
        if (mEnergyCollect2 != null && overworld != null) {
            Class<?>[] params = mEnergyCollect2.getParameterTypes();
            if (params.length == 2) {
                try {
                    if (World.class.isAssignableFrom(params[0])) {
                        return invokeStaticOrSingleton(clsEnergyCollector, mEnergyCollect2, overworld, uuid);
                    }
                    if (World.class.isAssignableFrom(params[1])) {
                        return invokeStaticOrSingleton(clsEnergyCollector, mEnergyCollect2, uuid, overworld);
                    }
                } catch (Throwable t) {
                    debugLog("EnergyMonitorCollector.collect(2) failed: " + t.getMessage());
                }
            }
        }
        return null;
    }

    private EnergyMonitorRow parseEnergyRow(Object item) {
        EnergyMonitorRow row = new EnergyMonitorRow();
        row.name = firstNonBlank(
            readStrProp(item, "name", "displayName", "machineName", "label", "title"),
            item.getClass().getSimpleName());

        String modeStr = readStrProp(item, "mode", "powerMode", "networkType", "type");
        if (notBlank(modeStr)) {
            row.mode = modeStr.toLowerCase(Locale.ROOT).contains("wire") && !modeStr.toLowerCase(Locale.ROOT).contains("wireless")
                ? "wired"
                : (modeStr.toLowerCase(Locale.ROOT).contains("wireless") ? "wireless" : modeStr.toLowerCase(Locale.ROOT));
        } else {
            Boolean isW = readBoolProp(item, "wireless", "isWireless", "wirelessMode");
            row.mode = (isW == null || isW.booleanValue()) ? "wireless" : "wired";
        }

        Object eutVal = readProp(item, "eut", "euPerTick", "avgEut", "netEut", "rate", "power", "energyRate", "consumption");
        BigInteger eutBi = toBigInteger(eutVal);
        row.eutStr = eutBi.toString();
        row.eut = clampToLong(eutBi);
        row.stored = toBigIntStr(readProp(item, "stored", "storedEu", "energyStored"));
        row.capacity = toBigIntStr(readProp(item, "capacity", "capacityEu", "maxEnergy"));

        Boolean activeObj = readBoolProp(item, "active", "isActive", "running", "online");
        row.active = activeObj != null ? activeObj.booleanValue() : (eutBi.signum() != 0);
        row.status = firstNonBlank(readStrProp(item, "status", "state"), row.active ? "active" : "idle");

        row.dim = readSignedIntProp(item, "dim", "dimension", "dimensionId");
        row.x = readSignedIntProp(item, "x", "posX", "xCoord");
        row.y = readSignedIntProp(item, "y", "posY", "yCoord");
        row.z = readSignedIntProp(item, "z", "posZ", "zCoord");
        return row;
    }

    // =========================================================================
    // 4. Stellar Iris Team Upgrade Tree
    // =========================================================================

    @Override
    public StellarSnapshot readStellar(String requestedOwner) {
        StellarSnapshot out = new StellarSnapshot();
        out.available = stellarAvailable;
        if (!stellarAvailable) {
            return out;
        }

        MinecraftServer server = getServerSafe();
        World overworld = getOverworldSafe(server);
        UUID targetUuid = resolveTargetUuid(server, requestedOwner);
        if (targetUuid == null) {
            return out;
        }
        out.teamId = targetUuid.toString();
        out.teamName = resolveNameForUuid(server, targetUuid);

        Object rawSnap = invokeStellarSnapshot(overworld, targetUuid);
        if (rawSnap == null && clsStellarData != null) {
            rawSnap = readStellarFromWorldSavedData(targetUuid);
        }
        if (rawSnap == null) {
            return out;
        }

        out.spendablePoints = toLong(
            readProp(rawSnap, "spendablePoints", "availablePoints", "points", "currentPoints", "remainingPoints"), 0L);
        out.lifetimePoints = toLong(
            readProp(rawSnap, "lifetimePoints", "totalPoints", "earnedPoints", "maxPoints"), out.spendablePoints);
        out.tier = Math.max(0, toInt(
            readProp(rawSnap, "tier", "currentTier", "stage", "irisTier", "level"), 0));

        int explicitUnlocked = readIntProp(rawSnap, "unlockedCount", "unlocked", "completedCount");
        int explicitTotal = readIntProp(rawSnap, "totalUpgrades", "totalCount", "maxUpgrades");

        Object upgradesObj = readProp(rawSnap, "upgrades", "nodes", "entries", "upgradeLevels", "levels", "tree");
        parseStellarUpgrades(upgradesObj, out.upgrades);

        // Compute branch summaries and reconcile unlocked/total counts
        Map<String, StellarBranchSummary> branchMap = new LinkedHashMap<String, StellarBranchSummary>();
        int countedUnlocked = 0;
        for (int i = 0; i < out.upgrades.size(); i++) {
            StellarUpgradeEntry u = out.upgrades.get(i);
            if (u.unlocked || u.level > 0) {
                countedUnlocked++;
            }
            String br = notBlank(u.branch) ? u.branch : "general";
            StellarBranchSummary bs = branchMap.get(br);
            if (bs == null) {
                bs = new StellarBranchSummary(br);
                branchMap.put(br, bs);
            }
            bs.totalCount++;
            if (u.unlocked || u.level > 0) {
                bs.unlockedCount++;
                bs.totalLevels += Math.max(0, u.level);
            }
        }
        out.branches.addAll(branchMap.values());
        out.unlockedCount = explicitUnlocked >= 0 ? explicitUnlocked : countedUnlocked;
        out.totalUpgrades = explicitTotal > 0 ? Math.max(explicitTotal, out.upgrades.size()) : out.upgrades.size();
        return out;
    }

    private Object invokeStellarSnapshot(World overworld, UUID uuid) {
        if (clsStellarMgr == null) {
            return null;
        }
        if (mStellarGetSnapshot2 != null && overworld != null) {
            Class<?>[] params = mStellarGetSnapshot2.getParameterTypes();
            if (params.length == 2) {
                try {
                    if (World.class.isAssignableFrom(params[0])) {
                        return invokeStaticOrSingleton(clsStellarMgr, mStellarGetSnapshot2, overworld, uuid);
                    }
                    if (World.class.isAssignableFrom(params[1])) {
                        return invokeStaticOrSingleton(clsStellarMgr, mStellarGetSnapshot2, uuid, overworld);
                    }
                } catch (Throwable t) {
                    debugLog("StellarIrisUpgradeManager.getSnapshot(2) failed: " + t.getMessage());
                }
            }
        }
        if (mStellarGetSnapshot1 != null) {
            Class<?>[] params = mStellarGetSnapshot1.getParameterTypes();
            if (params.length == 1) {
                Object arg = params[0] == String.class ? uuid.toString() : uuid;
                try {
                    return invokeStaticOrSingleton(clsStellarMgr, mStellarGetSnapshot1, arg);
                } catch (Throwable t) {
                    debugLog("StellarIrisUpgradeManager.getSnapshot(1) failed: " + t.getMessage());
                }
            }
        }
        return null;
    }

    private Object readStellarFromWorldSavedData(UUID uuid) {
        Object savedData = loadWorldSavedData(clsStellarData, "gtnl_stellar_iris", "StellarIrisWorldSavedData");
        if (savedData == null) {
            return null;
        }
        Method mGetTeam = findMethodByName(savedData.getClass(), "getTeamData", 1);
        if (mGetTeam == null) {
            mGetTeam = findMethodByName(savedData.getClass(), "getOrCreateTeam", 1);
        }
        if (mGetTeam == null) {
            mGetTeam = findMethodByName(savedData.getClass(), "get", 1);
        }
        if (mGetTeam != null) {
            try {
                Class<?>[] params = mGetTeam.getParameterTypes();
                Object arg = params[0] == String.class ? uuid.toString() : uuid;
                return mGetTeam.invoke(savedData, arg);
            } catch (Throwable ignored) {}
        }
        Object mapObj = findFirstMapOrCollectionField(savedData);
        if (mapObj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) mapObj;
            Object v = m.get(uuid);
            if (v == null) {
                v = m.get(uuid.toString());
            }
            return v;
        }
        return null;
    }

    private void parseStellarUpgrades(Object upgradesObj, List<StellarUpgradeEntry> out) {
        if (upgradesObj == null) {
            return;
        }
        if (upgradesObj instanceof Iterable) {
            for (Object item : (Iterable<?>) upgradesObj) {
                if (item == null || out.size() >= MAX_UPGRADES) {
                    continue;
                }
                String id = firstNonBlank(readStrProp(item, "id", "upgradeId", "key", "code"), String.valueOf(item));
                String name = firstNonBlank(readStrProp(item, "name", "displayName", "localizedName", "title"), id);
                int level = Math.max(0, toInt(readProp(item, "level", "currentLevel", "rank", "count"), 0));
                int maxLevel = Math.max(0, toInt(readProp(item, "maxLevel", "maxRank", "cap", "limit"), 0));
                String branch = firstNonBlank(readStrProp(item, "branch", "category", "tree", "path", "group"), "general");
                StellarUpgradeEntry entry = new StellarUpgradeEntry(id, name, level, maxLevel, branch);
                Boolean unlockedProp = readBoolProp(item, "unlocked", "isUnlocked");
                if (unlockedProp != null) {
                    entry.unlocked = unlockedProp.booleanValue();
                }
                out.add(entry);
            }
        } else if (upgradesObj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) upgradesObj;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (e.getKey() == null || out.size() >= MAX_UPGRADES) {
                    continue;
                }
                Object k = e.getKey();
                Object v = e.getValue();
                String id = firstNonBlank(readStrProp(k, "id", "key", "name"), String.valueOf(k));
                String name = firstNonBlank(readStrProp(k, "displayName", "localizedName", "title", "name"), id);
                String branch = firstNonBlank(
                    readStrProp(k, "branch", "category", "tree", "path", "group"),
                    v != null && !(v instanceof Number) ? readStrProp(v, "branch", "category", "tree") : "",
                    "general");
                int level = (v instanceof Number)
                    ? ((Number) v).intValue()
                    : Math.max(0, toInt(readProp(v, "level", "currentLevel", "rank"), 0));
                int maxLevel = firstNonNegInt(
                    readIntProp(k, "maxLevel", "maxRank"),
                    v != null && !(v instanceof Number) ? readIntProp(v, "maxLevel", "maxRank") : -1,
                    0);
                out.add(new StellarUpgradeEntry(id, name, level, maxLevel, branch));
            }
        }
    }

    // =========================================================================
    // Player / World / Mod Resolution Helpers
    // =========================================================================

    private static boolean detectModLoaded() {
        try {
            return Loader.isModLoaded(GTNL_MOD_ID);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String detectGtnlVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get(GTNL_MOD_ID);
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return detectModLoaded() ? "unknown" : "not_loaded";
    }

    private static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static World getOverworldSafe(MinecraftServer server) {
        try {
            WorldServer w0 = DimensionManager.getWorld(0);
            if (w0 != null) {
                return w0;
            }
        } catch (Throwable ignored) {}
        if (server != null && server.worldServers != null && server.worldServers.length > 0) {
            return server.worldServers[0];
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static List<EntityPlayerMP> getOnlinePlayers(MinecraftServer server) {
        if (server == null || server.getConfigurationManager() == null) {
            return Collections.emptyList();
        }
        List<?> raw = server.getConfigurationManager().playerEntityList;
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<EntityPlayerMP> copy = new ArrayList<EntityPlayerMP>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Object p = raw.get(i);
            if (p instanceof EntityPlayerMP) {
                copy.add((EntityPlayerMP) p);
            }
        }
        return copy;
    }

    private UUID resolveTargetUuid(MinecraftServer server, String requestedOwner) {
        if (notBlank(requestedOwner)) {
            UUID direct = resolveUuidForName(server, requestedOwner.trim());
            if (direct != null) {
                return direct;
            }
        }
        List<EntityPlayerMP> online = getOnlinePlayers(server);
        if (!online.isEmpty() && online.get(0).getUniqueID() != null) {
            return online.get(0).getUniqueID();
        }
        // Fallback: first UUID from GLOBAL_STEAM if available
        if (fGlobalSteam != null) {
            try {
                Object mapObj = readStaticOrSingletonField(clsSteamMgr, fGlobalSteam);
                if (mapObj instanceof Map) {
                    for (Object k : ((Map<?, ?>) mapObj).keySet()) {
                        UUID uid = toUuid(k);
                        if (uid != null) {
                            return uid;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static UUID resolveUuidForName(MinecraftServer server, String nameOrUuid) {
        if (!notBlank(nameOrUuid)) {
            return null;
        }
        String trimmed = nameOrUuid.trim();
        UUID direct = toUuid(trimmed);
        if (direct != null) {
            return direct;
        }
        if ("local".equalsIgnoreCase(trimmed) || "guest".equalsIgnoreCase(trimmed)) {
            return null;
        }
        List<EntityPlayerMP> online = getOnlinePlayers(server);
        for (int i = 0; i < online.size(); i++) {
            EntityPlayerMP p = online.get(i);
            if (p != null && trimmed.equalsIgnoreCase(p.getCommandSenderName()) && p.getUniqueID() != null) {
                return p.getUniqueID();
            }
        }
        if (server != null) {
            try {
                if (server.func_152358_ax() != null) {
                    GameProfile gp = server.func_152358_ax().func_152655_a(trimmed);
                    if (gp != null && gp.getId() != null) {
                        return gp.getId();
                    }
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static String resolveNameForUuid(MinecraftServer server, UUID uuid) {
        if (uuid == null) {
            return "";
        }
        List<EntityPlayerMP> online = getOnlinePlayers(server);
        for (int i = 0; i < online.size(); i++) {
            EntityPlayerMP p = online.get(i);
            if (p != null && uuid.equals(p.getUniqueID()) && notBlank(p.getCommandSenderName())) {
                return p.getCommandSenderName();
            }
        }
        if (server != null) {
            try {
                Object cache = server.func_152358_ax();
                if (cache != null) {
                    Method byUuid = findMethodExact(cache.getClass(), "func_152652_a", UUID.class);
                    if (byUuid == null) {
                        byUuid = findMethodExact(cache.getClass(), "getProfileByUUID", UUID.class);
                    }
                    if (byUuid != null) {
                        Object gpObj = byUuid.invoke(cache, uuid);
                        if (gpObj instanceof GameProfile) {
                            String n = ((GameProfile) gpObj).getName();
                            if (notBlank(n)) {
                                return n;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        String s = uuid.toString();
        return s.length() >= 8 ? ("Team-" + s.substring(0, 8)) : s;
    }

    private Object loadWorldSavedData(Class<?> cls, String... fallbackDataNames) {
        if (cls == null) {
            return null;
        }
        World overworld = getOverworldSafe(getServerSafe());

        // Try static factory methods taking World
        String[] factoryNames = new String[] { "get", "getOrCreate", "load", "forWorld", "getInstance" };
        for (int i = 0; i < factoryNames.length; i++) {
            Method m = findMethodExact(cls, factoryNames[i], World.class);
            if (m != null && overworld != null) {
                try {
                    Object inst = invokeStaticOrSingleton(cls, m, overworld);
                    if (inst != null) {
                        return inst;
                    }
                } catch (Throwable ignored) {}
            }
        }

        // Try static zero-arg singleton getter or field
        Object singleton = findSingletonInstance(cls);
        if (singleton != null) {
            return singleton;
        }

        // Fallback: overworld.mapStorage.loadData(cls, dataName)
        if (overworld != null && overworld.mapStorage != null && fallbackDataNames != null
            && net.minecraft.world.WorldSavedData.class.isAssignableFrom(cls)) {
            Class<? extends net.minecraft.world.WorldSavedData> wsdClass =
                cls.asSubclass(net.minecraft.world.WorldSavedData.class);
            for (int i = 0; i < fallbackDataNames.length; i++) {
                try {
                    Object loaded = overworld.mapStorage.loadData(wsdClass, fallbackDataNames[i]);
                    if (loaded != null) {
                        return loaded;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    // =========================================================================
    // Pure Reflection & Conversion Utilities
    // =========================================================================

    private static RawFreqEntry getOrCreateFreq(Map<String, RawFreqEntry> map, Object rawKey) {
        String keyStr = formatFreqKey(rawKey);
        RawFreqEntry existing = map.get(keyStr);
        if (existing == null) {
            existing = new RawFreqEntry();
            existing.rawKey = rawKey;
            existing.freqStr = keyStr;
            map.put(keyStr, existing);
        }
        return existing;
    }

    private static RawFreqEntry findRawFreq(Map<String, RawFreqEntry> map, String freq) {
        RawFreqEntry exact = map.get(freq);
        if (exact != null) {
            return exact;
        }
        for (RawFreqEntry e : map.values()) {
            if (freq.equalsIgnoreCase(e.freqStr)) {
                return e;
            }
        }
        return null;
    }

    private static String formatFreqKey(Object rawKey) {
        if (rawKey == null) {
            return "";
        }
        if (rawKey instanceof String || rawKey instanceof Number || rawKey instanceof UUID) {
            return String.valueOf(rawKey);
        }
        String extracted = readStrProp(rawKey, "freq", "frequency", "id", "key", "value", "code");
        return notBlank(extracted) ? extracted : String.valueOf(rawKey);
    }

    private static Object coerceFreqArg(Object rawKey, String freqStr, Class<?> targetType) {
        if (targetType == null) {
            return rawKey;
        }
        if (rawKey != null && targetType.isInstance(rawKey)) {
            return rawKey;
        }
        if (targetType == Object.class) {
            return rawKey != null ? rawKey : freqStr;
        }
        if (targetType == String.class) {
            return freqStr;
        }
        if (targetType == long.class || targetType == Long.class) {
            try {
                return Long.valueOf(Long.parseLong(freqStr.trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (targetType == int.class || targetType == Integer.class) {
            try {
                return Integer.valueOf(Integer.parseInt(freqStr.trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (targetType == UUID.class) {
            return toUuid(freqStr);
        }
        if (targetType == BigInteger.class) {
            try {
                return new BigInteger(freqStr.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Class<?> loadClass(String className) {
        try {
            return Class.forName(className);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethodExact(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) {
            return null;
        }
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

    private static Method findMethodByName(Class<?> cls, String name, int arity) {
        if (cls == null) {
            return null;
        }
        Method[] pub = cls.getMethods();
        for (int i = 0; i < pub.length; i++) {
            if (pub[i].getName().equals(name) && pub[i].getParameterTypes().length == arity) {
                pub[i].setAccessible(true);
                return pub[i];
            }
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            Method[] decl = cur.getDeclaredMethods();
            for (int i = 0; i < decl.length; i++) {
                if (decl[i].getName().equals(name) && decl[i].getParameterTypes().length == arity) {
                    decl[i].setAccessible(true);
                    return decl[i];
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            String n = names[i];
            try {
                Field f = cls.getField(n);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            Class<?> cur = cls;
            while (cur != null && cur != Object.class) {
                try {
                    Field f = cur.getDeclaredField(n);
                    f.setAccessible(true);
                    return f;
                } catch (Throwable ignored) {}
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Object findSingletonInstance(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        Field f = findField(cls, "INSTANCE", "instance", "sInstance");
        if (f != null && Modifier.isStatic(f.getModifiers())) {
            try {
                Object v = f.get(null);
                if (v != null) {
                    return v;
                }
            } catch (Throwable ignored) {}
        }
        String[] getters = new String[] { "getInstance", "instance", "get" };
        for (int i = 0; i < getters.length; i++) {
            Method m = findMethodExact(cls, getters[i]);
            if (m != null && Modifier.isStatic(m.getModifiers())) {
                try {
                    Object v = m.invoke(null);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Object invokeStaticOrSingleton(Class<?> cls, Method method, Object... args) throws Exception {
        if (method == null) {
            return null;
        }
        if (Modifier.isStatic(method.getModifiers())) {
            return method.invoke(null, args);
        }
        Object target = findSingletonInstance(cls);
        if (target == null) {
            return null;
        }
        return method.invoke(target, args);
    }

    private static Object readStaticOrSingletonField(Class<?> cls, Field field) throws Exception {
        if (field == null) {
            return null;
        }
        if (Modifier.isStatic(field.getModifiers())) {
            return field.get(null);
        }
        Object target = findSingletonInstance(cls);
        return target != null ? field.get(target) : null;
    }

    private static Object readProp(Object target, String... names) {
        if (target == null || names == null) {
            return null;
        }
        if (target instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) target;
            for (int i = 0; i < names.length; i++) {
                if (m.containsKey(names[i])) {
                    return m.get(names[i]);
                }
            }
        }
        Class<?> cls = target.getClass();
        for (int i = 0; i < names.length; i++) {
            String n = names[i];
            if (n == null || n.isEmpty()) continue;

            // 1. Direct record/fluent method: foo()
            Method direct = findMethodExact(cls, n);
            if (direct != null && direct.getReturnType() != Void.TYPE) {
                try {
                    return direct.invoke(target);
                } catch (Throwable ignored) {}
            }
            // 2. JavaBean getter: getFoo() / isFoo()
            String cap = Character.toUpperCase(n.charAt(0)) + n.substring(1);
            Method getter = findMethodExact(cls, "get" + cap);
            if (getter != null && getter.getReturnType() != Void.TYPE) {
                try {
                    return getter.invoke(target);
                } catch (Throwable ignored) {}
            }
            if (!n.startsWith("is")) {
                Method boolGetter = findMethodExact(cls, "is" + cap);
                if (boolGetter != null && boolGetter.getReturnType() != Void.TYPE) {
                    try {
                        return boolGetter.invoke(target);
                    } catch (Throwable ignored) {}
                }
            }
            // 3. Field
            Field f = findField(cls, n);
            if (f != null && !Modifier.isStatic(f.getModifiers())) {
                try {
                    return f.get(target);
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Object findFirstMapOrCollectionField(Object target) {
        if (target == null) {
            return null;
        }
        Class<?> cur = target.getClass();
        while (cur != null && cur != Object.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> ft = f.getType();
                if (Map.class.isAssignableFrom(ft) || Collection.class.isAssignableFrom(ft)) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(target);
                        if (v != null) {
                            return v;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static String readStrProp(Object target, String... names) {
        Object v = readProp(target, names);
        if (v == null) {
            return "";
        }
        if (v instanceof Enum) {
            return ((Enum<?>) v).name();
        }
        return String.valueOf(v).trim();
    }

    private static int readIntProp(Object target, String... names) {
        Object v = readProp(target, names);
        return v != null ? toInt(v, -1) : -1;
    }

    private static int readSignedIntProp(Object target, String... names) {
        Object v = readProp(target, names);
        return v != null ? toInt(v, 0) : 0;
    }

    private static Boolean readBoolProp(Object target, String... names) {
        Object v = readProp(target, names);
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        }
        return null;
    }

    private static int countElements(Object container) {
        if (container == null) {
            return 0;
        }
        if (container instanceof Collection) {
            return ((Collection<?>) container).size();
        }
        if (container instanceof Map) {
            return ((Map<?, ?>) container).size();
        }
        if (container.getClass().isArray()) {
            return Array.getLength(container);
        }
        if (container instanceof Iterable) {
            int c = 0;
            for (Object ignored : (Iterable<?>) container) {
                c++;
            }
            return c;
        }
        return 0;
    }

    private static int toInt(Object v, int def) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static long toLong(Object v, long def) {
        if (v instanceof BigInteger) {
            return clampToLong((BigInteger) v);
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static BigInteger toBigInteger(Object v) {
        if (v == null) {
            return BigInteger.ZERO;
        }
        if (v instanceof BigInteger) {
            return (BigInteger) v;
        }
        if (v instanceof BigDecimal) {
            return ((BigDecimal) v).toBigInteger();
        }
        if (v instanceof Number) {
            return BigInteger.valueOf(((Number) v).longValue());
        }
        return parseBigInt(String.valueOf(v));
    }

    private static String toBigIntStr(Object v) {
        return toBigInteger(v).toString();
    }

    private static BigInteger parseBigInt(String s) {
        if (s == null || s.trim().isEmpty()) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(s.trim());
        } catch (NumberFormatException ignored) {
            try {
                return new BigDecimal(s.trim()).toBigInteger();
            } catch (NumberFormatException ignored2) {
                return BigInteger.ZERO;
            }
        }
    }

    private static long clampToLong(BigInteger bi) {
        if (bi == null) return 0L;
        if (bi.compareTo(MAX_LONG_BI) > 0) return Long.MAX_VALUE;
        if (bi.compareTo(MIN_LONG_BI) < 0) return Long.MIN_VALUE;
        return bi.longValue();
    }

    private static UUID toUuid(Object obj) {
        if (obj instanceof UUID) {
            return (UUID) obj;
        }
        if (obj instanceof String) {
            String s = ((String) obj).trim();
            if (s.length() == 36) {
                try {
                    return UUID.fromString(s);
                } catch (IllegalArgumentException ignored) {}
            }
        }
        return null;
    }

    private static int firstNonNegInt(int a, int b, int fallback) {
        if (a >= 0) return a;
        if (b >= 0) return b;
        return Math.max(0, fallback);
    }

    private static String firstNonBlank(String... vals) {
        if (vals == null) return "";
        for (int i = 0; i < vals.length; i++) {
            if (notBlank(vals[i])) {
                return vals[i].trim();
            }
        }
        return "";
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private void debugLog(String msg) {
        if (log != null) {
            log.debug("[ext.gtnl] {}", msg);
        }
    }
}
