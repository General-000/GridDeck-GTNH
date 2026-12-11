package com.general000.griddeck.core.router;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.net.BinaryFrameCodec;
import com.general000.griddeck.core.net.ChannelAllocator;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.TierGovernor;
import com.google.gson.Gson;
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
        msg.put("user", user);

        msg.put("serverLimits", config.serverLimits.toMap());
        msg.put("extensions", extensionHost.buildHelloExtensions());
        msg.put("capabilities", new ArrayList<String>(extensionHost.aggregateCapabilities()));
        msg.put("effectiveParams", tierGovernor.computeEffectiveParamsForSession(session.sessionId));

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
        OpResolver.OpResult opRes = authLayer.resolveOp(auth.username);
        session.markAuthenticated(auth.username, opRes.op, opRes.source, auth.token);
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
        if (!session.isOp()) {
            sendError(session, reqId, ErrorCodes.FORBIDDEN, "OP permission required for " + type);
            return;
        }
        JsonObject payload = (payloadEl != null && payloadEl.isJsonObject()) ? payloadEl.getAsJsonObject() : new JsonObject();
        Map<String, Object> result = new LinkedHashMap<String, Object>();

        if ("platform.status".equals(type)) {
            result.put("protocolVersion", protocolVersion);
            result.put("coreApiVersion", Integer.valueOf(coreApiVersion));
            result.put("modVersion", modVersion);
            result.put("activeSessions", Integer.valueOf(sessionManager.activeCount()));
            result.put("totalSubscriptions", Integer.valueOf(sessionManager.totalSubscriptions()));
            result.put("lastTickUsedMs", Double.valueOf(Math.round(scheduler.getLastTickUsedMs() * 100.0D) / 100.0D));
            result.put("serverLimits", config.serverLimits.toMap());
            result.put("extensions", extensionHost.buildAdminDiagnostics());
        } else if ("platform.ext.enable".equals(type)) {
            String id = getString(payload, "id");
            boolean persist = payload.has("persist") && payload.get("persist").getAsBoolean();
            result.put("message", extensionHost.enableExtension(id, persist));
            result.put("extensions", extensionHost.buildAdminDiagnostics());
        } else if ("platform.ext.disable".equals(type)) {
            String id = getString(payload, "id");
            boolean persist = payload.has("persist") && payload.get("persist").getAsBoolean();
            result.put("message", extensionHost.disableExtension(id, persist));
            result.put("extensions", extensionHost.buildAdminDiagnostics());
        } else if ("platform.ext.reset".equals(type)) {
            String id = getString(payload, "id");
            result.put("message", extensionHost.resetExtension(id));
            result.put("extensions", extensionHost.buildAdminDiagnostics());
        } else if ("platform.ext.reload".equals(type)) {
            int n = extensionHost.reloadWaiting();
            result.put("activated", Integer.valueOf(n));
            result.put("extensions", extensionHost.buildAdminDiagnostics());
        } else {
            sendError(session, reqId, ErrorCodes.NOT_FOUND, "Unknown platform admin action: " + type);
            return;
        }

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

    private static String getString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }
}
