package com.general000.griddeck.ext.ae.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;

/**
 * Pure-Java coordinator for AE-3 Web Crafting Terminal, Web Pattern Terminal, catalog search,
 * physical terminal access gating, and ME Interface pattern management (zero {@code appeng.*} imports).
 */
public final class AeTerminalWorkbenchService {

    public static final int MAX_WORKBENCH_TIMES = 64;

    private final GridDeckContext ctx;
    private final AeWorkbenchBridge bridge;
    private final AeSettingsStore settings;
    private final AePatternBufferStore patternBuffer;

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings) {
        this(ctx, bridge, settings, new AePatternBufferStore(ctx.dataDir(), ctx.logger()));
    }

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings,
        AePatternBufferStore patternBuffer) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.settings = settings;
        this.patternBuffer = patternBuffer;
    }

    public void shutdown() {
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
        }), 5);
    }

    public List<AeRecipeSummary> searchRecipes(final String bridgeId, final String query, final int limit)
        throws Exception {
        if (!bridge.isAvailable()) return Collections.emptyList();
        return ctx.runOnMainThread(() -> bridge.searchRecipesOnMainThread(bridgeId, query, limit, ctx.assets()))
            .get(5, TimeUnit.SECONDS);
    }

    public List<AeCatalogEntry> searchCatalog(final String bridgeId, final String query, final String stackType,
        final int limit) throws Exception {
        if (!bridge.isAvailable()) return Collections.emptyList();
        return ctx.runOnMainThread(() -> bridge.searchCatalogOnMainThread(bridgeId, query, stackType, limit, ctx.assets()))
            .get(5, TimeUnit.SECONDS);
    }

    public Map<String, Object> reloadCatalog(boolean op) {
        if (!op) {
            throw new SecurityException("仅 OP 可手动重建配方与物品目录缓存");
        }
        bridge.invalidateCatalogCache();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("reloaded", Boolean.TRUE);
        m.put("message", "已清空配方与物品目录缓存，下次检索时将自动重建");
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
        }), 5);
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
        }), 5);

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
        }), 5);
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
        }), 5);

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
        if (!patternBuffer.hasCapacity(normOwner, cleanBridge)) {
            throw new IllegalStateException("样板暂存区已满（上限 " + AePatternBufferStore.MAX_SLOTS + " 格）");
        }

        final boolean reqPhys = settings.isRequirePhysicalTerminal();
        final AeWorkbenchBridge.ExtractedPattern extracted = unwrapGet(ctx.runOnMainThread(() -> {
            AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(cleanBridge, reqPhys);
            if (!access.interfaceManageUnlocked) {
                throw new SecurityException("暂存接口样板需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
            }
            return bridge.extractPatternNbtFromSlot(cleanBridge, cleanIface, slot, ctx.assets());
        }), 5);

        if (!extracted.extracted) {
            Map<String, Object> fail = new LinkedHashMap<String, Object>();
            fail.put("stashed", Boolean.FALSE);
            fail.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
            fail.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
            fail.put("message", extracted.message);
            return fail;
        }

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

        AePatternBufferStore.BufferEntry saved;
        try {
            saved = patternBuffer.stash(normOwner, cleanBridge, entry);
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
                }), 5);
            } catch (Exception rollbackErr) {
                if (ctx.logger() != null) {
                    ctx.logger().error("[ext.ae] Pattern stash rollback failed for {} slot {}: {}",
                        cleanIface, Integer.valueOf(slot), rollbackErr.getMessage());
                }
            }
            throw storeErr;
        }

        Map<String, Object> ok = new LinkedHashMap<String, Object>();
        ok.put("stashed", Boolean.TRUE);
        ok.put("entry", saved.toPublicMap());
        ok.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
        ok.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
        ok.put("message", extracted.message);
        return ok;
    }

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
        boolean confirmed = false;
        try {
            AeWorkbenchBridge.InsertPatternOutcome outcome = unwrapGet(ctx.runOnMainThread(() -> {
                AeTerminalAccess access = bridge.inspectTerminalAccessOnMainThread(cleanBridge, reqPhys);
                if (!access.interfaceManageUnlocked) {
                    throw new SecurityException("写回样板至 ME 接口需要网络中接入在线的 ME 接口终端（或 OP 关闭严格联动）");
                }
                return bridge.insertPatternNbtToSlot(cleanBridge, cleanIface, slot, reserved.nbtBase64);
            }), 5);

            if (outcome.inserted && outcome.slot >= 0) {
                patternBuffer.confirmPop(normOwner, cleanBridge, cleanBufId);
                confirmed = true;
            } else {
                patternBuffer.abortPop(cleanBufId);
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("popped", Boolean.valueOf(confirmed));
            out.put("slot", Integer.valueOf(confirmed ? outcome.slot : -1));
            out.put("interfaceId", outcome.interfaceId);
            out.put("interfaceName", outcome.interfaceName);
            out.put("used", Integer.valueOf(patternBuffer.count(normOwner, cleanBridge)));
            out.put("capacity", Integer.valueOf(AePatternBufferStore.MAX_SLOTS));
            out.put("message", outcome.message);
            return out;
        } catch (Throwable t) {
            if (!confirmed) {
                patternBuffer.abortPop(cleanBufId);
            }
            if (t instanceof Exception) throw (Exception) t;
            throw new RuntimeException(t);
        }
    }

    private static <T> T unwrapGet(CompletableFuture<T> future, long timeoutSec) throws Exception {
        try {
            return future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof SecurityException) throw (SecurityException) cause;
            if (cause instanceof IllegalArgumentException) throw (IllegalArgumentException) cause;
            if (cause instanceof IllegalStateException) throw (IllegalStateException) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw ee;
        }
    }
}
