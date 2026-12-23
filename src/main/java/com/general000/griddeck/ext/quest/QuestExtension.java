package com.general000.griddeck.ext.quest;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.quest.bridge.BqApiProbe;
import com.general000.griddeck.ext.quest.bridge.QuestBridge;
import com.general000.griddeck.ext.quest.service.QuestCoordinatorService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.quest} — Vanilla GTNH 2.9.0 BetterQuesting Integration Extension.
 * <p>
 * Pure reflection bridge under {@code ext/quest/bridge/}; zero compile-time {@code betterquesting.*},
 * {@code bq_standard.*}, {@code appeng.*}, or {@code gregtech.*} imports; communicates with
 * {@code ext.ae} strictly via {@code ae.storage.query.v1} and {@code ae.storage.transfer.v1}.
 */
public final class QuestExtension implements GridDeckExtension {

    private GridDeckContext ctx;
    private QuestBridge bridge;
    private QuestCoordinatorService coordinator;

    @Override
    public String id() {
        return "quest";
    }

    @Override
    public String displayName() {
        return "BetterQuesting";
    }

    @Override
    public String version() {
        return "2.1.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            QuestCoordinatorService.CONTRACT_AE_QUERY,
            QuestCoordinatorService.CONTRACT_AE_TRANSFER)));
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("quest.book");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.quest.read");
        if (bridge != null && bridge.isAvailable()) {
            caps.add("ext.quest.submit");
            caps.add("ext.quest.claim");
        }
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = BqApiProbe.createBridge(ctx.assets(), ctx.logger());
        ctx.reportBridgeHealth(
            "betterquesting",
            bridge.getHealthStatus(),
            bridge.getDetectedVersion(),
            bridge.getHealthDetail());
        this.coordinator = new QuestCoordinatorService(ctx, bridge);

        // ---- Cross-Extension Contracts ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(coordinator.buildRefreshSummary()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("query", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(coordinator.handleQueryContract(payload)));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("QUEST_QUERY_FAILED", e.getMessage()));
            }
        });

        // ---- RPC Handlers (ext.quest.*) ----
        ctx.registerHandler("lines.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String targetPlayer = resolveReadPlayer(str(obj, "player"), user);
            return coordinator.listLines(targetPlayer);
        });

        ctx.registerHandler("line.graph", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String lineId = str(obj, "lineId");
            if (lineId == null || lineId.trim().isEmpty()) {
                throw new IllegalArgumentException("缺少 lineId");
            }
            String targetPlayer = resolveReadPlayer(str(obj, "player"), user);
            return coordinator.getLineGraph(lineId, targetPlayer);
        });

        ctx.registerHandler("detail", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String questId = str(obj, "questId");
            if (questId == null || questId.trim().isEmpty()) {
                throw new IllegalArgumentException("缺少 questId");
            }
            String bridgeId = str(obj, "bridgeId");
            String targetPlayer = resolveReadPlayer(str(obj, "player"), user);
            return coordinator.getQuestDetail(questId, bridgeId, targetPlayer);
        });

        ctx.registerHandler("submit", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String questId = str(obj, "questId");
            if (questId == null || questId.trim().isEmpty()) {
                throw new IllegalArgumentException("缺少 questId");
            }
            int taskIndex = intVal(obj, "taskIndex", -1);
            String bridgeId = str(obj, "bridgeId");
            boolean chainPrereqs = boolVal(obj, "chainPrereqs", false);
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            String actorPlayer = resolveWritePlayer(str(obj, "player"), user, op);
            String auditActor = auditActor(user, actorPlayer);
            try {
                Map<String, Object> res = coordinator.submitQuestTask(
                    questId, taskIndex, bridgeId, chainPrereqs, actorPlayer, isGuest);
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "submit",
                    questId.trim(),
                    "player=" + actorPlayer
                        + ", taskIndex=" + taskIndex
                        + ", chain=" + chainPrereqs
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", ok=" + (res != null ? res.get("ok") : Boolean.FALSE)
                        + ", state=" + safeAudit(res != null ? res.get("state") : null, "")
                        + ", msg=" + safeAudit(res != null ? res.get("message") : null, ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "submit",
                    questId.trim(),
                    "player=" + actorPlayer
                        + ", taskIndex=" + taskIndex
                        + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("claim", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String questId = str(obj, "questId");
            if (questId == null || questId.trim().isEmpty()) {
                throw new IllegalArgumentException("缺少 questId");
            }
            String bridgeId = str(obj, "bridgeId");
            Map<Integer, Integer> choices = parseChoiceSelections(obj);
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            String actorPlayer = resolveWritePlayer(str(obj, "player"), user, op);
            String auditActor = auditActor(user, actorPlayer);
            try {
                Map<String, Object> res = coordinator.claimQuestRewardToAe(
                    questId, bridgeId, choices, actorPlayer, isGuest);
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "claim",
                    questId.trim(),
                    "player=" + actorPlayer
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", choices=" + choices.size()
                        + ", ok=" + (res != null ? res.get("ok") : Boolean.FALSE)
                        + ", state=" + safeAudit(res != null ? res.get("state") : null, "")
                        + ", msg=" + safeAudit(res != null ? res.get("message") : null, ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "claim",
                    questId.trim(),
                    "player=" + actorPlayer
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("search", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String query = str(obj, "query");
            String state = str(obj, "state");
            boolean mainOnly = boolVal(obj, "mainOnly", false);
            int limit = intVal(obj, "limit", QuestCoordinatorService.DEFAULT_SEARCH_LIMIT);
            String targetPlayer = resolveReadPlayer(str(obj, "player"), user);
            return coordinator.searchQuests(query, state, mainOnly, limit, targetPlayer);
        });

        ctx.registerHandler("claim.all", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String lineId = str(obj, "lineId");
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            String actorPlayer = resolveWritePlayer(str(obj, "player"), user, op);
            String auditActor = auditActor(user, actorPlayer);
            String target = (lineId != null && !lineId.trim().isEmpty()) ? lineId.trim() : "all";
            try {
                Map<String, Object> res = coordinator.claimAllUnclaimedToAe(bridgeId, lineId, actorPlayer, isGuest);
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "claim.all",
                    target,
                    "player=" + actorPlayer
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", ok=" + (res != null ? res.get("ok") : Boolean.FALSE)
                        + ", claimedCount=" + (res != null ? res.get("claimedCount") : Integer.valueOf(0))
                        + ", msg=" + safeAudit(res != null ? res.get("message") : null, ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "claim.all",
                    target,
                    "player=" + actorPlayer
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });
    }

    @Override
    public void onDisable() {
        this.coordinator = null;
        this.bridge = null;
        this.ctx = null;
    }

    private static String resolveReadPlayer(String requested, String sessionUser) {
        if (requested != null && !requested.trim().isEmpty()) {
            return requested.trim();
        }
        if (sessionUser == null) return "";
        String clean = sessionUser.trim();
        if (clean.toLowerCase(Locale.ROOT).startsWith("guest@") && clean.length() > 6) {
            return clean.substring(6).trim();
        }
        return clean;
    }

    private static String resolveWritePlayer(String requested, String sessionUser, boolean op) {
        if (op && requested != null && !requested.trim().isEmpty()) {
            return requested.trim();
        }
        return sessionUser != null ? sessionUser.trim() : "";
    }

    private static String auditActor(String sessionUser, String fallbackPlayer) {
        if (sessionUser != null && !sessionUser.trim().isEmpty()) {
            return sessionUser.trim();
        }
        return fallbackPlayer != null ? fallbackPlayer.trim() : "";
    }

    private static String safeAudit(Object val, String def) {
        if (val == null) return def;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? def : s;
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
            } catch (Throwable ignored) {}
        }
        return QuestCoordinatorService.isGuestPlayer(user);
    }

    private static Map<Integer, Integer> parseChoiceSelections(JsonObject obj) {
        Map<Integer, Integer> out = new LinkedHashMap<Integer, Integer>();
        if (obj == null) return out;
        JsonElement raw = obj.get("choiceSelections");
        if (raw != null && raw.isJsonObject()) {
            JsonObject mapObj = raw.getAsJsonObject();
            for (Map.Entry<String, JsonElement> e : mapObj.entrySet()) {
                if (e.getValue() == null || e.getValue().isJsonNull()) continue;
                try {
                    int k = Integer.parseInt(e.getKey().trim());
                    int v = e.getValue().getAsInt();
                    out.put(Integer.valueOf(k), Integer.valueOf(v));
                } catch (Exception ignored) {}
            }
        } else if (raw != null && raw.isJsonArray()) {
            JsonArray arr = raw.getAsJsonArray();
            for (int i = 0; i < arr.size(); i++) {
                JsonElement el = arr.get(i);
                if (el == null || el.isJsonNull()) continue;
                try {
                    out.put(Integer.valueOf(i), Integer.valueOf(el.getAsInt()));
                } catch (Exception ignored) {}
            }
        } else if (obj.has("choiceIndex") && !obj.get("choiceIndex").isJsonNull()) {
            try {
                out.put(Integer.valueOf(0), Integer.valueOf(obj.get("choiceIndex").getAsInt()));
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception ignored) {
            return def;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception ignored) {
            return def;
        }
    }
}
