package com.general000.griddeck.core.router;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.net.BinaryFrameCodec;
import com.general000.griddeck.core.net.ChannelAllocator;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.ops.QqBotSpiRegistry;
import com.general000.griddeck.core.ops.ServerConsoleService;
import com.general000.griddeck.core.perf.JvmHotspotProfiler;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.TierGovernor;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.ByteBuf;

/**
 * Routes WebSocket text JSON frames and binary frames (strictly by Channel ownership).
 * Core never interprets extension payload semantics.
 */
public final class MessageRouter {

    private static final Gson GSON = new Gson();
    private static final JsonParser PARSER = new JsonParser();

    private final int coreApiVersion;
    private final String protocolVersion;
    private final String modVersion;
    private final Logger log;
    private final CoreConfig config;
    private final AuthLayer authLayer;
    private final SessionManager sessionManager;
    private final ExtensionHost extensionHost;
    private final TierGovernor tierGovernor;
    private final CoreScheduler scheduler;

    private volatile PerfDiagnosticsProbe perfProbe;
    private volatile NetworkRegistry networkRegistry;
    private volatile SecretVault secretVault;
    private volatile JvmHotspotProfiler jvmProfiler;
    private volatile ServerConsoleService consoleService;
    private volatile QqBotSpiRegistry qqBotSpi;
    private volatile AssetCacheService assetCache;
    private volatile ContractBus contractBus;
    private volatile AuditLogger auditLogger;
    private volatile java.util.function.IntSupplier clientLangSyncTrigger;

    public void setClientLangSyncTrigger(java.util.function.IntSupplier trigger) {
        this.clientLangSyncTrigger = trigger;
    }

    public void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
    }

    public MessageRouter(int coreApiVersion, String protocolVersion, String modVersion, Logger log,
        CoreConfig config, AuthLayer authLayer, SessionManager sessionManager, ExtensionHost extensionHost,
        TierGovernor tierGovernor, CoreScheduler scheduler) {
        this.coreApiVersion = coreApiVersion;
        this.protocolVersion = protocolVersion;
        this.modVersion = modVersion;
        this.log = log;
        this.config = config;
        this.authLayer = authLayer;
        this.sessionManager = sessionManager;
        this.extensionHost = extensionHost;
        this.tierGovernor = tierGovernor;
        this.scheduler = scheduler;
    }

    public void attachOpsServices(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault, JvmHotspotProfiler jvmProfiler, ServerConsoleService consoleService,
        QqBotSpiRegistry qqBotSpi, AssetCacheService assetCache, ContractBus contractBus) {
        this.perfProbe = perfProbe;
        this.networkRegistry = networkRegistry;
        this.secretVault = secretVault;
        this.jvmProfiler = jvmProfiler;
        this.consoleService = consoleService;
        this.qqBotSpi = qqBotSpi;
        this.assetCache = assetCache;
        this.contractBus = contractBus;
    }

    public void sendHello(ClientSession session) {
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "hello");
        msg.put("protocolVersion", protocolVersion);
        msg.put("coreApiVersion", Integer.valueOf(coreApiVersion));
        msg.put("modVersion", modVersion);
        msg.put("gtnhCompat", "2.9.x");

        Map<String, Object> user = new LinkedHashMap<String, Object>();
        user.put("name", session.getUsername());
        user.put("op", Boolean.valueOf(session.isOp()));
        user.put("opSource", session.getOpSource());
        user.put("role", session.getRole());
        user.put("guestOwner", session.getGuestOwner());
        msg.put("user", user);

        msg.put("serverLimits", config.serverLimits.toMap());
        msg.put("extensions", extensionHost.buildHelloExtensions());
        msg.put("capabilities", new ArrayList<String>(extensionHost.aggregateCapabilities()));
        msg.put("effectiveParams", tierGovernor.computeEffectiveParamsForSession(session.sessionId));
        if (networkRegistry != null) {
            msg.put("networks", networkRegistry.listNetworksFor(
                session.getUsername(), session.isOp(), session.getRole(), session.getGuestOwner(),
                config.maxNetworksDisplayed));
        } else {
            msg.put("networks", Collections.emptyList());
        }

        sendJson(session, msg, false);

        // Send latest scale reports immediately so frontend displays current badges
        for (TierGovernor.ScaleSnapshot snap : tierGovernor.getLatestScales()) {
            sendJson(session, buildScaleMessage(snap), false);
        }
    }

    public void broadcastExtensionState(String extId, ExtensionState state, String reason) {
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "extension.state");
        msg.put("id", extId);
        msg.put("state", state.name());
        msg.put("reason", reason == null ? "" : reason);
        sessionManager.broadcastTextToAllAuthenticated(GSON.toJson(msg));
    }

    public void broadcastCapabilities() {
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "capabilities");
        msg.put("extensions", extensionHost.buildHelloExtensions());
        msg.put("capabilities", new ArrayList<String>(extensionHost.aggregateCapabilities()));
        sessionManager.broadcastTextToAllAuthenticated(GSON.toJson(msg));
    }

    public void broadcastScale(TierGovernor.ScaleSnapshot snap) {
        sessionManager.broadcastTextToAllAuthenticated(GSON.toJson(buildScaleMessage(snap)));
    }

    public void broadcastIconsReady(List<String> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "icons.ready");
        msg.put("keys", keys);
        sessionManager.broadcastTextToAllAuthenticated(GSON.toJson(msg));
    }

    public void broadcastLangUpdated(int langCount, int nameCount, boolean fullBundle, List<String> updatedKeys) {
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "lang.updated");
        msg.put("langCount", Integer.valueOf(langCount));
        msg.put("nameCount", Integer.valueOf(nameCount));
        msg.put("fullBundle", Boolean.valueOf(fullBundle));
        msg.put("keys", updatedKeys == null ? Collections.emptyList() : updatedKeys);
        sessionManager.broadcastTextToAllAuthenticated(GSON.toJson(msg));
    }

    public void onTextFrame(ClientSession session, String rawJson) {
        JsonObject root;
        try {
            JsonElement parsed = PARSER.parse(rawJson);
            if (parsed == null || !parsed.isJsonObject()) {
                sendError(session, null, ErrorCodes.INVALID_PAYLOAD, "Expected JSON object");
                return;
            }
            root = parsed.getAsJsonObject();
        } catch (Exception e) {
            sendError(session, null, ErrorCodes.INVALID_PAYLOAD, "Malformed JSON: " + e.getMessage());
            return;
        }

        String type = getString(root, "type");
        String reqId = getString(root, "reqId");
        if (type == null || type.isEmpty()) {
            sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, "Missing message type");
            return;
        }

        if ("ping".equals(type)) {
            Map<String, Object> pong = new LinkedHashMap<String, Object>();
            pong.put("type", "pong");
            if (reqId != null) pong.put("reqId", reqId);
            pong.put("ts", Long.valueOf(System.currentTimeMillis()));
            pong.put("tickMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
            sendJson(session, pong, false);
            return;
        }

        if ("auth".equals(type)) {
            handleWsAuth(session, reqId, root);
            return;
        }

        if (!session.isAuthenticated()) {
            sendError(session, reqId, ErrorCodes.UNAUTHORIZED, "Authentication required");
            return;
        }

        if ("subscribe".equals(type)) {
            handleSubscribe(session, reqId, root);
            return;
        }
        if ("unsubscribe".equals(type)) {
            handleUnsubscribe(session, reqId, root);
            return;
        }
        if ("tier.set".equals(type)) {
            handleTierSet(session, reqId, root);
            return;
        }
        if (type.startsWith("platform.")) {
            handlePlatformAdmin(session, reqId, type, root.get("payload"));
            return;
        }
        if (type.startsWith("ext.")) {
            handleExtensionText(session, reqId, type, root.get("payload"));
            return;
        }

        sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unknown message type: " + type);
    }

    public void onBinaryFrame(ClientSession session, ByteBuf rawBuf) {
        if (!session.isAuthenticated()) {
            sendError(session, null, ErrorCodes.UNAUTHORIZED, "Authentication required");
            return;
        }
        BinaryFrameCodec.DecodedFrame frame;
        try {
            frame = BinaryFrameCodec.decode(rawBuf);
        } catch (IllegalArgumentException e) {
            sendError(session, null, ErrorCodes.INVALID_PAYLOAD, e.getMessage());
            return;
        }

        // Channel 0 / Op 0x00 reserved for Core binary ping/pong
        if (frame.channel == 0 || frame.op == BinaryFrameCodec.CORE_CONTROL_OP) {
            ByteBuf reply = BinaryFrameCodec.encode(
                BinaryFrameCodec.CORE_CONTROL_OP,
                0,
                frame.seq,
                BinaryFrameCodec.FLAG_LAST_CHUNK,
                frame.payload);
            session.sendBinary(reply, false, config.serverLimits.maxBytesPerSecPerSession);
            return;
        }

        ChannelAllocator.Binding binding = session.getChannelAllocator().getByChannel(frame.channel);
        if (binding == null) {
            sendError(session, null, ErrorCodes.NOT_FOUND, "Unknown binary channel: " + frame.channel);
            return;
        }
        ExtensionContainer container = extensionHost.getContainer(binding.extId);
        if (container == null || !container.isActive()) {
            sendError(session, null, ErrorCodes.EXTENSION_UNAVAILABLE, "Extension unavailable: " + binding.extId);
            return;
        }
        BinaryMessageHandler handler = container.getBinaryHandler();
        if (handler == null) {
            sendError(session, null, ErrorCodes.CAPABILITY_DISABLED, "Extension does not handle inbound binary frames");
            return;
        }
        byte[] payload = frame.payload;
        if (frame.isDeflated()) {
            try {
                payload = BinaryFrameCodec.inflate(payload);
            } catch (Exception e) {
                sendError(session, null, ErrorCodes.INVALID_PAYLOAD, "Invalid deflated binary payload");
                return;
            }
        }
        try {
            handler.onBinaryFrame(session.sessionId, binding.subTopic, frame.op, frame.seq, frame.flags, payload);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            extensionHost.onExtensionException(container.id, "binary:" + binding.subTopic, t);
            sendError(session, null, ErrorCodes.INTERNAL_ERROR, t.getMessage());
        }
    }

    private void handleWsAuth(ClientSession session, String reqId, JsonObject root) {
        String token = getString(root, "token");
        AuthLayer.AuthSession auth = authLayer.validateSession(token);
        if (auth == null) {
            sendError(session, reqId, ErrorCodes.UNAUTHORIZED, "Invalid or expired session token");
            return;
        }
        boolean isGuest = "GUEST".equalsIgnoreCase(auth.role);
        OpResolver.OpResult opRes = isGuest
            ? new OpResolver.OpResult(false, "guest_token")
            : authLayer.resolveOp(auth.username);
        session.markAuthenticated(auth.username, opRes.op, opRes.source, auth.role, auth.guestOwner, auth.token);
        sendHello(session);
    }

    private void handleSubscribe(ClientSession session, String reqId, JsonObject root) {
        String topic = getString(root, "topic");
        boolean wantBinary = root.has("wantBinary") && root.get("wantBinary").getAsBoolean();
        if (topic == null || !topic.startsWith("ext.") || !topic.contains(":")) {
            sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, "Topic must follow ext.<id>:<subTopic>");
            return;
        }
        int colon = topic.indexOf(':');
        String extId = topic.substring(4, colon);
        String subTopic = topic.substring(colon + 1);
        ExtensionContainer c = extensionHost.getContainer(extId);
        if (c == null || !c.isActive()) {
            sendError(session, reqId, ErrorCodes.EXTENSION_UNAVAILABLE, "Extension unavailable: " + extId);
            return;
        }
        int chId = sessionManager.subscribe(session, extId, topic, subTopic, wantBinary);
        if (chId < 0) {
            sendError(session, reqId, ErrorCodes.RATE_LIMITED,
                "Subscription limit reached (" + config.serverLimits.maxSubscriptionsPerSession + ")");
            return;
        }
        Map<String, Object> ok = new LinkedHashMap<String, Object>();
        ok.put("type", "subscribe.ok");
        if (reqId != null) ok.put("reqId", reqId);
        ok.put("topic", topic);
        if (wantBinary) {
            ok.put("binaryChannel", Integer.valueOf(chId));
        }
        sendJson(session, ok, false);
    }

    private void handleUnsubscribe(ClientSession session, String reqId, JsonObject root) {
        String topic = getString(root, "topic");
        if (topic != null) {
            sessionManager.unsubscribe(session, topic);
        }
        Map<String, Object> ok = new LinkedHashMap<String, Object>();
        ok.put("type", "unsubscribe.ok");
        if (reqId != null) ok.put("reqId", reqId);
        ok.put("topic", topic);
        sendJson(session, ok, false);
    }

    @SuppressWarnings("unchecked")
    private void handleTierSet(ClientSession session, String reqId, JsonObject root) {
        TierLevel preset = TierLevel.parseOrDefault(getString(root, "preset"), TierLevel.L2);
        Map<String, Map<String, Object>> extOverrides = null;
        if (root.has("extOverrides") && root.get("extOverrides").isJsonObject()) {
            extOverrides = GSON.fromJson(root.get("extOverrides"), Map.class);
        }
        TierGovernor.ApplyResult res = tierGovernor.applySessionTier(session.sessionId, preset, extOverrides);
        Map<String, Object> reply = new LinkedHashMap<String, Object>();
        reply.put("type", "tier.applied");
        if (reqId != null) reply.put("reqId", reqId);
        reply.put("effectivePreset", res.effectivePreset.name());
        reply.put("clamped", Boolean.valueOf(res.clamped));
        reply.put("effectiveParams", res.effectiveParams);
        sendJson(session, reply, false);
    }

    private void handlePlatformAdmin(ClientSession session, String reqId, String type, JsonElement payloadEl) {
        JsonObject payload = (payloadEl != null && payloadEl.isJsonObject()) ? payloadEl.getAsJsonObject() : new JsonObject();
        Map<String, Object> result = new LinkedHashMap<String, Object>();

        // 1. Authenticated non-OP endpoints (read-only vitals, authorized networks, own token management)
        if ("platform.vitals".equals(type)) {
            MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            result.put("protocolVersion", protocolVersion);
            result.put("coreApiVersion", Integer.valueOf(coreApiVersion));
            result.put("modVersion", modVersion);
            result.put("tps", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentTps() * 10.0D) / 10.0D : 20.0D));
            result.put("mspt", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentMspt() * 10.0D) / 10.0D : 0.0D));
            result.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
            result.put("uptimeSeconds", Long.valueOf(perfProbe != null ? perfProbe.getUptimeSeconds() : 0L));
            result.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
            result.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
            result.put("queueDepth", Integer.valueOf(scheduler.getMainQueueDepth()));
            result.put("tasksThisTick", Integer.valueOf(scheduler.getTasksExecutedLastTick()));
            result.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
            result.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
            result.put("networks", networkRegistry != null
                ? networkRegistry.listNetworksFor(session.getUsername(), session.isOp(), session.getRole(),
                    session.getGuestOwner(), config.maxNetworksDisplayed)
                : Collections.emptyList());
            result.put("extensions", extensionHost.buildHelloExtensions());
            sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.networks".equals(type)) {
            result.put("networks", networkRegistry != null
                ? networkRegistry.listNetworksFor(session.getUsername(), session.isOp(), session.getRole(),
                    session.getGuestOwner(), config.maxNetworksDisplayed)
                : Collections.emptyList());
            sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.tokens.list".equals(type)) {
            if (session.isGuest()) {
                sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法管理令牌");
                return;
            }
            result.put("tokens", authLayer.listTokens(session.getUsername(), session.isOp()));
            sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.tokens.issue".equals(type)) {
            if (session.isGuest()) {
                sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法签发令牌");
                return;
            }
            String role = getString(payload, "role");
            String guestName = getString(payload, "guestName");
            String label = getString(payload, "label");
            int ttlHours = payload.has("ttlHours") ? payload.get("ttlHours").getAsInt() : 0;
            String owner = session.isOp() && getString(payload, "ownerName") != null
                ? getString(payload, "ownerName") : session.getUsername();
            Map<String, Object> issued = authLayer.issueAccessToken(owner, role, guestName, label, ttlHours);
            recordAdminAudit(session, "tokens.issue", String.valueOf(issued.get("id")),
                "role=" + issued.get("role") + " owner=" + owner + " ttlHours=" + ttlHours, true);
            result.put("issued", issued);
            result.put("tokens", authLayer.listTokens(session.getUsername(), session.isOp()));
            sendPlatformOk(session, reqId, type, result);
            return;
        }
        if ("platform.tokens.revoke".equals(type)) {
            if (session.isGuest()) {
                sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客会话无法撤销令牌");
                return;
            }
            String tokenId = getString(payload, "id");
            try {
                boolean revoked = authLayer.revokeToken(tokenId, session.getUsername(), session.isOp());
                recordAdminAudit(session, "tokens.revoke", tokenId == null ? "" : tokenId,
                    "revoked=" + revoked, revoked);
                result.put("revoked", Boolean.valueOf(revoked));
                result.put("tokens", authLayer.listTokens(session.getUsername(), session.isOp()));
                sendPlatformOk(session, reqId, type, result);
            } catch (SecurityException se) {
                recordAdminAudit(session, "tokens.revoke", tokenId == null ? "" : tokenId, se.getMessage(), false);
                sendError(session, reqId, ErrorCodes.FORBIDDEN, se.getMessage());
            }
            return;
        }

        // 2. Strictly OP-only Admin Console endpoints
        if (!session.isOp()) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, "OP permission required for " + type);
            return;
        }

        try {
            if ("platform.status".equals(type)) {
                MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
                result.put("protocolVersion", protocolVersion);
                result.put("coreApiVersion", Integer.valueOf(coreApiVersion));
                result.put("modVersion", modVersion);
                result.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
                result.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
                result.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
                result.put("tps", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentTps() * 10.0D) / 10.0D : 20.0D));
                result.put("mspt", Double.valueOf(perfProbe != null ? Math.round(perfProbe.getCurrentMspt() * 10.0D) / 10.0D : 0.0D));
                result.put("uptimeSeconds", Long.valueOf(perfProbe != null ? perfProbe.getUptimeSeconds() : 0L));
                result.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
                result.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
                result.put("sliceJobs", Integer.valueOf(scheduler.getSliceJobCount()));
                result.put("asyncTasks", Integer.valueOf(scheduler.getAsyncTaskCount()));
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("extensions", extensionHost.buildAdminDiagnostics());
                result.put("bridgeHealth", extensionHost.getBridgeHealthList());
                result.put("extMsptBill", perfProbe != null
                    ? perfProbe.buildExtMsptBill(extensionHost, config)
                    : scheduler.buildExtMsptBill(extensionHost, config));
            } else if ("platform.diagnostics".equals(type) || "platform.admin.diagnostics".equals(type)) {
                int extraCache = assetCache != null ? ((Number) assetCache.getStats().get("memoryIcons")).intValue() : 0;
                int netCnt = networkRegistry != null ? networkRegistry.activeNetworkCount() : 0;
                if (perfProbe != null) {
                    result.putAll(perfProbe.buildSnapshot(
                        scheduler.getMainQueueDepth(), netCnt, extraCache, config.toOpsConfigMap()));
                }
                result.put("networkHealth", networkRegistry != null
                    ? networkRegistry.listNetworksFor(session.getUsername(), true, "OP", "", 128)
                    : Collections.emptyList());
                result.put("extMsptBill", perfProbe != null
                    ? perfProbe.buildExtMsptBill(extensionHost, config)
                    : scheduler.buildExtMsptBill(extensionHost, config));
                result.put("bridgeHealth", extensionHost.getBridgeHealthList());
            } else if ("platform.ops.refresh".equals(type)) {
                String targetExt = getString(payload, "ext");
                List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
                for (ExtensionContainer c : extensionHost.listContainers()) {
                    if (!c.isActive()) continue;
                    if (targetExt != null && !targetExt.isEmpty() && !targetExt.equalsIgnoreCase(c.id)) continue;
                    String contractKey = c.id + ".ops.refresh.v1";
                    if (contractBus != null && contractBus.isAvailable(contractKey)) {
                        long t0 = System.nanoTime();
                        Map<String, Object> item = new LinkedHashMap<String, Object>();
                        item.put("ext", c.id);
                        try {
                            ContractResult cr = contractBus.scoped("__ops")
                                .call(contractKey, Collections.<String, Object>singletonMap("force", Boolean.TRUE), 5000L)
                                .get(5, TimeUnit.SECONDS);
                            item.put("ok", Boolean.valueOf(cr.isOk()));
                            item.put("data", cr.isOk() ? cr.getData() : cr.getErrorMessage());
                        } catch (Exception ex) {
                            item.put("ok", Boolean.FALSE);
                            item.put("data", ex.getMessage());
                        }
                        item.put("elapsedMs", Double.valueOf(Math.round(((System.nanoTime() - t0) / 1_000_000.0D) * 100.0D) / 100.0D));
                        results.add(item);
                    }
                }
                result.put("refreshed", results);
                result.put("refreshedAt", Long.valueOf(System.currentTimeMillis()));
            } else if ("platform.service.config.get".equals(type)) {
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("secrets", secretVault != null ? secretVault.listMaskedMetadata() : Collections.emptyList());
                result.put("tokens", authLayer.listTokens(session.getUsername(), true));
            } else if ("platform.service.config.set".equals(type) || "platform.admin.config.update".equals(type)) {
                Boolean perfLog = payload.has("enablePerfLog") ? Boolean.valueOf(payload.get("enablePerfLog").getAsBoolean()) : null;
                Integer maxNets = payload.has("maxNetworksDisplayed") ? Integer.valueOf(payload.get("maxNetworksDisplayed").getAsInt()) : null;
                Boolean consoleEn = payload.has("serverConsoleEnabled") ? Boolean.valueOf(payload.get("serverConsoleEnabled").getAsBoolean()) : null;
                Integer profDur = payload.has("profilerDefaultDurationSec") ? Integer.valueOf(payload.get("profilerDefaultDurationSec").getAsInt()) : null;
                String scanCadence = getString(payload, "scanCadence");
                Double maxTickBudgetMs = (payload.has("maxTickBudgetMs") && !payload.get("maxTickBudgetMs").isJsonNull())
                    ? Double.valueOf(payload.get("maxTickBudgetMs").getAsDouble()) : null;
                Double defaultExtTickQuotaMs = (payload.has("defaultExtTickQuotaMs") && !payload.get("defaultExtTickQuotaMs").isJsonNull())
                    ? Double.valueOf(payload.get("defaultExtTickQuotaMs").getAsDouble()) : null;
                config.updateOpsSettings(
                    perfLog, maxNets, consoleEn, profDur, scanCadence, maxTickBudgetMs, defaultExtTickQuotaMs);
                recordAdminAudit(session, "config.update", "core.ops",
                    "scanCadence=" + config.scanCadence
                        + " maxTickBudgetMs=" + config.serverLimits.maxTickBudgetMs
                        + " defaultExtTickQuotaMs=" + config.defaultExtTickQuotaMs,
                    true);
                result.put("opsConfig", config.toOpsConfigMap());
                result.put("serverLimits", config.serverLimits.toMap());
                result.put("message", "运维配置已更新并持久化到 config/griddeck.cfg");
            } else if ("platform.profiler.status".equals(type)) {
                if (jvmProfiler != null) {
                    result.putAll(jvmProfiler.getStatus());
                }
            } else if ("platform.profiler.start".equals(type)) {
                if (jvmProfiler == null) {
                    throw new IllegalStateException("Profiler unavailable");
                }
                int dur = payload.has("durationSec") ? payload.get("durationSec").getAsInt() : config.profilerDefaultDurationSec;
                int interval = payload.has("intervalMs") ? payload.get("intervalMs").getAsInt() : 20;
                result.putAll(jvmProfiler.startSampling(
                    scheduler.getAsyncPool(), scheduler.getServerMainThread(), dur, interval));
            } else if ("platform.profiler.stop".equals(type)) {
                if (jvmProfiler != null) {
                    result.putAll(jvmProfiler.stopSampling());
                }
            } else if ("platform.profiler.report".equals(type)) {
                String id = getString(payload, "id");
                result.put("report", jvmProfiler.getReport(id));
            } else if ("platform.profiler.compare".equals(type)) {
                String baseId = getString(payload, "baseId");
                String targetId = getString(payload, "targetId");
                result.put("comparison", jvmProfiler.compareReports(baseId, targetId));
            } else if ("platform.qq.status".equals(type)) {
                if (qqBotSpi != null) {
                    result.putAll(qqBotSpi.buildStatusSnapshot(secretVault != null));
                }
            } else if ("platform.console.exec".equals(type)) {
                String cmd = getString(payload, "command");
                boolean confirmed = payload.has("confirmed") && payload.get("confirmed").getAsBoolean();
                result.putAll(consoleService.executeCommand(session.getUsername(), cmd, confirmed));
                result.put("audit", consoleService.listAuditLog());
            } else if ("platform.console.players".equals(type)) {
                String filter = getString(payload, "filter");
                result.put("players", consoleService.listPlayers(filter));
            } else if ("platform.console.presets.list".equals(type)) {
                result.put("presets", consoleService.listPresets());
                result.put("audit", consoleService.listAuditLog());
                result.put("consoleEnabled", Boolean.valueOf(config.serverConsoleEnabled));
            } else if ("platform.console.presets.save".equals(type)) {
                String id = getString(payload, "id");
                String label = getString(payload, "label");
                String cmd = getString(payload, "command");
                String note = getString(payload, "note");
                result.put("presets", consoleService.savePreset(id, label, cmd, note));
            } else if ("platform.console.presets.delete".equals(type)) {
                String id = getString(payload, "id");
                result.put("presets", consoleService.deletePreset(id));
            } else if ("platform.console.audit".equals(type)) {
                result.put("audit", consoleService.listAuditLog());
            } else if ("platform.networks.update".equals(type) || "platform.admin.networks.update".equals(type)) {
                String networkId = getString(payload, "networkId");
                if (payload.has("alias")) {
                    networkRegistry.setAlias(networkId, getString(payload, "alias"));
                }
                if (payload.has("owner")) {
                    networkRegistry.setOwner(networkId, getString(payload, "owner"));
                }
                if (payload.has("allowedGuests") && payload.get("allowedGuests").isJsonArray()) {
                    List<String> guests = new ArrayList<String>();
                    JsonArray arr = payload.getAsJsonArray("allowedGuests");
                    for (JsonElement el : arr) {
                        if (el != null && !el.isJsonNull()) {
                            guests.add(el.getAsString());
                        }
                    }
                    networkRegistry.setAllowedGuests(networkId, guests);
                }
                recordAdminAudit(session, "networks.update", networkId == null ? "" : networkId,
                    "updated network metadata", true);
                result.put("networks", networkRegistry.listNetworksFor(session.getUsername(), true, "OP", "", 128));
            } else if ("platform.resources.stats".equals(type)) {
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
                result.put("secretsCount", Integer.valueOf(secretVault != null ? secretVault.count() : 0));
                ExtensionContainer recipeExt = extensionHost.getContainer("recipe");
                Map<String, Object> recipeCacheMap = new LinkedHashMap<String, Object>();
                recipeCacheMap.put("status", recipeExt != null && recipeExt.isActive()
                    ? "已启用（服务端 400 条/块磁盘索引 + 浏览器 IndexedDB 本地检索）"
                    : "未启用 (ext.recipe)");
                result.put("recipeCache", recipeCacheMap);
                ExtensionContainer aeExt = extensionHost.getContainer("ae");
                Map<String, Object> worldmapCacheMap = new LinkedHashMap<String, Object>();
                worldmapCacheMap.put("status", aeExt != null && aeExt.isActive()
                    ? "已启用（AE2 网络拓扑 2D 世界透视层 + 3D RTS 联动）"
                    : "未启用 (ext.ae)");
                result.put("worldmapCache", worldmapCacheMap);
            } else if ("platform.resources.clear".equals(type)) {
                String target = getString(payload, "target");
                int removed = 0;
                if (assetCache != null) {
                    if ("names".equalsIgnoreCase(target)) {
                        removed = assetCache.clearNameCache();
                    } else {
                        removed = assetCache.clearIconCache();
                    }
                }
                result.put("removed", Integer.valueOf(removed));
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
            } else if ("platform.resources.sync".equals(type)) {
                int notified = 0;
                if (clientLangSyncTrigger != null) {
                    notified = clientLangSyncTrigger.getAsInt();
                } else if (assetCache != null) {
                    assetCache.resetRequestCooldowns();
                }
                result.put("ok", Boolean.TRUE);
                result.put("notifiedClients", Integer.valueOf(notified));
                result.put("assets", assetCache != null ? assetCache.getStats() : Collections.emptyMap());
                result.put("message", notified > 0
                    ? ("已向 " + notified + " 名在线客户端触发中文汉化与图标同步")
                    : "已重置同步队列，当中文客户端进服后将自动上传汉化与图标");
            } else if ("platform.ext.enable".equals(type) || "platform.admin.ext.enable".equals(type)) {
                String id = getString(payload, "id");
                boolean persist = payload.has("persist") && payload.get("persist").getAsBoolean();
                String msg = extensionHost.enableExtension(id, persist);
                recordAdminAudit(session, "ext.enable", id == null ? "" : id, "persist=" + persist + " " + msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.disable".equals(type) || "platform.admin.ext.disable".equals(type)) {
                String id = getString(payload, "id");
                boolean persist = payload.has("persist") && payload.get("persist").getAsBoolean();
                String msg = extensionHost.disableExtension(id, persist);
                recordAdminAudit(session, "ext.disable", id == null ? "" : id, "persist=" + persist + " " + msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.reset".equals(type) || "platform.admin.ext.reset".equals(type)) {
                String id = getString(payload, "id");
                String msg = extensionHost.resetExtension(id);
                recordAdminAudit(session, "ext.reset", id == null ? "" : id, msg, true);
                result.put("message", msg);
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.ext.reload".equals(type) || "platform.admin.ext.reload".equals(type)) {
                int n = extensionHost.reloadWaiting();
                recordAdminAudit(session, "ext.reload", "waiting_dep", "activated=" + n, true);
                result.put("activated", Integer.valueOf(n));
                result.put("extensions", extensionHost.buildAdminDiagnostics());
            } else if ("platform.audit.recent".equals(type)) {
                int limit = (payload.has("limit") && !payload.get("limit").isJsonNull())
                    ? payload.get("limit").getAsInt() : 50;
                String category = getString(payload, "category");
                if (auditLogger != null) {
                    result.put("entries", auditLogger.recent(limit, category));
                    result.put("filePath", auditLogger.getFilePath());
                    result.put("totalBytes", Long.valueOf(auditLogger.getTotalBytes()));
                } else {
                    result.put("entries", Collections.emptyList());
                    result.put("filePath", "");
                    result.put("totalBytes", Long.valueOf(0L));
                }
            } else {
                sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unknown platform admin action: " + type);
                return;
            }
            sendPlatformOk(session, reqId, type, result);
        } catch (IllegalArgumentException iae) {
            sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, iae.getMessage());
        } catch (SecurityException se) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, se.getMessage());
        } catch (Exception e) {
            sendError(session, reqId, ErrorCodes.INTERNAL_ERROR,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
    }

    private void recordAdminAudit(ClientSession session, String action, String target, String details, boolean ok) {
        AuditLogger al = auditLogger;
        if (al != null) {
            String actor = session != null && session.getUsername() != null ? session.getUsername() : "OP";
            String ip = session != null && session.remoteIp != null ? session.remoteIp : "";
            al.record("admin", actor, ip, action, target, details, ok);
        }
    }

    private void sendPlatformOk(ClientSession session, String reqId, String type, Map<String, Object> result) {
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("type", type + ".result");
        if (reqId != null) env.put("reqId", reqId);
        env.put("ok", Boolean.TRUE);
        env.put("payload", result);
        sendJson(session, env, false);
    }

    private void handleExtensionText(ClientSession session, String reqId, String type, JsonElement payload) {
        String rest = type.substring(4); // strip "ext."
        int dot = rest.indexOf('.');
        if (dot <= 0 || dot >= rest.length() - 1) {
            sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, "Extension message must follow ext.<id>.<action>");
            return;
        }
        String extId = rest.substring(0, dot);
        String action = rest.substring(dot + 1);
        ExtensionContainer c = extensionHost.getContainer(extId);
        if (c == null || !c.isActive()) {
            sendError(session, reqId, ErrorCodes.EXTENSION_UNAVAILABLE, "Extension unavailable: " + extId);
            return;
        }
        ExtensionMessageHandler handler = c.getTextHandler(action);
        if (handler == null) {
            sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unhandled action '" + action + "' for extension '" + extId + "'");
            return;
        }
        if (session.isGuest() && isMutatingAction(action)) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客只读令牌不允许执行写操作: " + action);
            return;
        }
        try {
            Object res = handler.handle(session.sessionId, session.getUsername(), session.isOp(), payload);
            Map<String, Object> env = new LinkedHashMap<String, Object>();
            env.put("type", type + ".result");
            if (reqId != null) env.put("reqId", reqId);
            env.put("ok", Boolean.TRUE);
            env.put("payload", res);
            sendJson(session, env, false);
        } catch (IllegalArgumentException iae) {
            sendError(session, reqId, ErrorCodes.INVALID_PAYLOAD, iae.getMessage());
        } catch (SecurityException se) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, se.getMessage());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            extensionHost.onExtensionException(c.id, "text:" + action, t);
            sendError(session, reqId, ErrorCodes.INTERNAL_ERROR,
                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
    }

    private void sendError(ClientSession session, String reqId, String code, String message) {
        Map<String, Object> err = new LinkedHashMap<String, Object>();
        err.put("type", "error");
        if (reqId != null) err.put("reqId", reqId);
        err.put("code", code);
        err.put("message", message == null ? code : message);
        sendJson(session, err, false);
    }

    private void sendJson(ClientSession session, Object obj, boolean coalescable) {
        session.sendText(GSON.toJson(obj), coalescable, config.serverLimits.maxBytesPerSecPerSession);
    }

    private static Map<String, Object> buildScaleMessage(TierGovernor.ScaleSnapshot snap) {
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("type", "scale.report");
        msg.put("ext", snap.extId);
        msg.put("target", snap.target);
        msg.put("level", snap.level.name().toLowerCase());
        msg.put("recommendedTier", snap.recommendedTier.name());
        msg.put("metrics", snap.metrics);
        return msg;
    }

    private static boolean isMutatingAction(String action) {
        if (action == null) return false;
        String a = action.toLowerCase();
        return a.contains("rename") || a.contains("submit") || a.contains("cancel") || a.contains("pause")
            || a.contains("resume") || a.contains("craft") || a.contains("encode") || a.contains("insert")
            || a.contains("write") || a.contains("delete") || a.contains("remove") || a.contains("toggle")
            || a.contains("repair") || a.contains("restock") || a.contains("dispatch") || a.contains("drive")
            || a.contains("recall") || a.contains("hover") || a.contains("rebuild") || a.contains("clear")
            || a.contains("claim") || a.contains("create") || a.contains("update") || a.contains("save")
            || a.contains("overwrite") || a.contains("swap") || a.contains("stash") || a.contains("teleport")
            || a.contains("upload") || a.contains("confirm") || a.contains("exec") || a.contains("spawn")
            || a.contains("recover")
            || a.endsWith(".add") || a.contains(".add.")
            || a.endsWith(".set") || a.contains(".set.")
            || a.endsWith(".pin") || a.contains(".pin.")
            || a.endsWith(".pop") || a.contains(".pop.")
            || a.endsWith(".send") || a.contains(".send.")
            || a.endsWith(".ack") || a.contains(".ack.")
            || a.endsWith(".test") || a.contains(".test.")
            || a.endsWith(".stop") || a.contains(".stop.")
            || a.endsWith(".start") || a.contains(".start.")
            || a.endsWith(".lock") || a.contains(".lock.")
            || a.endsWith(".generate") || a.contains(".generate.")
            || a.endsWith(".action") || a.contains(".action.")
            || a.endsWith(".flow") || a.contains(".flow.");
    }

    private static String getString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }
}
