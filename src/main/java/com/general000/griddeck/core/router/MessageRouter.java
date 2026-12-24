package com.general000.griddeck.core.router;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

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
import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.core.util.CoreCryptoUtil;
import com.general000.griddeck.core.util.JsonParams;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.buffer.ByteBuf;

/**
 * Routes WebSocket text JSON frames and binary frames (strictly by Channel ownership).
 *
 * <p>Architecture &amp; security:
 * <ul>
 *   <li>Offloads {@code auth}, {@code platform.*}, {@code ext.*}, and extension binary frames onto a
 *       dedicated bounded business worker pool ({@code GridDeck-RpcWorker}, 12 daemon threads, queue 512)
 *       so Netty's 2-thread EventLoop never stalls.</li>
 *   <li>Pre-validates incoming JSON depth (&lt;= 32) via {@link CoreCryptoUtil#validateJsonDepth}.</li>
 *   <li>Enforces declarative {@link AccessMode} ({@code READ_ONLY}/{@code WRITE_OWNER}/{@code ADMIN_OP})
 *       centrally on both text and binary extension frames (with live OP re-verification).</li>
 *   <li>Enforces {@link NetworkRegistry#canAccess} on network-scoped {@code subscribe} topics.</li>
 *   <li>Caps Channel-0 core control echo payloads at 1 KiB and rate-limits/audits failed WS auth frames.</li>
 * </ul>
 */
public final class MessageRouter implements PlatformAdminDispatcher.ReplySink {

    public static final int MAX_JSON_DEPTH = CoreCryptoUtil.DEFAULT_MAX_JSON_DEPTH;
    public static final int MAX_CORE_CONTROL_BYTES = 1024;
    private static final int WORKER_THREADS = 12;
    private static final int WORKER_QUEUE_CAPACITY = 512;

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
    private final PlatformAdminDispatcher platformDispatcher;

    private volatile NetworkRegistry networkRegistry;
    private volatile AuditLogger auditLogger;
    private volatile ThreadPoolExecutor workerExecutor;
    private volatile boolean inlineDispatchForTests = false;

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
        this.platformDispatcher = new PlatformAdminDispatcher(
            coreApiVersion, protocolVersion, modVersion, config, authLayer,
            sessionManager, extensionHost, scheduler, this);
        this.workerExecutor = createWorkerPool();
    }

    private static ThreadPoolExecutor createWorkerPool() {
        final AtomicInteger idx = new AtomicInteger(0);
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
            WORKER_THREADS,
            WORKER_THREADS,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(WORKER_QUEUE_CAPACITY),
            new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "GridDeck-RpcWorker-" + idx.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    public synchronized void ensureWorkerStarted() {
        if (workerExecutor == null || workerExecutor.isShutdown()) {
            workerExecutor = createWorkerPool();
        }
    }

    public ExecutorService getWorkerExecutor() {
        ensureWorkerStarted();
        return workerExecutor;
    }

    public void setInlineDispatchForTests(boolean inline) {
        this.inlineDispatchForTests = inline;
    }

    public synchronized void shutdown() {
        ThreadPoolExecutor exec = workerExecutor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(3, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
            workerExecutor = null;
        }
    }

    public void setClientLangSyncTrigger(IntSupplier trigger) {
        platformDispatcher.setClientLangSyncTrigger(trigger);
    }

    public void setAuditLogger(AuditLogger auditLogger) {
        this.auditLogger = auditLogger;
        platformDispatcher.setAuditLogger(auditLogger);
    }

    public void attachOpsServices(PerfDiagnosticsProbe perfProbe, NetworkRegistry networkRegistry,
        SecretVault secretVault, JvmHotspotProfiler jvmProfiler, ServerConsoleService consoleService,
        QqBotSpiRegistry qqBotSpi, AssetCacheService assetCache, ContractBus contractBus) {
        this.networkRegistry = networkRegistry;
        platformDispatcher.attachOpsServices(
            perfProbe, networkRegistry, secretVault, jvmProfiler, consoleService, qqBotSpi, assetCache, contractBus);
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

    public void onTextFrame(final ClientSession session, String rawJson) {
        // Pre-validate JSON depth before Gson recursive parsing
        try {
            CoreCryptoUtil.validateJsonDepth(rawJson, MAX_JSON_DEPTH);
        } catch (IllegalArgumentException e) {
            sendError(session, null, ErrorCodes.INVALID_PAYLOAD, e.getMessage());
            return;
        }

        final JsonObject root;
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

        final String type = JsonParams.str(root, "type");
        final String reqId = JsonParams.str(root, "reqId");
        if (type == null || type.trim().isEmpty()) {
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
            dispatchOffEventLoop(session, reqId, new Runnable() {
                @Override
                public void run() {
                    handleWsAuth(session, reqId, root);
                }
            });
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
            final JsonElement payload = root.get("payload");
            dispatchOffEventLoop(session, reqId, new Runnable() {
                @Override
                public void run() {
                    platformDispatcher.dispatch(session, reqId, type, payload);
                }
            });
            return;
        }
        if (type.startsWith("ext.")) {
            final JsonElement payload = root.get("payload");
            dispatchOffEventLoop(session, reqId, new Runnable() {
                @Override
                public void run() {
                    handleExtensionText(session, reqId, type, payload);
                }
            });
            return;
        }

        sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unknown message type: " + type);
    }

    public void onBinaryFrame(final ClientSession session, ByteBuf rawBuf) {
        if (!session.isAuthenticated()) {
            sendError(session, null, ErrorCodes.UNAUTHORIZED, "Authentication required");
            return;
        }
        final BinaryFrameCodec.DecodedFrame frame;
        try {
            frame = BinaryFrameCodec.decode(rawBuf);
        } catch (IllegalArgumentException e) {
            sendError(session, null, ErrorCodes.INVALID_PAYLOAD, e.getMessage());
            return;
        }

        // Channel 0 / Op 0x00 reserved for Core binary ping/pong (strictly capped at 1 KiB)
        if (frame.channel == 0 || frame.op == BinaryFrameCodec.CORE_CONTROL_OP) {
            if (frame.payload.length > MAX_CORE_CONTROL_BYTES) {
                sendError(session, null, ErrorCodes.INVALID_PAYLOAD,
                    "Core binary control payload exceeds " + MAX_CORE_CONTROL_BYTES + " bytes");
                return;
            }
            ByteBuf reply = BinaryFrameCodec.encode(
                BinaryFrameCodec.CORE_CONTROL_OP,
                0,
                frame.seq,
                BinaryFrameCodec.FLAG_LAST_CHUNK,
                frame.payload);
            session.sendBinary(reply, false, config.serverLimits.maxBytesPerSecPerSession);
            return;
        }

        final ChannelAllocator.Binding binding = session.getChannelAllocator().getByChannel(frame.channel);
        if (binding == null) {
            sendError(session, null, ErrorCodes.NOT_FOUND, "Unknown binary channel: " + frame.channel);
            return;
        }
        final ExtensionContainer container = extensionHost.getContainer(binding.extId);
        if (container == null || !container.isActive()) {
            sendError(session, null, ErrorCodes.EXTENSION_UNAVAILABLE, "Extension unavailable: " + binding.extId);
            return;
        }
        final BinaryMessageHandler handler = container.getBinaryHandler();
        if (handler == null) {
            sendError(session, null, ErrorCodes.CAPABILITY_DISABLED, "Extension does not handle inbound binary frames");
            return;
        }

        dispatchOffEventLoop(session, null, new Runnable() {
            @Override
            public void run() {
                AccessMode mode = container.getBinaryAccessMode();
                if (!checkAccessMode(session, null, "binary:" + binding.extId + ":" + binding.subTopic, mode)) {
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
        });
    }

    private void dispatchOffEventLoop(final ClientSession session, final String reqId, final Runnable task) {
        if (inlineDispatchForTests) {
            task.run();
            return;
        }
        ThreadPoolExecutor exec = workerExecutor;
        if (exec == null || exec.isShutdown()) {
            sendError(session, reqId, ErrorCodes.OVERLOADED, "Server router shutting down");
            return;
        }
        try {
            exec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        task.run();
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        if (log != null) {
                            log.warn("[GridDeck] Uncaught RPC worker error", t);
                        }
                        sendError(session, reqId, ErrorCodes.INTERNAL_ERROR,
                            t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                    }
                }
            });
        } catch (RejectedExecutionException rejected) {
            sendError(session, reqId, ErrorCodes.OVERLOADED, "Server RPC worker queue is overloaded; retry shortly");
        }
    }

    private void handleWsAuth(ClientSession session, String reqId, JsonObject root) {
        String ip = session.remoteIp;
        if (authLayer.isRateLimited(ip)) {
            recordAuthAudit("ws", ip, "rate_limited", false);
            sendError(session, reqId, ErrorCodes.RATE_LIMITED, "认证失败次数过多，请稍后再试");
            return;
        }
        String token = JsonParams.str(root, "token");
        AuthLayer.AuthSession auth = authLayer.validateSession(token);
        if (auth == null) {
            authLayer.recordExternalAuthFailure(ip);
            recordAuthAudit("anonymous", ip, "invalid_ws_token", false);
            sendError(session, reqId, ErrorCodes.UNAUTHORIZED, "Invalid or expired session token");
            return;
        }
        authLayer.clearExternalAuthFailure(ip);
        boolean isGuest = "GUEST".equalsIgnoreCase(auth.role);
        OpResolver.OpResult opRes = isGuest
            ? new OpResolver.OpResult(false, "guest_token")
            : authLayer.resolveOp(auth.username);
        session.markAuthenticated(auth.username, opRes.op, opRes.source, auth.role, auth.guestOwner, auth.token);
        recordAuthAudit(auth.username, ip, "role=" + session.getRole(), true);
        sendHello(session);
    }

    private void handleSubscribe(ClientSession session, String reqId, JsonObject root) {
        String topic = JsonParams.str(root, "topic");
        boolean wantBinary = JsonParams.boolVal(root, "wantBinary", false);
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

        // Enforce strict network isolation on network-scoped topics (e.g. ext.<id>:net:<id>, ext.ae:network:<id>:..., ext.ae:<id>)
        if (networkRegistry != null) {
            String scopedNetworkId = extractNetworkIdFromTopic(extId, subTopic);
            if (scopedNetworkId != null) {
                boolean liveOp = !session.isGuest() && authLayer.resolveOp(session.getUsername()).op;
                if (!networkRegistry.canAccess(scopedNetworkId, session.getUsername(), liveOp,
                    session.getRole(), session.getGuestOwner(), false)) {
                    sendError(session, reqId, ErrorCodes.FORBIDDEN,
                        "No access to network subscription: " + scopedNetworkId);
                    return;
                }
            }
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

    private String extractNetworkIdFromTopic(String extId, String subTopic) {
        if (subTopic == null || subTopic.trim().isEmpty()) {
            return null;
        }
        String s = subTopic.trim();
        if (s.startsWith("net:")) {
            return extractBestNetworkId(s.substring(4));
        }
        if (s.startsWith("network:")) {
            return extractBestNetworkId(s.substring(8));
        }
        if ("ae".equals(extId)) {
            return extractBestNetworkId(s);
        }
        return null;
    }

    private String extractBestNetworkId(String rest) {
        if (rest == null || rest.isEmpty()) {
            return null;
        }
        if (networkRegistry != null && networkRegistry.hasNetwork(rest)) {
            return rest;
        }
        int lastColon = rest.lastIndexOf(':');
        if (lastColon > 0) {
            String withoutLast = rest.substring(0, lastColon);
            if (networkRegistry != null && networkRegistry.hasNetwork(withoutLast)) {
                return withoutLast;
            }
            String tail = rest.substring(lastColon + 1);
            if ("storage".equals(tail) || "overview".equals(tail) || "cpus".equals(tail)
                || "telemetry".equals(tail) || "delta".equals(tail) || "events".equals(tail)) {
                return withoutLast;
            }
        }
        return rest;
    }

    private void handleUnsubscribe(ClientSession session, String reqId, JsonObject root) {
        String topic = JsonParams.str(root, "topic");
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
        TierLevel preset = TierLevel.parseOrDefault(JsonParams.str(root, "preset"), TierLevel.L2);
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
        ExtensionContainer.TextHandlerBinding binding = c.getTextHandlerBinding(action);
        if (binding == null || binding.handler == null) {
            sendError(session, reqId, ErrorCodes.NOT_FOUND,
                "Unhandled action '" + action + "' for extension '" + extId + "'");
            return;
        }

        // Declarative AccessMode enforcement (live OP re-check for ADMIN_OP & liveOp propagation)
        if (!checkAccessMode(session, reqId, type, binding.accessMode)) {
            return;
        }

        boolean liveOp = !session.isGuest() && authLayer.resolveOp(session.getUsername()).op;
        ExtensionMessageHandler handler = binding.handler;
        try {
            Object res = handler.handle(session.sessionId, session.getUsername(), liveOp, payload);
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

    private boolean checkAccessMode(ClientSession session, String reqId, String target, AccessMode mode) {
        AccessMode eff = mode == null ? AccessMode.WRITE_OWNER : mode;
        if (eff == AccessMode.READ_ONLY) {
            return true;
        }
        if (eff == AccessMode.WRITE_OWNER) {
            if (session.isGuest()) {
                sendError(session, reqId, ErrorCodes.FORBIDDEN, "访客只读令牌不允许执行写操作: " + target);
                return false;
            }
            return true;
        }
        // ADMIN_OP: re-verify live OP status via OpResolver
        if (session.isGuest()) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, "OP permission required for " + target);
            return false;
        }
        OpResolver.OpResult opRes = authLayer.resolveOp(session.getUsername());
        session.refreshOpStatus(opRes.op, opRes.source);
        if (!opRes.op) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, "OP permission required for " + target);
            return false;
        }
        return true;
    }

    private void recordAuthAudit(String actor, String ip, String details, boolean ok) {
        AuditLogger al = auditLogger;
        if (al != null) {
            al.record("auth", actor, ip, "ws.auth", actor, details, ok);
        }
    }

    @Override
    public void sendPlatformOk(ClientSession session, String reqId, String type, Map<String, Object> result) {
        Map<String, Object> env = new LinkedHashMap<String, Object>();
        env.put("type", type + ".result");
        if (reqId != null) env.put("reqId", reqId);
        env.put("ok", Boolean.TRUE);
        env.put("payload", result);
        sendJson(session, env, false);
    }

    @Override
    public void sendError(ClientSession session, String reqId, String code, String message) {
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
}
