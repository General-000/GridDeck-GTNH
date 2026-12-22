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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Per-owner, per-bridgeId 54-slot physical encoded pattern buffer persisted at
 * {@code config/griddeck/ext/ae/pattern-buffer.json}.
 *
 * <p>Conservation invariant: patterns are never duplicated. Stash removes from interface then inserts
 * into buffer (with rollback on failure); pop reserves the entry, inserts into interface, and deletes
 * from buffer ONLY on confirmed insertion.</p>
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

    public AePatternBufferStore(File dataDir, Logger log) {
        this.file = dataDir != null ? new File(dataDir, "pattern-buffer.json") : null;
        this.log = log;
        load();
    }

    public static String normalizeOwner(String owner) {
        return (owner == null || owner.trim().isEmpty()) ? "_default" : owner.trim();
    }

    public synchronized boolean hasCapacity(String owner, String bridgeId) {
        return count(owner, bridgeId) < MAX_SLOTS;
    }

    public synchronized int count(String owner, String bridgeId) {
        List<BufferEntry> list = buckets.get(bucketKey(owner, bridgeId));
        return list == null ? 0 : list.size();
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
     * Adds an already-extracted physical pattern into the owner's 54-slot buffer and persists to disk.
     * Throws {@link IllegalStateException} if full or persistence fails (so caller can roll back).
     */
    public synchronized BufferEntry stash(String owner, String bridgeId, BufferEntry entry) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        if (entry == null || entry.nbtBase64 == null || entry.nbtBase64.trim().isEmpty()) {
            throw new IllegalArgumentException("样板 NBT 数据为空");
        }
        String normOwner = normalizeOwner(owner);
        String cleanBridge = bridgeId.trim();
        String bKey = bucketKey(normOwner, cleanBridge);
        List<BufferEntry> list = buckets.get(bKey);
        if (list == null) {
            list = new ArrayList<BufferEntry>();
            buckets.put(bKey, list);
        }
        if (list.size() >= MAX_SLOTS) {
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
     * removing the entry from the buffer and persisting to disk.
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
                saveBestEffort();
                return true;
            }
        }
        return false;
    }

    /**
     * Releases a pop reservation if target ME Interface insertion failed or threw, leaving the
     * pattern safely intact in the buffer.
     */
    public synchronized void abortPop(String bufferId) {
        if (bufferId != null) {
            inFlightPopIds.remove(bufferId.trim());
        }
    }

    private static String bucketKey(String owner, String bridgeId) {
        return normalizeOwner(owner) + "|" + (bridgeId == null ? "" : bridgeId.trim());
    }

    private void load() {
        if (file == null || !file.isFile()) {
            return;
        }
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            Map<String, List<BufferEntry>> loaded = GSON.fromJson(r, STORE_MAP_TYPE);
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
        File parent = file.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new IllegalStateException("无法创建暂存区存储目录: " + parent.getAbsolutePath());
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(buckets, STORE_MAP_TYPE, w);
        } catch (Exception e) {
            throw new IllegalStateException("写入 pattern-buffer.json 失败: " + e.getMessage(), e);
        }
        if (file.exists() && !file.delete()) {
            try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                GSON.toJson(buckets, STORE_MAP_TYPE, w);
            } catch (Exception e) {
                tmp.delete();
                throw new IllegalStateException("覆盖 pattern-buffer.json 失败: " + e.getMessage(), e);
            }
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                GSON.toJson(buckets, STORE_MAP_TYPE, w);
            } catch (Exception e) {
                tmp.delete();
                throw new IllegalStateException("落盘 pattern-buffer.json 失败: " + e.getMessage(), e);
            }
            tmp.delete();
        }
    }

    private void saveBestEffort() {
        try {
            saveOrThrow();
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to persist pattern-buffer.json: {}", e.getMessage());
            }
        }
    }
}
