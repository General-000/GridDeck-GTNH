package com.general000.griddeck.ae;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

import com.general000.griddeck.GridDeckMod;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * Persistent ring buffer of crafting orders submitted through GridDeck, surviving server restarts.
 */
public final class OrderHistoryStore {

    private static final int MAX_RECORDS = 100;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class OrderRecord {
        public long ts;
        public String bridgeId;
        public String itemKey;
        public String displayName;
        public String kind;
        public long amount;
        public String player;
        public String cpuName;
        public String craftingId;
    }

    private static final LinkedList<OrderRecord> RECORDS = new LinkedList<OrderRecord>();
    private static File historyFile;

    private OrderHistoryStore() {}

    public static synchronized void init(File configDir) {
        historyFile = new File(configDir, "griddeck-history.json");
        RECORDS.clear();
        if (!historyFile.isFile()) {
            return;
        }
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(historyFile), StandardCharsets.UTF_8)) {
            List<OrderRecord> loaded = GSON.fromJson(
                reader,
                new TypeToken<List<OrderRecord>>() {}.getType());
            if (loaded != null) {
                RECORDS.addAll(loaded);
                while (RECORDS.size() > MAX_RECORDS) {
                    RECORDS.removeLast();
                }
            }
        } catch (Exception e) {
            GridDeckMod.LOG.warn("Failed to load GridDeck order history", e);
        }
    }

    public static synchronized void record(String bridgeId, String itemKey, String displayName, String kind,
        long amount, String player, String cpuName, String craftingId) {
        OrderRecord rec = new OrderRecord();
        rec.ts = System.currentTimeMillis();
        rec.bridgeId = bridgeId;
        rec.itemKey = itemKey;
        rec.displayName = displayName;
        rec.kind = kind;
        rec.amount = amount;
        rec.player = player != null ? player : "unknown";
        rec.cpuName = cpuName != null ? cpuName : "自动";
        rec.craftingId = craftingId;
        RECORDS.addFirst(rec);
        while (RECORDS.size() > MAX_RECORDS) {
            RECORDS.removeLast();
        }
        save();
    }

    public static synchronized List<OrderRecord> listForBridge(String bridgeId, int limit) {
        List<OrderRecord> out = new ArrayList<OrderRecord>();
        for (OrderRecord r : RECORDS) {
            if (bridgeId == null || bridgeId.equals(r.bridgeId)) {
                out.add(r);
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static void save() {
        if (historyFile == null) {
            return;
        }
        try {
            File parent = historyFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (OutputStreamWriter writer = new OutputStreamWriter(
                new FileOutputStream(historyFile),
                StandardCharsets.UTF_8)) {
                GSON.toJson(RECORDS, writer);
            }
        } catch (Exception e) {
            GridDeckMod.LOG.warn("Failed to save GridDeck order history", e);
        }
    }
}
