package com.general000.griddeck.ext.ai.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single-use, user-bound, 5-minute TTL confirmation token gating all mutating AI actions.
 */
public final class PendingConfirmation {

    public static final long DEFAULT_TTL_MS = 5L * 60L * 1000L;

    public static final String ACTION_AE_CRAFT = "ae_craft";
    public static final String ACTION_AE_WITHDRAW = "ae_withdraw";
    public static final String ACTION_PLAN_CREATE = "plan_create";
    public static final String ACTION_PLAN_COMPLETE = "plan_complete";
    public static final String ACTION_VEHICLE_DISPATCH = "vehicle_dispatch";

    public String confirmToken;
    public String username;
    public String actionType;
    public String title;
    public String summary;
    public Map<String, Object> params = new LinkedHashMap<String, Object>();
    public List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
    public long createdAt;
    public long expiresAt;

    public PendingConfirmation() {}

    public boolean isExpired(long nowMs) {
        return nowMs > expiresAt;
    }

    public Map<String, Object> toClientMap(long nowMs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("confirmToken", confirmToken != null ? confirmToken : "");
        m.put("username", username != null ? username : "");
        m.put("actionType", actionType != null ? actionType : "");
        m.put("title", title != null ? title : "");
        m.put("summary", summary != null ? summary : "");
        m.put("params", params != null ? new LinkedHashMap<String, Object>(params) : new LinkedHashMap<String, Object>());
        m.put("items", items != null ? new ArrayList<Map<String, Object>>(items) : new ArrayList<Map<String, Object>>());
        m.put("createdAt", Long.valueOf(createdAt));
        m.put("expiresAt", Long.valueOf(expiresAt));
        long remainSec = Math.max(0L, (expiresAt - nowMs) / 1000L);
        m.put("ttlSeconds", Long.valueOf(remainSec));
        return m;
    }
}
