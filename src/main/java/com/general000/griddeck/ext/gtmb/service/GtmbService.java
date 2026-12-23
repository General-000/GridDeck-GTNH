package com.general000.griddeck.ext.gtmb.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;

/**
 * Pure-Java service layer for {@code ext.gtmb} (GT-Miao-Blueprint Server Blueprint Library Portal).
 * <p>
 * Enforces OP/non-guest access control, validates library quota bounds, enriches BOM tables via the
 * optional {@code ae.storage.query.v1} contract with graceful degradation, and records audit logs.
 */
public final class GtmbService {

    public static final String CONTRACT_AE_STORAGE_QUERY = "ae.storage.query.v1";
    public static final int MIN_BANDWIDTH_KIB = 1;
    public static final int MAX_BANDWIDTH_KIB = 1024;
    public static final int MIN_QUOTA = 1;
    public static final int MAX_QUOTA = 1000;

    private static final int MAX_AE_BOM_CHECKS = 60;
    private static final long AE_TOTAL_BUDGET_MS = 1200L;
    private static final long AE_SINGLE_TIMEOUT_MS = 600L;

    private final GridDeckContext ctx;
    private final GtmbBridge bridge;

    public GtmbService(GridDeckContext ctx, GtmbBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
    }

    public Map<String, Object> getLibrary(String query) {
        Map<String, Object> res = bridge.scanPublicLibrary(query);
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
    public Map<String, Object> getBlueprintDetail(String id, Integer layerY, String bridgeId) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少蓝图 id");
        }
        Map<String, Object> res = bridge.loadBlueprintDetail(id.trim(), layerY);
        if (res == null) {
            Map<String, Object> empty = new LinkedHashMap<String, Object>();
            empty.put("ok", Boolean.FALSE);
            empty.put("found", Boolean.FALSE);
            empty.put("id", id.trim());
            empty.put("message", "未找到指定蓝图");
            return empty;
        }

        Object bomObj = res.get("bom");
        if (bomObj instanceof List) {
            List<Map<String, Object>> bomRows = (List<Map<String, Object>>) bomObj;
            Map<String, Object> summary = enrichBomWithAeStock(bomRows, bridgeId);
            res.put("aeStockAvailable", summary.get("aeStockAvailable"));
            res.put("bomSummary", summary);
        } else {
            res.put("aeStockAvailable", Boolean.FALSE);
            res.put("bomSummary", emptyBomSummary());
        }
        return res;
    }

    public Map<String, Object> getJobs() throws Exception {
        Map<String, Object> res = ctx.runOnMainThread(() -> bridge.queryJobsAndMetrics()).get(4, TimeUnit.SECONDS);
        if (res == null) {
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
        return res;
    }

    public Map<String, Object> getRecovery(String username, boolean op) throws Exception {
        requireOpNonGuest(username, op, "仅 OP 管理员可查看崩服恢复凭证");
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

    public Map<String, Object> setLibraryConfig(int uploadKiB, int downloadKiB, int quota,
        String username, boolean op) throws Exception {
        requireOpNonGuest(username, op, "仅 OP 管理员可修改蓝图库限速与配额");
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

    private Map<String, Object> enrichBomWithAeStock(List<Map<String, Object>> bomRows, String bridgeId) {
        long totalRequired = 0L;
        int checkedTypes = 0;
        int shortageTypes = 0;
        long totalShortage = 0L;
        boolean aeAvailable = false;

        ContractRegistry contracts = ctx != null ? ctx.contracts() : null;
        boolean canCallAe = contracts != null && contracts.isAvailable(CONTRACT_AE_STORAGE_QUERY);
        String cleanBridge = (bridgeId != null && !bridgeId.trim().isEmpty()) ? bridgeId.trim() : null;

        long deadlineMs = System.currentTimeMillis() + AE_TOTAL_BUDGET_MS;
        int attempted = 0;

        for (int i = 0; i < bomRows.size(); i++) {
            Map<String, Object> row = bomRows.get(i);
            if (row == null) continue;
            long req = asLong(row.get("required"), 0L);
            totalRequired += Math.max(0L, req);

            // Default graceful state when AE is unavailable or unchecked
            long stock = -1L;
            long shortage = -1L;
            boolean craftable = false;

            if (canCallAe && attempted < MAX_AE_BOM_CHECKS && System.currentTimeMillis() < deadlineMs) {
                String itemKey = row.get("itemKey") != null ? String.valueOf(row.get("itemKey")).trim() : "";
                if (!itemKey.isEmpty()) {
                    attempted++;
                    Map<String, Object> queryPayload = new LinkedHashMap<String, Object>();
                    if (cleanBridge != null) {
                        queryPayload.put("bridgeId", cleanBridge);
                    }
                    queryPayload.put("key", itemKey);
                    try {
                        ContractResult cr = contracts.call(CONTRACT_AE_STORAGE_QUERY, queryPayload, AE_SINGLE_TIMEOUT_MS)
                            .get(AE_SINGLE_TIMEOUT_MS + 150L, TimeUnit.MILLISECONDS);
                        if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                            Map<?, ?> data = (Map<?, ?>) cr.getData();
                            int queriedNets = asInt(data.get("networksQueried"), 0);
                            if (queriedNets > 0) {
                                aeAvailable = true;
                                checkedTypes++;
                                stock = Math.max(0L, asLong(data.get("count"), 0L));
                                shortage = Math.max(0L, req - stock);
                                craftable = Boolean.TRUE.equals(data.get("craftable"));
                                if (shortage > 0L) {
                                    shortageTypes++;
                                    totalShortage += shortage;
                                }
                            } else {
                                // No AE networks present; stop querying further rows immediately
                                canCallAe = false;
                            }
                        } else {
                            // Contract unavailable or failed; abort remaining calls gracefully
                            canCallAe = false;
                        }
                    } catch (Throwable ignored) {
                        canCallAe = false;
                    }
                }
            }

            row.put("stock", Long.valueOf(stock));
            row.put("shortage", Long.valueOf(shortage));
            row.put("craftable", Boolean.valueOf(craftable));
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

    private static void requireOpNonGuest(String username, boolean op, String message) {
        if (!op || isGuestUsername(username)) {
            throw new SecurityException(message);
        }
    }

    static boolean isGuestUsername(String username) {
        if (username == null || username.trim().isEmpty()) {
            return true;
        }
        String lower = username.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("guest@") || "guest".equals(lower);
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
