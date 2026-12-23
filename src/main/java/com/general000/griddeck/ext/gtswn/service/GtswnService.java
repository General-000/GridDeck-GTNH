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
import com.general000.griddeck.ext.gtswn.bridge.GtswnBridge;

/**
 * Pure-Java service layer for {@code ext.gtswn}.
 * <p>
 * Dispatches all world/registry reads and OP safety toggles onto the server main thread via
 * {@link GridDeckContext#runOnMainThread(Callable)}, enforces bounded sorting/filtering,
 * records audit events, and degrades gracefully when GTSWN runtime data is unavailable.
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

    /**
     * Aggregates summary KPIs, wireless EU snapshot/sparkline, quantum safety flag,
     * and counts of bound devices, quantum controllers/incorporations, and wireless nodes.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getOverview(
        final String callerUser,
        final String requestedOwner,
        final String requestedUuid,
        final int historyLimit) {

        long t0 = System.nanoTime();
        final int hLimit = Math.max(1, Math.min(120, historyLimit > 0 ? historyLimit : DEFAULT_HISTORY_LIMIT));

        Map<String, Object> raw = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> bundle = new LinkedHashMap<String, Object>();
                bundle.put("wireless", bridge.readMonitorSnapshot(requestedOwner, requestedUuid, callerUser, hLimit));
                bundle.put("devices", bridge.readDeviceLedger(MAX_DEVICE_SCAN));
                bundle.put("quantum", bridge.readQuantumState());
                bundle.put("nodes", bridge.readWirelessNodes(DEFAULT_NODE_LIMIT));
                return bundle;
            }
        });

        Map<String, Object> wireless = asMap(raw.get("wireless"));
        if (wireless.isEmpty()) {
            wireless = defaultWirelessMap();
        }
        List<Map<String, Object>> devices = asListOfMaps(raw.get("devices"));
        Map<String, Object> quantum = asMap(raw.get("quantum"));
        Map<String, Object> nodes = asMap(raw.get("nodes"));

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
        boolean safetyEnabled = quantum.containsKey("safetyEnabled")
            ? Boolean.TRUE.equals(quantum.get("safetyEnabled"))
            : bridge.isQuantumSafetyEnabled();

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
     */
    public Map<String, Object> listDevices(String query, String stateFilter, int limit) {
        long t0 = System.nanoTime();
        int clampedLimit = Math.max(1, Math.min(MAX_DEVICES_RETURN, limit > 0 ? limit : MAX_DEVICES_RETURN));
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
        String sf = stateFilter != null ? stateFilter.trim().toLowerCase(Locale.ROOT) : "all";
        if (sf.isEmpty()) {
            sf = "all";
        }

        List<Map<String, Object>> allDevices = runMainListSafe(new Callable<List<Map<String, Object>>>() {
            @Override
            public List<Map<String, Object>> call() {
                return bridge.readDeviceLedger(MAX_DEVICE_SCAN);
            }
        });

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
     */
    public Map<String, Object> getQuantumAndNodes(final int nodeLimit) {
        long t0 = System.nanoTime();
        final int cap = Math.max(1, Math.min(DEFAULT_NODE_LIMIT, nodeLimit > 0 ? nodeLimit : DEFAULT_NODE_LIMIT));

        Map<String, Object> raw = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> bundle = new LinkedHashMap<String, Object>();
                bundle.put("quantum", bridge.readQuantumState());
                bundle.put("nodes", bridge.readWirelessNodes(cap));
                return bundle;
            }
        });

        Map<String, Object> quantum = asMap(raw.get("quantum"));
        Map<String, Object> nodes = asMap(raw.get("nodes"));

        List<Map<String, Object>> controllers = asListOfMaps(quantum.get("controllers"));
        List<Map<String, Object>> incorporations = asListOfMaps(quantum.get("incorporations"));
        boolean safetyEnabled = quantum.containsKey("safetyEnabled")
            ? Boolean.TRUE.equals(quantum.get("safetyEnabled"))
            : bridge.isQuantumSafetyEnabled();

        if (nodes.isEmpty()) {
            nodes = defaultWirelessNodesMap();
        }

        ctx.recordStageTiming("snapshot", "gtswn.quantum", System.nanoTime() - t0);

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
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
        Map<String, Object> raw = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("safetyEnabled", Boolean.valueOf(bridge.isQuantumSafetyEnabled()));
                return m;
            }
        });
        boolean enabled = raw.containsKey("safetyEnabled")
            ? Boolean.TRUE.equals(raw.get("safetyEnabled"))
            : bridge.isQuantumSafetyEnabled();

        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("ok", Boolean.TRUE);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        resp.put("available", Boolean.valueOf(bridge.isAvailable()));
        resp.put("safetyEnabled", Boolean.valueOf(enabled));
        return resp;
    }

    /**
     * OP-only toggle for GTSWN quantum safety protection.
     * Forbids non-OP and guest callers, executes on the server main thread, and writes an audit record.
     */
    public Map<String, Object> setSafety(final boolean enabled, final String username, final boolean op) {
        if (!op) {
            throw new SecurityException("OP permission required to toggle GTSWN quantum safety");
        }
        String actor = username != null ? username.trim() : "";
        if (actor.isEmpty() || "guest".equalsIgnoreCase(actor)) {
            throw new SecurityException("Guest or unauthenticated session cannot modify GTSWN quantum safety");
        }

        final String safeActor = actor;
        Map<String, Object> res = runMainSafe(new Callable<Map<String, Object>>() {
            @Override
            public Map<String, Object> call() {
                return bridge.setQuantumSafety(enabled, safeActor);
            }
        });

        if (res.isEmpty()) {
            res = new LinkedHashMap<String, Object>();
            res.put("ok", Boolean.FALSE);
            res.put("enabled", Boolean.valueOf(bridge.isQuantumSafetyEnabled()));
            res.put("method", "error");
            res.put("message", "Main-thread execution unavailable");
        }

        boolean ok = Boolean.TRUE.equals(res.get("ok"));
        String method = String.valueOf(res.get("method"));
        String msg = res.get("message") != null ? String.valueOf(res.get("message")) : "";
        String auditDetail = (ok ? "ok" : "failed") + " (" + method + ")" + (msg.isEmpty() ? "" : (": " + msg));

        ctx.recordAudit("ext", safeActor, "gtswn.safety", enabled ? "on" : "off", auditDetail);

        Map<String, Object> resp = new LinkedHashMap<String, Object>(res);
        resp.put("ts", Long.valueOf(System.currentTimeMillis()));
        return resp;
    }

    // ---- Filtering & Safe Main-Thread Helpers ----

    private Map<String, Object> runMainSafe(Callable<Map<String, Object>> task) {
        try {
            Map<String, Object> res = ctx.runOnMainThread(task).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            return res != null ? res : new LinkedHashMap<String, Object>();
        } catch (Exception e) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gtswn] Main-thread read fallback: {}", e.getMessage());
            }
            return new LinkedHashMap<String, Object>();
        }
    }

    private List<Map<String, Object>> runMainListSafe(Callable<List<Map<String, Object>>> task) {
        try {
            List<Map<String, Object>> res = ctx.runOnMainThread(task).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            return res != null ? res : new ArrayList<Map<String, Object>>();
        } catch (Exception e) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gtswn] Main-thread list fallback: {}", e.getMessage());
            }
            return new ArrayList<Map<String, Object>>();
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
