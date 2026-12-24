package com.general000.griddeck.ext.ae.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;

/**
 * Pure-Java coordinator for AE-3 Web Crafting Terminal, Web Pattern Terminal, off-main-thread catalog search,
 * physical terminal access gating, and timeout-safe ME Interface pattern buffer management (zero {@code appeng.*} imports).
 */
public final class AeTerminalWorkbenchService {

    public static final int MAX_WORKBENCH_TIMES = 64;

    private static final int OP_PENDING = 0;
    private static final int OP_STARTED = 1;
    private static final int OP_TIMED_OUT = 2;

    private static final long DEFAULT_MAIN_THREAD_TIMEOUT_MS = 5_000L;
    private static final long DEFAULT_RECONCILE_TIMEOUT_MS = 15_000L;
    private static final int CATALOG_SLICE_ITEMS = 256;

    private final GridDeckContext ctx;
    private final AeWorkbenchBridge bridge;
    private final AeSettingsStore settings;
    private final AePatternBufferStore patternBuffer;
    private final long mainThreadTimeoutMs;
    private final long reconcileTimeoutMs;

    private final Object catalogFutureLock = new Object();
    private volatile CompletableFuture<Void> catalogBuildFuture;

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings) {
        this(ctx, bridge, settings, new AePatternBufferStore(ctx.dataDir(), ctx.logger()));
    }

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings,
        AePatternBufferStore patternBuffer) {
        this(ctx, bridge, settings, patternBuffer, DEFAULT_MAIN_THREAD_TIMEOUT_MS, DEFAULT_RECONCILE_TIMEOUT_MS);
    }

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings,
        AePatternBufferStore patternBuffer, long mainThreadTimeoutMs, long reconcileTimeoutMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.settings = settings;
        this.patternBuffer = patternBuffer;
        this.mainThreadTimeoutMs = Math.max(20L, mainThreadTimeoutMs);
        this.reconcileTimeoutMs = Math.max(50L, reconcileTimeoutMs);
    }

    public void shutdown() {
        synchronized (catalogFutureLock) {
            if (catalogBuildFuture != null && !catalogBuildFuture.isDone()) {
                catalogBuildFuture.cancel(false);
            }
            catalogBuildFuture = null;
        }
        ctx.cancelTask("ae_catalog_build");
        bridge.invalidateCatalogCache();
    }

    public Map<String, Object> getSettings() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("requirePhysicalTerminal", Boolean.valueOf(settings.isRequirePhysicalTerminal()));
        return m;
    }

    public Map<String, Object> setSettings(boolean op, boolean requirePhysicalTerminal) {
        if (!op) {
            throw new SecurityException("仅 OP 可修改实体终端联动设置");
        }
        settings.setRequirePhysicalTerminal(requirePhysicalTerminal);
        return getSettings();
    }

    public AeTerminalAccess getTerminalAccess(final String bridgeId) throws Exception {
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        if (!bridge.isAvailable()) {
            return AeTerminalAccess.evaluate(reqPhys, 0, 0, 0, 0, 0L);
        }
        return ctx.runOnMainThread(() -> bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys))
            .get(3, TimeUnit.SECONDS);
    }

    public AeWorkbenchPreview previewWorkbench(final String bridgeId, final List<AeWorkbenchBridge.SlotInput> slots)
        throws Exception {
        if (!bridge.isAvailable()) {
            AeWorkbenchPreview p = new AeWorkbenchPreview();
            p.valid = false;
            p.error = "AE2 工作台桥接不可用";
            return p;
        }
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        return ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.craftingUnlocked) {
                AeWorkbenchPreview locked = new AeWorkbenchPreview();
                locked.valid = false;
                locked.error = "该 AE 网络未检测到在线的 ME 合成终端（请接入通电且有频道的 ME 合成终端，或由 OP 关闭严格联动）";
                return locked;
            }
            return bridge.previewWorkbenchOnMainThread(bridgeId, slots, ctx.assets());
        }).get(3, TimeUnit.SECONDS);
    }

    public AeWorkbenchCraftResult craftWorkbench(final String bridgeId, final List<AeWorkbenchBridge.SlotInput> slots,
        final int times) throws Exception {
        if (times < 1 || times > MAX_WORKBENCH_TIMES) {
            throw new IllegalArgumentException("单次工作台合成次数必须在 1 到 " + MAX_WORKBENCH_TIMES + " 之间（大批量请写样板交给合成 CPU）");
        }
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 工作台桥接不可用");
        }
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        return unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.craftingUnlocked) {
                throw new SecurityException("该 AE 网络未接入在线的 ME 合成终端，已拒绝合成操作");
            }
            return bridge.craftWorkbenchOnMainThread(bridgeId, slots, times, ctx.assets());
        }), mainThreadTimeoutMs);
    }

    public List<AeRecipeSummary> searchRecipes(final String bridgeId, final String query, final int limit)
        throws Exception {
        if (!bridge.isAvailable()) return Collections.emptyList();
        if (!bridge.supportsOffThreadCatalogSearch()) {
            return ctx.runOnMainThread(() -> bridge.searchRecipesOnMainThread(bridgeId, query, limit, ctx.assets()))
                .get(5, TimeUnit.SECONDS);
        }
        ensureCatalogReady();
        Map<String, AeWorkbenchBridge.MeStockBrief> stock = ctx.runOnMainThread(
            () -> bridge.snapshotMeStockForRecipesOnMainThread(bridgeId)).get(3, TimeUnit.SECONDS);
        // Execute full recipe search & scoring completely OFF the server main thread!
        return bridge.searchRecipesOffThread(stock, query, limit, ctx.assets());
    }

    public List<AeCatalogEntry> searchCatalog(final String bridgeId, final String query, final String stackType,
        final int limit) throws Exception {
        if (!bridge.isAvailable()) return Collections.emptyList();
        if (!bridge.supportsOffThreadCatalogSearch()) {
            return ctx.runOnMainThread(() -> bridge.searchCatalogOnMainThread(bridgeId, query, stackType, limit, ctx.assets()))
                .get(5, TimeUnit.SECONDS);
        }
        ensureCatalogReady();
        List<AeCatalogEntry> meEntries = ctx.runOnMainThread(
            () -> bridge.readMeCatalogEntriesOnMainThread(bridgeId, query, stackType, limit, ctx.assets()))
            .get(3, TimeUnit.SECONDS);
        // Merge & search global catalog completely OFF the server main thread!
        return bridge.searchCatalogOffThread(meEntries, query, stackType, limit, ctx.assets());
    }

    private void ensureCatalogReady() throws Exception {
        if (bridge.isCatalogReady()) {
            return;
        }
        CompletableFuture<Void> fut;
        synchronized (catalogFutureLock) {
            if (bridge.isCatalogReady()) {
                return;
            }
            if (catalogBuildFuture == null || catalogBuildFuture.isCompletedExceptionally() || catalogBuildFuture.isCancelled()) {
                final CompletableFuture<Void> created = new CompletableFuture<Void>();
                catalogBuildFuture = created;
                ctx.scheduleTickSliced("ae_catalog_build", new TickSliceJob() {
                    @Override
                    public boolean runSlice(long budgetNanos) {
                        try {
                            long deadline = System.nanoTime() + Math.max(250_000L, budgetNanos);
                            boolean done;
                            do {
                                done = bridge.buildCatalogSlice(CATALOG_SLICE_ITEMS);
                            } while (!done && System.nanoTime() < deadline);
                            if (done) {
                                created.complete(null);
                                return true;
                            }
                            return false;
                        } catch (Throwable t) {
                            AeGuard.rethrowIfFatal(t);
                            created.completeExceptionally(t);
                            return true;
                        }
                    }
                });
            }
            fut = catalogBuildFuture;
        }
        try {
            fut.get(4, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            // Still indexing smoothly across ticks; return ME-only results for this call without stalling main thread
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.ae] Catalog sliced build still in progress; serving partial results.");
            }
        }
    }

    public Map<String, Object> reloadCatalog(boolean op) {
        if (!op) {
            throw new SecurityException("仅 OP 可手动重建配方与物品目录缓存");
        }
        synchronized (catalogFutureLock) {
            if (catalogBuildFuture != null && !catalogBuildFuture.isDone()) {
                catalogBuildFuture.cancel(false);
            }
            catalogBuildFuture = null;
        }
        ctx.cancelTask("ae_catalog_build");
        bridge.invalidateCatalogCache();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("reloaded", Boolean.TRUE);
        m.put("message", "已清空配方与物品目录缓存，下次检索时将分片重建");
        return m;
    }

    public AePatternEncodeResult encodePattern(final String bridgeId, final String mode,
        final List<AeWorkbenchBridge.SlotInput> inputs, final List<AeWorkbenchBridge.SlotInput> outputs,
        final boolean substitute, final boolean beSubstitute, final String destination, final String interfaceId,
        final String author) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 样板编码桥接不可用");
        }
        final String cleanMode = "crafting".equalsIgnoreCase(mode) ? "crafting" : "processing";
        final String cleanDest = "interface".equalsIgnoreCase(destination) ? "interface" : "storage";
        final boolean reqPhys = settings.isRequirePhysicalTerminal();

        return unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.patternUnlocked) {
                throw new SecurityException("该 AE 网络未接入在线的 ME 样板终端，已拒绝编码样板");
            }
            if ("interface".equals(cleanDest) && !access.interfaceManageUnlocked) {
                throw new SecurityException("直塞样板至 ME 接口需要网络中接入在线的 ME 接口终端（或改为存入 ME 存储 / OP 关闭严格联动）");
            }
            int maxInputs = access.patternExUnlocked ? 18 : 9;
            int maxOutputs = access.patternExUnlocked ? 6 : 3;
            if ("processing".equals(cleanMode)) {
                if (inputs != null && inputs.size() > maxInputs) {
                    throw new IllegalArgumentException("当前样板终端最多支持 " + maxInputs + " 个原料槽（接入扩展样板终端可解锁 18 槽）");
                }
                if (outputs != null && outputs.size() > maxOutputs) {
                    throw new IllegalArgumentException("当前样板终端最多支持 " + maxOutputs + " 个产物槽（接入扩展样板终端可解锁 6 槽）");
                }
            }
            return bridge.encodePatternOnMainThread(
                bridgeId, cleanMode, inputs, outputs, substitute, beSubstitute, cleanDest, interfaceId, author, ctx.assets());
        }), mainThreadTimeoutMs);
    }

    public Map<String, Object> removeInterfacePattern(final String bridgeId, final String interfaceId, final int slot,
        final boolean clearToBlank) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 接口桥接不可用");
        }
        if (interfaceId == null || interfaceId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少目标接口 interfaceId");
        }
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        AeWorkbenchBridge.RemovePatternOutcome outcome = unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.interfaceManageUnlocked) {
                throw new SecurityException("移出或洗白接口样板需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
            }
            return bridge.removeInterfacePatternOnMainThread(bridgeId, interfaceId.trim(), slot, clearToBlank);
        }), mainThreadTimeoutMs);

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("removed", Boolean.valueOf(outcome.removed));
        m.put("returnedToStorage", Boolean.valueOf(outcome.returnedToStorage));
        m.put("message", outcome.message);
        return m;
    }

    public AePatternEncodeResult overwritePattern(final String bridgeId, final String interfaceId, final int slot,
        final String mode, final List<AeWorkbenchBridge.SlotInput> inputs,
        final List<AeWorkbenchBridge.SlotInput> outputs, final boolean allowSubstitute, final boolean beSubstitute,
        final String author) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 样板编码桥接不可用");
        }
        if (interfaceId == null || interfaceId.trim().isEmpty() || slot < 0) {
            throw new IllegalArgumentException("缺少有效的 interfaceId 或 slot");
        }
        final String cleanMode = "crafting".equalsIgnoreCase(mode) ? "crafting" : "processing";
        final boolean reqPhys = settings.isRequirePhysicalTerminal();

        return unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.patternUnlocked) {
                throw new SecurityException("该 AE 网络未接入在线的 ME 样板终端，已拒绝覆写样板");
            }
            if (!access.interfaceManageUnlocked) {
                throw new SecurityException("原地覆写接口样板需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
            }
            int maxInputs = access.patternExUnlocked ? 18 : 9;
            int maxOutputs = access.patternExUnlocked ? 6 : 3;
            if ("processing".equals(cleanMode)) {
                if (inputs != null && inputs.size() > maxInputs) {
                    throw new IllegalArgumentException("当前样板终端最多支持 " + maxInputs + " 个原料槽");
                }
                if (outputs != null && outputs.size() > maxOutputs) {
                    throw new IllegalArgumentException("当前样板终端最多支持 " + maxOutputs + " 个产物槽");
                }
            }
            return bridge.overwritePatternInSlot(
                bridgeId, interfaceId.trim(), slot, cleanMode, inputs, outputs, allowSubstitute, beSubstitute,
                author, ctx.assets());
        }), mainThreadTimeoutMs);
    }

    public Map<String, Object> swapInterfacePatternSlots(final String bridgeId, final String srcInterfaceId,
        final int srcSlot, final String dstInterfaceId, final int dstSlot) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 接口桥接不可用");
        }
        if (srcInterfaceId == null || srcInterfaceId.trim().isEmpty()
            || dstInterfaceId == null || dstInterfaceId.trim().isEmpty()
            || srcSlot < 0 || dstSlot < 0) {
            throw new IllegalArgumentException("缺少有效的源/目标接口或槽位编号");
        }
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        AeWorkbenchBridge.SwapOutcome outcome = unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(bridgeId, reqPhys);
            if (!access.interfaceManageUnlocked) {
                throw new SecurityException("移动或对调接口样板需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
            }
            return bridge.swapInterfacePatternSlots(
                bridgeId, srcInterfaceId.trim(), srcSlot, dstInterfaceId.trim(), dstSlot);
        }), mainThreadTimeoutMs);

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("swapped", Boolean.valueOf(outcome.swapped));
        m.put("message", outcome.message);
        return m;
    }

    public Map<String, Object> listPatternBuffer(String owner, String bridgeId) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String normOwner = AePatternBufferStore.normalizeOwner(owner);
        String cleanBridge = bridgeId.trim();
        List<Map<String, Object>> entries = patternBuffer.listPublic(normOwner, cleanBridge);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("bridgeId", cleanBridge);
        out.put("owner", normOwner);
        out.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
        out.put("used", Integer.valueOf(entries.size()));
        out.put("entries", entries);
        return out;
    }

    /**
     * Timeout-race-safe physical pattern stash:
     * 1. Pre-reserves 1 buffer capacity slot BEFORE touching main thread (prevents 53/54 concurrent overflow).
     * 2. Guards main-thread {@code IInventory} mutation with {@link AtomicInteger} CAS ({@code 0=PENDING, 1=STARTED, 2=TIMED_OUT}).
     * 3. If caller times out after {@code STARTED}, reconciles instead of dropping the extracted pattern!
     */
    public Map<String, Object> stashPatternToBuffer(final String owner, final String bridgeId,
        final String interfaceId, final int slot) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 接口桥接不可用");
        }
        if (bridgeId == null || bridgeId.trim().isEmpty()
            || interfaceId == null || interfaceId.trim().isEmpty() || slot < 0) {
            throw new IllegalArgumentException("缺少有效的 bridgeId、interfaceId 或 slot");
        }
        final String normOwner = AePatternBufferStore.normalizeOwner(owner);
        final String cleanBridge = bridgeId.trim();
        final String cleanIface = interfaceId.trim();

        // Reserve stash capacity atomically BEFORE scheduling main-thread extraction
        if (!patternBuffer.reserveStashSlot(normOwner, cleanBridge)) {
            throw new IllegalStateException("样板暂存区已满（上限 " + AePatternBufferStore.MAX_SLOTS + " 格）");
        }

        boolean reservationHeld = true;
        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        final AtomicInteger state = new AtomicInteger(OP_PENDING);

        try {
            final CompletableFuture<AeWorkbenchBridge.ExtractedPattern> future = ctx.runOnMainThread(() -> {
                if (!state.compareAndSet(OP_PENDING, OP_STARTED)) {
                    return AeWorkbenchBridge.ExtractedPattern.fail("主线程执行前已超时中止");
                }
                AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(cleanBridge, reqPhys);
                if (!access.interfaceManageUnlocked) {
                    throw new SecurityException("暂存接口样板需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
                }
                return bridge.extractPatternNbtFromSlot(cleanBridge, cleanIface, slot, ctx.assets());
            });

            AeWorkbenchBridge.ExtractedPattern extracted;
            try {
                extracted = unwrapGet(future, mainThreadTimeoutMs);
            } catch (TimeoutException te) {
                if (state.compareAndSet(OP_PENDING, OP_TIMED_OUT)) {
                    // Main-thread lambda never started -> safe to abort cleanly without touching IInventory
                    throw new IllegalStateException("暂存样板等待主线程超时，已安全中止，原接口样板未变动", te);
                }
                // Main-thread lambda ALREADY started mutating IInventory -> MUST wait/reconcile so pattern is NEVER lost!
                try {
                    extracted = unwrapGet(future, reconcileTimeoutMs);
                } catch (TimeoutException te2) {
                    // Transfer slot reservation ownership to async completion callback so late extraction is still persisted!
                    reservationHeld = false;
                    future.whenComplete((lateExtracted, lateErr) -> {
                        if (lateErr == null && lateExtracted != null && lateExtracted.extracted) {
                            try {
                                commitExtractedToBufferWithRollback(normOwner, cleanBridge, cleanIface, slot, lateExtracted);
                            } catch (Throwable commitErr) {
                                AeGuard.warnOnce(ctx.logger(), "stash.lateCommit",
                                    "Late stash reconciliation commit failed", commitErr);
                            }
                        } else {
                            patternBuffer.releaseStashSlot(normOwner, cleanBridge);
                        }
                    });
                    throw new IllegalStateException("主线程正在提取接口样板，后台将自动完成入库以防丢失，请稍后刷新", te2);
                }
            }

            if (extracted == null || !extracted.extracted) {
                Map<String, Object> fail = new LinkedHashMap<String, Object>();
                fail.put("stashed", Boolean.FALSE);
                fail.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
                fail.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
                fail.put("message", extracted != null ? extracted.message : "样板提取失败");
                return fail;
            }

            // Consumes reserved slot inside commitExtractedToBufferWithRollback
            reservationHeld = false;
            AePatternBufferStore.BufferEntry saved = commitExtractedToBufferWithRollback(
                normOwner, cleanBridge, cleanIface, slot, extracted);

            Map<String, Object> ok = new LinkedHashMap<String, Object>();
            ok.put("stashed", Boolean.TRUE);
            ok.put("entry", saved.toPublicMap());
            ok.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
            ok.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
            ok.put("message", extracted.message);
            return ok;
        } finally {
            if (reservationHeld) {
                patternBuffer.releaseStashSlot(normOwner, cleanBridge);
            }
        }
    }

    private AePatternBufferStore.BufferEntry commitExtractedToBufferWithRollback(String normOwner, String cleanBridge,
        String cleanIface, int slot, AeWorkbenchBridge.ExtractedPattern extracted) {
        AePatternBufferStore.BufferEntry entry = new AePatternBufferStore.BufferEntry();
        entry.nbtBase64 = extracted.nbtBase64;
        entry.craftable = extracted.craftable;
        entry.primaryOutputName = extracted.primaryOutputName;
        entry.primaryOutputKey = extracted.primaryOutputKey;
        entry.primaryOutputIconKey = extracted.primaryOutputIconKey;
        entry.sourceInterfaceId = extracted.sourceInterfaceId;
        entry.sourceInterfaceName = extracted.sourceInterfaceName;
        entry.sourceSlot = extracted.sourceSlot;
        entry.inputs = extracted.inputs;
        entry.outputs = extracted.outputs;
        entry.stashedAt = System.currentTimeMillis();

        try {
            return patternBuffer.commitReservedStash(normOwner, cleanBridge, entry);
        } catch (RuntimeException storeErr) {
            // Atomic rollback: reinsert pattern back into original slot (or any empty slot) so zero patterns are lost!
            try {
                unwrapGet(ctx.runOnMainThread(() -> {
                    AeWorkbenchBridge.InsertPatternOutcome rb = bridge.insertPatternNbtToSlot(
                        cleanBridge, cleanIface, slot, extracted.nbtBase64);
                    if (!rb.inserted) {
                        rb = bridge.insertPatternNbtToSlot(cleanBridge, cleanIface, -1, extracted.nbtBase64);
                    }
                    return rb;
                }), mainThreadTimeoutMs);
            } catch (Exception rollbackErr) {
                if (ctx.logger() != null) {
                    ctx.logger().error("[ext.ae] Pattern stash rollback failed for {} slot {}: {}",
                        cleanIface, Integer.valueOf(slot), rollbackErr.getMessage());
                }
            }
            throw storeErr;
        }
    }

    /**
     * Timeout-race-safe physical pattern pop:
     * 1. Guards main-thread {@code IInventory} insertion with {@link AtomicInteger} CAS ({@code 0=PENDING, 1=STARTED, 2=TIMED_OUT}).
     * 2. On caller timeout: ONLY aborts reservation if {@code CAS(0, 2)} wins (main thread never started);
     *    if already {@code STARTED (1)}, waits/reconciles instead of aborting so a popped pattern can NEVER be duplicated!
     */
    public Map<String, Object> popPatternFromBuffer(final String owner, final String bridgeId, final String bufferId,
        final String interfaceId, final int slot) throws Exception {
        if (!bridge.isAvailable()) {
            throw new IllegalStateException("AE2 接口桥接不可用");
        }
        if (bridgeId == null || bridgeId.trim().isEmpty()
            || bufferId == null || bufferId.trim().isEmpty()
            || interfaceId == null || interfaceId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId、bufferId 或 interfaceId");
        }
        final String normOwner = AePatternBufferStore.normalizeOwner(owner);
        final String cleanBridge = bridgeId.trim();
        final String cleanBufId = bufferId.trim();
        final String cleanIface = interfaceId.trim();

        final AePatternBufferStore.BufferEntry reserved = patternBuffer.reserveForPop(normOwner, cleanBridge, cleanBufId);
        if (reserved == null) {
            throw new IllegalArgumentException("未找到指定的暂存样板: " + cleanBufId);
        }

        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        final AtomicInteger state = new AtomicInteger(OP_PENDING);
        boolean physicallyInserted = false;
        boolean confirmed = false;
        boolean deferredToAsync = false;

        try {
            final CompletableFuture<AeWorkbenchBridge.InsertPatternOutcome> future = ctx.runOnMainThread(() -> {
                if (!state.compareAndSet(OP_PENDING, OP_STARTED)) {
                    return new AeWorkbenchBridge.InsertPatternOutcome(false, -1, cleanIface, "", "主线程执行前已超时中止");
                }
                AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(cleanBridge, reqPhys);
                if (!access.interfaceManageUnlocked) {
                    throw new SecurityException("写回样板至 ME 接口需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
                }
                return bridge.insertPatternNbtToSlot(cleanBridge, cleanIface, slot, reserved.nbtBase64);
            });

            AeWorkbenchBridge.InsertPatternOutcome outcome;
            try {
                outcome = unwrapGet(future, mainThreadTimeoutMs);
            } catch (TimeoutException te) {
                if (state.compareAndSet(OP_PENDING, OP_TIMED_OUT)) {
                    // Main thread never started -> safe to abort reservation; lambda will see TIMED_OUT and no-op!
                    patternBuffer.abortPop(cleanBufId);
                    throw new IllegalStateException("写回 ME 接口等待主线程超时，已安全中止（暂存样板保留完好）", te);
                }
                // Main thread ALREADY started mutating IInventory -> MUST wait/reconcile instead of aborting!
                try {
                    outcome = unwrapGet(future, reconcileTimeoutMs);
                } catch (TimeoutException te2) {
                    // Keep cleanBufId locked in inFlightPopIds and reconcile asynchronously upon completion!
                    deferredToAsync = true;
                    future.whenComplete((lateOutcome, lateErr) -> {
                        if (lateErr == null && lateOutcome != null && lateOutcome.inserted && lateOutcome.slot >= 0) {
                            try {
                                patternBuffer.confirmPop(normOwner, cleanBridge, cleanBufId);
                            } catch (Throwable confirmErr) {
                                AeGuard.warnOnce(ctx.logger(), "pop.lateConfirm",
                                    "Late pop reconciliation confirmPop failed", confirmErr);
                            }
                        } else {
                            patternBuffer.abortPop(cleanBufId);
                        }
                    });
                    throw new IllegalStateException("主线程正在写入接口，已保持暂存锁以防复制，请稍后刷新", te2);
                }
            }

            if (outcome != null && outcome.inserted && outcome.slot >= 0) {
                physicallyInserted = true;
                patternBuffer.confirmPop(normOwner, cleanBridge, cleanBufId);
                confirmed = true;
            } else {
                patternBuffer.abortPop(cleanBufId);
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("popped", Boolean.valueOf(confirmed));
            out.put("slot", Integer.valueOf(confirmed ? outcome.slot : -1));
            out.put("interfaceId", outcome != null ? outcome.interfaceId : cleanIface);
            out.put("interfaceName", outcome != null ? outcome.interfaceName : "");
            out.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
            out.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
            out.put("message", outcome != null ? outcome.message : "样板写回失败");
            return out;
        } catch (Throwable t) {
            AeGuard.rethrowIfFatal(t);
            if (!physicallyInserted && !confirmed && !deferredToAsync) {
                patternBuffer.abortPop(cleanBufId);
            }
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        }
    }

    private static <T> T unwrapGet(CompletableFuture<T> future, long timeoutMs) throws Exception {
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof VirtualMachineError) throw (VirtualMachineError) cause;
            if (cause instanceof SecurityException) throw (SecurityException) cause;
            if (cause instanceof IllegalArgumentException) throw (IllegalArgumentException) cause;
            if (cause instanceof IllegalStateException) throw (IllegalStateException) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw ee;
        }
    }
}
