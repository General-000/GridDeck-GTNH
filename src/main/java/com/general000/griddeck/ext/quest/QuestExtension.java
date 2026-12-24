package com.general000.griddeck.ext.quest;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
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

    private final QuestBridge customBridge;
    private GridDeckContext ctx;
    private QuestBridge bridge;
    private QuestCoordinatorService coordinator;

    public QuestExtension() {
        this(null);
    }

    QuestExtension(QuestBridge customBridge) {
        this.customBridge = customBridge;
    }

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
        return "2.6.0";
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
        this.bridge = customBridge != null ? customBridge : BqApiProbe.createBridge(ctx.assets(), ctx.logger());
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
        ctx.registerHandler("lines.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String targetPlayer = resolveReadPlayer(ctx, sid, JsonParams.str(obj, "player"), user, op);
            return coordinator.listLines(targetPlayer);
        });

        ctx.registerHandler("line.graph", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String lineId = JsonParams.strNonEmpty(obj, "lineId");
            String targetPlayer = resolveReadPlayer(ctx, sid, JsonParams.str(obj, "player"), user, op);
            return coordinator.getLineGraph(lineId, targetPlayer);
        });

        ctx.registerHandler("detail", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String questId = JsonParams.strNonEmpty(obj, "questId");
            String bridgeId = JsonParams.str(obj, "bridgeId");
            if (!isBlank(bridgeId) && !ctx.canAccessNetwork(sid, bridgeId.trim(), false)) {
                throw new SecurityException("无权访问目标 AE 网络: " + bridgeId.trim());
            }
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            String role = resolveRole(ctx, sid, op, isGuest);
            String targetPlayer = resolveReadPlayer(ctx, sid, JsonParams.str(obj, "player"), user, op);
            return coordinator.getQuestDetail(questId, bridgeId, targetPlayer, user, op, role, guestOwner);
        });

        ctx.registerHandler("submit", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String questId = JsonParams.strNonEmpty(obj, "questId");
            int taskIndex = JsonParams.intVal(obj, "taskIndex", -1);
            String bridgeId = JsonParams.str(obj, "bridgeId");
            boolean chainPrereqs = JsonParams.boolVal(obj, "chainPrereqs", false);
            String operationId = JsonParams.str(obj, "operationId");
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许提交任务");
            }
            if (!isBlank(bridgeId) && !ctx.canAccessNetwork(sid, bridgeId.trim(), true)) {
                throw new SecurityException("无权操作目标 AE 网络: " + bridgeId.trim());
            }
            String actorPlayer = resolveWritePlayer(JsonParams.str(obj, "player"), user, op);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            String role = resolveRole(ctx, sid, op, false);
            String auditActor = auditActor(user, actorPlayer);
            try {
                Map<String, Object> res = coordinator.submitQuestTask(
                    questId, taskIndex, bridgeId, chainPrereqs, actorPlayer, false, op, role, guestOwner, operationId);
                ctx.recordAudit(
                    "quest",
                    auditActor,
                    "submit",
                    questId.trim(),
                    "player=" + actorPlayer
                        + ", taskIndex=" + taskIndex
                        + ", chain=" + chainPrereqs
                        + ", bridge=" + safeAudit(bridgeId, "auto")
                        + ", opId=" + safeAudit(res != null ? res.get("operationId") : operationId, "")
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
                        + ", opId=" + safeAudit(operationId, "")
                        + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("operation.status", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String operationId = JsonParams.strNonEmpty(obj, "operationId");
            return coordinator.getOperationStatus(operationId, user, op);
        });

        ctx.registerHandler("claim", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String questId = JsonParams.strNonEmpty(obj, "questId");
            String bridgeId = JsonParams.str(obj, "bridgeId");
            Map<Integer, Integer> choices = parseChoiceSelections(obj);
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许领取任务奖励");
            }
            if (!isBlank(bridgeId) && !ctx.canAccessNetwork(sid, bridgeId.trim(), true)) {
                throw new SecurityException("无权操作目标 AE 网络: " + bridgeId.trim());
            }
            String actorPlayer = resolveWritePlayer(JsonParams.str(obj, "player"), user, op);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            String role = resolveRole(ctx, sid, op, false);
            String auditActor = auditActor(user, actorPlayer);
            try {
                Map<String, Object> res = coordinator.claimQuestRewardToAe(
                    questId, bridgeId, choices, actorPlayer, false, op, role, guestOwner);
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

        ctx.registerHandler("search", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String query = JsonParams.str(obj, "query");
            String state = JsonParams.str(obj, "state");
            boolean mainOnly = JsonParams.boolVal(obj, "mainOnly", false);
            int limit = JsonParams.intVal(obj, "limit", QuestCoordinatorService.DEFAULT_SEARCH_LIMIT);
            String targetPlayer = resolveReadPlayer(ctx, sid, JsonParams.str(obj, "player"), user, op);
            return coordinator.searchQuests(query, state, mainOnly, limit, targetPlayer);
        });

        ctx.registerHandler("claim.all", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = JsonParams.str(obj, "bridgeId");
            String lineId = JsonParams.str(obj, "lineId");
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话不允许批量领取任务奖励");
            }
            if (!isBlank(bridgeId) && !ctx.canAccessNetwork(sid, bridgeId.trim(), true)) {
                throw new SecurityException("无权操作目标 AE 网络: " + bridgeId.trim());
            }
            String actorPlayer = resolveWritePlayer(JsonParams.str(obj, "player"), user, op);
            String guestOwner = resolveGuestOwner(ctx, sid, user);
            String role = resolveRole(ctx, sid, op, false);
            String auditActor = auditActor(user, actorPlayer);
            String target = !isBlank(lineId) ? lineId.trim() : "all";
            try {
                Map<String, Object> res = coordinator.claimAllUnclaimedToAe(
                    bridgeId, lineId, actorPlayer, false, op, role, guestOwner);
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

    private String resolveReadPlayer(GridDeckContext ctx, String sid, String requested, String sessionUser,
        boolean op) {
        String req = requested != null ? requested.trim() : "";
        String cleanUser = sessionUser != null ? sessionUser.trim() : "";
        if (op) {
            return !req.isEmpty() ? req : cleanUser;
        }
        boolean isGuest = isGuestSession(ctx, sid, cleanUser, false);
        if (isGuest) {
            String owner = resolveGuestOwner(ctx, sid, cleanUser);
            if (!req.isEmpty() && !owner.isEmpty()
                && !req.equalsIgnoreCase(owner)
                && (coordinator == null || !coordinator.isSamePartyMember(owner, req))) {
                throw new SecurityException("访客会话无权查看其他玩家的任务进度");
            }
            return !req.isEmpty() ? req : owner;
        }
        if (!req.isEmpty() && !cleanUser.isEmpty()
            && !req.equalsIgnoreCase(cleanUser)
            && (coordinator == null || !coordinator.isSamePartyMember(cleanUser, req))) {
            throw new SecurityException("无权查看其他玩家的任务进度");
        }
        return !req.isEmpty() ? req : cleanUser;
    }

    private static String resolveWritePlayer(String requested, String sessionUser, boolean op) {
        String req = requested != null ? requested.trim() : "";
        String cleanUser = sessionUser != null ? sessionUser.trim() : "";
        if (op && !req.isEmpty()) {
            return req;
        }
        if (!req.isEmpty() && !cleanUser.isEmpty() && !req.equalsIgnoreCase(cleanUser)) {
            throw new SecurityException("非管理员不能代其他玩家提交或领取任务");
        }
        return cleanUser;
    }

    private static String auditActor(String sessionUser, String fallbackPlayer) {
        if (!isBlank(sessionUser)) {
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
        if (ctx != null && ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
            return true;
        }
        return QuestCoordinatorService.isGuestPlayer(user);
    }

    private static String resolveGuestOwner(GridDeckContext ctx, String sid, String user) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String owner = ctx.sessions().getGuestOwner(sid);
            if (!isBlank(owner)) {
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

    private static String resolveRole(GridDeckContext ctx, String sid, boolean op, boolean isGuest) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String role = ctx.sessions().getRole(sid);
            if (!isBlank(role)) {
                return role.trim();
            }
        }
        if (op) return "OP";
        return isGuest ? "GUEST" : "OWNER";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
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
}
