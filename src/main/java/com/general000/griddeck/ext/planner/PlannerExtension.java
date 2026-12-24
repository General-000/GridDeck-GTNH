package com.general000.griddeck.ext.planner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.planner.model.PlanTarget;
import com.general000.griddeck.ext.planner.service.PlannerService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.planner} — Pure Vanilla GTNH 2.9.0 Base Production Planner &amp; Stage Checklist Extension.
 * <p>
 * Zero blocks/items/TESRs, zero external mod dependencies, and zero cross-extension Java imports.
 * Soft-integrates with {@code ext.ae} strictly via {@code ae.storage.query.v1} and exposes
 * {@code planner.manage.v1} for downstream automation / AI assistant integration.
 */
public final class PlannerExtension implements GridDeckExtension {

    private PlannerService plannerService;

    @Override
    public String id() {
        return "planner";
    }

    @Override
    public String displayName() {
        return "Production Planner";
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
            PlannerService.CONTRACT_AE_STORAGE,
            PlannerService.CONTRACT_AE_STORAGE_BATCH)));
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("planner.board");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.planner.read");
        caps.add("ext.planner.write");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.plannerService = new PlannerService(ctx);

        // ---- Cross-Extension Contracts ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(plannerService.refreshFromDisk()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("manage", 1, ExecutionMode.ASYNC,
            payload -> CompletableFuture.completedFuture(plannerService.handleManageContract(payload)));

        // ---- WebSocket RPC Handlers (ext.planner.*) ----
        ctx.registerHandler("list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = JsonParams.str(obj, "bridgeId");
            if (bridgeId != null && !bridgeId.trim().isEmpty() && !ctx.canAccessNetwork(sid, bridgeId.trim(), false)) {
                throw new SecurityException("无权访问指定的 AE 网络: " + bridgeId);
            }
            String group = JsonParams.str(obj, "group");
            if (group == null) group = JsonParams.str(obj, "groupFilter");
            String query = JsonParams.str(obj, "query");
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return plannerService.listPlans(bridgeId, group, query, user, op, role, guestOwner);
        });

        ctx.registerHandler("create", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许创建生产计划");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String title = JsonParams.str(obj, "title");
            String group = JsonParams.str(obj, "group");
            String notes = JsonParams.str(obj, "notes");
            String priority = JsonParams.str(obj, "priority");
            List<PlanTarget> targets = parseTargets(obj.get("targets"));
            return plannerService.createPlan(title, group, notes, priority, targets, user);
        });

        ctx.registerHandler("update", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许修改生产计划");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            if (id == null) id = JsonParams.str(obj, "planId");
            String title = JsonParams.str(obj, "title");
            String group = JsonParams.str(obj, "group");
            String notes = JsonParams.str(obj, "notes");
            String priority = JsonParams.str(obj, "priority");
            Boolean done = JsonParams.optBool(obj, "done");
            if (done == null) done = JsonParams.optBool(obj, "completed");
            List<PlanTarget> targets = obj.has("targets") && !obj.get("targets").isJsonNull()
                ? parseTargets(obj.get("targets"))
                : null;
            return plannerService.updatePlan(id, title, group, notes, priority, done, targets, user, op);
        });

        ctx.registerHandler("toggle", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许修改生产计划");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            if (id == null) id = JsonParams.str(obj, "planId");
            Boolean done = JsonParams.optBool(obj, "done");
            if (done == null) done = JsonParams.optBool(obj, "completed");
            return plannerService.togglePlan(id, done, user, op);
        });

        ctx.registerHandler("delete", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许删除生产计划");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            if (id == null) id = JsonParams.str(obj, "planId");
            return plannerService.deletePlan(id, user, op);
        });

        ctx.registerHandler("target.add", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许修改计划目标");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String planId = JsonParams.str(obj, "planId");
            if (planId == null) planId = JsonParams.str(obj, "id");
            String key = JsonParams.str(obj, "key");
            String name = JsonParams.str(obj, "name");
            if (name == null) name = JsonParams.str(obj, "displayName");
            String iconKey = JsonParams.str(obj, "iconKey");
            long targetAmount = JsonParams.longVal(obj, "targetAmount", JsonParams.longVal(obj, "amount", 0L));
            Boolean fluidOpt = JsonParams.optBool(obj, "fluid");
            boolean fluid = fluidOpt != null
                ? fluidOpt.booleanValue()
                : "fluid".equalsIgnoreCase(JsonParams.str(obj, "stackType"));
            return plannerService.addTarget(planId, key, name, iconKey, targetAmount, fluid, user, op);
        });

        ctx.registerHandler("target.remove", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许修改计划目标");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String planId = JsonParams.str(obj, "planId");
            if (planId == null) planId = JsonParams.str(obj, "id");
            String targetId = JsonParams.str(obj, "targetId");
            if (targetId == null) targetId = JsonParams.str(obj, "key");
            return plannerService.removeTarget(planId, targetId, user, op);
        });
    }

    @Override
    public void onServerStopping() {
        if (plannerService != null) {
            plannerService.flush();
        }
    }

    @Override
    public void onDisable() {
        if (plannerService != null) {
            plannerService.flush();
            plannerService = null;
        }
    }

    // ---- JSON & Session helpers ----

    private static String resolveRole(GridDeckContext ctx, String sid, boolean op) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            if (ctx.sessions().isGuest(sid)) return "GUEST";
            String r = ctx.sessions().getRole(sid);
            if (r != null && !r.trim().isEmpty()) return r.trim();
        }
        return op ? "OP" : "OWNER";
    }

    private static String resolveGuestOwner(GridDeckContext ctx, String sid) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String go = ctx.sessions().getGuestOwner(sid);
            if (go != null) return go.trim();
        }
        return "";
    }

    private static List<PlanTarget> parseTargets(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<PlanTarget> out = new ArrayList<PlanTarget>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String id = JsonParams.str(o, "id");
            String key = JsonParams.str(o, "key");
            if (key == null || key.trim().isEmpty()) continue;
            String name = JsonParams.str(o, "name");
            if (name == null) name = JsonParams.str(o, "displayName");
            String iconKey = JsonParams.str(o, "iconKey");
            long targetAmount = JsonParams.longVal(o, "targetAmount", JsonParams.longVal(o, "amount", 1L));
            Boolean fluidOpt = JsonParams.optBool(o, "fluid");
            boolean fluid = fluidOpt != null
                ? fluidOpt.booleanValue()
                : "fluid".equalsIgnoreCase(JsonParams.str(o, "stackType"));
            out.add(new PlanTarget(id, key.trim(), name, iconKey, targetAmount, fluid));
        }
        return out;
    }
}
