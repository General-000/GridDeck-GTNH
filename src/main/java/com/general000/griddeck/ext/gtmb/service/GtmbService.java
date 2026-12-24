package com.general000.griddeck.ext.gtmb.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;

/**
 * Pure-Java service layer for {@code ext.gtmb} (GT-Miao-Blueprint Server Blueprint Library Portal).
 * <p>
 * Enforces OP/non-guest access control via {@link SessionQuery}, strict multiplayer isolation for
 * jobs and AE BOM cross-checks, snapshots live server state on main thread while offloading {@code .gtnb}
 * disk parsing off Netty, and uses a single {@code ae.storage.query_batch.v1} call for BOM stock lookup.
 */
public final class GtmbService {

    public static final String CONTRACT_AE_STORAGE_QUERY_BATCH = "ae.storage.query_batch.v1";
    public static final String CONTRACT_AE_STORAGE_QUERY = "ae.storage.query.v1";
    public static final int MIN_BANDWIDTH_KIB = 1;
    public static final int MAX_BANDWIDTH_KIB = 1024;
    public static final int MIN_QUOTA = 1;
    public static final int MAX_QUOTA = 1000;

    private static final int MAX_AE_BOM_CHECKS = 60;
    private static final long AE_BATCH_TIMEOUT_MS = 1200L;
    private static final long AE_TOTAL_BUDGET_MS = 1200L;
    private static final long AE_SINGLE_TIMEOUT_MS = 600L;

    private final GridDeckContext ctx;
    private final GtmbBridge bridge;

    public GtmbService(GridDeckContext ctx, GtmbBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
    }

    /** Periodic background warmer called on Core's async pool to pre-populate the LRU .gtnb summary cache. */
    public void warmLibraryCacheAsync() {
        try {
            Map<String, Object> liveSnapshot = snapshotLiveLibrarySafe();
            bridge.scanPublicLibraryWithSnapshot(null, liveSnapshot);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.gtmb] Background library warm skipped: {}", t.getMessage());
            }
        }
    }

    public Map<String, Object> getLibrary(final String query) {
        final Map<String, Object> liveSnapshot = snapshotLiveLibrarySafe();
        Map<String, Object> res;
        try {
            res = CompletableFuture.supplyAsync(() -> bridge.scanPublicLibraryWithSnapshot(query, liveSnapshot))
                .get(4L, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.gtmb] Async library scan failed: {}", safeError(e));
            }
            Map<String, Object> degraded = emptyLibraryFallback();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("error", safeError(e));
            return degraded;
        }
        if (res == null) {
            return emptyLibraryFallback();
        }
        if (!res.containsKey("ok")) {
            res.put("ok", Boolean.TRUE);
        }
        if (!res.containsKey("blueprints")) {
            res.put("blueprints", Collections.emptyList());
        }
        if (!res.containsKey("total")) {
            Object bps = res.get("blueprints");
            res.put("total", Integer.valueOf(bps instanceof List ? ((List<?>) bps).size() : 0));
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getBlueprintDetail(
        String sessionId,
        String username,
        boolean op,
        String id,
        final Integer layerY,
        String bridgeId) {

        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少蓝图 id");
        }
        final String cleanId = id.trim();
        final String cleanBridge = (bridgeId != null && !bridgeId.trim().isEmpty()) ? bridgeId.trim() : null;

        // Enforce network ACL before querying any AE network stock
        if (cleanBridge != null && ctx != null && !ctx.canAccessNetwork(sessionId, cleanBridge, false)) {
            ctx.recordAudit("ext", safeActor(username), "gtmb.blueprint.detail.denied", cleanBridge,
                "network_acl_denied id=" + cleanId);
            throw new SecurityException("无权访问指定 AE 网络: " + cleanBridge);
        }

        // Snapshot live index on main thread first, then parse .gtnb off Netty
        snapshotLiveLibrarySafe();
        Map<String, Object> res;
        try {
            res = CompletableFuture.supplyAsync(() -> bridge.loadBlueprintDetail(cleanId, layerY))
                .get(5L, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.gtmb] Async blueprint detail parse failed for '{}': {}", cleanId, safeError(e));
            }
            Map<String, Object> degraded = new LinkedHashMap<String, Object>();
            degraded.put("ok", Boolean.FALSE);
            degraded.put("degraded", Boolean.TRUE);
            degraded.put("found", Boolean.FALSE);
            degraded.put("id", cleanId);
            degraded.put("error", safeError(e));
            degraded.put("message", "解析蓝图超时或失败: " + safeError(e));
            return degraded;
        }

        if (res == null) {
            Map<String, Object> empty = new LinkedHashMap<String, Object>();
            empty.put("ok", Boolean.FALSE);
            empty.put("found", Boolean.FALSE);
            empty.put("id", cleanId);
            empty.put("message", "未找到指定蓝图");
            return empty;
        }

        Object bomObj = res.get("bom");
        if (bomObj instanceof List) {
            List<Map<String, Object>> bomRows = (List<Map<String, Object>>) bomObj;
            resolveUncachedBomNamesOnMainThread(bomRows);
            Map<String, Object> summary = enrichBomWithAeStock(bomRows, cleanBridge, sessionId, username, op);
            res.put("aeStockAvailable", summary.get("aeStockAvailable"));
            res.put("bomSummary", summary);
        } else {
            res.put("aeStockAvailable", Boolean.FALSE);
            res.put("bomSummary", emptyBomSummary());
        }
        return res;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getJobs(String sessionId, String username, boolean op) throws Exception {
        Map<String, Object> raw = ctx.runOnMainThread(() -> bridge.queryJobsAndMetrics()).get(4, TimeUnit.SECONDS);
        if (raw == null) {
            Map<String, Object> fallback = new LinkedHashMap<String, Object>();
            fallback.put("ok", Boolean.TRUE);
            fallback.put("available", Boolean.valueOf(bridge.isAvailable()));
            fallback.put("placementJobs", Collections.emptyList());
            fallback.put("demolitionJobs", Collections.emptyList());
            fallback.put("aeOrders", Collections.emptyList());
            fallback.put("runtimeMetrics", Collections.emptyMap());
            fallback.put("libraryTransferStats", Collections.emptyMap());
            return fallback;
        }
        if (op) {
            return raw;
        }

        // Strict multiplayer read isolation: filter jobs to effectiveOwner (OWNER or GUEST's guestOwner)
        String effectiveOwner = resolveEffectiveOwner(sessionId, username);
        Map<String, Object> filtered = new LinkedHashMap<String, Object>(raw);
        filtered.put("placementJobs", filterJobsByPlayer(raw.get("placementJobs"), effectiveOwner));
        filtered.put("demolitionJobs", filterJobsByPlayer(raw.get("demolitionJobs"), effectiveOwner));
        filtered.put("aeOrders", filterJobsByPlayer(raw.get("aeOrders"), effectiveOwner));
        filtered.put("runtimeMetrics", Collections.emptyMap());
        filtered.put("libraryTransferStats", Collections.emptyMap());
        return filtered;
    }

    public Map<String, Object> getRecovery(String sessionId, String username, boolean op) throws Exception {
        requireOpNonGuest(sessionId, username, op, "gtmb.recovery", "仅 OP 管理员可查看崩服恢复凭证");
        Map<String, Object> res = ctx.runOnMainThread(() -> bridge.queryRecoveryReceipts()).get(4, TimeUnit.SECONDS);
        if (res == null) {
            Map<String, Object> fallback = new LinkedHashMap<String, Object>();
            fallback.put("ok", Boolean.TRUE);
            fallback.put("available", Boolean.valueOf(bridge.isAvailable()));
            fallback.put("receipts", Collections.emptyList());
            fallback.put("total", Integer.valueOf(0));
            return fallback;
        }
        return res;
    }

    public Map<String, Object> setLibraryConfig(
        String sessionId,
        int uploadKiB,
        int downloadKiB,
        int quota,
        String username,
        boolean op) throws Exception {

        requireOpNonGuest(sessionId, username, op, "gtmb.config.set", "仅 OP 管理员可修改蓝图库限速与配额");
        if (uploadKiB < MIN_BANDWIDTH_KIB || uploadKiB > MAX_BANDWIDTH_KIB) {
            throw new IllegalArgumentException(
                "uploadKiB 超出合法范围 (" + MIN_BANDWIDTH_KIB + "–" + MAX_BANDWIDTH_KIB + " KiB/s)");
        }
        if (downloadKiB < MIN_BANDWIDTH_KIB || downloadKiB > MAX_BANDWIDTH_KIB) {
            throw new IllegalArgumentException(
                "downloadKiB 超出合法范围 (" + MIN_BANDWIDTH_KIB + "–" + MAX_BANDWIDTH_KIB + " KiB/s)");
        }
        if (quota < MIN_QUOTA || quota > MAX_QUOTA) {
            throw new IllegalArgumentException(
                "quota 超出合法范围 (" + MIN_QUOTA + "–" + MAX_QUOTA + ")");
        }

        final String actor = safeActor(username);
        try {
            Map<String, Object> res = ctx.runOnMainThread(
                () -> bridge.updateLibraryConfig(uploadKiB, downloadKiB, quota, actor)).get(5, TimeUnit.SECONDS);
            boolean ok = res != null && Boolean.TRUE.equals(res.get("ok"));
            String method = res != null && res.get("method") != null ? String.valueOf(res.get("method")) : "unknown";
            ctx.recordAudit(
                "ext",
                actor,
                "gtmb.config.set",
                "library",
                "uploadKiB=" + uploadKiB + ", downloadKiB=" + downloadKiB + ", quota=" + quota
                    + ", method=" + method + ", ok=" + ok);
            if (res == null) {
                Map<String, Object> empty = new LinkedHashMap<String, Object>();
                empty.put("ok", Boolean.FALSE);
                empty.put("message", "更新蓝图库配置无返回结果");
                return empty;
            }
            return res;
        } catch (Exception e) {
            ctx.recordAudit(
                "ext",
                actor,
                "gtmb.config.set",
                "library",
                "uploadKiB=" + uploadKiB + ", downloadKiB=" + downloadKiB + ", quota=" + quota
                    + ", ok=false, error=" + safeError(e));
            throw e;
        }
    }

    // ---- Internal Helpers ----

    private Map<String, Object> snapshotLiveLibrarySafe() {
        if (ctx == null) {
            return bridge.snapshotLiveLibraryOnMainThread();
        }
        try {
            return ctx.runOnMainThread(() -> bridge.snapshotLiveLibraryOnMainThread()).get(2L, TimeUnit.SECONDS);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gtmb] Main-thread live library snapshot skipped: {}", safeError(t));
            }
            return null;
        }
    }

    private void resolveUncachedBomNamesOnMainThread(List<Map<String, Object>> bomRows) {
        if (bomRows == null || bomRows.isEmpty() || ctx == null) {
            return;
        }
        List<Map<String, Object>> needsLookup = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < bomRows.size() && needsLookup.size() < MAX_AE_BOM_CHECKS; i++) {
            Map<String, Object> row = bomRows.get(i);
            if (row == null) continue;
            String name = row.get("name") != null ? String.valueOf(row.get("name")) : "";
            String itemKey = row.get("itemKey") != null ? String.valueOf(row.get("itemKey")) : "";
            if (!itemKey.isEmpty() && (name.isEmpty() || name.contains(":"))) {
                needsLookup.add(row);
            }
        }
        if (needsLookup.isEmpty()) {
            return;
        }
        try {
            Map<String, String> resolved = ctx.runOnMainThread(
                () -> bridge.resolveLocalizedNamesOnMainThread(needsLookup)).get(1500L, TimeUnit.MILLISECONDS);
            if (resolved != null && !resolved.isEmpty()) {
                for (int i = 0; i < bomRows.size(); i++) {
                    Map<String, Object> row = bomRows.get(i);
                    if (row == null) continue;
                    String itemKey = row.get("itemKey") != null ? String.valueOf(row.get("itemKey")) : "";
                    String dn = resolved.get(itemKey);
                    if (dn != null && !dn.isEmpty()) {
                        row.put("name", dn);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private Map<String, Object> enrichBomWithAeStock(
        List<Map<String, Object>> bomRows,
        String bridgeId,
        String sessionId,
        String username,
        boolean op) {

        long totalRequired = 0L;
        int checkedTypes = 0;
        int shortageTypes = 0;
        long totalShortage = 0L;
        boolean aeAvailable = false;

        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        String actor = safeActor(username);
        String role = (sq != null && sessionId != null) ? sq.getRole(sessionId) : (op ? "OP" : "OWNER");
        String guestOwner = (sq != null && sessionId != null) ? sq.getGuestOwner(sessionId) : "";

        ContractRegistry contracts = ctx != null ? ctx.contracts() : null;
        boolean hasBatch = contracts != null && contracts.isAvailable(CONTRACT_AE_STORAGE_QUERY_BATCH);
        boolean hasSingle = !hasBatch && contracts != null && contracts.isAvailable(CONTRACT_AE_STORAGE_QUERY);

        // Collect up to MAX_AE_BOM_CHECKS unique itemKeys
        Set<String> uniqueKeys = new LinkedHashSet<String>();
        for (int i = 0; i < bomRows.size(); i++) {
            Map<String, Object> row = bomRows.get(i);
            if (row == null) continue;
            totalRequired += Math.max(0L, asLong(row.get("required"), 0L));
            row.put("stock", Long.valueOf(-1L));
            row.put("shortage", Long.valueOf(-1L));
            row.put("craftable", Boolean.FALSE);

            if (uniqueKeys.size() < MAX_AE_BOM_CHECKS) {
                String itemKey = row.get("itemKey") != null ? String.valueOf(row.get("itemKey")).trim() : "";
                if (!itemKey.isEmpty()) {
                    uniqueKeys.add(itemKey);
                }
            }
        }

        Map<String, Map<?, ?>> stockResults = new LinkedHashMap<String, Map<?, ?>>();

        // Preferred path: ONE single ae.storage.query_batch.v1 contract invocation
        if (hasBatch && !uniqueKeys.isEmpty()) {
            Map<String, Object> batchPayload = new LinkedHashMap<String, Object>();
            if (bridgeId != null) {
                batchPayload.put("bridgeId", bridgeId);
            }
            batchPayload.put("keys", new ArrayList<String>(uniqueKeys));
            batchPayload.put("actor", actor);
            batchPayload.put("op", Boolean.valueOf(op));
            batchPayload.put("role", role);
            batchPayload.put("guestOwner", guestOwner);

            try {
                ContractResult cr = contracts.call(CONTRACT_AE_STORAGE_QUERY_BATCH, batchPayload, AE_BATCH_TIMEOUT_MS)
                    .get(AE_BATCH_TIMEOUT_MS + 250L, TimeUnit.MILLISECONDS);
                if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                    Map<?, ?> data = (Map<?, ?>) cr.getData();
                    int queriedNets = data.containsKey("networksQueried") ? asInt(data.get("networksQueried"), 0) : -1;
                    if (queriedNets != 0) {
                        extractBatchResults(data, stockResults);
                        if (!stockResults.isEmpty() || queriedNets > 0) {
                            aeAvailable = true;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        } else if (hasSingle && !uniqueKeys.isEmpty()) {
            // Backward-compatible fallback when ae.storage.query_batch.v1 is absent
            long deadlineMs = System.currentTimeMillis() + AE_TOTAL_BUDGET_MS;
            for (String itemKey : uniqueKeys) {
                if (System.currentTimeMillis() >= deadlineMs) {
                    break;
                }
                Map<String, Object> queryPayload = new LinkedHashMap<String, Object>();
                if (bridgeId != null) {
                    queryPayload.put("bridgeId", bridgeId);
                }
                queryPayload.put("key", itemKey);
                queryPayload.put("actor", actor);
                queryPayload.put("op", Boolean.valueOf(op));
                queryPayload.put("role", role);
                queryPayload.put("guestOwner", guestOwner);
                try {
                    ContractResult cr = contracts.call(CONTRACT_AE_STORAGE_QUERY, queryPayload, AE_SINGLE_TIMEOUT_MS)
                        .get(AE_SINGLE_TIMEOUT_MS + 150L, TimeUnit.MILLISECONDS);
                    if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                        Map<?, ?> data = (Map<?, ?>) cr.getData();
                        int queriedNets = asInt(data.get("networksQueried"), 0);
                        if (queriedNets > 0) {
                            aeAvailable = true;
                            stockResults.put(itemKey, data);
                        } else {
                            break;
                        }
                    } else {
                        break;
                    }
                } catch (Throwable ignored) {
                    break;
                }
            }
        }

        if (aeAvailable) {
            for (int i = 0; i < bomRows.size(); i++) {
                Map<String, Object> row = bomRows.get(i);
                if (row == null) continue;
                String itemKey = row.get("itemKey") != null ? String.valueOf(row.get("itemKey")).trim() : "";
                Map<?, ?> entry = stockResults.get(itemKey);
                if (entry == null) continue;

                long req = Math.max(0L, asLong(row.get("required"), 0L));
                long stock = Math.max(0L, asLong(entry.get("count"), 0L));
                long shortage = Math.max(0L, req - stock);
                boolean craftable = Boolean.TRUE.equals(entry.get("craftable"));

                checkedTypes++;
                if (shortage > 0L) {
                    shortageTypes++;
                    totalShortage += shortage;
                }
                row.put("stock", Long.valueOf(stock));
                row.put("shortage", Long.valueOf(shortage));
                row.put("craftable", Boolean.valueOf(craftable));
            }
        }

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("aeStockAvailable", Boolean.valueOf(aeAvailable));
        summary.put("totalTypes", Integer.valueOf(bomRows.size()));
        summary.put("totalRequired", Long.valueOf(totalRequired));
        summary.put("checkedTypes", Integer.valueOf(checkedTypes));
        summary.put("shortageTypes", Integer.valueOf(shortageTypes));
        summary.put("totalShortage", Long.valueOf(totalShortage));
        return summary;
    }

    private static void extractBatchResults(Map<?, ?> data, Map<String, Map<?, ?>> out) {
        Object container = data.containsKey("results") ? data.get("results") : data.get("items");
        if (container instanceof Map) {
            Map<?, ?> resMap = (Map<?, ?>) container;
            for (Map.Entry<?, ?> e : resMap.entrySet()) {
                if (e.getKey() != null && e.getValue() instanceof Map) {
                    out.put(String.valueOf(e.getKey()), (Map<?, ?>) e.getValue());
                }
            }
        } else if (container instanceof List) {
            List<?> resList = (List<?>) container;
            for (int i = 0; i < resList.size(); i++) {
                Object el = resList.get(i);
                if (el instanceof Map) {
                    Map<?, ?> row = (Map<?, ?>) el;
                    Object keyObj = row.containsKey("key") ? row.get("key") : row.get("itemKey");
                    if (keyObj != null) {
                        out.put(String.valueOf(keyObj), row);
                    }
                }
            }
        }
    }

    private static List<Map<String, Object>> filterJobsByPlayer(Object rawList, String effectiveOwner) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (!(rawList instanceof List) || effectiveOwner == null || effectiveOwner.isEmpty()) {
            return out;
        }
        List<?> list = (List<?>) rawList;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> row = (Map<String, Object>) item;
                Object player = row.get("player");
                if (player != null && effectiveOwner.equalsIgnoreCase(String.valueOf(player).trim())) {
                    out.add(row);
                }
            }
        }
        return out;
    }

    private String resolveEffectiveOwner(String sessionId, String username) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null && sq.isGuest(sessionId)) {
            String guestOwner = sq.getGuestOwner(sessionId);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return username != null ? username.trim() : "";
    }

    private boolean isGuestSession(String sessionId) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        return sq != null && sessionId != null && sq.isGuest(sessionId);
    }

    private void requireOpNonGuest(String sessionId, String username, boolean op, String auditAction, String message) {
        boolean guest = isGuestSession(sessionId);
        if (!op || guest || username == null || username.trim().isEmpty()) {
            if (ctx != null) {
                ctx.recordAudit("ext", safeActor(username), auditAction + ".denied", "gtmb",
                    guest ? "guest_session" : (!op ? "non_op" : "unauthenticated"));
            }
            throw new SecurityException(message);
        }
    }

    private static Map<String, Object> emptyBomSummary() {
        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("aeStockAvailable", Boolean.FALSE);
        summary.put("totalTypes", Integer.valueOf(0));
        summary.put("totalRequired", Long.valueOf(0L));
        summary.put("checkedTypes", Integer.valueOf(0));
        summary.put("shortageTypes", Integer.valueOf(0));
        summary.put("totalShortage", Long.valueOf(0L));
        return summary;
    }

    private Map<String, Object> emptyLibraryFallback() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(bridge.isAvailable()));
        out.put("blueprints", Collections.emptyList());
        out.put("total", Integer.valueOf(0));
        out.put("stats", Collections.emptyMap());
        out.put("config", Collections.emptyMap());
        return out;
    }

    private static String safeActor(String username) {
        return (username != null && !username.trim().isEmpty()) ? username.trim() : "unknown";
    }

    private static String safeError(Throwable t) {
        String msg = t.getMessage();
        return (msg != null && !msg.trim().isEmpty()) ? msg.trim() : t.getClass().getSimpleName();
    }

    private static long asLong(Object v, long def) {
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    private static int asInt(Object v, int def) {
        return v instanceof Number ? ((Number) v).intValue() : def;
    }
}
