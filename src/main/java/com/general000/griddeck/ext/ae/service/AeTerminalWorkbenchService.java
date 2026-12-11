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

    public AeTerminalWorkbenchService(GridDeckContext ctx, AeWorkbenchBridge bridge, AeSettingsStore settings) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.settings = settings;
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
