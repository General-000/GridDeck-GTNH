package com.general000.griddeck.ext.planner;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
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
        return "2.0.0-alpha.3";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton(PlannerService.CONTRACT_AE_STORAGE);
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
        ctx.registerHandler("list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String group = str(obj, "group");
            if (group == null) group = str(obj, "groupFilter");
            String query = str(obj, "query");
            return plannerService.listPlans(bridgeId, group, query);
        });

        ctx.registerHandler("create", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String title = str(obj, "title");
            String group = str(obj, "group");
            String notes = str(obj, "notes");
            String priority = str(obj, "priority");
            List<PlanTarget> targets = parseTargets(obj.get("targets"));
            return plannerService.createPlan(title, group, notes, priority, targets, user);
        });

        ctx.registerHandler("update", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            if (id == null) id = str(obj, "planId");
            String title = obj.has("title") && !obj.get("title").isJsonNull() ? str(obj, "title") : null;
            String group = obj.has("group") && !obj.get("group").isJsonNull() ? str(obj, "group") : null;
            String notes = obj.has("notes") && !obj.get("notes").isJsonNull() ? str(obj, "notes") : null;
            String priority = obj.has("priority") && !obj.get("priority").isJsonNull() ? str(obj, "priority") : null;
            Boolean done = optBool(obj, "done");
            if (done == null) done = optBool(obj, "completed");
            List<PlanTarget> targets = obj.has("targets") && !obj.get("targets").isJsonNull()
                ? parseTargets(obj.get("targets"))
                : null;
            return plannerService.updatePlan(id, title, group, notes, priority, done, targets, user, op);
        });

        ctx.registerHandler("toggle", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            if (id == null) id = str(obj, "planId");
            Boolean done = optBool(obj, "done");
            if (done == null) done = optBool(obj, "completed");
            return plannerService.togglePlan(id, done);
        });

        ctx.registerHandler("delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            if (id == null) id = str(obj, "planId");
            return plannerService.deletePlan(id, user, op);
        });

        ctx.registerHandler("target.add", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String planId = str(obj, "planId");
            if (planId == null) planId = str(obj, "id");
            String key = str(obj, "key");
            String name = str(obj, "name");
            if (name == null) name = str(obj, "displayName");
            String iconKey = str(obj, "iconKey");
            long targetAmount = longVal(obj, "targetAmount", longVal(obj, "amount", 0L));
            Boolean fluidOpt = optBool(obj, "fluid");
            boolean fluid = fluidOpt != null
                ? fluidOpt.booleanValue()
                : "fluid".equalsIgnoreCase(str(obj, "stackType"));
            return plannerService.addTarget(planId, key, name, iconKey, targetAmount, fluid);
        });

        ctx.registerHandler("target.remove", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String planId = str(obj, "planId");
            if (planId == null) planId = str(obj, "id");
            String targetId = str(obj, "targetId");
            if (targetId == null) targetId = str(obj, "key");
            return plannerService.removeTarget(planId, targetId);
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

    // ---- JSON helpers ----

    private static List<PlanTarget> parseTargets(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<PlanTarget> out = new ArrayList<PlanTarget>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String id = str(o, "id");
            String key = str(o, "key");
            if (key == null || key.trim().isEmpty()) continue;
            String name = str(o, "name");
            if (name == null) name = str(o, "displayName");
            String iconKey = str(o, "iconKey");
            long targetAmount = longVal(o, "targetAmount", longVal(o, "amount", 1L));
            Boolean fluidOpt = optBool(o, "fluid");
            boolean fluid = fluidOpt != null
                ? fluidOpt.booleanValue()
                : "fluid".equalsIgnoreCase(str(o, "stackType"));
            out.add(new PlanTarget(id, key.trim(), name, iconKey, targetAmount, fluid));
        }
        return out;
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static long longVal(JsonObject obj, String key, long def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsLong();
        } catch (Exception e) {
            return def;
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }
}
