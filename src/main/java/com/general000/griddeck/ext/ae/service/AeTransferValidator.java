package com.general000.griddeck.ext.ae.service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java pre-validation for {@code ae.storage.transfer.v1} and
 * {@code Ae2_9x_WorkbenchBridge.transferStorageOnMainThread}.
 * Enforces an explicit action whitelist, positive counts, non-empty bridgeId,
 * and non-empty key/NBT payload before any AE2 storage mutation occurs.
 */
public final class AeTransferValidator {

    private AeTransferValidator() {}

    public static boolean isAllowedAction(String action) {
        if (action == null) {
            return false;
        }
        String norm = action.trim().toLowerCase(Locale.ROOT);
        return "extract".equals(norm)
            || "simulate_extract".equals(norm)
            || "inject".equals(norm)
            || "simulate_inject".equals(norm);
    }

    /**
     * Returns {@code null} when valid, or an error response map ({@code ok=false}) when invalid.
     */
    public static Map<String, Object> validateRequest(String bridgeId, String action, String key, long count,
        String nbtBase64) {
        if (!isAllowedAction(action)) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(Math.max(0L, count)));
            out.put("message", "不支持的操作: " + (action == null ? "" : action));
            return out;
        }
        if (count <= 0L) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(0L));
            out.put("message", "存取数量必须大于 0");
            return out;
        }
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(count));
            out.put("message", "缺少必填参数 bridgeId");
            return out;
        }
        boolean hasNbt = nbtBase64 != null && !nbtBase64.trim().isEmpty();
        String cleanKey = key == null ? "" : key.trim();
        if (!hasNbt && cleanKey.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("transferred", Long.valueOf(0L));
            out.put("remaining", Long.valueOf(count));
            out.put("message", "缺少必填参数 key 或 nbtBase64");
            return out;
        }
        return null;
    }
}
