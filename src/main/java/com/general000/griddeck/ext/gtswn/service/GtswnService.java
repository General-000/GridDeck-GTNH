package com.general000.griddeck.ext.gtswn.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.gtswn.bridge.GtswnBridge;

/**
 * Pure-Java service layer for {@code ext.gtswn}.
 * <p>
 * Dispatches all world/registry reads and OP safety toggles onto the server main thread via
 * {@link GridDeckContext#runOnMainThread(Callable)}, enforces strict multiplayer read/write
 * isolation, records audit events, and surfaces explicit degraded errors on main-thread failure.
 */
public final class GtswnService {

    public static final int MAX_DEVICE_SCAN = 2000;
    public static final int MAX_DEVICES_RETURN = 200;
    public static final int DEFAULT_HISTORY_LIMIT = 60;
    public static final int DEFAULT_NODE_LIMIT = 200;
    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;

    private final GridDeckContext ctx;
    private final GtswnBridge bridge;

    public GtswnService(GridDeckContext ctx, GtswnBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
    }

    private static final class MainResult<T> {
        final boolean ok;
        final T value;
        final String error;

        MainResult(boolean ok, T value, String error) {
            this.ok = ok;
            this.value = value;
            this.error = error == null ? "" : error;
        }
    }

    /**
     * Aggregates summary KPIs, wireless EU snapshot/sparkline, quantum safety flag,
     * and counts of bound devices, quantum controllers/incorporations, and wireless nodes.
     * Non-OP sessions are strictly scoped to their own (or guestOwner's) data.
     */
    public Map<String, Object> getOverview(
        final String sessionId,
        final String callerUser,
        final boolean op,
        final String requestedOwner,
        final String requestedUuid,
        final int historyLimit) {

        long t0 = System.nanoTime();
        final int hLimit = Math.max(1, Math.min(120, historyLimit > 0 ? historyLimit : DEFAULT_HISTORY_LIMIT));
        final String effectiveOwner = op ? "" : resolveEffectiveOwner(sessionId, callerUser);
        final String queryOwner = op ? requestedOwner : effectiveOwner;
        final String queryUuid = op ? requestedUuid : null;
        final String queryCaller = op ? callerUser : effectiveOwner;

        MainResult<Map<String, Object>> mainRes = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> bundle = new LinkedHashMap<String, Object>();
                bundle.put("wireless", bridge.readMonitorSnapshot(queryOwner, queryUuid, queryCaller, hLimit));
                bundle.put("devices", bridge.readDeviceLedger(MAX_DEVICE_SCAN));
                bundle.put("quantum", bridge.readQuantumState());
                bundle.put("nodes", bridge.readWirelessNodes(DEFAULT_NODE_LIMIT));
                return bundle;
            }
        });

        if (!mainRes.ok) {
            Map<String, Object> degraded = new LinkedHashMap<String, Object>();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("error", mainRes.error);
            degraded.put("ts", Long.valueOf(System.currentTimeMillis()));
            degraded.put("available", Boolean.valueOf(bridge.isAvailable()));
            degraded.put("healthStatus", bridge.getHealthStatus());
            degraded.put("detectedVersion", bridge.getDetectedVersion());
            degraded.put("healthDetail", bridge.getHealthDetail());
            return degraded;
        }

        Map<String, Object> raw = mainRes.value != null ? mainRes.value : new LinkedHashMap<String, Object>();
        Map<String, Object> wireless = asMap(raw.get("wireless"));
        if (wireless.isEmpty()) {
            wireless = defaultWirelessMap();
        }
        List<Map<String, Object>> devices = asListOfMaps(raw.get("devices"));
        Map<String, Object> quantum = asMap(raw.get("quantum"));
        Map<String, Object> nodes = asMap(raw.get("nodes"));

        // Enforce strict read isolation for non-OP sessions
        if (!op) {
            wireless = filterWirelessForOwner(wireless, effectiveOwner);
            devices = filterByOwner(devices, effectiveOwner);
            quantum = filterQuantumForOwner(quantum, effectiveOwner);
            nodes = filterNodesForOwner(nodes, effectiveOwner);
        }

        int running = 0;
        int idle = 0;
        int error = 0;
        int offline = 0;
        double totalInAvg = 0.0D;
        double totalOutAvg = 0.0D;
        for (int i = 0; i < devices.size(); i++) {
            Map<String, Object> d = devices.get(i);
            String st = normalizeStateKey(d.get("state"));
            if ("running".equals(st)) running++;
            else if ("idle".equals(st)) idle++;
            else if ("error".equals(st) || "maintenance".equals(st)) error++;
            else if ("offline".equals(st) || "disabled".equals(st)) offline++;
            totalInAvg += asDouble(d.get("inAvg"));
            totalOutAvg += asDouble(d.get("outAvg"));
        }

        List<Map<String, Object>> profiles = asListOfMaps(wireless.get("profiles"));
        boolean safetyEnabled = Boolean.TRUE.equals(quantum.get("safetyEnabled"));

        Map<String, Object> counts = new LinkedHashMap<String, Object>();
        counts.put("devices", Integer.valueOf(devices.size()));
        counts.put("devicesRunning", Integer.valueOf(running));
        counts.put("devicesIdle", Integer.valueOf(idle));
        counts.put("devicesError", Integer.valueOf(error));
        counts.put("devicesOffline", Integer.valueOf(offline));
        counts.put("quantumControllers", Integer.valueOf(asInt(quantum.get("controllerCount"), 0)));
        counts.put("quantumControllersOnline", Integer.valueOf(asInt(quantum.get("onlineControllerCount"), 0)));
        counts.put("quantumIncorporations", Integer.valueOf(asInt(quantum.get("incorporationCount"), 0)));
        counts.put("quantumSecurity", Integer.valueOf(asInt(quantum.get("securityCount"), 0)));
        counts.put("wirelessNodes", Integer.valueOf(asInt(nodes.get("totalCount"), 0)));
        counts.put("uplinkNodes", Integer.valueOf(asInt(nodes.get("uplinkCount"), 0)));
        counts.put("downlinkNodes", Integer.valueOf(asInt(nodes.get("downlinkCount"), 0)));
        counts.put("profiles", Integer.valueOf(profiles.size()));

        Map<String, Object> totals = new LinkedHashMap<String, Object>();
        totals.put("inAvgEut", Double.valueOf(totalInAvg));
        totals.put("outAvgEut", Double.valueOf(totalOutAvg));
        totals.put("netAvgEut", Double.valueOf(totalInAvg - totalOutAvg));

        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "gtswn.overview", elapsedNs);
        ctx.recordCacheCount("gtswn.devices", devices.size());

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("degraded", Boolean.FALSE);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        resp.put("available", Boolean.valueOf(bridge.isAvailable()));
        resp.put("healthStatus", bridge.getHealthStatus());
        resp.put("detectedVersion", bridge.getDetectedVersion());
        resp.put("healthDetail", bridge.getHealthDetail());
        resp.put("safetyEnabled", Boolean.valueOf(safetyEnabled));
        resp.put("wireless", wireless);
        resp.put("counts", counts);
        resp.put("totals", totals);
        return resp;
    }

    /**
     * Lists bound DIT factory machines sorted by {@code |inAvg| + |outAvg|} descending,
     * with optional substring search, state/favorite filter, and upper limit (capped at 200).
     * Non-OP sessions see only devices owned by themselves (or their guestOwner).
     */
    public Map<String, Object> listDevices(
        String sessionId,
        String callerUser,
        boolean op,
        String query,
        String stateFilter,
        int limit) {

        long t0 = System.nanoTime();
        int clampedLimit = Math.max(1, Math.min(MAX_DEVICES_RETURN, limit > 0 ? limit : MAX_DEVICES_RETURN));
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        String sf = stateFilter != null ? stateFilter.trim().toLowerCase(Locale.ROOT) : "all";
        if (sf.isEmpty()) {
            sf = "all";
        }

        MainResult<List<Map<String, Object>>> mainRes = runMainSafe(new Callable<List<Map<String, Object>>>() {
            @Override
            public List<Map<String, Object>> call() {
                return bridge.readDeviceLedger(MAX_DEVICE_SCAN);
            }
        });

        if (!mainRes.ok) {
            Map<String, Object> degraded = new LinkedHashMap<String, Object>();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("error", mainRes.error);
            degraded.put("ts", Long.valueOf(System.currentTimeMillis()));
            degraded.put("available", Boolean.valueOf(bridge.isAvailable()));
            degraded.put("devices", new ArrayList<Map<String, Object>>());
            return degraded;
        }

        List<Map<String, Object>> allDevices = mainRes.value != null
            ? mainRes.value
            : new ArrayList<Map<String, Object>>();
        if (!op) {
            allDevices = filterByOwner(allDevices, resolveEffectiveOwner(sessionId, callerUser));
        }

        // Sort deterministically by |inAvg| + |outAvg| descending
        List<Map<String, Object>> sorted = new ArrayList<Map<String, Object>>(allDevices);
        Collections.sort(sorted, new Comparator<Map<String, Object>>() {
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
                String nameA = String.valueOf(a.get("name"));
                String nameB = String.valueOf(b.get("name"));
                return nameA.compareToIgnoreCase(nameB);
            }
        });

        int running = 0;
        int idle = 0;
        int offline = 0;
        int error = 0;
        int favorites = 0;
        double totalInAvg = 0.0D;
        double totalOutAvg = 0.0D;

        List<Map<String, Object>> matched = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < sorted.size(); i++) {
            Map<String, Object> d = sorted.get(i);
            String st = normalizeStateKey(d.get("state"));
            boolean fav = Boolean.TRUE.equals(d.get("favorite"));
            if ("running".equals(st)) running++;
            else if ("idle".equals(st)) idle++;
            else if ("error".equals(st) || "maintenance".equals(st)) error++;
            else if ("offline".equals(st) || "disabled".equals(st)) offline++;
            if (fav) favorites++;
            totalInAvg += asDouble(d.get("inAvg"));
            totalOutAvg += asDouble(d.get("outAvg"));

            if (!matchesStateFilter(st, fav, sf)) {
                continue;
            }
            if (!q.isEmpty() && !matchesQuery(d, q)) {
                continue;
            }
            matched.add(d);
        }

        List<Map<String, Object>> page = matched.size() > clampedLimit
            ? new ArrayList<Map<String, Object>>(matched.subList(0, clampedLimit))
            : matched;

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("running", Integer.valueOf(running));
        summary.put("idle", Integer.valueOf(idle));
        summary.put("offline", Integer.valueOf(offline));
        summary.put("error", Integer.valueOf(error));
        summary.put("favorites", Integer.valueOf(favorites));
        summary.put("totalInAvg", Double.valueOf(totalInAvg));
        summary.put("totalOutAvg", Double.valueOf(totalOutAvg));

        ctx.recordStageTiming("snapshot", "gtswn.devices", System.nanoTime() - t0);
        ctx.recordCacheCount("gtswn.devices", sorted.size());

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("degraded", Boolean.FALSE);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        resp.put("available", Boolean.valueOf(bridge.isAvailable()));
        resp.put("total", Integer.valueOf(sorted.size()));
        resp.put("filtered", Integer.valueOf(matched.size()));
        resp.put("limit", Integer.valueOf(clampedLimit));
        resp.put("summary", summary);
        resp.put("devices", page);
        return resp;
    }

    /**
     * Returns ME Quantumization controllers, incorporations, security counts, safety flag,
     * and wireless cover node stats/samples.
     * Non-OP sessions see only controllers, incorporations, and nodes owned by effectiveOwner.
     */
    public Map<String, Object> getQuantumAndNodes(
        String sessionId,
        String callerUser,
        boolean op,
        final int nodeLimit) {

        long t0 = System.nanoTime();
        final int cap = Math.max(1, Math.min(DEFAULT_NODE_LIMIT, nodeLimit > 0 ? nodeLimit : DEFAULT_NODE_LIMIT));

        MainResult<Map<String, Object>> mainRes = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> bundle = new LinkedHashMap<String, Object>();
                bundle.put("quantum", bridge.readQuantumState());
                bundle.put("nodes", bridge.readWirelessNodes(cap));
                return bundle;
            }
        });

        if (!mainRes.ok) {
            Map<String, Object> degraded = new LinkedHashMap<String, Object>();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("error", mainRes.error);
            degraded.put("ts", Long.valueOf(System.currentTimeMillis()));
            degraded.put("available", Boolean.valueOf(bridge.isAvailable()));
            return degraded;
        }

        Map<String, Object> raw = mainRes.value != null ? mainRes.value : new LinkedHashMap<String, Object>();
        Map<String, Object> quantum = asMap(raw.get("quantum"));
        Map<String, Object> nodes = asMap(raw.get("nodes"));

        if (!op) {
            String effectiveOwner = resolveEffectiveOwner(sessionId, callerUser);
            quantum = filterQuantumForOwner(quantum, effectiveOwner);
            nodes = filterNodesForOwner(nodes, effectiveOwner);
        }

        List<Map<String, Object>> controllers = asListOfMaps(quantum.get("controllers"));
        List<Map<String, Object>> incorporations = asListOfMaps(quantum.get("incorporations"));
        boolean safetyEnabled = Boolean.TRUE.equals(quantum.get("safetyEnabled"));

        if (nodes.isEmpty()) {
            nodes = defaultWirelessNodesMap();
        }

        ctx.recordStageTiming("snapshot", "gtswn.quantum", System.nanoTime() - t0);

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("degraded", Boolean.FALSE);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        resp.put("available", Boolean.valueOf(bridge.isAvailable()));
        resp.put("safetyEnabled", Boolean.valueOf(safetyEnabled));
        resp.put("controllers", controllers);
        resp.put("incorporations", incorporations);
        resp.put("controllerCount", Integer.valueOf(asInt(quantum.get("controllerCount"), controllers.size())));
        resp.put("onlineControllerCount", Integer.valueOf(asInt(quantum.get("onlineControllerCount"), 0)));
        resp.put("incorporationCount", Integer.valueOf(asInt(quantum.get("incorporationCount"), incorporations.size())));
        resp.put("securityCount", Integer.valueOf(asInt(quantum.get("securityCount"), 0)));
        resp.put("wirelessNodes", nodes);
        return resp;
    }

    /** Read-only query for current GTSWN quantum safety status. */
    public Map<String, Object> getSafetyStatus() {
        MainResult<Map<String, Object>> mainRes = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("safetyEnabled", Boolean.valueOf(bridge.isQuantumSafetyEnabled()));
                return m;
            }
        });
        if (!mainRes.ok || mainRes.value == null || !mainRes.value.containsKey("safetyEnabled")) {
            Map<String, Object> degraded = new LinkedHashMap<String, Object>();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("error", mainRes.ok ? "Missing safetyEnabled result" : mainRes.error);
            degraded.put("ts", Long.valueOf(System.currentTimeMillis()));
            degraded.put("available", Boolean.valueOf(bridge.isAvailable()));
            return degraded;
        }
        boolean enabled = Boolean.TRUE.equals(mainRes.value.get("safetyEnabled"));

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("degraded", Boolean.FALSE);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        resp.put("available", Boolean.valueOf(bridge.isAvailable()));
        resp.put("safetyEnabled", Boolean.valueOf(enabled));
        return resp;
    }

    /**
     * OP-only toggle for GTSWN quantum safety protection.
     * Forbids non-OP and guest sessions (via {@link SessionQuery#isGuest(String)}),
     * executes on the server main thread, and writes an audit record (including denied attempts).
     */
    public Map<String, Object> setSafety(
        final String sessionId,
        final boolean enabled,
        final String username,
        final boolean op) {

        String actor = username != null ? username.trim() : "";
        String auditActor = actor.isEmpty() ? "unknown" : actor;
        if (isGuestSession(sessionId)) {
            ctx.recordAudit("ext", auditActor, "gtswn.safety.denied", enabled ? "on" : "off", "guest_session");
            throw new SecurityException("Guest session cannot modify GTSWN quantum safety");
        }
        if (!op) {
            ctx.recordAudit("ext", auditActor, "gtswn.safety.denied", enabled ? "on" : "off", "non_op");
            throw new SecurityException("OP permission required to toggle GTSWN quantum safety");
        }
        if (actor.isEmpty()) {
            ctx.recordAudit("ext", auditActor, "gtswn.safety.denied", enabled ? "on" : "off", "empty_actor");
            throw new SecurityException("Unauthenticated session cannot modify GTSWN quantum safety");
        }

        final String safeActor = actor;
        MainResult<Map<String, Object>> mainRes = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                return bridge.setQuantumSafety(enabled, safeActor);
            }
        });

        Map<String, Object> res;
        if (!mainRes.ok || mainRes.value == null || mainRes.value.isEmpty()) {
            res = new LinkedHashMap<String, Object>();
            res.put("ok", Boolean.FALSE);
            res.put("degraded", Boolean.TRUE);
            res.put("error", mainRes.ok ? "Empty main-thread result" : mainRes.error);
            res.put("method", "error");
            res.put("message", mainRes.ok ? "Main-thread execution returned empty result" : mainRes.error);
        } else {
            res = new LinkedHashMap<String, Object>(mainRes.value);
            res.put("degraded", Boolean.FALSE);
        }

        boolean ok = Boolean.TRUE.equals(res.get("ok"));
        String method = String.valueOf(res.get("method"));
        String msg = res.get("message") != null ? String.valueOf(res.get("message")) : "";
        String auditDetail = (ok ? "ok" : "failed") + " (" + method + ")" + (msg.isEmpty() ? "" : (": " + msg));

        ctx.recordAudit("ext", safeActor, "gtswn.safety", enabled ? "on" : "off", auditDetail);

        res.put("ts", Long.valueOf(System.currentTimeMillis()));
        return res;
    }

    // ---- Ownership & Isolation Helpers ----

    private boolean isGuestSession(String sessionId) {
        SessionQuery sq = ctx.sessions();
        return sq != null && sessionId != null && sq.isGuest(sessionId);
    }

    private String resolveEffectiveOwner(String sessionId, String callerUser) {
        SessionQuery sq = ctx.sessions();
        if (sq != null && sessionId != null && sq.isGuest(sessionId)) {
            String guestOwner = sq.getGuestOwner(sessionId);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return callerUser != null ? callerUser.trim() : "";
    }

    private static boolean ownerMatches(String effectiveOwner, Object candidateOwner) {
        if (effectiveOwner == null || effectiveOwner.isEmpty() || candidateOwner == null) {
            return false;
        }
        String c = String.valueOf(candidateOwner).trim();
        return !c.isEmpty() && effectiveOwner.equalsIgnoreCase(c);
    }

    private static Map<String, Object> filterWirelessForOwner(Map<String, Object> wireless, String effectiveOwner) {
        List<Map<String, Object>> profiles = asListOfMaps(wireless.get("profiles"));
        List<Map<String, Object>> ownedProfiles = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < profiles.size(); i++) {
            Map<String, Object> p = profiles.get(i);
            Object ownerObj = p.get("owner");
            boolean matched = (ownerObj != null && !String.valueOf(ownerObj).trim().isEmpty())
                ? ownerMatches(effectiveOwner, ownerObj)
                : ownerMatches(effectiveOwner, p.get("name"));
            if (matched) {
                ownedProfiles.add(p);
            }
        }

        if (!ownerMatches(effectiveOwner, wireless.get("owner"))) {
            Map<String, Object> empty = defaultWirelessMap();
            empty.put("available", wireless.containsKey("available") ? wireless.get("available") : Boolean.FALSE);
            empty.put("profiles", ownedProfiles);
            return empty;
        }

        Map<String, Object> filtered = new LinkedHashMap<String, Object>(wireless);
        filtered.put("profiles", ownedProfiles);
        return filtered;
    }

    private static List<Map<String, Object>> filterByOwner(List<Map<String, Object>> rows, String effectiveOwner) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            if (ownerMatches(effectiveOwner, row.get("owner"))) {
                out.add(row);
            }
        }
        return out;
    }

    private static Map<String, Object> filterQuantumForOwner(Map<String, Object> quantum, String effectiveOwner) {
        List<Map<String, Object>> controllers = filterByOwner(asListOfMaps(quantum.get("controllers")), effectiveOwner);
        List<Map<String, Object>> incorporations = filterByOwner(
            asListOfMaps(quantum.get("incorporations")), effectiveOwner);
        int onlineCount = 0;
        for (int i = 0; i < controllers.size(); i++) {
            if (Boolean.TRUE.equals(controllers.get(i).get("online"))) {
                onlineCount++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>(quantum);
        out.put("controllers", controllers);
        out.put("incorporations", incorporations);
        out.put("controllerCount", Integer.valueOf(controllers.size()));
        out.put("onlineControllerCount", Integer.valueOf(onlineCount));
        out.put("incorporationCount", Integer.valueOf(incorporations.size()));
        out.put("securityCount", Integer.valueOf(0));
        return out;
    }

    private static Map<String, Object> filterNodesForOwner(Map<String, Object> nodesMap, String effectiveOwner) {
        List<Map<String, Object>> allNodes = asListOfMaps(nodesMap.get("nodes"));
        List<Map<String, Object>> owned = filterByOwner(allNodes, effectiveOwner);
        int up = 0;
        int down = 0;
        int other = 0;
        for (int i = 0; i < owned.size(); i++) {
            String t = owned.get(i).get("type") != null
                ? String.valueOf(owned.get(i).get("type")).trim().toUpperCase(Locale.ROOT)
                : "";
            if ("UPLINK".equals(t)) up++;
            else if ("DOWNLINK".equals(t)) down++;
            else other++;
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("totalCount", Integer.valueOf(owned.size()));
        out.put("uplinkCount", Integer.valueOf(up));
        out.put("downlinkCount", Integer.valueOf(down));
        out.put("otherCount", Integer.valueOf(other));
        out.put("sampled", Boolean.FALSE);
        out.put("nodes", owned);
        return out;
    }

    // ---- Filtering & Safe Main-Thread Helpers ----

    private <T> MainResult<T> runMainSafe(Callable<T> task) {
        try {
            T res = ctx.runOnMainThread(task).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            return new MainResult<T>(true, res, "");
        } catch (Exception e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (ctx.logger() != null) {
                ctx.logger().warn("[ext.gtswn] Main-thread execution failed: {}", msg);
            }
            return new MainResult<T>(false, null, "Main-thread execution failed: " + msg);
        }
    }

    private static boolean matchesStateFilter(String stateKey, boolean favorite, String filter) {
        if ("all".equals(filter)) return true;
        if ("favorite".equals(filter) || "favorites".equals(filter)) return favorite;
        if ("error".equals(filter)) return "error".equals(stateKey) || "maintenance".equals(stateKey);
        if ("offline".equals(filter)) return "offline".equals(stateKey) || "disabled".equals(stateKey);
        return filter.equals(stateKey);
    }

    private static boolean matchesQuery(Map<String, Object> d, String q) {
        if (containsIgnoreCase(d.get("name"), q)) return true;
        if (containsIgnoreCase(d.get("linkNodeType"), q)) return true;
        if (containsIgnoreCase(d.get("recipeIn"), q)) return true;
        if (containsIgnoreCase(d.get("recipeOut"), q)) return true;
        if (containsIgnoreCase(d.get("state"), q)) return true;
        if (containsIgnoreCase(d.get("metaTileId"), q)) return true;
        String coordStr = d.get("dim") + ":" + d.get("x") + "," + d.get("y") + "," + d.get("z");
        if (coordStr.toLowerCase(Locale.ROOT).contains(q)) return true;
        Object tagsObj = d.get("tags");
        if (tagsObj instanceof List) {
            List<?> tags = (List<?>) tagsObj;
            for (int i = 0; i < tags.size(); i++) {
                if (containsIgnoreCase(tags.get(i), q)) return true;
            }
        }
        return false;
    }

    private static boolean containsIgnoreCase(Object value, String needleLower) {
        return value != null && String.valueOf(value).toLowerCase(Locale.ROOT).contains(needleLower);
    }

    private static String normalizeStateKey(Object raw) {
        if (raw == null) return "unknown";
        String s = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (s.contains("run") || "active".equals(s)) return "running";
        if (s.contains("idle")) return "idle";
        if (s.contains("maint")) return "maintenance";
        if (s.contains("err") || s.contains("fault")) return "error";
        if (s.contains("disab") || s.contains("stop")) return "disabled";
        if (s.contains("off")) return "offline";
        return s.isEmpty() ? "unknown" : s;
    }

    private static Map<String, Object> defaultWirelessMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("available", Boolean.FALSE);
        m.put("online", Boolean.FALSE);
        m.put("networkUuid", "");
        m.put("owner", "");
        m.put("euStored", "0");
        m.put("eut", Double.valueOf(0.0D));
        m.put("eutStr", "0");
        m.put("avgEut", Double.valueOf(0.0D));
        m.put("avgEutStr", "0");
        m.put("history", new ArrayList<Map<String, Object>>());
        m.put("profiles", new ArrayList<Map<String, Object>>());
        return m;
    }

    private static Map<String, Object> defaultWirelessNodesMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("totalCount", Integer.valueOf(0));
        m.put("uplinkCount", Integer.valueOf(0));
        m.put("downlinkCount", Integer.valueOf(0));
        m.put("otherCount", Integer.valueOf(0));
        m.put("sampled", Boolean.FALSE);
        m.put("nodes", new ArrayList<Map<String, Object>>());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map) {
            return new LinkedHashMap<String, Object>((Map<String, Object>) obj);
        }
        return new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object obj) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (obj instanceof List) {
            List<?> raw = (List<?>) obj;
            for (int i = 0; i < raw.size(); i++) {
                Object el = raw.get(i);
                if (el instanceof Map) {
                    out.add((Map<String, Object>) el);
                }
            }
        }
        return out;
    }

    private static double asDouble(Object o) {
        if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            return Double.isFinite(d) ? d : 0.0D;
        }
        return 0.0D;
    }

    private static int asInt(Object o, int def) {
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        return def;
    }
}
