package com.general000.griddeck.ext.ai.service;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.ai.bridge.AiPlayerInventoryBridge;
import com.general000.griddeck.ext.ai.model.PendingConfirmation;

/**
 * Pure-Java ContractBus tool orchestrator for {@code ext.ai}:
 * <ul>
 *   <li>Read-only Base Ops Briefing aggregation across Core vitals, GT power/facilities, AE2 power/storage,
 *       Production Planner, Vehicle Fleet, and optional Quest summary.</li>
 *   <li>Bilingual (Chinese/English) intent detection, read-only telemetry gathering, and Offline Local
 *       Industrial Lexicon response generation.</li>
 *   <li>Confirmation-gated execution for {@code ae_craft}, {@code ae_withdraw} (with online check and
 *       immediate atomic AE refund on partial inventory overflow), {@code plan_create}, {@code plan_complete},
 *       and {@code vehicle_dispatch}.</li>
 * </ul>
 * Strictly zero cross-extension Java imports and zero Minecraft/AE2/GT imports.
 */
public final class AiToolOrchestrator {

    public static final String CONTRACT_GT_POWER = "gt.power.query.v1";
    public static final String CONTRACT_GT_MACHINES = "gt.machines.summary.v1";
    public static final String CONTRACT_AE_POWER = "ae.power.query.v1";
    public static final String CONTRACT_AE_STORAGE = "ae.storage.query.v1";
    public static final String CONTRACT_AE_TRANSFER = "ae.storage.transfer.v1";
    public static final String CONTRACT_AE_CRAFT = "ae.craft.v1";
    public static final String CONTRACT_RECIPE_SEARCH = "recipe.search.v1";
    public static final String CONTRACT_QUEST_QUERY = "quest.query.v1";
    public static final String CONTRACT_PLANNER_MANAGE = "planner.manage.v1";
    public static final String CONTRACT_VEHICLE_FLEET = "vehicle.fleet.v1";

    public static final long READ_TIMEOUT_MS = 2500L;
    public static final long WRITE_TIMEOUT_MS = 5000L;
    public static final long CRAFT_TIMEOUT_MS = 18_000L;
    public static final int MAX_BATCH_ITEMS = 8;
    public static final int MAX_WITHDRAW_PER_ITEM = 6400;
    public static final long MAX_CRAFT_PER_ITEM = 10_000_000L;
    private static final int MAX_FOCUS_TARGETS = 12;

    private static final int INSERT_PENDING = 0;
    private static final int INSERT_STARTED = 1;
    private static final int INSERT_TIMED_OUT = 2;
    private static final long DEFAULT_MAIN_THREAD_TIMEOUT_MS = 4000L;

    public static final class CallerIdentity {
        public final String sid;
        public final String username;
        public final boolean op;
        public final String role;
        public final String guestOwner;

        public CallerIdentity(String sid, String username, boolean op, String role, String guestOwner) {
            this.sid = sid != null ? sid.trim() : "";
            this.username = username != null ? username.trim() : "";
            this.op = op;
            this.role = notBlank(role) ? role.trim() : (op ? "OP" : "OWNER");
            this.guestOwner = guestOwner != null ? guestOwner.trim() : "";
        }
    }

    private static final Pattern ITEM_KEY_PATTERN = Pattern.compile(
        "((?:item:|fluid:)?[a-z0-9_.-]+:[a-z0-9_./-]+(?:@[0-9]+)?(?:#[0-9a-fA-F]+)?)");
    private static final Pattern COUNT_AFTER_KEY_PATTERN = Pattern.compile(
        "(?:\\s*[xX*×]\\s*(\\d+)|\\s+(\\d+)\\s*(?:个|组|pcs|items)?)");
    private static final Pattern COUNT_BEFORE_PATTERN = Pattern.compile(
        "(\\d+)\\s*(?:个|pcs|items|x|×|\\*)?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COORD_TRIPLE_PATTERN = Pattern.compile(
        "(?:dim\\s*[=:]?\\s*(-?\\d+)\\s*[,;\\s]+)?(?:x\\s*[=:]?\\s*)?(-?\\d+(?:\\.\\d+)?)[,\\s]+(?:y\\s*[=:]?\\s*)?(-?\\d+(?:\\.\\d+)?)[,\\s]+(?:z\\s*[=:]?\\s*)?(-?\\d+(?:\\.\\d+)?)",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAN_ID_PATTERN = Pattern.compile("(plan_[A-Za-z0-9_-]+)");
    private static final Pattern DRONE_ID_PATTERN = Pattern.compile("((?:drone|rover|veh|vehicle)[_-][A-Za-z0-9_-]+)",
        Pattern.CASE_INSENSITIVE);

    public static final class PendingDraft {
        public final String actionType;
        public final String title;
        public final String summary;
        public final Map<String, Object> params;
        public final List<Map<String, Object>> items;

        public PendingDraft(String actionType, String title, String summary,
            Map<String, Object> params, List<Map<String, Object>> items) {
            this.actionType = actionType;
            this.title = title;
            this.summary = summary;
            this.params = params != null ? params : new LinkedHashMap<String, Object>();
            this.items = items != null ? items : new ArrayList<Map<String, Object>>();
        }
    }

    public static final class TurnAnalysis {
        public final List<String> toolTrace = new ArrayList<String>();
        public final List<Map<String, Object>> focusTargets = new ArrayList<Map<String, Object>>();
        public String telemetryContext = "";
        public String localReply = "";
        public PendingDraft pendingDraft;
        public boolean guestBlocked;
    }

    private static final class ParsedItemQty {
        final String key;
        final long count;

        ParsedItemQty(String key, long count) {
            this.key = key;
            this.count = count;
        }
    }

    private final GridDeckContext ctx;
    private final AiPlayerInventoryBridge invBridge;
    private final LongSupplier clockMs;
    private final long mainThreadTimeoutMs;

    public AiToolOrchestrator(GridDeckContext ctx, AiPlayerInventoryBridge invBridge, LongSupplier clockMs) {
        this(ctx, invBridge, clockMs, DEFAULT_MAIN_THREAD_TIMEOUT_MS);
    }

    public AiToolOrchestrator(GridDeckContext ctx, AiPlayerInventoryBridge invBridge, LongSupplier clockMs,
        long mainThreadTimeoutMs) {
        this.ctx = ctx;
        this.invBridge = invBridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.mainThreadTimeoutMs = Math.max(50L, mainThreadTimeoutMs);
    }

    // =========================================================================
    // 1. Read-Only Base Ops Briefing
    // =========================================================================

    public Map<String, Object> buildBaseBriefing(String username, boolean isOp, String lang) {
        return buildBaseBriefing(
            new CallerIdentity("", username, isOp, isOp ? "OP" : "OWNER", ""), lang);
    }

    public Map<String, Object> buildBaseBriefing(CallerIdentity caller, String lang) {
        CallerIdentity id = caller != null ? caller : new CallerIdentity("", "", false, "OWNER", "");
        String username = id.username;
        boolean en = isEnglish(lang);
        long now = clockMs.getAsLong();
        List<String> toolTrace = new ArrayList<String>();
        List<Map<String, Object>> focusTargets = new ArrayList<Map<String, Object>>();
        Set<String> seenFocus = new LinkedHashSet<String>();
        List<String> alerts = new ArrayList<String>();

        // 1. Core Vitals
        Map<String, Object> vitals = readCoreVitals();
        toolTrace.add("core.perfVitals");
        double tps = readDouble(vitals, 20.0D, "tps");
        double mspt = readDouble(vitals, 0.0D, "mspt");
        long heapUsed = readLong(vitals, 0L, "heapUsedMb");
        long heapMax = Math.max(1L, readLong(vitals, 1L, "heapMaxMb"));
        double heapPct = round1(((double) heapUsed * 100.0D) / (double) heapMax);
        vitals.put("heapPct", Double.valueOf(heapPct));
        vitals.put("onlineSessions", Integer.valueOf(readInt(vitals, 0, "activeSessions")));
        if (tps < 16.0D) {
            alerts.add(en ? ("Low TPS: " + tps + " (" + mspt + " ms/tick)") : ("服务端 TPS 偏低: " + tps + " (" + mspt + " ms/tick)"));
        }
        if (heapPct >= 85.0D) {
            alerts.add(en ? ("High JVM heap usage: " + heapPct + "%") : ("JVM 堆内存占用较高: " + heapPct + "%"));
        }

        // 2. GT Power & Facilities
        Map<String, Object> gtMetrics = new LinkedHashMap<String, Object>();
        Map<String, Object> gtReq = new LinkedHashMap<String, Object>();
        if (notBlank(username)) gtReq.put("owner", username);
        attachIdentity(gtReq, id);
        Map<?, ?> gtData = callReadContract(CONTRACT_GT_POWER, gtReq, toolTrace);
        int abnormalMachineCount = 0;
        if (gtData != null && !Boolean.FALSE.equals(gtData.get("gtAvailable"))) {
            gtMetrics.put("available", Boolean.TRUE);
            Object wirelessObj = gtData.get("wireless");
            boolean wirelessAvail = readBool(wirelessObj, false, "available");
            String wirelessStored = readStr(wirelessObj, "0", "storedEu");
            String wirelessDelta = readStr(wirelessObj, readStr(wirelessObj, "0", "deltaEuPerTick"), "deltaEuPerTickStr");
            gtMetrics.put("wirelessAvailable", Boolean.valueOf(wirelessAvail));
            gtMetrics.put("wirelessOwner", readStr(wirelessObj, "", "owner"));
            gtMetrics.put("wirelessStoredEu", wirelessStored);
            gtMetrics.put("wirelessEu", wirelessStored);
            gtMetrics.put("wirelessDeltaEuPerTick", wirelessDelta);

            Object lscObj = gtData.get("lsc");
            int lscCount = readInt(lscObj, 0, "count");
            double lscFillPct = round1(readDouble(lscObj, 0.0D, "fillPct"));
            long lscNet = readLong(lscObj, 0L, "netEuPerTick");
            String lscStored = readStr(lscObj, "0", "totalStoredEu");
            String lscCap = readStr(lscObj, "0", "totalCapacityEu");
            gtMetrics.put("lscCount", Integer.valueOf(lscCount));
            gtMetrics.put("lscFillPct", Double.valueOf(lscFillPct));
            gtMetrics.put("lscNetEuPerTick", Long.valueOf(lscNet));
            gtMetrics.put("lscStoredEu", lscStored);
            gtMetrics.put("lscCapacityEu", lscCap);

            if (lscCount > 0 && lscFillPct < 25.0D) {
                alerts.add(en
                    ? ("LSC power reserve low: " + lscFillPct + "%")
                    : ("LSC 兰波顿超级电容电量偏低: " + lscFillPct + "%"));
            }

            List<?> lscItems = readList(lscObj, "items");
            for (int i = 0; i < lscItems.size(); i++) {
                Object item = lscItems.get(i);
                boolean structOk = readBool(item, true, "structureValid");
                boolean active = readBool(item, true, "active");
                boolean allowed = readBool(item, true, "allowedToWork");
                double fill = readDouble(item, 100.0D, "fillPct");
                String label = readStr(item, "LSC #" + (i + 1), "name");
                boolean abnormal = !structOk || !allowed || fill < 25.0D;
                if (abnormal) {
                    abnormalMachineCount++;
                    String issueLabel = label + (!structOk ? (en ? " [Structure]" : " [结构异常]")
                        : (fill < 25.0D ? (" [" + round1(fill) + "%]") : (en ? " [Halted]" : " [停机]")));
                    addFocusTarget(focusTargets, seenFocus, item, issueLabel, "gt");
                } else if (focusTargets.size() < 4 && active) {
                    addFocusTarget(focusTargets, seenFocus, item, label, "gt");
                }
            }

            // Inspect optional abnormal machines embedded in gt.power.query.v1
            List<?> embeddedFaults = firstNonEmptyList(gtData, "abnormalMachines", "faults", "issues", "machines");
            for (int i = 0; i < embeddedFaults.size(); i++) {
                Object m = embeddedFaults.get(i);
                String status = readStr(m, "", "status").toLowerCase(Locale.ROOT);
                boolean structOk = readBool(m, true, "structureValid");
                boolean hasFault = !structOk
                    || "maintenance".equals(status) || "error".equals(status) || "warning".equals(status)
                    || !readList(m, "maintMissing").isEmpty()
                    || !readList(m, "missingMaintenance").isEmpty()
                    || !readStr(m, "", "shutDownReason").isEmpty();
                if (hasFault || embeddedFaults == gtData.get("abnormalMachines") || embeddedFaults == gtData.get("faults")) {
                    abnormalMachineCount++;
                    String name = readStr(m, "GT Machine", "name", "displayName");
                    String reason = readStr(m, status, "shutDownReason", "reason", "status");
                    String label = reason.isEmpty() ? name : (name + " (" + reason + ")");
                    addFocusTarget(focusTargets, seenFocus, m, label, "gt_fault");
                }
            }

            Object batObj = gtData.get("batteryBuffers");
            gtMetrics.put("batteryCount", Integer.valueOf(readInt(batObj, 0, "count")));
            gtMetrics.put("batteryFillPct", Double.valueOf(round1(readDouble(batObj, 0.0D, "fillPct"))));
        } else {
            gtMetrics.put("available", Boolean.FALSE);
        }

        // Dedicated gt.machines.summary.v1 with caller isolation
        if (isContractAvailable(CONTRACT_GT_MACHINES)) {
            Map<String, Object> mReq = new LinkedHashMap<String, Object>();
            attachIdentity(mReq, id);
            Map<?, ?> mData = callReadContract(CONTRACT_GT_MACHINES, mReq, toolTrace);
            if (mData != null) {
                int extraIssues = readInt(mData, 0, "issueCount", "machineIssues", "maintenanceCount", "issuesCount", "maintenance");
                if (extraIssues > abnormalMachineCount) {
                    abnormalMachineCount = extraIssues;
                }
                List<?> mList = firstNonEmptyList(mData, "abnormalMachines", "issues", "machines");
                for (int i = 0; i < mList.size(); i++) {
                    Object m = mList.get(i);
                    String name = readStr(m, "GT Machine", "name", "displayName");
                    addFocusTarget(focusTargets, seenFocus, m, name, "gt_fault");
                }
            }
        }
        gtMetrics.put("abnormalMachineCount", Integer.valueOf(abnormalMachineCount));
        gtMetrics.put("issueCount", Integer.valueOf(abnormalMachineCount));
        if (abnormalMachineCount > 0) {
            alerts.add(en
                ? ("Abnormal GT machines/LSCs detected: " + abnormalMachineCount)
                : ("检测到异常/维护中 GT 机器或设施: " + abnormalMachineCount + " 台"));
        }

        // 3. AE2 Power & Storage
        Map<String, Object> aeMetrics = new LinkedHashMap<String, Object>();
        Map<String, Object> aePowerReq = new LinkedHashMap<String, Object>();
        attachIdentity(aePowerReq, id);
        Map<?, ?> aePower = callReadContract(CONTRACT_AE_POWER, aePowerReq, toolTrace);
        if (aePower == null && gtData != null && gtData.get("ae") instanceof Map) {
            aePower = (Map<?, ?>) gtData.get("ae");
        }
        if (aePower != null && !Boolean.FALSE.equals(aePower.get("available"))) {
            aeMetrics.put("available", Boolean.TRUE);
            aeMetrics.put("storedAe", Double.valueOf(round1(readDouble(aePower, 0.0D, "storedAe"))));
            aeMetrics.put("maxStoredAe", Double.valueOf(round1(readDouble(aePower, 0.0D, "maxStoredAe", "capacityAe"))));
            double aeUsage = round1(readDouble(aePower, 0.0D, "avgUsageAePerTick", "avgPowerUsage"));
            aeMetrics.put("avgUsageAePerTick", Double.valueOf(aeUsage));
            aeMetrics.put("powerUsage", Double.valueOf(aeUsage));
            aeMetrics.put("networksCount", Integer.valueOf(readInt(aePower, 0, "networksCount", "networkCount")));
        } else {
            aeMetrics.put("available", Boolean.FALSE);
        }

        Map<String, Object> aeStorageReq = new LinkedHashMap<String, Object>();
        aeStorageReq.put("key", "");
        attachIdentity(aeStorageReq, id);
        Map<?, ?> aeStorage = callReadContract(CONTRACT_AE_STORAGE, aeStorageReq, toolTrace);
        aeMetrics.put("storageAvailable", Boolean.valueOf(aeStorage != null));
        if (aeStorage != null) {
            if (aeStorage.containsKey("totalItems")) {
                aeMetrics.put("totalItems", Long.valueOf(readLong(aeStorage, 0L, "totalItems")));
            }
            if (aeStorage.containsKey("itemTypes")) {
                aeMetrics.put("itemTypes", Integer.valueOf(readInt(aeStorage, 0, "itemTypes")));
            }
            if (aeStorage.containsKey("networksQueried")) {
                aeMetrics.put("networksQueried", Integer.valueOf(readInt(aeStorage, 0, "networksQueried")));
            }
        }

        // 4. Production Planner
        Map<String, Object> plannerMetrics = new LinkedHashMap<String, Object>();
        Map<String, Object> planReq = new LinkedHashMap<String, Object>();
        planReq.put("action", "list");
        attachIdentity(planReq, id);
        Map<?, ?> planData = callReadContract(CONTRACT_PLANNER_MANAGE, planReq, toolTrace);
        if (planData != null && !Boolean.FALSE.equals(planData.get("ok"))) {
            plannerMetrics.put("available", Boolean.TRUE);
            plannerMetrics.put("total", Integer.valueOf(readInt(planData, 0, "total")));
            int activePlans = readInt(planData, 0, "activeCount");
            plannerMetrics.put("activeCount", Integer.valueOf(activePlans));
            plannerMetrics.put("active", Integer.valueOf(activePlans));
            plannerMetrics.put("doneCount", Integer.valueOf(readInt(planData, 0, "doneCount")));
            List<?> plans = readList(planData, "plans");
            List<Map<String, Object>> topActive = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < plans.size() && topActive.size() < 5; i++) {
                Object p = plans.get(i);
                if (readBool(p, false, "done")) continue;
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("id", readStr(p, "", "id"));
                row.put("title", readStr(p, "", "title"));
                row.put("group", readStr(p, "General", "group"));
                row.put("priority", readStr(p, "normal", "priority"));
                row.put("progressPct", Double.valueOf(round1(readDouble(p, 0.0D, "progressPct"))));
                topActive.add(row);
            }
            plannerMetrics.put("topActive", topActive);
        } else {
            plannerMetrics.put("available", Boolean.FALSE);
        }

        // 5. Vehicle Fleet
        Map<String, Object> fleetMetrics = new LinkedHashMap<String, Object>();
        Map<String, Object> fleetReq = new LinkedHashMap<String, Object>();
        fleetReq.put("action", "list");
        attachIdentity(fleetReq, id);
        Map<?, ?> fleetData = callReadContract(CONTRACT_VEHICLE_FLEET, fleetReq, toolTrace);
        if (fleetData != null) {
            List<?> drones = firstNonEmptyList(fleetData, "drones", "vehicles");
            int airCount = readInt(fleetData, 0, "airCount");
            int groundCount = readInt(fleetData, 0, "groundCount");
            if (airCount == 0 && groundCount == 0 && !drones.isEmpty()) {
                for (int i = 0; i < drones.size(); i++) {
                    if ("ground".equalsIgnoreCase(readStr(drones.get(i), "air", "vehicleClass"))) groundCount++;
                    else airCount++;
                }
            }
            int minBatt = 100;
            int lowBatt = 0;
            boolean hasBatt = false;
            for (int i = 0; i < drones.size(); i++) {
                Object d = drones.get(i);
                int pct = readInt(d, -1, "energyPct");
                if (pct >= 0) {
                    hasBatt = true;
                    if (pct < minBatt) minBatt = pct;
                    if (pct < 20) lowBatt++;
                }
                String dName = readStr(d, readStr(d, "Drone", "droneId"), "name");
                if (pct >= 0 && pct < 20) {
                    addFocusTarget(focusTargets, seenFocus, d, dName + " (" + pct + "%)", "vehicle");
                } else if (i < 3) {
                    addFocusTarget(focusTargets, seenFocus, d, dName, "vehicle");
                }
            }
            fleetMetrics.put("available", Boolean.TRUE);
            fleetMetrics.put("total", Integer.valueOf(drones.size()));
            fleetMetrics.put("airCount", Integer.valueOf(airCount));
            fleetMetrics.put("groundCount", Integer.valueOf(groundCount));
            fleetMetrics.put("rtsAvailable", Boolean.valueOf(readBool(fleetData, false, "rtsAvailable")));
            fleetMetrics.put("minBatteryPct", Integer.valueOf(hasBatt ? minBatt : 100));
            fleetMetrics.put("lowBatteryCount", Integer.valueOf(lowBatt));
            if (lowBatt > 0) {
                alerts.add(en
                    ? ("Low-battery vehicles (<20%): " + lowBatt)
                    : ("低电量载具 (<20%): " + lowBatt + " 台"));
            }
        } else {
            fleetMetrics.put("available", Boolean.FALSE);
        }

        // 6. Optional Quest Progress
        Map<String, Object> questMetrics = new LinkedHashMap<String, Object>();
        if (isContractAvailable(CONTRACT_QUEST_QUERY)) {
            Map<String, Object> qReq = new LinkedHashMap<String, Object>();
            qReq.put("action", "summary");
            if (notBlank(username)) qReq.put("player", username.trim());
            attachIdentity(qReq, id);
            Map<?, ?> qData = callReadContract(CONTRACT_QUEST_QUERY, qReq, toolTrace);
            if (qData != null && Boolean.TRUE.equals(qData.get("available"))) {
                questMetrics.put("available", Boolean.TRUE);
                questMetrics.put("totalLines", Integer.valueOf(readInt(qData, 0, "totalLines")));
                questMetrics.put("totalQuests", Integer.valueOf(readInt(qData, 0, "totalQuests")));
                questMetrics.put("completedQuests", Integer.valueOf(readInt(qData, 0, "completedQuests")));
                questMetrics.put("unclaimedQuests", Integer.valueOf(readInt(qData, 0, "unclaimedQuests")));
            }
        }

        Map<String, Object> metrics = new LinkedHashMap<String, Object>();
        metrics.put("vitals", vitals);
        metrics.put("gt", gtMetrics);
        metrics.put("ae", aeMetrics);
        metrics.put("planner", plannerMetrics);
        metrics.put("fleet", fleetMetrics);
        if (!questMetrics.isEmpty()) {
            metrics.put("quest", questMetrics);
        }
        metrics.put("alerts", alerts);

        String summaryMarkdown = formatBriefingMarkdown(en, metrics, focusTargets);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("summaryMarkdown", summaryMarkdown);
        out.put("metrics", metrics);
        out.put("focusTargets", focusTargets);
        out.put("toolTrace", toolTrace);
        out.put("generatedAt", Long.valueOf(now));
        return out;
    }

    // =========================================================================
    // 2. Chat Intent Analysis, Telemetry Gathering & Local Lexicon Fallback
    // =========================================================================

    public TurnAnalysis analyzeAndGather(String username, boolean isOp, boolean isGuest,
        String message, String lang, String bridgeId, String contextNote) {
        CallerIdentity caller = new CallerIdentity(
            "", username, isOp, isOp ? "OP" : (isGuest ? "GUEST" : "OWNER"), "");
        return analyzeAndGather(caller, isGuest, message, lang, bridgeId, contextNote);
    }

    public TurnAnalysis analyzeAndGather(CallerIdentity caller, boolean isGuest,
        String message, String lang, String bridgeId, String contextNote) {
        CallerIdentity id = caller != null ? caller : new CallerIdentity("", "", false, isGuest ? "GUEST" : "OWNER", "");
        String username = id.username;
        boolean isOp = id.op;
        TurnAnalysis out = new TurnAnalysis();
        boolean en = isEnglish(lang);
        String msg = message != null ? message.trim() : "";
        String lower = msg.toLowerCase(Locale.ROOT);
        Set<String> seenFocus = new LinkedHashSet<String>();

        // 2.1 Check confirmation-gated write intents FIRST (never execute here!)
        String writeIntent = detectWriteIntent(msg, lower);
        if (writeIntent != null) {
            if (isGuest) {
                out.guestBlocked = true;
                out.toolTrace.add("policy:guest_write_blocked(" + writeIntent + ")");
                out.telemetryContext = "Policy: caller is a read-only GUEST session; write action '"
                    + writeIntent + "' is strictly forbidden.";
                out.localReply = en
                    ? ("Read-only **GUEST** sessions are not permitted to execute mutating actions (`"
                        + writeIntent + "`). Please sign in with a player/OP session token to submit AE craft orders, "
                        + "withdraw items, manage plans, or dispatch vehicles.")
                    : ("当前为只读 **访客（GUEST）** 会话，无法执行写操作（`" + writeIntent
                        + "`）。请使用正式玩家或 OP 令牌登录后再发起 AE 合成下单、取货入背包、计划修改或载具调度指令。");
                return out;
            }
            prepareWriteConfirmation(writeIntent, id, msg, en, bridgeId, out, seenFocus);
            return out;
        }

        // 2.2 Read-only intent routing
        boolean wantBriefing = containsAny(lower, "简报", "总览", "概览", "基地状态", "汇报", "briefing", "overview", "ops report", "base status");
        boolean wantPerf = containsAny(lower, "tps", "mspt", "卡顿", "性能", "瓶颈", "堆栈", "堆内存", "内存", "heap", "lag", "perf", "profiler", "hotspot", "gc", "tick")
            || (notBlank(contextNote) && containsAny(contextNote.toLowerCase(Locale.ROOT), "profiler", "hotspot", "tps", "mspt", "瓶颈", "堆栈"));
        boolean wantPower = containsAny(lower, "电力", "供电", "电网", "无线", "lsc", "电容", "机器", "故障", "维护", "power", "eu", "machine", "fault", "maintenance", "gregtech");
        boolean wantStorage = containsAny(lower, "库存", "存储", "有多少", "查库存", "ae库存", "storage", "stock", "inventory", "how many");
        boolean wantRecipe = containsAny(lower, "配方", "怎么做", "怎么合成", "如何合成", "材料", "recipe", "how to craft", "how to make", "ingredients");
        boolean wantQuest = containsAny(lower, "任务", "主线", "章节", "进度", "quest", "bq", "betterquesting", "chapter");
        boolean wantPlan = containsAny(lower, "计划", "产线", "待办", "下一步", "plan", "planner", "todo", "checklist", "next step");
        boolean wantFleet = containsAny(lower, "载具", "无人机", "履带车", "机库", "巡检", "drone", "vehicle", "rover", "fleet", "hangar");

        StringBuilder telemetry = new StringBuilder();
        StringBuilder local = new StringBuilder();

        if (wantBriefing) {
            Map<String, Object> briefing = buildBaseBriefing(id, lang);
            mergeListStrings(out.toolTrace, briefing.get("toolTrace"));
            mergeFocusTargets(out.focusTargets, seenFocus, briefing.get("focusTargets"));
            String md = String.valueOf(briefing.get("summaryMarkdown"));
            telemetry.append(md).append('\n');
            local.append(md).append('\n');
        }

        if (wantPerf && !wantBriefing) {
            Map<String, Object> vitals = readCoreVitals();
            out.toolTrace.add("core.perfVitals");
            String perfAnalysis = buildPerfDiagnosticsReply(en, vitals, msg, contextNote);
            telemetry.append(perfAnalysis).append('\n');
            local.append(perfAnalysis).append('\n');
        }

        if (wantPower && !wantBriefing) {
            String powerSummary = gatherPowerAndMachineTelemetry(en, id, out.toolTrace, out.focusTargets, seenFocus);
            telemetry.append(powerSummary).append('\n');
            local.append(powerSummary).append('\n');
        }

        if (wantStorage) {
            String storageSummary = gatherAeStorageTelemetry(en, id, msg, bridgeId, out.toolTrace);
            telemetry.append(storageSummary).append('\n');
            local.append(storageSummary).append('\n');
        }

        if (wantRecipe) {
            String recipeSummary = gatherRecipeTelemetry(en, msg, out.toolTrace);
            telemetry.append(recipeSummary).append('\n');
            local.append(recipeSummary).append('\n');
        }

        if (wantQuest) {
            String questSummary = gatherQuestTelemetry(en, id, out.toolTrace);
            telemetry.append(questSummary).append('\n');
            local.append(questSummary).append('\n');
        }

        if (wantPlan && !wantBriefing) {
            String planSummary = gatherPlannerTelemetry(en, id, out.toolTrace);
            telemetry.append(planSummary).append('\n');
            local.append(planSummary).append('\n');
        }

        if (wantFleet && !wantBriefing) {
            String fleetSummary = gatherFleetTelemetry(en, id, out.toolTrace, out.focusTargets, seenFocus);
            telemetry.append(fleetSummary).append('\n');
            local.append(fleetSummary).append('\n');
        }

        // Default general industrial query: attach live vitals + quick GTNH lexicon guide
        if (local.length() == 0) {
            Map<String, Object> vitals = readCoreVitals();
            out.toolTrace.add("core.perfVitals");
            double tps = readDouble(vitals, 20.0D, "tps");
            double mspt = readDouble(vitals, 0.0D, "mspt");
            long heapUsed = readLong(vitals, 0L, "heapUsedMb");
            long heapMax = Math.max(1L, readLong(vitals, 1L, "heapMaxMb"));
            telemetry.append("Server Vitals: TPS=").append(tps).append(", MSPT=").append(mspt)
                .append("ms, Heap=").append(heapUsed).append("/").append(heapMax).append("MB.\n");
            if (notBlank(contextNote)) {
                telemetry.append("Client Context Note:\n").append(truncate(contextNote.trim(), 1200)).append('\n');
            }
            if (en) {
                local.append("### GridDeck Offline Industrial Lexicon\n")
                    .append("- **Server Vitals**: TPS `").append(tps).append("` · MSPT `").append(mspt)
                    .append(" ms` · Heap `").append(heapUsed).append(" / ").append(heapMax).append(" MB`\n")
                    .append("- **Read-Only Commands**: *base briefing*, *check GT power & machine faults*, ")
                    .append("*query AE stock <item>*, *recipe for <item>*, *quest progress*, *production plans*, *fleet status*.\n")
                    .append("- **Confirmation-Gated Actions**: *craft 64 minecraft:iron_ingot*, ")
                    .append("*withdraw 32 minecraft:diamond*, *create plan: Upgrade HV Line*, *dispatch drone to 120 70 -40*.\n");
            } else {
                local.append("### GridDeck 离线工业词典助手\n")
                    .append("- **实时服况**：TPS `").append(tps).append("` · MSPT `").append(mspt)
                    .append(" ms` · 堆内存 `").append(heapUsed).append(" / ").append(heapMax).append(" MB`\n")
                    .append("- **只读查询指令**：`基地运维简报`、`检查电力与机器故障`、`查询 AE 库存 <物品>`、`查询 <物品> 配方`、`任务进度`、`查看产线计划`、`载具状态`、`性能瓶颈分析`。\n")
                    .append("- **确认制写操作指令**（需点击确认卡片后才执行）：\n")
                    .append("  - `合成 64 个 minecraft:iron_ingot`\n")
                    .append("  - `从AE取出 32 个 minecraft:diamond`\n")
                    .append("  - `创建计划：HV 化工厂扩容`\n")
                    .append("  - `派无人机巡检 120 70 -40` 或 `全部载具悬停`\n");
            }
        }

        if (notBlank(contextNote) && !telemetry.toString().contains(contextNote.trim())) {
            telemetry.append("\nAdditional Context:\n").append(truncate(contextNote.trim(), 1200)).append('\n');
        }

        out.telemetryContext = telemetry.toString().trim();
        out.localReply = local.toString().trim();
        return out;
    }

    // =========================================================================
    // 3. Confirmation-Gated Write Execution
    // =========================================================================

    public Map<String, Object> executeConfirmation(PendingConfirmation pending, boolean isOp) {
        return executeConfirmation(pending,
            new CallerIdentity("", pending != null ? pending.username : "", isOp, isOp ? "OP" : "OWNER", ""));
    }

    public Map<String, Object> executeConfirmation(PendingConfirmation pending, CallerIdentity caller) {
        CallerIdentity id = caller != null ? caller
            : new CallerIdentity("", pending != null ? pending.username : "", false, "OWNER", "");
        String actionType = pending.actionType != null ? pending.actionType : "";
        Map<String, Object> params = pending.params != null ? pending.params : Collections.<String, Object>emptyMap();

        if (PendingConfirmation.ACTION_AE_CRAFT.equals(actionType)) {
            return executeAeCraft(id, params);
        }
        if (PendingConfirmation.ACTION_AE_WITHDRAW.equals(actionType)) {
            return executeAeWithdraw(id, params);
        }
        if (PendingConfirmation.ACTION_PLAN_CREATE.equals(actionType)) {
            return executePlanCreate(id, params);
        }
        if (PendingConfirmation.ACTION_PLAN_COMPLETE.equals(actionType)) {
            return executePlanComplete(id, params);
        }
        if (PendingConfirmation.ACTION_VEHICLE_DISPATCH.equals(actionType)) {
            return executeVehicleDispatch(id, params);
        }
        return execResult(false, actionType, "不支持的待确认操作类型: " + actionType, Collections.<String, Object>emptyMap());
    }

    private Map<String, Object> executeAeCraft(CallerIdentity caller, Map<String, Object> params) {
        if (!isContractAvailable(CONTRACT_AE_CRAFT)) {
            return execResult(false, PendingConfirmation.ACTION_AE_CRAFT,
                "AE 合成契约 (ae.craft.v1) 当前不可用，请确认 ext.ae 已启用", Collections.<String, Object>emptyMap());
        }
        String bridgeId = readStr(params, "", "bridgeId");
        verifyNetworkAccess(caller, bridgeId, true);
        List<?> rawItems = readList(params, "items");
        if (rawItems.isEmpty()) {
            return execResult(false, PendingConfirmation.ACTION_AE_CRAFT,
                "待合成物品清单为空", Collections.<String, Object>emptyMap());
        }
        int limit = Math.min(MAX_BATCH_ITEMS, rawItems.size());
        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>(limit);
        int succeeded = 0;
        int failed = 0;

        for (int i = 0; i < limit; i++) {
            Object entry = rawItems.get(i);
            String key = readStr(entry, "", "key");
            long amount = Math.max(1L, Math.min(MAX_CRAFT_PER_ITEM, readLong(entry, 1L, "amount", "count")));
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            req.put("action", "request");
            req.put("key", key);
            req.put("amount", Long.valueOf(amount));
            req.put("requester", "ai:" + (notBlank(caller.username) ? caller.username : "web"));
            attachIdentity(req, caller);
            if (notBlank(bridgeId)) {
                req.put("bridgeId", bridgeId);
            }

            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("key", key);
            row.put("amount", Long.valueOf(amount));
            try {
                ContractResult cr = ctx.contracts().call(CONTRACT_AE_CRAFT, req, CRAFT_TIMEOUT_MS)
                    .get(CRAFT_TIMEOUT_MS + 1500L, TimeUnit.MILLISECONDS);
                if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                    Map<?, ?> data = (Map<?, ?>) cr.getData();
                    boolean submitted = Boolean.TRUE.equals(data.get("submitted")) || !data.containsKey("submitted");
                    row.put("ok", Boolean.valueOf(submitted));
                    row.put("orderId", readStr(data, "", "orderId"));
                    row.put("cpuName", readStr(data, "", "cpuName"));
                    row.put("byteTotal", Long.valueOf(readLong(data, 0L, "byteTotal")));
                    row.put("message", readStr(data, submitted ? "已提交合成" : "未能提交", "message"));
                    if (submitted) succeeded++;
                    else failed++;
                } else {
                    String errMsg = cr != null && notBlank(cr.getErrorMessage()) ? cr.getErrorMessage() : "AE 下单失败";
                    row.put("ok", Boolean.FALSE);
                    row.put("message", errMsg);
                    failed++;
                }
            } catch (Exception e) {
                row.put("ok", Boolean.FALSE);
                row.put("message", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                failed++;
            }
            results.add(row);
        }

        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("succeeded", Integer.valueOf(succeeded));
        details.put("failed", Integer.valueOf(failed));
        details.put("results", results);

        boolean ok = succeeded > 0 && failed == 0;
        String msg = ok
            ? ("已成功提交 " + succeeded + " 项 AE 合成订单")
            : (succeeded > 0
                ? ("批量合成部分成功：成功 " + succeeded + " 项，失败 " + failed + " 项")
                : ("AE 合成下单失败（失败 " + failed + " 项）：" + firstRowMessage(results)));
        return execResult(ok, PendingConfirmation.ACTION_AE_CRAFT, msg, details);
    }

    private Map<String, Object> executeAeWithdraw(CallerIdentity caller, Map<String, Object> params) {
        String cleanUser = caller.username != null ? caller.username.trim() : "";
        if (cleanUser.isEmpty()) {
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "缺少目标玩家用户名", Collections.<String, Object>emptyMap());
        }
        String bridgeId = readStr(params, "", "bridgeId");
        verifyNetworkAccess(caller, bridgeId, true);

        if (invBridge == null) {
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "玩家背包桥接不可用", Collections.<String, Object>emptyMap());
        }

        // 1. Verify target player is online BEFORE extracting anything from AE!
        boolean online;
        try {
            Boolean res = ctx.runOnMainThread(() -> Boolean.valueOf(invBridge.isPlayerOnline(cleanUser)))
                .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            online = Boolean.TRUE.equals(res);
        } catch (Exception e) {
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "检查玩家在线状态超时，未从 AE 提取任何物品: " + e.getMessage(), Collections.<String, Object>emptyMap());
        }
        if (!online) {
            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("online", Boolean.FALSE);
            d.put("username", cleanUser);
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "玩家 " + cleanUser + " 当前不在线，已取消取货（未从 AE 提取任何物品）", d);
        }

        if (!isContractAvailable(CONTRACT_AE_TRANSFER)) {
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "AE 存储存取契约 (ae.storage.transfer.v1) 不可用", Collections.<String, Object>emptyMap());
        }

        List<?> rawItems = readList(params, "items");
        if (rawItems.isEmpty()) {
            return execResult(false, PendingConfirmation.ACTION_AE_WITHDRAW,
                "待取货物品清单为空", Collections.<String, Object>emptyMap());
        }

        int limit = Math.min(MAX_BATCH_ITEMS, rawItems.size());
        List<Map<String, Object>> itemResults = new ArrayList<Map<String, Object>>(limit);
        long totalRequested = 0L;
        long totalExtracted = 0L;
        long totalInserted = 0L;
        long totalRefunded = 0L;
        boolean allRefundsSafe = true;

        for (int i = 0; i < limit; i++) {
            Object entry = rawItems.get(i);
            final String key = readStr(entry, "", "key");
            final int reqCount = (int) Math.max(1L, Math.min(MAX_WITHDRAW_PER_ITEM, readLong(entry, 1L, "count", "amount")));
            totalRequested += reqCount;

            Map<String, Object> extractReq = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) extractReq.put("bridgeId", bridgeId);
            extractReq.put("action", "extract");
            extractReq.put("key", key);
            extractReq.put("count", Long.valueOf(reqCount));
            extractReq.put("player", cleanUser);
            attachIdentity(extractReq, caller);

            long extracted = 0L;
            String nbtBase64 = null;
            String extractMsg = "";
            boolean extractOk = false;

            try {
                ContractResult cr = ctx.contracts().call(CONTRACT_AE_TRANSFER, extractReq, WRITE_TIMEOUT_MS)
                    .get(WRITE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
                if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                    Map<?, ?> data = (Map<?, ?>) cr.getData();
                    extracted = Math.max(0L, readLong(data, 0L, "transferred"));
                    String nbt = readStr(data, "", "nbtBase64");
                    nbtBase64 = nbt.isEmpty() ? null : nbt;
                    extractOk = Boolean.TRUE.equals(data.get("ok")) && extracted > 0L;
                    extractMsg = readStr(data, "", "message");
                } else {
                    extractMsg = cr != null && notBlank(cr.getErrorMessage()) ? cr.getErrorMessage() : "AE 提取失败";
                }
            } catch (Exception e) {
                extractMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }

            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("key", key);
            row.put("requested", Integer.valueOf(reqCount));
            row.put("extracted", Long.valueOf(extracted));

            if (!extractOk || extracted <= 0L) {
                row.put("inserted", Integer.valueOf(0));
                row.put("refunded", Long.valueOf(0L));
                row.put("ok", Boolean.FALSE);
                row.put("message", notBlank(extractMsg) ? extractMsg : "AE 中库存不足或提取失败");
                itemResults.add(row);
                continue;
            }

            totalExtracted += extracted;

            // 2. P0-6 Anti-Dupe Guard: insert into online player's inventory on main thread guarded by
            // AtomicInteger (INSERT_PENDING -> INSERT_STARTED vs INSERT_TIMED_OUT) so a timeout can NEVER
            // both insert into player inventory AND refund 100% back to AE!
            final int toInsert = (int) Math.min(Integer.MAX_VALUE, extracted);
            final String finalNbt = nbtBase64;
            final AtomicInteger insertState = new AtomicInteger(INSERT_PENDING);
            int inserted = 0;
            String insertErr = "";
            boolean timedOutAfterStart = false;

            CompletableFuture<Integer> insertFuture = ctx.runOnMainThread(() -> {
                if (!insertState.compareAndSet(INSERT_PENDING, INSERT_STARTED)) {
                    return Integer.valueOf(0);
                }
                return Integer.valueOf(invBridge.insertItemStackFromNbt(cleanUser, key, toInsert, finalNbt));
            });

            try {
                Integer insObj = insertFuture.get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
                inserted = insObj != null ? Math.max(0, Math.min(toInsert, insObj.intValue())) : 0;
            } catch (TimeoutException te) {
                if (insertState.compareAndSet(INSERT_PENDING, INSERT_TIMED_OUT)) {
                    // Lambda never entered INSERT_STARTED and will abort cleanly if executed later -> safe to refund 100%
                    inserted = 0;
                    insertErr = "主线程排队超时，已取消写入背包";
                } else {
                    // Lambda already entered INSERT_STARTED; wait grace period for exact inserted count
                    try {
                        long graceMs = Math.min(Math.max(mainThreadTimeoutMs * 2L, 200L), 10_000L);
                        Integer insObj = insertFuture.get(graceMs, TimeUnit.MILLISECONDS);
                        inserted = insObj != null ? Math.max(0, Math.min(toInsert, insObj.intValue())) : 0;
                    } catch (TimeoutException te2) {
                        timedOutAfterStart = true;
                        insertErr = "背包写入已启动但主线程响应超时，为防刷物未自动退回";
                    } catch (Throwable t2) {
                        Throwable c = (t2 instanceof ExecutionException && t2.getCause() != null) ? t2.getCause() : t2;
                        if (c instanceof VirtualMachineError) throw (VirtualMachineError) c;
                        inserted = 0;
                        insertErr = c.getMessage() != null ? c.getMessage() : c.getClass().getSimpleName();
                    }
                }
            } catch (Throwable t) {
                Throwable c = (t instanceof ExecutionException && t.getCause() != null) ? t.getCause() : t;
                if (c instanceof VirtualMachineError) throw (VirtualMachineError) c;
                inserted = 0;
                insertErr = c.getMessage() != null ? c.getMessage() : c.getClass().getSimpleName();
            }

            if (timedOutAfterStart) {
                allRefundsSafe = false;
                if (ctx.logger() != null) {
                    ctx.logger().error(
                        "[ext.ai][WITHDRAW_TIMEOUT_AFTER_START] user={} key={} extracted={}, withholding auto-refund to prevent dupe",
                        cleanUser, key, Long.valueOf(extracted));
                }
                row.put("inserted", Integer.valueOf(0));
                row.put("overflow", Long.valueOf(0L));
                row.put("refunded", Long.valueOf(0L));
                row.put("refundOk", Boolean.FALSE);
                row.put("ok", Boolean.FALSE);
                row.put("message", insertErr);
                itemResults.add(row);
                continue;
            }

            totalInserted += inserted;

            // 3. ATOMIC REFUND: immediately inject any overflow (extracted - inserted) back into AE!
            long overflow = Math.max(0L, extracted - inserted);
            long refunded = 0L;
            boolean refundOk = true;
            if (overflow > 0L) {
                Map<String, Object> refundReq = new LinkedHashMap<String, Object>();
                if (notBlank(bridgeId)) refundReq.put("bridgeId", bridgeId);
                refundReq.put("action", "inject");
                refundReq.put("key", key);
                refundReq.put("count", Long.valueOf(overflow));
                refundReq.put("player", cleanUser);
                attachIdentity(refundReq, caller);
                if (finalNbt != null) {
                    refundReq.put("nbtBase64", finalNbt);
                }
                try {
                    ContractResult rcr = ctx.contracts().call(CONTRACT_AE_TRANSFER, refundReq, WRITE_TIMEOUT_MS)
                        .get(WRITE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
                    if (rcr != null && rcr.isOk() && rcr.getData() instanceof Map) {
                        Map<?, ?> rdata = (Map<?, ?>) rcr.getData();
                        refunded = Math.max(0L, readLong(rdata, 0L, "transferred"));
                        long stillLeft = Math.max(0L, readLong(rdata, Math.max(0L, overflow - refunded), "remaining"));
                        refundOk = Boolean.TRUE.equals(rdata.get("ok")) && stillLeft == 0L && refunded >= overflow;
                    } else {
                        refundOk = false;
                    }
                } catch (Exception e) {
                    refundOk = false;
                }
                totalRefunded += refunded;
                if (!refundOk) {
                    allRefundsSafe = false;
                    if (ctx.logger() != null) {
                        ctx.logger().warn(
                            "[ext.ai][WITHDRAW_REFUND_INCOMPLETE] user={} key={} overflow={} refunded={}",
                            cleanUser, key, Long.valueOf(overflow), Long.valueOf(refunded));
                    }
                }
            }

            row.put("inserted", Integer.valueOf(inserted));
            row.put("overflow", Long.valueOf(overflow));
            row.put("refunded", Long.valueOf(refunded));
            row.put("refundOk", Boolean.valueOf(refundOk));
            row.put("ok", Boolean.valueOf(inserted > 0 && refundOk));
            if (overflow > 0L) {
                row.put("message", "已放入背包 " + inserted + " 个，背包剩余空间不足，已自动退回 AE "
                    + refunded + "/" + overflow + " 个" + (notBlank(insertErr) ? (" (" + insertErr + ")") : ""));
            } else {
                row.put("message", "已全部放入 " + cleanUser + " 背包 (" + inserted + " 个)");
            }
            itemResults.add(row);
        }

        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("username", cleanUser);
        details.put("online", Boolean.TRUE);
        details.put("totalRequested", Long.valueOf(totalRequested));
        details.put("totalExtracted", Long.valueOf(totalExtracted));
        details.put("totalInserted", Long.valueOf(totalInserted));
        details.put("totalRefunded", Long.valueOf(totalRefunded));
        details.put("allRefundsSafe", Boolean.valueOf(allRefundsSafe));
        details.put("items", itemResults);

        boolean ok = totalInserted > 0L && allRefundsSafe;
        String msg;
        if (totalInserted > 0L && totalRefunded == 0L && allRefundsSafe) {
            msg = "已成功从 AE 提取并放入 " + cleanUser + " 背包共 " + totalInserted + " 件物品";
        } else if (totalInserted > 0L && totalRefunded > 0L) {
            msg = "已放入 " + cleanUser + " 背包 " + totalInserted + " 件，因背包空间不足已原子退回 AE " + totalRefunded + " 件";
        } else if (totalExtracted > 0L && totalRefunded > 0L) {
            msg = cleanUser + " 背包已满或超时取消，已将提取的 " + totalRefunded + " 件物品全额原子退回 AE";
        } else {
            msg = "AE 取货未完成：" + firstRowMessage(itemResults);
        }
        return execResult(ok, PendingConfirmation.ACTION_AE_WITHDRAW, msg, details);
    }

    private Map<String, Object> executePlanCreate(CallerIdentity caller, Map<String, Object> params) {
        if (!isContractAvailable(CONTRACT_PLANNER_MANAGE)) {
            return execResult(false, PendingConfirmation.ACTION_PLAN_CREATE,
                "生产计划契约 (planner.manage.v1) 不可用", Collections.<String, Object>emptyMap());
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "create");
        req.put("title", readStr(params, "AI 生产计划", "title"));
        req.put("group", readStr(params, "General", "group"));
        req.put("notes", readStr(params, "", "notes"));
        req.put("priority", readStr(params, "normal", "priority"));
        req.put("owner", caller.username);
        attachIdentity(req, caller);
        List<?> targets = readList(params, "targets");
        if (!targets.isEmpty()) {
            req.put("targets", targets);
        }

        try {
            ContractResult cr = ctx.contracts().call(CONTRACT_PLANNER_MANAGE, req, WRITE_TIMEOUT_MS)
                .get(WRITE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
            if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                Map<?, ?> data = (Map<?, ?>) cr.getData();
                Object plan = data.get("plan");
                String planId = readStr(plan, "", "id");
                String title = readStr(plan, readStr(params, "", "title"), "title");
                Map<String, Object> details = new LinkedHashMap<String, Object>();
                details.put("planId", planId);
                details.put("title", title);
                details.put("plan", plan);
                return execResult(true, PendingConfirmation.ACTION_PLAN_CREATE,
                    "已创建生产计划「" + title + "」" + (planId.isEmpty() ? "" : " (" + planId + ")"), details);
            }
            String err = cr != null && notBlank(cr.getErrorMessage()) ? cr.getErrorMessage() : "创建计划失败";
            return execResult(false, PendingConfirmation.ACTION_PLAN_CREATE, err, Collections.<String, Object>emptyMap());
        } catch (Exception e) {
            return execResult(false, PendingConfirmation.ACTION_PLAN_CREATE,
                "调用 planner.manage.v1 失败: " + e.getMessage(), Collections.<String, Object>emptyMap());
        }
    }

    private Map<String, Object> executePlanComplete(CallerIdentity caller, Map<String, Object> params) {
        if (!isContractAvailable(CONTRACT_PLANNER_MANAGE)) {
            return execResult(false, PendingConfirmation.ACTION_PLAN_COMPLETE,
                "生产计划契约 (planner.manage.v1) 不可用", Collections.<String, Object>emptyMap());
        }
        String id = readStr(params, "", "id", "planId");
        if (id.isEmpty()) {
            return execResult(false, PendingConfirmation.ACTION_PLAN_COMPLETE,
                "缺少待完成的计划 ID", Collections.<String, Object>emptyMap());
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "complete");
        req.put("id", id);
        req.put("done", Boolean.TRUE);
        attachIdentity(req, caller);
        try {
            ContractResult cr = ctx.contracts().call(CONTRACT_PLANNER_MANAGE, req, WRITE_TIMEOUT_MS)
                .get(WRITE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
            if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                Map<?, ?> data = (Map<?, ?>) cr.getData();
                Map<String, Object> details = new LinkedHashMap<String, Object>();
                details.put("id", id);
                details.put("done", Boolean.TRUE);
                if (data.containsKey("plan")) {
                    details.put("plan", data.get("plan"));
                }
                return execResult(true, PendingConfirmation.ACTION_PLAN_COMPLETE,
                    "已将计划 `" + id + "` 标记为完成", details);
            }
            String err = cr != null && notBlank(cr.getErrorMessage()) ? cr.getErrorMessage() : "标记计划完成失败";
            return execResult(false, PendingConfirmation.ACTION_PLAN_COMPLETE, err, Collections.<String, Object>emptyMap());
        } catch (Exception e) {
            return execResult(false, PendingConfirmation.ACTION_PLAN_COMPLETE,
                "调用 planner.manage.v1 失败: " + e.getMessage(), Collections.<String, Object>emptyMap());
        }
    }

    private Map<String, Object> executeVehicleDispatch(CallerIdentity caller, Map<String, Object> params) {
        if (!isContractAvailable(CONTRACT_VEHICLE_FLEET)) {
            return execResult(false, PendingConfirmation.ACTION_VEHICLE_DISPATCH,
                "载具舰队契约 (vehicle.fleet.v1) 不可用", Collections.<String, Object>emptyMap());
        }
        String subAction = readStr(params, "hover_all", "action").toLowerCase(Locale.ROOT);
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", subAction);
        req.put("owner", caller.username);
        attachIdentity(req, caller);

        if (!"hover_all".equals(subAction)) {
            String droneId = readStr(params, "", "droneId");
            if (notBlank(droneId)) {
                req.put("droneId", droneId);
                req.put("droneIds", Collections.singletonList(droneId));
            }
            if (params.containsKey("dim")) req.put("dim", params.get("dim"));
            if (params.containsKey("x")) req.put("x", params.get("x"));
            if (params.containsKey("y")) req.put("y", params.get("y"));
            if (params.containsKey("z")) req.put("z", params.get("z"));
        }

        try {
            ContractResult cr = ctx.contracts().call(CONTRACT_VEHICLE_FLEET, req, WRITE_TIMEOUT_MS)
                .get(WRITE_TIMEOUT_MS + 1000L, TimeUnit.MILLISECONDS);
            if (cr != null && cr.isOk()) {
                Map<String, Object> details = new LinkedHashMap<String, Object>();
                details.put("action", subAction);
                if (cr.getData() instanceof Map) {
                    Map<?, ?> d = (Map<?, ?>) cr.getData();
                    for (Map.Entry<?, ?> e : d.entrySet()) {
                        if (e.getKey() != null) {
                            details.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                } else if (cr.getData() != null) {
                    details.put("result", cr.getData());
                }
                String msg;
                if ("hover_all".equals(subAction)) {
                    int hovered = readInt(details, 0, "hovered");
                    msg = "已执行全舰悬停指令（影响 " + hovered + " 台已加载载具）";
                } else if ("rth".equals(subAction)) {
                    msg = "已下发载具返航指令" + (notBlank(readStr(params, "", "droneId"))
                        ? (" (" + readStr(params, "", "droneId") + ")") : "");
                } else {
                    msg = String.format(Locale.ROOT, "已调度载具前往 (%.0f, %.0f, %.0f)",
                        Double.valueOf(readDouble(params, 0.0D, "x")),
                        Double.valueOf(readDouble(params, 70.0D, "y")),
                        Double.valueOf(readDouble(params, 0.0D, "z")));
                }
                return execResult(true, PendingConfirmation.ACTION_VEHICLE_DISPATCH, msg, details);
            }
            String err = cr != null && notBlank(cr.getErrorMessage()) ? cr.getErrorMessage() : "载具调度被拒绝";
            return execResult(false, PendingConfirmation.ACTION_VEHICLE_DISPATCH, err, Collections.<String, Object>emptyMap());
        } catch (Exception e) {
            return execResult(false, PendingConfirmation.ACTION_VEHICLE_DISPATCH,
                "调用 vehicle.fleet.v1 失败: " + e.getMessage(), Collections.<String, Object>emptyMap());
        }
    }

    // =========================================================================
    // 4. Write Intent Drafting (Read-Only Preview + PendingConfirmation Draft)
    // =========================================================================

    private static String detectWriteIntent(String msg, String lower) {
        // Never misclassify pure recipe questions as craft orders
        boolean isRecipeQuestion = containsAny(lower, "配方", "怎么做", "怎么合成", "如何合成", "合成表",
            "recipe", "how to craft", "how to make", "how do i craft");
        if (isRecipeQuestion) {
            return null;
        }
        if (containsAny(lower, "取货", "取出", "提取", "拿取", "发到背包", "放到背包", "从ae拿", "从 ae 拿",
            "withdraw", "extract to inventory", "take from ae", "give me from ae")) {
            return PendingConfirmation.ACTION_AE_WITHDRAW;
        }
        if (containsAny(lower, "完成计划", "标记计划完成", "结束计划", "勾选计划",
            "complete plan", "finish plan", "mark plan done", "mark plan complete")) {
            return PendingConfirmation.ACTION_PLAN_COMPLETE;
        }
        if (containsAny(lower, "创建计划", "新建计划", "添加计划", "制定计划", "新增计划", "加一个计划",
            "create plan", "add plan", "new plan", "make a plan")) {
            return PendingConfirmation.ACTION_PLAN_CREATE;
        }
        if (containsAny(lower, "调度载具", "派无人机", "派遣无人机", "派载具", "载具巡检", "无人机巡检",
            "载具悬停", "全部悬停", "全舰悬停", "无人机悬停", "无人机返航", "载具返航", "召回无人机", "召回载具",
            "dispatch vehicle", "dispatch drone", "send drone", "move drone", "hover all",
            "hover drones", "recall drone", "rth drone", "vehicle patrol", "drone inspect")) {
            return PendingConfirmation.ACTION_VEHICLE_DISPATCH;
        }
        if (containsAny(lower, "批量合成", "自动合成", "合成下单", "下单合成", "帮我合成", "请合成", "合成 ", "下单 ",
            "autocraft", "craft ", "order ")) {
            return PendingConfirmation.ACTION_AE_CRAFT;
        }
        if ((lower.startsWith("合成") || lower.startsWith("下单")) && msg.length() > 2) {
            return PendingConfirmation.ACTION_AE_CRAFT;
        }
        return null;
    }

    private void prepareWriteConfirmation(String writeIntent, CallerIdentity caller,
        String msg, boolean en, String bridgeId, TurnAnalysis out, Set<String> seenFocus) {
        String username = caller.username;
        boolean isOp = caller.op;
        if (PendingConfirmation.ACTION_AE_CRAFT.equals(writeIntent)) {
            verifyNetworkAccess(caller, bridgeId, true);
            List<ParsedItemQty> parsed = parseItemQuantities(msg, 1L);
            if (parsed.isEmpty()) {
                out.localReply = en
                    ? "Please specify an item key and quantity, e.g. `craft 64 minecraft:iron_ingot`."
                    : "请指明需要合成的物品标识与数量，例如：`合成 64 个 minecraft:iron_ingot`（支持一次批量最多 8 项）。";
                out.telemetryContext = "User requested AE craft without parsable item key.";
                return;
            }
            List<Map<String, Object>> previewItems = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> paramItems = new ArrayList<Map<String, Object>>();
            StringBuilder summarySb = new StringBuilder();
            for (int i = 0; i < parsed.size() && i < MAX_BATCH_ITEMS; i++) {
                ParsedItemQty iq = parsed.get(i);
                long amount = Math.max(1L, Math.min(MAX_CRAFT_PER_ITEM, iq.count));
                Map<String, Object> qReq = new LinkedHashMap<String, Object>();
                if (notBlank(bridgeId)) qReq.put("bridgeId", bridgeId.trim());
                qReq.put("key", iq.key);
                attachIdentity(qReq, caller);
                Map<?, ?> stock = callReadContract(CONTRACT_AE_STORAGE, qReq, out.toolTrace);
                long aeStock = stock != null ? readLong(stock, 0L, "count") : 0L;
                boolean craftable = stock != null && Boolean.TRUE.equals(stock.get("craftable"));
                String disp = stock != null ? readStr(stock, iq.key, "displayName") : iq.key;
                if (disp.isEmpty()) disp = iq.key;

                Map<String, Object> pItem = new LinkedHashMap<String, Object>();
                pItem.put("key", iq.key);
                pItem.put("amount", Long.valueOf(amount));
                paramItems.add(pItem);

                Map<String, Object> pv = new LinkedHashMap<String, Object>();
                pv.put("key", iq.key);
                pv.put("displayName", disp);
                pv.put("amount", Long.valueOf(amount));
                pv.put("aeStock", Long.valueOf(aeStock));
                pv.put("craftable", Boolean.valueOf(craftable));
                previewItems.add(pv);

                if (i > 0) summarySb.append(", ");
                summarySb.append(disp).append(" x").append(amount);
            }
            Map<String, Object> params = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) params.put("bridgeId", bridgeId.trim());
            params.put("items", paramItems);

            String title = en ? "Confirm AE2 Autocraft Order" : "确认提交 AE2 合成下单";
            String summary = (en ? "Submit AE craft job: " : "将向 AE2 提交合成任务：") + summarySb.toString();
            out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_AE_CRAFT, title, summary, params, previewItems);
            out.telemetryContext = "Drafted confirmation-gated ae_craft (" + previewItems.size()
                + " items): " + summarySb.toString() + ". NOT executed yet; user must click Confirm.";
            out.localReply = (en
                ? ("Prepared confirmation card for **AE2 Autocraft** (" + previewItems.size() + " item(s)): "
                    + summarySb.toString() + ".\nClick **Confirm Execute** below to submit.")
                : ("已生成 **AE2 合成下单确认卡**（共 " + previewItems.size() + " 项）："
                    + summarySb.toString() + "。\n请核对下方确认卡片后点击「确认执行」。"));
            return;
        }

        if (PendingConfirmation.ACTION_AE_WITHDRAW.equals(writeIntent)) {
            verifyNetworkAccess(caller, bridgeId, true);
            List<ParsedItemQty> parsed = parseItemQuantities(msg, 1L);
            if (parsed.isEmpty()) {
                out.localReply = en
                    ? "Please specify an item key and quantity to withdraw, e.g. `withdraw 32 minecraft:iron_ingot`."
                    : "请指明需要从 AE 取出的物品标识与数量，例如：`从AE取出 32 个 minecraft:iron_ingot`。";
                out.telemetryContext = "User requested AE withdraw without parsable item key.";
                return;
            }
            boolean online = false;
            if (invBridge != null) {
                try {
                    Boolean res = ctx.runOnMainThread(() -> Boolean.valueOf(invBridge.isPlayerOnline(username)))
                        .get(3, TimeUnit.SECONDS);
                    online = Boolean.TRUE.equals(res);
                } catch (Exception ignored) {
                    online = false;
                }
            }
            out.toolTrace.add("bridge.isPlayerOnline(" + username + ")=" + online);

            List<Map<String, Object>> previewItems = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> paramItems = new ArrayList<Map<String, Object>>();
            StringBuilder summarySb = new StringBuilder();
            for (int i = 0; i < parsed.size() && i < MAX_BATCH_ITEMS; i++) {
                ParsedItemQty iq = parsed.get(i);
                int cnt = (int) Math.max(1L, Math.min(MAX_WITHDRAW_PER_ITEM, iq.count));
                Map<String, Object> qReq = new LinkedHashMap<String, Object>();
                if (notBlank(bridgeId)) qReq.put("bridgeId", bridgeId.trim());
                qReq.put("key", iq.key);
                attachIdentity(qReq, caller);
                Map<?, ?> stock = callReadContract(CONTRACT_AE_STORAGE, qReq, out.toolTrace);
                long aeStock = stock != null ? readLong(stock, 0L, "count") : 0L;
                String disp = stock != null ? readStr(stock, iq.key, "displayName") : iq.key;
                if (disp.isEmpty()) disp = iq.key;

                Map<String, Object> pItem = new LinkedHashMap<String, Object>();
                pItem.put("key", iq.key);
                pItem.put("count", Integer.valueOf(cnt));
                paramItems.add(pItem);

                Map<String, Object> pv = new LinkedHashMap<String, Object>();
                pv.put("key", iq.key);
                pv.put("displayName", disp);
                pv.put("count", Integer.valueOf(cnt));
                pv.put("aeStock", Long.valueOf(aeStock));
                previewItems.add(pv);

                if (i > 0) summarySb.append(", ");
                summarySb.append(disp).append(" x").append(cnt);
            }
            Map<String, Object> params = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) params.put("bridgeId", bridgeId.trim());
            params.put("items", paramItems);

            String onlineNote = online
                ? (en ? " (player online; overflow auto-refunded to AE)" : "（玩家在线；若背包满将自动原子退回 AE）")
                : (en ? " (WARNING: player currently offline)" : "（提示：玩家当前不在线，确认前请先上线）");
            String title = en ? "Confirm AE2 Withdraw to Inventory" : "确认从 AE2 取货至背包";
            String summary = (en ? "Withdraw to " : "提取至玩家 ") + username + ": " + summarySb.toString() + onlineNote;
            out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_AE_WITHDRAW, title, summary, params, previewItems);
            out.telemetryContext = "Drafted confirmation-gated ae_withdraw for player=" + username
                + " online=" + online + ": " + summarySb.toString() + ". NOT executed yet.";
            out.localReply = (en
                ? ("Prepared confirmation card for **AE2 Withdraw**: " + summarySb.toString() + onlineNote
                    + "\nClick **Confirm Execute** below to deliver into your inventory.")
                : ("已生成 **AE2 取货确认卡**：" + summarySb.toString() + onlineNote
                    + "\n请核对下方确认卡片后点击「确认执行」。"));
            return;
        }

        if (PendingConfirmation.ACTION_PLAN_CREATE.equals(writeIntent)) {
            String planTitle = extractPlanTitle(msg);
            String group = extractPlanGroup(msg);
            String priority = extractPlanPriority(msg);
            Map<String, Object> params = new LinkedHashMap<String, Object>();
            params.put("title", planTitle);
            params.put("group", group);
            params.put("priority", priority);
            params.put("notes", "Created via GridDeck AI Commander");
            params.put("owner", username != null ? username : "");

            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("title", planTitle);
            item.put("group", group);
            item.put("priority", priority);

            String title = en ? "Confirm Create Production Plan" : "确认创建生产计划";
            String summary = (en ? "Create plan: " : "创建计划：「") + planTitle + (en ? " [" : "」[")
                + group + " / " + priority + "]";
            out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_PLAN_CREATE, title, summary,
                params, Collections.singletonList(item));
            out.telemetryContext = "Drafted confirmation-gated plan_create: " + summary + ". NOT executed yet.";
            out.localReply = en
                ? ("Prepared confirmation card to create production plan **" + planTitle + "** (`"
                    + group + "`, priority `" + priority + "`). Click **Confirm Execute** to save.")
                : ("已生成 **新建生产计划确认卡**：计划「" + planTitle + "」（分组 `" + group
                    + "`，优先级 `" + priority + "`）。请点击下方「确认执行」写入计划看板。");
            return;
        }

        if (PendingConfirmation.ACTION_PLAN_COMPLETE.equals(writeIntent)) {
            String targetId = null;
            String targetTitle = "";
            Matcher idM = PLAN_ID_PATTERN.matcher(msg);
            if (idM.find()) {
                targetId = idM.group(1);
            }
            Map<String, Object> listReq = new LinkedHashMap<String, Object>();
            listReq.put("action", "list");
            attachIdentity(listReq, caller);
            Map<?, ?> listData = callReadContract(CONTRACT_PLANNER_MANAGE, listReq, out.toolTrace);
            List<?> plans = listData != null ? readList(listData, "plans") : Collections.emptyList();
            String searchHint = stripKeywords(msg, "完成计划", "标记计划完成", "结束计划", "勾选计划",
                "complete plan", "finish plan", "mark plan", "done", "complete", "：", ":");
            for (int i = 0; i < plans.size(); i++) {
                Object p = plans.get(i);
                String pid = readStr(p, "", "id");
                String ptitle = readStr(p, "", "title");
                boolean done = readBool(p, false, "done");
                if (targetId != null && targetId.equalsIgnoreCase(pid)) {
                    targetTitle = ptitle;
                    break;
                }
                if (targetId == null && !done && notBlank(searchHint)
                    && ptitle.toLowerCase(Locale.ROOT).contains(searchHint.toLowerCase(Locale.ROOT))) {
                    targetId = pid;
                    targetTitle = ptitle;
                    break;
                }
            }
            if (targetId == null && !plans.isEmpty()) {
                for (int i = 0; i < plans.size(); i++) {
                    Object p = plans.get(i);
                    if (!readBool(p, false, "done")) {
                        targetId = readStr(p, "", "id");
                        targetTitle = readStr(p, "", "title");
                        break;
                    }
                }
            }
            if (targetId == null || targetId.isEmpty()) {
                out.localReply = en
                    ? "No matching active production plan found to mark complete."
                    : "未找到匹配的进行中生产计划，请提供计划 ID（如 `plan_xxx`）或标题关键词。";
                out.telemetryContext = "No active plan matched plan_complete request.";
                return;
            }
            Map<String, Object> params = new LinkedHashMap<String, Object>();
            params.put("id", targetId);
            params.put("title", targetTitle);
            params.put("done", Boolean.TRUE);
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", targetId);
            item.put("title", targetTitle.isEmpty() ? targetId : targetTitle);

            String title = en ? "Confirm Complete Production Plan" : "确认标记计划完成";
            String summary = (en ? "Mark plan done: " : "将计划标记为已完成：")
                + (targetTitle.isEmpty() ? targetId : (targetTitle + " (" + targetId + ")"));
            out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_PLAN_COMPLETE, title, summary,
                params, Collections.singletonList(item));
            out.telemetryContext = "Drafted confirmation-gated plan_complete: " + summary + ". NOT executed yet.";
            out.localReply = en
                ? ("Prepared confirmation card to complete plan **" + (targetTitle.isEmpty() ? targetId : targetTitle)
                    + "** (`" + targetId + "`). Click **Confirm Execute** to apply.")
                : ("已生成 **完成计划确认卡**：将「" + (targetTitle.isEmpty() ? targetId : targetTitle)
                    + "」（`" + targetId + "`）标记为完成。请点击下方「确认执行」。");
            return;
        }

        // vehicle_dispatch
        Map<String, Object> fleetReq = new LinkedHashMap<String, Object>();
        fleetReq.put("action", "list");
        attachIdentity(fleetReq, caller);
        Map<?, ?> fleetData = callReadContract(CONTRACT_VEHICLE_FLEET, fleetReq, out.toolTrace);
        List<?> drones = fleetData != null ? firstNonEmptyList(fleetData, "drones", "vehicles") : Collections.emptyList();

        String lower = msg.toLowerCase(Locale.ROOT);
        String subAction;
        if (containsAny(lower, "悬停", "hover", "停止")) {
            subAction = "hover_all";
        } else if (containsAny(lower, "返航", "回家", "rth", "return home", "召回", "recall")) {
            subAction = "rth";
        } else {
            subAction = "move";
        }

        String droneId = "";
        Matcher dm = DRONE_ID_PATTERN.matcher(msg);
        if (dm.find()) {
            droneId = dm.group(1);
        }
        String droneName = droneId;
        int defaultDim = 0;
        if (droneId.isEmpty() && !drones.isEmpty()) {
            for (int i = 0; i < drones.size(); i++) {
                Object d = drones.get(i);
                String owner = readStr(d, "", "owner");
                boolean loaded = readBool(d, true, "loaded");
                if (loaded && (isOp || (!owner.isEmpty() && owner.equalsIgnoreCase(username)))) {
                    droneId = readStr(d, "", "droneId");
                    droneName = readStr(d, droneId, "name");
                    defaultDim = readInt(d, 0, "dim");
                    break;
                }
            }
            if (droneId.isEmpty() && isOp) {
                Object d = drones.get(0);
                droneId = readStr(d, "", "droneId");
                droneName = readStr(d, droneId, "name");
                defaultDim = readInt(d, 0, "dim");
            }
        }

        Map<String, Object> params = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> previewItems = new ArrayList<Map<String, Object>>();
        String summary;

        if ("move".equals(subAction)) {
            Matcher cm = COORD_TRIPLE_PATTERN.matcher(msg);
            Integer dim = Integer.valueOf(defaultDim);
            Double tx = null;
            Double ty = null;
            Double tz = null;
            String targetLabel = en ? "Target Waypoint" : "巡检目标点";

            if (cm.find()) {
                if (cm.group(1) != null && !cm.group(1).isEmpty()) {
                    dim = Integer.valueOf(Integer.parseInt(cm.group(1)));
                }
                tx = Double.valueOf(Double.parseDouble(cm.group(2)));
                ty = Double.valueOf(Math.max(2.0D, Math.min(250.0D, Double.parseDouble(cm.group(3)))));
                tz = Double.valueOf(Double.parseDouble(cm.group(4)));
            } else {
                // Auto-pick first GT facility coordinate from gt.power.query.v1 for smart inspection!
                Map<String, Object> gtReq = new LinkedHashMap<String, Object>();
                if (notBlank(username)) gtReq.put("owner", username);
                attachIdentity(gtReq, caller);
                Map<?, ?> gtData = callReadContract(CONTRACT_GT_POWER, gtReq, out.toolTrace);
                if (gtData != null) {
                    List<?> candidates = firstNonEmptyList(gtData, "abnormalMachines", "faults");
                    if (candidates.isEmpty() && gtData.get("lsc") != null) {
                        candidates = readList(gtData.get("lsc"), "items");
                    }
                    if (!candidates.isEmpty()) {
                        Object first = candidates.get(0);
                        dim = Integer.valueOf(readInt(first, defaultDim, "dim"));
                        tx = Double.valueOf(readDouble(first, 0.0D, "x"));
                        ty = Double.valueOf(Math.max(2.0D, Math.min(250.0D, readDouble(first, 66.0D, "y") + 4.0D)));
                        tz = Double.valueOf(readDouble(first, 0.0D, "z"));
                        targetLabel = readStr(first, targetLabel, "name", "displayName");
                    }
                }
            }

            if (tx == null || ty == null || tz == null) {
                // No coordinates given and no GT facility found -> safe hover_all fallback
                subAction = "hover_all";
            } else {
                params.put("action", "move");
                if (notBlank(droneId)) params.put("droneId", droneId);
                params.put("dim", dim);
                params.put("x", tx);
                params.put("y", ty);
                params.put("z", tz);
                params.put("owner", username != null ? username : "");
                params.put("op", Boolean.valueOf(isOp));

                Map<String, Object> ft = new LinkedHashMap<String, Object>();
                ft.put("dim", dim);
                ft.put("x", Integer.valueOf((int) Math.round(tx.doubleValue())));
                ft.put("y", Integer.valueOf((int) Math.round(ty.doubleValue())));
                ft.put("z", Integer.valueOf((int) Math.round(tz.doubleValue())));
                ft.put("label", targetLabel);
                addFocusTargetRaw(out.focusTargets, seenFocus, ft);

                Map<String, Object> pv = new LinkedHashMap<String, Object>();
                pv.put("action", "move");
                pv.put("droneId", droneId);
                pv.put("droneName", droneName.isEmpty() ? "Fleet" : droneName);
                pv.put("dim", dim);
                pv.put("x", tx);
                pv.put("y", ty);
                pv.put("z", tz);
                previewItems.add(pv);
                summary = String.format(Locale.ROOT,
                    en ? "Dispatch %s to D%d (%.0f, %.0f, %.0f)" : "调度载具 %s 前往 D%d (%.0f, %.0f, %.0f) 巡检",
                    droneName.isEmpty() ? "fleet" : droneName, dim, tx, ty, tz);
                String title = en ? "Confirm Vehicle Dispatch" : "确认调度载具巡检";
                out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_VEHICLE_DISPATCH, title, summary, params, previewItems);
                out.telemetryContext = "Drafted confirmation-gated vehicle_dispatch: " + summary + ". NOT executed yet.";
                out.localReply = en
                    ? ("Prepared confirmation card: **" + summary + "**. Click **Confirm Execute** below.")
                    : ("已生成 **载具调度确认卡**：" + summary + "。请点击下方「确认执行」（也可点击 3D 定位先查看目标区域）。");
                return;
            }
        }

        params.put("action", subAction);
        if (notBlank(droneId) && !"hover_all".equals(subAction)) {
            params.put("droneId", droneId);
        }
        params.put("owner", username != null ? username : "");
        params.put("op", Boolean.valueOf(isOp));
        Map<String, Object> pv = new LinkedHashMap<String, Object>();
        pv.put("action", subAction);
        pv.put("droneId", droneId);
        pv.put("fleetCount", Integer.valueOf(drones.size()));
        previewItems.add(pv);

        if ("rth".equals(subAction)) {
            summary = en
                ? ("Return vehicle " + (droneName.isEmpty() ? "fleet" : droneName) + " to home pad")
                : ("指令载具 " + (droneName.isEmpty() ? "全舰" : droneName) + " 返航");
        } else {
            summary = en
                ? ("Hover all loaded fleet vehicles (" + drones.size() + " deployed)")
                : ("执行全舰载具紧急悬停（当前共 " + drones.size() + " 台载具）");
        }
        String title = en ? "Confirm Fleet Command" : "确认执行载具舰队指令";
        out.pendingDraft = new PendingDraft(PendingConfirmation.ACTION_VEHICLE_DISPATCH, title, summary, params, previewItems);
        out.telemetryContext = "Drafted confirmation-gated vehicle_dispatch (" + subAction + "): " + summary + ". NOT executed yet.";
        out.localReply = en
            ? ("Prepared confirmation card: **" + summary + "**. Click **Confirm Execute** below.")
            : ("已生成 **载具调度确认卡**：" + summary + "。请核对后点击下方「确认执行」。");
    }

    // =========================================================================
    // 5. Read-Only Telemetry Helpers
    // =========================================================================

    private Map<String, Object> readCoreVitals() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (ctx != null) {
            Map<String, Object> raw = ctx.perfVitals();
            if (raw != null) {
                out.putAll(raw);
            }
            if (!out.containsKey("tps")) {
                out.put("tps", Double.valueOf(round1(ctx.currentTps())));
            }
            if (!out.containsKey("mspt")) {
                out.put("mspt", Double.valueOf(round1(ctx.currentMspt())));
            }
        }
        if (!out.containsKey("tps")) out.put("tps", Double.valueOf(20.0D));
        if (!out.containsKey("mspt")) out.put("mspt", Double.valueOf(0.0D));
        if (!out.containsKey("heapUsedMb")) out.put("heapUsedMb", Long.valueOf(0L));
        if (!out.containsKey("heapMaxMb")) out.put("heapMaxMb", Long.valueOf(1024L));
        if (!out.containsKey("activeSessions")) out.put("activeSessions", Integer.valueOf(0));
        if (!out.containsKey("uptimeSeconds")) out.put("uptimeSeconds", Long.valueOf(0L));
        return out;
    }

    private String buildPerfDiagnosticsReply(boolean en, Map<String, Object> vitals, String msg, String contextNote) {
        double tps = readDouble(vitals, 20.0D, "tps");
        double mspt = readDouble(vitals, 0.0D, "mspt");
        long heapUsed = readLong(vitals, 0L, "heapUsedMb");
        long heapMax = Math.max(1L, readLong(vitals, 1L, "heapMaxMb"));
        double heapPct = round1(((double) heapUsed * 100.0D) / (double) heapMax);

        String combined = (msg + "\n" + (contextNote != null ? contextNote : "")).toLowerCase(Locale.ROOT);
        List<String> hints = new ArrayList<String>();
        if (tps < 16.0D || mspt > 45.0D) {
            hints.add(en
                ? "Server tick budget exceeded (>45 ms/t); check hot TileEntities, chunk loaders, and GT multiblock updates."
                : "主线程单 Tick 耗时逼近或超过 50ms 红线，建议优先排查高频 TileEntity、区块加载器与大型 GT 多方块轮询。");
        }
        if (heapPct >= 85.0D) {
            hints.add(en
                ? "JVM Heap > 85%; watch for Stop-The-World GC spikes or oversized AE2 craft calculations."
                : "JVM 堆内存已达 " + heapPct + "%，警惕 Full GC 停顿或超大 AE2 合成树计算。");
        }
        if (combined.contains("appeng") || combined.contains("ae2") || combined.contains("grid")) {
            hints.add(en
                ? "AE2 hotspot detected in trace: inspect storage bus loops, unbuffered subnets, or high-frequency level emitters."
                : "热点堆栈指向 AE2 网络：建议排查存储总线环路、频繁变动的合成样板/发信器或超大规模子网。");
        }
        if (combined.contains("gregtech") || combined.contains("gt_") || combined.contains("metatileentity")) {
            hints.add(en
                ? "GregTech hotspot detected in trace: audit idle multiblock structure checks, fluid/item pipe loops, and unbuffered hatch polling."
                : "热点堆栈指向 GregTech：建议检查频繁重建结构的多方块、高密度管道回路以及无缓冲输入仓轮询。");
        }
        if (hints.isEmpty()) {
            hints.add(en
                ? "Current TPS/MSPT and heap metrics look healthy."
                : "当前服务端 TPS/MSPT 与堆内存指标处于健康区间。");
        }

        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### Performance & Bottleneck Diagnosis\n" : "### 性能指标与瓶颈解读\n");
        sb.append("- TPS: `").append(tps).append("` | MSPT: `").append(mspt).append(" ms` | Heap: `")
            .append(heapUsed).append(" / ").append(heapMax).append(" MB` (`").append(heapPct).append("%`)\n");
        for (int i = 0; i < hints.size(); i++) {
            sb.append("- ").append(hints.get(i)).append('\n');
        }
        return sb.toString();
    }

    private String gatherPowerAndMachineTelemetry(boolean en, CallerIdentity caller, List<String> toolTrace,
        List<Map<String, Object>> focusTargets, Set<String> seenFocus) {
        Map<String, Object> gtReq = new LinkedHashMap<String, Object>();
        if (notBlank(caller.username)) gtReq.put("owner", caller.username);
        attachIdentity(gtReq, caller);
        Map<?, ?> gt = callReadContract(CONTRACT_GT_POWER, gtReq, toolTrace);
        Map<?, ?> gtMachines = null;
        if (isContractAvailable(CONTRACT_GT_MACHINES)) {
            Map<String, Object> mReq = new LinkedHashMap<String, Object>();
            attachIdentity(mReq, caller);
            gtMachines = callReadContract(CONTRACT_GT_MACHINES, mReq, toolTrace);
        }
        Map<String, Object> aeReq = new LinkedHashMap<String, Object>();
        attachIdentity(aeReq, caller);
        Map<?, ?> ae = callReadContract(CONTRACT_AE_POWER, aeReq, toolTrace);

        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### Power & GregTech Facility Inspection\n" : "### 电力与 GregTech 设施巡检\n");
        if (gt != null && !Boolean.FALSE.equals(gt.get("gtAvailable"))) {
            Object w = gt.get("wireless");
            if (readBool(w, false, "available")) {
                sb.append(en ? "- **Wireless EU**: `" : "- **无线电网 EU**：`")
                    .append(readStr(w, "0", "storedEu")).append(" EU` (Δ `")
                    .append(readStr(w, readStr(w, "0", "deltaEuPerTick"), "deltaEuPerTickStr")).append(" EU/t`)\n");
            }
            Object lsc = gt.get("lsc");
            int lscCount = readInt(lsc, 0, "count");
            sb.append(en ? "- **LSC Supercapacitors**: " : "- **LSC 兰波顿超容**：")
                .append(lscCount).append(en ? " loaded, fill `" : " 台已加载，储电 `")
                .append(round1(readDouble(lsc, 0.0D, "fillPct"))).append("%`, net `")
                .append(readLong(lsc, 0L, "netEuPerTick")).append(" EU/t`\n");
            List<?> lscItems = readList(lsc, "items");
            for (int i = 0; i < lscItems.size(); i++) {
                Object item = lscItems.get(i);
                String name = readStr(item, "LSC #" + (i + 1), "name");
                boolean ok = readBool(item, true, "structureValid") && readBool(item, true, "allowedToWork");
                if (!ok || readDouble(item, 100.0D, "fillPct") < 25.0D || i < 2) {
                    addFocusTarget(focusTargets, seenFocus, item, name, "gt");
                }
            }
            List<?> faults = firstNonEmptyList(gt, "abnormalMachines", "faults", "issues");
            if (faults.isEmpty() && gtMachines != null) {
                faults = firstNonEmptyList(gtMachines, "abnormalMachines", "issues");
            }
            if (!faults.isEmpty()) {
                sb.append(en ? "- **Abnormal Facilities**: " : "- **异常设施**：").append(faults.size()).append('\n');
                for (int i = 0; i < faults.size() && i < 6; i++) {
                    Object f = faults.get(i);
                    String name = readStr(f, "GT Machine", "name", "displayName");
                    String reason = readStr(f, "fault", "shutDownReason", "reason", "status");
                    sb.append("  - ").append(name).append(" — `").append(reason).append("`\n");
                    addFocusTarget(focusTargets, seenFocus, f, name + " (" + reason + ")", "gt_fault");
                }
            }
        } else {
            sb.append(en ? "- GregTech power telemetry unavailable (`ext.gt`).\n" : "- GregTech 电力遥测当前不可用（`ext.gt` 未就绪）。\n");
        }
        if (ae != null && !Boolean.FALSE.equals(ae.get("available"))) {
            sb.append(en ? "- **AE2 Power**: `" : "- **AE2 电网功耗**：`")
                .append(round1(readDouble(ae, 0.0D, "avgUsageAePerTick", "avgPowerUsage")))
                .append(" AE/t`, stored `")
                .append(round1(readDouble(ae, 0.0D, "storedAe"))).append(" / ")
                .append(round1(readDouble(ae, 0.0D, "maxStoredAe", "capacityAe"))).append(" AE`\n");
        }
        return sb.toString();
    }

    private String gatherAeStorageTelemetry(boolean en, CallerIdentity caller, String msg, String bridgeId,
        List<String> toolTrace) {
        if (notBlank(bridgeId)) {
            verifyNetworkAccess(caller, bridgeId, false);
        }
        String key = extractLookupTerm(msg, "查询", "库存", "存储", "有多少", "查一下", "ae", "me",
            "query", "storage", "stock", "inventory", "how many", "check");
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (notBlank(bridgeId)) req.put("bridgeId", bridgeId.trim());
        req.put("key", key);
        attachIdentity(req, caller);
        Map<?, ?> data = callReadContract(CONTRACT_AE_STORAGE, req, toolTrace);
        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### AE2 Storage Query\n" : "### AE2 库存检索\n");
        if (data == null) {
            sb.append(en ? "- AE2 storage contract unavailable.\n" : "- AE2 库存查询契约 (`ae.storage.query.v1`) 当前不可用。\n");
            return sb.toString();
        }
        if (notBlank(key)) {
            boolean found = Boolean.TRUE.equals(data.get("found"));
            long count = readLong(data, 0L, "count");
            boolean craftable = Boolean.TRUE.equals(data.get("craftable"));
            String disp = readStr(data, key, "displayName");
            if (disp.isEmpty()) disp = key;
            if (found) {
                sb.append("- **").append(disp).append("** (`").append(key).append("`): `").append(count)
                    .append(en ? "` in stock · Craftable: `" : "` 件库存 · 可自动合成：`")
                    .append(craftable ? (en ? "Yes" : "是") : (en ? "No" : "否")).append("`\n");
            } else {
                sb.append(en
                    ? ("- Item `" + key + "` not found in active AE2 storage (count `0`).\n")
                    : ("- 活跃 AE2 网络中未检索到 `" + key + "`（当前库存 `0`）。\n"));
            }
        } else {
            sb.append(en
                ? "- AE2 storage bridge is online. Provide an item key (e.g. `minecraft:iron_ingot`) to query exact stock.\n"
                : "- AE2 存储契约在线。请提供物品标识（如 `查询库存 minecraft:iron_ingot`）以检索精确库存。\n");
        }
        return sb.toString();
    }

    private String gatherRecipeTelemetry(boolean en, String msg, List<String> toolTrace) {
        String query = extractLookupTerm(msg, "配方", "怎么做", "怎么合成", "如何合成", "合成表", "查询", "材料",
            "recipe", "how to craft", "how to make", "for", "of", "ingredients");
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("query", query);
        req.put("limit", Integer.valueOf(5));
        Map<?, ?> data = callReadContract(CONTRACT_RECIPE_SEARCH, req, toolTrace);
        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### Recipe Library Search\n" : "### 配方库检索结果\n");
        if (data == null) {
            sb.append(en ? "- Recipe search contract unavailable (`ext.recipe`).\n" : "- 配方搜索契约 (`recipe.search.v1`) 当前不可用。\n");
            return sb.toString();
        }
        List<?> recipes = readList(data, "recipes");
        if (recipes.isEmpty()) {
            sb.append(en
                ? ("- No recipes matched `" + query + "`.\n")
                : ("- 未检索到匹配 `" + query + "` 的配方（请确认服务端配方索引已构建）。\n"));
            return sb.toString();
        }
        sb.append(en
            ? ("- Matched `" + recipes.size() + "` recipe(s) for `" + query + "`:\n")
            : ("- 共检索到 `" + recipes.size() + "` 条匹配 `" + query + "` 的配方：\n"));
        for (int i = 0; i < recipes.size() && i < 5; i++) {
            Object r = recipes.get(i);
            String cat = readStr(r, "Recipe", "catLabel", "categoryName", "cat", "category");
            long eut = readLong(r, 0L, "eut");
            int ticks = readInt(r, 0, "durationTicks");
            sb.append("  - **").append(cat).append("**");
            if (eut > 0L) sb.append(" (`").append(eut).append(" EU/t`, ").append(ticks).append("t)");
            sb.append('\n');
        }
        return sb.toString();
    }

    private String gatherQuestTelemetry(boolean en, CallerIdentity caller, List<String> toolTrace) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "summary");
        if (notBlank(caller.username)) req.put("player", caller.username.trim());
        attachIdentity(req, caller);
        Map<?, ?> data = callReadContract(CONTRACT_QUEST_QUERY, req, toolTrace);
        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### BetterQuesting Progress\n" : "### BetterQuesting 任务书进度\n");
        if (data == null || Boolean.FALSE.equals(data.get("available"))) {
            sb.append(en ? "- BetterQuesting contract unavailable.\n" : "- BetterQuesting 任务契约 (`quest.query.v1`) 当前不可用。\n");
            return sb.toString();
        }
        int total = readInt(data, 0, "totalQuests");
        int done = readInt(data, 0, "completedQuests");
        int unclaimed = readInt(data, 0, "unclaimedQuests");
        int lines = readInt(data, 0, "totalLines");
        if (en) {
            sb.append("- Chapters: `").append(lines).append("` · Completed: `").append(done)
                .append(" / ").append(total).append("` · Unclaimed rewards: `").append(unclaimed).append("`\n");
        } else {
            sb.append("- 任务章节：`").append(lines).append("` · 已完成：`").append(done)
                .append(" / ").append(total).append("` · 待领奖励：`").append(unclaimed).append("`\n");
        }
        return sb.toString();
    }

    private String gatherPlannerTelemetry(boolean en, CallerIdentity caller, List<String> toolTrace) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "list");
        attachIdentity(req, caller);
        Map<?, ?> data = callReadContract(CONTRACT_PLANNER_MANAGE, req, toolTrace);
        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### Production Planner\n" : "### 生产计划看板\n");
        if (data == null) {
            sb.append(en ? "- Planner contract unavailable.\n" : "- 生产计划契约 (`planner.manage.v1`) 当前不可用。\n");
            return sb.toString();
        }
        int active = readInt(data, 0, "activeCount");
        int done = readInt(data, 0, "doneCount");
        if (en) {
            sb.append("- Active plans: `").append(active).append("` · Completed: `").append(done).append("`\n");
        } else {
            sb.append("- 进行中计划：`").append(active).append("` · 已完成：`").append(done).append("`\n");
        }
        List<?> plans = readList(data, "plans");
        int shown = 0;
        for (int i = 0; i < plans.size() && shown < 5; i++) {
            Object p = plans.get(i);
            if (readBool(p, false, "done")) continue;
            sb.append("  - [").append(readStr(p, "normal", "priority")).append("] **")
                .append(readStr(p, "", "title")).append("** (`").append(readStr(p, "", "id"))
                .append("`) — ").append(round1(readDouble(p, 0.0D, "progressPct"))).append("%\n");
            shown++;
        }
        return sb.toString();
    }

    private String gatherFleetTelemetry(boolean en, CallerIdentity caller, List<String> toolTrace,
        List<Map<String, Object>> focusTargets, Set<String> seenFocus) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "list");
        attachIdentity(req, caller);
        Map<?, ?> data = callReadContract(CONTRACT_VEHICLE_FLEET, req, toolTrace);
        StringBuilder sb = new StringBuilder();
        sb.append(en ? "### Vehicle Fleet Status\n" : "### 载具舰队状态\n");
        if (data == null) {
            sb.append(en ? "- Vehicle fleet contract unavailable.\n" : "- 载具舰队契约 (`vehicle.fleet.v1`) 当前不可用。\n");
            return sb.toString();
        }
        List<?> drones = firstNonEmptyList(data, "drones", "vehicles");
        if (en) {
            sb.append("- Deployed vehicles: `").append(drones.size()).append("` (Air `")
                .append(readInt(data, 0, "airCount")).append("`, Ground `")
                .append(readInt(data, 0, "groundCount")).append("`)\n");
        } else {
            sb.append("- 已部署载具：`").append(drones.size()).append("` 台（空中 `")
                .append(readInt(data, 0, "airCount")).append("` / 陆地 `")
                .append(readInt(data, 0, "groundCount")).append("`）\n");
        }
        for (int i = 0; i < drones.size() && i < 6; i++) {
            Object d = drones.get(i);
            String name = readStr(d, readStr(d, "Drone", "droneId"), "name");
            String mode = readStr(d, "hover", "mode");
            int batt = readInt(d, 100, "energyPct");
            sb.append("  - **").append(name).append("** (`").append(readStr(d, "", "droneId"))
                .append("`) · ").append(mode).append(" · ").append(batt).append("%\n");
            addFocusTarget(focusTargets, seenFocus, d, name, "vehicle");
        }
        return sb.toString();
    }

    private String formatBriefingMarkdown(boolean en, Map<String, Object> metrics,
        List<Map<String, Object>> focusTargets) {
        Map<?, ?> vitals = asMap(metrics.get("vitals"));
        Map<?, ?> gt = asMap(metrics.get("gt"));
        Map<?, ?> ae = asMap(metrics.get("ae"));
        Map<?, ?> planner = asMap(metrics.get("planner"));
        Map<?, ?> fleet = asMap(metrics.get("fleet"));
        List<?> alerts = readList(metrics, "alerts");

        StringBuilder sb = new StringBuilder();
        sb.append(en ? "## Base Operations Briefing\n" : "## 基地运维简报\n");

        sb.append(en ? "- **Server Vitals**: " : "- **服务端健康**：")
            .append("TPS `").append(readDouble(vitals, 20.0D, "tps")).append("` · MSPT `")
            .append(readDouble(vitals, 0.0D, "mspt")).append(" ms` · Heap `")
            .append(readLong(vitals, 0L, "heapUsedMb")).append("/").append(readLong(vitals, 1024L, "heapMaxMb"))
            .append(" MB` (`").append(readDouble(vitals, 0.0D, "heapPct")).append("%`)\n");

        if (Boolean.TRUE.equals(gt.get("available"))) {
            sb.append(en ? "- **GT Power & Facilities**: " : "- **GT 电力与设施**：")
                .append("LSC `").append(readInt(gt, 0, "lscCount")).append("` (`")
                .append(readDouble(gt, 0.0D, "lscFillPct")).append("%`, net `")
                .append(readLong(gt, 0L, "lscNetEuPerTick")).append(" EU/t`)");
            if (Boolean.TRUE.equals(gt.get("wirelessAvailable"))) {
                sb.append(" · Wireless `").append(readStr(gt, "0", "wirelessStoredEu"))
                    .append(" EU` (Δ `").append(readStr(gt, "0", "wirelessDeltaEuPerTick")).append(" EU/t`)");
            }
            int abnormal = readInt(gt, 0, "abnormalMachineCount");
            if (abnormal > 0) {
                sb.append(en ? (" · **Abnormal: " + abnormal + "**") : (" · **异常/维护: " + abnormal + " 台**"));
            }
            sb.append('\n');
        } else {
            sb.append(en ? "- **GT Power**: Offline / not loaded\n" : "- **GT 电力**：未加载或无数据\n");
        }

        if (Boolean.TRUE.equals(ae.get("available"))) {
            sb.append(en ? "- **AE2 Network**: " : "- **AE2 仓储电网**：")
                .append(readInt(ae, 0, "networksCount")).append(en ? " net(s) · Usage `" : " 个网络 · 功耗 `")
                .append(readDouble(ae, 0.0D, "avgUsageAePerTick")).append(" AE/t` · Stored `")
                .append(readDouble(ae, 0.0D, "storedAe")).append(" AE`\n");
        } else {
            sb.append(en ? "- **AE2 Network**: Offline / not loaded\n" : "- **AE2 仓储电网**：未加载或无活跃中枢\n");
        }

        if (Boolean.TRUE.equals(planner.get("available"))) {
            sb.append(en ? "- **Production Planner**: " : "- **生产计划**：")
                .append(readInt(planner, 0, "activeCount")).append(en ? " active / " : " 项进行中 / ")
                .append(readInt(planner, 0, "doneCount")).append(en ? " done\n" : " 项已完成\n");
        }

        if (Boolean.TRUE.equals(fleet.get("available"))) {
            sb.append(en ? "- **Vehicle Fleet**: " : "- **载具舰队**：")
                .append(readInt(fleet, 0, "total")).append(en ? " deployed (Air " : " 台（空中 ")
                .append(readInt(fleet, 0, "airCount")).append(en ? ", Ground " : " / 陆地 ")
                .append(readInt(fleet, 0, "groundCount")).append(en ? ", min battery " : "，最低电量 ")
                .append(readInt(fleet, 100, "minBatteryPct")).append("%)\n");
        }

        if (!alerts.isEmpty()) {
            sb.append(en ? "\n### Attention Required\n" : "\n### 重点异常提示\n");
            for (int i = 0; i < alerts.size(); i++) {
                sb.append("- ").append(String.valueOf(alerts.get(i))).append('\n');
            }
        } else {
            sb.append(en ? "\nAll monitored subsystems are operating within nominal thresholds."
                : "\n所有已接入子系统当前运行平稳，无高危异常。");
        }

        if (!focusTargets.isEmpty()) {
            sb.append(en ? "\n\nUse the 3D focus badges below to jump directly to flagged facilities or vehicles."
                : "\n\n可点击下方「3D 定位」徽章直接跳转至重点设施或载具坐标。");
        }
        return sb.toString();
    }

    // =========================================================================
    // 6. ContractBus Safe Invocation & Parsing Helpers
    // =========================================================================

    private void verifyNetworkAccess(CallerIdentity caller, String bridgeId, boolean writeAccess) {
        if (!notBlank(bridgeId) || ctx == null) {
            return;
        }
        String netId = bridgeId.trim();
        boolean allowed = notBlank(caller.sid)
            ? ctx.canAccessNetwork(caller.sid, netId, writeAccess)
            : ctx.canAccessNetworkByActor(caller.username, caller.op, caller.role, caller.guestOwner, netId, writeAccess);
        if (!allowed) {
            throw new SecurityException("无权" + (writeAccess ? "操作" : "访问") + "目标 AE 网络: " + netId);
        }
    }

    private static void attachIdentity(Map<String, Object> req, CallerIdentity caller) {
        if (req == null || caller == null) return;
        req.put("actor", caller.username);
        req.put("op", Boolean.valueOf(caller.op));
        req.put("role", caller.role);
        if (notBlank(caller.guestOwner)) {
            req.put("guestOwner", caller.guestOwner);
        }
    }

    private boolean isContractAvailable(String key) {
        return ctx != null && ctx.contracts() != null && ctx.contracts().isAvailable(key);
    }

    private Map<?, ?> callReadContract(String contractKey, Object payload, List<String> toolTrace) {
        if (!isContractAvailable(contractKey)) {
            return null;
        }
        try {
            ContractResult cr = ctx.contracts().call(contractKey, payload, READ_TIMEOUT_MS)
                .get(READ_TIMEOUT_MS + 500L, TimeUnit.MILLISECONDS);
            if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                toolTrace.add(contractKey + " -> ok");
                return (Map<?, ?>) cr.getData();
            }
            toolTrace.add(contractKey + " -> " + (cr != null ? cr.getErrorCode() : "empty"));
            return null;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            toolTrace.add(contractKey + " -> degraded");
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.ai] Contract {} degraded: {}", contractKey, t.getMessage());
            }
            return null;
        }
    }

    private static List<ParsedItemQty> parseItemQuantities(String rawMsg, long defaultQty) {
        List<ParsedItemQty> out = new ArrayList<ParsedItemQty>();
        if (!notBlank(rawMsg)) return out;

        // Pass 1: Look for explicit registry keys (minecraft:iron_ingot, item:mod:name@meta, etc.)
        Matcher m = ITEM_KEY_PATTERN.matcher(rawMsg);
        while (m.find() && out.size() < MAX_BATCH_ITEMS) {
            String key = m.group(1).trim();
            long qty = defaultQty;

            String after = rawMsg.substring(m.end());
            Matcher ma = COUNT_AFTER_KEY_PATTERN.matcher(after);
            if (ma.lookingAt()) {
                String numStr = ma.group(1) != null ? ma.group(1) : ma.group(2);
                if (numStr != null) {
                    qty = parsePositiveLong(numStr, defaultQty);
                }
            } else {
                String before = rawMsg.substring(0, m.start()).trim();
                Matcher mb = COUNT_BEFORE_PATTERN.matcher(before);
                if (mb.find()) {
                    qty = parsePositiveLong(mb.group(1), defaultQty);
                }
            }
            out.add(new ParsedItemQty(key, qty));
        }
        if (!out.isEmpty()) {
            return out;
        }

        // Pass 2: Fallback for plain item names without colons (e.g. "合成 16 个 铁锭" / "withdraw 32 diamond")
        String cleaned = stripKeywords(rawMsg,
            "帮我", "请", "从ae", "从 ae", "批量合成", "自动合成", "合成下单", "下单合成", "合成", "下单",
            "取货", "取出", "提取", "拿取", "发到背包", "放到背包", "给我",
            "autocraft", "craft", "withdraw", "extract", "order", "to inventory", "from ae", "please", "：", ":");
        if (cleaned.isEmpty()) return out;
        String[] parts = cleaned.split("[,，、;；]+");
        for (int i = 0; i < parts.length && out.size() < MAX_BATCH_ITEMS; i++) {
            String seg = parts[i].trim();
            if (seg.isEmpty()) continue;
            long qty = defaultQty;
            Matcher numFirst = Pattern.compile("^(\\d+)\\s*(?:个|pcs|items|x|×|\\*)?\\s+(.+)$",
                Pattern.CASE_INSENSITIVE).matcher(seg);
            Matcher numLast = Pattern.compile("^(.+?)\\s*(?:[xX*×]\\s*(\\d+)|(\\d+)\\s*(?:个|pcs|items)?)$",
                Pattern.CASE_INSENSITIVE).matcher(seg);
            String itemName = seg;
            if (numFirst.matches()) {
                qty = parsePositiveLong(numFirst.group(1), defaultQty);
                itemName = numFirst.group(2).trim();
            } else if (numLast.matches()) {
                itemName = numLast.group(1).trim();
                String n = numLast.group(2) != null ? numLast.group(2) : numLast.group(3);
                qty = parsePositiveLong(n, defaultQty);
            }
            if (!itemName.isEmpty()) {
                out.add(new ParsedItemQty(itemName, qty));
            }
        }
        return out;
    }

    private static String extractPlanTitle(String msg) {
        String cleaned = stripKeywords(msg,
            "帮我", "请", "创建计划", "新建计划", "添加计划", "制定计划", "新增计划", "加一个计划",
            "create plan", "add plan", "new plan", "make a plan", "：", ":");
        cleaned = cleaned.replaceAll("(?i)(?:优先级|priority)\\s*[=:]?\\s*(?:critical|high|normal|low|紧急|高|中|低)", "").trim();
        if (cleaned.isEmpty()) {
            return "GTNH 产线建设目标";
        }
        return truncate(cleaned, 100);
    }

    private static final Pattern TIER_GROUP_PATTERN = Pattern.compile(
        "(?<![A-Za-z0-9])(UIV|UHV|UV|ZPM|LuV|IV|EV|HV|MV|LV|AE2|POWER)(?![A-Za-z0-9])",
        Pattern.CASE_INSENSITIVE);

    private static String extractPlanGroup(String msg) {
        if (msg == null) return "General";
        Matcher tm = TIER_GROUP_PATTERN.matcher(msg);
        if (tm.find()) {
            String found = tm.group(1).toUpperCase(Locale.ROOT);
            if ("LUV".equals(found)) return "LuV";
            if ("POWER".equals(found)) return "Power";
            return found;
        }
        if (msg.contains("电力") || msg.contains("发电")) return "Power";
        if (msg.contains("存储") || msg.contains("样板")) return "AE2";
        return "General";
    }

    private static String extractPlanPriority(String msg) {
        String lower = msg != null ? msg.toLowerCase(Locale.ROOT) : "";
        if (containsAny(lower, "critical", "紧急", "最高")) return "critical";
        if (containsAny(lower, "low", "低优", "优先级低", "优先级 低", "稍后")) return "low";
        if (containsAny(lower, "high", "高优", "高优先级", "优先级高", "优先级 高", "重要")) return "high";
        return "normal";
    }

    private static String extractLookupTerm(String msg, String... noiseWords) {
        Matcher km = ITEM_KEY_PATTERN.matcher(msg);
        if (km.find()) {
            return km.group(1).trim();
        }
        return stripKeywords(msg, noiseWords);
    }

    private static String stripKeywords(String raw, String... words) {
        String s = raw != null ? raw : "";
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            if (w == null || w.isEmpty()) continue;
            s = s.replaceAll("(?i)" + Pattern.quote(w), " ");
        }
        return s.replaceAll("[?？!！\"'“”‘’]+", " ").replaceAll("\\s+", " ").trim();
    }

    private static void addFocusTarget(List<Map<String, Object>> targets, Set<String> seen,
        Object source, String label, String kind) {
        if (source == null || targets.size() >= MAX_FOCUS_TARGETS) return;
        Object xObj = readProp(source, "x");
        Object yObj = readProp(source, "y");
        Object zObj = readProp(source, "z");
        if (xObj == null || yObj == null || zObj == null) return;
        int dim = readInt(source, 0, "dim");
        int x = (int) Math.round(toDouble(xObj, 0.0D));
        int y = (int) Math.round(toDouble(yObj, 64.0D));
        int z = (int) Math.round(toDouble(zObj, 0.0D));
        Map<String, Object> ft = new LinkedHashMap<String, Object>();
        ft.put("dim", Integer.valueOf(dim));
        ft.put("x", Integer.valueOf(x));
        ft.put("y", Integer.valueOf(y));
        ft.put("z", Integer.valueOf(z));
        ft.put("label", notBlank(label) ? truncate(label.trim(), 64) : (kind + " @ " + x + "," + y + "," + z));
        addFocusTargetRaw(targets, seen, ft);
    }

    private static void addFocusTargetRaw(List<Map<String, Object>> targets, Set<String> seen, Map<String, Object> ft) {
        if (ft == null || targets.size() >= MAX_FOCUS_TARGETS) return;
        String key = ft.get("dim") + ":" + ft.get("x") + ":" + ft.get("y") + ":" + ft.get("z");
        if (seen.add(key)) {
            targets.add(ft);
        }
    }

    private static void mergeListStrings(List<String> dest, Object raw) {
        if (!(raw instanceof List)) return;
        List<?> list = (List<?>) raw;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item != null) dest.add(String.valueOf(item));
        }
    }

    @SuppressWarnings("unchecked")
    private static void mergeFocusTargets(List<Map<String, Object>> dest, Set<String> seen, Object raw) {
        if (!(raw instanceof List)) return;
        List<?> list = (List<?>) raw;
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item instanceof Map) {
                addFocusTargetRaw(dest, seen, new LinkedHashMap<String, Object>((Map<String, Object>) item));
            }
        }
    }

    private static Map<String, Object> execResult(boolean ok, String actionType, String resultMessage,
        Map<String, Object> details) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(ok));
        out.put("actionType", actionType != null ? actionType : "");
        out.put("resultMessage", resultMessage != null ? resultMessage : "");
        out.put("details", details != null ? details : Collections.<String, Object>emptyMap());
        return out;
    }

    private static String firstRowMessage(List<Map<String, Object>> rows) {
        for (int i = 0; i < rows.size(); i++) {
            Object msg = rows.get(i).get("message");
            if (msg != null && !String.valueOf(msg).trim().isEmpty()) {
                return String.valueOf(msg).trim();
            }
        }
        return "无详细错误信息";
    }

    // ---- Cross-Extension POJO/Map Safe Accessors (Zero Cross-Ext Imports) ----

    private static Object readProp(Object obj, String... keys) {
        if (obj == null || keys == null) return null;
        if (obj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) obj;
            for (int i = 0; i < keys.length; i++) {
                Object v = m.get(keys[i]);
                if (v != null) return v;
            }
            return null;
        }
        Class<?> cls = obj.getClass();
        for (int i = 0; i < keys.length; i++) {
            try {
                Field f = cls.getField(keys[i]);
                Object v = f.get(obj);
                if (v != null) return v;
            } catch (Exception ignored) {
                // try next key
            }
        }
        return null;
    }

    private static String readStr(Object obj, String def, String... keys) {
        Object v = readProp(obj, keys);
        return v != null ? String.valueOf(v) : (def != null ? def : "");
    }

    private static int readInt(Object obj, int def, String... keys) {
        Object v = readProp(obj, keys);
        return (int) Math.round(toDouble(v, def));
    }

    private static long readLong(Object obj, long def, String... keys) {
        Object v = readProp(obj, keys);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static double readDouble(Object obj, double def, String... keys) {
        return toDouble(readProp(obj, keys), def);
    }

    private static boolean readBool(Object obj, boolean def, String... keys) {
        Object v = readProp(obj, keys);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase(Locale.ROOT);
            if ("true".equals(s)) return true;
            if ("false".equals(s)) return false;
        }
        return def;
    }

    private static List<?> readList(Object obj, String key) {
        Object v = readProp(obj, key);
        return v instanceof List ? (List<?>) v : Collections.emptyList();
    }

    private static List<?> firstNonEmptyList(Object obj, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            List<?> l = readList(obj, keys[i]);
            if (!l.isEmpty()) return l;
        }
        return Collections.emptyList();
    }

    private static Map<?, ?> asMap(Object obj) {
        return obj instanceof Map ? (Map<?, ?>) obj : Collections.emptyMap();
    }

    private static double toDouble(Object v, double def) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
        }
        if (v instanceof String) {
            try {
                double d = Double.parseDouble(((String) v).trim());
                return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
            } catch (NumberFormatException ignored) {
                return def;
            }
        }
        return def;
    }

    private static long parsePositiveLong(String s, long def) {
        if (s == null) return def;
        try {
            long v = Long.parseLong(s.trim());
            return v > 0L ? v : def;
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static boolean containsAny(String haystack, String... needles) {
        if (haystack == null) return false;
        for (int i = 0; i < needles.length; i++) {
            if (haystack.contains(needles[i])) return true;
        }
        return false;
    }

    private static boolean isEnglish(String lang) {
        return lang != null && lang.trim().toLowerCase(Locale.ROOT).startsWith("en");
    }

    private static double round1(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return 0.0D;
        return Math.round(v * 10.0D) / 10.0D;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
