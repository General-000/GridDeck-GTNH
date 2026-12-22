package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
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

    private final Map<String, NetworkState> states = new ConcurrentHashMap<String, NetworkState>();
    private final Set<String> activeBridgeIds = ConcurrentHashMap.newKeySet();
    private final Map<String, Boolean> sessionPagedMode = new ConcurrentHashMap<String, Boolean>();
    private volatile boolean pollTaskScheduled = false;

    public AeNetworkManager(GridDeckContext ctx, AeBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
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
}
