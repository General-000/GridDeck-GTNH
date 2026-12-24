package com.general000.griddeck.core.host;

import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.net.BinaryFrameCodec;
import com.general000.griddeck.core.net.ChannelAllocator;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.google.gson.Gson;

import io.netty.buffer.ByteBuf;

/**
 * Namespace-enforced {@link GridDeckContext} granted to a single enabled extension.
 */
public final class ScopedContextImpl implements GridDeckContext {

    private static final Gson GSON = new Gson();

    private final int coreApiVersion;
    private final ExtensionContainer container;
    private final CoreConfig config;
    private final CoreScheduler scheduler;
    private final SessionManager sessionManager;
    private final ContractBus contractBus;
    private final TierGovernor tierGovernor;
    private final AssetCacheService assetCache;
    private final PerfDiagnosticsProbe perfProbe;
    private final NetworkRegistry networkRegistry;
    private final SecretVault secretVault;
    private final ExtensionHost extensionHost;
    private final AuditLogger auditLogger;
    private final Runnable capabilitiesChangedCallback;
    private final Logger extLogger;

    public ScopedContextImpl(int coreApiVersion, ExtensionContainer container, CoreConfig config,
        CoreScheduler scheduler, SessionManager sessionManager, ContractBus contractBus,
        TierGovernor tierGovernor, AssetCacheService assetCache, Runnable capabilitiesChangedCallback) {
        this(coreApiVersion, container, config, scheduler, sessionManager, contractBus,
            tierGovernor, assetCache, null, null, null, null, null, capabilitiesChangedCallback);
    }

    public ScopedContextImpl(int coreApiVersion, ExtensionContainer container, CoreConfig config,
        CoreScheduler scheduler, SessionManager sessionManager, ContractBus contractBus,
        TierGovernor tierGovernor, AssetCacheService assetCache, PerfDiagnosticsProbe perfProbe,
        NetworkRegistry networkRegistry, Runnable capabilitiesChangedCallback) {
        this(coreApiVersion, container, config, scheduler, sessionManager, contractBus,
            tierGovernor, assetCache, perfProbe, networkRegistry, null, null, null, capabilitiesChangedCallback);
    }

    public ScopedContextImpl(int coreApiVersion, ExtensionContainer container, CoreConfig config,
        CoreScheduler scheduler, SessionManager sessionManager, ContractBus contractBus,
        TierGovernor tierGovernor, AssetCacheService assetCache, PerfDiagnosticsProbe perfProbe,
        NetworkRegistry networkRegistry, SecretVault secretVault, Runnable capabilitiesChangedCallback) {
        this(coreApiVersion, container, config, scheduler, sessionManager, contractBus,
            tierGovernor, assetCache, perfProbe, networkRegistry, secretVault, null, null, capabilitiesChangedCallback);
    }

    public ScopedContextImpl(int coreApiVersion, ExtensionContainer container, CoreConfig config,
        CoreScheduler scheduler, SessionManager sessionManager, ContractBus contractBus,
        TierGovernor tierGovernor, AssetCacheService assetCache, PerfDiagnosticsProbe perfProbe,
        NetworkRegistry networkRegistry, SecretVault secretVault, ExtensionHost extensionHost,
        AuditLogger auditLogger, Runnable capabilitiesChangedCallback) {
        this.coreApiVersion = coreApiVersion;
        this.container = container;
        this.config = config;
        this.scheduler = scheduler;
        this.sessionManager = sessionManager;
        this.contractBus = contractBus;
        this.tierGovernor = tierGovernor;
        this.assetCache = assetCache;
        this.perfProbe = perfProbe;
        this.networkRegistry = networkRegistry;
        this.secretVault = secretVault;
        this.extensionHost = extensionHost;
        this.auditLogger = auditLogger;
        this.capabilitiesChangedCallback = capabilitiesChangedCallback;
        this.extLogger = LogManager.getLogger("GridDeck:" + container.id);
    }

    @Override
    public int coreApiVersion() {
        return coreApiVersion;
    }

    @Override
    public String extensionId() {
        return container.id;
    }

    @Override
    public Logger logger() {
        return extLogger;
    }

    @Override
    public File dataDir() {
        return config.getExtensionDataDir(container.id);
    }

    @Override
    public void registerHandler(String action, ExtensionMessageHandler handler) {
        // Legacy 2-arg registration defaults to WRITE_OWNER (fail-closed for GUEST)
        registerHandler(action, AccessMode.WRITE_OWNER, handler);
    }

    @Override
    public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
        if (action == null || action.trim().isEmpty() || handler == null) {
            throw new IllegalArgumentException("Action and handler are required");
        }
        AccessMode effMode = mode == null ? AccessMode.WRITE_OWNER : mode;
        container.putTextHandler(action.trim(), effMode, handler);
    }

    @Override
    public void registerBinaryHandler(BinaryMessageHandler handler) {
        registerBinaryHandler(AccessMode.WRITE_OWNER, handler);
    }

    @Override
    public void registerBinaryHandler(AccessMode mode, BinaryMessageHandler handler) {
        AccessMode effMode = mode == null ? AccessMode.WRITE_OWNER : mode;
        container.setBinaryHandler(effMode, handler);
    }

    @Override
    public void publishText(String subTopic, String eventAction, Object payload) {
        if (!container.isActive()) {
            return;
        }
        String fullTopic = "ext." + container.id + ":" + subTopic;
        List<ClientSession> subs = sessionManager.getSubscriberSessions(fullTopic);
        if (subs.isEmpty()) {
            return;
        }
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("type", "ext." + container.id + "." + eventAction);
        env.put("topic", fullTopic);
        env.put("payload", payload);
        String json = GSON.toJson(env);
        int limit = config.serverLimits.maxBytesPerSecPerSession;
        for (ClientSession s : subs) {
            s.sendText(json, true, limit);
        }
    }

    @Override
    public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {
        if (!container.isActive()) {
            return;
        }
        if (op == BinaryFrameCodec.CORE_CONTROL_OP) {
            throw new IllegalArgumentException("Binary op 0x00 is reserved for Core control");
        }
        String fullTopic = "ext." + container.id + ":" + subTopic;
        List<ClientSession> subs = sessionManager.getSubscriberSessions(fullTopic);
        if (subs.isEmpty()) {
            return;
        }
        byte[] body = payload == null ? new byte[0] : payload;
        int flags = isLastChunk ? BinaryFrameCodec.FLAG_LAST_CHUNK : 0;
        if (compress && body.length > 0) {
            body = BinaryFrameCodec.deflate(body);
            flags |= BinaryFrameCodec.FLAG_DEFLATED;
        }
        int limit = config.serverLimits.maxBytesPerSecPerSession;
        for (ClientSession s : subs) {
            ChannelAllocator.Binding binding = s.getChannelAllocator().getByTopic(fullTopic);
            if (binding == null || !container.id.equals(binding.extId)) {
                continue;
            }
            int seq = binding.nextSeq();
            ByteBuf buf = BinaryFrameCodec.encode(op, binding.channelId, seq, flags, body);
            s.sendBinary(buf, true, limit);
        }
    }

    @Override
    public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {
        sessionManager.registerTopicActivityListener(container.id, subTopicPrefix, listener);
    }

    @Override
    public ContractRegistry contracts() {
        return contractBus.scoped(container.id);
    }

    @Override
    public TierRegistry tiers() {
        return tierGovernor.scoped(container.id);
    }

    @Override
    public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {
        tierGovernor.reportScale(container.id, target, level, recommendedTier, metrics);
    }

    @Override
    public void notifyCapabilitiesChanged() {
        if (capabilitiesChangedCallback != null) {
            capabilitiesChangedCallback.run();
        }
    }

    @Override
    public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
        return scheduler.runOnMainThread(container.id, "main:" + container.id, task);
    }

    @Override
    public void scheduleTickSliced(String jobId, TickSliceJob job) {
        scheduler.scheduleTickSliced(container.id, jobId, job);
    }

    @Override
    public void scheduleAsync(String taskId, Runnable task, long periodMs) {
        scheduler.scheduleAsync(container.id, taskId, task, periodMs);
    }

    @Override
    public void cancelTask(String taskId) {
        scheduler.cancelTask(container.id, taskId);
    }

    @Override
    public SessionQuery sessions() {
        return sessionManager.scopedQuery(container.id);
    }

    @Override
    public AssetRegistry assets() {
        return assetCache;
    }

    @Override
    public byte[] deflate(byte[] raw) {
        return BinaryFrameCodec.deflate(raw);
    }

    @Override
    public void recordStageTiming(String category, String stage, long elapsedNs) {
        if (perfProbe != null) {
            perfProbe.recordStage(category, stage, elapsedNs);
        }
    }

    @Override
    public void reportNetworkHealth(String networkId, String label, String owner, String status,
        Map<String, Object> evidence) {
        if (networkRegistry != null) {
            networkRegistry.reportNetwork(container.id, networkId, label, owner, status, evidence);
        }
    }

    @Override
    public void recordCacheCount(String cacheKey, int entries) {
        if (perfProbe != null) {
            perfProbe.recordCacheCount(container.id + "." + cacheKey, entries);
        }
    }

    @Override
    public double currentTps() {
        return perfProbe != null ? perfProbe.getCurrentTps() : 20.0D;
    }

    @Override
    public double currentMspt() {
        return perfProbe != null ? perfProbe.getCurrentMspt() : 0.0D;
    }

    @Override
    public Map<String, Object> perfVitals() {
        java.lang.management.MemoryUsage heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("tps", Double.valueOf(Math.round(currentTps() * 10.0D) / 10.0D));
        m.put("mspt", Double.valueOf(Math.round(currentMspt() * 10.0D) / 10.0D));
        m.put("uptimeSeconds", Long.valueOf(perfProbe != null ? perfProbe.getUptimeSeconds() : 0L));
        m.put("activeSessions", Integer.valueOf(sessionManager != null ? sessionManager.activeCount() : 0));
        m.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
        m.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
        return m;
    }

    private String scopedSecretKey(String subKey) {
        if (subKey == null || subKey.trim().isEmpty()) {
            throw new IllegalArgumentException("Secret subKey cannot be empty");
        }
        return "ext." + container.id + "." + subKey.trim();
    }

    @Override
    public void putSecret(String subKey, String plaintext) {
        if (secretVault != null) {
            secretVault.putSecret(scopedSecretKey(subKey), plaintext);
        }
    }

    @Override
    public String getSecret(String subKey) {
        return secretVault != null ? secretVault.getSecret(scopedSecretKey(subKey)) : null;
    }

    @Override
    public String getSecretMasked(String subKey) {
        return secretVault != null ? secretVault.getMasked(scopedSecretKey(subKey)) : "";
    }

    @Override
    public boolean hasSecret(String subKey) {
        return secretVault != null && secretVault.hasSecret(scopedSecretKey(subKey));
    }

    @Override
    public void deleteSecret(String subKey) {
        if (secretVault != null) {
            secretVault.deleteSecret(scopedSecretKey(subKey));
        }
    }

    @Override
    public boolean isServerOnlyMode() {
        return config != null && config.serverOnlyMode;
    }

    @Override
    public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
        if (extensionHost != null) {
            extensionHost.reportBridgeHealth(container.id, bridgeName, status, detectedVersion, detail);
        }
    }

    @Override
    public void recordAudit(String category, String actor, String action, String target, String details) {
        if (auditLogger != null) {
            String effCategory = (category == null || category.trim().isEmpty()) ? "ext" : category.trim();
            String effActor = (actor == null || actor.trim().isEmpty()) ? ("ext:" + container.id) : actor.trim();
            auditLogger.record(effCategory, effActor, "", action, target, details, true);
        }
    }

    @Override
    public boolean canAccessNetwork(String sessionId, String networkId, boolean writeAccess) {
        if (sessionManager == null || sessionId == null) {
            return false;
        }
        ClientSession s = sessionManager.getById(sessionId);
        if (s == null || !s.isAuthenticated()) {
            return false;
        }
        return canAccessNetworkByActor(
            s.getUsername(), s.isOp(), s.getRole(), s.getGuestOwner(), networkId, writeAccess);
    }

    @Override
    public boolean canAccessNetworkByActor(String username, boolean isOp, String role, String guestOwner,
        String networkId, boolean writeAccess) {
        if (networkRegistry == null) {
            return isOp;
        }
        return networkRegistry.canAccess(networkId, username, isOp, role, guestOwner, writeAccess);
    }

    @Override
    public Set<String> listAccessibleNetworkIds(String sessionId) {
        if (sessionManager == null || networkRegistry == null || sessionId == null) {
            return Collections.emptySet();
        }
        ClientSession s = sessionManager.getById(sessionId);
        if (s == null || !s.isAuthenticated()) {
            return Collections.emptySet();
        }
        return networkRegistry.listAccessibleNetworkIds(
            s.getUsername(), s.isOp(), s.getRole(), s.getGuestOwner());
    }

    @Override
    public long scanCadenceMs() {
        return config != null ? config.scanCadenceMs() : 5000L;
    }

    @Override
    public boolean isScanningPaused() {
        return config != null && config.isScanningPaused();
    }

    @Override
    public List<String> outboundAllowedHosts() {
        return config != null ? OutboundUrlGuard.parseAllowlist(config.outboundAllowedHosts) : Collections.<String>emptyList();
    }

    @Override
    public int serverPort() {
        return config != null ? config.port : 8090;
    }
}
