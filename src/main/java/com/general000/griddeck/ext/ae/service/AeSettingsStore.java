package com.general000.griddeck.ext.ae.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;

import org.apache.logging.log4j.Logger;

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
        if (!file.isFile()) {
            return;
        }
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            SettingsData loaded = GSON.fromJson(r, SettingsData.class);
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
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(data, w);
        } catch (Exception e) {
            if (log != null) {
                log.warn("[ext.ae] Failed to write settings.json.tmp: {}", e.getMessage());
            }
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
            if (log != null) {
                log.warn("[ext.ae] Failed to save settings.json: {}", e.getMessage());
            }
        }
    }
}
