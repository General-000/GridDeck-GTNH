package com.general000.griddeck.ext.ae.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Pure-Java tracker for pinned AE fluids per {@code bridgeId} (persisted in {@code fluid-pins.json})
 * and a bounded 180-point rolling volume history per pinned fluid.
 */
public final class AeFluidTrendTracker {

    public static final int MAX_HISTORY_POINTS = 180;
    public static final int MAX_PINS_PER_BRIDGE = 64;

    public static final class FluidPoint {
        public long ts;
        public long amount;

        public FluidPoint() {}

        public FluidPoint(long ts, long amount) {
            this.ts = ts;
            this.amount = amount;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type PINS_MAP_TYPE = new TypeToken<Map<String, List<String>>>() {}.getType();

    private final File file;
    private final Logger log;
    private final Map<String, LinkedHashSet<String>> pinsByBridge = new LinkedHashMap<String, LinkedHashSet<String>>();
    private final Map<String, Map<String, Deque<FluidPoint>>> historyByBridge = new HashMap<String, Map<String, Deque<FluidPoint>>>();

    public AeFluidTrendTracker(File dataDir, Logger log) {
        this.file = dataDir != null ? new File(dataDir, "fluid-pins.json") : null;
        this.log = log;
        load();
    }

    public synchronized List<String> setPinned(String bridgeId, String key, boolean pinned) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        if (key == null || key.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少流体标识 key");
        }
        String cleanBridge = bridgeId.trim();
        String cleanKey = key.trim();
        LinkedHashSet<String> set = pinsByBridge.get(cleanBridge);
        if (set == null) {
            set = new LinkedHashSet<String>();
            pinsByBridge.put(cleanBridge, set);
        }
        boolean changed;
        if (pinned) {
            if (!set.contains(cleanKey) && set.size() >= MAX_PINS_PER_BRIDGE) {
                throw new IllegalArgumentException("单个 AE 网络最多置顶 " + MAX_PINS_PER_BRIDGE + " 种流体");
            }
            changed = set.add(cleanKey);
        } else {
            changed = set.remove(cleanKey);
            Map<String, Deque<FluidPoint>> bh = historyByBridge.get(cleanBridge);
            if (bh != null) {
                bh.remove(cleanKey);
            }
        }
        if (changed) {
            save();
        }
        return new ArrayList<String>(set);
    }

    public synchronized List<String> getPinnedKeys(String bridgeId) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<String> set = pinsByBridge.get(bridgeId.trim());
        if (set == null || set.isEmpty()) {
            return Collections.emptyList();
        }
        return new ArrayList<String>(set);
    }

    public synchronized boolean isPinned(String bridgeId, String key) {
        if (bridgeId == null || key == null) return false;
        LinkedHashSet<String> set = pinsByBridge.get(bridgeId.trim());
        return set != null && set.contains(key.trim());
    }

    public synchronized void recordFromEntries(String bridgeId, List<AeStackEntry> entries, long ts) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) return;
        String cleanBridge = bridgeId.trim();
        LinkedHashSet<String> pinned = pinsByBridge.get(cleanBridge);
        if (pinned == null || pinned.isEmpty()) {
            return;
        }
        Map<String, Long> fluidAmounts = new HashMap<String, Long>();
        if (entries != null) {
            for (AeStackEntry e : entries) {
                if (e == null || e.key == null) continue;
                if ("fluid".equalsIgnoreCase(e.stackType)) {
                    fluidAmounts.put(e.key, Long.valueOf(Math.max(0L, e.count)));
                }
            }
        }
        recordAmountsLocked(cleanBridge, pinned, fluidAmounts, ts);
    }

    public synchronized void recordFluidAmounts(String bridgeId, Map<String, Long> fluidAmounts, long ts) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) return;
        String cleanBridge = bridgeId.trim();
        LinkedHashSet<String> pinned = pinsByBridge.get(cleanBridge);
        if (pinned == null || pinned.isEmpty()) {
            return;
        }
        recordAmountsLocked(cleanBridge, pinned, fluidAmounts != null ? fluidAmounts : Collections.<String, Long>emptyMap(), ts);
    }

    public synchronized void recordSingleFluid(String bridgeId, String key, long amount, long ts) {
        if (bridgeId == null || bridgeId.trim().isEmpty() || key == null || key.trim().isEmpty()) return;
        String cleanBridge = bridgeId.trim();
        String cleanKey = key.trim();
        LinkedHashSet<String> pinned = pinsByBridge.get(cleanBridge);
        if (pinned == null || !pinned.contains(cleanKey)) {
            return;
        }
        appendPointLocked(cleanBridge, cleanKey, Math.max(0L, amount), ts);
    }

    public synchronized Map<String, List<FluidPoint>> getHistory(String bridgeId, List<String> requestedKeys) {
        Map<String, List<FluidPoint>> result = new LinkedHashMap<String, List<FluidPoint>>();
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return result;
        }
        String cleanBridge = bridgeId.trim();
        Map<String, Deque<FluidPoint>> bh = historyByBridge.get(cleanBridge);

        List<String> keysToReturn;
        if (requestedKeys != null && !requestedKeys.isEmpty()) {
            keysToReturn = new ArrayList<String>(requestedKeys.size());
            for (String k : requestedKeys) {
                if (k != null && !k.trim().isEmpty()) {
                    keysToReturn.add(k.trim());
                }
            }
        } else {
            keysToReturn = getPinnedKeys(cleanBridge);
        }

        for (String key : keysToReturn) {
            Deque<FluidPoint> deque = bh != null ? bh.get(key) : null;
            if (deque == null || deque.isEmpty()) {
                result.put(key, Collections.<FluidPoint>emptyList());
            } else {
                result.put(key, new ArrayList<FluidPoint>(deque));
            }
        }
        return result;
    }

    public synchronized void clearHistory() {
        historyByBridge.clear();
    }

    private void recordAmountsLocked(String bridgeId, Set<String> pinned, Map<String, Long> fluidAmounts, long ts) {
        for (String key : pinned) {
            Long amt = fluidAmounts.get(key);
            long value = amt != null ? Math.max(0L, amt.longValue()) : 0L;
            appendPointLocked(bridgeId, key, value, ts);
        }
    }

    private void appendPointLocked(String bridgeId, String key, long amount, long ts) {
        Map<String, Deque<FluidPoint>> bh = historyByBridge.get(bridgeId);
        if (bh == null) {
            bh = new LinkedHashMap<String, Deque<FluidPoint>>();
            historyByBridge.put(bridgeId, bh);
        }
        Deque<FluidPoint> deque = bh.get(key);
        if (deque == null) {
            deque = new ArrayDeque<FluidPoint>(MAX_HISTORY_POINTS + 1);
            bh.put(key, deque);
        }
        deque.addLast(new FluidPoint(ts, amount));
        while (deque.size() > MAX_HISTORY_POINTS) {
            deque.removeFirst();
        }
    }

    private void load() {
        if (file == null || !file.isFile()) {
            return;
        }
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            Map<String, List<String>> loaded = GSON.fromJson(r, PINS_MAP_TYPE);
            if (loaded != null) {
                pinsByBridge.clear();
                for (Map.Entry<String, List<String>> e : loaded.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    LinkedHashSet<String> set = new LinkedHashSet<String>();
                    for (String k : e.getValue()) {
                        if (k != null && !k.trim().isEmpty() && set.size() < MAX_PINS_PER_BRIDGE) {
                            set.add(k.trim());
                        }
                    }
                    if (!set.isEmpty()) {
                        pinsByBridge.put(e.getKey().trim(), set);
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to load fluid-pins.json: {}", e.getMessage());
            }
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        Map<String, List<String>> serializable = new LinkedHashMap<String, List<String>>();
        for (Map.Entry<String, LinkedHashSet<String>> e : pinsByBridge.entrySet()) {
            if (!e.getValue().isEmpty()) {
                serializable.put(e.getKey(), new ArrayList<String>(e.getValue()));
            }
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(serializable, PINS_MAP_TYPE, w);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to write fluid-pins.json.tmp: {}", e.getMessage());
            }
            return;
        }
        if (file.exists() && !file.delete()) {
            writeDirect(serializable);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            writeDirect(serializable);
            tmp.delete();
        }
    }

    private void writeDirect(Map<String, List<String>> serializable) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            GSON.toJson(serializable, PINS_MAP_TYPE, w);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to save fluid-pins.json: {}", e.getMessage());
            }
        }
    }
}
