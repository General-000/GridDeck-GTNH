package com.general000.griddeck;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.GridDeckCore;

import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.SidedProxy;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;

@Mod(
    modid = GridDeckMod.MODID,
    name = GridDeckMod.NAME,
    version = Tags.VERSION,
    acceptedMinecraftVersions = "[1.7.10]",
    acceptableRemoteVersions = "[2.1.0,2.4.0)")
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

    public GridDeckCore getCore() {
        return core;
    }
}
