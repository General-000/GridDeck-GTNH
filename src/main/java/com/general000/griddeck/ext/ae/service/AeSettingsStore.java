package com.general000.griddeck.ext.ae.service;

import java.io.File;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Persists extension-scoped AE settings to {@code config/griddeck/ext/ae/settings.json}.
 * Default: {@code requirePhysicalTerminal = true} (strict physical terminal gating, OP-overridable).
 */
public final class AeSettingsStore {

    public static final class SettingsData {
        public boolean requirePhysicalTerminal = true;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final File file;
    private final Logger log;
    private volatile SettingsData data = new SettingsData();

    public AeSettingsStore(File dataDir, Logger log) {
        this.file = new File(dataDir, "settings.json");
        this.log = log;
        load();
    }

    public boolean isRequirePhysicalTerminal() {
        return data.requirePhysicalTerminal;
    }

    public synchronized void setRequirePhysicalTerminal(boolean require) {
        SettingsData next = new SettingsData();
        next.requirePhysicalTerminal = require;
        this.data = next;
        save();
    }

    private void load() {
        if (file == null) {
            return;
        }
        try {
            SettingsData loaded = AtomicJsonStore.readJsonWithFallback(file, SettingsData.class, GSON);
            if (loaded != null) {
                this.data = loaded;
            }
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to load settings.json: {}", e.getMessage());
            }
        }
    }

    private void save() {
        if (file == null) {
            return;
        }
        try {
            AtomicJsonStore.writeJsonAtomic(file, data, GSON, true);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to save settings.json: {}", e.getMessage());
            }
        }
    }
}
