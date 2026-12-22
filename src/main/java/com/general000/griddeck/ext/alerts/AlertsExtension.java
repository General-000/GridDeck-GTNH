package com.general000.griddeck.ext.alerts;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.alerts.service.AlertEngineService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.alerts} — Multi-Source Alert Rule Engine, Persistent Bounded Alert History,
 * and Multi-Channel Alert Delivery (Web Push / In-Game Chat / Encrypted-Secret Webhook).
 * <p>
 * Pure vanilla GTNH 2.9.0 compatible: zero Mixin, zero third-party mod imports,
 * zero cross-extension Java imports (all cross-extension queries and broadcasts use {@code ctx.contracts()}).
 * QQ Group Bot remains a reserved Core SPI slot and is not implemented here.
 */
public final class AlertsExtension implements GridDeckExtension {

    public static final String EVAL_TASK_ID = "alerts_eval";
    public static final long EVAL_PERIOD_MS = 15_000L;

    private GridDeckContext ctx;
    private AlertEngineService engineService;

    @Override
    public String id() {
        return "alerts";
    }

    @Override
    public String displayName() {
        return "Alert Engine";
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
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            AlertEngineService.CONTRACT_GT_POWER,
            AlertEngineService.CONTRACT_AE_POWER,
            AlertEngineService.CONTRACT_VEHICLE_FLEET,
            AlertEngineService.CONTRACT_SOCIAL_BROADCAST)));
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("alerts.center");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("alerts.rules");
        caps.add("alerts.history");
        caps.add("alerts.channels");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.engineService = new AlertEngineService(ctx);

        // Periodic async rule evaluation (never blocks server main thread)
        ctx.scheduleAsync(EVAL_TASK_ID, () -> {
            AlertEngineService svc = this.engineService;
            if (svc != null) {
                svc.evaluateAllRules();
            }
        }, EVAL_PERIOD_MS);

        // ---- Public Cross-Extension Contracts ----
        ctx.contracts().provide("emit", 1, ExecutionMode.ASYNC, payload -> {
            try {
                Map<String, Object> res = handleEmitPayload(payload);
                return CompletableFuture.completedFuture(ContractResult.ok(res));
            } catch (IllegalArgumentException iae) {
                return CompletableFuture.completedFuture(ContractResult.error("INVALID_PAYLOAD", iae.getMessage()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("EMIT_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(engineService.evaluateAllRules()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.alerts.*) ----
        ctx.registerHandler("rules.list", (sid, user, op, payload) -> engineService.listRules());

        ctx.registerHandler("rules.save", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            String name = str(obj, "name");
            String metric = str(obj, "metric");
            String operator = str(obj, "operator");
            Double threshold = optDouble(obj, "threshold");
            String severity = str(obj, "severity");
            Integer cooldownSec = optInt(obj, "cooldownSec");
            Boolean enabled = optBool(obj, "enabled");
            return engineService.saveRule(id, name, metric, operator, threshold, severity, cooldownSec, enabled);
        });

        ctx.registerHandler("rules.delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            return engineService.deleteRule(id);
        });

        ctx.registerHandler("rules.test", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String ruleId = str(obj, "id");
            if (ruleId == null) {
                ruleId = str(obj, "ruleId");
            }
            String severity = str(obj, "severity");
            String title = str(obj, "title");
            String message = str(obj, "message");
            return engineService.testRule(ruleId, severity, title, message, user);
        });

        ctx.registerHandler("history.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String severity = str(obj, "severity");
            boolean onlyUnacked = boolVal(obj, "onlyUnacked", false);
            String query = str(obj, "query");
            int limit = intVal(obj, "limit", AlertEngineService.DEFAULT_HISTORY_LIMIT);
            return engineService.listHistory(severity, onlyUnacked, query, limit);
        });

        ctx.registerHandler("history.ack", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            boolean all = boolVal(obj, "all", false);
            return engineService.ackHistory(id, all, user);
        });

        ctx.registerHandler("history.clear", (sid, user, op, payload) -> engineService.clearHistory(op));

        ctx.registerHandler("channels.get", (sid, user, op, payload) -> engineService.getChannelConfig());

        ctx.registerHandler("channels.save", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Boolean webPushEnabled = optBool(obj, "webPushEnabled");
            Boolean browserNotifyHint = optBool(obj, "browserNotifyHint");
            Boolean inGameChatEnabled = optBool(obj, "inGameChatEnabled");
            Boolean webhookEnabled = optBool(obj, "webhookEnabled");
            String webhookTemplate = str(obj, "webhookTemplate");
            String minWebhookSeverity = str(obj, "minWebhookSeverity");
            String webhookUrl = str(obj, "webhookUrl");
            Boolean clearWebhookUrl = optBool(obj, "clearWebhookUrl");
            return engineService.saveChannelConfig(
                webPushEnabled, browserNotifyHint, inGameChatEnabled, webhookEnabled,
                webhookTemplate, minWebhookSeverity, webhookUrl, clearWebhookUrl, op);
        });
    }

    @Override
    public void onServerStopping() {
        if (engineService != null) {
            engineService.flush();
        }
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask(EVAL_TASK_ID);
            ctx = null;
        }
        if (engineService != null) {
            engineService.shutdown();
            engineService = null;
        }
    }

    // ---- Contract & JSON Helpers ----

    private Map<String, Object> handleEmitPayload(Object payload) {
        if (payload instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) payload;
            String severity = mapStr(m, "severity");
            String title = mapStr(m, "title");
            String message = mapStr(m, "message");
            String source = mapStr(m, "source");
            String metric = mapStr(m, "metric");
            Double value = mapDouble(m, "value");
            Double threshold = mapDouble(m, "threshold");
            String ruleId = mapStr(m, "ruleId");
            String ruleName = mapStr(m, "ruleName");
            return engineService.emitAlert(severity, title, message, source, metric, value, threshold, ruleId, ruleName);
        }
        if (payload instanceof JsonObject) {
            JsonObject obj = (JsonObject) payload;
            return engineService.emitAlert(
                str(obj, "severity"),
                str(obj, "title"),
                str(obj, "message"),
                str(obj, "source"),
                str(obj, "metric"),
                optDouble(obj, "value"),
                optDouble(obj, "threshold"),
                str(obj, "ruleId"),
                str(obj, "ruleName"));
        }
        throw new IllegalArgumentException("alerts.emit.v1 负载必须为 Map 或 JsonObject");
    }

    private static String mapStr(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    private static Double mapDouble(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number) {
            return Double.valueOf(((Number) v).doubleValue());
        }
        try {
            return Double.valueOf(Double.parseDouble(String.valueOf(v).trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static Double optDouble(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Double.valueOf(obj.get(key).getAsDouble());
        } catch (Exception e) {
            throw new IllegalArgumentException("字段 " + key + " 必须为合法数值");
        }
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            throw new IllegalArgumentException("字段 " + key + " 必须为合法整数");
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }
}
