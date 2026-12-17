package com.general000.griddeck.ext.vehicle.service;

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
 * Persists OP-configurable global quotas &amp; energy policy for {@code ext.vehicle}
 * at {@code config/griddeck/ext/vehicle/settings.json}.
 */
public final class VehicleSettingsStore {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final class Data {
        public int maxDronesPerPlayer = 4;
        public int maxDronesGlobal = 16;
        public int maxMobileRadius = 18;
        public int maxCommandDistance = 256;
        public boolean infiniteEnergy = false;

        public Data copy() {
            Data d = new Data();
            d.maxDronesPerPlayer = maxDronesPerPlayer;
            d.maxDronesGlobal = maxDronesGlobal;
            d.maxMobileRadius = maxMobileRadius;
            d.maxCommandDistance = maxCommandDistance;
            d.infiniteEnergy = infiniteEnergy;
            return d;
        }
    }

    private final File file;
    private final Logger log;
    private final Data data = new Data();

    public VehicleSettingsStore(File dataDir, Logger log) {
        this.file = dataDir != null ? new File(dataDir, "settings.json") : null;
        this.log = log;
        load();
    }

    public synchronized Data snapshot() {
        return data.copy();
    }

    public synchronized Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("maxDronesPerPlayer", Integer.valueOf(data.maxDronesPerPlayer));
        m.put("maxDronesGlobal", Integer.valueOf(data.maxDronesGlobal));
        m.put("maxMobileRadius", Integer.valueOf(data.maxMobileRadius));
        m.put("maxCommandDistance", Integer.valueOf(data.maxCommandDistance));
        m.put("infiniteEnergy", Boolean.valueOf(data.infiniteEnergy));
        return m;
    }

    public synchronized Data update(Integer maxPerPlayer, Integer maxGlobal, Integer maxMobileR,
        Integer maxCmdDist, Boolean infiniteEnergy) {
        if (maxPerPlayer != null) {
            data.maxDronesPerPlayer = clamp(maxPerPlayer.intValue(), 1, 16);
        }
        if (maxGlobal != null) {
            data.maxDronesGlobal = clamp(maxGlobal.intValue(), 1, 64);
        }
        if (maxMobileR != null) {
            data.maxMobileRadius = clamp(maxMobileR.intValue(), 6, 32);
        }
        if (maxCmdDist != null) {
            data.maxCommandDistance = clamp(maxCmdDist.intValue(), 32, 1024);
        }
        if (infiniteEnergy != null) {
            data.infiniteEnergy = infiniteEnergy.booleanValue();
        }
        save();
        return data.copy();
    }

    private void load() {
        if (file == null || !file.isFile()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            Data loaded = GSON.fromJson(r, Data.class);
            if (loaded != null) {
                data.maxDronesPerPlayer = clamp(loaded.maxDronesPerPlayer, 1, 16);
                data.maxDronesGlobal = clamp(loaded.maxDronesGlobal, 1, 64);
                data.maxMobileRadius = clamp(loaded.maxMobileRadius, 6, 32);
                data.maxCommandDistance = clamp(loaded.maxCommandDistance, 32, 1024);
                data.infiniteEnergy = loaded.infiniteEnergy;
            }
        } catch (Exception e) {
            if (log != null) log.warn("[ext.vehicle] Failed to load settings.json: {}", e.getMessage());
        }
    }

    private void save() {
        if (file == null) return;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
                GSON.toJson(data, w);
            }
        } catch (Exception e) {
            if (log != null) log.warn("[ext.vehicle] Failed to save settings.json: {}", e.getMessage());
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
