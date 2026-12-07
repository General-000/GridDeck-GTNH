package com.general000.griddeck;

import java.io.File;

import net.minecraftforge.common.config.Configuration;

public final class GridDeckConfig {

    private static File configFile;

    public static boolean webEnabled = true;
    public static String bindHost = "127.0.0.1";
    public static int port = 8090;
    public static String publicUrl = "";
    public static boolean allowLocalNoAuth = true;
    public static int snapshotIntervalTicks = 20;
    public static int craftSimulationTimeoutSec = 15;

    private GridDeckConfig() {}

    public static void init(File file) {
        configFile = file;
        reload();
    }

    public static synchronized void reload() {
        if (configFile == null) {
            return;
        }
        Configuration cfg = new Configuration(configFile);
        try {
            cfg.load();
            webEnabled = cfg.getBoolean(
                "webEnabled",
                "web",
                true,
                "Enable the embedded GridDeck WebAE HTTP server.");
            bindHost = cfg.getString(
                "bindHost",
                "web",
                "127.0.0.1",
                "Bind host for the WebAE server. Use 127.0.0.1 for local-only testing, or 0.0.0.0 for LAN/server ports.");
            port = cfg.getInt(
                "port",
                "web",
                8090,
                1024,
                65535,
                "HTTP port for the WebAE console (e.g. 8090 locally or Pterodactyl spare port 50321).");
            publicUrl = cfg.getString(
                "publicUrl",
                "web",
                "",
                "Optional external URL shown to players in chat (e.g. http://gz1.040916.com:50321). Leave empty to auto-format.");
            allowLocalNoAuth = cfg.getBoolean(
                "allowLocalNoAuth",
                "auth",
                true,
                "Allow one-click local access without a login code when requests come from 127.0.0.1 / ::1.");
            snapshotIntervalTicks = cfg.getInt(
                "snapshotIntervalTicks",
                "ae",
                20,
                10,
                200,
                "Server ticks between AE2 network snapshot refreshes (20 ticks = 1 second).");
            craftSimulationTimeoutSec = cfg.getInt(
                "craftSimulationTimeoutSec",
                "ae",
                15,
                3,
                60,
                "Maximum seconds to wait for AE2 crafting simulation before timing out.");
        } finally {
            if (cfg.hasChanged()) {
                cfg.save();
            }
        }
    }

    public static String getDisplayUrl() {
        if (publicUrl != null && !publicUrl.trim().isEmpty()) {
            return publicUrl.trim();
        }
        String host = (bindHost == null || bindHost.trim().isEmpty() || "0.0.0.0".equals(bindHost.trim()))
            ? "127.0.0.1"
            : bindHost.trim();
        return "http://" + host + ":" + port;
    }

    public static File getConfigDir() {
        return configFile != null ? configFile.getParentFile() : new File("config");
    }
}
