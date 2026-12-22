package com.general000.griddeck.ext.social;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.social.bridge.SocialBridgeFactory;
import com.general000.griddeck.ext.social.bridge.SocialChatBridge;
import com.general000.griddeck.ext.social.service.SocialService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.social} — Wave 4 Bidirectional Web &lt;-&gt; Minecraft Chat, Online Player Directory,
 * and Authenticated Screenshot Sharing Extension.
 * <p>
 * Strictly vanilla GTNH 2.9.0 / Forge 1.7.10 only; zero Mixin, zero third-party mod imports,
 * and zero cross-extension Java imports. Exposes {@code social.broadcast.v1} and
 * {@code social.ops.refresh.v1} via Core's {@code ContractBus}.
 */
public final class SocialExtension implements GridDeckExtension {

    private static final String PLAYERS_POLL_TASK_ID = "social_players_poll";
    private static final long PLAYERS_POLL_PERIOD_MS = 5_000L;

    private final SocialChatBridge customBridge;
    private GridDeckContext ctx;
    private SocialChatBridge bridge;
    private SocialService socialService;

    public SocialExtension() {
        this(null);
    }

    public SocialExtension(SocialChatBridge customBridge) {
        this.customBridge = customBridge;
    }

    @Override
    public String id() {
        return "social";
    }

    @Override
    public String displayName() {
        return "Social & Chat";
    }

    @Override
    public String version() {
        return "2.0.0-alpha.4";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("social.chat");
    }

    @Override
    public Set<String> capabilities() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "social.chat",
            "social.players",
            "social.screenshots")));
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = customBridge != null ? customBridge : SocialBridgeFactory.createBridge(ctx.logger());
        this.socialService = new SocialService(ctx, this.bridge);
        this.socialService.start();

        // Zero-subscriber hibernation: only poll live player pings/dimensions while chat:live has subscribers
        ctx.onTopicActivity(SocialService.TOPIC_CHAT_LIVE, (subTopic, subscriberCount, active) -> {
            GridDeckContext c = this.ctx;
            if (c == null) {
                return;
            }
            if (active && subscriberCount > 0) {
                c.scheduleAsync(PLAYERS_POLL_TASK_ID, () -> {
                    SocialService svc = this.socialService;
                    if (svc != null) {
                        svc.publishPlayersUpdate();
                    }
                }, PLAYERS_POLL_PERIOD_MS);
            } else {
                c.cancelTask(PLAYERS_POLL_TASK_ID);
            }
        });

        // ---- Cross-Extension Contracts ----
        ctx.contracts().provide("broadcast", 1, ExecutionMode.ASYNC,
            payload -> CompletableFuture.completedFuture(socialService.handleBroadcastContract(payload)));

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(socialService.handleOpsRefresh()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.social.*) ----
        ctx.registerHandler("chat.history", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            int limit = intVal(obj, "limit", SocialService.MAX_HISTORY);
            return socialService.getHistory(limit, user, op);
        });

        ctx.registerHandler("chat.send", (sid, user, op, payload) -> {
            if (isGuestSession(ctx, sid, user, op)) {
                throw new SecurityException("访客只读会话不允许发送聊天消息");
            }
            JsonObject obj = asObj(payload);
            String text = str(obj, "text");
            if (text == null) {
                text = str(obj, "message");
            }
            String attachmentId = str(obj, "attachmentId");
            return socialService.sendWebMessage(user, op, text, attachmentId);
        });

        ctx.registerHandler("players.list", (sid, user, op, payload) -> socialService.listPlayers(user, op));

        ctx.registerHandler("screenshot.upload", (sid, user, op, payload) -> {
            if (isGuestSession(ctx, sid, user, op)) {
                throw new SecurityException("访客只读会话不允许上传截图");
            }
            JsonObject obj = asObj(payload);
            String filename = str(obj, "filename");
            if (filename == null) {
                filename = str(obj, "name");
            }
            String mimeType = str(obj, "mimeType");
            if (mimeType == null) {
                mimeType = str(obj, "mime");
            }
            String dataBase64 = str(obj, "dataBase64");
            if (dataBase64 == null) {
                dataBase64 = str(obj, "dataUrl");
            }
            String caption = str(obj, "caption");
            if (caption == null) {
                caption = str(obj, "text");
            }
            return socialService.uploadScreenshot(user, op, filename, mimeType, dataBase64, caption);
        });

        ctx.registerHandler("screenshot.get", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String attachmentId = str(obj, "attachmentId");
            if (attachmentId == null) {
                attachmentId = str(obj, "id");
            }
            return socialService.getScreenshot(attachmentId);
        });
    }

    @Override
    public void onServerStopping() {
        if (socialService != null) {
            socialService.flush();
        }
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask(PLAYERS_POLL_TASK_ID);
            ctx = null;
        }
        if (socialService != null) {
            socialService.shutdown();
            socialService = null;
        }
        bridge = null;
    }

    // ---- Helpers ----

    private static boolean isGuestSession(GridDeckContext ctx, String sid, String user, boolean op) {
        if (op) {
            return false;
        }
        if (ctx != null && ctx.sessions() != null && sid != null) {
            SessionQuery sq = ctx.sessions();
            try {
                Method m = sq.getClass().getMethod("isGuest", String.class);
                Object r = m.invoke(sq, sid);
                if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return user != null && user.trim().toLowerCase(Locale.ROOT).startsWith("guest@");
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsInt();
        } catch (Exception ignored) {
            return def;
        }
    }
}
