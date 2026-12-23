package com.general000.griddeck.core.config;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.ServerLimits;

/**
 * Central Forge configuration for GridDeck Core ({@code config/griddeck.cfg}).
 * Supports runtime persistent toggle of extension enabled flags via {@code /gd ext enable|disable <id> persist}.
 */
public final class CoreConfig {

    private Configuration config;
    private File configDir;

    public String bindHost = "127.0.0.1";
    public int port = 8090;
    public String publicHosts = "";
    public String backendWebsocketEndpoint = "";
    public boolean serverOnlyMode = false;
    /**
     * Only effective on singleplayer integrated server unless explicitly enabled by admin on dedicated server.
     * Defaults to false on dedicated servers (D-P0-2).
     */
    public boolean allowLocalNoAuth = false;
    public boolean allowSingleplayerLocalNoAuth = true;

    public ServerLimits serverLimits = new ServerLimits(TierLevel.L3, 524288, 1.0D, 64);

    public double defaultExtTickQuotaMs = 0.5D;
    public int defaultExtMaxTasks = 32;
    public long defaultContractTimeoutMs = 3000L;

    public boolean enablePerfLog = false;
    public int maxNetworksDisplayed = 16;
    public boolean serverConsoleEnabled = true;
    public int profilerDefaultDurationSec = 30;
    public int profilerMaxHistory = 50;
    public String scanCadence = "5s";

    private final Map<String, Boolean> extensionEnabledDefaults = new ConcurrentHashMap<String, Boolean>();

    public synchronized void load(File configDir) {
        this.configDir = configDir;
        File cfgFile = new File(configDir, "griddeck.cfg");
        this.config = new Configuration(cfgFile);
        this.config.load();

        this.bindHost = config.getString(
            "bindHost",
            "core.network",
            "127.0.0.1",
            "HTTP/WebSocket bind host (use 127.0.0.1 for local testing, 0.0.0.0 for LAN/dedicated server).");
        this.port = config.getInt(
            "port",
            "core.network",
            8090,
            1024,
            65535,
            "Single TCP port serving both HTTP and WebSocket /ws.");
        this.publicHosts = config.getString(
            "publicHosts",
            "core.network",
            "",
            "Comma-separated reverse-proxy hostnames or LAN IPs allowed in Host/Origin headers in addition to localhost/127.0.0.1/[::1] and explicit bindHost, e.g. \"grid.example.com,192.168.1.10\".");
        this.backendWebsocketEndpoint = config.getString(
            "backendWebsocketEndpoint",
            "core.network",
            "",
            "Optional override WebSocket URL (leave empty to follow page host/protocol automatically).");
        this.serverOnlyMode = config.getBoolean(
            "serverOnlyMode",
            "compat",
            false,
            "When true, allows vanilla clients without GridDeck to join by skipping custom block/item/entity registration and silencing client sync packets for non-mod players.");
        this.allowLocalNoAuth = config.getBoolean(
            "allowLocalNoAuth",
            "core.auth",
            false,
            "Dedicated server localhost no-auth switch. MUST stay false behind any reverse proxy.");
        this.allowSingleplayerLocalNoAuth = config.getBoolean(
            "allowSingleplayerLocalNoAuth",
            "core.auth",
            true,
            "Allow one-click localhost login when running in singleplayer integrated server.");

        String maxTierStr = config.getString(
            "maxTier",
            "serverLimits",
            "L3",
            "Hard cap on player-selectable tier preset (L1, L2, or L3).");
        int maxBps = config.getInt(
            "maxBytesPerSecPerSession",
            "serverLimits",
            524288,
            16384,
            16777216,
            "Maximum outbound bytes/sec per WebSocket session.");
        double maxTickMs = config.getFloat(
            "maxTickBudgetMs",
            "serverLimits",
            1.0F,
            0.2F,
            15.0F,
            "Global per-tick main-thread slicing budget in milliseconds.");
        int maxSubs = config.getInt(
            "maxSubscriptionsPerSession",
            "serverLimits",
            64,
            4,
            1024,
            "Maximum simultaneous topic subscriptions / binary channels per session.");

        this.serverLimits = new ServerLimits(
            TierLevel.parseOrDefault(maxTierStr, TierLevel.L3),
            maxBps,
            maxTickMs,
            maxSubs);

        this.defaultExtTickQuotaMs = config.getFloat(
            "defaultExtTickQuotaMs",
            "core.quota",
            0.5F,
            0.1F,
            10.0F,
            "Default per-extension tick time budget in milliseconds.");
        this.defaultExtMaxTasks = config.getInt(
            "defaultExtMaxTasks",
            "core.quota",
            32,
            4,
            256,
            "Default maximum scheduled tasks per extension.");
        this.defaultContractTimeoutMs = config.getInt(
            "defaultContractTimeoutMs",
            "core.contract",
            3000,
            50,
            60000,
            "Default timeout (ms) for cross-extension contract calls.");

        this.enablePerfLog = config.getBoolean(
            "enablePerfLog",
            "core.ops",
            false,
            "Write periodic performance summaries to logs/griddeck/perf-diagnostics.log.");
        this.maxNetworksDisplayed = config.getInt(
            "maxNetworksDisplayed",
            "core.ops",
            16,
            1,
            128,
            "Maximum networks returned in multi-network selector.");
        this.serverConsoleEnabled = config.getBoolean(
            "serverConsoleEnabled",
            "core.ops",
            true,
            "Allow OP users to execute server console commands from the Web Admin Console.");
        this.profilerDefaultDurationSec = config.getInt(
            "profilerDefaultDurationSec",
            "core.ops",
            30,
            5,
            300,
            "Default sampling duration (seconds) for the built-in JVM hotspot profiler.");
        this.profilerMaxHistory = config.getInt(
            "profilerMaxHistory",
            "core.ops",
            50,
            5,
            100,
            "Maximum number of JVM hotspot profiling reports retained in memory.");
        this.scanCadence = normalizeScanCadence(config.getString(
            "scanCadence",
            "core.ops",
            "5s",
            "Background scan cadence preset: \"1s\", \"5s\", or \"paused\"."));

        if (config.hasChanged()) {
            config.save();
        }
    }

    public synchronized java.util.Map<String, Object> toOpsConfigMap() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("bindHost", bindHost);
        m.put("port", Integer.valueOf(port));
        m.put("publicHosts", publicHosts == null ? "" : publicHosts);
        m.put("serverOnlyMode", Boolean.valueOf(serverOnlyMode));
        m.put("scanCadence", normalizeScanCadence(scanCadence));
        m.put("enablePerfLog", Boolean.valueOf(enablePerfLog));
        m.put("maxNetworksDisplayed", Integer.valueOf(maxNetworksDisplayed));
        m.put("serverConsoleEnabled", Boolean.valueOf(serverConsoleEnabled));
        m.put("profilerDefaultDurationSec", Integer.valueOf(profilerDefaultDurationSec));
        m.put("profilerMaxHistory", Integer.valueOf(profilerMaxHistory));
        m.put("maxTickBudgetMs", Double.valueOf(serverLimits.maxTickBudgetMs));
        m.put("defaultExtTickQuotaMs", Double.valueOf(defaultExtTickQuotaMs));
        m.put("maxTier", serverLimits.maxTier.name());
        return m;
    }

    public synchronized void updateOpsSettings(Boolean perfLog, Integer maxNets, Boolean consoleEnabled,
        Integer profDurSec) {
        updateOpsSettings(perfLog, maxNets, consoleEnabled, profDurSec, null, null, null);
    }

    public synchronized void updateOpsSettings(Boolean perfLog, Integer maxNets, Boolean consoleEnabled,
        Integer profDurSec, String scanCadence, Double maxTickBudgetMs, Double defaultExtTickQuotaMs) {
        if (perfLog != null) {
            this.enablePerfLog = perfLog.booleanValue();
            if (config != null) {
                config.get("core.ops", "enablePerfLog", false).set(this.enablePerfLog);
            }
        }
        if (maxNets != null) {
            this.maxNetworksDisplayed = Math.max(1, Math.min(128, maxNets.intValue()));
            if (config != null) {
                config.get("core.ops", "maxNetworksDisplayed", 16).set(this.maxNetworksDisplayed);
            }
        }
        if (consoleEnabled != null) {
            this.serverConsoleEnabled = consoleEnabled.booleanValue();
            if (config != null) {
                config.get("core.ops", "serverConsoleEnabled", true).set(this.serverConsoleEnabled);
            }
        }
        if (profDurSec != null) {
            this.profilerDefaultDurationSec = Math.max(5, Math.min(300, profDurSec.intValue()));
            if (config != null) {
                config.get("core.ops", "profilerDefaultDurationSec", 30).set(this.profilerDefaultDurationSec);
            }
        }
        if (scanCadence != null) {
            this.scanCadence = normalizeScanCadence(scanCadence);
            if (config != null) {
                config.get("core.ops", "scanCadence", "5s").set(this.scanCadence);
            }
        }
        if (maxTickBudgetMs != null) {
            double clamped = Math.max(0.2D, Math.min(15.0D, maxTickBudgetMs.doubleValue()));
            this.serverLimits = new ServerLimits(
                serverLimits.maxTier,
                serverLimits.maxBytesPerSecPerSession,
                clamped,
                serverLimits.maxSubscriptionsPerSession);
            if (config != null) {
                config.get("serverLimits", "maxTickBudgetMs", 1.0D).set(clamped);
            }
        }
        if (defaultExtTickQuotaMs != null) {
            double clamped = Math.max(0.1D, Math.min(10.0D, defaultExtTickQuotaMs.doubleValue()));
            this.defaultExtTickQuotaMs = clamped;
            if (config != null) {
                config.get("core.quota", "defaultExtTickQuotaMs", 0.5D).set(clamped);
            }
        }
        if (config != null && config.hasChanged()) {
            config.save();
        }
    }

    public static String normalizeScanCadence(String raw) {
        if (raw == null) {
            return "5s";
        }
        String t = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if ("1s".equals(t) || "5s".equals(t) || "paused".equals(t)) {
            return t;
        }
        return "5s";
    }

    public File getConfigDir() {
        return configDir;
    }

    public File getExtensionDataDir(String extId) {
        File dir = new File(new File(new File(configDir, "griddeck"), "ext"), extId);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return dir;
    }

    public synchronized boolean isExtensionEnabledInConfig(String extId, boolean defaultEnabled) {
        Boolean cached = extensionEnabledDefaults.get(extId);
        if (cached != null) {
            return cached.booleanValue();
        }
        if (config == null) {
            return defaultEnabled;
        }
        boolean val = config.getBoolean(
            "enabled",
            "ext." + extId,
            defaultEnabled,
            "Enable or disable extension '" + extId + "' at startup (blocks remain registered when false).");
        if (config.hasChanged()) {
            config.save();
        }
        extensionEnabledDefaults.put(extId, Boolean.valueOf(val));
        return val;
    }

    public synchronized void persistExtensionEnabled(String extId, boolean enabled) {
        extensionEnabledDefaults.put(extId, Boolean.valueOf(enabled));
        if (config == null) {
            return;
        }
        Property prop = config.get("ext." + extId, "enabled", enabled);
        prop.set(enabled);
        config.save();
    }
}
