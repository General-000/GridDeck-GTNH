package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.compat.ThaumcraftAspectProbe;
import com.general000.griddeck.ext.ae.model.AeMetricsPoint;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.model.AeTerminalInfo;

/**
 * Pure-Java AE network coordinator managing cached snapshots, delta diffing, L1/MEGA paged queries,
 * flow-rate tracking, 30-minute metrics history, scale reporting, and zero-subscriber hibernation.
 */
public final class AeNetworkManager {

    private static final class NetworkState {
        final String bridgeId;
        final AeDeltaEngine deltaEngine = new AeDeltaEngine();
        volatile AeSnapshotData latest;
        volatile ScaleLevel scaleLevel = ScaleLevel.SMALL;
        volatile long lastSampleAt;
        volatile long lastOverviewPushAt;

        NetworkState(String bridgeId) {
            this.bridgeId = bridgeId;
        }
    }

    private final GridDeckContext ctx;
    private final AeBridge bridge;
    private final AeFlowRateTracker flowTracker = new AeFlowRateTracker();
    private final AeMetricsHistory metricsHistory = new AeMetricsHistory();
    private final AeFluidTrendTracker fluidTrendTracker;
    private final ThaumcraftAspectProbe.AspectLookup aspectLookup;

    private final Map<String, NetworkState> states = new ConcurrentHashMap<String, NetworkState>();
    private final Set<String> activeBridgeIds = ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> sessionPagedMode = new ConcurrentHashMap<String, Boolean>();
    private volatile boolean pollTaskScheduled = false;

    public AeNetworkManager(GridDeckContext ctx, AeBridge bridge) {
        this(ctx, bridge, new AeFluidTrendTracker(ctx.dataDir(), ctx.logger()), ThaumcraftAspectProbe.INSTANCE);
    }

    public AeNetworkManager(GridDeckContext ctx, AeBridge bridge, AeFluidTrendTracker fluidTrendTracker,
        ThaumcraftAspectProbe.AspectLookup aspectLookup) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.fluidTrendTracker = fluidTrendTracker != null
            ? fluidTrendTracker : new AeFluidTrendTracker(ctx.dataDir(), ctx.logger());
        this.aspectLookup = aspectLookup != null ? aspectLookup : ThaumcraftAspectProbe.INSTANCE;
    }

    public void attachActivityListeners() {
        ctx.onTopicActivity("network:", (subTopic, subscriberCount, active) -> {
            String bridgeId = parseBridgeIdFromSubTopic(subTopic);
            if (bridgeId == null) return;
            updateActiveTracking(bridgeId);
        });
    }

    public void shutdown() {
        activeBridgeIds.clear();
        states.clear();
        sessionPagedMode.clear();
        flowTracker.clearAll();
        metricsHistory.clearAll();
        fluidTrendTracker.clearHistory();
        if (pollTaskScheduled) {
            ctx.cancelTask("ae_poll");
            pollTaskScheduled = false;
        }
    }

    public List<AeNetworkSummary> listNetworks() throws Exception {
        if (!bridge.isAvailable()) {
            return Collections.emptyList();
        }
        long t0 = System.nanoTime();
        List<AeNetworkSummary> list = ctx.runOnMainThread(() -> bridge.listNetworks()).get(3, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "ae.networks", System.nanoTime() - t0);
        for (AeNetworkSummary s : list) {
            NetworkState st = states.get(s.bridgeId);
            if (st != null && st.latest != null && st.latest.overview != null) {
                s.entryCount = st.latest.overview.entryCount;
            }
            AeScaleProfiler.Profile prof = AeScaleProfiler.classify(s.entryCount, s.nodeCount);
            s.scale = prof.level.name().toLowerCase();
            s.recommendedTier = prof.recommendedTier.name();

            Map<String, Object> ev = new LinkedHashMap<String, Object>();
            ev.put("dim", Integer.valueOf(s.dim));
            ev.put("pos", s.x + "," + s.y + "," + s.z);
            ev.put("powered", Boolean.valueOf(s.powered));
            ev.put("active", Boolean.valueOf(s.active));
            ev.put("nodeCount", Integer.valueOf(s.nodeCount));
            ev.put("entryCount", Integer.valueOf(s.entryCount));
            ev.put("scale", s.scale);
            String health = !s.active ? "failed" : (s.powered ? "healthy" : "degraded");
            ctx.reportNetworkHealth(s.bridgeId, s.name, "", health, ev);
        }
        ctx.recordCacheCount("networks", list.size());
        return list;
    }

    public Map<String, Object> forceRefreshAll() throws Exception {
        List<AeNetworkSummary> list = listNetworks();
        int refreshed = 0;
        for (AeNetworkSummary s : list) {
            NetworkState st = states.computeIfAbsent(s.bridgeId, NetworkState::new);
            if (refreshBridgeSnapshot(st, true) != null) {
                refreshed++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("networks", Integer.valueOf(list.size()));
        m.put("refreshedSnapshots", Integer.valueOf(refreshed));
        return m;
    }

    public boolean renameNetwork(final String bridgeId, final String newName) throws Exception {
        if (!bridge.isAvailable()) return false;
        return Boolean.TRUE.equals(
            ctx.runOnMainThread(() -> Boolean.valueOf(bridge.renameNetwork(bridgeId, newName))).get(3, TimeUnit.SECONDS));
    }

    public Map<String, Object> handleSnapshotRequest(String sessionId, String bridgeId) throws Exception {
        AeSnapshotData snap = ensureFreshSnapshot(bridgeId, true);
        if (snap == null) {
            throw new IllegalArgumentException("未找到 AE 网络中枢: " + bridgeId);
        }
        NetworkState st = states.get(bridgeId);
        boolean forcePaged = st != null && st.scaleLevel == ScaleLevel.MEGA;
        if (forcePaged) {
            sessionPagedMode.put(sessionId + ":" + bridgeId, Boolean.TRUE);
            Integer ps = ctx.tiers().getEffectiveValue(sessionId, "pageSize", Integer.class);
            return buildPagePayload(st, snap, "", "all", false, "count", "desc", 1, ps != null ? ps.intValue() : 120);
        }
        sessionPagedMode.put(sessionId + ":" + bridgeId, Boolean.FALSE);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rev", Long.valueOf(st != null ? st.deltaEngine.currentRev() : 1L));
        out.put("syncMode", "delta");
        out.put("stackTypes", snap.stackTypes);
        out.put("items", snap.items);
        out.put("terminals", snap.terminals);
        out.put("overview", snap.overview);
        return out;
    }

    public Map<String, Object> handlePageRequest(String sessionId, String bridgeId, String query, String stackType,
        boolean craftableOnly, String sortBy, String sortDir, int page, int pageSize) throws Exception {
        AeSnapshotData snap = ensureFreshSnapshot(bridgeId, false);
        if (snap == null) {
            throw new IllegalArgumentException("未找到 AE 网络中枢: " + bridgeId);
        }
        sessionPagedMode.put(sessionId + ":" + bridgeId, Boolean.TRUE);
        NetworkState st = states.get(bridgeId);
        int effectivePageSize = pageSize;
        if (effectivePageSize <= 0) {
            Integer configured = ctx.tiers().getEffectiveValue(sessionId, "pageSize", Integer.class);
            effectivePageSize = configured != null ? configured.intValue() : 120;
        }
        return buildPagePayload(st, snap, query, stackType, craftableOnly, sortBy, sortDir, page, effectivePageSize);
    }

    public List<AeTerminalInfo> getTerminals(String bridgeId) throws Exception {
        AeSnapshotData snap = ensureFreshSnapshot(bridgeId, false);
        return snap == null ? Collections.<AeTerminalInfo>emptyList() : snap.terminals;
    }

    public List<AeMetricsPoint> getMetricsHistory(String bridgeId) {
        return metricsHistory.getSeries(bridgeId);
    }

    /**
     * Multi-network storage overview ({@code ext.ae.storage.overview}) supporting {@code split} and {@code merged} views.
     */
    public Map<String, Object> getStorageOverview(List<String> bridgeIds, String mode) throws Exception {
        String cleanMode = "merged".equalsIgnoreCase(mode) ? "merged" : "split";
        List<AeNetworkSummary> discovered = listNetworks();
        Map<String, AeNetworkSummary> byId = new LinkedHashMap<String, AeNetworkSummary>();
        for (AeNetworkSummary n : discovered) {
            if (n != null && n.bridgeId != null) {
                byId.put(n.bridgeId, n);
            }
        }

        List<AeNetworkSummary> selected = new ArrayList<AeNetworkSummary>();
        if (bridgeIds != null && !bridgeIds.isEmpty()) {
            Set<String> seen = new HashSet<String>();
            for (String rawId : bridgeIds) {
                if (rawId == null || rawId.trim().isEmpty()) continue;
                String id = rawId.trim();
                if (!seen.add(id)) continue;
                AeNetworkSummary found = byId.get(id);
                if (found != null) {
                    selected.add(found);
                }
            }
        } else {
            selected.addAll(discovered);
        }

        List<Map<String, Object>> networkRows = new ArrayList<Map<String, Object>>(selected.size());
        Set<String> mergedItemKeys = new HashSet<String>();
        Set<String> mergedFluidKeys = new HashSet<String>();
        Set<String> mergedEssentiaKeys = new HashSet<String>();
        Set<String> mergedCraftableKeys = new HashSet<String>();
        long mergedTotalItems = 0L;
        long mergedTotalFluidsMb = 0L;
        long mergedTotalEssentia = 0L;
        int mergedNodeCount = 0;
        double mergedAvgPower = 0.0D;
        double mergedStoredPower = 0.0D;
        double mergedMaxStoredPower = 0.0D;

        for (AeNetworkSummary summary : selected) {
            AeSnapshotData snap = null;
            try {
                snap = ensureFreshSnapshot(summary.bridgeId, false);
            } catch (Exception ignored) {}
            AeNetworkSummary ov = (snap != null && snap.overview != null) ? snap.overview : summary;
            List<AeStackEntry> items = (snap != null && snap.items != null)
                ? snap.items : Collections.<AeStackEntry>emptyList();

            int itemTypes = 0;
            int fluidTypes = 0;
            int essentiaTypes = 0;
            long totalItems = 0L;
            long totalFluidsMb = 0L;
            long totalEssentia = 0L;
            int craftableCount = 0;

            for (AeStackEntry e : items) {
                if (e == null) continue;
                String dedupKey = e.key != null ? e.key : (e.stackType + ":" + e.regName + "@" + e.meta);
                long cnt = Math.max(0L, e.count);
                if (e.craftable) {
                    craftableCount++;
                    mergedCraftableKeys.add(dedupKey);
                }
                if (isFluidStack(e)) {
                    fluidTypes++;
                    totalFluidsMb += cnt;
                    mergedFluidKeys.add(dedupKey);
                } else if (isEssentiaStack(e)) {
                    essentiaTypes++;
                    totalEssentia += cnt;
                    mergedEssentiaKeys.add(dedupKey);
                } else {
                    itemTypes++;
                    totalItems += cnt;
                    mergedItemKeys.add(dedupKey);
                }
            }

            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("bridgeId", ov.bridgeId);
            row.put("name", ov.name != null ? ov.name : ov.bridgeId);
            row.put("active", Boolean.valueOf(ov.active));
            row.put("powered", Boolean.valueOf(ov.powered));
            row.put("itemTypes", Integer.valueOf(itemTypes));
            row.put("fluidTypes", Integer.valueOf(fluidTypes));
            row.put("essentiaTypes", Integer.valueOf(essentiaTypes));
            row.put("totalItems", Long.valueOf(totalItems));
            row.put("totalFluidsMb", Long.valueOf(totalFluidsMb));
            row.put("totalEssentia", Long.valueOf(totalEssentia));
            row.put("craftableCount", Integer.valueOf(craftableCount));
            row.put("nodeCount", Integer.valueOf(ov.nodeCount));
            row.put("avgPowerUsage", Double.valueOf(round1(ov.avgPowerUsage)));
            row.put("storedPower", Double.valueOf(round1(ov.storedPower)));
            row.put("maxStoredPower", Double.valueOf(round1(ov.maxStoredPower)));
            networkRows.add(row);

            mergedTotalItems += totalItems;
            mergedTotalFluidsMb += totalFluidsMb;
            mergedTotalEssentia += totalEssentia;
            mergedNodeCount += ov.nodeCount;
            mergedAvgPower += ov.avgPowerUsage;
            mergedStoredPower += ov.storedPower;
            mergedMaxStoredPower += ov.maxStoredPower;
        }

        Map<String, Object> merged = new LinkedHashMap<String, Object>();
        merged.put("bridgeId", "merged");
        merged.put("name", "Merged");
        merged.put("networkCount", Integer.valueOf(networkRows.size()));
        merged.put("itemTypes", Integer.valueOf(mergedItemKeys.size()));
        merged.put("fluidTypes", Integer.valueOf(mergedFluidKeys.size()));
        merged.put("essentiaTypes", Integer.valueOf(mergedEssentiaKeys.size()));
        merged.put("totalItems", Long.valueOf(mergedTotalItems));
        merged.put("totalFluidsMb", Long.valueOf(mergedTotalFluidsMb));
        merged.put("totalEssentia", Long.valueOf(mergedTotalEssentia));
        merged.put("craftableCount", Integer.valueOf(mergedCraftableKeys.size()));
        merged.put("nodeCount", Integer.valueOf(mergedNodeCount));
        merged.put("avgPowerUsage", Double.valueOf(round1(mergedAvgPower)));
        merged.put("storedPower", Double.valueOf(round1(mergedStoredPower)));
        merged.put("maxStoredPower", Double.valueOf(round1(mergedMaxStoredPower)));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("mode", cleanMode);
        out.put("networks", networkRows);
        out.put("merged", merged);
        return out;
    }

    /**
     * Dedicated fluid listing ({@code ext.ae.fluids.list}) with pinned flags and trend ingestion.
     */
    public Map<String, Object> listFluids(String bridgeId, String query) throws Exception {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String cleanBridge = bridgeId.trim();
        AeSnapshotData snap = ensureFreshSnapshot(cleanBridge, false);
        if (snap == null) {
            throw new IllegalArgumentException("未找到 AE 网络中枢: " + cleanBridge);
        }
        List<AeStackEntry> allItems = snap.items != null ? snap.items : Collections.<AeStackEntry>emptyList();
        fluidTrendTracker.recordFromEntries(cleanBridge, allItems, System.currentTimeMillis());

        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<String> pinnedKeys = fluidTrendTracker.getPinnedKeys(cleanBridge);
        Set<String> pinnedSet = new HashSet<String>(pinnedKeys);

        List<Map<String, Object>> fluids = new ArrayList<Map<String, Object>>();
        long totalVolumeMb = 0L;

        for (AeStackEntry e : allItems) {
            if (e == null || !isFluidStack(e)) continue;
            if (!q.isEmpty() && !matchesStackQuery(e, q)) continue;

            boolean isPinned = e.key != null && pinnedSet.contains(e.key);
            Map<String, Object> row = stackToMap(e);
            row.put("pinned", Boolean.valueOf(isPinned));
            fluids.add(row);
            totalVolumeMb += Math.max(0L, e.count);
        }

        Collections.sort(fluids, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                boolean pa = Boolean.TRUE.equals(a.get("pinned"));
                boolean pb = Boolean.TRUE.equals(b.get("pinned"));
                if (pa != pb) return pa ? -1 : 1;
                long ca = ((Number) a.get("count")).longValue();
                long cb = ((Number) b.get("count")).longValue();
                int c = Long.compare(cb, ca);
                if (c != 0) return c;
                return String.valueOf(a.get("displayName")).compareToIgnoreCase(String.valueOf(b.get("displayName")));
            }
        });

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("fluids", fluids);
        out.put("totalVolumeMb", Long.valueOf(totalVolumeMb));
        out.put("fluidTypes", Integer.valueOf(fluids.size()));
        out.put("pinnedKeys", pinnedKeys);
        return out;
    }

    public Map<String, Object> pinFluid(String bridgeId, String key, boolean pinned) {
        List<String> pinnedKeys = fluidTrendTracker.setPinned(bridgeId, key, pinned);
        if (pinned && bridgeId != null && key != null) {
            NetworkState st = states.get(bridgeId.trim());
            if (st != null && st.latest != null && st.latest.items != null) {
                long curAmount = 0L;
                String cleanKey = key.trim();
                for (AeStackEntry e : st.latest.items) {
                    if (e != null && isFluidStack(e) && cleanKey.equals(e.key)) {
                        curAmount = Math.max(0L, e.count);
                        break;
                    }
                }
                fluidTrendTracker.recordSingleFluid(bridgeId.trim(), cleanKey, curAmount, System.currentTimeMillis());
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("pinnedKeys", pinnedKeys);
        return out;
    }

    public Map<String, Object> getFluidHistory(String bridgeId, List<String> keys) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("series", fluidTrendTracker.getHistory(bridgeId.trim(), keys));
        return out;
    }

    /**
     * Dedicated Essentia listing ({@code ext.ae.essentia.list}) enriched with Thaumcraft Aspect metadata.
     */
    public Map<String, Object> listEssentia(String bridgeId, String query, String filter) throws Exception {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String cleanBridge = bridgeId.trim();
        AeSnapshotData snap = ensureFreshSnapshot(cleanBridge, false);
        if (snap == null) {
            throw new IllegalArgumentException("未找到 AE 网络中枢: " + cleanBridge);
        }

        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String cleanFilter = (filter == null || filter.trim().isEmpty())
            ? "all" : filter.trim().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> essentia = new ArrayList<Map<String, Object>>();
        long totalEssentia = 0L;

        List<AeStackEntry> allItems = snap.items != null ? snap.items : Collections.<AeStackEntry>emptyList();
        for (AeStackEntry e : allItems) {
            if (e == null || !isEssentiaStack(e)) continue;

            ThaumcraftAspectProbe.AspectInfo aspect = resolveAspectForEntry(e);
            String aspectTag;
            String colorHex;
            boolean primal;
            List<String> components;

            if (aspect != null) {
                aspectTag = aspect.tag;
                colorHex = aspect.colorHex;
                primal = aspect.primal;
                components = aspect.components.length > 0
                    ? Arrays.asList(aspect.components) : Collections.<String>emptyList();
            } else {
                aspectTag = ThaumcraftAspectProbe.inferFallbackTag(e.displayName, e.enName, e.regName);
                colorHex = "#8866cc";
                primal = false;
                components = Collections.emptyList();
            }

            if ("primal".equals(cleanFilter) && !primal) continue;
            if ("compound".equals(cleanFilter) && primal) continue;

            if (!q.isEmpty()) {
                boolean hit = matchesStackQuery(e, q)
                    || (aspectTag != null && aspectTag.toLowerCase(Locale.ROOT).contains(q));
                if (!hit && !components.isEmpty()) {
                    for (String c : components) {
                        if (c != null && c.toLowerCase(Locale.ROOT).contains(q)) {
                            hit = true;
                            break;
                        }
                    }
                }
                if (!hit) continue;
            }

            Map<String, Object> row = stackToMap(e);
            row.put("aspectTag", aspectTag);
            row.put("colorHex", colorHex);
            row.put("primal", Boolean.valueOf(primal));
            row.put("components", components);
            if (aspect != null && aspect.localizedName != null && !aspect.localizedName.isEmpty()
                && (e.displayName == null || e.displayName.isEmpty() || e.displayName.equals(e.regName))) {
                row.put("displayName", aspect.localizedName);
            }
            essentia.add(row);
            totalEssentia += Math.max(0L, e.count);
        }

        Collections.sort(essentia, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                long ca = ((Number) a.get("count")).longValue();
                long cb = ((Number) b.get("count")).longValue();
                int c = Long.compare(cb, ca);
                if (c != 0) return c;
                return String.valueOf(a.get("aspectTag")).compareToIgnoreCase(String.valueOf(b.get("aspectTag")));
            }
        });

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("essentia", essentia);
        out.put("totalEssentia", Long.valueOf(totalEssentia));
        out.put("aspectTypes", Integer.valueOf(essentia.size()));
        return out;
    }

    /**
     * Executes the {@code ae.power.query.v1} MAIN_THREAD cross-extension contract directly on the server thread,
     * aggregating AE power metrics across all discovered active AE bridges (or a single bridgeId if provided).
     */
    public Map<String, Object> queryPowerOnMainThread(Object payload) {
        if (!bridge.isAvailable()) {
            Map<String, Object> unavailable = new LinkedHashMap<String, Object>();
            unavailable.put("available", Boolean.FALSE);
            unavailable.put("storedAe", Double.valueOf(0.0D));
            unavailable.put("maxStoredAe", Double.valueOf(0.0D));
            unavailable.put("avgUsageAePerTick", Double.valueOf(0.0D));
            unavailable.put("networksCount", Integer.valueOf(0));
            return unavailable;
        }
        String filterBridgeId = null;
        if (payload instanceof Map) {
            Object b = ((Map<?, ?>) payload).get("bridgeId");
            if (b != null && !String.valueOf(b).trim().isEmpty()) {
                filterBridgeId = String.valueOf(b).trim();
            }
        } else if (payload instanceof String && !((String) payload).trim().isEmpty()) {
            filterBridgeId = ((String) payload).trim();
        }

        List<AeNetworkSummary> networks = bridge.listNetworks();
        double storedAe = 0.0D;
        double maxStoredAe = 0.0D;
        double avgUsage = 0.0D;
        int count = 0;

        if (networks != null) {
            for (AeNetworkSummary n : networks) {
                if (n == null) continue;
                if (filterBridgeId != null && !filterBridgeId.equals(n.bridgeId)) continue;
                if (!n.active) continue;
                storedAe += Math.max(0.0D, n.storedPower);
                maxStoredAe += Math.max(0.0D, n.maxStoredPower);
                avgUsage += Math.max(0.0D, n.avgPowerUsage);
                count++;
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.TRUE);
        out.put("storedAe", Double.valueOf(round1(storedAe)));
        out.put("maxStoredAe", Double.valueOf(round1(maxStoredAe)));
        out.put("avgUsageAePerTick", Double.valueOf(round1(avgUsage)));
        out.put("networksCount", Integer.valueOf(count));
        return out;
    }

    /**
     * Executes the {@code ae.storage.query.v1} MAIN_THREAD cross-extension contract directly on the server thread.
     */
    public Map<String, Object> queryStorageOnMainThread(String bridgeId, String key) {
        if (!bridge.isAvailable() || key == null || key.trim().isEmpty()) {
            Map<String, Object> miss = new LinkedHashMap<String, Object>();
            miss.put("found", Boolean.FALSE);
            miss.put("count", Long.valueOf(0L));
            return miss;
        }
        String targetKey = key.trim();
        List<String> targets = new ArrayList<String>();
        if (bridgeId != null && !bridgeId.trim().isEmpty()) {
            targets.add(bridgeId.trim());
        } else {
            for (AeNetworkSummary s : bridge.listNetworks()) {
                if (s.active) {
                    targets.add(s.bridgeId);
                }
            }
        }

        boolean found = false;
        long totalCount = 0L;
        boolean anyCraftable = false;
        String stackType = "item";
        String displayName = "";

        for (String id : targets) {
            AeSnapshotData snap = bridge.readNetworkSnapshot(id, ctx.assets());
            if (snap == null || snap.items == null) continue;
            for (AeStackEntry e : snap.items) {
                if (matchesQueryKey(e, targetKey)) {
                    found = true;
                    totalCount += e.count;
                    if (e.craftable) anyCraftable = true;
                    stackType = e.stackType;
                    if (displayName.isEmpty()) displayName = e.displayName;
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("found", Boolean.valueOf(found));
        out.put("count", Long.valueOf(totalCount));
        out.put("craftable", Boolean.valueOf(anyCraftable));
        out.put("stackType", stackType);
        out.put("displayName", displayName);
        out.put("networksQueried", Integer.valueOf(targets.size()));
        return out;
    }

    private static boolean matchesQueryKey(AeStackEntry e, String queryKey) {
        if (queryKey.equals(e.key) || queryKey.equals(e.iconKey)) {
            return true;
        }
        // Also match plain "modid:name" or "item:modid:name@0" without NBT hash suffix
        if (e.key != null && e.key.startsWith(queryKey + "#")) {
            return true;
        }
        if (queryKey.equals(e.regName) && e.meta == 0) {
            return true;
        }
        return false;
    }

    private Map<String, Object> buildPagePayload(NetworkState st, AeSnapshotData snap, String query,
        String stackType, boolean craftableOnly, String sortBy, String sortDir, int page, int pageSize) {
        AeQueryService.PageSlice slice = AeQueryService.query(
            snap.items, query, stackType, craftableOnly, sortBy, sortDir, page, pageSize);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rev", Long.valueOf(st != null ? st.deltaEngine.currentRev() : 1L));
        out.put("syncMode", "paged");
        out.put("page", Integer.valueOf(slice.page));
        out.put("pageSize", Integer.valueOf(slice.pageSize));
        out.put("total", Integer.valueOf(slice.total));
        out.put("stackTypes", snap.stackTypes);
        out.put("items", slice.items);
        out.put("terminals", snap.terminals);
        out.put("overview", snap.overview);
        return out;
    }

    private AeSnapshotData ensureFreshSnapshot(String bridgeId, boolean forceRefresh) throws Exception {
        NetworkState st = states.computeIfAbsent(bridgeId, NetworkState::new);
        long now = System.currentTimeMillis();
        if (!forceRefresh && st.latest != null && (now - st.lastSampleAt) < 1500L) {
            return st.latest;
        }
        return refreshBridgeSnapshot(st, true);
    }

    private AeSnapshotData refreshBridgeSnapshot(final NetworkState st, boolean computeFlow) throws Exception {
        if (!bridge.isAvailable()) {
            return null;
        }
        long t0 = System.nanoTime();
        AeSnapshotData raw = ctx.runOnMainThread(() -> bridge.readNetworkSnapshot(st.bridgeId, ctx.assets()))
            .get(3, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "ae", System.nanoTime() - t0);
        if (raw == null) {
            return null;
        }
        long now = System.currentTimeMillis();

        // Compute optional 20s sliding-window flow rates off the main thread
        if (computeFlow) {
            Map<String, Long> counts = new HashMap<String, Long>(raw.items.size());
            for (AeStackEntry e : raw.items) {
                counts.put(e.key, Long.valueOf(e.count));
            }
            Map<String, Double> rates = flowTracker.recordAndCompute(st.bridgeId, counts, now);
            for (AeStackEntry e : raw.items) {
                Double r = rates.get(e.key);
                e.flowPerSec = r != null ? r.doubleValue() : 0.0D;
            }
        }

        // Classify scale strictly in MEGA -> LARGE -> MEDIUM -> SMALL order & report to Core
        AeScaleProfiler.Profile prof = AeScaleProfiler.classify(raw.items.size(), raw.overview.nodeCount);
        raw.overview.scale = prof.level.name().toLowerCase();
        raw.overview.recommendedTier = prof.recommendedTier.name();
        st.scaleLevel = prof.level;

        Map<String, Object> scaleMetrics = new LinkedHashMap<String, Object>();
        scaleMetrics.put("storageEntries", Integer.valueOf(raw.items.size()));
        scaleMetrics.put("nodeCount", Integer.valueOf(raw.overview.nodeCount));
        ctx.reportScale("network:" + st.bridgeId, prof.level, prof.recommendedTier, scaleMetrics);

        Map<String, Object> healthEv = new LinkedHashMap<String, Object>();
        healthEv.put("dim", Integer.valueOf(raw.overview.dim));
        healthEv.put("pos", raw.overview.x + "," + raw.overview.y + "," + raw.overview.z);
        healthEv.put("powered", Boolean.valueOf(raw.overview.powered));
        healthEv.put("active", Boolean.valueOf(raw.overview.active));
        healthEv.put("nodeCount", Integer.valueOf(raw.overview.nodeCount));
        healthEv.put("entryCount", Integer.valueOf(raw.items.size()));
        healthEv.put("scale", raw.overview.scale);
        String healthStatus = !raw.overview.active ? "failed" : (raw.overview.powered ? "healthy" : "degraded");
        ctx.reportNetworkHealth(st.bridgeId, raw.overview.name, "", healthStatus, healthEv);
        ctx.recordCacheCount("entries", raw.items.size());

        metricsHistory.record(st.bridgeId, raw.overview.avgPowerUsage, raw.overview.storedPower, raw.items.size(), now);
        fluidTrendTracker.recordFromEntries(st.bridgeId, raw.items, now);

        AeDeltaEngine.Delta delta = st.deltaEngine.computeDelta(raw.items);
        st.latest = raw;
        st.lastSampleAt = now;

        publishUpdatesIfSubscribed(st, raw, delta, now);
        return raw;
    }

    private void publishUpdatesIfSubscribed(NetworkState st, AeSnapshotData snap, AeDeltaEngine.Delta delta, long now) {
        String storageTopic = "network:" + st.bridgeId + ":storage";
        Collection<String> storageSubs = ctx.sessions().getSubscribers(storageTopic);
        if (!storageSubs.isEmpty() && !delta.isEmpty()) {
            boolean anyPaged = (st.scaleLevel == ScaleLevel.MEGA);
            boolean anyDelta = !anyPaged;
            if (!anyPaged) {
                anyPaged = false;
                anyDelta = false;
                for (String sid : storageSubs) {
                    if (Boolean.TRUE.equals(sessionPagedMode.get(sid + ":" + st.bridgeId))) {
                        anyPaged = true;
                    } else {
                        anyDelta = true;
                    }
                }
            }

            if (anyDelta) {
                Map<String, Object> dPayload = new LinkedHashMap<String, Object>();
                dPayload.put("mode", "delta");
                dPayload.put("rev", Long.valueOf(delta.rev));
                dPayload.put("upserts", delta.upserts);
                dPayload.put("removals", delta.removals);
                ctx.publishText(storageTopic, "storage.delta", dPayload);
            } else if (anyPaged) {
                Map<String, Object> pPayload = new LinkedHashMap<String, Object>();
                pPayload.put("mode", "paged");
                pPayload.put("rev", Long.valueOf(delta.rev));
                pPayload.put("changed", Boolean.TRUE);
                ctx.publishText(storageTopic, "storage.delta", pPayload);
            }
        }

        String overviewTopic = "network:" + st.bridgeId + ":overview";
        if (!ctx.sessions().getSubscribers(overviewTopic).isEmpty() && (now - st.lastOverviewPushAt) >= 2000L) {
            st.lastOverviewPushAt = now;
            Map<String, Object> ov = new LinkedHashMap<String, Object>();
            ov.put("overview", snap.overview);
            ov.put("terminals", snap.terminals);
            ctx.publishText(overviewTopic, "overview.update", ov);
        }
    }

    private void pollActiveNetworks() {
        if (activeBridgeIds.isEmpty() || !bridge.isAvailable()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (String bridgeId : new ArrayList<String>(activeBridgeIds)) {
            Collection<String> sSubs = ctx.sessions().getSubscribers("network:" + bridgeId + ":storage");
            Collection<String> oSubs = ctx.sessions().getSubscribers("network:" + bridgeId + ":overview");
            if (sSubs.isEmpty() && oSubs.isEmpty()) {
                activeBridgeIds.remove(bridgeId);
                continue;
            }
            long minDeltaMs = 4000L;
            boolean wantFlow = false;
            for (String sid : sSubs) {
                Integer d = ctx.tiers().getEffectiveValue(sid, "deltaMs", Integer.class);
                if (d != null && d.longValue() < minDeltaMs) {
                    minDeltaMs = d.longValue();
                }
                Boolean f = ctx.tiers().getEffectiveValue(sid, "flowRate", Boolean.class);
                if (Boolean.TRUE.equals(f)) {
                    wantFlow = true;
                }
            }
            if (sSubs.isEmpty()) {
                minDeltaMs = 2500L;
            }
            NetworkState st = states.computeIfAbsent(bridgeId, NetworkState::new);
            if ((now - st.lastSampleAt) >= minDeltaMs) {
                try {
                    refreshBridgeSnapshot(st, wantFlow);
                } catch (Exception e) {
                    ctx.logger().debug("AE network poll failed for {}: {}", bridgeId, e.getMessage());
                }
            }
        }
        if (activeBridgeIds.isEmpty()) {
            stopPollerIfIdle();
        }
    }

    private synchronized void updateActiveTracking(String bridgeId) {
        boolean hasSubs = !ctx.sessions().getSubscribers("network:" + bridgeId + ":storage").isEmpty()
            || !ctx.sessions().getSubscribers("network:" + bridgeId + ":overview").isEmpty();
        if (hasSubs) {
            activeBridgeIds.add(bridgeId);
            if (!pollTaskScheduled) {
                ctx.scheduleAsync("ae_poll", this::pollActiveNetworks, 500L);
                pollTaskScheduled = true;
                ctx.logger().debug("[ext.ae] Woke AE network poller (active networks={})", Integer.valueOf(activeBridgeIds.size()));
            }
        } else {
            activeBridgeIds.remove(bridgeId);
            stopPollerIfIdle();
        }
    }

    private synchronized void stopPollerIfIdle() {
        if (activeBridgeIds.isEmpty() && pollTaskScheduled) {
            ctx.cancelTask("ae_poll");
            pollTaskScheduled = false;
            ctx.logger().debug("[ext.ae] Zero subscribers remaining; hibernating AE network poller (0 TPS).");
        }
    }

    private static String parseBridgeIdFromSubTopic(String subTopic) {
        if (subTopic == null || !subTopic.startsWith("network:")) return null;
        String rest = subTopic.substring("network:".length());
        int colon = rest.indexOf(':');
        return colon > 0 ? rest.substring(0, colon) : null;
    }

    private ThaumcraftAspectProbe.AspectInfo resolveAspectForEntry(AeStackEntry e) {
        if (aspectLookup == null || !aspectLookup.isAvailable() || e == null) {
            return null;
        }
        ThaumcraftAspectProbe.AspectInfo hit = aspectLookup.resolve(e.regName);
        if (hit != null) return hit;
        hit = aspectLookup.resolve(e.enName);
        if (hit != null) return hit;
        hit = aspectLookup.resolve(e.displayName);
        if (hit != null) return hit;
        return aspectLookup.resolve(e.key);
    }

    private static boolean isFluidStack(AeStackEntry e) {
        return e.stackType != null && "fluid".equalsIgnoreCase(e.stackType.trim());
    }

    private static boolean isEssentiaStack(AeStackEntry e) {
        if (e.stackType == null) return false;
        String lower = e.stackType.trim().toLowerCase(Locale.ROOT);
        return lower.contains("essentia") || lower.contains("aspect");
    }

    private static boolean matchesStackQuery(AeStackEntry e, String q) {
        return containsLower(e.displayName, q)
            || containsLower(e.enName, q)
            || containsLower(e.regName, q)
            || containsLower(e.key, q)
            || containsLower(e.modId, q);
    }

    private static boolean containsLower(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static Map<String, Object> stackToMap(AeStackEntry e) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("key", e.key);
        m.put("stackType", e.stackType);
        m.put("unit", e.unit);
        m.put("displayName", e.displayName);
        m.put("enName", e.enName);
        m.put("modId", e.modId);
        m.put("regName", e.regName);
        m.put("meta", Integer.valueOf(e.meta));
        m.put("count", Long.valueOf(e.count));
        m.put("craftable", Boolean.valueOf(e.craftable));
        m.put("flowPerSec", Double.valueOf(e.flowPerSec));
        m.put("iconKey", e.iconKey);
        return m;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
