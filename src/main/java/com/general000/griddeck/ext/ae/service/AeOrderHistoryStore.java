package com.general000.griddeck.ext.ae.service;

import java.io.File;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.ext.ae.model.AeOrderRecord;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Persists AE2 crafting order history to {@code config/griddeck/ext/ae/order-history.json} (bounded to 200 entries).
 */
public final class AeOrderHistoryStore {

    public static final int DEFAULT_MAX_RECORDS = 200;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type LIST_TYPE = new TypeToken<List<AeOrderRecord>>() {}.getType();

    private final File file;
    private final Logger log;
    private final int maxRecords;
    private final LinkedList<AeOrderRecord> records = new LinkedList<AeOrderRecord>();

    public AeOrderHistoryStore(File dataDir, Logger log) {
        this(dataDir, log, DEFAULT_MAX_RECORDS);
    }

    public AeOrderHistoryStore(File dataDir, Logger log, int maxRecords) {
        this.file = new File(dataDir, "order-history.json");
        this.log = log;
        this.maxRecords = Math.max(10, maxRecords);
        load();
    }

    public synchronized void record(AeOrderRecord entry) {
        if (entry == null) return;
        records.addFirst(entry);
        while (records.size() > maxRecords) {
            records.removeLast();
        }
        save();
    }

    public synchronized List<AeOrderRecord> list(String bridgeId, int limit) {
        int cap = Math.max(1, Math.min(maxRecords, limit <= 0 ? 50 : limit));
        boolean filterBridge = bridgeId != null && !bridgeId.trim().isEmpty();
        List<AeOrderRecord> out = new ArrayList<AeOrderRecord>(Math.min(cap, records.size()));
        for (AeOrderRecord r : records) {
            if (filterBridge && !bridgeId.equals(r.bridgeId)) {
                continue;
            }
            out.add(r);
            if (out.size() >= cap) {
                break;
            }
        }
        return Collections.unmodifiableList(out);
    }

    public synchronized int size() {
        return records.size();
    }

    private void load() {
        if (file == null) return;
        try {
            List<AeOrderRecord> loaded = AtomicJsonStore.readJsonWithFallback(file, LIST_TYPE, GSON);
            if (loaded != null) {
                records.clear();
                for (AeOrderRecord item : loaded) {
                    if (item != null) {
                        records.add(item);
                        if (records.size() >= maxRecords) break;
                    }
                }
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to load order-history.json: {}", e.getMessage());
            }
        }
    }

    private void save() {
        if (file == null) return;
        try {
            AtomicJsonStore.writeJsonAtomic(file, records, GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to save order-history.json: {}", e.getMessage());
            }
        }
    }
}
