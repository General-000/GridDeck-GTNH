package com.general000.griddeck.ext.alerts.service;

import java.io.File;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.OutboundUrlGuard;
import com.general000.griddeck.ext.alerts.model.AlertChannelConfig;
import com.general000.griddeck.ext.alerts.model.AlertRecord;
import com.general000.griddeck.ext.alerts.model.AlertRule;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Pure-Java multi-source alert rule engine, bounded persistent alert history,
 * and multi-channel alert delivery service (WebSocket push, in-game chat broadcast via
 * {@code social.broadcast.v1}, and encrypted-secret HTTP Webhook).
 * <p>
 * Communicates with {@code ext.gt}, {@code ext.ae}, {@code ext.vehicle}, and {@code ext.social}
 * strictly via {@code ctx.contracts()} with zero cross-extension Java imports.
 */
public final class AlertEngineService {

    public static final int MAX_RULES = 64;
    public static final int MAX_HISTORY = 500;
    public static final int DEFAULT_HISTORY_LIMIT = 100;
    public static final int MAX_COOLDOWN_SEC = 86400;

    public static final String RULES_FILE_NAME = "rules.json";
    public static final String HISTORY_FILE_NAME = "history.json";
    public static final String CHANNELS_FILE_NAME = "channels.json";
    public static final String SECRET_WEBHOOK_URL = "webhook_url";

    public static final String CONTRACT_GT_POWER = "gt.power.query.v1";
    public static final String CONTRACT_GT_MACHINES = "gt.machines.summary";
    public static final String CONTRACT_GT_MACHINES_V1 = "gt.machines.summary.v1";
    public static final String CONTRACT_AE_POWER = "ae.power.query.v1";
    public static final String CONTRACT_VEHICLE_FLEET = "vehicle.fleet.v1";
    public static final String CONTRACT_SOCIAL_BROADCAST = "social.broadcast.v1";

    public static final String METRIC_SERVER_TPS = "server_tps";
    public static final String METRIC_SERVER_MSPT = "server_mspt";
    public static final String METRIC_GT_LSC_PCT = "gt_lsc_pct";
    public static final String METRIC_GT_MACHINE_ISSUES = "gt_machine_issues";
    public static final String METRIC_AE_POWER_USAGE = "ae_power_usage";
    public static final String METRIC_VEHICLE_MIN_BATTERY_PCT = "vehicle_min_battery_pct";

    public static final Set<String> VALID_METRICS = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList(
            METRIC_SERVER_TPS,
            METRIC_SERVER_MSPT,
            METRIC_GT_LSC_PCT,
            METRIC_GT_MACHINE_ISSUES,
            METRIC_AE_POWER_USAGE,
            METRIC_VEHICLE_MIN_BATTERY_PCT)));

    public static final Set<String> VALID_OPERATORS = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList("lt", "gt", "gte", "eq", "lte")));

    public static final Set<String> VALID_SEVERITIES = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList("info", "warn", "error")));

    private static final long CONTRACT_TIMEOUT_MS = 1500L;
    private static final long SOCIAL_BROADCAST_TIMEOUT_MS = 3000L;
    public static final long TEST_COOLDOWN_MS = 5_000L;
    private static final int MAX_TEST_COOLDOWN_USERS = 256;
    private static final double EQ_EPSILON = 1.0e-6D;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class RulesFilePayload {
        int schemaVersion = 1;
        List<AlertRule> rules = new ArrayList<AlertRule>();
    }

    private static final class HistoryFilePayload {
        int schemaVersion = 1;
        List<AlertRecord> items = new ArrayList<AlertRecord>();
    }

    private static final class MetricSample {
        final boolean available;
        final double value;

        MetricSample(boolean available, double value) {
            this.available = available;
            this.value = value;
        }

        static MetricSample unavailable() {
            return new MetricSample(false, 0.0D);
        }

        static MetricSample of(double value) {
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                return unavailable();
            }
            return new MetricSample(true, value);
        }
    }

    private static final class FireOutcome {
        final AlertRecord record;
        final int unackedCount;
        final Map<String, Object> webhookResult;

        FireOutcome(AlertRecord record, int unackedCount, Map<String, Object> webhookResult) {
            this.record = record;
            this.unackedCount = unackedCount;
            this.webhookResult = webhookResult;
        }
    }

    private final GridDeckContext ctx;
    private final WebhookDispatcher webhookDispatcher;
    private final LongSupplier clockMs;
    private final OutboundUrlGuard.DnsResolver dnsResolver;
    private final File rulesFile;
    private final File historyFile;
    private final File channelsFile;

    private final Map<String, AlertRule> rules = new LinkedHashMap<String, AlertRule>();
    private final List<AlertRecord> history = new ArrayList<AlertRecord>();
    private final Map<String, Long> lastTestByUser = new HashMap<String, Long>();
    private AlertChannelConfig channelConfig = new AlertChannelConfig();

    public AlertEngineService(GridDeckContext ctx) {
        this(ctx, WebhookDispatcher.defaultHttp(), System::currentTimeMillis, null);
    }

    public AlertEngineService(GridDeckContext ctx, WebhookDispatcher webhookDispatcher, LongSupplier clockMs) {
        this(ctx, webhookDispatcher, clockMs, null);
    }

    public AlertEngineService(GridDeckContext ctx, WebhookDispatcher webhookDispatcher, LongSupplier clockMs,
        OutboundUrlGuard.DnsResolver dnsResolver) {
        this.ctx = ctx;
        this.webhookDispatcher = webhookDispatcher != null ? webhookDispatcher : WebhookDispatcher.defaultHttp();
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.dnsResolver = dnsResolver;
        File dir = ctx != null ? ctx.dataDir() : null;
        this.rulesFile = dir != null ? new File(dir, RULES_FILE_NAME) : null;
        this.historyFile = dir != null ? new File(dir, HISTORY_FILE_NAME) : null;
        this.channelsFile = dir != null ? new File(dir, CHANNELS_FILE_NAME) : null;

        synchronized (this) {
            loadRulesLocked();
            loadHistoryLocked();
            loadChannelsLocked();
        }
        recordCacheCounts();
    }

    // ---- Rule Management RPCs ----

    public Map<String, Object> listRules() {
        List<Map<String, Object>> ruleMaps;
        int unacked;
        synchronized (this) {
            ruleMaps = buildRuleMapsLocked();
            unacked = countUnackedLocked();
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rules", ruleMaps);
        out.put("metricsCatalog", buildMetricsCatalog());
        out.put("unackedCount", Integer.valueOf(unacked));
        return out;
    }

    public Map<String, Object> saveRule(String id, String name, String metric, String operator,
        Double threshold, String severity, Integer cooldownSec, Boolean enabled) {
        AlertRule savedCopy;
        List<Map<String, Object>> allRules;
        synchronized (this) {
            String trimmedId = notBlank(id) ? id.trim() : "";
            AlertRule existing = !trimmedId.isEmpty() ? rules.get(trimmedId) : null;
            if (existing != null) {
                if (name != null) {
                    if (!notBlank(name)) {
                        throw new IllegalArgumentException("告警规则名称不能为空");
                    }
                    existing.name = truncate(name.trim(), 80);
                }
                if (metric != null) {
                    existing.metric = validateMetric(metric);
                }
                if (operator != null) {
                    existing.operator = validateOperator(operator);
                }
                if (threshold != null) {
                    existing.threshold = validateFinite(threshold.doubleValue(), "threshold");
                }
                if (severity != null) {
                    existing.severity = validateSeverity(severity);
                }
                if (cooldownSec != null) {
                    existing.cooldownSec = clampCooldown(cooldownSec.intValue());
                }
                if (enabled != null) {
                    existing.enabled = enabled.booleanValue();
                }
                savedCopy = existing.copy();
            } else {
                if (rules.size() >= MAX_RULES) {
                    throw new IllegalArgumentException("告警规则数量已达上限 (" + MAX_RULES + ")");
                }
                if (!notBlank(name)) {
                    throw new IllegalArgumentException("告警规则名称不能为空");
                }
                String normMetric = validateMetric(metric);
                String normOp = notBlank(operator) ? validateOperator(operator) : "lt";
                double normThreshold = threshold != null
                    ? validateFinite(threshold.doubleValue(), "threshold")
                    : 0.0D;
                String normSeverity = notBlank(severity) ? validateSeverity(severity) : "warn";
                int normCooldown = cooldownSec != null ? clampCooldown(cooldownSec.intValue()) : 180;
                boolean normEnabled = enabled == null || enabled.booleanValue();

                String assignedId = sanitizeNewRuleId(trimmedId);
                if (assignedId.isEmpty() || rules.containsKey(assignedId)) {
                    assignedId = newRuleId();
                }
                AlertRule created = new AlertRule(
                    assignedId,
                    truncate(name.trim(), 80),
                    normMetric,
                    normOp,
                    normThreshold,
                    normSeverity,
                    normCooldown,
                    normEnabled);
                rules.put(created.id, created);
                savedCopy = created.copy();
            }
            saveRulesLocked();
            allRules = buildRuleMapsLocked();
        }
        recordCacheCounts();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("rule", savedCopy.toMap());
        out.put("rules", allRules);
        return out;
    }

    public Map<String, Object> deleteRule(String id) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少告警规则 id");
        }
        String key = id.trim();
        boolean removed;
        List<Map<String, Object>> allRules;
        synchronized (this) {
            removed = rules.remove(key) != null;
            if (removed) {
                saveRulesLocked();
            }
            allRules = buildRuleMapsLocked();
        }
        recordCacheCounts();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("deleted", Boolean.valueOf(removed));
        out.put("rules", allRules);
        return out;
    }

    /**
     * Triggers an immediate test alert bypassing rule cooldown (enforcing 1 test / 5s per-user rate limit).
     * Does not mutate the target rule's {@code lastTriggeredAt} cooldown timestamp.
     */
    public Map<String, Object> testRule(String ruleId, String severityOverride, String titleOverride,
        String messageOverride, String actor) {
        return testRule(ruleId, severityOverride, titleOverride, messageOverride, actor, true);
    }

    public Map<String, Object> testRule(String ruleId, String severityOverride, String titleOverride,
        String messageOverride, String actor, boolean isOp) {
        String who = notBlank(actor) ? actor.trim() : "system";
        String rateKey = who.toLowerCase(Locale.ROOT);
        long now = clockMs.getAsLong();
        synchronized (this) {
            if (lastTestByUser.size() > MAX_TEST_COOLDOWN_USERS) {
                Iterator<Map.Entry<String, Long>> it = lastTestByUser.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().longValue() >= TEST_COOLDOWN_MS) {
                        it.remove();
                    }
                }
            }
            Long prev = lastTestByUser.get(rateKey);
            if (prev != null && (now - prev.longValue()) < TEST_COOLDOWN_MS) {
                throw new IllegalArgumentException("测试告警触发过于频繁（每 5 秒最多 1 次），请稍后再试");
            }
            lastTestByUser.put(rateKey, Long.valueOf(now));
        }

        AlertRule matched = null;
        if (notBlank(ruleId)) {
            synchronized (this) {
                AlertRule found = rules.get(ruleId.trim());
                if (found == null) {
                    throw new IllegalArgumentException("未找到指定告警规则: " + ruleId);
                }
                matched = found.copy();
            }
        }

        String rId;
        String rName;
        String metric;
        String severity;
        String title;
        String message;
        double value;
        double threshold;

        if (matched != null) {
            rId = matched.id;
            rName = matched.name;
            metric = matched.metric;
            severity = notBlank(severityOverride) ? validateSeverity(severityOverride) : matched.severity;
            title = notBlank(titleOverride) ? truncate(titleOverride.trim(), 120) : ("[测试] " + matched.name);
            threshold = matched.threshold;
            value = matched.threshold;
            message = notBlank(messageOverride)
                ? truncate(messageOverride.trim(), 400)
                : ("手动试触发规则「" + matched.name + "」(" + matched.metric + " "
                    + operatorSymbol(matched.operator) + " " + formatNum(matched.threshold)
                    + ")，操作者: " + who);
        } else {
            rId = "manual_test";
            rName = "测试告警";
            metric = "manual";
            severity = notBlank(severityOverride) ? validateSeverity(severityOverride) : "warn";
            title = notBlank(titleOverride) ? truncate(titleOverride.trim(), 120) : "[测试] GridDeck 告警通道自检";
            threshold = 0.0D;
            value = 0.0D;
            message = notBlank(messageOverride)
                ? truncate(messageOverride.trim(), 400)
                : ("由 " + who + " 发起的实时多通道测试告警。");
        }

        FireOutcome outcome = fireAlert(rId, rName, metric, severity, title, message, value, threshold);
        Map<String, Object> whRes = outcome.webhookResult;
        if (!isOp && whRes != null && !Boolean.TRUE.equals(whRes.get("ok"))
            && !Boolean.TRUE.equals(whRes.get("skipped"))) {
            Map<String, Object> redacted = new LinkedHashMap<String, Object>(whRes);
            int code = whRes.get("statusCode") instanceof Number ? ((Number) whRes.get("statusCode")).intValue() : 0;
            redacted.put("message", code > 0 ? ("HTTP " + code) : "Webhook 发送失败");
            whRes = redacted;
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("alert", outcome.record.toMap());
        out.put("unackedCount", Integer.valueOf(outcome.unackedCount));
        out.put("webhookResult", whRes);
        return out;
    }

    // ---- History Management RPCs ----

    public Map<String, Object> listHistory(String severity, boolean onlyUnacked, String query, int limit) {
        String sevFilter = (notBlank(severity) && !"all".equalsIgnoreCase(severity.trim()))
            ? severity.trim().toLowerCase(Locale.ROOT)
            : null;
        String q = notBlank(query) ? query.trim().toLowerCase(Locale.ROOT) : null;
        int clampedLimit = limit > 0 ? Math.min(MAX_HISTORY, limit) : DEFAULT_HISTORY_LIMIT;

        List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
        int matchedTotal = 0;
        int unackedCount;
        synchronized (this) {
            unackedCount = countUnackedLocked();
            for (int i = 0; i < history.size(); i++) {
                AlertRecord rec = history.get(i);
                if (sevFilter != null && !sevFilter.equalsIgnoreCase(rec.severity)) {
                    continue;
                }
                if (onlyUnacked && rec.acknowledged) {
                    continue;
                }
                if (q != null && !matchesHistoryQuery(rec, q)) {
                    continue;
                }
                matchedTotal++;
                if (items.size() < clampedLimit) {
                    items.add(rec.toMap());
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("items", items);
        out.put("total", Integer.valueOf(matchedTotal));
        out.put("unackedCount", Integer.valueOf(unackedCount));
        return out;
    }

    public Map<String, Object> ackHistory(String id, boolean all, String actor) {
        if (!all && !notBlank(id)) {
            throw new IllegalArgumentException("确认告警必须提供 id 或设置 all=true");
        }
        String who = notBlank(actor) ? truncate(actor.trim(), 48) : "system";
        long now = clockMs.getAsLong();
        int updated = 0;
        int unackedCount;

        synchronized (this) {
            if (all) {
                for (int i = 0; i < history.size(); i++) {
                    AlertRecord rec = history.get(i);
                    if (!rec.acknowledged) {
                        rec.acknowledged = true;
                        rec.ackBy = who;
                        rec.ackAt = now;
                        updated++;
                    }
                }
            } else {
                String key = id.trim();
                for (int i = 0; i < history.size(); i++) {
                    AlertRecord rec = history.get(i);
                    if (key.equals(rec.id)) {
                        if (!rec.acknowledged) {
                            rec.acknowledged = true;
                            rec.ackBy = who;
                            rec.ackAt = now;
                            updated = 1;
                        }
                        break;
                    }
                }
            }
            if (updated > 0) {
                saveHistoryLocked();
            }
            unackedCount = countUnackedLocked();
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("updated", Integer.valueOf(updated));
        out.put("unackedCount", Integer.valueOf(unackedCount));
        return out;
    }

    public Map<String, Object> clearHistory(boolean isOp) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可清空告警历史");
        }
        synchronized (this) {
            history.clear();
            saveHistoryLocked();
        }
        recordCacheCounts();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("cleared", Boolean.TRUE);
        out.put("unackedCount", Integer.valueOf(0));
        return out;
    }

    // ---- Channel Configuration RPCs ----

    public Map<String, Object> getChannelConfig() {
        AlertChannelConfig cfg;
        synchronized (this) {
            cfg = channelConfig.copy();
        }
        boolean configured = ctx != null && ctx.hasSecret(SECRET_WEBHOOK_URL);
        String masked = configured ? safeStr(ctx.getSecretMasked(SECRET_WEBHOOK_URL)) : "";
        return cfg.toMaskedMap(configured, masked);
    }

    public Map<String, Object> saveChannelConfig(Boolean webPushEnabled, Boolean browserNotifyHint,
        Boolean inGameChatEnabled, Boolean webhookEnabled, String webhookTemplate, String minWebhookSeverity,
        String webhookUrl, Boolean clearWebhookUrl, boolean isOp) {

        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可修改告警通道配置");
        }

        boolean wantsClear = Boolean.TRUE.equals(clearWebhookUrl);
        boolean wantsSetUrl = webhookUrl != null && !webhookUrl.trim().isEmpty();

        // Validate inputs strictly before mutating any state or secrets
        String validatedTemplate = webhookTemplate != null
            ? WebhookDispatcher.validateTemplate(webhookTemplate)
            : null;
        String validatedMinSev = minWebhookSeverity != null
            ? validateSeverity(minWebhookSeverity)
            : null;
        List<String> allowedHosts = ctx != null ? ctx.outboundAllowedHosts() : Collections.<String>emptyList();
        int serverPort = ctx != null ? ctx.serverPort() : 8090;
        String validatedUrl = (!wantsClear && wantsSetUrl)
            ? WebhookDispatcher.validateWebhookUrl(webhookUrl, allowedHosts, serverPort, dnsResolver)
            : null;

        synchronized (this) {
            if (webPushEnabled != null) {
                channelConfig.webPushEnabled = webPushEnabled.booleanValue();
            }
            if (browserNotifyHint != null) {
                channelConfig.browserNotifyHint = browserNotifyHint.booleanValue();
            }
            if (inGameChatEnabled != null) {
                channelConfig.inGameChatEnabled = inGameChatEnabled.booleanValue();
            }
            if (webhookEnabled != null) {
                channelConfig.webhookEnabled = webhookEnabled.booleanValue();
            }
            if (validatedTemplate != null) {
                channelConfig.webhookTemplate = validatedTemplate;
            }
            if (validatedMinSev != null) {
                channelConfig.minWebhookSeverity = validatedMinSev;
            }
            saveChannelsLocked();
        }

        if (ctx != null) {
            if (wantsClear) {
                ctx.deleteSecret(SECRET_WEBHOOK_URL);
            } else if (validatedUrl != null) {
                ctx.putSecret(SECRET_WEBHOOK_URL, validatedUrl);
            }
        }

        return getChannelConfig();
    }

    // ---- External Contract Emit & Rule Evaluation ----

    /**
     * Emits a structured alert invoked from the {@code alerts.emit.v1} cross-extension contract.
     */
    public Map<String, Object> emitAlert(String severity, String title, String message, String source,
        String metric, Double value, Double threshold, String ruleId, String ruleName) {
        if (!notBlank(title) && !notBlank(message)) {
            throw new IllegalArgumentException("title 或 message 至少需提供一项");
        }
        String normSev = notBlank(severity) ? validateSeverity(severity) : "warn";
        String normMsg = notBlank(message) ? truncate(message.trim(), 500) : "";
        String normTitle = notBlank(title)
            ? truncate(title.trim(), 120)
            : truncate(normMsg, 80);
        String normSource = notBlank(source) ? truncate(source.trim(), 48) : "external";
        String normRuleId = notBlank(ruleId) ? truncate(ruleId.trim(), 64) : ("emit:" + normSource);
        String normRuleName = notBlank(ruleName) ? truncate(ruleName.trim(), 80) : normSource;
        String normMetric = notBlank(metric) ? truncate(metric.trim(), 64) : normSource;
        double normValue = (value != null && isFinite(value.doubleValue())) ? value.doubleValue() : 0.0D;
        double normThreshold = (threshold != null && isFinite(threshold.doubleValue()))
            ? threshold.doubleValue()
            : 0.0D;

        FireOutcome outcome = fireAlert(
            normRuleId, normRuleName, normMetric, normSev, normTitle, normMsg, normValue, normThreshold);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("alertId", outcome.record.id);
        return out;
    }

    /**
     * Evaluates all enabled rules against live Core vitals and optional cross-extension contracts.
     * Skips unavailable metrics without false-alarming and enforces per-rule {@code cooldownSec} deduplication.
     */
    public Map<String, Object> evaluateAllRules() {
        long t0 = System.nanoTime();
        List<AlertRule> enabledRules;
        synchronized (this) {
            enabledRules = new ArrayList<AlertRule>();
            for (AlertRule r : rules.values()) {
                if (r != null && r.enabled) {
                    enabledRules.add(r.copy());
                }
            }
        }

        int evaluatedRules = 0;
        int triggeredNow = 0;
        Map<String, Map<?, ?>> cycleCache = new HashMap<String, Map<?, ?>>();
        boolean rulesDirty = false;

        for (int i = 0; i < enabledRules.size(); i++) {
            AlertRule snapshot = enabledRules.get(i);
            MetricSample sample = fetchMetricSample(snapshot.metric, cycleCache);
            if (!sample.available) {
                continue;
            }
            evaluatedRules++;
            if (!evaluateCondition(sample.value, snapshot.operator, snapshot.threshold)) {
                continue;
            }

            long now = clockMs.getAsLong();
            AlertRule triggeredRule = null;
            synchronized (this) {
                AlertRule live = rules.get(snapshot.id);
                if (live != null && live.enabled) {
                    long cooldownMs = Math.max(0L, (long) live.cooldownSec) * 1000L;
                    boolean coolingDown = live.lastTriggeredAt > 0L
                        && cooldownMs > 0L
                        && (now - live.lastTriggeredAt) < cooldownMs;
                    if (!coolingDown) {
                        live.lastTriggeredAt = now;
                        live.triggerCount++;
                        rulesDirty = true;
                        triggeredRule = live.copy();
                    }
                }
            }

            if (triggeredRule != null) {
                String unit = metricUnit(triggeredRule.metric);
                String unitSuffix = unit.isEmpty() ? "" : (" " + unit);
                String msg = metricLabel(triggeredRule.metric)
                    + " 当前值 " + formatNum(sample.value) + unitSuffix
                    + " 触发条件 (" + operatorSymbol(triggeredRule.operator) + " "
                    + formatNum(triggeredRule.threshold) + unitSuffix + ")";
                fireAlert(
                    triggeredRule.id,
                    triggeredRule.name,
                    triggeredRule.metric,
                    triggeredRule.severity,
                    triggeredRule.name,
                    msg,
                    round2(sample.value),
                    triggeredRule.threshold);
                triggeredNow++;
            }
        }

        int unackedCount;
        synchronized (this) {
            if (rulesDirty) {
                saveRulesLocked();
            }
            unackedCount = countUnackedLocked();
        }

        recordStageTiming("snapshot", "alerts.eval", System.nanoTime() - t0);
        recordCacheCounts();

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("evaluatedRules", Integer.valueOf(evaluatedRules));
        out.put("triggeredNow", Integer.valueOf(triggeredNow));
        out.put("unackedCount", Integer.valueOf(unackedCount));
        return out;
    }

    public static boolean evaluateCondition(double value, String operator, double threshold) {
        if (Double.isNaN(value) || Double.isInfinite(value)
            || Double.isNaN(threshold) || Double.isInfinite(threshold)) {
            return false;
        }
        if ("lt".equals(operator)) {
            return value < threshold;
        }
        if ("lte".equals(operator)) {
            return value <= threshold;
        }
        if ("gt".equals(operator)) {
            return value > threshold;
        }
        if ("gte".equals(operator)) {
            return value >= threshold;
        }
        if ("eq".equals(operator)) {
            return Math.abs(value - threshold) <= EQ_EPSILON;
        }
        return false;
    }

    public synchronized void flush() {
        saveRulesLocked();
        saveHistoryLocked();
        saveChannelsLocked();
    }

    public synchronized void shutdown() {
        flush();
    }

    // ---- Core Alert Firing Pipeline ----

    private FireOutcome fireAlert(String ruleId, String ruleName, String metric, String severity,
        String title, String message, double value, double threshold) {
        long now = clockMs.getAsLong();
        String normSev = normalizeSeverityOrDefault(severity, "warn");

        AlertChannelConfig cfg;
        synchronized (this) {
            cfg = channelConfig.copy();
        }

        boolean doWebPush = cfg.webPushEnabled && ctx != null;
        boolean doInGameChat = cfg.inGameChatEnabled && isContractAvailable(CONTRACT_SOCIAL_BROADCAST);
        boolean hasWebhookSecret = ctx != null && ctx.hasSecret(SECRET_WEBHOOK_URL);
        boolean severityQualifies = severityRank(normSev) >= severityRank(cfg.minWebhookSeverity);
        boolean doWebhook = cfg.webhookEnabled && hasWebhookSecret && severityQualifies;

        AlertRecord rec = new AlertRecord();
        rec.id = newAlertId();
        rec.ts = now;
        rec.ruleId = safeStr(ruleId);
        rec.ruleName = safeStr(ruleName);
        rec.metric = safeStr(metric);
        rec.severity = normSev;
        rec.title = safeStr(title);
        rec.message = safeStr(message);
        rec.value = sanitizeDouble(value);
        rec.threshold = sanitizeDouble(threshold);
        rec.acknowledged = false;
        rec.ackBy = "";
        rec.ackAt = 0L;
        if (doWebPush) {
            rec.channels.add("web");
        }
        if (doInGameChat) {
            rec.channels.add("ingame");
        }
        if (doWebhook) {
            rec.channels.add("webhook");
        }

        int unackedCount;
        synchronized (this) {
            history.add(0, rec);
            while (history.size() > MAX_HISTORY) {
                history.remove(history.size() - 1);
            }
            saveHistoryLocked();
            unackedCount = countUnackedLocked();
        }
        recordCacheCounts();

        // 1. Web real-time push (ext.alerts:live -> ext.alerts.alert.fired)
        if (doWebPush) {
            try {
                ctx.publishText("live", "alert.fired", rec.toMap());
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (ctx.logger() != null) {
                    ctx.logger().debug("[ext.alerts] publishText failed: {}", t.getMessage());
                }
            }
        }

        // 2. In-game chat broadcast via optional social.broadcast.v1 contract (non-blocking async)
        if (doInGameChat) {
            Map<String, Object> broadcastPayload = new LinkedHashMap<String, Object>();
            broadcastPayload.put("text", "[告警/" + rec.severity + "] " + rec.title + " - " + rec.message);
            broadcastPayload.put("source", "system");
            broadcastPayload.put("sender", "Alerts");
            broadcastPayload.put("toGame", Boolean.TRUE);
            broadcastPayload.put("toWeb", Boolean.TRUE);
            try {
                ctx.contracts().call(CONTRACT_SOCIAL_BROADCAST, broadcastPayload, SOCIAL_BROADCAST_TIMEOUT_MS)
                    .whenComplete((res, ex) -> {
                        if (ex != null && ctx.logger() != null) {
                            ctx.logger().debug("[ext.alerts] social.broadcast.v1 failed: {}", ex.getMessage());
                        }
                    });
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (ctx.logger() != null) {
                    ctx.logger().debug("[ext.alerts] social.broadcast.v1 invocation error: {}", t.getMessage());
                }
            }
        }

        // 3. Encrypted-secret Webhook delivery
        Map<String, Object> webhookResult;
        if (doWebhook) {
            String rawUrl = ctx.getSecret(SECRET_WEBHOOK_URL);
            if (notBlank(rawUrl)) {
                List<String> allowedHosts = ctx != null ? ctx.outboundAllowedHosts() : Collections.<String>emptyList();
                int serverPort = ctx != null ? ctx.serverPort() : 8090;
                webhookResult = webhookDispatcher.dispatch(rawUrl, cfg.webhookTemplate, rec, allowedHosts, serverPort);
            } else {
                webhookResult = skippedWebhookResult("Webhook URL 密钥不可用");
            }
        } else if (!cfg.webhookEnabled) {
            webhookResult = skippedWebhookResult("Webhook 通道未启用");
        } else if (!hasWebhookSecret) {
            webhookResult = skippedWebhookResult("尚未配置 Webhook URL");
        } else {
            webhookResult = skippedWebhookResult(
                "告警级别 (" + normSev + ") 低于 Webhook 最低推送级别 (" + cfg.minWebhookSeverity + ")");
        }

        return new FireOutcome(rec.copy(), unackedCount, webhookResult);
    }

    private static Map<String, Object> skippedWebhookResult(String reason) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("skipped", Boolean.TRUE);
        m.put("statusCode", Integer.valueOf(0));
        m.put("message", reason);
        return m;
    }

    // ---- Multi-Source Metric Samplers (Zero False Alarms on Unavailable Contracts) ----

    private MetricSample fetchMetricSample(String metric, Map<String, Map<?, ?>> cycleCache) {
        if (METRIC_SERVER_TPS.equals(metric)) {
            if (ctx == null) {
                return MetricSample.unavailable();
            }
            return MetricSample.of(ctx.currentTps());
        }
        if (METRIC_SERVER_MSPT.equals(metric)) {
            if (ctx == null) {
                return MetricSample.unavailable();
            }
            return MetricSample.of(ctx.currentMspt());
        }
        if (METRIC_GT_LSC_PCT.equals(metric)) {
            Map<?, ?> snap = queryGtPowerCached(cycleCache);
            if (snap == null || Boolean.FALSE.equals(snap.get("gtAvailable"))) {
                return MetricSample.unavailable();
            }
            Map<?, ?> lsc = asMap(snap.get("lsc"));
            if (lsc != null) {
                // Skip if real server reports zero loaded LSCs so we never false-alarm 0% fill
                if (lsc.containsKey("count") && parseDouble(lsc.get("count"), 0.0D) <= 0.0D) {
                    return MetricSample.unavailable();
                }
                if (lsc.containsKey("fillPct")) {
                    return MetricSample.of(parseDouble(lsc.get("fillPct"), Double.NaN));
                }
            }
            if (snap.containsKey("fillPct")) {
                return MetricSample.of(parseDouble(snap.get("fillPct"), Double.NaN));
            }
            if (snap.containsKey("lscFillPct")) {
                return MetricSample.of(parseDouble(snap.get("lscFillPct"), Double.NaN));
            }
            return MetricSample.unavailable();
        }
        if (METRIC_GT_MACHINE_ISSUES.equals(metric)) {
            // 1. Try dedicated gt.machines.summary / gt.machines.summary.v1 contract if present
            Map<?, ?> mSnap = queryGtMachinesCached(cycleCache);
            Double fromMachines = extractMachineIssues(mSnap);
            if (fromMachines != null) {
                return MetricSample.of(fromMachines.doubleValue());
            }
            // 2. Fallback to gt.power.query.v1 if machine issue field is embedded
            Map<?, ?> pSnap = queryGtPowerCached(cycleCache);
            Double fromPower = extractMachineIssues(pSnap);
            if (fromPower != null) {
                return MetricSample.of(fromPower.doubleValue());
            }
            return MetricSample.unavailable();
        }
        if (METRIC_AE_POWER_USAGE.equals(metric)) {
            Map<?, ?> aeSnap = queryAePowerCached(cycleCache);
            if (aeSnap != null && !Boolean.FALSE.equals(aeSnap.get("available"))) {
                Double usage = firstPresentDouble(
                    aeSnap, "avgUsageAePerTick", "avgPowerUsage", "avgUsage", "usage");
                if (usage != null) {
                    return MetricSample.of(usage.doubleValue());
                }
            }
            // Fallback to embedded AE section in gt.power.query.v1
            Map<?, ?> gtSnap = queryGtPowerCached(cycleCache);
            if (gtSnap != null) {
                Map<?, ?> ae = asMap(gtSnap.get("ae"));
                if (ae != null && !Boolean.FALSE.equals(ae.get("available"))) {
                    Double usage = firstPresentDouble(
                        ae, "avgUsageAePerTick", "avgPowerUsage", "avgUsage", "usage");
                    if (usage != null) {
                        return MetricSample.of(usage.doubleValue());
                    }
                }
            }
            return MetricSample.unavailable();
        }
        if (METRIC_VEHICLE_MIN_BATTERY_PCT.equals(metric)) {
            Map<?, ?> fleet = queryVehicleFleetCached(cycleCache);
            if (fleet == null) {
                return MetricSample.unavailable();
            }
            Object listObj = fleet.containsKey("drones") ? fleet.get("drones") : fleet.get("vehicles");
            if (!(listObj instanceof Collection)) {
                return MetricSample.unavailable();
            }
            Collection<?> items = (Collection<?>) listObj;
            double minPct = Double.POSITIVE_INFINITY;
            int onlineCount = 0;
            for (Object elem : items) {
                if (elem == null) {
                    continue;
                }
                JsonObject jo = toJsonObjectSafe(elem);
                if (jo == null) {
                    continue;
                }
                if (jo.has("loaded") && !jo.get("loaded").isJsonNull() && !jo.get("loaded").getAsBoolean()) {
                    continue;
                }
                if (jo.has("online") && !jo.get("online").isJsonNull() && !jo.get("online").getAsBoolean()) {
                    continue;
                }
                Double pct = extractBatteryPct(jo);
                if (pct != null && isFinite(pct.doubleValue())) {
                    if (pct.doubleValue() < minPct) {
                        minPct = pct.doubleValue();
                    }
                    onlineCount++;
                }
            }
            if (onlineCount == 0) {
                return MetricSample.unavailable();
            }
            return MetricSample.of(minPct);
        }
        return MetricSample.unavailable();
    }

    private static Double extractMachineIssues(Map<?, ?> snap) {
        if (snap == null || Boolean.FALSE.equals(snap.get("gtAvailable"))) {
            return null;
        }
        Double direct = firstPresentDouble(
            snap, "abnormalMachines", "machineIssues", "issueCount", "issues", "faultyMachines", "faulty");
        if (direct != null) {
            return direct;
        }
        Map<?, ?> counts = asMap(snap.get("counts"));
        if (counts != null) {
            Double fromCounts = firstPresentDouble(counts, "abnormal", "issue", "issues", "faulty");
            if (fromCounts != null) {
                return fromCounts;
            }
        }
        Map<?, ?> machines = asMap(snap.get("machines"));
        if (machines != null) {
            Double fromMachines = firstPresentDouble(
                machines, "abnormalMachines", "issue", "issueCount", "issues", "faulty");
            if (fromMachines != null) {
                return fromMachines;
            }
            Map<?, ?> mCounts = asMap(machines.get("counts"));
            if (mCounts != null) {
                return firstPresentDouble(mCounts, "abnormal", "issue", "issues", "faulty");
            }
        }
        return null;
    }

    private static Double extractBatteryPct(JsonObject jo) {
        Double direct = jsonDouble(jo, "energyPct");
        if (direct != null) {
            return direct;
        }
        direct = jsonDouble(jo, "batteryPct");
        if (direct != null) {
            return direct;
        }
        direct = jsonDouble(jo, "battery");
        if (direct != null) {
            return direct;
        }
        Double energy = jsonDouble(jo, "energy");
        Double maxEnergy = jsonDouble(jo, "maxEnergy");
        if (energy != null && maxEnergy != null && maxEnergy.doubleValue() > 0.0D) {
            return Double.valueOf((energy.doubleValue() * 100.0D) / maxEnergy.doubleValue());
        }
        return null;
    }

    private Map<?, ?> queryGtPowerCached(Map<String, Map<?, ?>> cycleCache) {
        if (cycleCache.containsKey(CONTRACT_GT_POWER)) {
            return cycleCache.get(CONTRACT_GT_POWER);
        }
        if (!isContractAvailable(CONTRACT_GT_POWER)) {
            cycleCache.put(CONTRACT_GT_POWER, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("actor", "ext:alerts");
        req.put("op", Boolean.TRUE);
        req.put("role", "OP");
        Map<?, ?> res = invokeContractMap(CONTRACT_GT_POWER, req);
        cycleCache.put(CONTRACT_GT_POWER, res);
        return res;
    }

    private Map<?, ?> queryGtMachinesCached(Map<String, Map<?, ?>> cycleCache) {
        if (cycleCache.containsKey(CONTRACT_GT_MACHINES_V1)) {
            return cycleCache.get(CONTRACT_GT_MACHINES_V1);
        }
        String key = null;
        if (isContractAvailable(CONTRACT_GT_MACHINES_V1)) {
            key = CONTRACT_GT_MACHINES_V1;
        } else if (isContractAvailable(CONTRACT_GT_MACHINES)) {
            key = CONTRACT_GT_MACHINES;
        }
        if (key == null) {
            cycleCache.put(CONTRACT_GT_MACHINES_V1, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("actor", "ext:alerts");
        req.put("op", Boolean.TRUE);
        req.put("role", "OP");
        Map<?, ?> res = invokeContractMap(key, req);
        cycleCache.put(CONTRACT_GT_MACHINES_V1, res);
        return res;
    }

    private Map<?, ?> queryAePowerCached(Map<String, Map<?, ?>> cycleCache) {
        if (cycleCache.containsKey(CONTRACT_AE_POWER)) {
            return cycleCache.get(CONTRACT_AE_POWER);
        }
        if (!isContractAvailable(CONTRACT_AE_POWER)) {
            cycleCache.put(CONTRACT_AE_POWER, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("actor", "ext:alerts");
        req.put("op", Boolean.TRUE);
        req.put("role", "OP");
        Map<?, ?> res = invokeContractMap(CONTRACT_AE_POWER, req);
        cycleCache.put(CONTRACT_AE_POWER, res);
        return res;
    }

    private Map<?, ?> queryVehicleFleetCached(Map<String, Map<?, ?>> cycleCache) {
        if (cycleCache.containsKey(CONTRACT_VEHICLE_FLEET)) {
            return cycleCache.get(CONTRACT_VEHICLE_FLEET);
        }
        if (!isContractAvailable(CONTRACT_VEHICLE_FLEET)) {
            cycleCache.put(CONTRACT_VEHICLE_FLEET, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "list");
        req.put("actor", "ext:alerts");
        req.put("op", Boolean.TRUE);
        req.put("role", "OP");
        Map<?, ?> res = invokeContractMap(CONTRACT_VEHICLE_FLEET, req);
        cycleCache.put(CONTRACT_VEHICLE_FLEET, res);
        return res;
    }

    private Map<?, ?> invokeContractMap(String contractKey, Map<String, Object> req) {
        try {
            ContractResult cr = ctx.contracts().call(contractKey, req, CONTRACT_TIMEOUT_MS).get(2, TimeUnit.SECONDS);
            if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                return (Map<?, ?>) cr.getData();
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.alerts] Contract {} degraded: {}", contractKey, t.getMessage());
            }
        }
        return null;
    }

    private boolean isContractAvailable(String contractKey) {
        return ctx != null && ctx.contracts() != null && ctx.contracts().isAvailable(contractKey);
    }

    // ---- Metrics Catalog ----

    private List<Map<String, Object>> buildMetricsCatalog() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>(6);
        boolean gtUp = isContractAvailable(CONTRACT_GT_POWER);
        boolean gtMachUp = gtUp || isContractAvailable(CONTRACT_GT_MACHINES)
            || isContractAvailable(CONTRACT_GT_MACHINES_V1);
        boolean aeUp = isContractAvailable(CONTRACT_AE_POWER) || gtUp;
        boolean vehUp = isContractAvailable(CONTRACT_VEHICLE_FLEET);

        list.add(metricCatalogEntry(
            METRIC_SERVER_TPS, "服务器 TPS", "TPS", "core", true, "lt", 16.0D));
        list.add(metricCatalogEntry(
            METRIC_SERVER_MSPT, "主线程 MSPT", "ms", "core", true, "gt", 45.0D));
        list.add(metricCatalogEntry(
            METRIC_GT_LSC_PCT, "GT5U LSC 储电百分比", "%", CONTRACT_GT_POWER, gtUp, "lt", 20.0D));
        list.add(metricCatalogEntry(
            METRIC_GT_MACHINE_ISSUES, "GT5U 故障机器数", "台", CONTRACT_GT_MACHINES_V1, gtMachUp, "gt", 0.0D));
        list.add(metricCatalogEntry(
            METRIC_AE_POWER_USAGE, "AE2 电网功耗", "AE/t", CONTRACT_AE_POWER, aeUp, "gt", 10000.0D));
        list.add(metricCatalogEntry(
            METRIC_VEHICLE_MIN_BATTERY_PCT, "在线载具最低电量", "%", CONTRACT_VEHICLE_FLEET, vehUp, "lt", 20.0D));
        return list;
    }

    private static Map<String, Object> metricCatalogEntry(String key, String label, String unit, String source,
        boolean available, String defaultOperator, double defaultThreshold) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("key", key);
        m.put("metric", key);
        m.put("label", label);
        m.put("unit", unit);
        m.put("source", source);
        m.put("available", Boolean.valueOf(available));
        m.put("defaultOperator", defaultOperator);
        m.put("defaultThreshold", Double.valueOf(defaultThreshold));
        return m;
    }

    private static String metricLabel(String metric) {
        if (METRIC_SERVER_TPS.equals(metric)) return "服务器 TPS";
        if (METRIC_SERVER_MSPT.equals(metric)) return "主线程 MSPT";
        if (METRIC_GT_LSC_PCT.equals(metric)) return "GT5U LSC 储电百分比";
        if (METRIC_GT_MACHINE_ISSUES.equals(metric)) return "GT5U 故障机器数";
        if (METRIC_AE_POWER_USAGE.equals(metric)) return "AE2 电网功耗";
        if (METRIC_VEHICLE_MIN_BATTERY_PCT.equals(metric)) return "在线载具最低电量";
        return safeStr(metric);
    }

    private static String metricUnit(String metric) {
        if (METRIC_SERVER_TPS.equals(metric)) return "TPS";
        if (METRIC_SERVER_MSPT.equals(metric)) return "ms";
        if (METRIC_GT_LSC_PCT.equals(metric)) return "%";
        if (METRIC_GT_MACHINE_ISSUES.equals(metric)) return "台";
        if (METRIC_AE_POWER_USAGE.equals(metric)) return "AE/t";
        if (METRIC_VEHICLE_MIN_BATTERY_PCT.equals(metric)) return "%";
        return "";
    }

    // ---- Disk Persistence (Rules, History, Non-Sensitive Channels) ----

    private void loadRulesLocked() {
        rules.clear();
        if (rulesFile == null
            || (!rulesFile.isFile() && !AtomicJsonStore.backupFile(rulesFile).isFile())) {
            seedDefaultRulesLocked();
            saveRulesLocked();
            return;
        }
        try {
            RulesFilePayload fp = AtomicJsonStore.readJsonWithFallback(rulesFile, RulesFilePayload.class, GSON);
            if (fp != null && fp.rules != null) {
                for (int i = 0; i < fp.rules.size() && rules.size() < MAX_RULES; i++) {
                    AlertRule rule = fp.rules.get(i);
                    if (rule == null || !notBlank(rule.id) || !notBlank(rule.name)) {
                        continue;
                    }
                    String normMetric = normalizeMetricOrNull(rule.metric);
                    if (normMetric == null) {
                        continue;
                    }
                    rule.id = truncate(rule.id.trim(), 64);
                    rule.name = truncate(rule.name.trim(), 80);
                    rule.metric = normMetric;
                    rule.operator = normalizeOperatorOrDefault(rule.operator);
                    rule.threshold = sanitizeDouble(rule.threshold);
                    rule.severity = normalizeSeverityOrDefault(rule.severity, "warn");
                    rule.cooldownSec = clampCooldown(rule.cooldownSec);
                    if (rule.triggerCount < 0) {
                        rule.triggerCount = 0;
                    }
                    rules.put(rule.id, rule);
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.alerts] Failed to load rules from {}: {}",
                    rulesFile.getAbsolutePath(), e.getMessage());
            }
        }
    }

    private void seedDefaultRulesLocked() {
        rules.clear();
        putSeedRule("rule_tps_low", "服务器 TPS 过低", METRIC_SERVER_TPS, "lt", 16.0D, "error", 180, true);
        putSeedRule("rule_mspt_high", "主线程 MSPT 过高", METRIC_SERVER_MSPT, "gt", 45.0D, "warn", 180, true);
        putSeedRule("rule_lsc_low", "GT5U LSC 储电告急", METRIC_GT_LSC_PCT, "lt", 20.0D, "error", 300, true);
        putSeedRule("rule_veh_batt", "载具编队低电告警", METRIC_VEHICLE_MIN_BATTERY_PCT, "lt", 20.0D, "warn", 300, true);
    }

    private void putSeedRule(String id, String name, String metric, String operator, double threshold,
        String severity, int cooldownSec, boolean enabled) {
        rules.put(id, new AlertRule(id, name, metric, operator, threshold, severity, cooldownSec, enabled));
    }

    private void saveRulesLocked() {
        if (rulesFile == null) {
            return;
        }
        RulesFilePayload fp = new RulesFilePayload();
        fp.rules = new ArrayList<AlertRule>(rules.values());
        writeJsonAtomic(rulesFile, fp, "rules");
    }

    private void loadHistoryLocked() {
        history.clear();
        if (historyFile == null) {
            return;
        }
        try {
            HistoryFilePayload fp = AtomicJsonStore.readJsonWithFallback(historyFile, HistoryFilePayload.class, GSON);
            if (fp != null && fp.items != null) {
                for (int i = 0; i < fp.items.size() && history.size() < MAX_HISTORY; i++) {
                    AlertRecord rec = fp.items.get(i);
                    if (rec == null || !notBlank(rec.id)) {
                        continue;
                    }
                    rec.id = truncate(rec.id.trim(), 64);
                    rec.ruleId = safeStr(rec.ruleId);
                    rec.ruleName = safeStr(rec.ruleName);
                    rec.metric = safeStr(rec.metric);
                    rec.severity = normalizeSeverityOrDefault(rec.severity, "warn");
                    rec.title = safeStr(rec.title);
                    rec.message = safeStr(rec.message);
                    rec.value = sanitizeDouble(rec.value);
                    rec.threshold = sanitizeDouble(rec.threshold);
                    rec.ackBy = safeStr(rec.ackBy);
                    if (rec.channels == null) {
                        rec.channels = new ArrayList<String>();
                    }
                    history.add(rec);
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.alerts] Failed to load history from {}: {}",
                    historyFile.getAbsolutePath(), e.getMessage());
            }
        }
    }

    private void saveHistoryLocked() {
        if (historyFile == null) {
            return;
        }
        HistoryFilePayload fp = new HistoryFilePayload();
        fp.items = new ArrayList<AlertRecord>(history);
        writeJsonAtomic(historyFile, fp, "history");
    }

    private void loadChannelsLocked() {
        channelConfig = new AlertChannelConfig();
        if (channelsFile == null) {
            return;
        }
        try {
            AlertChannelConfig loaded = AtomicJsonStore.readJsonWithFallback(
                channelsFile, AlertChannelConfig.class, GSON);
            if (loaded != null) {
                loaded.webhookTemplate = WebhookDispatcher.normalizeTemplateOrDefault(loaded.webhookTemplate);
                loaded.minWebhookSeverity = normalizeSeverityOrDefault(loaded.minWebhookSeverity, "warn");
                channelConfig = loaded;
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.alerts] Failed to load channels from {}: {}",
                    channelsFile.getAbsolutePath(), e.getMessage());
            }
        }
    }

    private void saveChannelsLocked() {
        if (channelsFile == null) {
            return;
        }
        writeJsonAtomic(channelsFile, channelConfig, "channels");
    }

    private void writeJsonAtomic(File target, Object payload, String label) {
        try {
            AtomicJsonStore.writeJsonAtomic(target, payload, GSON);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.alerts] Failed to write {} file: {}", label, e.getMessage());
            }
        }
    }

    // ---- Internal Helpers ----

    private List<Map<String, Object>> buildRuleMapsLocked() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(rules.size());
        for (AlertRule r : rules.values()) {
            out.add(r.toMap());
        }
        return out;
    }

    private int countUnackedLocked() {
        int c = 0;
        for (int i = 0; i < history.size(); i++) {
            if (!history.get(i).acknowledged) {
                c++;
            }
        }
        return c;
    }

    private void recordCacheCounts() {
        if (ctx == null) {
            return;
        }
        int rCount;
        int hCount;
        synchronized (this) {
            rCount = rules.size();
            hCount = history.size();
        }
        ctx.recordCacheCount("alert_rules", rCount);
        ctx.recordCacheCount("alert_history", hCount);
    }

    private void recordStageTiming(String category, String stage, long elapsedNs) {
        if (ctx != null) {
            ctx.recordStageTiming(category, stage, elapsedNs);
        }
    }

    private static boolean matchesHistoryQuery(AlertRecord rec, String q) {
        return containsLower(rec.title, q)
            || containsLower(rec.message, q)
            || containsLower(rec.ruleName, q)
            || containsLower(rec.ruleId, q)
            || containsLower(rec.metric, q)
            || containsLower(rec.severity, q)
            || containsLower(rec.id, q);
    }

    private static boolean containsLower(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static String validateMetric(String raw) {
        String norm = normalizeMetricOrNull(raw);
        if (norm == null) {
            throw new IllegalArgumentException(
                "不支持的监控指标 metric: " + raw
                    + "（允许: server_tps|server_mspt|gt_lsc_pct|gt_machine_issues|ae_power_usage|vehicle_min_battery_pct）");
        }
        return norm;
    }

    private static String normalizeMetricOrNull(String raw) {
        if (!notBlank(raw)) {
            return null;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_METRICS.contains(norm) ? norm : null;
    }

    private static String validateOperator(String raw) {
        if (!notBlank(raw)) {
            throw new IllegalArgumentException("运算符 operator 不能为空（允许: lt|gt|gte|eq）");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_OPERATORS.contains(norm)) {
            throw new IllegalArgumentException("不支持的比较运算符 operator: " + raw + "（允许: lt|gt|gte|eq）");
        }
        return norm;
    }

    private static String normalizeOperatorOrDefault(String raw) {
        if (!notBlank(raw)) {
            return "lt";
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_OPERATORS.contains(norm) ? norm : "lt";
    }

    private static String validateSeverity(String raw) {
        if (!notBlank(raw)) {
            throw new IllegalArgumentException("严重级别 severity 不能为空（允许: info|warn|error）");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_SEVERITIES.contains(norm)) {
            throw new IllegalArgumentException("不支持的严重级别 severity: " + raw + "（允许: info|warn|error）");
        }
        return norm;
    }

    private static String normalizeSeverityOrDefault(String raw, String def) {
        if (!notBlank(raw)) {
            return def;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_SEVERITIES.contains(norm) ? norm : def;
    }

    public static int severityRank(String severity) {
        if ("error".equalsIgnoreCase(severity)) {
            return 3;
        }
        if ("warn".equalsIgnoreCase(severity)) {
            return 2;
        }
        return 1;
    }

    private static String operatorSymbol(String op) {
        if ("lt".equals(op)) return "<";
        if ("lte".equals(op)) return "<=";
        if ("gt".equals(op)) return ">";
        if ("gte".equals(op)) return ">=";
        if ("eq".equals(op)) return "==";
        return safeStr(op);
    }

    private static int clampCooldown(int sec) {
        if (sec < 0) {
            return 0;
        }
        return Math.min(MAX_COOLDOWN_SEC, sec);
    }

    private static double validateFinite(double val, String field) {
        if (!isFinite(val)) {
            throw new IllegalArgumentException(field + " 必须为有限数值");
        }
        return val;
    }

    private static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double sanitizeDouble(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0D;
        }
        return v;
    }

    private static double round2(double v) {
        double s = sanitizeDouble(v);
        if (Math.abs(s) >= 1.0e14D) {
            return s;
        }
        return Math.round(s * 100.0D) / 100.0D;
    }

    private static String formatNum(double v) {
        double r = round2(v);
        if (Math.abs(r - Math.rint(r)) < 1.0e-6D && Math.abs(r) < 1.0e12D) {
            return String.valueOf((long) Math.rint(r));
        }
        return String.valueOf(r);
    }

    private static Map<?, ?> asMap(Object obj) {
        return (obj instanceof Map) ? (Map<?, ?>) obj : null;
    }

    private static Double firstPresentDouble(Map<?, ?> m, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            if (m.containsKey(keys[i]) && m.get(keys[i]) != null) {
                double v = parseDouble(m.get(keys[i]), Double.NaN);
                if (isFinite(v)) {
                    return Double.valueOf(v);
                }
            }
        }
        return null;
    }

    private static double parseDouble(Object obj, double def) {
        if (obj == null) {
            return def;
        }
        if (obj instanceof Number) {
            return ((Number) obj).doubleValue();
        }
        String s = String.valueOf(obj).trim();
        if (s.isEmpty()) {
            return def;
        }
        try {
            return new BigDecimal(s).doubleValue();
        } catch (NumberFormatException ignored) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException ignored2) {
                return def;
            }
        }
    }

    private static JsonObject toJsonObjectSafe(Object elem) {
        try {
            JsonElement tree = GSON.toJsonTree(elem);
            return (tree != null && tree.isJsonObject()) ? tree.getAsJsonObject() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Double jsonDouble(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Double.valueOf(obj.get(key).getAsDouble());
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String sanitizeNewRuleId(String raw) {
        if (!notBlank(raw)) {
            return "";
        }
        String s = truncate(raw.trim(), 48);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return "";
            }
        }
        return s;
    }

    private static String newRuleId() {
        return "rule_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String newAlertId() {
        return "alt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
