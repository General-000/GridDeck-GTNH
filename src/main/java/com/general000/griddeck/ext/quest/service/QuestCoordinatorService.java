package com.general000.griddeck.ext.quest.service;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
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
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import com.general000.griddeck.core.router.ErrorCodes;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.util.AtomicJsonStore;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.general000.griddeck.ext.quest.bridge.QuestBridge;
import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestGraphNode;
import com.general000.griddeck.ext.quest.model.QuestItemRequirement;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestRewardDto;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;
import com.general000.griddeck.ext.quest.model.QuestTaskDto;

/**
 * Core business service for {@code ext.quest} (BetterQuesting integration):
 * <ul>
 *   <li>Per-(player, questId) virtual escrow mutex preventing concurrent double-submits/double-claims.</li>
 *   <li>AE stock enrichment via {@code ae.storage.query.v1} (zero cross-extension Java imports).</li>
 *   <li>Detect-only completion without extraction, consume submission with atomic remainder refund via
 *       {@code ae.storage.transfer.v1}, and topological prerequisite chain submission (max 16 quests).</li>
 *   <li>Reward claim-to-AE with mandatory {@code simulate_inject} space pre-check before modulating.</li>
 * </ul>
 */
public final class QuestCoordinatorService {

    public static final String CONTRACT_AE_QUERY = "ae.storage.query.v1";
    public static final String CONTRACT_AE_TRANSFER = "ae.storage.transfer.v1";
    public static final int MAX_CHAIN_QUESTS = 16;
    public static final int MAX_CLAIM_ALL_QUESTS = 64;
    public static final int DEFAULT_SEARCH_LIMIT = 50;
    public static final int MAX_SEARCH_LIMIT = 200;
    public static final int ESCROW_LOCK_STRIPES = 256;

    private static final int LAMBDA_PENDING = 0;
    private static final int LAMBDA_STARTED = 1;
    private static final int LAMBDA_TIMED_OUT = 2;

    private static final long DEFAULT_MAIN_THREAD_TIMEOUT_MS = 5_000L;
    private static final long CONTRACT_TIMEOUT_MS = 4500L;
    private static final int MAX_RETAINED_OPERATIONS = 256;

    private static final String OP_STATUS_IN_FLIGHT = "IN_FLIGHT";
    private static final String OP_STATUS_UNCERTAIN = "UNCERTAIN";
    private static final String OP_STATUS_COMPLETED = "COMPLETED";
    private static final String OP_STATUS_FAILED = "FAILED";

    private static final Gson OP_GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Type OP_MAP_TYPE = new TypeToken<LinkedHashMap<String, OperationRecord>>() {}.getType();

    private final GridDeckContext ctx;
    private final QuestBridge bridge;
    private final long mainThreadTimeoutMs;
    private final ReentrantLock[] escrowLockPool = new ReentrantLock[ESCROW_LOCK_STRIPES];
    private final Object opLedgerLock = new Object();
    private final LinkedHashMap<String, OperationRecord> operationLedger =
        new LinkedHashMap<String, OperationRecord>();
    private final File opJournalFile;

    private static final class OperationRecord {
        String operationId;
        String actor;
        String action;
        String questId;
        String paramsSignature;
        String status;
        long createdAt;
        long updatedAt;
        String settlementNote;
        Map<String, Object> response;
        Map<String, Object> refundSummary;
        List<Map<String, Object>> itemAccounting;
        Set<String> settledTaskKeys;
    }

    private static final class EscrowSettlement {
        final boolean alreadySettled;
        final RefundSummary refundSummary;
        final List<Map<String, Object>> refundedEntries;
        final List<Map<String, Object>> itemAccounting;
        final long totalPendingShortfall;
        final boolean anyUncertain;

        EscrowSettlement(boolean alreadySettled, RefundSummary refundSummary,
            List<Map<String, Object>> refundedEntries, List<Map<String, Object>> itemAccounting,
            long totalPendingShortfall, boolean anyUncertain) {
            this.alreadySettled = alreadySettled;
            this.refundSummary = refundSummary;
            this.refundedEntries = refundedEntries;
            this.itemAccounting = itemAccounting;
            this.totalPendingShortfall = totalPendingShortfall;
            this.anyUncertain = anyUncertain;
        }

        static EscrowSettlement duplicateSkip() {
            return new EscrowSettlement(true,
                new RefundSummary(0, true, false, 0L, 0L, 0L, ""),
                Collections.<Map<String, Object>>emptyList(),
                Collections.<Map<String, Object>>emptyList(),
                0L, false);
        }

        boolean hasUnresolvedShortfall() {
            return anyUncertain || totalPendingShortfall > 0L
                || (refundSummary != null && (refundSummary.anyUncertain || refundSummary.totalRemaining > 0L));
        }
    }

    private static final class RefundSummary {
        final int attemptedCount;
        final boolean allConfirmedFull;
        final boolean anyUncertain;
        final long totalRequested;
        final long totalRefunded;
        final long totalRemaining;
        final String breakdownText;

        RefundSummary(int attemptedCount, boolean allConfirmedFull, boolean anyUncertain, long totalRequested,
            long totalRefunded, long totalRemaining, String breakdownText) {
            this.attemptedCount = attemptedCount;
            this.allConfirmedFull = allConfirmedFull;
            this.anyUncertain = anyUncertain;
            this.totalRequested = totalRequested;
            this.totalRefunded = totalRefunded;
            this.totalRemaining = totalRemaining;
            this.breakdownText = breakdownText != null ? breakdownText : "";
        }

        String formatChineseClause() {
            if (attemptedCount <= 0) {
                return "未扣料";
            }
            if (anyUncertain) {
                return "退款结果待核对（" + breakdownText + "），请勿重复补退";
            }
            if (allConfirmedFull) {
                return "已全额退回已提取物品";
            }
            return "部分退回未完成（" + breakdownText + "）";
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("attemptedCount", Integer.valueOf(attemptedCount));
            m.put("allRefunded", Boolean.valueOf(attemptedCount > 0 && allConfirmedFull && !anyUncertain));
            m.put("anyUncertain", Boolean.valueOf(anyUncertain));
            m.put("totalRequested", Long.valueOf(totalRequested));
            m.put("totalRefunded", Long.valueOf(totalRefunded));
            m.put("totalRemaining", Long.valueOf(totalRemaining));
            return m;
        }
    }

    private static final class CallerIdentity {
        final String actor;
        final boolean op;
        final String role;
        final String guestOwner;

        CallerIdentity(String actor, boolean op, String role, String guestOwner) {
            this.actor = actor != null ? actor.trim() : "";
            this.op = op;
            this.role = !isBlank(role) ? role.trim() : (op ? "OP" : "OWNER");
            this.guestOwner = guestOwner != null ? guestOwner.trim() : "";
        }
    }

    private static final class GuardedOutcome<T> {
        final boolean timedOutBeforeStart;
        final boolean timedOutAfterStart;
        final T value;
        final Throwable error;
        final CompletableFuture<T> future;

        GuardedOutcome(boolean timedOutBeforeStart, boolean timedOutAfterStart, T value, Throwable error,
            CompletableFuture<T> future) {
            this.timedOutBeforeStart = timedOutBeforeStart;
            this.timedOutAfterStart = timedOutAfterStart;
            this.value = value;
            this.error = error;
            this.future = future;
        }
    }

    private static final class AeStockInfo {
        final boolean available;
        final boolean found;
        final long count;
        final boolean craftable;
        final String effectiveKey;

        AeStockInfo(boolean available, boolean found, long count, boolean craftable, String effectiveKey) {
            this.available = available;
            this.found = found;
            this.count = count;
            this.craftable = craftable;
            this.effectiveKey = effectiveKey;
        }
    }

    private static final class AeTransferOutcome {
        final boolean ok;
        final boolean timedOutBeforeStart;
        final boolean uncertain;
        final long transferred;
        final long remaining;
        final String nbtBase64;
        final String message;
        final CompletableFuture<ContractResult> settlementFuture;

        AeTransferOutcome(boolean ok, boolean timedOutBeforeStart, boolean uncertain, long transferred, long remaining,
            String nbtBase64, String message, CompletableFuture<ContractResult> settlementFuture) {
            this.ok = ok;
            this.timedOutBeforeStart = timedOutBeforeStart;
            this.uncertain = uncertain;
            this.transferred = transferred;
            this.remaining = remaining;
            this.nbtBase64 = nbtBase64;
            this.message = message;
            this.settlementFuture = settlementFuture;
        }
    }

    private static final class EscrowEntry {
        final int reqIndex;
        final String stackType;
        final String key;
        final String displayName;
        final long extractedCount;
        final String nbtBase64;

        EscrowEntry(int reqIndex, String stackType, String key, String displayName, long extractedCount,
            String nbtBase64) {
            this.reqIndex = reqIndex;
            this.stackType = stackType;
            this.key = key;
            this.displayName = displayName;
            this.extractedCount = extractedCount;
            this.nbtBase64 = nbtBase64;
        }
    }

    private static final class InjectedRewardEntry {
        final String key;
        final String iconKey;
        final String displayName;
        final long count;
        final String nbtBase64;

        InjectedRewardEntry(String key, String iconKey, String displayName, long count, String nbtBase64) {
            this.key = key;
            this.iconKey = iconKey;
            this.displayName = displayName;
            this.count = count;
            this.nbtBase64 = nbtBase64;
        }
    }

    public QuestCoordinatorService(GridDeckContext ctx, QuestBridge bridge) {
        this(ctx, bridge, DEFAULT_MAIN_THREAD_TIMEOUT_MS);
    }

    public QuestCoordinatorService(GridDeckContext ctx, QuestBridge bridge, long mainThreadTimeoutMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.mainThreadTimeoutMs = Math.max(50L, mainThreadTimeoutMs);
        for (int i = 0; i < ESCROW_LOCK_STRIPES; i++) {
            this.escrowLockPool[i] = new ReentrantLock();
        }
        File dataDir = ctx != null ? ctx.dataDir() : null;
        this.opJournalFile = dataDir != null ? new File(dataDir, "quest-operations.json") : null;
        loadPersistedOperations();
    }

    private void loadPersistedOperations() {
        if (opJournalFile == null) {
            return;
        }
        Map<String, OperationRecord> loaded = AtomicJsonStore.readJsonWithFallback(opJournalFile, OP_MAP_TYPE, OP_GSON);
        if (loaded == null || loaded.isEmpty()) {
            return;
        }
        boolean mutated = false;
        synchronized (opLedgerLock) {
            for (Map.Entry<String, OperationRecord> e : loaded.entrySet()) {
                OperationRecord rec = e.getValue();
                if (rec == null || isBlank(rec.operationId)) {
                    continue;
                }
                if (OP_STATUS_IN_FLIGHT.equals(rec.status)) {
                    // Server stopped/crashed before outcome persisted -> preserve as UNCERTAIN for reconciliation (W3)
                    rec.status = OP_STATUS_UNCERTAIN;
                    rec.updatedAt = System.currentTimeMillis();
                    rec.settlementNote = "服务端重启前写入未完成落账，结果待核对";
                    mutated = true;
                }
                operationLedger.put(rec.operationId, rec);
            }
            if (mutated) {
                try {
                    persistOperationsLocked();
                } catch (IOException ex) {
                    if (ctx != null && ctx.logger() != null) {
                        ctx.logger().warn("[ext.quest] Failed to persist recovered UNCERTAIN operations", ex);
                    }
                }
            }
        }
    }

    private void persistOperationsLocked() throws IOException {
        if (opJournalFile == null) {
            return;
        }
        trimOperationLedgerLocked();
        AtomicJsonStore.writeJsonAtomic(opJournalFile, operationLedger, OP_GSON, true);
    }

    private void trimOperationLedgerLocked() {
        if (operationLedger.size() <= MAX_RETAINED_OPERATIONS) {
            return;
        }
        Iterator<Map.Entry<String, OperationRecord>> it = operationLedger.entrySet().iterator();
        while (operationLedger.size() > MAX_RETAINED_OPERATIONS && it.hasNext()) {
            OperationRecord rec = it.next().getValue();
            if (rec != null && (OP_STATUS_COMPLETED.equals(rec.status) || OP_STATUS_FAILED.equals(rec.status))) {
                it.remove();
            }
        }
    }

    public Map<String, Object> getOperationStatus(String operationId, String actor, boolean isOp) {
        if (isBlank(operationId)) {
            throw new IllegalArgumentException("缺少 operationId");
        }
        String cleanId = operationId.trim();
        String effActor = normalizePlayer(actor);
        synchronized (opLedgerLock) {
            OperationRecord rec = operationLedger.get(cleanId);
            if (rec == null) {
                return errorMap("not_found", "未找到指定操作记录: " + cleanId);
            }
            if (!isOp && (effActor.isEmpty() || !effActor.equalsIgnoreCase(rec.actor))) {
                throw new SecurityException("无权查询他人的任务操作记录");
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("operationId", rec.operationId);
            out.put("action", rec.action);
            out.put("questId", rec.questId);
            out.put("status", rec.status);
            out.put("uncertain", Boolean.valueOf(OP_STATUS_UNCERTAIN.equals(rec.status)));
            out.put("createdAt", Long.valueOf(rec.createdAt));
            out.put("updatedAt", Long.valueOf(rec.updatedAt));
            if (!isBlank(rec.settlementNote)) {
                out.put("settlementNote", rec.settlementNote);
            }
            if (rec.refundSummary != null) {
                out.put("refundSummary", new LinkedHashMap<String, Object>(rec.refundSummary));
            }
            if (rec.itemAccounting != null) {
                out.put("itemAccounting", new ArrayList<Map<String, Object>>(rec.itemAccounting));
            }
            if (rec.response != null) {
                out.put("result", new LinkedHashMap<String, Object>(rec.response));
            }
            return out;
        }
    }

    public boolean isSamePartyMember(String playerA, String playerB) {
        if (isBlank(playerA) || isBlank(playerB)) {
            return false;
        }
        if (playerA.trim().equalsIgnoreCase(playerB.trim())) {
            return true;
        }
        if (!isBridgeAvailable()) {
            return false;
        }
        try {
            Boolean same = ctx.runOnMainThread(
                () -> Boolean.valueOf(bridge.areSamePartyOnMainThread(playerA.trim(), playerB.trim())))
                .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(same);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return false;
        }
    }

    public boolean isBridgeAvailable() {
        return bridge != null && bridge.isAvailable();
    }

    public Map<String, Object> listLines(String player) throws Exception {
        long t0 = System.nanoTime();
        String effPlayer = normalizePlayer(player);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (!isBridgeAvailable()) {
            out.put("available", Boolean.FALSE);
            out.put("reason", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
            out.put("player", effPlayer);
            out.put("totalLines", Integer.valueOf(0));
            out.put("lines", Collections.emptyList());
            return out;
        }

        List<QuestLineSummary> lines = ctx.runOnMainThread(() -> bridge.listQuestLinesOnMainThread(effPlayer))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        if (lines == null) {
            lines = Collections.emptyList();
        }
        ctx.recordStageTiming("snapshot", "quest.lines", System.nanoTime() - t0);
        ctx.recordCacheCount("quest_lines", lines.size());

        out.put("available", Boolean.TRUE);
        out.put("player", effPlayer);
        out.put("totalLines", Integer.valueOf(lines.size()));
        out.put("lines", lines);
        return out;
    }

    public Map<String, Object> getLineGraph(String lineId, String player) throws Exception {
        if (isBlank(lineId)) {
            throw new IllegalArgumentException("缺少 lineId");
        }
        long t0 = System.nanoTime();
        String effPlayer = normalizePlayer(player);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (!isBridgeAvailable()) {
            out.put("available", Boolean.FALSE);
            out.put("reason", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
            out.put("lineId", lineId.trim());
            out.put("name", "");
            out.put("description", "");
            out.put("completedCount", Integer.valueOf(0));
            out.put("totalCount", Integer.valueOf(0));
            out.put("unclaimedCount", Integer.valueOf(0));
            out.put("nodes", Collections.emptyList());
            out.put("edges", Collections.emptyList());
            return out;
        }

        QuestGraphData graph = ctx.runOnMainThread(
            () -> bridge.getQuestLineGraphOnMainThread(lineId.trim(), effPlayer))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        if (graph == null) {
            throw new IllegalArgumentException("未找到指定的任务线: " + lineId.trim());
        }
        ctx.recordStageTiming("snapshot", "quest.graph", System.nanoTime() - t0);
        ctx.recordCacheCount("quest_graph_nodes", graph.nodes.size());

        out.put("available", Boolean.TRUE);
        out.put("lineId", graph.lineId);
        out.put("name", graph.name);
        out.put("enName", graph.enName != null ? graph.enName : "");
        out.put("colorCode", graph.colorCode != null ? graph.colorCode : "");
        out.put("description", graph.description != null ? graph.description : "");
        out.put("richDescription", graph.richDescription != null ? graph.richDescription : "");
        out.put("completedCount", Integer.valueOf(graph.completedCount));
        out.put("totalCount", Integer.valueOf(graph.totalCount));
        out.put("unclaimedCount", Integer.valueOf(graph.unclaimedCount));
        out.put("nodes", graph.nodes);
        out.put("edges", graph.edges);
        return out;
    }

    public Map<String, Object> getQuestDetail(String questId, String bridgeId, String player) throws Exception {
        return getQuestDetail(questId, bridgeId, player, player, false, "OWNER", "");
    }

    public Map<String, Object> getQuestDetail(String questId, String bridgeId, String player,
        String actor, boolean isOp, String role, String guestOwner) throws Exception {
        if (isBlank(questId)) {
            throw new IllegalArgumentException("缺少 questId");
        }
        long t0 = System.nanoTime();
        String effPlayer = normalizePlayer(player);
        CallerIdentity caller = new CallerIdentity(!isBlank(actor) ? actor : effPlayer, isOp, role, guestOwner);
        if (!isBridgeAvailable()) {
            Map<String, Object> unavail = new LinkedHashMap<String, Object>();
            unavail.put("available", Boolean.FALSE);
            unavail.put("aeAvailable", Boolean.FALSE);
            unavail.put("questId", questId.trim());
            unavail.put("reason", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
            return unavail;
        }

        QuestDetail detail = ctx.runOnMainThread(
            () -> bridge.getQuestDetailOnMainThread(questId.trim(), effPlayer))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        if (detail == null) {
            throw new IllegalArgumentException("未找到指定任务: " + questId.trim());
        }

        boolean aeQueryAvail = ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_AE_QUERY);
        Map<String, AeStockInfo> stockCache = new HashMap<String, AeStockInfo>();

        if (detail.tasks != null) {
            for (QuestTaskDto task : detail.tasks) {
                if (task == null || task.items == null) continue;
                boolean isItemOrFluid = QuestTaskDto.TYPE_RETRIEVAL.equals(task.type)
                    || QuestTaskDto.TYPE_FLUID.equals(task.type);
                if (!isItemOrFluid) continue;
                for (QuestItemRequirement req : task.items) {
                    if (req == null) continue;
                    req.remaining = Math.max(0L, req.required - req.progress);
                    if (aeQueryAvail && !isBlank(req.key)) {
                        String cacheKey = req.key + "|" + (task.ignoreNbt ? "1" : "0");
                        AeStockInfo info = stockCache.get(cacheKey);
                        if (info == null) {
                            info = queryAeStock(bridgeId, req.key, req.iconKey, task.ignoreNbt, caller);
                            stockCache.put(cacheKey, info);
                        }
                        req.aeStock = info.count;
                        req.craftableInAe = info.craftable;
                    } else {
                        req.aeStock = 0L;
                        req.craftableInAe = false;
                    }
                    long neededForCheck = task.consume ? req.remaining : req.required;
                    req.enoughInAe = task.completed || req.remaining <= 0L
                        || (aeQueryAvail && req.aeStock >= neededForCheck);
                }
            }
        }

        ctx.recordStageTiming("snapshot", "quest.detail", System.nanoTime() - t0);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.TRUE);
        out.put("aeAvailable", Boolean.valueOf(aeQueryAvail));
        out.put("bridgeId", bridgeId != null ? bridgeId.trim() : "");
        out.put("player", effPlayer);
        out.put("questId", detail.questId);
        out.put("name", detail.name);
        out.put("enName", detail.enName != null ? detail.enName : "");
        out.put("colorCode", detail.colorCode != null ? detail.colorCode : "");
        out.put("description", detail.description != null ? detail.description : "");
        out.put("richDescription", detail.richDescription != null ? detail.richDescription : "");
        out.put("lineId", detail.lineId != null ? detail.lineId : "");
        out.put("lineName", detail.lineName != null ? detail.lineName : "");
        out.put("isMain", Boolean.valueOf(detail.isMain));
        out.put("iconKey", detail.iconKey != null ? detail.iconKey : "");
        out.put("state", detail.state);
        out.put("taskLogic", detail.taskLogic != null ? detail.taskLogic : "AND");
        out.put("questLogic", detail.questLogic != null ? detail.questLogic : "AND");
        out.put("repeatable", Boolean.valueOf(detail.repeatable));
        out.put("canSubmit", Boolean.valueOf(detail.canSubmit));
        out.put("canClaimToAe", Boolean.valueOf(detail.canClaimToAe));
        out.put("claimBlockReason", detail.claimBlockReason != null ? detail.claimBlockReason : "");
        out.put("partyName", detail.partyName != null ? detail.partyName : "");
        out.put("partyMembers", detail.partyMembers != null ? detail.partyMembers : Collections.emptyList());
        out.put("prereqs", detail.prereqs);
        out.put("prereqDetails", detail.prereqDetails);
        out.put("dependents", detail.dependents != null ? detail.dependents : Collections.emptyList());
        out.put("tasks", detail.tasks);
        out.put("rewards", detail.rewards);
        return out;
    }

    /**
     * Searches quests across all chapters matching Chinese name, English name, quest ID, chapter name,
     * and task requirement item/fluid names (case-insensitive multi-token AND match).
     */
    public Map<String, Object> searchQuests(String query, String stateFilter, boolean mainOnly, int limit,
        String player) throws Exception {
        long t0 = System.nanoTime();
        String cleanQuery = query != null ? query.trim() : "";
        String cleanState = stateFilter != null ? stateFilter.trim() : "";
        String effPlayer = normalizePlayer(player);
        int effLimit = limit <= 0 ? DEFAULT_SEARCH_LIMIT : Math.min(limit, MAX_SEARCH_LIMIT);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        if (!isBridgeAvailable()) {
            out.put("available", Boolean.FALSE);
            out.put("reason", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
            out.put("query", cleanQuery);
            out.put("totalMatched", Integer.valueOf(0));
            out.put("results", Collections.emptyList());
            return out;
        }

        List<QuestSearchHit> hits = ctx.runOnMainThread(
            () -> bridge.searchQuestsOnMainThread(cleanQuery, cleanState, mainOnly, effLimit, effPlayer))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        if (hits == null) {
            hits = Collections.emptyList();
        }
        int totalMatched = hits.size();
        List<QuestSearchHit> limited = hits.size() > effLimit
            ? new ArrayList<QuestSearchHit>(hits.subList(0, effLimit))
            : hits;

        ctx.recordStageTiming("snapshot", "quest.search", System.nanoTime() - t0);

        out.put("available", Boolean.TRUE);
        out.put("player", effPlayer);
        out.put("query", cleanQuery);
        out.put("state", cleanState);
        out.put("mainOnly", Boolean.valueOf(mainOnly));
        out.put("totalMatched", Integer.valueOf(totalMatched));
        out.put("results", limited);
        return out;
    }

    /**
     * Submits a quest task (or all incomplete submittable tasks when {@code taskIndex < 0}),
     * optionally resolving and submitting incomplete prerequisites in topological order (max 16).
     */
    public Map<String, Object> submitQuestTask(String questId, int taskIndex, String bridgeId, boolean chainPrereqs,
        String player, boolean isGuest) throws Exception {
        return submitQuestTask(questId, taskIndex, bridgeId, chainPrereqs, player, isGuest, false,
            isGuest ? "GUEST" : "OWNER", "", null);
    }

    public Map<String, Object> submitQuestTask(String questId, int taskIndex, String bridgeId, boolean chainPrereqs,
        String player, boolean isGuest, boolean isOp, String role, String guestOwner) throws Exception {
        return submitQuestTask(questId, taskIndex, bridgeId, chainPrereqs, player, isGuest, isOp, role, guestOwner,
            null);
    }

    public Map<String, Object> submitQuestTask(String questId, int taskIndex, String bridgeId, boolean chainPrereqs,
        String player, boolean isGuest, boolean isOp, String role, String guestOwner, String operationId)
        throws Exception {
        if (isGuest || isGuestPlayer(player)) {
            throw new SecurityException("访客只读会话不允许提交任务");
        }
        if (isBlank(questId)) {
            throw new IllegalArgumentException("缺少 questId");
        }
        String effPlayer = normalizePlayer(player);
        if (effPlayer.isEmpty()) {
            throw new IllegalArgumentException("缺少玩家名");
        }
        if (!isBridgeAvailable()) {
            return errorMap("extension_unavailable", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
        }

        CallerIdentity caller = new CallerIdentity(effPlayer, isOp, role, guestOwner);
        String targetQuestId = questId.trim();
        String cleanBridge = bridgeId != null ? bridgeId.trim() : "";
        boolean explicitOpId = !isBlank(operationId);
        String effOpId = explicitOpId ? operationId.trim() : ("qsub-" + UUID.randomUUID().toString());
        String paramsSig = "submit|" + targetQuestId + "|" + taskIndex + "|" + cleanBridge + "|" + chainPrereqs;

        OperationRecord opRec;
        synchronized (opLedgerLock) {
            if (explicitOpId) {
                OperationRecord existing = operationLedger.get(effOpId);
                if (existing != null) {
                    if (!isOp && !existing.actor.equalsIgnoreCase(effPlayer)) {
                        throw new SecurityException("无权复用他人的操作 ID: " + effOpId);
                    }
                    if (!paramsSig.equals(existing.paramsSignature)) {
                        Map<String, Object> conflict = errorMap("operation_conflict",
                            "操作 ID 已被不同参数占用，请勿跨任务或改参复用 operationId");
                        conflict.put("operationId", effOpId);
                        return conflict;
                    }
                    if ((OP_STATUS_COMPLETED.equals(existing.status) || OP_STATUS_FAILED.equals(existing.status))
                        && existing.response != null) {
                        Map<String, Object> replay = new LinkedHashMap<String, Object>(existing.response);
                        replay.put("operationId", effOpId);
                        replay.put("replayed", Boolean.TRUE);
                        return replay;
                    }
                    Map<String, Object> pending = errorMap(
                        OP_STATUS_UNCERTAIN.equals(existing.status) ? "operation_uncertain" : "operation_in_flight",
                        OP_STATUS_UNCERTAIN.equals(existing.status)
                            ? "该操作已进入执行但上次等待超时，结果待核对，已阻止重复扣料"
                            : "该操作正在执行中，请勿重复点击");
                    pending.put("operationId", effOpId);
                    pending.put("uncertain", Boolean.valueOf(OP_STATUS_UNCERTAIN.equals(existing.status)));
                    pending.put("operationStatus", existing.status);
                    if (!isBlank(existing.settlementNote)) {
                        pending.put("settlementNote", existing.settlementNote);
                    }
                    return pending;
                }
            }
            // Block conflicting duplicate click while an earlier submit for the same player+quest is IN_FLIGHT/UNCERTAIN
            for (OperationRecord other : operationLedger.values()) {
                if (other == null || !"submit".equals(other.action)) continue;
                if (!targetQuestId.equals(other.questId) || !effPlayer.equalsIgnoreCase(other.actor)) continue;
                if (OP_STATUS_IN_FLIGHT.equals(other.status) || OP_STATUS_UNCERTAIN.equals(other.status)) {
                    Map<String, Object> blocked = errorMap(
                        OP_STATUS_UNCERTAIN.equals(other.status) ? "operation_uncertain" : "busy",
                        OP_STATUS_UNCERTAIN.equals(other.status)
                            ? ("该任务存在结果待核对的操作 (" + other.operationId + ")，核对完成前已阻止重复扣料")
                            : ("该任务已有操作 (" + other.operationId + ") 正在执行，请勿重复点击"));
                    blocked.put("operationId", other.operationId);
                    blocked.put("uncertain", Boolean.valueOf(OP_STATUS_UNCERTAIN.equals(other.status)));
                    blocked.put("operationStatus", other.status);
                    if (!isBlank(other.settlementNote)) {
                        blocked.put("settlementNote", other.settlementNote);
                    }
                    return blocked;
                }
            }

            opRec = new OperationRecord();
            opRec.operationId = effOpId;
            opRec.actor = effPlayer;
            opRec.action = "submit";
            opRec.questId = targetQuestId;
            opRec.paramsSignature = paramsSig;
            opRec.status = OP_STATUS_IN_FLIGHT;
            opRec.createdAt = System.currentTimeMillis();
            opRec.updatedAt = opRec.createdAt;
            operationLedger.put(effOpId, opRec);
            try {
                persistOperationsLocked();
            } catch (IOException ioe) {
                operationLedger.remove(effOpId);
                if (ctx != null && ctx.logger() != null) {
                    ctx.logger().error("[ext.quest] Refusing quest submit because operation journal write failed", ioe);
                }
                return errorMap("journal_unavailable", "任务操作日志落盘失败，已拒绝启动扣料");
            }
        }

        boolean finalized = false;
        try {
            QuestDetail targetDetail = fetchQuestDetail(targetQuestId, effPlayer);
            if (targetDetail == null) {
                Map<String, Object> nf = errorMap("not_found", "未找到指定任务: " + targetQuestId);
                nf.put("operationId", effOpId);
                finalizeOperation(opRec, OP_STATUS_FAILED, nf, null);
                finalized = true;
                return nf;
            }
            if (isCompletedState(targetDetail.state)) {
                Map<String, Object> done = errorMap("already_completed", "该任务已完成，无需重复提交");
                done.put("state", targetDetail.state);
                done.put("operationId", effOpId);
                finalizeOperation(opRec, OP_STATUS_FAILED, done, null);
                finalized = true;
                return done;
            }

            List<String> executionOrder;
            if (chainPrereqs) {
                executionOrder = resolveTopologicalChain(targetQuestId, effPlayer);
                if (executionOrder == null) {
                    Map<String, Object> lim = errorMap("chain_limit_exceeded",
                        "链式前置未完成任务超过单次安全上限 (" + MAX_CHAIN_QUESTS + ")，请先分步完成前置章节");
                    lim.put("operationId", effOpId);
                    finalizeOperation(opRec, OP_STATUS_FAILED, lim, null);
                    finalized = true;
                    return lim;
                }
            } else {
                executionOrder = Collections.singletonList(targetQuestId);
            }

            List<ReentrantLock> acquired = tryAcquireEscrowLocks(executionOrder);
            if (acquired == null) {
                Map<String, Object> busy = errorMap("busy", "该任务（或前置任务）正在执行提交/领奖，请勿并发重复操作");
                busy.put("operationId", effOpId);
                finalizeOperation(opRec, OP_STATUS_FAILED, busy, null);
                finalized = true;
                return busy;
            }

            List<String> completedQuests = new ArrayList<String>();
            List<Map<String, Object>> submittedTasks = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> refundedAll = new ArrayList<Map<String, Object>>();
            List<Map<String, Object>> itemAccountingAll = new ArrayList<Map<String, Object>>();
            Map<String, Object> lastRefundSummaryMap = null;

            try {
                String latestTargetState = targetDetail.state;

                for (int qi = 0; qi < executionOrder.size(); qi++) {
                    String currentQuestId = executionOrder.get(qi);
                    boolean isFinalTarget = currentQuestId.equals(targetQuestId);
                    int requestedTaskIdx = isFinalTarget ? taskIndex : -1;

                    QuestDetail current = fetchQuestDetail(currentQuestId, effPlayer);
                    if (current == null) {
                        Map<String, Object> res = failSubmit("not_found", "未找到任务: " + currentQuestId,
                            latestTargetState, completedQuests, submittedTasks, refundedAll, null);
                        res.put("operationId", effOpId);
                        finalizeOperation(opRec, OP_STATUS_FAILED, res, null);
                        finalized = true;
                        return res;
                    }
                    if (isCompletedState(current.state)) {
                        if (isFinalTarget) latestTargetState = current.state;
                        continue;
                    }
                    if (QuestGraphNode.STATE_LOCKED.equals(current.state)) {
                        Map<String, Object> res = failSubmit("quest_locked",
                            "任务「" + current.name + "」尚未解锁，请先完成其前置条件",
                            latestTargetState, completedQuests, submittedTasks, refundedAll, null);
                        res.put("operationId", effOpId);
                        finalizeOperation(opRec, OP_STATUS_FAILED, res, null);
                        finalized = true;
                        return res;
                    }

                    List<QuestTaskDto> targetTasks = selectTasksToSubmit(current, requestedTaskIdx);
                    if (targetTasks == null) {
                        Map<String, Object> res = failSubmit("invalid_task", "指定的任务子项索引无效: " + requestedTaskIdx,
                            latestTargetState, completedQuests, submittedTasks, refundedAll, null);
                        res.put("operationId", effOpId);
                        finalizeOperation(opRec, OP_STATUS_FAILED, res, null);
                        finalized = true;
                        return res;
                    }
                    if (targetTasks.isEmpty()) {
                        Map<String, Object> res = failSubmit("unsupported_task",
                            "任务「" + current.name + "」没有可通过网页提交的未完成子项",
                            latestTargetState, completedQuests, submittedTasks, refundedAll, null);
                        res.put("operationId", effOpId);
                        finalizeOperation(opRec, OP_STATUS_FAILED, res, null);
                        finalized = true;
                        return res;
                    }

                    for (QuestTaskDto task : targetTasks) {
                        if (task.completed) continue;
                        Map<String, Object> taskOutcome = executeSingleTaskSubmit(
                            currentQuestId, current.name, task, bridgeId, effPlayer, caller, submittedTasks,
                            refundedAll, opRec);
                        if (taskOutcome.get("itemAccounting") instanceof List) {
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> taskAcc = (List<Map<String, Object>>) taskOutcome.get("itemAccounting");
                            itemAccountingAll.addAll(taskAcc);
                        }
                        if (taskOutcome.get("refundSummary") instanceof Map) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> rMap = (Map<String, Object>) taskOutcome.get("refundSummary");
                            lastRefundSummaryMap = rMap;
                        }
                        if (!Boolean.TRUE.equals(taskOutcome.get("ok"))) {
                            String code = String.valueOf(taskOutcome.get("code"));
                            String msg = String.valueOf(taskOutcome.get("message"));
                            Object missing = taskOutcome.get("missing");
                            Map<String, Object> res = failSubmit(code, msg, latestTargetState,
                                completedQuests, submittedTasks, refundedAll, missing);
                            res.put("operationId", effOpId);
                            if (lastRefundSummaryMap != null) {
                                res.put("refundSummary", lastRefundSummaryMap);
                            }
                            if (!itemAccountingAll.isEmpty()) {
                                res.put("itemAccounting", itemAccountingAll);
                            }
                            boolean isUncertain = Boolean.TRUE.equals(taskOutcome.get("uncertain"));
                            if (isUncertain) {
                                res.put("uncertain", Boolean.TRUE);
                                res.put("operationStatus", OP_STATUS_UNCERTAIN);
                                finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, res, msg,
                                    lastRefundSummaryMap, itemAccountingAll.isEmpty() ? null : itemAccountingAll);
                            } else {
                                finalizeOperationWithAccounting(opRec, OP_STATUS_FAILED, res, null,
                                    lastRefundSummaryMap, itemAccountingAll.isEmpty() ? null : itemAccountingAll);
                            }
                            finalized = true;
                            return res;
                        }
                        String updatedState = taskOutcome.get("newQuestState") != null
                            ? String.valueOf(taskOutcome.get("newQuestState")) : current.state;
                        if (isFinalTarget) {
                            latestTargetState = updatedState;
                        }
                        if (Boolean.TRUE.equals(taskOutcome.get("questCompleted")) || isCompletedState(updatedState)) {
                            if (!completedQuests.contains(currentQuestId)) {
                                completedQuests.add(currentQuestId);
                            }
                            break;
                        }
                    }

                    // Refresh final state if needed
                    QuestDetail after = fetchQuestDetail(currentQuestId, effPlayer);
                    if (after != null) {
                        if (isFinalTarget) {
                            latestTargetState = after.state;
                        }
                        if (isCompletedState(after.state) && !completedQuests.contains(currentQuestId)) {
                            completedQuests.add(currentQuestId);
                        }
                        if (!isFinalTarget && !isCompletedState(after.state)) {
                            Map<String, Object> res = failSubmit("prereq_incomplete",
                                "前置任务「" + after.name + "」未能全部完成，已停止后续链式提交",
                                latestTargetState, completedQuests, submittedTasks, refundedAll, null);
                            res.put("operationId", effOpId);
                            finalizeOperation(opRec, OP_STATUS_FAILED, res, null);
                            finalized = true;
                            return res;
                        }
                    }
                }

                Map<String, Object> ok = new LinkedHashMap<String, Object>();
                ok.put("ok", Boolean.TRUE);
                ok.put("operationId", effOpId);
                ok.put("questId", targetQuestId);
                ok.put("state", latestTargetState);
                ok.put("completedQuests", completedQuests);
                ok.put("submittedTasks", submittedTasks);
                ok.put("refunded", refundedAll);
                if (lastRefundSummaryMap != null) {
                    ok.put("refundSummary", lastRefundSummaryMap);
                }
                if (!itemAccountingAll.isEmpty()) {
                    ok.put("itemAccounting", itemAccountingAll);
                }
                ok.put("message", completedQuests.size() > 1
                    ? ("链式提交成功，共完成 " + completedQuests.size() + " 个任务")
                    : "任务提交成功");
                finalizeOperationWithAccounting(opRec, OP_STATUS_COMPLETED, ok, null,
                    lastRefundSummaryMap, itemAccountingAll.isEmpty() ? null : itemAccountingAll);
                finalized = true;
                return ok;
            } finally {
                releaseLocks(acquired);
            }
        } catch (Exception ex) {
            if (!finalized) {
                Map<String, Object> err = errorMap("submit_exception",
                    ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                err.put("operationId", effOpId);
                finalizeOperation(opRec, OP_STATUS_FAILED, err, err.get("message").toString());
            }
            throw ex;
        }
    }

    private void finalizeOperation(OperationRecord rec, String status, Map<String, Object> response, String note) {
        finalizeOperationWithAccounting(rec, status, response, note, null, null);
    }

    private void finalizeOperationWithAccounting(OperationRecord rec, String status, Map<String, Object> response,
        String note, Map<String, Object> refundSummary, List<Map<String, Object>> itemAccounting) {
        if (rec == null) {
            return;
        }
        synchronized (opLedgerLock) {
            // Do not regress an already-settled background COMPLETED record back to UNCERTAIN
            if (OP_STATUS_COMPLETED.equals(rec.status) && OP_STATUS_UNCERTAIN.equals(status)) {
                return;
            }
            // Do not overwrite richer background settlement accounting with an earlier timeout placeholder
            if (OP_STATUS_UNCERTAIN.equals(rec.status) && OP_STATUS_UNCERTAIN.equals(status)
                && rec.itemAccounting != null && itemAccounting == null) {
                return;
            }
            rec.status = status;
            rec.updatedAt = System.currentTimeMillis();
            if (response != null) {
                rec.response = new LinkedHashMap<String, Object>(response);
            }
            if (!isBlank(note)) {
                rec.settlementNote = note;
            }
            if (refundSummary != null) {
                rec.refundSummary = new LinkedHashMap<String, Object>(refundSummary);
            }
            if (itemAccounting != null) {
                rec.itemAccounting = new ArrayList<Map<String, Object>>(itemAccounting);
            }
            try {
                persistOperationsLocked();
            } catch (IOException ex) {
                if (ctx != null && ctx.logger() != null) {
                    ctx.logger().warn("[ext.quest] Failed to persist operation state opId={} status={}",
                        rec.operationId, status, ex);
                }
            }
        }
    }

    private boolean claimTaskSettlement(OperationRecord rec, String taskSettlementKey) {
        if (rec == null || isBlank(taskSettlementKey)) {
            return true;
        }
        synchronized (opLedgerLock) {
            if (rec.settledTaskKeys == null) {
                rec.settledTaskKeys = new LinkedHashSet<String>();
            }
            if (rec.settledTaskKeys.contains(taskSettlementKey)) {
                return false;
            }
            rec.settledTaskKeys.add(taskSettlementKey);
            return true;
        }
    }

    /**
     * Claims a quest's rewards directly into the AE network.
     * <p>
     * Anti-dupe safety invariants:
     * <ol>
     *   <li>Rejects GUEST callers.</li>
     *   <li>Acquires bounded striped mutex keyed by {@code questId} (blocks concurrent party double-claims).</li>
     *   <li>Validates ALL rewards are resolvable {@code item}/{@code choice} and runs {@code simulate_inject} FIRST.</li>
     *   <li>Atomically verifies unclaimed AND marks quest claimed on the main thread FIRST (guarded by
     *       {@code AtomicInteger PENDING/STARTED/TIMED_OUT}) BEFORE injecting any item into AE.</li>
     *   <li>Injects all rewards into AE; if any inject fails, rolls back already-injected items AND rolls back
     *       the BetterQuesting claim mark cleanly.</li>
     * </ol>
     */
    public Map<String, Object> claimQuestRewardToAe(String questId, String bridgeId,
        Map<Integer, Integer> choiceSelections, String player, boolean isGuest) throws Exception {
        return claimQuestRewardToAe(questId, bridgeId, choiceSelections, player, isGuest, false,
            isGuest ? "GUEST" : "OWNER", "");
    }

    public Map<String, Object> claimQuestRewardToAe(String questId, String bridgeId,
        Map<Integer, Integer> choiceSelections, String player, boolean isGuest, boolean isOp,
        String role, String guestOwner) throws Exception {
        if (isGuest || isGuestPlayer(player)) {
            throw new SecurityException("访客只读会话不允许领取任务奖励");
        }
        if (isBlank(questId)) {
            throw new IllegalArgumentException("缺少 questId");
        }
        String effPlayer = normalizePlayer(player);
        if (effPlayer.isEmpty()) {
            throw new IllegalArgumentException("缺少玩家名");
        }
        CallerIdentity caller = new CallerIdentity(effPlayer, isOp, role, guestOwner);
        return claimQuestRewardToAeInternal(questId.trim(), null, bridgeId, choiceSelections, effPlayer, caller);
    }

    private Map<String, Object> claimQuestRewardToAeInternal(String targetQuestId, QuestDetail prefetchedDetail,
        String bridgeId, Map<Integer, Integer> choiceSelections, String effPlayer, CallerIdentity caller)
        throws Exception {
        if (!isBridgeAvailable()) {
            return errorMap("extension_unavailable", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
        }
        if (ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_TRANSFER)) {
            return errorMap("ae_unavailable", "AE 存储存取契约 (ae.storage.transfer.v1) 不可用，无法领取奖励至 AE");
        }

        List<ReentrantLock> acquired = tryAcquireEscrowLocks(Collections.singletonList(targetQuestId));
        if (acquired == null) {
            return errorMap("busy", "该任务正在执行提交/领奖，请勿重复点击");
        }

        try {
            QuestDetail detail = prefetchedDetail != null ? prefetchedDetail : fetchQuestDetail(targetQuestId, effPlayer);
            if (detail == null) {
                return errorMap("not_found", "未找到指定任务: " + targetQuestId);
            }
            if (!QuestGraphNode.STATE_UNCLAIMED.equals(detail.state)) {
                Map<String, Object> err = errorMap("invalid_state",
                    "当前任务状态为 " + detail.state + "，仅 UNCLAIMED 状态可领取奖励");
                err.put("state", detail.state);
                return err;
            }
            if (detail.rewards == null || detail.rewards.isEmpty()) {
                Map<String, Object> err = errorMap("no_rewards", "该任务没有可领取的奖励");
                err.put("state", detail.state);
                return err;
            }

            // 1. Validate EVERY reward is resolvable item or choice
            List<QuestItemRequirement> resolvedRewards = new ArrayList<QuestItemRequirement>();
            for (QuestRewardDto rw : detail.rewards) {
                if (rw == null) continue;
                if (QuestRewardDto.TYPE_ITEM.equals(rw.type)) {
                    if (!rw.aeClaimable || rw.items == null || rw.items.isEmpty()) {
                        Map<String, Object> err = errorMap("unsupported_reward",
                            "物品奖励包含无法解析的条目，请在游戏内领取");
                        err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                        return err;
                    }
                    for (QuestItemRequirement it : rw.items) {
                        if (it == null || isBlank(it.key) || it.required <= 0L) {
                            Map<String, Object> err = errorMap("unsupported_reward",
                                "物品奖励包含无效物品，请在游戏内领取");
                            err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                            return err;
                        }
                        resolvedRewards.add(it);
                    }
                } else if (QuestRewardDto.TYPE_CHOICE.equals(rw.type)) {
                    if (!rw.aeClaimable || rw.items == null || rw.items.isEmpty()) {
                        Map<String, Object> err = errorMap("unsupported_reward",
                            "多选一奖励无法解析，请在游戏内领取");
                        err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                        return err;
                    }
                    Integer picked = null;
                    if (choiceSelections != null) {
                        picked = choiceSelections.get(Integer.valueOf(rw.index));
                        if (picked == null) {
                            picked = choiceSelections.get(Integer.valueOf(rw.rewardId));
                        }
                    }
                    if (picked == null) {
                        if (rw.items.size() == 1) {
                            picked = Integer.valueOf(0);
                        } else {
                            Map<String, Object> err = errorMap("choice_required",
                                "请先为多选一奖励 #" + rw.index + " 选择一项");
                            err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                            err.put("rewardIndex", Integer.valueOf(rw.index));
                            return err;
                        }
                    }
                    int idx = picked.intValue();
                    if (idx < 0 || idx >= rw.items.size()) {
                        Map<String, Object> err = errorMap("invalid_choice",
                            "多选一奖励选项索引越界: " + idx);
                        err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                        return err;
                    }
                    QuestItemRequirement chosen = rw.items.get(idx);
                    if (chosen == null || isBlank(chosen.key) || chosen.required <= 0L) {
                        Map<String, Object> err = errorMap("unsupported_reward",
                            "选中的多选一奖励物品无法解析，请在游戏内领取");
                        err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                        return err;
                    }
                    resolvedRewards.add(chosen);
                } else {
                    Map<String, Object> err = errorMap("unsupported_reward",
                        "该任务包含非物品奖励 (" + (rw.className != null ? rw.className : rw.type)
                            + ")，无法领取至 AE，请在游戏内领取");
                    err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                    return err;
                }
            }

            if (resolvedRewards.isEmpty()) {
                Map<String, Object> err = errorMap("no_rewards", "没有可写入 AE 的奖励物品");
                err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                return err;
            }

            // 2. Simulate inject ALL rewards FIRST (aggregate identical item stacks to catch combined space limits!)
            Map<String, QuestItemRequirement> simItemMap = new LinkedHashMap<String, QuestItemRequirement>();
            Map<String, Long> simCountMap = new LinkedHashMap<String, Long>();
            for (QuestItemRequirement item : resolvedRewards) {
                String aggKey = item.key + "|" + (item.nbtBase64 != null ? item.nbtBase64 : "");
                if (!simItemMap.containsKey(aggKey)) {
                    simItemMap.put(aggKey, item);
                    simCountMap.put(aggKey, Long.valueOf(item.required));
                } else {
                    long prev = simCountMap.get(aggKey).longValue();
                    simCountMap.put(aggKey, Long.valueOf(prev + item.required));
                }
            }
            for (Map.Entry<String, QuestItemRequirement> simEntry : simItemMap.entrySet()) {
                QuestItemRequirement item = simEntry.getValue();
                long totalCount = simCountMap.get(simEntry.getKey()).longValue();
                AeTransferOutcome sim = transferAe(
                    bridgeId, "simulate_inject", item.key, totalCount, item.nbtBase64, caller);
                if (!sim.ok || sim.remaining > 0L || sim.transferred < totalCount) {
                    Map<String, Object> err = errorMap("ae_space_insufficient",
                        "AE 存储空间不足，无法存入奖励「" + safeLabel(item.displayName, item.key)
                            + "」x" + totalCount + "，已取消领取（任务仍为可领取状态）");
                    err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                    err.put("failedKey", item.key);
                    err.put("failedItem", safeLabel(item.displayName, item.key));
                    err.put("remaining", Long.valueOf(sim.remaining));
                    return err;
                }
            }

            // 3. Anti-dupe P0-6: atomically verify unclaimed AND mark claimed FIRST on server main thread
            // BEFORE injecting any reward into AE, guarded by AtomicInteger PENDING/STARTED/TIMED_OUT!
            GuardedOutcome<Boolean> markOutcome = runGuardedOnMainThread(
                () -> Boolean.valueOf(bridge.markQuestClaimedAndSyncPartyOnMainThread(targetQuestId, effPlayer)));

            if (markOutcome.timedOutAfterStart) {
                Map<String, Object> err = errorMap("claim_timeout_uncertain",
                    "领奖状态标记超时但已在主线程启动，为防复制未写入 AE，请刷新后确认任务状态");
                err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                return err;
            }
            if (markOutcome.timedOutBeforeStart || markOutcome.error != null || !Boolean.TRUE.equals(markOutcome.value)) {
                String reason = markOutcome.error != null && markOutcome.error.getMessage() != null
                    ? markOutcome.error.getMessage()
                    : (markOutcome.timedOutBeforeStart ? "主线程排队超时" : "任务已被领取或 BetterQuesting 拒绝标记");
                Map<String, Object> err = errorMap("claim_mark_failed",
                    "标记任务已领取失败 (" + reason + ")，未向 AE 写入任何奖励");
                err.put("state", QuestGraphNode.STATE_UNCLAIMED);
                return err;
            }

            // 4. Modulate inject ALL rewards into AE; if ANY inject fails, roll back AE items AND unclaim mark!
            List<InjectedRewardEntry> injected = new ArrayList<InjectedRewardEntry>(resolvedRewards.size());
            for (QuestItemRequirement item : resolvedRewards) {
                AeTransferOutcome inj = transferAe(bridgeId, "inject", item.key, item.required, item.nbtBase64, caller);
                if (inj.uncertain) {
                    if (ctx.logger() != null) {
                        ctx.logger().error(
                            "[ext.quest] AE reward inject timed out AFTER starting for quest={} key={}; keeping claimed state to prevent dupe",
                            targetQuestId, item.key);
                    }
                    Map<String, Object> unc = errorMap("ae_inject_timeout_uncertain",
                        "向 AE 写入奖励「" + safeLabel(item.displayName, item.key)
                            + "」已进入主线程执行但等待超时，结果待核对，为防复制任务暂保持已领取状态，请勿重复领取");
                    unc.put("state", QuestGraphNode.STATE_COMPLETED);
                    unc.put("uncertain", Boolean.TRUE);
                    return unc;
                }
                if (inj.transferred > 0L) {
                    injected.add(new InjectedRewardEntry(
                        item.key, item.iconKey, safeLabel(item.displayName, item.key), inj.transferred, item.nbtBase64));
                }
                if (!inj.ok || inj.remaining > 0L || inj.transferred < item.required) {
                    boolean fullRollback = rollbackInjectedRewards(bridgeId, injected, caller);
                    String finalState = QuestGraphNode.STATE_COMPLETED;
                    if (fullRollback) {
                        GuardedOutcome<Boolean> unclaimOutcome = runGuardedOnMainThread(
                            () -> Boolean.valueOf(bridge.unclaimQuestAndSyncPartyOnMainThread(targetQuestId, effPlayer)));
                        if (Boolean.TRUE.equals(unclaimOutcome.value)) {
                            finalState = QuestGraphNode.STATE_UNCLAIMED;
                        }
                    }
                    Map<String, Object> err = errorMap("ae_inject_failed",
                        fullRollback
                            ? ("AE 并发写满，未能完整存入「" + safeLabel(item.displayName, item.key)
                                + "」，已回滚已写入奖励并恢复任务为未领取状态")
                            : ("AE 并发写满且部分奖励未能完整撤回，为防复制任务保持已领取状态"));
                    err.put("state", finalState);
                    return err;
                }
            }

            List<Map<String, Object>> claimedItems = new ArrayList<Map<String, Object>>(injected.size());
            for (InjectedRewardEntry e : injected) {
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("key", e.key);
                row.put("iconKey", e.iconKey != null ? e.iconKey : "");
                row.put("displayName", e.displayName);
                row.put("count", Long.valueOf(e.count));
                claimedItems.add(row);
            }

            Map<String, Object> ok = new LinkedHashMap<String, Object>();
            ok.put("ok", Boolean.TRUE);
            ok.put("questId", targetQuestId);
            ok.put("state", QuestGraphNode.STATE_COMPLETED);
            ok.put("claimedItems", claimedItems);
            ok.put("message", "已成功将 " + claimedItems.size() + " 项任务奖励存入 AE 网络");
            return ok;
        } finally {
            releaseLocks(acquired);
        }
    }

    /**
     * Batch-claims up to {@link #MAX_CLAIM_ALL_QUESTS} {@code UNCLAIMED} quests into the AE network,
     * skipping multi-choice ({@code items.size() > 1}) and unsupported non-item rewards, and halting
     * immediately if AE storage runs out of space.
     */
    public Map<String, Object> claimAllUnclaimedToAe(String bridgeId, String lineId, String player, boolean isGuest)
        throws Exception {
        return claimAllUnclaimedToAe(bridgeId, lineId, player, isGuest, false, isGuest ? "GUEST" : "OWNER", "");
    }

    public Map<String, Object> claimAllUnclaimedToAe(String bridgeId, String lineId, String player, boolean isGuest,
        boolean isOp, String role, String guestOwner) throws Exception {
        if (isGuest || isGuestPlayer(player)) {
            throw new SecurityException("访客只读会话不允许批量领取任务奖励");
        }
        String effPlayer = normalizePlayer(player);
        if (effPlayer.isEmpty()) {
            throw new IllegalArgumentException("缺少玩家名");
        }
        if (!isBridgeAvailable()) {
            return errorMap("extension_unavailable", bridge != null ? bridge.unavailableReason() : "BetterQuesting 不可用");
        }
        if (ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_TRANSFER)) {
            return errorMap("ae_unavailable", "AE 存储存取契约 (ae.storage.transfer.v1) 不可用，无法批量领取奖励至 AE");
        }

        CallerIdentity caller = new CallerIdentity(effPlayer, isOp, role, guestOwner);
        String cleanLineId = lineId != null ? lineId.trim() : "";
        List<String> unclaimedIds = ctx.runOnMainThread(
            () -> bridge.listUnclaimedQuestIdsOnMainThread(cleanLineId, effPlayer))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
        if (unclaimedIds == null) {
            unclaimedIds = Collections.emptyList();
        }

        int cap = Math.min(unclaimedIds.size(), MAX_CLAIM_ALL_QUESTS);
        List<Map<String, Object>> claimedQuests = new ArrayList<Map<String, Object>>();
        int skippedChoiceCount = 0;
        int skippedUnsupportedCount = 0;
        int skippedSpaceCount = 0;

        for (int i = 0; i < cap; i++) {
            String qId = unclaimedIds.get(i);
            if (isBlank(qId)) continue;
            String cleanQuestId = qId.trim();

            QuestDetail detail = fetchQuestDetail(cleanQuestId, effPlayer);
            if (detail == null || !QuestGraphNode.STATE_UNCLAIMED.equals(detail.state)) {
                continue;
            }
            if (detail.rewards == null || detail.rewards.isEmpty()) {
                skippedUnsupportedCount++;
                continue;
            }

            boolean hasMultiChoice = false;
            boolean hasUnsupported = false;
            for (QuestRewardDto rw : detail.rewards) {
                if (rw == null) continue;
                if (QuestRewardDto.TYPE_CHOICE.equals(rw.type)) {
                    if (!rw.aeClaimable || rw.items == null || rw.items.isEmpty()) {
                        hasUnsupported = true;
                    } else if (rw.items.size() > 1) {
                        hasMultiChoice = true;
                    }
                } else if (QuestRewardDto.TYPE_ITEM.equals(rw.type)) {
                    if (!rw.aeClaimable || rw.items == null || rw.items.isEmpty()) {
                        hasUnsupported = true;
                    }
                } else {
                    hasUnsupported = true;
                }
            }

            if (hasMultiChoice) {
                skippedChoiceCount++;
                continue;
            }
            if (hasUnsupported) {
                skippedUnsupportedCount++;
                continue;
            }

            // Pass already-fetched QuestDetail directly to avoid re-querying BQ twice per quest!
            Map<String, Object> claimRes = claimQuestRewardToAeInternal(
                cleanQuestId, detail, bridgeId, Collections.<Integer, Integer>emptyMap(), effPlayer, caller);
            if (Boolean.TRUE.equals(claimRes.get("ok"))) {
                Object rawItems = claimRes.get("claimedItems");
                int itemCount = (rawItems instanceof List) ? ((List<?>) rawItems).size() : 0;
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("questId", detail.questId);
                row.put("name", safeLabel(detail.name, detail.questId));
                row.put("itemCount", Integer.valueOf(itemCount));
                claimedQuests.add(row);
            } else {
                String code = claimRes.get("code") != null ? String.valueOf(claimRes.get("code")) : "";
                if ("ae_space_insufficient".equals(code) || "ae_inject_failed".equals(code)) {
                    skippedSpaceCount++;
                    break;
                } else if ("choice_required".equals(code)) {
                    skippedChoiceCount++;
                } else if ("unsupported_reward".equals(code) || "no_rewards".equals(code)) {
                    skippedUnsupportedCount++;
                }
            }
        }

        StringBuilder msg = new StringBuilder();
        if (claimedQuests.isEmpty()) {
            if (skippedSpaceCount > 0) {
                msg.append("AE 存储空间不足，已停止批量领取");
            } else if (skippedChoiceCount > 0 || skippedUnsupportedCount > 0) {
                msg.append("没有可直接批量领取的纯物品奖励任务");
            } else {
                msg.append("当前没有待领取的任务奖励");
            }
        } else {
            msg.append("已批量领取 ").append(claimedQuests.size()).append(" 个任务奖励至 AE");
        }
        if (skippedChoiceCount > 0) {
            msg.append("，跳过 ").append(skippedChoiceCount).append(" 个多选一奖励");
        }
        if (skippedUnsupportedCount > 0) {
            msg.append("，跳过 ").append(skippedUnsupportedCount).append(" 个非物品/不支持奖励");
        }
        if (skippedSpaceCount > 0 && !claimedQuests.isEmpty()) {
            msg.append("，因 AE 空间不足提前停止");
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("claimedCount", Integer.valueOf(claimedQuests.size()));
        out.put("claimedQuests", claimedQuests);
        out.put("skippedChoiceCount", Integer.valueOf(skippedChoiceCount));
        out.put("skippedUnsupportedCount", Integer.valueOf(skippedUnsupportedCount));
        out.put("skippedSpaceCount", Integer.valueOf(skippedSpaceCount));
        out.put("message", msg.toString());
        return out;
    }

    public Map<String, Object> buildRefreshSummary() throws Exception {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        boolean avail = isBridgeAvailable();
        out.put("available", Boolean.valueOf(avail));
        out.put("aeQueryAvailable", Boolean.valueOf(ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_AE_QUERY)));
        out.put("aeTransferAvailable", Boolean.valueOf(ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_AE_TRANSFER)));
        if (avail) {
            List<QuestLineSummary> lines = ctx.runOnMainThread(() -> bridge.listQuestLinesOnMainThread(""))
                .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            Integer totalQuests = ctx.runOnMainThread(() -> Integer.valueOf(bridge.getTotalQuestCountOnMainThread()))
                .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            out.put("totalLines", Integer.valueOf(lines != null ? lines.size() : 0));
            out.put("totalQuests", totalQuests != null ? totalQuests : Integer.valueOf(0));
        } else {
            out.put("totalLines", Integer.valueOf(0));
            out.put("totalQuests", Integer.valueOf(0));
            out.put("reason", bridge != null ? bridge.unavailableReason() : "");
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> handleQueryContract(Object payload) throws Exception {
        String action = "summary";
        String requestedPlayer = "";
        String actor = "";
        boolean isOp = false;
        String role = "";
        String guestOwner = "";
        String lineId = null;
        String questId = null;
        String bridgeId = null;

        if (payload instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) payload;
            if (m.get("action") != null) action = String.valueOf(m.get("action")).trim();
            if (m.get("player") != null) requestedPlayer = String.valueOf(m.get("player")).trim();
            if (m.get("actor") != null) actor = String.valueOf(m.get("actor")).trim();
            if (m.get("op") instanceof Boolean) {
                isOp = ((Boolean) m.get("op")).booleanValue();
            } else if (m.get("isOp") instanceof Boolean) {
                isOp = ((Boolean) m.get("isOp")).booleanValue();
            }
            if (m.get("role") != null) role = String.valueOf(m.get("role")).trim();
            if (m.get("guestOwner") != null) guestOwner = String.valueOf(m.get("guestOwner")).trim();
            if (m.get("lineId") != null) lineId = String.valueOf(m.get("lineId")).trim();
            if (m.get("questId") != null) questId = String.valueOf(m.get("questId")).trim();
            if (m.get("bridgeId") != null) bridgeId = String.valueOf(m.get("bridgeId")).trim();
        } else if (payload instanceof String) {
            requestedPlayer = ((String) payload).trim();
            actor = requestedPlayer;
        }

        boolean isGuest = !isOp && ("GUEST".equalsIgnoreCase(role) || isGuestPlayer(actor));
        String effectiveBase = isGuest
            ? (!isBlank(guestOwner) ? guestOwner : extractGuestOwnerFromName(actor))
            : (!isBlank(actor) ? actor : requestedPlayer);

        String player;
        if (isOp) {
            player = !isBlank(requestedPlayer) ? requestedPlayer : effectiveBase;
        } else if (isGuest) {
            if (!isBlank(requestedPlayer) && !isBlank(effectiveBase)
                && !requestedPlayer.equalsIgnoreCase(effectiveBase)
                && !isSamePartyMember(effectiveBase, requestedPlayer)) {
                throw new SecurityException("访客会话无权查询其他玩家的任务进度");
            }
            player = !isBlank(requestedPlayer) ? requestedPlayer : effectiveBase;
        } else {
            if (!isBlank(requestedPlayer) && !isBlank(actor)
                && !requestedPlayer.equalsIgnoreCase(actor)
                && !isSamePartyMember(actor, requestedPlayer)) {
                throw new SecurityException("无权查询其他玩家的任务进度");
            }
            player = !isBlank(requestedPlayer) ? requestedPlayer : actor;
        }

        if (!isBlank(bridgeId)
            && !ctx.canAccessNetworkByActor(
                !isBlank(actor) ? actor : player,
                isOp,
                !isBlank(role) ? role : (isOp ? "OP" : (isGuest ? "GUEST" : "OWNER")),
                guestOwner,
                bridgeId,
                false)) {
            throw new SecurityException("无权访问目标 AE 网络: " + bridgeId);
        }

        if ("search".equalsIgnoreCase(action)) {
            String query = (payload instanceof Map && ((Map<?, ?>) payload).get("query") != null)
                ? String.valueOf(((Map<?, ?>) payload).get("query")) : "";
            String state = (payload instanceof Map && ((Map<?, ?>) payload).get("state") != null)
                ? String.valueOf(((Map<?, ?>) payload).get("state")) : "";
            boolean mainOnly = (payload instanceof Map) && Boolean.TRUE.equals(((Map<?, ?>) payload).get("mainOnly"));
            int limit = (payload instanceof Map && ((Map<?, ?>) payload).get("limit") instanceof Number)
                ? ((Number) ((Map<?, ?>) payload).get("limit")).intValue() : DEFAULT_SEARCH_LIMIT;
            return searchQuests(query, state, mainOnly, limit, player);
        }
        if ("graph".equalsIgnoreCase(action) || (!isBlank(lineId) && isBlank(questId))) {
            return getLineGraph(lineId, player);
        }
        if ("detail".equalsIgnoreCase(action) || !isBlank(questId)) {
            return getQuestDetail(questId, bridgeId, player,
                !isBlank(actor) ? actor : player, isOp, role, guestOwner);
        }
        Map<String, Object> linesRes = listLines(player);
        if ("lines".equalsIgnoreCase(action)) {
            return linesRes;
        }
        int totalQuests = 0;
        int totalCompleted = 0;
        int totalUnclaimed = 0;
        Object rawLines = linesRes.get("lines");
        if (rawLines instanceof List) {
            for (QuestLineSummary s : (List<QuestLineSummary>) rawLines) {
                totalQuests += s.totalCount;
                totalCompleted += s.completedCount;
                totalUnclaimed += s.unclaimedCount;
            }
        }
        linesRes.put("totalQuests", Integer.valueOf(totalQuests));
        linesRes.put("completedQuests", Integer.valueOf(totalCompleted));
        linesRes.put("unclaimedQuests", Integer.valueOf(totalUnclaimed));
        return linesRes;
    }

    // ---- Guarded Main-Thread Execution (Anti-Dupe P0-6) ----

    private <T> GuardedOutcome<T> runGuardedOnMainThread(Callable<T> task) {
        final AtomicInteger state = new AtomicInteger(LAMBDA_PENDING);
        CompletableFuture<T> future = ctx.runOnMainThread(() -> {
            if (!state.compareAndSet(LAMBDA_PENDING, LAMBDA_STARTED)) {
                return null;
            }
            return task.call();
        });
        try {
            T val = future.get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            return new GuardedOutcome<T>(false, false, val, null, future);
        } catch (TimeoutException te) {
            if (state.compareAndSet(LAMBDA_PENDING, LAMBDA_TIMED_OUT)) {
                return new GuardedOutcome<T>(true, false, null, te, future);
            }
            // Lambda already transitioned to STARTED before timeout; wait briefly for clean settlement
            try {
                long graceMs = Math.min(Math.max(mainThreadTimeoutMs, 100L), 1_500L);
                T val = future.get(graceMs, TimeUnit.MILLISECONDS);
                return new GuardedOutcome<T>(false, false, val, null, future);
            } catch (TimeoutException te2) {
                return new GuardedOutcome<T>(false, true, null, te2, future);
            } catch (Throwable t2) {
                Throwable cause = unwrapCause(t2);
                if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
                return new GuardedOutcome<T>(false, false, null, cause, future);
            }
        } catch (Throwable t) {
            Throwable cause = unwrapCause(t);
            if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
            return new GuardedOutcome<T>(false, false, null, cause, future);
        }
    }

    private static Throwable unwrapCause(Throwable t) {
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
        if (t instanceof java.util.concurrent.ExecutionException && t.getCause() != null) {
            Throwable c = t.getCause();
            if (c instanceof VirtualMachineError) {
                throw (VirtualMachineError) c;
            }
            return c;
        }
        return t;
    }

    // ---- Task Submission Core ----

    private Map<String, Object> executeSingleTaskSubmit(String questId, String questName, QuestTaskDto task,
        String bridgeId, String player, CallerIdentity caller, List<Map<String, Object>> submittedTasks,
        List<Map<String, Object>> refundedAll, OperationRecord opRec) throws Exception {

        if (QuestTaskDto.TYPE_CHECKBOX.equals(task.type)) {
            GuardedOutcome<QuestTaskApplyResult> out = runGuardedOnMainThread(
                () -> bridge.markCheckboxCompleteOnMainThread(questId, task.index, player));
            if (out.timedOutBeforeStart || out.timedOutAfterStart) {
                return errorMap("submit_timeout", "复选框提交主线程超时，请刷新确认状态");
            }
            if (out.error != null) {
                return errorMap("submit_failed",
                    out.error.getMessage() != null ? out.error.getMessage() : "复选框提交异常");
            }
            QuestTaskApplyResult res = out.value;
            if (res == null || !res.ok) {
                return errorMap("submit_failed", res != null ? res.message : "复选框提交失败");
            }
            recordSubmittedTask(submittedTasks, questId, task, res);
            return taskOkMap(res);
        }

        if (!QuestTaskDto.TYPE_RETRIEVAL.equals(task.type) && !QuestTaskDto.TYPE_FLUID.equals(task.type)) {
            return errorMap("unsupported_task",
                "任务「" + questName + "」的子项 #" + task.index + " (" + task.className + ") 不支持网页提交");
        }

        if (ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_QUERY)) {
            return errorMap("ae_unavailable", "AE 库存查询契约 (ae.storage.query.v1) 不可用");
        }

        // Case A: Detect-only (consume == false) -> verify AE stock >= required, NEVER extract!
        if (!task.consume) {
            List<Map<String, Object>> missing = new ArrayList<Map<String, Object>>();
            if (task.items != null) {
                for (QuestItemRequirement req : task.items) {
                    if (req == null || isBlank(req.key)) continue;
                    AeStockInfo stock = queryAeStock(bridgeId, req.key, req.iconKey, task.ignoreNbt, caller);
                    if (!stock.available || stock.count < req.required) {
                        missing.add(missingEntry(req, req.required, stock.count));
                    }
                }
            }
            if (!missing.isEmpty()) {
                Map<String, Object> err = errorMap("insufficient_stock",
                    "AE 库存不足以完成检测任务「" + questName + "」（无需消耗，仅需达到检测数量）");
                err.put("missing", missing);
                return err;
            }
            GuardedOutcome<QuestTaskApplyResult> out = runGuardedOnMainThread(
                () -> bridge.markDetectTaskCompleteOnMainThread(questId, task.index, player));
            if (out.timedOutBeforeStart || out.timedOutAfterStart) {
                return errorMap("submit_timeout", "检测任务主线程超时，请刷新确认状态");
            }
            if (out.error != null) {
                return errorMap("submit_failed",
                    out.error.getMessage() != null ? out.error.getMessage() : "检测任务标记异常");
            }
            QuestTaskApplyResult res = out.value;
            if (res == null || !res.ok) {
                return errorMap("submit_failed", res != null ? res.message : "检测任务标记失败");
            }
            recordSubmittedTask(submittedTasks, questId, task, res);
            return taskOkMap(res);
        }

        // Case B: Consume == true -> Virtual Escrow (check -> extract -> guarded apply on main thread -> refund unconsumed!)
        if (!ctx.contracts().isAvailable(CONTRACT_AE_TRANSFER)) {
            return errorMap("ae_unavailable", "AE 存储存取契约 (ae.storage.transfer.v1) 不可用");
        }

        List<QuestItemRequirement> neededReqs = new ArrayList<QuestItemRequirement>();
        Map<Integer, String> effectiveKeyByReq = new HashMap<Integer, String>();
        List<Map<String, Object>> missing = new ArrayList<Map<String, Object>>();

        if (task.items != null) {
            for (QuestItemRequirement req : task.items) {
                if (req == null) continue;
                long needed = Math.max(0L, req.required - req.progress);
                if (needed <= 0L) continue;
                if (isBlank(req.key)) {
                    missing.add(missingEntry(req, needed, 0L));
                    continue;
                }
                AeStockInfo stock = queryAeStock(bridgeId, req.key, req.iconKey, task.ignoreNbt, caller);
                if (!stock.available || stock.count < needed) {
                    missing.add(missingEntry(req, needed, stock.count));
                } else {
                    neededReqs.add(req);
                    effectiveKeyByReq.put(Integer.valueOf(req.index), stock.effectiveKey);
                }
            }
        }
        if (!missing.isEmpty()) {
            Map<String, Object> err = errorMap("insufficient_stock",
                "AE 库存不足，无法提交任务「" + questName + "」");
            err.put("missing", missing);
            return err;
        }

        // Extract every needed requirement into virtual escrow
        List<EscrowEntry> escrow = new ArrayList<EscrowEntry>(neededReqs.size());
        for (QuestItemRequirement req : neededReqs) {
            long needed = Math.max(0L, req.required - req.progress);
            String effKey = effectiveKeyByReq.get(Integer.valueOf(req.index));
            if (isBlank(effKey)) effKey = req.key;
            String reqNbt = task.ignoreNbt ? null : req.nbtBase64;

            AeTransferOutcome ext = transferAe(bridgeId, "extract", effKey, needed, reqNbt, caller);
            if (ext.uncertain) {
                // Execution ALREADY STARTED on main thread when wait timed out -> DO NOT auto-refund or retry (W1/W2)!
                if (ctx.logger() != null) {
                    ctx.logger().error(
                        "[ext.quest] AE extract timed out AFTER starting for quest={} key={} opId={}; withholding auto-refund",
                        questId, effKey, opRec != null ? opRec.operationId : "");
                }
                if (ext.settlementFuture != null && opRec != null) {
                    final String itemLabel = safeLabel(req.displayName, effKey);
                    ext.settlementFuture.whenComplete((settledCr, settledErr) -> {
                        String note;
                        if (settledErr != null) {
                            note = "提取「" + itemLabel + "」后台结束异常: " + settledErr.getMessage();
                        } else if (settledCr != null && settledCr.isOk() && settledCr.getData() instanceof Map) {
                            Map<?, ?> sm = (Map<?, ?>) settledCr.getData();
                            note = "提取「" + itemLabel + "」后台落账: ok=" + sm.get("ok")
                                + ", transferred=" + sm.get("transferred") + ", remaining=" + sm.get("remaining");
                        } else {
                            note = "提取「" + itemLabel + "」后台返回: "
                                + (settledCr != null ? settledCr.getErrorMessage() : "null");
                        }
                        finalizeOperation(opRec, OP_STATUS_UNCERTAIN, null, note);
                    });
                }
                Map<String, Object> unc = errorMap("extract_timeout_uncertain",
                    "从 AE 提取「" + safeLabel(req.displayName, effKey)
                        + "」已进入主线程执行但等待超时，结果待核对，已停止自动重试与退款，请勿重复点击");
                unc.put("uncertain", Boolean.TRUE);
                return unc;
            }
            String extractedNbt = !isBlank(ext.nbtBase64) ? ext.nbtBase64 : reqNbt;
            if (ext.transferred > 0L) {
                escrow.add(new EscrowEntry(
                    req.index, req.stackType, effKey, safeLabel(req.displayName, effKey),
                    ext.transferred, extractedNbt));
            }
            if (!ext.ok || ext.transferred < needed) {
                // Concurrent depletion or pre-start timeout -> refund ONLY confirmed extracted items and report exact totals (W4)
                RefundSummary refundSum = refundEscrowEntries(bridgeId, escrow, null, refundedAll, caller);
                String code = ext.timedOutBeforeStart ? "extract_timeout" : "extract_failed";
                String prefix = ext.timedOutBeforeStart
                    ? ("从 AE 提取「" + safeLabel(req.displayName, effKey) + "」主线程排队超时（本步未执行）")
                    : ("从 AE 提取「" + safeLabel(req.displayName, effKey) + "」不足 (" + ext.transferred + "/" + needed + ")");
                Map<String, Object> fail = errorMap(code, prefix + "，" + refundSum.formatChineseClause());
                if (refundSum.attemptedCount > 0) {
                    fail.put("refundSummary", refundSum.toMap());
                }
                if (refundSum.anyUncertain) {
                    fail.put("uncertain", Boolean.TRUE);
                }
                return fail;
            }
        }

        // Convert escrow entries to QuestSubmitInput list
        List<QuestSubmitInput> inputs = new ArrayList<QuestSubmitInput>(escrow.size());
        for (EscrowEntry e : escrow) {
            inputs.add(new QuestSubmitInput(e.reqIndex, e.stackType, e.key, e.extractedCount, e.nbtBase64));
        }

        final String taskSettleKey = questId + "#" + task.index;
        final List<EscrowEntry> escrowSnapshot = new ArrayList<EscrowEntry>(escrow);

        // Apply to BetterQuesting on main thread guarded by AtomicInteger PENDING/STARTED/TIMED_OUT!
        GuardedOutcome<QuestTaskApplyResult> applyOutcome = runGuardedOnMainThread(
            () -> bridge.submitTaskOnMainThread(questId, task.index, inputs, player));

        if (applyOutcome.timedOutAfterStart) {
            // Lambda already entered STARTED and did not finish within grace period: DO NOT blindly refund
            // because BetterQuesting may still commit the task completion (would dupe items!).
            if (ctx.logger() != null) {
                ctx.logger().error(
                    "[ext.quest] submitTaskOnMainThread timed out AFTER starting for quest={} opId={}, deferring remainder settlement to late receipt",
                    questId, opRec != null ? opRec.operationId : "");
            }
            if (applyOutcome.future != null && opRec != null) {
                applyOutcome.future.whenComplete((lateRes, lateErr) -> {
                    if (lateErr != null) {
                        finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, null,
                            "主线程提交后台异常: " + lateErr.getMessage(), null,
                            buildUnsettledAccounting(escrowSnapshot, "主线程提交抛出异常，消耗量未知"));
                        return;
                    }
                    if (lateRes != null && lateRes.ok) {
                        // Non-blocking settlement chain: never blocks MC main thread waiting for itself;
                        // shares exact conservation & refund accounting with the synchronous path.
                        settleAppliedEscrowAsync(bridgeId, escrowSnapshot, lateRes, caller, opRec, taskSettleKey)
                            .whenComplete((settlement, settleErr) -> {
                                if (settleErr != null) {
                                    finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, null,
                                        "后台余料退款结算异常: " + settleErr.getMessage(), null,
                                        buildUnsettledAccounting(escrowSnapshot, "余料退款回调异常"));
                                    return;
                                }
                                if (settlement == null || settlement.alreadySettled) {
                                    return;
                                }
                                Map<String, Object> rsumMap = settlement.refundSummary.toMap();
                                if (settlement.hasUnresolvedShortfall()) {
                                    Map<String, Object> settledUnc = new LinkedHashMap<String, Object>();
                                    settledUnc.put("ok", Boolean.FALSE);
                                    settledUnc.put("code", "refund_shortfall_uncertain");
                                    settledUnc.put("uncertain", Boolean.TRUE);
                                    settledUnc.put("operationId", opRec.operationId);
                                    settledUnc.put("questId", questId);
                                    settledUnc.put("state", lateRes.newQuestState != null ? lateRes.newQuestState : "");
                                    settledUnc.put("taskCompleted", Boolean.valueOf(lateRes.taskCompleted));
                                    settledUnc.put("questCompleted", Boolean.valueOf(lateRes.questCompleted));
                                    settledUnc.put("refunded", settlement.refundedEntries);
                                    settledUnc.put("refundSummary", rsumMap);
                                    settledUnc.put("itemAccounting", settlement.itemAccounting);
                                    settledUnc.put("message", "后台主线程提交已落账，但余料退款未结清："
                                        + settlement.refundSummary.formatChineseClause());
                                    finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, settledUnc,
                                        "后台主线程提交已落账，但余料退款存在待处理差额："
                                            + settlement.refundSummary.formatChineseClause(),
                                        rsumMap, settlement.itemAccounting);
                                } else {
                                    Map<String, Object> settledOk = new LinkedHashMap<String, Object>();
                                    settledOk.put("ok", Boolean.TRUE);
                                    settledOk.put("operationId", opRec.operationId);
                                    settledOk.put("questId", questId);
                                    settledOk.put("state", lateRes.newQuestState != null ? lateRes.newQuestState : "");
                                    settledOk.put("taskCompleted", Boolean.valueOf(lateRes.taskCompleted));
                                    settledOk.put("questCompleted", Boolean.valueOf(lateRes.questCompleted));
                                    settledOk.put("refunded", settlement.refundedEntries);
                                    if (settlement.refundSummary.attemptedCount > 0) {
                                        settledOk.put("refundSummary", rsumMap);
                                    }
                                    settledOk.put("itemAccounting", settlement.itemAccounting);
                                    settledOk.put("message", settlement.refundSummary.attemptedCount > 0
                                        ? ("任务已在后台主线程提交完成，" + settlement.refundSummary.formatChineseClause())
                                        : "任务已在后台主线程提交完成");
                                    finalizeOperationWithAccounting(opRec, OP_STATUS_COMPLETED, settledOk,
                                        settlement.refundSummary.attemptedCount > 0
                                            ? ("后台主线程提交已落账完成，" + settlement.refundSummary.formatChineseClause())
                                            : "后台主线程提交已落账完成",
                                        rsumMap, settlement.itemAccounting);
                                }
                            });
                    } else if (lateRes != null && hasExplicitAccountingBreakdown(lateRes, escrowSnapshot)) {
                        // BQ cleanly rejected AND reported exact per-item consumed/unconsumed -> settle remainder safely.
                        final String rejectReason = !isBlank(lateRes.message) ? lateRes.message : "BetterQuesting 拒绝了本次提交";
                        settleAppliedEscrowAsync(bridgeId, escrowSnapshot, lateRes, caller, opRec, taskSettleKey)
                            .whenComplete((settlement, settleErr) -> {
                                if (settleErr != null || settlement == null) {
                                    finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, null,
                                        "后台拒绝后余料退款异常: " + (settleErr != null ? settleErr.getMessage() : "null"),
                                        null, buildUnsettledAccounting(escrowSnapshot, rejectReason));
                                    return;
                                }
                                if (settlement.alreadySettled) {
                                    return;
                                }
                                Map<String, Object> rsumMap = settlement.refundSummary.toMap();
                                String finalStatus = settlement.hasUnresolvedShortfall()
                                    ? OP_STATUS_UNCERTAIN : OP_STATUS_FAILED;
                                Map<String, Object> settledFail = errorMap("submit_rejected",
                                    rejectReason + "，" + settlement.refundSummary.formatChineseClause());
                                settledFail.put("operationId", opRec.operationId);
                                settledFail.put("refunded", settlement.refundedEntries);
                                settledFail.put("refundSummary", rsumMap);
                                settledFail.put("itemAccounting", settlement.itemAccounting);
                                if (settlement.hasUnresolvedShortfall()) {
                                    settledFail.put("uncertain", Boolean.TRUE);
                                }
                                finalizeOperationWithAccounting(opRec, finalStatus, settledFail,
                                    "主线程提交后台拒绝：" + rejectReason + "，"
                                        + settlement.refundSummary.formatChineseClause(),
                                    rsumMap, settlement.itemAccounting);
                            });
                    } else {
                        String reason = lateRes != null && !isBlank(lateRes.message)
                            ? lateRes.message : "BetterQuesting 返回未完成";
                        finalizeOperationWithAccounting(opRec, OP_STATUS_UNCERTAIN, null,
                            "主线程提交后台拒绝（无明细，待核对退款）: " + reason, null,
                            buildUnsettledAccounting(escrowSnapshot, reason));
                    }
                });
            }
            Map<String, Object> unc = errorMap("submit_timeout_uncertain",
                "任务提交主线程已启动但等待超时，结果待核对，为防刷物未自动退回，请凭操作 ID 核对或刷新进度");
            unc.put("uncertain", Boolean.TRUE);
            return unc;
        }

        if (applyOutcome.timedOutBeforeStart) {
            // CAS PENDING -> TIMED_OUT succeeded: main-thread lambda will abort without mutating BQ -> safe to refund!
            RefundSummary refundSum = refundEscrowEntries(bridgeId, escrow, null, refundedAll, caller);
            Map<String, Object> fail = errorMap("submit_timeout",
                "主线程排队超时，未执行 BetterQuesting 提交，" + refundSum.formatChineseClause());
            if (refundSum.attemptedCount > 0) {
                fail.put("refundSummary", refundSum.toMap());
            }
            if (refundSum.anyUncertain) {
                fail.put("uncertain", Boolean.TRUE);
            }
            return fail;
        }

        if (applyOutcome.error != null || applyOutcome.value == null) {
            if (ctx.logger() != null && applyOutcome.error != null) {
                ctx.logger().warn("[ext.quest] BQ submitTaskOnMainThread threw for quest={}, refunding escrow",
                    questId, applyOutcome.error);
            }
            RefundSummary refundSum = refundEscrowEntries(bridgeId, escrow, null, refundedAll, caller);
            String msg = applyOutcome.error != null && applyOutcome.error.getMessage() != null
                ? applyOutcome.error.getMessage() : "BetterQuesting 任务提交无响应";
            Map<String, Object> fail = errorMap("submit_error",
                "任务提交发生异常 (" + msg + ")，" + refundSum.formatChineseClause());
            if (refundSum.attemptedCount > 0) {
                fail.put("refundSummary", refundSum.toMap());
            }
            if (refundSum.anyUncertain) {
                fail.put("uncertain", Boolean.TRUE);
            }
            return fail;
        }

        QuestTaskApplyResult applyRes = applyOutcome.value;
        EscrowSettlement settlement = settleAppliedEscrowAsync(
            bridgeId, escrowSnapshot, applyRes, caller, opRec, taskSettleKey).join();
        if (!settlement.refundedEntries.isEmpty()) {
            refundedAll.addAll(settlement.refundedEntries);
        }
        RefundSummary refundSum = settlement.refundSummary;

        if (!applyRes.ok) {
            String base = !isBlank(applyRes.message) ? applyRes.message : "BetterQuesting 拒绝了本次提交";
            Map<String, Object> fail = errorMap("submit_rejected", base + "，" + refundSum.formatChineseClause());
            if (refundSum.attemptedCount > 0) {
                fail.put("refundSummary", refundSum.toMap());
            }
            if (!settlement.itemAccounting.isEmpty()) {
                fail.put("itemAccounting", settlement.itemAccounting);
            }
            if (settlement.hasUnresolvedShortfall()) {
                fail.put("uncertain", Boolean.TRUE);
            }
            return fail;
        }

        recordSubmittedTask(submittedTasks, questId, task, applyRes);
        if (settlement.hasUnresolvedShortfall()) {
            Map<String, Object> unc = errorMap("refund_shortfall_uncertain",
                "任务已提交，但余料退回未结清，" + refundSum.formatChineseClause());
            unc.put("uncertain", Boolean.TRUE);
            unc.put("newQuestState", applyRes.newQuestState != null ? applyRes.newQuestState : "");
            unc.put("taskCompleted", Boolean.valueOf(applyRes.taskCompleted));
            unc.put("questCompleted", Boolean.valueOf(applyRes.questCompleted));
            if (refundSum.attemptedCount > 0) {
                unc.put("refundSummary", refundSum.toMap());
            }
            if (!settlement.itemAccounting.isEmpty()) {
                unc.put("itemAccounting", settlement.itemAccounting);
            }
            return unc;
        }

        Map<String, Object> okRes = taskOkMap(applyRes);
        if (refundSum.attemptedCount > 0) {
            okRes.put("refundSummary", refundSum.toMap());
        }
        if (!settlement.itemAccounting.isEmpty()) {
            okRes.put("itemAccounting", settlement.itemAccounting);
        }
        return okRes;
    }

    private static boolean hasExplicitAccountingBreakdown(QuestTaskApplyResult res, List<EscrowEntry> escrow) {
        if (res == null || escrow == null || escrow.isEmpty()) {
            return false;
        }
        for (EscrowEntry e : escrow) {
            Integer key = Integer.valueOf(e.reqIndex);
            boolean hasConsumed = res.consumedByReqIndex != null && res.consumedByReqIndex.containsKey(key);
            boolean hasUnconsumed = res.unconsumedByReqIndex != null && res.unconsumedByReqIndex.containsKey(key);
            if (!hasConsumed && !hasUnconsumed) {
                return false;
            }
        }
        return true;
    }

    private static List<Map<String, Object>> buildUnsettledAccounting(List<EscrowEntry> escrow, String reason) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(escrow.size());
        for (EscrowEntry e : escrow) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("reqIndex", Integer.valueOf(e.reqIndex));
            m.put("key", e.key);
            m.put("displayName", e.displayName);
            m.put("extracted", Long.valueOf(e.extractedCount));
            m.put("consumed", Long.valueOf(0L));
            m.put("expectedRefund", Long.valueOf(e.extractedCount));
            m.put("refunded", Long.valueOf(0L));
            m.put("pendingShortfall", Long.valueOf(e.extractedCount));
            m.put("ok", Boolean.FALSE);
            m.put("uncertain", Boolean.TRUE);
            if (!isBlank(reason)) {
                m.put("reason", reason);
            }
            out.add(m);
        }
        return out;
    }

    /**
     * Unified non-blocking escrow conservation & remainder refund settlement shared by both synchronous
     * and late-receipt BetterQuesting task submissions.
     *
     * <p>Guarantees per-item conservation {@code extracted == consumed + refunded + pendingShortfall},
     * prevents duplicate refunds per {@code (operationId, taskSettlementKey)}, and never blocks the
     * Minecraft server main thread.
     */
    private CompletableFuture<EscrowSettlement> settleAppliedEscrowAsync(String bridgeId, List<EscrowEntry> escrow,
        QuestTaskApplyResult applyRes, CallerIdentity caller, OperationRecord opRec, String taskSettlementKey) {
        if (!claimTaskSettlement(opRec, taskSettlementKey)) {
            return CompletableFuture.completedFuture(EscrowSettlement.duplicateSkip());
        }
        final List<EscrowEntry> entries = escrow != null
            ? new ArrayList<EscrowEntry>(escrow)
            : Collections.<EscrowEntry>emptyList();
        final List<Map<String, Object>> refundedEntries = new ArrayList<Map<String, Object>>();
        final List<Map<String, Object>> itemAccounting = new ArrayList<Map<String, Object>>(entries.size());
        final int[] attempted = new int[] { 0 };
        final boolean[] allFull = new boolean[] { true };
        final boolean[] anyUncertain = new boolean[] { false };
        final long[] totals = new long[] { 0L, 0L, 0L, 0L }; // [totalReq, totalRef, totalRem, totalPendingShortfall]
        final StringBuilder breakdown = new StringBuilder();

        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (int idx = 0; idx < entries.size(); idx++) {
            final EscrowEntry e = entries.get(idx);
            chain = chain.thenCompose(ignored -> settleSingleEscrowEntryAsync(
                bridgeId, e, applyRes, caller, refundedEntries, itemAccounting,
                attempted, allFull, anyUncertain, totals, breakdown));
        }

        return chain.thenApply(ignored -> {
            RefundSummary summary = new RefundSummary(
                attempted[0],
                attempted[0] > 0 && allFull[0],
                anyUncertain[0],
                totals[0],
                totals[1],
                totals[2],
                breakdown.toString());
            return new EscrowSettlement(false, summary, refundedEntries, itemAccounting,
                totals[3], anyUncertain[0]);
        });
    }

    private CompletableFuture<Void> settleSingleEscrowEntryAsync(String bridgeId, EscrowEntry e,
        QuestTaskApplyResult applyRes, CallerIdentity caller, List<Map<String, Object>> refundedEntries,
        List<Map<String, Object>> itemAccounting, int[] attempted, boolean[] allFull, boolean[] anyUncertain,
        long[] totals, StringBuilder breakdown) {
        final long extracted = Math.max(0L, e.extractedCount);
        final long consumed;
        final long expectedRefund;
        final long receiptDiscrepancy;
        final boolean receiptUncertain;
        final String receiptReason;

        if (applyRes == null) {
            consumed = 0L;
            expectedRefund = extracted;
            receiptDiscrepancy = 0L;
            receiptUncertain = false;
            receiptReason = "";
        } else {
            Integer reqKey = Integer.valueOf(e.reqIndex);
            Long rawConsumed = applyRes.consumedByReqIndex != null ? applyRes.consumedByReqIndex.get(reqKey) : null;
            Long rawUnconsumed = applyRes.unconsumedByReqIndex != null ? applyRes.unconsumedByReqIndex.get(reqKey) : null;
            if (rawConsumed != null && rawUnconsumed != null) {
                long c = Math.max(0L, rawConsumed.longValue());
                long u = Math.max(0L, rawUnconsumed.longValue());
                if (c + u == extracted) {
                    consumed = c;
                    expectedRefund = u;
                    receiptDiscrepancy = 0L;
                    receiptUncertain = false;
                    receiptReason = "";
                } else {
                    // Never over-refund on inconsistent receipt; preserve exact discrepancy for manual audit.
                    consumed = Math.min(extracted, c);
                    long maxSafeRefund = Math.max(0L, extracted - consumed);
                    expectedRefund = Math.min(u, maxSafeRefund);
                    receiptDiscrepancy = Math.max(0L, extracted - consumed - expectedRefund);
                    receiptUncertain = true;
                    receiptReason = "BetterQuesting 回执消耗量(" + c + ")与余料(" + u + ")之和不等于提取量(" + extracted + ")";
                }
            } else if (rawUnconsumed != null) {
                expectedRefund = Math.max(0L, Math.min(extracted, rawUnconsumed.longValue()));
                consumed = Math.max(0L, extracted - expectedRefund);
                receiptDiscrepancy = 0L;
                receiptUncertain = false;
                receiptReason = "";
            } else if (rawConsumed != null) {
                consumed = Math.max(0L, Math.min(extracted, rawConsumed.longValue()));
                expectedRefund = Math.max(0L, extracted - consumed);
                receiptDiscrepancy = 0L;
                receiptUncertain = false;
                receiptReason = "";
            } else if (applyRes.ok) {
                consumed = extracted;
                expectedRefund = 0L;
                receiptDiscrepancy = 0L;
                receiptUncertain = false;
                receiptReason = "";
            } else {
                consumed = 0L;
                expectedRefund = extracted;
                receiptDiscrepancy = 0L;
                receiptUncertain = false;
                receiptReason = "";
            }
        }

        if (expectedRefund <= 0L) {
            if (receiptUncertain) {
                anyUncertain[0] = true;
                allFull[0] = false;
                totals[3] += receiptDiscrepancy;
                if (breakdown.length() > 0) breakdown.append("；");
                breakdown.append("「").append(e.displayName).append("」").append(receiptReason);
            }
            Map<String, Object> acc = new LinkedHashMap<String, Object>();
            acc.put("reqIndex", Integer.valueOf(e.reqIndex));
            acc.put("key", e.key);
            acc.put("displayName", e.displayName);
            acc.put("extracted", Long.valueOf(extracted));
            acc.put("consumed", Long.valueOf(consumed));
            acc.put("expectedRefund", Long.valueOf(0L));
            acc.put("refunded", Long.valueOf(0L));
            acc.put("pendingShortfall", Long.valueOf(receiptDiscrepancy));
            acc.put("ok", Boolean.valueOf(!receiptUncertain && receiptDiscrepancy == 0L));
            acc.put("uncertain", Boolean.valueOf(receiptUncertain));
            if (!isBlank(receiptReason)) {
                acc.put("reason", receiptReason);
            }
            itemAccounting.add(acc);
            return CompletableFuture.completedFuture(null);
        }

        attempted[0]++;
        totals[0] += expectedRefund;

        return transferAeAsync(bridgeId, "inject", e.key, expectedRefund, e.nbtBase64, caller)
            .thenAccept(refundRes -> {
                long refundedCount = refundRes.uncertain
                    ? 0L : Math.max(0L, Math.min(expectedRefund, refundRes.transferred));
                long refundRemaining = refundRes.uncertain
                    ? expectedRefund : Math.max(0L, expectedRefund - refundedCount);
                long pendingShortfall = refundRemaining + receiptDiscrepancy;
                boolean itemUncertain = refundRes.uncertain || receiptUncertain;
                boolean itemFullOk = refundRes.ok && !itemUncertain && pendingShortfall == 0L;

                totals[1] += refundedCount;
                totals[2] += refundRemaining;
                totals[3] += pendingShortfall;
                if (itemUncertain) {
                    anyUncertain[0] = true;
                    allFull[0] = false;
                } else if (!itemFullOk) {
                    allFull[0] = false;
                }

                String reason = "";
                if (!itemFullOk) {
                    if (breakdown.length() > 0) {
                        breakdown.append("；");
                    }
                    if (refundRes.uncertain) {
                        reason = "退款超时待核对" + (!isBlank(refundRes.message) ? ("：" + refundRes.message) : "");
                        breakdown.append("「").append(e.displayName).append("」应退 ").append(expectedRefund)
                            .append("（退款超时待核对）");
                    } else if (refundRemaining > 0L) {
                        reason = !isBlank(refundRes.message) ? refundRes.message : "AE 存储空间不足或拒绝注入";
                        breakdown.append("「").append(e.displayName).append("」应退 ").append(expectedRefund)
                            .append("、已退 ").append(refundedCount).append("、尚差 ").append(refundRemaining);
                    } else if (!isBlank(receiptReason)) {
                        reason = receiptReason;
                        breakdown.append("「").append(e.displayName).append("」").append(receiptReason);
                    }
                }

                Map<String, Object> rec = new LinkedHashMap<String, Object>();
                rec.put("key", e.key);
                rec.put("displayName", e.displayName);
                rec.put("requestedRefund", Long.valueOf(expectedRefund));
                rec.put("refunded", Long.valueOf(refundedCount));
                rec.put("remaining", Long.valueOf(refundRemaining));
                rec.put("ok", Boolean.valueOf(itemFullOk));
                rec.put("uncertain", Boolean.valueOf(itemUncertain));
                if (!isBlank(refundRes.message)) {
                    rec.put("message", refundRes.message);
                }
                refundedEntries.add(rec);

                Map<String, Object> acc = new LinkedHashMap<String, Object>();
                acc.put("reqIndex", Integer.valueOf(e.reqIndex));
                acc.put("key", e.key);
                acc.put("displayName", e.displayName);
                acc.put("extracted", Long.valueOf(extracted));
                acc.put("consumed", Long.valueOf(consumed));
                acc.put("expectedRefund", Long.valueOf(expectedRefund));
                acc.put("refunded", Long.valueOf(refundedCount));
                acc.put("pendingShortfall", Long.valueOf(pendingShortfall));
                acc.put("ok", Boolean.valueOf(itemFullOk));
                acc.put("uncertain", Boolean.valueOf(itemUncertain));
                if (!isBlank(reason)) {
                    acc.put("reason", reason);
                }
                itemAccounting.add(acc);

                if (!itemFullOk && ctx.logger() != null) {
                    ctx.logger().error(
                        "[ext.quest] CRITICAL: AE escrow refund incomplete for key={} extracted={} consumed={} requested={} refunded={} shortfall={} uncertain={} msg={}",
                        e.key, Long.valueOf(extracted), Long.valueOf(consumed), Long.valueOf(expectedRefund),
                        Long.valueOf(refundedCount), Long.valueOf(pendingShortfall),
                        Boolean.valueOf(itemUncertain), reason);
                }
            });
    }

    private RefundSummary refundEscrowEntries(String bridgeId, List<EscrowEntry> escrow, QuestTaskApplyResult applyRes,
        List<Map<String, Object>> refundedAll, CallerIdentity caller) {
        EscrowSettlement settlement = settleAppliedEscrowAsync(bridgeId, escrow, applyRes, caller, null, null).join();
        if (!settlement.refundedEntries.isEmpty()) {
            refundedAll.addAll(settlement.refundedEntries);
        }
        return settlement.refundSummary;
    }

    private boolean rollbackInjectedRewards(String bridgeId, List<InjectedRewardEntry> injected, CallerIdentity caller) {
        boolean allRolledBack = true;
        for (int i = injected.size() - 1; i >= 0; i--) {
            InjectedRewardEntry e = injected.get(i);
            try {
                AeTransferOutcome ext = transferAe(bridgeId, "extract", e.key, e.count, e.nbtBase64, caller);
                if (!ext.ok || ext.transferred < e.count) {
                    allRolledBack = false;
                    if (ctx.logger() != null) {
                        ctx.logger().error(
                            "[ext.quest] CRITICAL: Reward rollback extract incomplete for key={} count={} extracted={}",
                            e.key, Long.valueOf(e.count), Long.valueOf(ext.transferred));
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                allRolledBack = false;
                if (ctx.logger() != null) {
                    ctx.logger().error("[ext.quest] CRITICAL: Reward rollback extract threw for key={}", e.key, t);
                }
            }
        }
        return allRolledBack;
    }

    /**
     * Resolves incomplete prerequisite quests in topological order (prerequisites before dependents),
     * capped at {@link #MAX_CHAIN_QUESTS} total incomplete quests. Returns {@code null} if limit exceeded.
     */
    private List<String> resolveTopologicalChain(String targetQuestId, String player) throws Exception {
        List<String> order = new ArrayList<String>();
        Set<String> visited = new LinkedHashSet<String>();
        Set<String> visiting = new LinkedHashSet<String>();
        Map<String, QuestDetail> cache = new HashMap<String, QuestDetail>();

        if (!dfsPrereq(targetQuestId, player, order, visited, visiting, cache)) {
            return null;
        }
        return order;
    }

    private boolean dfsPrereq(String qId, String player, List<String> order, Set<String> visited,
        Set<String> visiting, Map<String, QuestDetail> cache) throws Exception {
        if (visited.contains(qId) || visiting.contains(qId)) {
            return true;
        }
        QuestDetail d = cache.get(qId);
        if (d == null) {
            d = fetchQuestDetail(qId, player);
            if (d == null) {
                return true;
            }
            cache.put(qId, d);
        }
        if (isCompletedState(d.state)) {
            visited.add(qId);
            return true;
        }

        visiting.add(qId);
        if (d.prereqs != null) {
            for (String pId : d.prereqs) {
                if (isBlank(pId)) continue;
                if (!dfsPrereq(pId.trim(), player, order, visited, visiting, cache)) {
                    return false;
                }
            }
        }
        visiting.remove(qId);
        visited.add(qId);

        if (order.size() >= MAX_CHAIN_QUESTS) {
            return false;
        }
        order.add(qId);
        return true;
    }

    private QuestDetail fetchQuestDetail(String questId, String player) throws Exception {
        return ctx.runOnMainThread(() -> bridge.getQuestDetailOnMainThread(questId, player))
            .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
    }

    private static List<QuestTaskDto> selectTasksToSubmit(QuestDetail detail, int requestedTaskIdx) {
        if (detail.tasks == null) {
            return Collections.emptyList();
        }
        if (requestedTaskIdx >= 0) {
            if (requestedTaskIdx >= detail.tasks.size()) {
                return null;
            }
            return Collections.singletonList(detail.tasks.get(requestedTaskIdx));
        }
        List<QuestTaskDto> out = new ArrayList<QuestTaskDto>();
        for (QuestTaskDto t : detail.tasks) {
            if (t != null && !t.completed) {
                out.add(t);
            }
        }
        return out;
    }

    // ---- AE Cross-Extension Contract Helpers ----

    private AeStockInfo queryAeStock(String bridgeId, String key, String iconKey, boolean ignoreNbt,
        CallerIdentity caller) {
        if (ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_QUERY) || isBlank(key)) {
            return new AeStockInfo(false, false, 0L, false, key);
        }
        AeStockInfo primary = invokeAeQuery(bridgeId, key, caller);
        if (primary.count > 0L || !ignoreNbt || isBlank(iconKey) || iconKey.equals(key)) {
            return primary;
        }
        AeStockInfo fallback = invokeAeQuery(bridgeId, iconKey, caller);
        return fallback.count > primary.count ? fallback : primary;
    }

    private AeStockInfo invokeAeQuery(String bridgeId, String key, CallerIdentity caller) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (!isBlank(bridgeId)) {
            req.put("bridgeId", bridgeId.trim());
        }
        req.put("key", key.trim());
        attachCallerIdentity(req, caller);
        try {
            ContractResult cr = ctx.contracts().call(CONTRACT_AE_QUERY, req, CONTRACT_TIMEOUT_MS)
                .get(mainThreadTimeoutMs, TimeUnit.MILLISECONDS);
            if (cr == null || !cr.isOk() || !(cr.getData() instanceof Map)) {
                return new AeStockInfo(false, false, 0L, false, key.trim());
            }
            Map<?, ?> data = (Map<?, ?>) cr.getData();
            boolean found = Boolean.TRUE.equals(data.get("found"));
            long count = data.get("count") instanceof Number ? ((Number) data.get("count")).longValue() : 0L;
            boolean craftable = Boolean.TRUE.equals(data.get("craftable"));
            return new AeStockInfo(true, found, Math.max(0L, count), craftable, key.trim());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.quest] ae.storage.query.v1 failed for key={}: {}", key, t.getMessage());
            }
            return new AeStockInfo(false, false, 0L, false, key.trim());
        }
    }

    private CompletableFuture<AeTransferOutcome> transferAeAsync(String bridgeId, String action, String key,
        long count, String nbtBase64, CallerIdentity caller) {
        if (count <= 0L) {
            return CompletableFuture.completedFuture(
                new AeTransferOutcome(true, false, false, 0L, 0L, nbtBase64, "", null));
        }
        if (ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_AE_TRANSFER)) {
            return CompletableFuture.completedFuture(
                new AeTransferOutcome(false, false, false, 0L, count, null, "ae.storage.transfer.v1 不可用", null));
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (!isBlank(bridgeId)) {
            req.put("bridgeId", bridgeId.trim());
        }
        req.put("action", action);
        req.put("key", key);
        req.put("count", Long.valueOf(count));
        if (!isBlank(nbtBase64)) {
            req.put("nbtBase64", nbtBase64.trim());
        }
        attachCallerIdentity(req, caller);
        long effTimeoutMs = Math.min(CONTRACT_TIMEOUT_MS, Math.max(50L, mainThreadTimeoutMs));
        try {
            CompletableFuture<ContractResult> cf = ctx.contracts().call(CONTRACT_AE_TRANSFER, req, effTimeoutMs);
            return cf.handle((cr, err) -> {
                if (err != null) {
                    Throwable cause = err instanceof java.util.concurrent.CompletionException && err.getCause() != null
                        ? err.getCause() : err;
                    if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
                    if (cause instanceof TimeoutException) {
                        return new AeTransferOutcome(false, false, true, 0L, count, null, "等待 AE 存取结果超时（待核对）", null);
                    }
                    return new AeTransferOutcome(false, false, false, 0L, count, null,
                        cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName(), null);
                }
                return parseAeTransferContractResult(cr, count);
            });
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return CompletableFuture.completedFuture(new AeTransferOutcome(false, false, false, 0L, count, null,
                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), null));
        }
    }

    private static AeTransferOutcome parseAeTransferContractResult(ContractResult cr, long count) {
        if (cr == null) {
            return new AeTransferOutcome(false, false, false, 0L, count, null, "AE 契约无响应", null);
        }
        if (!cr.isOk()) {
            String errCode = cr.getErrorCode();
            String msg = cr.getErrorMessage() != null ? cr.getErrorMessage() : "AE 契约调用失败";
            if (cr.isTimedOutAfterStart() || ErrorCodes.TIMEOUT_UNCERTAIN.equals(errCode)) {
                @SuppressWarnings("unchecked")
                CompletableFuture<ContractResult> settle = cr.getData() instanceof CompletableFuture
                    ? (CompletableFuture<ContractResult>) cr.getData()
                    : null;
                return new AeTransferOutcome(false, false, true, 0L, count, null, msg, settle);
            }
            if (ErrorCodes.TIMEOUT.equals(errCode)) {
                return new AeTransferOutcome(false, true, false, 0L, count, null, msg, null);
            }
            return new AeTransferOutcome(false, false, false, 0L, count, null, msg, null);
        }
        if (!(cr.getData() instanceof Map)) {
            return new AeTransferOutcome(false, false, false, 0L, count, null, "AE 契约返回格式异常", null);
        }
        Map<?, ?> data = (Map<?, ?>) cr.getData();
        boolean ok = Boolean.TRUE.equals(data.get("ok"));
        long remaining;
        long transferred;
        if (data.get("transferred") instanceof Number) {
            transferred = Math.max(0L, ((Number) data.get("transferred")).longValue());
            remaining = data.get("remaining") instanceof Number
                ? Math.max(0L, ((Number) data.get("remaining")).longValue())
                : Math.max(0L, count - transferred);
        } else if (data.get("remaining") instanceof Number) {
            remaining = Math.max(0L, ((Number) data.get("remaining")).longValue());
            transferred = ok ? Math.max(0L, count - remaining) : 0L;
        } else {
            transferred = ok ? count : 0L;
            remaining = ok ? 0L : count;
        }
        String retNbt = data.get("nbtBase64") != null ? String.valueOf(data.get("nbtBase64")) : null;
        String msg = data.get("message") != null ? String.valueOf(data.get("message")) : "";
        return new AeTransferOutcome(ok, false, false, transferred, remaining, retNbt, msg, null);
    }

    private AeTransferOutcome transferAe(String bridgeId, String action, String key, long count, String nbtBase64,
        CallerIdentity caller) {
        if (count <= 0L) {
            return new AeTransferOutcome(true, false, false, 0L, 0L, nbtBase64, "", null);
        }
        long effTimeoutMs = Math.min(CONTRACT_TIMEOUT_MS, Math.max(50L, mainThreadTimeoutMs));
        CompletableFuture<AeTransferOutcome> cf = transferAeAsync(bridgeId, action, key, count, nbtBase64, caller);
        try {
            return cf.get(effTimeoutMs + 2_000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException te) {
            cf.cancel(false);
            // Outer wait timed out before ContractBus could report pre-start vs in-flight -> treat conservatively as UNCERTAIN!
            return new AeTransferOutcome(false, false, true, 0L, count, null, "等待 AE 存取结果超时（待核对）", null);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return new AeTransferOutcome(false, false, false, 0L, count, null,
                t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), null);
        }
    }

    private static void attachCallerIdentity(Map<String, Object> req, CallerIdentity caller) {
        if (caller == null) return;
        req.put("player", caller.actor);
        req.put("actor", caller.actor);
        req.put("op", Boolean.valueOf(caller.op));
        req.put("role", caller.role);
        if (!isBlank(caller.guestOwner)) {
            req.put("guestOwner", caller.guestOwner);
        }
    }

    // ---- Bounded Striped Virtual Escrow Mutex Helpers (Keyed by questId) ----

    private List<ReentrantLock> tryAcquireEscrowLocks(List<String> questIds) {
        List<Integer> sortedStripes = new ArrayList<Integer>(questIds.size());
        Set<Integer> dedup = new LinkedHashSet<Integer>();
        for (String qId : questIds) {
            if (isBlank(qId)) continue;
            int stripe = (qId.trim().toLowerCase(Locale.ROOT).hashCode() & 0x7FFFFFFF) % ESCROW_LOCK_STRIPES;
            Integer boxed = Integer.valueOf(stripe);
            if (dedup.add(boxed)) {
                sortedStripes.add(boxed);
            }
        }
        Collections.sort(sortedStripes);

        List<ReentrantLock> acquired = new ArrayList<ReentrantLock>(sortedStripes.size());
        for (Integer stripe : sortedStripes) {
            ReentrantLock lock = escrowLockPool[stripe.intValue()];
            if (!lock.tryLock()) {
                releaseLocks(acquired);
                return null;
            }
            acquired.add(lock);
        }
        return acquired;
    }

    private static void releaseLocks(List<ReentrantLock> locks) {
        if (locks == null) return;
        for (int i = locks.size() - 1; i >= 0; i--) {
            ReentrantLock lock = locks.get(i);
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private static String extractGuestOwnerFromName(String name) {
        if (isBlank(name)) return "";
        String clean = name.trim();
        if (clean.toLowerCase(Locale.ROOT).startsWith("guest@") && clean.length() > 6) {
            return clean.substring(6).trim();
        }
        return "";
    }

    // ---- Static Formatting / Utility Helpers ----

    private static void recordSubmittedTask(List<Map<String, Object>> submittedTasks, String questId,
        QuestTaskDto task, QuestTaskApplyResult res) {
        Map<String, Object> row = new LinkedHashMap<String, Object>();
        row.put("questId", questId);
        row.put("taskIndex", Integer.valueOf(task.index));
        row.put("type", task.type);
        row.put("consume", Boolean.valueOf(task.consume));
        row.put("taskCompleted", Boolean.valueOf(res.taskCompleted));
        row.put("questCompleted", Boolean.valueOf(res.questCompleted));
        submittedTasks.add(row);
    }

    private static Map<String, Object> taskOkMap(QuestTaskApplyResult res) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.TRUE);
        m.put("taskCompleted", Boolean.valueOf(res.taskCompleted));
        m.put("questCompleted", Boolean.valueOf(res.questCompleted));
        m.put("newQuestState", res.newQuestState);
        return m;
    }

    private static Map<String, Object> failSubmit(String code, String message, String state,
        List<String> completedQuests, List<Map<String, Object>> submittedTasks,
        List<Map<String, Object>> refunded, Object missing) {
        Map<String, Object> m = errorMap(code, message);
        m.put("state", state != null ? state : "");
        m.put("completedQuests", completedQuests);
        m.put("submittedTasks", submittedTasks);
        m.put("refunded", refunded);
        if (missing != null) {
            m.put("missing", missing);
        }
        return m;
    }

    private static Map<String, Object> missingEntry(QuestItemRequirement req, long needed, long available) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("key", req.key != null ? req.key : "");
        m.put("iconKey", req.iconKey != null ? req.iconKey : "");
        m.put("displayName", safeLabel(req.displayName, req.key));
        m.put("needed", Long.valueOf(needed));
        m.put("available", Long.valueOf(available));
        m.put("deficit", Long.valueOf(Math.max(0L, needed - available)));
        m.put("unit", req.unit != null ? req.unit : "");
        return m;
    }

    private static Map<String, Object> errorMap(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("code", code);
        m.put("message", message != null ? message : code);
        return m;
    }

    private static boolean isCompletedState(String state) {
        return QuestGraphNode.STATE_COMPLETED.equals(state) || QuestGraphNode.STATE_UNCLAIMED.equals(state);
    }

    public static boolean isGuestPlayer(String player) {
        if (isBlank(player)) return true;
        String lower = player.trim().toLowerCase(Locale.ROOT);
        return "guest".equals(lower) || lower.startsWith("guest@") || lower.startsWith("guest:");
    }

    private static String normalizePlayer(String player) {
        return player == null ? "" : player.trim();
    }

    private static String safeLabel(String displayName, String fallback) {
        if (!isBlank(displayName)) return displayName.trim();
        return fallback != null ? fallback : "";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
