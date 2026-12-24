package com.general000.griddeck.ext.ai;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.ai.bridge.AiBridgeFactory;
import com.general000.griddeck.ext.ai.bridge.AiPlayerInventoryBridge;
import com.general000.griddeck.ext.ai.service.AiAssistantService;
import com.general000.griddeck.ext.ai.service.AiToolOrchestrator;
import com.general000.griddeck.ext.ai.service.LlmProviderClient;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.ai} — GridDeck 2.6 Multi-Model AI Industrial Commander Extension.
 * <p>
 * Pure vanilla GTNH 2.9.0 compatible: zero Mixin, zero third-party mod imports, and zero
 * cross-extension Java imports (all AE/GT/Recipe/Quest/Planner/Vehicle integration flows strictly
 * through Core's {@code ContractBus}).
 */
public final class AiExtension implements GridDeckExtension {

    private final AiPlayerInventoryBridge customInvBridge;
    private final LlmProviderClient customLlmClient;
    private final OutboundUrlGuard.DnsResolver customDnsResolver;

    private GridDeckContext ctx;
    private AiAssistantService service;

    /** Required public no-arg constructor for {@link java.util.ServiceLoader}. */
    public AiExtension() {
        this(null, null, null);
    }

    AiExtension(AiPlayerInventoryBridge customInvBridge, LlmProviderClient customLlmClient) {
        this(customInvBridge, customLlmClient, null);
    }

    AiExtension(AiPlayerInventoryBridge customInvBridge, LlmProviderClient customLlmClient,
        OutboundUrlGuard.DnsResolver customDnsResolver) {
        this.customInvBridge = customInvBridge;
        this.customLlmClient = customLlmClient;
        this.customDnsResolver = customDnsResolver;
    }

    @Override
    public String id() {
        return "ai";
    }

    @Override
    public String displayName() {
        return "AI Industrial Commander";
    }

    @Override
    public String version() {
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            AiToolOrchestrator.CONTRACT_GT_POWER,
            AiToolOrchestrator.CONTRACT_GT_MACHINES,
            AiToolOrchestrator.CONTRACT_AE_POWER,
            AiToolOrchestrator.CONTRACT_AE_STORAGE,
            AiToolOrchestrator.CONTRACT_AE_TRANSFER,
            AiToolOrchestrator.CONTRACT_AE_CRAFT,
            AiToolOrchestrator.CONTRACT_RECIPE_SEARCH,
            AiToolOrchestrator.CONTRACT_QUEST_QUERY,
            AiToolOrchestrator.CONTRACT_PLANNER_MANAGE,
            AiToolOrchestrator.CONTRACT_VEHICLE_FLEET)));
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("ai.assistant");
    }

    @Override
    public Set<String> capabilities() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "ai.chat",
            "ai.briefing",
            "ai.tools",
            "ai.multi_provider",
            "ai.personal_proxy")));
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        AiPlayerInventoryBridge invBridge = this.customInvBridge != null
            ? this.customInvBridge
            : AiBridgeFactory.createPlayerInventoryBridge(ctx.logger());
        LlmProviderClient llmClient = this.customLlmClient != null
            ? this.customLlmClient
            : LlmProviderClient.defaultHttp();
        this.service = new AiAssistantService(ctx, invBridge, llmClient, System::currentTimeMillis, customDnsResolver);

        // ---- Public Cross-Extension Contract: ai.ops.refresh.v1 ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(service.buildRefreshSummary()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.ai.*) ----
        ctx.registerHandler("config.get", AccessMode.READ_ONLY, (sid, user, op, payload) -> service.getConfig(op));

        ctx.registerHandler("config.save", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可修改服务端共享 AI 配置");
            }
            return service.saveConfig(true, JsonParams.asObj(payload));
        });

        ctx.registerHandler("profile.test", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可测试服务端 AI 模型连通性");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String profileId = JsonParams.str(obj, "profileId");
            if (profileId == null) {
                profileId = JsonParams.str(obj, "id");
            }
            return service.testProfile(true, profileId);
        });

        ctx.registerHandler("personal.test", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许测试个人 AI 代理");
            }
            JsonObject obj = JsonParams.asObj(payload);
            JsonObject eph = extractEphemeralConfig(obj, true);
            return service.testPersonalProxy(user, op, false, eph);
        });

        ctx.registerHandler("briefing", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            String role = resolveRole(ctx, sid, op, isGuest);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            String targetUser = isGuest && !guestOwner.isEmpty() ? guestOwner : user;
            return service.buildBaseBriefing(sid, targetUser, op, role, guestOwner, JsonParams.str(obj, "lang"));
        });

        ctx.registerHandler("chat", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许调用 AI 对话或写操作");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String message = JsonParams.str(obj, "message");
            if (message == null) message = JsonParams.str(obj, "text");
            if (message == null) message = JsonParams.str(obj, "prompt");
            String mode = JsonParams.str(obj, "mode");
            String lang = JsonParams.str(obj, "lang");
            String bridgeId = JsonParams.str(obj, "bridgeId");
            String contextNote = JsonParams.str(obj, "contextNote");
            JsonObject ephemeralConfig = extractEphemeralConfig(obj, false);
            String role = resolveRole(ctx, sid, op, false);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            return service.chat(sid, user, op, false, role, guestOwner,
                message, mode, lang, bridgeId, contextNote, ephemeralConfig);
        });

        ctx.registerHandler("confirm", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许确认执行写操作");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String token = JsonParams.str(obj, "confirmToken");
            if (token == null) token = JsonParams.str(obj, "token");
            String role = resolveRole(ctx, sid, op, false);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            return service.confirmAction(sid, user, op, role, guestOwner, token);
        });

        ctx.registerHandler("cancel", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许取消操作");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String token = JsonParams.str(obj, "confirmToken");
            if (token == null) token = JsonParams.str(obj, "token");
            return service.cancelAction(user, token);
        });

        ctx.registerHandler("history.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> service.listHistory(user));

        ctx.registerHandler("history.clear", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许清空历史记录");
            }
            return service.clearHistory(user);
        });
    }

    @Override
    public void onServerStopping() {
        if (service != null) {
            service.flush();
        }
    }

    @Override
    public void onDisable() {
        if (service != null) {
            service.flush();
            service = null;
        }
        ctx = null;
    }

    private static JsonObject extractEphemeralConfig(JsonObject obj, boolean allowFlatFallback) {
        if (obj == null) return null;
        JsonElement raw = obj.get("ephemeralConfig");
        if (raw != null && raw.isJsonObject()) {
            return raw.getAsJsonObject();
        }
        return allowFlatFallback ? obj : null;
    }

    private static boolean isGuestSession(GridDeckContext ctx, String sid, String user, boolean op) {
        if (op) return false;
        if (ctx != null && ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
            return true;
        }
        return AiAssistantService.isGuestUsername(user);
    }

    private static String resolveRole(GridDeckContext ctx, String sid, boolean op, boolean isGuest) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String role = ctx.sessions().getRole(sid);
            if (role != null && !role.trim().isEmpty()) {
                return role.trim();
            }
        }
        if (op) return "OP";
        return isGuest ? "GUEST" : "OWNER";
    }

    private static String resolveGuestOwner(GridDeckContext ctx, String sid, String user) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String owner = ctx.sessions().getGuestOwner(sid);
            if (owner != null && !owner.trim().isEmpty()) {
                return owner.trim();
            }
        }
        if (user != null) {
            String clean = user.trim();
            if (clean.toLowerCase(Locale.ROOT).startsWith("guest@") && clean.length() > 6) {
                return clean.substring(6).trim();
            }
        }
        return "";
    }
}
