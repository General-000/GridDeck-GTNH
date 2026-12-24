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
        if (ver == null) {
            return false;
        }
        String trimmed = ver.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        if ("GRADLETOKEN_VERSION".equals(trimmed)) {
            return "GRADLETOKEN_VERSION".equals(localVersion);
        }
        // Strip optional pre-release / build metadata (e.g. 2.6.0-rc1+build)
        int dash = trimmed.indexOf('-');
        if (dash >= 0) {
            trimmed = trimmed.substring(0, dash);
        }
        int plus = trimmed.indexOf('+');
        if (plus >= 0) {
            trimmed = trimmed.substring(0, plus);
        }
        String[] parts = trimmed.split("\\.");
        if (parts.length < 2) {
            return false;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            return major == 2 && minor >= 1;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    public GridDeckCore getCore() {
        return core;
    }
}
