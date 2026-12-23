package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeCraftPlanItem;
import com.general000.griddeck.ext.ae.model.AeCraftSimResult;
import com.general000.griddeck.ext.ae.model.AeInterfaceGroup;
import com.general000.griddeck.ext.ae.model.AeOrderRecord;
import com.general000.griddeck.ext.ae.model.AePatternInfo;

/**
 * Pure-Java AE2 crafting coordinator (strictly zero {@code appeng.*} imports):
 * - Manages bounded 64-entry LRU simulation cache with 60s TTL and single-use submit consumption
 * - Enforces 15s internal async calculation timeout (Scheme A) via Core's shared daemon async pool
 * - Manages zero-subscriber hibernating CPU live push ({@code network:<bridgeId>:cpus})
 * - Persists order history via {@link AeOrderHistoryStore}
 * - Implements the public {@code ae.craft.v1} ({@code ExecutionMode.ASYNC}) cross-extension contract
 */
public final class AeCraftCoordinator {

    public static final long MIN_AMOUNT = 1L;
    public static final long MAX_AMOUNT = 10_000_000L;
    public static final int DEFAULT_MAX_CACHE_SIZE = 64;
    public static final long DEFAULT_SIM_TTL_MS = 60_000L;
    public static final long DEFAULT_SIM_TIMEOUT_MS = 15_000L;

    private static final class CachedSimulation {
        final String simId;
        final String bridgeId;
        final String targetKey;
        final String displayName;
        final String enName;
        final String iconKey;
        final String stackType;
        final String unit;
        final long amount;
        final long byteTotal;
        final boolean ignoreMissing;
        final boolean liteMode;
        final Object jobHandle;
        final long createdAt;

        CachedSimulation(String simId, AeCraftSimResult res, Object jobHandle, long createdAt) {
            this.simId = simId;
            this.bridgeId = res.bridgeId;
            this.targetKey = res.targetKey;
            this.displayName = res.displayName;
            this.enName = res.enName;
            this.iconKey = res.iconKey;
            this.stackType = res.stackType;
            this.unit = res.unit;
            this.amount = res.amount;
            this.byteTotal = res.byteTotal;
            this.ignoreMissing = res.ignoreMissing;
            this.liteMode = res.liteMode;
            this.jobHandle = jobHandle;
            this.createdAt = createdAt;
        }
    }

    private static final class InFlightSim {
        final AeCraftBridge.StartedSimulation started;
        final CompletableFuture<AeCraftSimResult> targetFuture;
        final long deadlineMs;

        InFlightSim(AeCraftBridge.StartedSimulation started, CompletableFuture<AeCraftSimResult> targetFuture,
            long deadlineMs) {
            this.started = started;
            this.targetFuture = targetFuture;
            this.deadlineMs = deadlineMs;
        }
    }

    private final GridDeckContext ctx;
    private final AeCraftBridge bridge;
    private final AeOrderHistoryStore history;
    private final AeCpuHistoryStore cpuHistory;
    private final int maxCacheSize;
    private final long simTtlMs;
    private final long simTimeoutMs;

    private final LinkedHashMap<String, CachedSimulation> simCache;
    private final List<InFlightSim> inFlight = new CopyOnWriteArrayList<InFlightSim>();
    private final Set<String> activeCpuBridgeIds = ConcurrentHashMap.newKeySet();

    private volatile boolean reaperScheduled = false;
    private volatile boolean cpuPollerScheduled = false;

    public AeCraftCoordinator(GridDeckContext ctx, AeCraftBridge bridge) {
        this(ctx, bridge, new AeOrderHistoryStore(ctx.dataDir(), ctx.logger()),
            new AeCpuHistoryStore(ctx.dataDir(), ctx.logger()),
            DEFAULT_MAX_CACHE_SIZE, DEFAULT_SIM_TTL_MS, DEFAULT_SIM_TIMEOUT_MS);
    }

    public AeCraftCoordinator(GridDeckContext ctx, AeCraftBridge bridge, AeOrderHistoryStore history,
        int maxCacheSize, long simTtlMs, long simTimeoutMs) {
        this(ctx, bridge, history, new AeCpuHistoryStore(ctx.dataDir(), ctx.logger()),
            maxCacheSize, simTtlMs, simTimeoutMs);
    }

    public AeCraftCoordinator(GridDeckContext ctx, AeCraftBridge bridge, AeOrderHistoryStore history,
        AeCpuHistoryStore cpuHistory, int maxCacheSize, long simTtlMs, long simTimeoutMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.history = history;
        this.cpuHistory = cpuHistory != null ? cpuHistory : new AeCpuHistoryStore(ctx.dataDir(), ctx.logger());
        this.maxCacheSize = Math.max(1, maxCacheSize);
        this.simTtlMs = Math.max(1000L, simTtlMs);
        this.simTimeoutMs = Math.max(200L, simTimeoutMs);
        // Access-order LinkedHashMap implements strict LRU eviction when exceeding maxCacheSize
        this.simCache = new LinkedHashMap<String, CachedSimulation>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CachedSimulation> eldest) {
                return size() > AeCraftCoordinator.this.maxCacheSize;
            }
        };
    }

    public void attachActivityListeners() {
        ctx.onTopicActivity("network:", (subTopic, subscriberCount, active) -> {
            if (subTopic == null || !subTopic.endsWith(":cpus")) return;
            String bridgeId = parseBridgeId(subTopic);
            if (bridgeId == null) return;
            updateCpuTracking(bridgeId);
        });
    }

    public void shutdown() {
        for (InFlightSim inf : inFlight) {
            if (inf.started != null && inf.started.cancellableFuture != null) {
                inf.started.cancellableFuture.cancel(true);
            }
            if (!inf.targetFuture.isDone()) {
                inf.targetFuture.complete(errorSim("扩展已关闭，合成计算已中止"));
            }
        }
        inFlight.clear();
        synchronized (simCache) {
            simCache.clear();
        }
        activeCpuBridgeIds.clear();
        stopReaperIfIdle(true);
        stopCpuPollerIfIdle(true);
        cpuHistory.flush();
    }

    public CompletableFuture<AeCraftSimResult> simulateAsync(final String bridgeId, final String key, final long amount,
        final boolean ignoreMissing, final boolean liteMode) {
        if (!bridge.isAvailable()) {
            return CompletableFuture.completedFuture(errorSim("AE2 合成桥接不可用"));
        }
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            return CompletableFuture.completedFuture(errorSim("缺少 bridgeId"));
        }
        if (key == null || key.trim().isEmpty()) {
            return CompletableFuture.completedFuture(errorSim("缺少目标物品标识 key"));
        }
        if (amount < MIN_AMOUNT || amount > MAX_AMOUNT) {
            return CompletableFuture.completedFuture(errorSim("合成数量必须在 1 到 10,000,000 之间"));
        }

        final CompletableFuture<AeCraftSimResult> out = new CompletableFuture<AeCraftSimResult>();
        final String cleanBridge = bridgeId.trim();
        final String cleanKey = key.trim();

        ctx.runOnMainThread(() -> bridge.beginSimulationOnMainThread(
            cleanBridge, cleanKey, amount, ignoreMissing, liteMode, ctx.assets()))
            .whenComplete((started, startErr) -> {
                if (startErr != null) {
                    out.complete(errorSim(rootMessage(startErr)));
                    return;
                }
                if (started == null || started.completedJobHandle == null) {
                    out.complete(errorSim("AE2 未能启动合成计算"));
                    return;
                }
                final InFlightSim inf = new InFlightSim(started, out, System.currentTimeMillis() + simTimeoutMs);
                inFlight.add(inf);
                ensureReaperRunning();

                started.completedJobHandle.whenComplete((jobHandle, calcErr) -> {
                    inFlight.remove(inf);
                    if (out.isDone()) {
                        return;
                    }
                    if (calcErr != null) {
                        out.complete(errorSim("AE2 合成计算失败: " + rootMessage(calcErr)));
                        return;
                    }
                    if (jobHandle == null) {
                        out.complete(errorSim("AE2 未返回合成计划"));
                        return;
                    }
                    ctx.runOnMainThread(() -> bridge.inspectSimulationOnMainThread(
                        cleanBridge, cleanKey, amount, ignoreMissing, liteMode, started, jobHandle, ctx.assets()))
                        .whenComplete((simRes, inspectErr) -> {
                            if (out.isDone()) return;
                            if (inspectErr != null) {
                                out.complete(errorSim("读取合成计划失败: " + rootMessage(inspectErr)));
                                return;
                            }
                            if (simRes == null) {
                                out.complete(errorSim("读取合成计划返回空结果"));
                                return;
                            }
                            if (simRes.canSubmit) {
                                String simId = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                                simRes.simId = simId;
                                putCache(new CachedSimulation(simId, simRes, jobHandle, System.currentTimeMillis()));
                            }
                            out.complete(simRes);
                        });
                });
            });

        return out;
    }

    /**
     * Synchronous wrapper used by WebSocket Text RPC handler ({@code ext.ae.craft.simulate}).
     */
    public AeCraftSimResult simulateBlocking(String bridgeId, String key, long amount, boolean ignoreMissing,
        boolean liteMode) {
        try {
            return simulateAsync(bridgeId, key, amount, ignoreMissing, liteMode)
                .get(simTimeoutMs + 2000L, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return errorSim("AE2 合成计算超时或中断: " + rootMessage(e));
        }
    }

    public Map<String, Object> submitBlocking(String bridgeId, String simId, int cpuIndex, String playerName,
        String requester) throws Exception {
        if (simId == null || simId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 simId");
        }
        CachedSimulation cached = consumeCache(simId.trim());
        if (cached == null) {
            throw new IllegalArgumentException("合成计划已过期、被淘汰或已提交，请重新计算");
        }
        if (bridgeId != null && !bridgeId.trim().isEmpty() && !cached.bridgeId.equals(bridgeId.trim())) {
            throw new IllegalArgumentException("simId 与当前 AE 网络不匹配");
        }

        AeCraftBridge.SubmitOutcome outcome = ctx.runOnMainThread(
            () -> bridge.submitJobOnMainThread(cached.bridgeId, cached.jobHandle, cpuIndex, playerName))
            .get(5, TimeUnit.SECONDS);

        AeOrderRecord rec = new AeOrderRecord();
        rec.id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        rec.ts = System.currentTimeMillis();
        rec.player = playerName != null ? playerName : "system";
        rec.requester = (requester != null && !requester.trim().isEmpty()) ? requester.trim() : "web";
        rec.bridgeId = cached.bridgeId;
        rec.key = cached.targetKey;
        rec.displayName = cached.displayName;
        rec.enName = cached.enName;
        rec.iconKey = cached.iconKey;
        rec.stackType = cached.stackType;
        rec.unit = cached.unit;
        rec.amount = cached.amount;
        rec.byteTotal = cached.byteTotal;
        rec.cpuName = outcome.cpuName;
        rec.ignoreMissing = cached.ignoreMissing;
        rec.liteMode = cached.liteMode;
        rec.status = outcome.submitted ? "submitted" : "failed";
        rec.message = outcome.message;
        history.record(rec);
        if (ctx != null) {
            ctx.recordAudit(
                "ae",
                rec.player,
                "craft.submit",
                cached.targetKey + " x" + cached.amount,
                "bridge=" + cached.bridgeId
                    + ", cpu=" + (outcome.cpuName != null && !outcome.cpuName.isEmpty() ? outcome.cpuName : "auto")
                    + ", submitted=" + outcome.submitted
                    + ", orderId=" + rec.id
                    + ", msg=" + (outcome.message != null ? outcome.message : ""));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("submitted", Boolean.valueOf(outcome.submitted));
        out.put("cpuName", outcome.cpuName);
        out.put("orderId", rec.id);
        out.put("message", outcome.message);
        return out;
    }

    public List<AeCpuInfo> listCpus(final String bridgeId) throws Exception {
        if (!bridge.isAvailable()) return Collections.emptyList();
        List<AeCpuInfo> cpus = ctx.runOnMainThread(() -> bridge.listCpusOnMainThread(bridgeId, ctx.assets()))
            .get(3, TimeUnit.SECONDS);
        if (bridgeId != null && !bridgeId.trim().isEmpty()) {
            cpuHistory.observeCpus(bridgeId, cpus, System.currentTimeMillis());
        }
        return cpus;
    }

    public boolean cancelCpu(final String bridgeId, final int cpuIndex) throws Exception {
        if (!bridge.isAvailable()) return false;
        boolean cancelled = Boolean.TRUE.equals(
            ctx.runOnMainThread(() -> Boolean.valueOf(bridge.cancelCpuOnMainThread(bridgeId, cpuIndex)))
                .get(3, TimeUnit.SECONDS));
        if (cancelled) {
            cpuHistory.markCancelled(bridgeId, cpuIndex, System.currentTimeMillis());
        }
        return cancelled;
    }

    public Map<String, Object> getCpuAnalytics(final String bridgeId, int windowHours, String statusFilter) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        if (bridge.isAvailable()) {
            try {
                listCpus(bridgeId);
            } catch (Exception ignored) {}
        }
        return cpuHistory.queryAnalytics(bridgeId, windowHours, statusFilter, System.currentTimeMillis());
    }

    public boolean toggleSuspendCpu(final String bridgeId, final int cpuIndex) throws Exception {
        if (!bridge.isAvailable()) return false;
        return Boolean.TRUE.equals(
            ctx.runOnMainThread(() -> Boolean.valueOf(bridge.toggleSuspendCpuOnMainThread(bridgeId, cpuIndex)))
                .get(3, TimeUnit.SECONDS));
    }

    public Map<String, Object> listInterfaces(final String bridgeId, final String query) throws Exception {
        List<AeInterfaceGroup> all = bridge.isAvailable()
            ? ctx.runOnMainThread(() -> bridge.listInterfacesOnMainThread(bridgeId, ctx.assets())).get(5, TimeUnit.SECONDS)
            : Collections.<AeInterfaceGroup>emptyList();

        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<AeInterfaceGroup> filtered;
        int totalPatterns = 0;

        if (q.isEmpty()) {
            filtered = all;
            for (AeInterfaceGroup g : all) {
                totalPatterns += g.patterns.size();
            }
        } else {
            filtered = new ArrayList<AeInterfaceGroup>();
            for (AeInterfaceGroup g : all) {
                boolean groupMatches = containsLower(g.name, q) || containsLower(g.rawName, q);
                if (groupMatches) {
                    filtered.add(g);
                    totalPatterns += g.patterns.size();
                } else {
                    List<AePatternInfo> matchedPatterns = new ArrayList<AePatternInfo>();
                    for (AePatternInfo p : g.patterns) {
                        if (patternMatches(p, q)) {
                            matchedPatterns.add(p);
                        }
                    }
                    if (!matchedPatterns.isEmpty()) {
                        AeInterfaceGroup copy = new AeInterfaceGroup();
                        copy.name = g.name;
                        copy.rawName = g.rawName;
                        copy.dim = g.dim;
                        copy.x = g.x;
                        copy.y = g.y;
                        copy.z = g.z;
                        copy.rows = g.rows;
                        copy.rowSize = g.rowSize;
                        copy.priority = g.priority;
                        copy.patterns = matchedPatterns;
                        filtered.add(copy);
                        totalPatterns += matchedPatterns.size();
                    }
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("groups", filtered);
        out.put("totalPatterns", Integer.valueOf(totalPatterns));
        return out;
    }

    public Map<String, Object> buildCraftTree(final String bridgeId, final String key, final long amount,
        final int maxDepth) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 合成桥接不可用");
        }
        AeCraftBridge.CraftTreeResult res = ctx.runOnMainThread(
            () -> bridge.buildCraftTreeOnMainThread(bridgeId, key, Math.max(1L, amount), maxDepth, ctx.assets()))
            .get(5, TimeUnit.SECONDS);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("root", res.root);
        out.put("truncated", Boolean.valueOf(res.truncated));
        return out;
    }

    public List<AeOrderRecord> getOrderHistory(String bridgeId, int limit) {
        return history.list(bridgeId, limit);
    }

    /**
     * Public cross-extension ASYNC contract: {@code ae.craft.v1} (Scheme A: 15s internal timeout managed here).
     */
    public CompletableFuture<ContractResult> handleCraftContract(Object payload) {
        if (!bridge.isAvailable()) {
            return CompletableFuture.completedFuture(ContractResult.error("extension_unavailable", "AE2 合成桥接不可用"));
        }
        if (!(payload instanceof Map)) {
            return CompletableFuture.completedFuture(ContractResult.error("invalid_payload", "ae.craft.v1 入参必须为 Map"));
        }
        Map<?, ?> map = (Map<?, ?>) payload;
        final String action = strOrDefault(map.get("action"), "request").toLowerCase(Locale.ROOT);
        final String key = strOrDefault(map.get("key"), "").trim();
        final long amount = longOrDefault(map.get("amount"), 1L);
        final boolean ignoreMissing = boolOrDefault(map.get("ignoreMissing"), false);
        final boolean liteMode = boolOrDefault(map.get("liteMode"), false);
        final long maxBytes = longOrDefault(map.get("maxBytes"), 0L);
        final String requester = strOrDefault(map.get("requester"), "contract");
        final String rawBridgeId = strOrDefault(map.get("bridgeId"), "").trim();

        if (key.isEmpty()) {
            return CompletableFuture.completedFuture(ContractResult.error("invalid_payload", "缺少目标物品 key"));
        }
        if (amount < MIN_AMOUNT || amount > MAX_AMOUNT) {
            return CompletableFuture.completedFuture(ContractResult.error("invalid_payload", "amount 超出允许范围 (1..10000000)"));
        }
        if (!"simulate".equals(action) && !"request".equals(action)) {
            return CompletableFuture.completedFuture(ContractResult.error("invalid_payload", "未知 action: " + action));
        }

        CompletableFuture<String> bridgeIdFuture;
        if (!rawBridgeId.isEmpty()) {
            bridgeIdFuture = CompletableFuture.completedFuture(rawBridgeId);
        } else {
            bridgeIdFuture = ctx.runOnMainThread(() -> bridge.findFirstBridgeWithPatternOnMainThread(key));
        }

        return bridgeIdFuture.thenCompose(resolvedBridge -> {
            if (resolvedBridge == null || resolvedBridge.isEmpty()) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("not_found", "未找到包含该样板的在线 AE 网络: " + key));
            }
            return simulateAsync(resolvedBridge, key, amount, ignoreMissing, liteMode).thenCompose(sim -> {
                if (sim == null) {
                    return CompletableFuture.completedFuture(ContractResult.error("internal_error", "模拟结果为空"));
                }
                if (sim.error != null && !sim.error.isEmpty()) {
                    String code = sim.error.contains("超时") ? "timeout" : "busy";
                    return CompletableFuture.completedFuture(ContractResult.error(code, sim.error));
                }

                long missingAcc = 0L;
                for (AeCraftPlanItem item : sim.plan) {
                    if (item.missing > 0L) missingAcc++;
                }
                final long missingCount = missingAcc;

                if ("simulate".equals(action)) {
                    Map<String, Object> data = new LinkedHashMap<String, Object>();
                    data.put("submitted", Boolean.FALSE);
                    data.put("simId", sim.simId);
                    data.put("bridgeId", resolvedBridge);
                    data.put("byteTotal", Long.valueOf(sim.byteTotal));
                    data.put("missingCount", Long.valueOf(missingCount));
                    data.put("canSubmit", Boolean.valueOf(sim.canSubmit));
                    data.put("message", sim.canSubmit ? "模拟通过" : "存在缺料或无空闲 CPU");
                    return CompletableFuture.completedFuture(ContractResult.ok(data));
                }

                if (maxBytes > 0L && sim.byteTotal > maxBytes) {
                    if (sim.simId != null) consumeCache(sim.simId);
                    return CompletableFuture.completedFuture(
                        ContractResult.error("invalid_payload", "所需字节 " + sim.byteTotal + " 超出 maxBytes 上限 " + maxBytes));
                }
                if (!sim.canSubmit || sim.simId == null) {
                    return CompletableFuture.completedFuture(
                        ContractResult.error("busy", missingCount > 0 ? "存在缺料，无法自动下单" : "当前没有空闲且容量足够的合成 CPU"));
                }

                final CachedSimulation cached = consumeCache(sim.simId);
                if (cached == null) {
                    return CompletableFuture.completedFuture(ContractResult.error("busy", "合成计划缓存已失效"));
                }

                return ctx.runOnMainThread(() -> bridge.submitJobOnMainThread(cached.bridgeId, cached.jobHandle, -1, requester))
                    .thenApply(outcome -> {
                        AeOrderRecord rec = new AeOrderRecord();
                        rec.id = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                        rec.ts = System.currentTimeMillis();
                        rec.player = requester;
                        rec.requester = requester;
                        rec.bridgeId = cached.bridgeId;
                        rec.key = cached.targetKey;
                        rec.displayName = cached.displayName;
                        rec.enName = cached.enName;
                        rec.iconKey = cached.iconKey;
                        rec.stackType = cached.stackType;
                        rec.unit = cached.unit;
                        rec.amount = cached.amount;
                        rec.byteTotal = cached.byteTotal;
                        rec.cpuName = outcome.cpuName;
                        rec.ignoreMissing = cached.ignoreMissing;
                        rec.liteMode = cached.liteMode;
                        rec.status = outcome.submitted ? "submitted" : "failed";
                        rec.message = outcome.message;
                        history.record(rec);
                        if (ctx != null) {
                            ctx.recordAudit(
                                "ae",
                                rec.player,
                                "craft.submit",
                                cached.targetKey + " x" + cached.amount,
                                "source=contract, bridge=" + cached.bridgeId
                                    + ", cpu=" + (outcome.cpuName != null && !outcome.cpuName.isEmpty() ? outcome.cpuName : "auto")
                                    + ", submitted=" + outcome.submitted
                                    + ", orderId=" + rec.id
                                    + ", msg=" + (outcome.message != null ? outcome.message : ""));
                        }

                        if (!outcome.submitted) {
                            return ContractResult.error("busy", outcome.message);
                        }
                        Map<String, Object> data = new LinkedHashMap<String, Object>();
                        data.put("submitted", Boolean.TRUE);
                        data.put("simId", sim.simId);
                        data.put("bridgeId", cached.bridgeId);
                        data.put("cpuName", outcome.cpuName);
                        data.put("byteTotal", Long.valueOf(sim.byteTotal));
                        data.put("missingCount", Long.valueOf(missingCount));
                        data.put("orderId", rec.id);
                        data.put("message", outcome.message);
                        return ContractResult.ok(data);
                    });
            });
        });
    }

    // ---- Cache & Reaper ----

    int getCacheSizeForTest() {
        synchronized (simCache) {
            return simCache.size();
        }
    }

    boolean hasSimInCacheForTest(String simId) {
        synchronized (simCache) {
            return simCache.containsKey(simId);
        }
    }

    private void putCache(CachedSimulation sim) {
        synchronized (simCache) {
            pruneExpiredLocked(System.currentTimeMillis());
            simCache.put(sim.simId, sim);
        }
        ensureReaperRunning();
    }

    private CachedSimulation consumeCache(String simId) {
        synchronized (simCache) {
            long now = System.currentTimeMillis();
            pruneExpiredLocked(now);
            CachedSimulation c = simCache.remove(simId);
            if (c != null && (now - c.createdAt) > simTtlMs) {
                return null;
            }
            return c;
        }
    }

    private void pruneExpiredLocked(long now) {
        Iterator<Map.Entry<String, CachedSimulation>> it = simCache.entrySet().iterator();
        while (it.hasNext()) {
            if ((now - it.next().getValue().createdAt) > simTtlMs) {
                it.remove();
            }
        }
    }

    private void sweepTimeoutsAndCache() {
        long now = System.currentTimeMillis();
        for (InFlightSim inf : inFlight) {
            if (now >= inf.deadlineMs) {
                inFlight.remove(inf);
                if (inf.started != null && inf.started.cancellableFuture != null) {
                    inf.started.cancellableFuture.cancel(true);
                }
                if (!inf.targetFuture.isDone()) {
                    inf.targetFuture.complete(errorSim(
                        "AE2 合成计算超时 (" + (simTimeoutMs / 1000L) + "s)，单人模式请按 F3+P 关闭切窗暂停，或降低数量/开启轻量模式"));
                }
            }
        }
        boolean cacheEmpty;
        synchronized (simCache) {
            pruneExpiredLocked(now);
            cacheEmpty = simCache.isEmpty();
        }
        if (inFlight.isEmpty() && cacheEmpty) {
            stopReaperIfIdle(false);
        }
    }

    private synchronized void ensureReaperRunning() {
        if (!reaperScheduled) {
            ctx.scheduleAsync("ae_craft_reaper", this::sweepTimeoutsAndCache, 250L);
            reaperScheduled = true;
        }
    }

    private synchronized void stopReaperIfIdle(boolean force) {
        if (reaperScheduled && (force || (inFlight.isEmpty() && getCacheSizeForTest() == 0))) {
            ctx.cancelTask("ae_craft_reaper");
            reaperScheduled = false;
        }
    }

    // ---- CPU Live Push with Zero-Subscriber Hibernation ----

    private void pollActiveCpus() {
        if (activeCpuBridgeIds.isEmpty() || !bridge.isAvailable()) {
            stopCpuPollerIfIdle(false);
            return;
        }
        for (String bridgeId : new ArrayList<String>(activeCpuBridgeIds)) {
            String subTopic = "network:" + bridgeId + ":cpus";
            Collection<String> subs = ctx.sessions().getSubscribers(subTopic);
            if (subs.isEmpty()) {
                activeCpuBridgeIds.remove(bridgeId);
                continue;
            }
            try {
                List<AeCpuInfo> cpus = listCpus(bridgeId);
                Map<String, Object> payload = new LinkedHashMap<String, Object>();
                payload.put("cpus", cpus);
                ctx.publishText(subTopic, "cpu.update", payload);
            } catch (Exception e) {
                ctx.logger().debug("[ext.ae] CPU poll failed for {}: {}", bridgeId, e.getMessage());
            }
        }
        if (activeCpuBridgeIds.isEmpty()) {
            stopCpuPollerIfIdle(false);
        }
    }

    private synchronized void updateCpuTracking(String bridgeId) {
        String subTopic = "network:" + bridgeId + ":cpus";
        if (!ctx.sessions().getSubscribers(subTopic).isEmpty()) {
            activeCpuBridgeIds.add(bridgeId);
            if (!cpuPollerScheduled) {
                ctx.scheduleAsync("ae_cpu_poll", this::pollActiveCpus, 1500L);
                cpuPollerScheduled = true;
            }
        } else {
            activeCpuBridgeIds.remove(bridgeId);
            stopCpuPollerIfIdle(false);
        }
    }

    private synchronized void stopCpuPollerIfIdle(boolean force) {
        if (cpuPollerScheduled && (force || activeCpuBridgeIds.isEmpty())) {
            ctx.cancelTask("ae_cpu_poll");
            cpuPollerScheduled = false;
        }
    }

    // ---- Static Utilities ----

    private static boolean patternMatches(AePatternInfo p, String q) {
        for (AePatternInfo.StackRef r : p.outputs) {
            if (stackRefMatches(r, q)) return true;
        }
        for (AePatternInfo.StackRef r : p.inputs) {
            if (stackRefMatches(r, q)) return true;
        }
        return false;
    }

    private static boolean stackRefMatches(AePatternInfo.StackRef r, String q) {
        return containsLower(r.displayName, q) || containsLower(r.enName, q) || containsLower(r.key, q);
    }

    private static boolean containsLower(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static String parseBridgeId(String subTopic) {
        if (!subTopic.startsWith("network:")) return null;
        String rest = subTopic.substring("network:".length());
        int colon = rest.indexOf(':');
        return colon > 0 ? rest.substring(0, colon) : null;
    }

    private static AeCraftSimResult errorSim(String message) {
        AeCraftSimResult r = new AeCraftSimResult();
        r.canSubmit = false;
        r.error = message;
        return r;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }

    private static String strOrDefault(Object v, String def) {
        return v == null ? def : String.valueOf(v);
    }

    private static long longOrDefault(Object v, long def) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static boolean boolOrDefault(Object v, boolean def) {
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) return Boolean.parseBoolean((String) v);
        return def;
    }
}
