package com.general000.griddeck.ext.ae.service;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Per-owner, per-bridgeId 54-slot physical encoded pattern buffer persisted atomically at
 * {@code config/griddeck/ext/ae/pattern-buffer.json} via {@link AtomicJsonStore}.
 *
 * <p>Conservation invariant: patterns are never duplicated or lost. Stash pre-reserves slot capacity
 * before touching {@code IInventory}, removes from interface, then commits to disk (rolling back on failure);
 * pop reserves the entry, inserts into interface, and deletes + persists ONLY on confirmed insertion
 * (propagating persistence errors instead of swallowing them).</p>
 */
public final class AePatternBufferStore {

    public static final int MAX_SLOTS = 54;

    public static final class BufferEntry {
        public String bufferId;
        public String owner;
        public String bridgeId;
        public String nbtBase64;
        public boolean craftable;
        public String primaryOutputName;
        public String primaryOutputKey;
        public String primaryOutputIconKey;
        public String sourceInterfaceId;
        public String sourceInterfaceName;
        public int sourceSlot;
        public long stashedAt;
        public List<AePatternInfo.StackRef> inputs = new ArrayList<AePatternInfo.StackRef>();
        public List<AePatternInfo.StackRef> outputs = new ArrayList<AePatternInfo.StackRef>();

        public Map<String, Object> toPublicMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("bufferId", bufferId);
            m.put("owner", owner);
            m.put("bridgeId", bridgeId);
            m.put("craftable", Boolean.valueOf(craftable));
            m.put("primaryOutputName", primaryOutputName != null ? primaryOutputName : "");
            m.put("primaryOutputKey", primaryOutputKey != null ? primaryOutputKey : "");
            m.put("primaryOutputIconKey", primaryOutputIconKey != null ? primaryOutputIconKey : "");
            m.put("sourceInterfaceId", sourceInterfaceId != null ? sourceInterfaceId : "");
            m.put("sourceInterfaceName", sourceInterfaceName != null ? sourceInterfaceName : "");
            m.put("sourceSlot", Integer.valueOf(sourceSlot));
            m.put("stashedAt", Long.valueOf(stashedAt));
            m.put("inputs", inputs != null ? inputs : Collections.<AePatternInfo.StackRef>emptyList());
            m.put("outputs", outputs != null ? outputs : Collections.<AePatternInfo.StackRef>emptyList());
            return m;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type STORE_MAP_TYPE = new TypeToken<Map<String, List<BufferEntry>>>() {}.getType();

    private final File file;
    private final Logger log;
    // Keyed by bucketKey(owner, bridgeId) -> ordered list of up to 54 BufferEntry records
    private final Map<String, List<BufferEntry>> buckets = new LinkedHashMap<String, List<BufferEntry>>();
    // In-flight bufferIds reserved for an active pop transaction (prevents concurrent double-pop duplication)
    private final Set<String> inFlightPopIds = new HashSet<String>();
    // In-flight stash capacity reservations per bucketKey (prevents 53/54 concurrent overflow!)
    private final Map<String, Integer> pendingStashSlots = new HashMap<String, Integer>();

    public AePatternBufferStore(File dataDir, Logger log) {
        this.file = dataDir != null ? new File(dataDir, "pattern-buffer.json") : null;
        this.log = log;
        load();
    }

    public static String normalizeOwner(String owner) {
        return (owner == null || owner.trim().isEmpty()) ? "_default" : owner.trim();
    }

    public synchronized boolean hasCapacity(String owner, String bridgeId) {
        String bKey = bucketKey(owner, bridgeId);
        return countLocked(bKey) + pendingLocked(bKey) < MAX_SLOTS;
    }

    public synchronized int count(String owner, String bridgeId) {
        return countLocked(bucketKey(owner, bridgeId));
    }

    public synchronized boolean isReservedForPop(String bufferId) {
        return bufferId != null && inFlightPopIds.contains(bufferId.trim());
    }

    /**
     * Atomically reserves 1 stash capacity slot BEFORE invoking {@code runOnMainThread} to prevent
     * concurrent 53/54 overflow races.
     */
    public synchronized boolean reserveStashSlot(String owner, String bridgeId) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String bKey = bucketKey(owner, bridgeId);
        int cur = countLocked(bKey);
        int pending = pendingLocked(bKey);
        if (cur + pending >= MAX_SLOTS) {
            return false;
        }
        pendingStashSlots.put(bKey, Integer.valueOf(pending + 1));
        return true;
    }

    /**
     * Releases a previously reserved stash capacity slot if extraction failed, timed out before start, or aborted.
     */
    public synchronized void releaseStashSlot(String owner, String bridgeId) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return;
        }
        releaseStashSlotLocked(bucketKey(owner, bridgeId));
    }

    /**
     * Commits a previously reserved stash slot with the extracted pattern and persists atomically to disk.
     * Consumes the reservation regardless of outcome; throws {@link IllegalStateException} on persistence failure.
     */
    public synchronized BufferEntry commitReservedStash(String owner, String bridgeId, BufferEntry entry) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String normOwner = normalizeOwner(owner);
        String cleanBridge = bridgeId.trim();
        String bKey = bucketKey(normOwner, cleanBridge);
        releaseStashSlotLocked(bKey);
        return stashInternalLocked(normOwner, cleanBridge, bKey, entry, false);
    }

    public synchronized List<Map<String, Object>> listPublic(String owner, String bridgeId) {
        List<BufferEntry> list = buckets.get(bucketKey(owner, bridgeId));
        if (list == null || list.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(list.size());
        for (BufferEntry e : list) {
            if (e != null) {
                out.add(e.toPublicMap());
            }
        }
        return out;
    }

    /**
     * Adds an already-extracted physical pattern into the owner's 54-slot buffer and persists atomically to disk.
     * Throws {@link IllegalStateException} if full or persistence fails (so caller can roll back).
     */
    public synchronized BufferEntry stash(String owner, String bridgeId, BufferEntry entry) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String normOwner = normalizeOwner(owner);
        String cleanBridge = bridgeId.trim();
        String bKey = bucketKey(normOwner, cleanBridge);
        return stashInternalLocked(normOwner, cleanBridge, bKey, entry, true);
    }

    private BufferEntry stashInternalLocked(String normOwner, String cleanBridge, String bKey, BufferEntry entry,
        boolean countPending) {
        if (entry == null || entry.nbtBase64 == null || entry.nbtBase64.trim().isEmpty()) {
            throw new IllegalArgumentException("样板 NBT 数据为空");
        }
        List<BufferEntry> list = buckets.get(bKey);
        if (list == null) {
            list = new ArrayList<BufferEntry>();
            buckets.put(bKey, list);
        }
        int effectiveUsed = list.size() + (countPending ? pendingLocked(bKey) : 0);
        if (effectiveUsed >= MAX_SLOTS) {
            if (list.isEmpty()) {
                buckets.remove(bKey);
            }
            throw new IllegalStateException("样板暂存区已满（上限 " + MAX_SLOTS + " 格）");
        }
        entry.bufferId = (entry.bufferId == null || entry.bufferId.trim().isEmpty())
            ? UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            : entry.bufferId.trim();
        entry.owner = normOwner;
        entry.bridgeId = cleanBridge;
        if (entry.stashedAt <= 0L) {
            entry.stashedAt = System.currentTimeMillis();
        }
        list.add(entry);
        try {
            saveOrThrow();
            return entry;
        } catch (RuntimeException ex) {
            list.remove(entry);
            if (list.isEmpty()) {
                buckets.remove(bKey);
            }
            throw ex;
        }
    }

    /**
     * Reserves a buffered pattern for an in-flight pop transaction without deleting it yet.
     * Prevents concurrent pop requests from duplicating the same buffered pattern.
     */
    public synchronized BufferEntry reserveForPop(String owner, String bridgeId, String bufferId) {
        if (bufferId == null || bufferId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bufferId");
        }
        String cleanId = bufferId.trim();
        if (inFlightPopIds.contains(cleanId)) {
            throw new IllegalStateException("该暂存样板正在取出中，请勿重复操作");
        }
        List<BufferEntry> list = buckets.get(bucketKey(owner, bridgeId));
        if (list == null) {
            return null;
        }
        for (BufferEntry e : list) {
            if (e != null && cleanId.equals(e.bufferId)) {
                inFlightPopIds.add(cleanId);
                return e;
            }
        }
        return null;
    }

    /**
     * Confirms a pop after physical insertion into the target ME Interface succeeded,
     * removing the entry from the buffer and persisting atomically to disk.
     * Throws {@link IllegalStateException} if disk persistence fails (never swallows errors silently).
     */
    public synchronized boolean confirmPop(String owner, String bridgeId, String bufferId) {
        if (bufferId == null) return false;
        String cleanId = bufferId.trim();
        inFlightPopIds.remove(cleanId);
        String bKey = bucketKey(owner, bridgeId);
        List<BufferEntry> list = buckets.get(bKey);
        if (list == null) {
            return false;
        }
        Iterator<BufferEntry> it = list.iterator();
        while (it.hasNext()) {
            BufferEntry e = it.next();
            if (e != null && cleanId.equals(e.bufferId)) {
                it.remove();
                if (list.isEmpty()) {
                    buckets.remove(bKey);
                }
                try {
                    saveOrThrow();
                } catch (RuntimeException persistErr) {
                    if (log != null) {
                        log.error("[ext.ae] CRITICAL: pattern {} popped into interface but failed persisting pattern-buffer.json: {}",
                            cleanId, persistErr.getMessage());
                    }
                    throw persistErr;
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Releases a pop reservation if target ME Interface insertion failed or timed out BEFORE execution,
     * leaving the pattern safely intact in the buffer.
     */
    public synchronized void abortPop(String bufferId) {
        if (bufferId != null) {
            inFlightPopIds.remove(bufferId.trim());
        }
    }

    private int countLocked(String bKey) {
        List<BufferEntry> list = buckets.get(bKey);
        return list == null ? 0 : list.size();
    }

    private int pendingLocked(String bKey) {
        Integer p = pendingStashSlots.get(bKey);
        return p != null ? p.intValue() : 0;
    }

    private void releaseStashSlotLocked(String bKey) {
        Integer p = pendingStashSlots.get(bKey);
        if (p == null) return;
        int next = p.intValue() - 1;
        if (next <= 0) {
            pendingStashSlots.remove(bKey);
        } else {
            pendingStashSlots.put(bKey, Integer.valueOf(next));
        }
    }

    private static String bucketKey(String owner, String bridgeId) {
        return normalizeOwner(owner) + "|" + (bridgeId == null ? "" : bridgeId.trim());
    }

    private void load() {
        if (file == null) {
            return;
        }
        try {
            Map<String, List<BufferEntry>> loaded = AtomicJsonStore.readJsonWithFallback(file, STORE_MAP_TYPE, GSON);
            if (loaded != null) {
                buckets.clear();
                for (Map.Entry<String, List<BufferEntry>> e : loaded.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null) continue;
                    List<BufferEntry> clean = new ArrayList<BufferEntry>();
                    for (BufferEntry item : e.getValue()) {
                        if (item != null && item.nbtBase64 != null && !item.nbtBase64.trim().isEmpty()) {
                            clean.add(item);
                            if (clean.size() >= MAX_SLOTS) break;
                        }
                    }
                    if (!clean.isEmpty()) {
                        buckets.put(e.getKey(), clean);
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to load pattern-buffer.json: {}", e.getMessage());
            }
        }
    }

    private void saveOrThrow() {
        if (file == null) {
            return;
        }
        try {
            AtomicJsonStore.writeJsonAtomic(file, buckets, GSON, true);
        } catch (IOException e) {
            throw new IllegalStateException("落盘 pattern-buffer.json 失败: " + e.getMessage(), e);
        }
    }
}
