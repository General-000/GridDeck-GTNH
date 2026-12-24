package com.general000.griddeck.core;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.asset.IconSyncNetwork;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.cmd.CommandGridDeck;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.BlockPlaceholderGuard;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.net.HttpStaticHandler;
import com.general000.griddeck.core.net.WebServerLayer;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.ops.QqBotSpiRegistry;
import com.general000.griddeck.core.ops.ServerConsoleService;
import com.general000.griddeck.core.perf.JvmHotspotProfiler;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.router.MessageRouter;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.tier.TierGovernor;

import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import cpw.mods.fml.common.gameevent.TickEvent;

/**
 * GridDeck Core microkernel composition root.
 * Strictly zero gameplay/business mod dependencies.
 */
public final class GridDeckCore {

    public static final int API_VERSION = 4;
    public static final String PROTOCOL_VERSION = "1.3";

    private final Logger log;
    private final String modVersion;
    private final CoreConfig config;
    private final AssetCacheService assetCache;
    private final AuthLayer authLayer;
    private final CoreScheduler scheduler;
    private final SessionManager sessionManager;
    private final ContractBus contractBus;
    private final TierGovernor tierGovernor;
    private final PerfDiagnosticsProbe perfProbe;
    private final NetworkRegistry networkRegistry;
    private final SecretVault secretVault;
    private final JvmHotspotProfiler jvmProfiler;
    private final ServerConsoleService consoleService;
    private final QqBotSpiRegistry qqBotSpi;
    private final AuditLogger auditLogger;
    private final ExtensionHost extensionHost;
    private final MessageRouter messageRouter;
    private final HttpStaticHandler httpHandler;
    private final WebServerLayer webServer;

    private boolean tickRegistered = false;
    private int iconDispatchTickCounter = 0;
    private int livePushTickCounter = 0;
    private int playerRoundRobin = 0;
    private final AtomicBoolean langBundleUpdatedFlag = new AtomicBoolean(false);
    private final Map<String, Integer> pendingLangCheckTicks = new ConcurrentHashMap<String, Integer>();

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
        this.perfProbe = new PerfDiagnosticsProbe();
        this.networkRegistry = new NetworkRegistry(log);
        this.secretVault = new SecretVault(log);
        this.jvmProfiler = new JvmHotspotProfiler(perfProbe, () -> config.profilerMaxHistory);
        this.consoleService = new ServerConsoleService(log, config, scheduler);
        this.qqBotSpi = new QqBotSpiRegistry();
        this.auditLogger = new AuditLogger(log);

        this.scheduler.setPerfProbe(perfProbe);
        this.consoleService.setAuditLogger(auditLogger);
        this.authLayer.setOnSessionsInvalidated(tokens -> sessionManager.closeByAuthTokens(tokens));

        this.extensionHost = new ExtensionHost(
            API_VERSION, log, config, scheduler, sessionManager, contractBus, tierGovernor, assetCache);
        this.extensionHost.attachTelemetry(perfProbe, networkRegistry, secretVault, auditLogger);
        this.messageRouter = new MessageRouter(
            API_VERSION, PROTOCOL_VERSION, modVersion, log, config, authLayer,
            sessionManager, extensionHost, tierGovernor, scheduler);
        this.messageRouter.attachOpsServices(
            perfProbe, networkRegistry, secretVault, jvmProfiler, consoleService, qqBotSpi, assetCache, contractBus);
        this.messageRouter.setAuditLogger(auditLogger);
        this.messageRouter.setClientLangSyncTrigger(() -> triggerClientLangSync(true));
        this.httpHandler = new HttpStaticHandler(
            PROTOCOL_VERSION, API_VERSION, modVersion, config, authLayer,
            sessionManager, extensionHost, assetCache, scheduler);
        this.httpHandler.setAuditLogger(auditLogger);
        this.httpHandler.setWorkerExecutor(messageRouter.getWorkerExecutor());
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
        this.assetCache.getLangService().setOnUpdatedListener(() -> langBundleUpdatedFlag.set(true));
    }

    public void onPreInit(File configDir, ClassLoader classLoader) {
        config.load(configDir);
        BlockPlaceholderGuard.setGlobalServerOnlyMode(config.serverOnlyMode);
        if (config.serverOnlyMode) {
            log.info("[GridDeck] compat.serverOnlyMode=true: vanilla clients without GridDeck are allowed to join.");
        }
        auditLogger.init(configDir);
        assetCache.init(configDir);
        authLayer.init(configDir);
        perfProbe.initLogDir(configDir);
        networkRegistry.init(configDir);
        secretVault.init(configDir);
        consoleService.init(configDir);
        IconSyncNetwork.setOpChecker(name -> authLayer.resolveOp(name).op);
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

        messageRouter.ensureWorkerStarted();
        httpHandler.setWorkerExecutor(messageRouter.getWorkerExecutor());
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
        try {
            jvmProfiler.stopSampling();
        } catch (Throwable ignored) {}
        scheduler.beginStop();
        webServer.stop();
        messageRouter.shutdown();
        extensionHost.stopAllForServer();
        scheduler.stop();
        auditLogger.flush();

        networkRegistry.resetLiveEntries();
        extensionHost.resetForServerStop();
        perfProbe.resetForServerStop();
        scheduler.resetForServerStop();
        pendingLangCheckTicks.clear();
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            perfProbe.onServerTickStart();
            return;
        }
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        scheduler.onServerTick();
        long iconStart = System.nanoTime();
        dispatchPendingIcons();
        flushLiveAssetBroadcasts();
        processPendingLangChecks();
        perfProbe.recordTickStage("iconDispatch", System.nanoTime() - iconStart);

        long metricsStart = System.nanoTime();
        perfProbe.onServerTickEnd(scheduler.getTasksExecutedLastTick());
        perfProbe.maybeWritePerfLog(
            config.enablePerfLog,
            scheduler.getMainQueueDepth(),
            networkRegistry.activeNetworkCount(),
            scheduler.getAsyncPoolIfActive());
        perfProbe.recordTickStage("metrics", System.nanoTime() - metricsStart);
    }

    @SubscribeEvent
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event == null || event.player == null) {
            return;
        }
        String name = event.player.getCommandSenderName();
        if (name != null && !name.isEmpty()) {
            assetCache.resetRequestCooldowns();
            // Wait 40 ticks (~2s) for client world & Forge channel handshake to settle
            pendingLangCheckTicks.put(name, Integer.valueOf(40));
        }
    }

    @SuppressWarnings("unchecked")
    public int triggerClientLangSync(boolean force) {
        assetCache.resetRequestCooldowns();
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            return 0;
        }
        List<EntityPlayerMP> players = server.getConfigurationManager().playerEntityList;
        if (players == null || players.isEmpty()) {
            return 0;
        }
        String fp = assetCache.translationFingerprint();
        int sent = 0;
        for (EntityPlayerMP p : players) {
            if (p != null && AssetCacheService.hasGridDeckClientMod(p)) {
                assetCache.getLangService().authorizeLangUpload(p.getCommandSenderName());
                IconSyncNetwork.CHANNEL.sendTo(new IconSyncNetwork.PacketLangSyncCheck(fp, force), p);
                sent++;
            }
        }
        return sent;
    }

    @SuppressWarnings("unchecked")
    private void processPendingLangChecks() {
        if (pendingLangCheckTicks.isEmpty()) {
            return;
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server == null || server.getConfigurationManager() == null) {
            pendingLangCheckTicks.clear();
            return;
        }
        for (Map.Entry<String, Integer> entry : pendingLangCheckTicks.entrySet()) {
            int rem = entry.getValue().intValue() - 1;
            if (rem > 0) {
                entry.setValue(Integer.valueOf(rem));
                continue;
            }
            pendingLangCheckTicks.remove(entry.getKey());
            EntityPlayerMP player = server.getConfigurationManager().func_152612_a(entry.getKey());
            if (player != null && AssetCacheService.hasGridDeckClientMod(player)) {
                assetCache.getLangService().authorizeLangUpload(player.getCommandSenderName());
                IconSyncNetwork.CHANNEL.sendTo(
                    new IconSyncNetwork.PacketLangSyncCheck(assetCache.translationFingerprint(), false), player);
            }
        }
    }

    private void flushLiveAssetBroadcasts() {
        livePushTickCounter++;
        if (livePushTickCounter < 4) {
            return;
        }
        livePushTickCounter = 0;

        List<String> readyIcons = assetCache.drainNewlyReadyIcons(64);
        if (!readyIcons.isEmpty()) {
            messageRouter.broadcastIconsReady(readyIcons);
        }

        List<String> readyNames = assetCache.drainNewlyReadyNames(128);
        boolean bundleUpdated = langBundleUpdatedFlag.getAndSet(false);
        if (bundleUpdated || !readyNames.isEmpty()) {
            messageRouter.broadcastLangUpdated(
                assetCache.translationCount(),
                assetCache.localizedNameCount(),
                bundleUpdated,
                readyNames);
        }
    }

    @SuppressWarnings("unchecked")
    private void dispatchPendingIcons() {
        iconDispatchTickCounter++;
        if (iconDispatchTickCounter < 2) {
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
        List<EntityPlayerMP> modPlayers = new ArrayList<EntityPlayerMP>(players.size());
        for (EntityPlayerMP p : players) {
            if (p != null && AssetCacheService.hasGridDeckClientMod(p)) {
                modPlayers.add(p);
            }
        }
        if (modPlayers.isEmpty()) {
            return;
        }
        EntityPlayerMP target = modPlayers.get((playerRoundRobin++ & 0x7FFFFFFF) % modPlayers.size());
        List<AssetCacheService.IconDescriptor> batch = assetCache.pollPending(24);
        if (!batch.isEmpty()) {
            IconSyncNetwork.CHANNEL.sendTo(new IconSyncNetwork.PacketRequestIcons(batch), target);
        }
        List<AssetCacheService.IconDescriptor> nameBatch = assetCache.pollPendingNames(128);
        if (!nameBatch.isEmpty()) {
            IconSyncNetwork.CHANNEL.sendTo(new IconSyncNetwork.PacketRequestNames(nameBatch), target);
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

    public PerfDiagnosticsProbe getPerfProbe() {
        return perfProbe;
    }

    public NetworkRegistry getNetworkRegistry() {
        return networkRegistry;
    }

    public SecretVault getSecretVault() {
        return secretVault;
    }

    public QqBotSpiRegistry getQqBotSpi() {
        return qqBotSpi;
    }

    public AuditLogger getAuditLogger() {
        return auditLogger;
    }
}
