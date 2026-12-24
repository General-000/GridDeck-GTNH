package com.general000.griddeck.ext.alerts;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.alerts.service.AlertEngineService;
import com.general000.griddeck.ext.alerts.service.WebhookDispatcher;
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

    private final OutboundUrlGuard.DnsResolver dnsResolver;
    private GridDeckContext ctx;
    private AlertEngineService engineService;

    public AlertsExtension() {
        this(null);
    }

    public AlertsExtension(OutboundUrlGuard.DnsResolver dnsResolver) {
        this.dnsResolver = dnsResolver;
    }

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
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            AlertEngineService.CONTRACT_GT_POWER,
            AlertEngineService.CONTRACT_GT_MACHINES_V1,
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
        this.engineService = new AlertEngineService(
            ctx, WebhookDispatcher.defaultHttp(), System::currentTimeMillis, dnsResolver);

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
        ctx.registerHandler("rules.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> engineService.listRules());

        ctx.registerHandler("rules.save", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可新增或修改告警规则");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            String name = JsonParams.str(obj, "name");
            String metric = JsonParams.str(obj, "metric");
            String operator = JsonParams.str(obj, "operator");
            Double threshold = requireOptDouble(obj, "threshold");
            String severity = JsonParams.str(obj, "severity");
            Integer cooldownSec = requireOptInt(obj, "cooldownSec");
            Boolean enabled = JsonParams.optBool(obj, "enabled");
            return engineService.saveRule(id, name, metric, operator, threshold, severity, cooldownSec, enabled);
        });

        ctx.registerHandler("rules.delete", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可删除告警规则");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            return engineService.deleteRule(id);
        });

        ctx.registerHandler("rules.test", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可触发测试告警");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String ruleId = JsonParams.str(obj, "id");
            if (ruleId == null) {
                ruleId = JsonParams.str(obj, "ruleId");
            }
            String severity = JsonParams.str(obj, "severity");
            String title = JsonParams.str(obj, "title");
            String message = JsonParams.str(obj, "message");
            return engineService.testRule(ruleId, severity, title, message, user, op);
        });

        ctx.registerHandler("history.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String severity = JsonParams.str(obj, "severity");
            boolean onlyUnacked = JsonParams.boolVal(obj, "onlyUnacked", false);
            String query = JsonParams.str(obj, "query");
            int limit = JsonParams.intVal(obj, "limit", AlertEngineService.DEFAULT_HISTORY_LIMIT);
            return engineService.listHistory(severity, onlyUnacked, query, limit);
        });

        ctx.registerHandler("history.ack", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可确认告警记录");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            boolean all = JsonParams.boolVal(obj, "all", false);
            return engineService.ackHistory(id, all, user);
        });

        ctx.registerHandler("history.clear", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可清空告警历史");
            }
            return engineService.clearHistory(op);
        });

        ctx.registerHandler("channels.get", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> engineService.getChannelConfig());

        ctx.registerHandler("channels.save", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可修改告警通道配置");
            }
            JsonObject obj = JsonParams.asObj(payload);
            Boolean webPushEnabled = JsonParams.optBool(obj, "webPushEnabled");
            Boolean browserNotifyHint = JsonParams.optBool(obj, "browserNotifyHint");
            Boolean inGameChatEnabled = JsonParams.optBool(obj, "inGameChatEnabled");
            Boolean webhookEnabled = JsonParams.optBool(obj, "webhookEnabled");
            String webhookTemplate = JsonParams.str(obj, "webhookTemplate");
            String minWebhookSeverity = JsonParams.str(obj, "minWebhookSeverity");
            String webhookUrl = JsonParams.str(obj, "webhookUrl");
            Boolean clearWebhookUrl = JsonParams.optBool(obj, "clearWebhookUrl");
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
                JsonParams.str(obj, "severity"),
                JsonParams.str(obj, "title"),
                JsonParams.str(obj, "message"),
                JsonParams.str(obj, "source"),
                JsonParams.str(obj, "metric"),
                JsonParams.optDouble(obj, "value"),
                JsonParams.optDouble(obj, "threshold"),
                JsonParams.str(obj, "ruleId"),
                JsonParams.str(obj, "ruleName"));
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

    private static Double requireOptDouble(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        Double v = JsonParams.optDouble(obj, key);
        if (v == null) {
            throw new IllegalArgumentException("字段 " + key + " 必须为合法数值");
        }
        return v;
    }

    private static Integer requireOptInt(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        Integer v = JsonParams.optInt(obj, key);
        if (v == null) {
            throw new IllegalArgumentException("字段 " + key + " 必须为合法整数");
        }
        return v;
    }
}
