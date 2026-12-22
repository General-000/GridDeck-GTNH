package com.general000.griddeck.ext.ai;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.ai.bridge.AiBridgeFactory;
import com.general000.griddeck.ext.ai.bridge.AiPlayerInventoryBridge;
import com.general000.griddeck.ext.ai.service.AiAssistantService;
import com.general000.griddeck.ext.ai.service.AiToolOrchestrator;
import com.general000.griddeck.ext.ai.service.LlmProviderClient;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.ai} — GridDeck 2.0 Multi-Model AI Industrial Commander Extension.
 * <p>
 * Pure vanilla GTNH 2.9.0 compatible: zero Mixin, zero third-party mod imports, and zero
 * cross-extension Java imports (all AE/GT/Recipe/Quest/Planner/Vehicle integration flows strictly
 * through Core's {@code ContractBus}).
 */
public final class AiExtension implements GridDeckExtension {

    private final AiPlayerInventoryBridge customInvBridge;
    private final LlmProviderClient customLlmClient;

    private GridDeckContext ctx;
    private AiAssistantService service;

    /** Required public no-arg constructor for {@link java.util.ServiceLoader}. */
    public AiExtension() {
        this(null, null);
    }

    AiExtension(AiPlayerInventoryBridge customInvBridge, LlmProviderClient customLlmClient) {
        this.customInvBridge = customInvBridge;
        this.customLlmClient = customLlmClient;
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
        return "2.0.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            AiToolOrchestrator.CONTRACT_GT_POWER,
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
            "ai.multi_provider")));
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
        this.service = new AiAssistantService(ctx, invBridge, llmClient, System::currentTimeMillis);

        // ---- Public Cross-Extension Contract: ai.ops.refresh.v1 ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(service.buildRefreshSummary()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.ai.*) ----
        ctx.registerHandler("config.get", (sid, user, op, payload) -> service.getConfig(op));

        ctx.registerHandler("config.save", (sid, user, op, payload) ->
            service.saveConfig(op, asObj(payload)));

        ctx.registerHandler("profile.test", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String profileId = str(obj, "profileId");
            if (profileId == null) {
                profileId = str(obj, "id");
            }
            return service.testProfile(op, profileId);
        });

        ctx.registerHandler("briefing", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return service.buildBaseBriefing(user, op, str(obj, "lang"));
        });

        ctx.registerHandler("chat", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String message = str(obj, "message");
            if (message == null) message = str(obj, "text");
            if (message == null) message = str(obj, "prompt");
            String mode = str(obj, "mode");
            String lang = str(obj, "lang");
            String bridgeId = str(obj, "bridgeId");
            String contextNote = str(obj, "contextNote");
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            return service.chat(user, op, isGuest, message, mode, lang, bridgeId, contextNote);
        });

        ctx.registerHandler("confirm", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String token = str(obj, "confirmToken");
            if (token == null) token = str(obj, "token");
            return service.confirmAction(user, op, token);
        });

        ctx.registerHandler("cancel", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String token = str(obj, "confirmToken");
            if (token == null) token = str(obj, "token");
            return service.cancelAction(user, token);
        });

        ctx.registerHandler("history.list", (sid, user, op, payload) -> service.listHistory(user));

        ctx.registerHandler("history.clear", (sid, user, op, payload) -> service.clearHistory(user));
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

    private static boolean isGuestSession(GridDeckContext ctx, String sid, String user, boolean op) {
        if (op) return false;
        if (ctx != null && ctx.sessions() != null && sid != null) {
            SessionQuery sq = ctx.sessions();
            try {
                Method m = sq.getClass().getMethod("isGuest", String.class);
                Object r = m.invoke(sq, sid);
                if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                    return true;
                }
            } catch (Throwable ignored) {
                // optional method on SessionQuery implementations
            }
        }
        return AiAssistantService.isGuestUsername(user);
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
}
