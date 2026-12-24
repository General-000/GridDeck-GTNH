package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractResult;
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
 * Pure-Java AE network coordinator managing cached snapshots, coalesced refreshes, delta diffing,
 * L1/MEGA paged queries, flow-rate tracking, 30-minute metrics history, scale reporting,
 * strict actor/session ACL enforcement, and zero-subscriber hibernation.
 */
public final class AeNetworkManager {

    private static final int MAX_BATCH_QUERY_KEYS = 512;
    private static final long QUERY_SNAPSHOT_CACHE_TTL_MS = 1_500L;
    private static final long SESSION_PRUNE_INTERVAL_MS = 30_000L;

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
    private final ConcurrentHashMap<String, CompletableFuture<AeSnapshotData>> inFlightRefreshes =
        new ConcurrentHashMap<String, CompletableFuture<AeSnapshotData>>();
    private final Set<String> activeBridgeIds = ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> sessionPagedMode = new ConcurrentHashMap<String, Boolean>();
    private volatile boolean pollTaskScheduled = false;
    private volatile long lastSessionPruneMs = 0L;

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
        inFlightRefreshes.clear();
        sessionPagedMode.clear();
        flowTracker.clearAll();
        metricsHistory.clearAll();
        fluidTrendTracker.clearHistory();
        if (pollTaskScheduled) {
            ctx.cancelTask("ae_poll");
            pollTaskScheduled = false;
        }
    }

    public void invalidateSnapshotCache(String bridgeId) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) return;
        NetworkState st = states.get(bridgeId.trim());
        if (st != null) {
            st.lastSampleAt = 0L;
        }
    }

    public List<AeNetworkSummary> listNetworks() throws Exception {
        if (!bridge.isAvailable()) {
            return Collections.emptyList();
        }
        long t0 = System.nanoTime();
        List<AeNetworkSummary> list = ctx.runOnMainThread(() -> bridge.listNetworks()).get(3, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "ae.networks", System.nanoTime() - t0);
        if (list == null) {
            return Collections.emptyList();
        }
        for (AeNetworkSummary s : list) {
            if (s == null || s.bridgeId == null) continue;
            NetworkState st = states.get(s.bridgeId);
            if (st != null && st.latest != null && st.latest.overview != null) {
                s.entryCount = st.latest.overview.entryCount;
            }
            AeScaleProfiler.Profile prof = AeScaleProfiler.classify(s.entryCount, s.nodeCount);
            s.scale = prof.level.name().toLowerCase();
            s.recommendedTier = prof.recommendedTier.name();
            reportSummaryHealth(s);
        }
        ctx.recordCacheCount("networks", list.size());
        return list;
    }

    /**
     * Lists only AE networks readable by {@code sessionId} under permanent strict multiplayer isolation.
     */
    public List<AeNetworkSummary> listNetworksForSession(String sessionId) throws Exception {
        List<AeNetworkSummary> all = listNetworks();
        if (all.isEmpty()) {
            return Collections.emptyList();
        }
        List<AeNetworkSummary> allowed = new ArrayList<AeNetworkSummary>(all.size());
        for (AeNetworkSummary s : all) {
            if (s != null && s.bridgeId != null && ctx.canAccessNetwork(sessionId, s.bridgeId, false)) {
                allowed.add(s);
            }
        }
        return allowed;
    }

    private void reportSummaryHealth(AeNetworkSummary s) {
        if (s == null || s.bridgeId == null || s.bridgeId.trim().isEmpty()) {
            return;
        }
        Map<String, Object> ev = new LinkedHashMap<String, Object>();
        ev.put("dim", Integer.valueOf(s.dim));
        ev.put("pos", s.x + "," + s.y + "," + s.z);
        ev.put("powered", Boolean.valueOf(s.powered));
        ev.put("active", Boolean.valueOf(s.active));
        ev.put("nodeCount", Integer.valueOf(s.nodeCount));
        ev.put("entryCount", Integer.valueOf(s.entryCount));
        ev.put("scale", s.scale != null ? s.scale : "small");
        String health = !s.active ? "failed" : (s.powered ? "healthy" : "degraded");
        String owner = s.owner != null ? s.owner.trim() : "";
        ctx.reportNetworkHealth(s.bridgeId, s.name, owner, health, ev);
    }

    public Map<String, Object> forceRefreshAll() throws Exception {
        List<AeNetworkSummary> list = listNetworks();
        int refreshed = 0;
        for (AeNetworkSummary s : list) {
            if (s == null || s.bridgeId == null) continue;
            if (refreshBridgeSnapshotCoalesced(s.bridgeId, true) != null) {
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
        maybePruneDisconnectedSessions(System.currentTimeMillis());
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
        maybePruneDisconnectedSessions(System.currentTimeMillis());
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
     * Session-scoped multi-network storage overview enforcing strict ACL on every network.
     */
    public Map<String, Object> getStorageOverviewForSession(String sessionId, List<String> bridgeIds, String mode)
        throws Exception {
        List<AeNetworkSummary> discovered = listNetworks();
        if (bridgeIds != null && !bridgeIds.isEmpty()) {
            List<String> validated = new ArrayList<String>(bridgeIds.size());
            for (String rawId : bridgeIds) {
                if (rawId == null || rawId.trim().isEmpty()) continue;
                String id = rawId.trim();
                if (!ctx.canAccessNetwork(sessionId, id, false)) {
                    throw new SecurityException("无权访问 AE 网络: " + id);
                }
                validated.add(id);
            }
            return buildStorageOverview(discovered, validated, mode);
        }
        List<AeNetworkSummary> allowed = new ArrayList<AeNetworkSummary>(discovered.size());
        for (AeNetworkSummary n : discovered) {
            if (n != null && n.bridgeId != null && ctx.canAccessNetwork(sessionId, n.bridgeId, false)) {
                allowed.add(n);
            }
        }
        return buildStorageOverview(allowed, null, mode);
    }

    /**
     * Multi-network storage overview ({@code ext.ae.storage.overview}) supporting {@code split} and {@code merged} views.
     */
    public Map<String, Object> getStorageOverview(List<String> bridgeIds, String mode) throws Exception {
        List<AeNetworkSummary> discovered = listNetworks();
        return buildStorageOverview(discovered, bridgeIds, mode);
    }

    private Map<String, Object> buildStorageOverview(List<AeNetworkSummary> discovered, List<String> bridgeIds,
        String mode) {
        String cleanMode = "merged".equalsIgnoreCase(mode) ? "merged" : "split";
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
            } catch (Exception e) {
                if (ctx != null && ctx.logger() != null) {
                    ctx.logger().warn("[ext.ae] Snapshot refresh failed while summarizing bridge={}: {}",
                        summary.bridgeId, e.getMessage());
                }
            }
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
     * aggregating AE power metrics across authorized active AE bridges (enforcing actor ACL whenever identity fields are supplied).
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
        boolean enforceAcl = false;
        String actor = "";
        boolean op = false;
        String role = "OWNER";
        String guestOwner = "";

        if (payload instanceof Map) {
            Map<?, ?> mp = (Map<?, ?>) payload;
            Object b = mp.get("bridgeId");
            if (b != null && !String.valueOf(b).trim().isEmpty()) {
                filterBridgeId = String.valueOf(b).trim();
            }
            if (mp.containsKey("actor") || mp.containsKey("op") || mp.containsKey("role") || mp.containsKey("guestOwner")) {
                enforceAcl = true;
                actor = extractActor(mp);
                op = Boolean.TRUE.equals(mp.get("op"));
                Object rObj = mp.get("role");
                role = (rObj != null && !String.valueOf(rObj).trim().isEmpty()) ? String.valueOf(rObj).trim() : (op ? "OP" : "OWNER");
                Object gObj = mp.get("guestOwner");
                guestOwner = gObj != null ? String.valueOf(gObj).trim() : "";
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
                if (n == null || n.bridgeId == null) continue;
                reportSummaryHealth(n);
                if (filterBridgeId != null && !filterBridgeId.equals(n.bridgeId)) continue;
                if (!n.active) continue;
                if (enforceAcl && !ctx.canAccessNetworkByActor(actor, op, role, guestOwner, n.bridgeId, false)) {
                    continue;
                }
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
     * Direct helper preserved for unit tests; production {@code ae.storage.query.v1} contract MUST call
     * {@link #queryStorageContractOnMainThread(String, String, String, boolean, String, String)}.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> queryStorageOnMainThread(String bridgeId, String key) {
        ContractResult res = queryStorageContractOnMainThread(bridgeId, key, "system", true, "OP", "");
        if (res.isOk() && res.getData() instanceof Map) {
            return (Map<String, Object>) res.getData();
        }
        Map<String, Object> miss = new LinkedHashMap<String, Object>();
        miss.put("found", Boolean.FALSE);
        miss.put("count", Long.valueOf(0L));
        return miss;
    }

    /**
     * Executes {@code ae.storage.query.v1} on the server main thread with permanent strict actor ACL
     * and fast direct {@code IMEMonitor} / cached-snapshot lookup (zero full-snapshot + terminal scan per query).
     */
    public ContractResult queryStorageContractOnMainThread(String bridgeId, String key, String actor, boolean op,
        String role, String guestOwner) {
        String cleanActor = actor != null ? actor.trim() : "";
        String effRole = (role != null && !role.trim().isEmpty()) ? role.trim() : (op ? "OP" : "OWNER");
        String effGuestOwner = guestOwner != null ? guestOwner.trim() : "";

        if (!op && cleanActor.isEmpty()) {
            return ContractResult.error("FORBIDDEN", "缺少有效调用身份 (actor/op)");
        }
        if (!bridge.isAvailable() || key == null || key.trim().isEmpty()) {
            Map<String, Object> miss = new LinkedHashMap<String, Object>();
            miss.put("found", Boolean.FALSE);
            miss.put("count", Long.valueOf(0L));
            miss.put("craftable", Boolean.FALSE);
            miss.put("stackType", "item");
            miss.put("displayName", "");
            miss.put("networksQueried", Integer.valueOf(0));
            miss.put("networksAnswered", Integer.valueOf(0));
            miss.put("known", Boolean.FALSE);
            miss.put("complete", Boolean.FALSE);
            miss.put("stockStatus", "unknown");
            return ContractResult.ok(miss);
        }

        List<String> targets = resolveAuthorizedQueryBridgesOnMainThread(
            bridgeId, cleanActor, op, effRole, effGuestOwner);
        if (targets == null) {
            return ContractResult.error("FORBIDDEN", "无权访问 AE 网络: " + bridgeId);
        }

        String targetKey = key.trim();
        List<String> singleKeyList = Collections.singletonList(targetKey);
        boolean found = false;
        long totalCount = 0L;
        boolean anyCraftable = false;
        String stackType = "item";
        String displayName = "";
        int answeredBridges = 0;

        for (String id : targets) {
            Map<String, AeBridge.StackQueryResult> resMap = queryKeysForBridgeOnMainThread(id, singleKeyList);
            AeBridge.StackQueryResult r = resMap != null ? resMap.get(targetKey) : null;
            if (r == null) {
                continue;
            }
            answeredBridges++;
            if (r.found) {
                found = true;
                totalCount += r.count;
                if (r.craftable) anyCraftable = true;
                stackType = r.stackType;
                if (displayName.isEmpty() && r.displayName != null) displayName = r.displayName;
            }
        }

        boolean known = !targets.isEmpty() && answeredBridges == targets.size();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("found", Boolean.valueOf(found));
        out.put("count", Long.valueOf(totalCount));
        out.put("craftable", Boolean.valueOf(anyCraftable));
        out.put("stackType", stackType);
        out.put("displayName", displayName);
        out.put("networksQueried", Integer.valueOf(targets.size()));
        out.put("networksAnswered", Integer.valueOf(answeredBridges));
        out.put("known", Boolean.valueOf(known));
        out.put("complete", Boolean.valueOf(known));
        out.put("stockStatus", known ? "known" : "unknown");
        return ContractResult.ok(out);
    }

    /**
     * Executes NEW {@code ae.storage.query_batch.v1} on the server main thread with strict actor ACL.
     * Queries all requested keys in ONE pass per authorized bridge (eliminating 60x sequential snapshots).
     */
    public ContractResult queryStorageBatchContractOnMainThread(String bridgeId, Collection<String> keys,
        String actor, boolean op, String role, String guestOwner) {
        String cleanActor = actor != null ? actor.trim() : "";
        String effRole = (role != null && !role.trim().isEmpty()) ? role.trim() : (op ? "OP" : "OWNER");
        String effGuestOwner = guestOwner != null ? guestOwner.trim() : "";

        if (!op && cleanActor.isEmpty()) {
            return ContractResult.error("FORBIDDEN", "缺少有效调用身份 (actor/op)");
        }

        List<String> cleanKeys = new ArrayList<String>();
        Set<String> seen = new LinkedHashSet<String>();
        if (keys != null) {
            for (String raw : keys) {
                if (raw == null) continue;
                String k = raw.trim();
                if (!k.isEmpty() && seen.add(k)) {
                    if (cleanKeys.size() >= MAX_BATCH_QUERY_KEYS) {
                        return ContractResult.error(
                            "BATCH_LIMIT_EXCEEDED",
                            "ae.storage.query_batch.v1 单批最多支持 " + MAX_BATCH_QUERY_KEYS + " 个键，请分批查询");
                    }
                    cleanKeys.add(k);
                }
            }
        }

        if (!bridge.isAvailable()) {
            Map<String, Object> empty = new LinkedHashMap<String, Object>();
            empty.put("ok", Boolean.TRUE);
            empty.put("networksQueried", Integer.valueOf(0));
            empty.put("complete", Boolean.valueOf(cleanKeys.isEmpty()));
            empty.put("results", Collections.<String, Object>emptyMap());
            empty.put("missingKeys", cleanKeys);
            return ContractResult.ok(empty);
        }

        List<String> targets = resolveAuthorizedQueryBridgesOnMainThread(
            bridgeId, cleanActor, op, effRole, effGuestOwner);
        if (targets == null) {
            return ContractResult.error("FORBIDDEN", "无权访问 AE 网络: " + bridgeId);
        }

        Map<String, long[]> aggCounts = new LinkedHashMap<String, long[]>(cleanKeys.size());
        Map<String, Boolean> aggCraftable = new HashMap<String, Boolean>(cleanKeys.size());
        Map<String, Boolean> aggFound = new HashMap<String, Boolean>(cleanKeys.size());
        Map<String, int[]> aggAnswered = new HashMap<String, int[]>(cleanKeys.size());
        for (String k : cleanKeys) {
            aggCounts.put(k, new long[] { 0L });
            aggCraftable.put(k, Boolean.FALSE);
            aggFound.put(k, Boolean.FALSE);
            aggAnswered.put(k, new int[] { 0 });
        }

        if (!cleanKeys.isEmpty()) {
            for (String id : targets) {
                Map<String, AeBridge.StackQueryResult> bridgeRes = queryKeysForBridgeOnMainThread(id, cleanKeys);
                if (bridgeRes == null || bridgeRes.isEmpty()) {
                    continue;
                }
                for (String k : cleanKeys) {
                    AeBridge.StackQueryResult r = bridgeRes.get(k);
                    if (r == null) {
                        continue;
                    }
                    aggAnswered.get(k)[0]++;
                    if (r.found) {
                        aggFound.put(k, Boolean.TRUE);
                        aggCounts.get(k)[0] += r.count;
                        if (r.craftable) {
                            aggCraftable.put(k, Boolean.TRUE);
                        }
                    }
                }
            }
        }

        Map<String, Map<String, Object>> resultsMap = new LinkedHashMap<String, Map<String, Object>>(cleanKeys.size());
        List<String> missingKeys = new ArrayList<String>();
        int targetCount = targets.size();
        for (String k : cleanKeys) {
            int answered = aggAnswered.get(k)[0];
            boolean known = targetCount > 0 && answered == targetCount;
            if (!known) {
                missingKeys.add(k);
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("count", Long.valueOf(aggCounts.get(k)[0]));
            item.put("craftable", aggCraftable.get(k));
            item.put("found", aggFound.get(k));
            item.put("known", Boolean.TRUE);
            item.put("complete", Boolean.TRUE);
            item.put("stockStatus", "known");
            resultsMap.put(k, item);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("networksQueried", Integer.valueOf(targetCount));
        out.put("complete", Boolean.valueOf(missingKeys.isEmpty()));
        out.put("results", resultsMap);
        out.put("missingKeys", missingKeys);
        return ContractResult.ok(out);
    }

    /**
     * @return authorized target bridgeIds, or {@code null} when an explicit {@code bridgeId} was denied by ACL.
     */
    private List<String> resolveAuthorizedQueryBridgesOnMainThread(String bridgeId, String actor, boolean op,
        String role, String guestOwner) {
        if (bridgeId != null && !bridgeId.trim().isEmpty()) {
            String cleanBridge = bridgeId.trim();
            if (!ctx.canAccessNetworkByActor(actor, op, role, guestOwner, cleanBridge, false)) {
                return null;
            }
            return Collections.singletonList(cleanBridge);
        }
        List<AeNetworkSummary> listed = bridge.listNetworks();
        if (listed == null || listed.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> targets = new ArrayList<String>(listed.size());
        for (AeNetworkSummary s : listed) {
            if (s == null || s.bridgeId == null) continue;
            reportSummaryHealth(s);
            if (!s.active) continue;
            if (ctx.canAccessNetworkByActor(actor, op, role, guestOwner, s.bridgeId, false)) {
                targets.add(s.bridgeId);
            }
        }
        return targets;
    }

    private Map<String, AeBridge.StackQueryResult> queryKeysForBridgeOnMainThread(String bridgeId, List<String> keys) {
        // 1. Prefer direct lightweight IMEMonitor lookup (findPrecise / single-pass scan without inspectTerminals!)
        Map<String, AeBridge.StackQueryResult> direct = bridge.queryStacksOnMainThread(bridgeId, keys);
        if (direct != null) {
            return direct;
        }

        // 2. Fallback for bridges without direct lookup (e.g. unit test mocks): serve from cached NetworkState.latest
        long now = System.currentTimeMillis();
        NetworkState st = states.get(bridgeId);
        AeSnapshotData snap = (st != null && st.latest != null && (now - st.lastSampleAt) < QUERY_SNAPSHOT_CACHE_TTL_MS)
            ? st.latest : null;
        if (snap == null) {
            snap = bridge.readNetworkSnapshot(bridgeId, ctx.assets());
            if (snap != null) {
                NetworkState cacheState = states.computeIfAbsent(bridgeId, NetworkState::new);
                cacheState.latest = snap;
                cacheState.lastSampleAt = now;
            }
        }

        Map<String, AeBridge.StackQueryResult> out = new LinkedHashMap<String, AeBridge.StackQueryResult>(keys.size());
        if (snap == null || snap.items == null) {
            return out;
        }

        Map<String, long[]> counts = new HashMap<String, long[]>(keys.size());
        Map<String, Boolean> craftables = new HashMap<String, Boolean>(keys.size());
        Map<String, Boolean> founds = new HashMap<String, Boolean>(keys.size());
        Map<String, String> types = new HashMap<String, String>(keys.size());
        Map<String, String> names = new HashMap<String, String>(keys.size());
        for (String k : keys) {
            counts.put(k, new long[] { 0L });
            craftables.put(k, Boolean.FALSE);
            founds.put(k, Boolean.FALSE);
            types.put(k, "item");
            names.put(k, "");
        }

        for (AeStackEntry e : snap.items) {
            if (e == null) continue;
            for (int i = 0; i < keys.size(); i++) {
                String k = keys.get(i);
                if (matchesQueryKey(e, k)) {
                    founds.put(k, Boolean.TRUE);
                    counts.get(k)[0] += Math.max(0L, e.count);
                    if (e.craftable) craftables.put(k, Boolean.TRUE);
                    if (e.stackType != null) types.put(k, e.stackType);
                    if (names.get(k).isEmpty() && e.displayName != null) names.put(k, e.displayName);
                }
            }
        }

        for (String k : keys) {
            out.put(k, new AeBridge.StackQueryResult(
                Boolean.TRUE.equals(founds.get(k)),
                counts.get(k)[0],
                Boolean.TRUE.equals(craftables.get(k)),
                types.get(k),
                names.get(k)));
        }
        return out;
    }

    private static boolean matchesQueryKey(AeStackEntry e, String queryKey) {
        if (queryKey.equals(e.key) || queryKey.equals(e.iconKey)) {
            return true;
        }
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
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return null;
        }
        String cleanBridge = bridgeId.trim();
        NetworkState st = states.get(cleanBridge);
        long now = System.currentTimeMillis();
        if (!forceRefresh && st != null && st.latest != null && (now - st.lastSampleAt) < 1500L) {
            return st.latest;
        }
        return refreshBridgeSnapshotCoalesced(cleanBridge, true);
    }

    /**
     * Coalesces concurrent refreshes for the same {@code bridgeId} and NEVER inserts phantom entries
     * into {@link #states} when {@code bridge.readNetworkSnapshot} returns {@code null}.
     */
    private AeSnapshotData refreshBridgeSnapshotCoalesced(final String bridgeId, final boolean computeFlow)
        throws Exception {
        if (!bridge.isAvailable() || bridgeId == null || bridgeId.trim().isEmpty()) {
            return null;
        }
        final String cleanBridge = bridgeId.trim();
        CompletableFuture<AeSnapshotData> existing = inFlightRefreshes.get(cleanBridge);
        if (existing != null) {
            return unwrapRefreshFuture(existing);
        }

        CompletableFuture<AeSnapshotData> created = new CompletableFuture<AeSnapshotData>();
        CompletableFuture<AeSnapshotData> raced = inFlightRefreshes.putIfAbsent(cleanBridge, created);
        if (raced != null) {
            return unwrapRefreshFuture(raced);
        }

        try {
            AeSnapshotData result = executeBridgeSnapshotRefresh(cleanBridge, computeFlow);
            created.complete(result);
            return result;
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            created.completeExceptionally(t);
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        } finally {
            inFlightRefreshes.remove(cleanBridge, created);
        }
    }

    private static AeSnapshotData unwrapRefreshFuture(CompletableFuture<AeSnapshotData> fut) throws Exception {
        try {
            return fut.get(4, TimeUnit.SECONDS);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw ee;
        }
    }

    private AeSnapshotData executeBridgeSnapshotRefresh(final String bridgeId, boolean computeFlow) throws Exception {
        long t0 = System.nanoTime();
        AeSnapshotData raw = ctx.runOnMainThread(() -> bridge.readNetworkSnapshot(bridgeId, ctx.assets()))
            .get(3, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "ae", System.nanoTime() - t0);
        if (raw == null) {
            // Do NOT insert unknown/invalid bridgeId into states!
            return null;
        }

        NetworkState st = states.computeIfAbsent(bridgeId, NetworkState::new);
        long now = System.currentTimeMillis();

        if (computeFlow && raw.items != null) {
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

        int itemCount = raw.items != null ? raw.items.size() : 0;
        int nodeCount = raw.overview != null ? raw.overview.nodeCount : 0;
        AeScaleProfiler.Profile prof = AeScaleProfiler.classify(itemCount, nodeCount);
        st.scaleLevel = prof.level;
        if (raw.overview != null) {
            raw.overview.scale = prof.level.name().toLowerCase();
            raw.overview.recommendedTier = prof.recommendedTier.name();
            raw.overview.entryCount = itemCount;
            reportSummaryHealth(raw.overview);
            metricsHistory.record(st.bridgeId, raw.overview.avgPowerUsage, raw.overview.storedPower, itemCount, now);
        }

        Map<String, Object> scaleMetrics = new LinkedHashMap<String, Object>();
        scaleMetrics.put("storageEntries", Integer.valueOf(itemCount));
        scaleMetrics.put("nodeCount", Integer.valueOf(nodeCount));
        ctx.reportScale("network:" + st.bridgeId, prof.level, prof.recommendedTier, scaleMetrics);
        ctx.recordCacheCount("entries", itemCount);

        List<AeStackEntry> itemList = raw.items != null ? raw.items : Collections.<AeStackEntry>emptyList();
        fluidTrendTracker.recordFromEntries(st.bridgeId, itemList, now);

        AeDeltaEngine.Delta delta = st.deltaEngine.computeDelta(itemList);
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
        maybePruneDisconnectedSessions(now);
        if (ctx.isScanningPaused()) {
            return;
        }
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
            NetworkState st = states.get(bridgeId);
            long lastAt = st != null ? st.lastSampleAt : 0L;
            if ((now - lastAt) >= minDeltaMs) {
                try {
                    refreshBridgeSnapshotCoalesced(bridgeId, wantFlow);
                } catch (Exception e) {
                    ctx.logger().debug("AE network poll failed for {}: {}", bridgeId, e.getMessage());
                }
            }
        }
        if (activeBridgeIds.isEmpty()) {
            stopPollerIfIdle();
        }
    }

    private void maybePruneDisconnectedSessions(long now) {
        if (sessionPagedMode.isEmpty()) {
            return;
        }
        if (sessionPagedMode.size() <= 64 && (now - lastSessionPruneMs) < SESSION_PRUNE_INTERVAL_MS) {
            return;
        }
        lastSessionPruneMs = now;
        Iterator<String> it = sessionPagedMode.keySet().iterator();
        while (it.hasNext()) {
            String key = it.next();
            int sep = key.indexOf(':');
            String sid = sep > 0 ? key.substring(0, sep) : key;
            if (!ctx.sessions().isSessionConnected(sid)) {
                it.remove();
            }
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

    private static String extractActor(Map<?, ?> mp) {
        Object a = mp.get("actor");
        if (a == null) a = mp.get("player");
        if (a == null) a = mp.get("username");
        return a != null ? String.valueOf(a).trim() : "";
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
