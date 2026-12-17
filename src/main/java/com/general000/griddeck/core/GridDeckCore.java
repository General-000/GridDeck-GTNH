package com.general000.griddeck.core;

import java.io.File;
import java.util.List;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.asset.IconSyncNetwork;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.cmd.CommandGridDeck;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.net.HttpStaticHandler;
import com.general000.griddeck.core.net.WebServerLayer;
import com.general000.griddeck.core.router.MessageRouter;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.tier.TierGovernor;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/**
 * GridDeck Core microkernel composition root.
 * Strictly zero gameplay/business mod dependencies.
 */
public final class GridDeckCore {

    public static final int API_VERSION = 2;
    public static final String PROTOCOL_VERSION = "1.2";

    private final Logger log;
    private final String modVersion;
    private final CoreConfig config;
    private final AssetCacheService assetCache;
    private final AuthLayer authLayer;
    private final CoreScheduler scheduler;
    private final SessionManager sessionManager;
    private final ContractBus contractBus;
    private final TierGovernor tierGovernor;
    private final ExtensionHost extensionHost;
    private final MessageRouter messageRouter;
    private final HttpStaticHandler httpHandler;
    private final WebServerLayer webServer;

    private boolean tickRegistered = false;
    private int iconDispatchTickCounter = 0;

    public GridDeckCore(Logger log, String modVersion) {
        this.log = log;
        this.modVersion = modVersion;
        this.config = new CoreConfig();
        this.assetCache = new AssetCacheService(log);
        this.authLayer = new AuthLayer(log, config);
        this.scheduler = new CoreScheduler(log, config);
        this.sessionManager = new SessionManager(config);
        this.contractBus = new ContractBus(log, config, scheduler);
        this.tierGovernor = new TierGovernor(config);
        this.extensionHost = new ExtensionHost(
            API_VERSION, log, config, scheduler, sessionManager, contractBus, tierGovernor, assetCache);
        this.messageRouter = new MessageRouter(
            API_VERSION, PROTOCOL_VERSION, modVersion, log, config, authLayer,
            sessionManager, extensionHost, tierGovernor, scheduler);
        this.httpHandler = new HttpStaticHandler(
            PROTOCOL_VERSION, API_VERSION, modVersion, config, authLayer,
            sessionManager, extensionHost, assetCache, scheduler);
        this.webServer = new WebServerLayer(
            log, config, authLayer, sessionManager, httpHandler, messageRouter);

        this.extensionHost.setStateListener(new ExtensionHost.StateListener() {
            @Override
            public void onExtensionStateChanged(String extId, ExtensionState newState, String reason) {
                messageRouter.broadcastExtensionState(extId, newState, reason);
            }

            @Override
            public void onCapabilitiesChanged() {
                messageRouter.broadcastCapabilities();
            }
        });

        this.tierGovernor.setScaleBroadcastSink(snap -> messageRouter.broadcastScale(snap));
        this.sessionManager.setOnSessionRemovedListener(sid -> tierGovernor.removeSession(sid));
    }

    public void onPreInit(File configDir, ClassLoader classLoader) {
        config.load(configDir);
        assetCache.init(configDir);
        authLayer.init(configDir);
        IconSyncNetwork.init(assetCache, null);
        extensionHost.discoverFromServiceLoader(classLoader);
        extensionHost.runPreInitRegistration();
    }

    public void onInit() {
        if (!tickRegistered) {
            FMLCommonHandler.instance().bus().register(this);
            tickRegistered = true;
        }
    }

    public void onServerStarting(FMLServerStartingEvent event) {
        MinecraftServer server = event.getServer();
        boolean dedicated = server == null || server.isDedicatedServer();
        String owner = (server != null && !dedicated) ? server.getServerOwner() : null;
        authLayer.attachServerRuntime(dedicated, owner, OpResolver.fromRunningServer());

        event.registerServerCommand(new CommandGridDeck(this));

        scheduler.start();
        extensionHost.startAllForServer();
        try {
            webServer.start();
        } catch (Exception e) {
            log.error("[GridDeck] Failed to start WebServerLayer on {}:{}",
                config.bindHost, Integer.valueOf(config.port), e);
        }
    }

    public void onServerStopping() {
        extensionHost.notifyServerStopping();
    }

    public void onServerStopped() {
        webServer.stop();
        extensionHost.stopAllForServer();
        scheduler.stop();
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        scheduler.onServerTick();
        dispatchPendingIcons();
    }

    @SuppressWarnings("unchecked")
    private void dispatchPendingIcons() {
        iconDispatchTickCounter++;
        if (iconDispatchTickCounter < 10) {
            return;
        }
        iconDispatchTickCounter = 0;
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return;
        }
        List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
        if (players == null || players.isEmpty()) {
            return;
        }
        List<AssetCacheService.IconDescriptor> batch = assetCache.pollPending(8);
        if (!batch.isEmpty()) {
            IconSyncNetwork.CHANNEL.sendTo(new IconSyncNetwork.PacketRequestIcons(batch), players.get(0));
        }
        List<AssetCacheService.IconDescriptor> nameBatch = assetCache.pollPendingNames(64);
        if (!nameBatch.isEmpty()) {
            IconSyncNetwork.CHANNEL.sendTo(new IconSyncNetwork.PacketRequestNames(nameBatch), players.get(0));
        }
    }

    public String getModVersion() {
        return modVersion;
    }

    public CoreConfig getConfig() {
        return config;
    }

    public AuthLayer getAuthLayer() {
        return authLayer;
    }

    public ExtensionHost getExtensionHost() {
        return extensionHost;
    }

    public AssetCacheService getAssetCache() {
        return assetCache;
    }

    public WebServerLayer getWebServer() {
        return webServer;
    }
}
