package com.general000.griddeck;

import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.GridDeckCore;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.network.NetworkCheckHandler;
import cpw.mods.fml.relauncher.Side;

@Mod(
    modid = GridDeckMod.MODID,
    name = GridDeckMod.NAME,
    version = Tags.VERSION,
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "*")
public final class GridDeckMod {

    public static final String MODID = "griddeck";
    public static final String NAME = "GridDeck";
    public static final Logger LOG = LogManager.getLogger(NAME);

    @Mod.Instance(MODID)
    public static GridDeckMod instance;

    @SidedProxy(
        clientSide = "com.general000.griddeck.ClientProxy",
        serverSide = "com.general000.griddeck.CommonProxy")
    public static CommonProxy proxy;

    private GridDeckCore core;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        this.core = new GridDeckCore(LOG, Tags.VERSION);
        this.core.onPreInit(event.getModConfigurationDirectory(), GridDeckMod.class.getClassLoader());
        proxy.onPreInit();
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        this.core.onInit();
        proxy.onInit();
    }

    @Mod.EventHandler
    public void serverStarting(FMLServerStartingEvent event) {
        this.core.onServerStarting(event);
    }

    @Mod.EventHandler
    public void serverStopping(FMLServerStoppingEvent event) {
        if (this.core != null) {
            this.core.onServerStopping();
        }
    }

    @Mod.EventHandler
    public void serverStopped(FMLServerStoppedEvent event) {
        if (this.core != null) {
            this.core.onServerStopped();
        }
    }

    @NetworkCheckHandler
    public boolean checkModLists(Map<String, String> remoteMods, Side remoteSide) {
        return isRemoteCompatible(
            remoteMods,
            remoteSide,
            core != null && core.getConfig() != null && core.getConfig().serverOnlyMode);
    }

    public static boolean isRemoteCompatible(Map<String, String> remoteMods, Side remoteSide, boolean serverOnlyMode) {
        String remoteVer = remoteMods != null ? remoteMods.get(MODID) : null;
        if (remoteSide == Side.CLIENT) {
            if (serverOnlyMode) {
                return true;
            }
            return isCompatibleVersion(remoteVer);
        }
        if (remoteSide == Side.SERVER) {
            if (remoteVer == null) {
                return true;
            }
            return isCompatibleVersion(remoteVer);
        }
        return serverOnlyMode || isCompatibleVersion(remoteVer);
    }

    private static boolean isCompatibleVersion(String ver) {
        return isCompatibleVersion(ver, Tags.VERSION);
    }

    public static boolean isCompatibleVersion(String ver, String localVersion) {
        if (ver == null || localVersion == null) {
            return false;
        }
        String remoteTrimmed = ver.trim();
        String localTrimmed = localVersion.trim();
        if (remoteTrimmed.isEmpty() || localTrimmed.isEmpty()) {
            return false;
        }
        if ("GRADLETOKEN_VERSION".equals(remoteTrimmed) || "GRADLETOKEN_VERSION".equals(localTrimmed)) {
            return "GRADLETOKEN_VERSION".equals(remoteTrimmed) && "GRADLETOKEN_VERSION".equals(localTrimmed);
        }
        int[] remote = parseMajorMinor(remoteTrimmed);
        int[] local = parseMajorMinor(localTrimmed);
        if (remote == null || local == null) {
            return false;
        }
        if (remote[0] != local[0]) {
            return false;
        }
        if (local[0] == 2) {
            return remote[1] >= 1;
        }
        return local[0] >= 3;
    }

    private static int[] parseMajorMinor(String raw) {
        String s = raw;
        // Strip optional pre-release / build metadata (e.g. 2.6.0-rc1+build)
        int dash = s.indexOf('-');
        if (dash >= 0) {
            s = s.substring(0, dash);
        }
        int plus = s.indexOf('+');
        if (plus >= 0) {
            s = s.substring(0, plus);
        }
        String[] parts = s.split("\\.");
        if (parts.length < 2) {
            return null;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            if (major < 0 || minor < 0) {
                return null;
            }
            return new int[] { major, minor };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public GridDeckCore getCore() {
        return core;
    }
}
