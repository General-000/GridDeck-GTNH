package com.general000.griddeck.core.config;

import java.io.File;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.ServerLimits;

/**
 * Central Forge configuration for GridDeck Core ({@code config/griddeck.cfg}).
 * Supports runtime persistent toggle of extension enabled flags via {@code /gd ext enable|disable <id> persist}
 * and live reload of non-binding settings via {@code /gd config reload} / {@code platform.config.reload}.
 */
public final class CoreConfig {

    private Configuration config;
    private File configDir;

    public String bindHost = "127.0.0.1";
    public int port = 8090;
    public String publicHosts = "";
    public String trustedProxyIps = "";
    public String outboundAllowedHosts = "";
    public String backendWebsocketEndpoint = "";
    public boolean serverOnlyMode = false;
    /**
     * Only effective on singleplayer integrated server unless explicitly enabled by admin on dedicated server.
     * Defaults to false on dedicated servers (D-P0-2).
     */
    public boolean allowLocalNoAuth = false;
    public boolean allowSingleplayerLocalNoAuth = true;
    public boolean secureCookie = false;

    public ServerLimits serverLimits = new ServerLimits(TierLevel.L3, 524288, 1.0D, 64);

    public double defaultExtTickQuotaMs = 0.5D;
    public int defaultExtMaxTasks = 32;
    public long defaultContractTimeoutMs = 3000L;

    public boolean enablePerfLog = false;
    public int maxNetworksDisplayed = 16;
    public boolean serverConsoleEnabled = false;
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
            "[restart required] HTTP/WebSocket bind host (use 127.0.0.1 for local access, 0.0.0.0 for LAN/dedicated server). Non-loopback access ALSO requires listing the public hostname/IP in publicHosts.");
        this.port = config.getInt(
            "port",
            "core.network",
            8090,
            1024,
            65535,
            "[restart required] Single TCP port serving both HTTP and WebSocket /ws.");
        this.serverOnlyMode = config.getBoolean(
            "serverOnlyMode",
            "compat",
            false,
            "[restart required] When true, allows vanilla clients without GridDeck to join by skipping custom block/item/entity registration and silencing client sync packets for non-mod players.");

        loadLiveReloadableProperties();

        if (config.hasChanged()) {
            config.save();
        }
    }

    /**
     * Reloads live-reloadable settings from {@code config/griddeck.cfg} without restarting the server
     * or altering bind host/port/serverOnlyMode.
     */
    public synchronized Map<String, Object> reloadSafe() {
        if (config == null && configDir != null) {
            config = new Configuration(new File(configDir, "griddeck.cfg"));
        }
        if (config != null) {
            config.load();
            loadLiveReloadableProperties();
            if (config.hasChanged()) {
                config.save();
            }
        }
        return toOpsConfigMap();
    }

    private void loadLiveReloadableProperties() {
        this.publicHosts = config.getString(
            "publicHosts",
            "core.network",
            "",
            "[live reloadable] Comma-separated reverse-proxy hostnames or LAN IPs (optional :port) allowed in Host/Origin headers in addition to localhost/127.0.0.1/[::1] and explicit bindHost, e.g. \"grid.example.com,192.168.1.10:8090\".");
        this.trustedProxyIps = config.getString(
            "trustedProxyIps",
            "core.network",
            "",
            "[live reloadable] Comma-separated reverse-proxy TCP peer IPs trusted to supply X-Forwarded-For/X-Real-IP/X-Forwarded-Proto headers (empty = ignore all proxy headers).");
        this.outboundAllowedHosts = config.getString(
            "outboundAllowedHosts",
            "core.network",
            "",
            "[live reloadable] Comma-separated allowlist of host[:port] endpoints permitted for outbound HTTP or private-network LLM/Webhook requests, e.g. \"127.0.0.1:11434\" for local Ollama.");
        this.backendWebsocketEndpoint = config.getString(
            "backendWebsocketEndpoint",
            "core.network",
            "",
            "[live reloadable] Optional override WebSocket URL (leave empty to follow page host/protocol automatically).");
        this.allowLocalNoAuth = config.getBoolean(
            "allowLocalNoAuth",
            "core.auth",
            false,
            "[live reloadable] Dedicated server localhost no-auth switch. MUST stay false behind any reverse proxy.");
        this.allowSingleplayerLocalNoAuth = config.getBoolean(
            "allowSingleplayerLocalNoAuth",
            "core.auth",
            true,
            "[live reloadable] Allow one-click localhost login when running in singleplayer integrated server.");
        this.secureCookie = config.getBoolean(
            "secureCookie",
            "core.auth",
            false,
            "[live reloadable] Always set the Secure flag on session cookies (enable when serving GridDeck over HTTPS).");

        String maxTierStr = config.getString(
            "maxTier",
            "serverLimits",
            "L3",
            "[live reloadable] Hard cap on player-selectable tier preset (L1, L2, or L3).");
        int maxBps = config.getInt(
            "maxBytesPerSecPerSession",
            "serverLimits",
            524288,
            16384,
            16777216,
            "[live reloadable] Maximum outbound bytes/sec per WebSocket session.");
        double maxTickMs = config.getFloat(
            "maxTickBudgetMs",
            "serverLimits",
            1.0F,
            0.2F,
            15.0F,
            "[live reloadable] Global per-tick main-thread slicing budget in milliseconds.");
        int maxSubs = config.getInt(
            "maxSubscriptionsPerSession",
            "serverLimits",
            64,
            4,
            1024,
            "[live reloadable] Maximum simultaneous topic subscriptions / binary channels per session.");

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
            "[live reloadable] Default per-extension tick time budget in milliseconds.");
        this.defaultExtMaxTasks = config.getInt(
            "defaultExtMaxTasks",
            "core.quota",
            32,
            4,
            256,
            "[live reloadable] Default maximum scheduled tasks per extension.");
        this.defaultContractTimeoutMs = config.getInt(
            "defaultContractTimeoutMs",
            "core.contract",
            3000,
            50,
            60000,
            "[live reloadable] Default timeout (ms) for cross-extension contract calls.");

        this.enablePerfLog = config.getBoolean(
            "enablePerfLog",
            "core.ops",
            false,
            "[live reloadable] Write periodic performance summaries to logs/griddeck/perf-diagnostics.log.");
        this.maxNetworksDisplayed = config.getInt(
            "maxNetworksDisplayed",
            "core.ops",
            16,
            1,
            128,
            "[live reloadable] Maximum networks returned in multi-network selector.");
        this.serverConsoleEnabled = config.getBoolean(
            "serverConsoleEnabled",
            "core.ops",
            false,
            "[live reloadable] Allow OP users to execute server console commands from the Web Admin Console (defaults to false on dedicated servers for safety).");
        this.profilerDefaultDurationSec = config.getInt(
            "profilerDefaultDurationSec",
            "core.ops",
            30,
            5,
            300,
            "[live reloadable] Default sampling duration (seconds) for the built-in JVM hotspot profiler.");
        this.profilerMaxHistory = config.getInt(
            "profilerMaxHistory",
            "core.ops",
            50,
            5,
            100,
            "[live reloadable] Maximum number of JVM hotspot profiling reports retained in memory.");
        this.scanCadence = normalizeScanCadence(config.getString(
            "scanCadence",
            "core.ops",
            "5s",
            "[live reloadable] Background scan cadence preset: \"1s\", \"5s\", or \"paused\"."));
    }

    public synchronized Map<String, Object> toOpsConfigMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("bindHost", bindHost);
        m.put("port", Integer.valueOf(port));
        m.put("publicHosts", publicHosts == null ? "" : publicHosts);
        m.put("trustedProxyIps", trustedProxyIps == null ? "" : trustedProxyIps);
        m.put("outboundAllowedHosts", outboundAllowedHosts == null ? "" : outboundAllowedHosts);
        m.put("secureCookie", Boolean.valueOf(secureCookie));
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
                config.get("core.ops", "serverConsoleEnabled", false).set(this.serverConsoleEnabled);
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
        if (maxTickBudgetMs != null && Double.isFinite(maxTickBudgetMs.doubleValue())) {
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
        if (defaultExtTickQuotaMs != null && Double.isFinite(defaultExtTickQuotaMs.doubleValue())) {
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
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if ("1s".equals(t) || "5s".equals(t) || "paused".equals(t)) {
            return t;
        }
        return "5s";
    }

    public long scanCadenceMs() {
        String norm = normalizeScanCadence(scanCadence);
        if ("1s".equals(norm)) {
            return 1000L;
        }
        return 5000L;
    }

    public boolean isScanningPaused() {
        return "paused".equals(normalizeScanCadence(scanCadence));
    }

    public File getConfigDir() {
        return configDir;
    }

    /** Sets the config directory directly for headless unit tests where Forge Configuration cannot boot. */
    public synchronized void setConfigDirForTest(File configDir) {
        this.configDir = configDir;
    }

    public File getExtensionDataDir(String extId) {
        String safeExt = (extId == null || extId.trim().isEmpty()) ? "unknown" : extId.trim();
        File base = configDir != null
            ? new File(configDir, "griddeck")
            : new File(System.getProperty("java.io.tmpdir"), "griddeck-fallback");
        File dir = new File(new File(base, "ext"), safeExt);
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
            "[live reloadable] Enable or disable extension '" + extId + "' at startup (blocks remain registered when false).");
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
