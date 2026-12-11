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
    public String backendWebsocketEndpoint = "";
    /**
     * Only effective on singleplayer integrated server unless explicitly enabled by admin on dedicated server.
     * Defaults to false on dedicated servers (D-P0-2).
     */
    public boolean allowLocalNoAuth = false;
    public boolean allowSingleplayerLocalNoAuth = true;

    public ServerLimits serverLimits = new ServerLimits(TierLevel.L3, 524288, 2.0D, 64);

    public double defaultExtTickQuotaMs = 1.0D;
    public int defaultExtMaxTasks = 32;
    public long defaultContractTimeoutMs = 3000L;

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
        this.backendWebsocketEndpoint = config.getString(
            "backendWebsocketEndpoint",
            "core.network",
            "",
            "Optional override WebSocket URL (leave empty to follow page host/protocol automatically).");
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
            2.0F,
            0.5F,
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
            1.0F,
            0.2F,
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

        if (config.hasChanged()) {
            config.save();
        }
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
