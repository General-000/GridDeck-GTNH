package com.general000.griddeck.ext.ai.bridge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure-Java in-memory fallback implementation of {@link AiPlayerInventoryBridge} for headless
 * unit testing (supports simulating offline players and partial inventory overflow for atomic AE refund tests).
 */
public final class FallbackAiPlayerInventoryBridge implements AiPlayerInventoryBridge {

    private final Map<String, Boolean> onlinePlayers = new ConcurrentHashMap<String, Boolean>();
    private final Map<String, Integer> freeCapacity = new ConcurrentHashMap<String, Integer>();
    private final Map<String, Map<String, Integer>> inventories =
        new ConcurrentHashMap<String, Map<String, Integer>>();
    private final Map<String, String> lastNbtByUser = new ConcurrentHashMap<String, String>();

    public FallbackAiPlayerInventoryBridge() {}

    public void setPlayerOnline(String username, boolean online) {
        String key = norm(username);
        if (key.isEmpty()) return;
        onlinePlayers.put(key, Boolean.valueOf(online));
    }

    public void setPlayerFreeCapacity(String username, int capacity) {
        String key = norm(username);
        if (key.isEmpty()) return;
        freeCapacity.put(key, Integer.valueOf(Math.max(0, capacity)));
    }

    public Map<String, Integer> getPlayerInventory(String username) {
        String key = norm(username);
        Map<String, Integer> inv = inventories.get(key);
        if (inv == null) {
            return Collections.emptyMap();
        }
        synchronized (inv) {
            return new LinkedHashMap<String, Integer>(inv);
        }
    }

    public String getLastNbtBase64(String username) {
        return lastNbtByUser.get(norm(username));
    }

    @Override
    public boolean isPlayerOnline(String username) {
        String key = norm(username);
        if (key.isEmpty()) return false;
        return Boolean.TRUE.equals(onlinePlayers.get(key));
    }

    @Override
    public int insertItemStackFromNbt(String username, String itemKey, int count, String nbtBase64) {
        if (count <= 0 || !isPlayerOnline(username)) {
            return 0;
        }
        String userKey = norm(username);
        String cleanItem = itemKey != null ? itemKey.trim() : "";
        if (cleanItem.isEmpty()) {
            return 0;
        }
        int allowed = count;
        Integer cap = freeCapacity.get(userKey);
        if (cap != null) {
            allowed = Math.min(count, Math.max(0, cap.intValue()));
            freeCapacity.put(userKey, Integer.valueOf(Math.max(0, cap.intValue() - allowed)));
        }
        if (allowed <= 0) {
            return 0;
        }
        Map<String, Integer> inv = inventories.computeIfAbsent(userKey,
            k -> new LinkedHashMap<String, Integer>());
        synchronized (inv) {
            Integer prev = inv.get(cleanItem);
            inv.put(cleanItem, Integer.valueOf((prev != null ? prev.intValue() : 0) + allowed));
        }
        if (nbtBase64 != null) {
            lastNbtByUser.put(userKey, nbtBase64);
        }
        return allowed;
    }

    @Override
    public boolean isLiveMinecraft() {
        return false;
    }

    private static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
