package com.general000.griddeck.ext.rts.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Persists global server-wide {@code ext.rts} hard limits in {@code config/griddeck/ext/rts/settings.json}.
 * Never stores per-world node coordinates (those live strictly in per-save index files per D5-B).
 */
public final class RtsSettingsStore {

    public static final class Data {
        public int maxRadius = 64;
        public int maxMobileRadius = 24;
        public int maxForcedChunksPerNode = 25;
        public int maxForcedChunksGlobal = 64;
        public boolean allowPersistentChunkLoading = true;
        public int sessionBinaryBudgetBytesPerSec = 81_920; // 80 KiB/s conservative RTS share
        public boolean requireNodeToolModules = true;
        public boolean allowRemoteMaintenanceFix = false;
        public int maxBatchControlCount = 64;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final File file;
    private final Logger log;
    private volatile Data data = new Data();

    public RtsSettingsStore(File dataDir, Logger log) {
        this.file = new File(dataDir, "settings.json");
        this.log = log;
        load();
    }

    public Data snapshot() {
        return data;
    }

    public Map<String, Object> toMap() {
        Data d = this.data;
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("maxRadius", Integer.valueOf(d.maxRadius));
        m.put("maxMobileRadius", Integer.valueOf(d.maxMobileRadius));
        m.put("maxForcedChunksPerNode", Integer.valueOf(d.maxForcedChunksPerNode));
        m.put("maxForcedChunksGlobal", Integer.valueOf(d.maxForcedChunksGlobal));
        m.put("allowPersistentChunkLoading", Boolean.valueOf(d.allowPersistentChunkLoading));
        m.put("sessionBinaryBudgetBytesPerSec", Integer.valueOf(d.sessionBinaryBudgetBytesPerSec));
        m.put("requireNodeToolModules", Boolean.valueOf(d.requireNodeToolModules));
        m.put("allowRemoteMaintenanceFix", Boolean.valueOf(d.allowRemoteMaintenanceFix));
        m.put("maxBatchControlCount", Integer.valueOf(d.maxBatchControlCount));
        return m;
    }

    public synchronized Data update(Integer maxRadius, Integer maxForcedPerNode, Integer maxForcedGlobal,
        Boolean allowPersistent, Integer sessionBudgetBps, Boolean requireModules, Boolean allowRemoteFix,
        Integer maxBatchControl) {
        Data cur = this.data;
        Data next = new Data();
        next.maxRadius = maxRadius != null ? clamp(maxRadius.intValue(), 8, 64) : cur.maxRadius;
        next.maxMobileRadius = cur.maxMobileRadius;
        next.maxForcedChunksPerNode = maxForcedPerNode != null ? clamp(maxForcedPerNode.intValue(), 0, 81) : cur.maxForcedChunksPerNode;
        next.maxForcedChunksGlobal = maxForcedGlobal != null ? clamp(maxForcedGlobal.intValue(), 0, 256) : cur.maxForcedChunksGlobal;
        next.allowPersistentChunkLoading = allowPersistent != null ? allowPersistent.booleanValue() : cur.allowPersistentChunkLoading;
        next.sessionBinaryBudgetBytesPerSec = sessionBudgetBps != null ? clamp(sessionBudgetBps.intValue(), 16_384, 393_216) : cur.sessionBinaryBudgetBytesPerSec;
        next.requireNodeToolModules = requireModules != null ? requireModules.booleanValue() : cur.requireNodeToolModules;
        next.allowRemoteMaintenanceFix = allowRemoteFix != null ? allowRemoteFix.booleanValue() : cur.allowRemoteMaintenanceFix;
        next.maxBatchControlCount = maxBatchControl != null ? clamp(maxBatchControl.intValue(), 1, 128) : cur.maxBatchControlCount;
        this.data = next;
        save();
        return next;
    }

    private void load() {
        if (!file.isFile()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            Data loaded = GSON.fromJson(r, Data.class);
            if (loaded != null) {
                loaded.maxRadius = clamp(loaded.maxRadius, 8, 64);
                loaded.maxMobileRadius = clamp(loaded.maxMobileRadius, 4, 32);
                loaded.maxForcedChunksPerNode = clamp(loaded.maxForcedChunksPerNode, 0, 81);
                loaded.maxForcedChunksGlobal = clamp(loaded.maxForcedChunksGlobal, 0, 256);
                loaded.sessionBinaryBudgetBytesPerSec = clamp(loaded.sessionBinaryBudgetBytesPerSec, 16_384, 393_216);
                loaded.maxBatchControlCount = clamp(loaded.maxBatchControlCount <= 0 ? 64 : loaded.maxBatchControlCount, 1, 128);
                this.data = loaded;
            }
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to load settings.json: {}", e.getMessage());
        }
    }

    private void save() {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(data, w);
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to write settings.json.tmp: {}", e.getMessage());
            return;
        }
        if (file.exists() && !file.delete()) {
            writeDirect();
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            writeDirect();
            tmp.delete();
        }
    }

    private void writeDirect() {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            GSON.toJson(data, w);
        } catch (Exception e) {
            if (log != null) log.warn("[ext.rts] Failed to save settings.json: {}", e.getMessage());
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
