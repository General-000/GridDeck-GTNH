package com.general000.griddeck.ext.ae;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.block.BlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.bridge.block.ItemBlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.TileAeBridge;
import com.general000.griddeck.ext.ae.bridge.compat.AeApiProbe;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.service.AeCraftCoordinator;
import com.general000.griddeck.ext.ae.service.AeNetworkManager;
import com.general000.griddeck.ext.ae.service.AeSettingsStore;
import com.general000.griddeck.ext.ae.service.AeTerminalWorkbenchService;
import com.general000.griddeck.ext.ae.service.AeTopologyService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import cpw.mods.fml.common.Loader;

/**
 * GridDeck AE Terminal Extension:
 * - AE-1: Read-Only storage terminal, scale profiling, delta/paged sync, {@code ae.storage.query.v1}
 * - AE-2: Remote crafting simulation/submit, CPU control, ME Interfaces, Craft Tree, {@code ae.craft.v1}
 * - AE-3: Web 3x3 Crafting Terminal, Web Pattern Terminal (Crafting + Processing), Physical Terminal Gating
 * Plugs into GridDeck Core strictly via SPI with zero modifications to {@code core/}.
 */
public final class AeExtension implements GridDeckExtension {

    private AeBridge bridge;
    private AeCraftBridge craftBridge;
    private AeWorkbenchBridge workbenchBridge;
    private AeTopologyBridge topologyBridge;
    private AeNetworkManager manager;
    private AeCraftCoordinator craftCoordinator;
    private AeSettingsStore settingsStore;
    private AeTerminalWorkbenchService workbenchService;
    private AeTopologyService topologyService;

    @Override
    public String id() {
        return "ae";
    }

    @Override
    public String displayName() {
        return "AE Terminal";
    }

    @Override
    public String version() {
        return "1.0.0-alpha.5";
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        if (reg != null && reg.isServerOnlyMode()) {
            return;
        }
        BlockAeBridge block = new BlockAeBridge(reg);
        reg.registerBlock(block, ItemBlockAeBridge.class, "ae_bridge");
        if (Loader.isModLoaded("appliedenergistics2")) {
            TileAeBridge.setRegisteredBlockRef(block);
            reg.registerTileEntity(TileAeBridge.class, "griddeck_ae_bridge");
        }
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        BridgeAnchorRegistry.configureServerOnlyMode(ctx.isServerOnlyMode(), ctx.dataDir(), ctx.logger());
        this.bridge = AeApiProbe.createBridge(ctx.logger());
        this.craftBridge = AeApiProbe.createCraftBridge(ctx.logger());
        this.workbenchBridge = AeApiProbe.createWorkbenchBridge(ctx.logger());
        this.topologyBridge = AeApiProbe.createTopologyBridge(ctx.logger());
        reportAeBridgeHealth(ctx);
        this.settingsStore = new AeSettingsStore(ctx.dataDir(), ctx.logger());
        this.manager = new AeNetworkManager(ctx, bridge);
        this.manager.attachActivityListeners();
        this.craftCoordinator = new AeCraftCoordinator(ctx, craftBridge);
        this.craftCoordinator.attachActivityListeners();
        this.workbenchService = new AeTerminalWorkbenchService(ctx, workbenchBridge, settingsStore);
        this.topologyService = new AeTopologyService(ctx, topologyBridge);

        // 4 orthogonal tier parameters (syncMode is governed strictly by L1 / MEGA rule)
        ctx.tiers().registerParams(Arrays.asList(
            ParamDescriptor.builder("deltaMs", "AE 存储刷新周期 (ms)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(4000), Integer.valueOf(1500), Integer.valueOf(500))
                .range(500, 10000)
                .build(),
            ParamDescriptor.builder("pageSize", "每页显示数量", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(120), Integer.valueOf(300), Integer.valueOf(600))
                .range(50, 1000)
                .build(),
            ParamDescriptor.builder("flowRate", "计算实时进出速率", ParamDescriptor.ParamType.BOOL)
                .presets(Boolean.FALSE, Boolean.TRUE, Boolean.TRUE)
                .build(),
            ParamDescriptor.builder("iconPreload", "图标加载策略", ParamDescriptor.ParamType.ENUM)
                .presets("viewport", "prefetch1", "eager")
                .options(Arrays.asList("viewport", "prefetch1", "eager"))
                .build()));

        // ---- AE-1 Read-Only Text RPC handlers ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> CompletableFuture.supplyAsync(() -> {
            try {
                return ContractResult.ok(manager.forceRefreshAll());
            } catch (Exception e) {
                return ContractResult.error("REFRESH_FAILED", e.getMessage());
            }
        }));

        ctx.registerHandler("networks.list", (sid, user, op, payload) -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.valueOf(bridge.isAvailable()));
            m.put("networks", manager.listNetworks());
            return m;
        });

        ctx.registerHandler("networks.rename", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String name = str(obj, "name");
            if (bridgeId == null || name == null || name.trim().isEmpty()) {
                throw new IllegalArgumentException("bridgeId 和 name 不能为空");
            }
            boolean ok = manager.renameNetwork(bridgeId, name.trim());
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("renamed", Boolean.valueOf(ok));
            return m;
        });

        ctx.registerHandler("storage.snapshot", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            Map<String, Object> snap = manager.handleSnapshotRequest(sid, bridgeId);
            snap.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return snap;
        });

        ctx.registerHandler("storage.page", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            String stackType = str(obj, "stackType");
            boolean craftableOnly = bool(obj, "craftableOnly", false);
            String sortBy = str(obj, "sortBy");
            String sortDir = str(obj, "sortDir");
            int page = intVal(obj, "page", 1);
            int pageSize = intVal(obj, "pageSize", 0);
            Map<String, Object> res = manager.handlePageRequest(
                sid, bridgeId, query, stackType, craftableOnly, sortBy, sortDir, page, pageSize);
            res.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return res;
        });

        ctx.registerHandler("terminals.status", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("terminals", manager.getTerminals(bridgeId));
            m.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return m;
        });

        ctx.registerHandler("metrics.history", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("points", manager.getMetricsHistory(bridgeId));
            return m;
        });

        // ---- AE-2 Crafting, CPU Control, ME Interfaces, Craft Tree & Order History handlers ----
        ctx.registerHandler("craft.simulate", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String key = str(obj, "key");
            long amount = longVal(obj, "amount", 1L);
            boolean ignoreMissing = bool(obj, "ignoreMissing", false);
            boolean liteMode = bool(obj, "liteMode", false);
            if (bridgeId == null || key == null) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return craftCoordinator.simulateBlocking(bridgeId, key, amount, ignoreMissing, liteMode);
        });

        ctx.registerHandler("craft.submit", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String simId = str(obj, "simId");
            int cpuIndex = intVal(obj, "cpuIndex", -1);
            if (simId == null) throw new IllegalArgumentException("缺少 simId");
            try {
                return craftCoordinator.submitBlocking(bridgeId, simId, cpuIndex, user, "web");
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "craft.submit",
                    safeAudit(bridgeId, "auto") + ":sim=" + simId,
                    "cpuIndex=" + cpuIndex + ", submitted=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("craft.tree", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String key = str(obj, "key");
            long amount = longVal(obj, "amount", 1L);
            int maxDepth = intVal(obj, "maxDepth", 8);
            if (bridgeId == null || key == null) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return craftCoordinator.buildCraftTree(bridgeId, key, amount, maxDepth);
        });

        ctx.registerHandler("cpu.status", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("cpus", craftCoordinator.listCpus(bridgeId));
            return m;
        });

        ctx.registerHandler("cpu.cancel", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            int cpuIndex = intVal(obj, "cpuIndex", -1);
            if (bridgeId == null || cpuIndex < 0) throw new IllegalArgumentException("缺少 bridgeId 或有效 cpuIndex");
            try {
                boolean cancelled = craftCoordinator.cancelCpu(bridgeId, cpuIndex);
                ctx.recordAudit(
                    "ae",
                    user,
                    "craft.cancel",
                    bridgeId + ":cpu#" + cpuIndex,
                    "cancelled=" + cancelled);
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("cancelled", Boolean.valueOf(cancelled));
                return m;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "craft.cancel",
                    bridgeId + ":cpu#" + cpuIndex,
                    "cancelled=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("cpu.suspend", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            int cpuIndex = intVal(obj, "cpuIndex", -1);
            if (bridgeId == null || cpuIndex < 0) throw new IllegalArgumentException("缺少 bridgeId 或有效 cpuIndex");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("suspended", Boolean.valueOf(craftCoordinator.toggleSuspendCpu(bridgeId, cpuIndex)));
            return m;
        });

        ctx.registerHandler("interfaces.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            return craftCoordinator.listInterfaces(bridgeId, query);
        });

        ctx.registerHandler("orders.history", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            int limit = intVal(obj, "limit", 50);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("orders", craftCoordinator.getOrderHistory(bridgeId, limit));
            return m;
        });

        // ---- AE-3 Web Crafting Terminal, Pattern Terminal, Catalog & Terminal Gating handlers ----
        ctx.registerHandler("settings.get", (sid, user, op, payload) -> workbenchService.getSettings());

        ctx.registerHandler("settings.set", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            boolean reqPhys = bool(obj, "requirePhysicalTerminal", true);
            return workbenchService.setSettings(op, reqPhys);
        });

        ctx.registerHandler("workbench.preview", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            return workbenchService.previewWorkbench(bridgeId, parseSlots(obj.get("slots")));
        });

        ctx.registerHandler("workbench.craft", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            int times = intVal(obj, "times", 1);
            try {
                AeWorkbenchCraftResult res = workbenchService.craftWorkbench(bridgeId, parseSlots(obj.get("slots")), times);
                String outKey = (res != null && res.output != null) ? safeAudit(res.output.key, "workbench") : "workbench";
                ctx.recordAudit(
                    "ae",
                    user,
                    "workbench.craft",
                    bridgeId + ":" + outKey,
                    "times=" + times + ", produced=" + (res != null ? res.totalProduced : 0L)
                        + ", ok=" + (res != null && res.ok));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "workbench.craft",
                    bridgeId + ":workbench",
                    "times=" + times + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("workbench.recipes", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            int limit = intVal(obj, "limit", 30);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("recipes", workbenchService.searchRecipes(bridgeId, query, limit));
            return m;
        });

        ctx.registerHandler("catalog.search", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            String stackType = str(obj, "stackType");
            int limit = intVal(obj, "limit", 40);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("entries", workbenchService.searchCatalog(bridgeId, query, stackType, limit));
            return m;
        });

        ctx.registerHandler("catalog.reload", (sid, user, op, payload) -> workbenchService.reloadCatalog(op));

        ctx.registerHandler("pattern.encode", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String mode = str(obj, "mode");
            boolean substitute = bool(obj, "substitute", false);
            boolean beSubstitute = bool(obj, "beSubstitute", false);
            String destination = str(obj, "destination");
            String interfaceId = str(obj, "interfaceId");
            List<AeWorkbenchBridge.SlotInput> ins = parseSlots(obj.get("inputs"));
            List<AeWorkbenchBridge.SlotInput> outs = parseSlots(obj.get("outputs"));
            try {
                AePatternEncodeResult res = workbenchService.encodePattern(
                    bridgeId, mode, ins, outs, substitute, beSubstitute, destination, interfaceId, user);
                String ifaceRef = (res != null && res.interfaceId != null && !res.interfaceId.isEmpty())
                    ? res.interfaceId : safeAudit(interfaceId, safeAudit(destination, "storage"));
                String target = ifaceRef + (res != null && res.slot >= 0 ? ("#" + res.slot) : "");
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    target,
                    "op=encode, bridge=" + bridgeId + ", mode=" + safeAudit(mode, "processing")
                        + ", dest=" + safeAudit(res != null ? res.destination : destination, "storage")
                        + ", encoded=" + (res != null && res.encoded)
                        + ", msg=" + safeAudit(res != null ? res.message : null, ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    safeAudit(interfaceId, safeAudit(destination, "storage")),
                    "op=encode, bridge=" + bridgeId + ", encoded=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("interfaces.remove_pattern", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String interfaceId = str(obj, "interfaceId");
            int slot = intVal(obj, "slot", -1);
            boolean clearToBlank = bool(obj, "clearToBlank", false);
            if (bridgeId == null || interfaceId == null || slot < 0) {
                throw new IllegalArgumentException("缺少 bridgeId、interfaceId 或有效 slot");
            }
            try {
                Map<String, Object> res = workbenchService.removeInterfacePattern(bridgeId, interfaceId, slot, clearToBlank);
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.delete",
                    interfaceId + "#" + slot,
                    "op=remove, bridge=" + bridgeId + ", clearToBlank=" + clearToBlank
                        + ", removed=" + res.get("removed")
                        + ", returnedToStorage=" + res.get("returnedToStorage"));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.delete",
                    interfaceId + "#" + slot,
                    "op=remove, bridge=" + bridgeId + ", removed=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        // ---- Wave 2: Multi-Network Overview, Fluid Trend, Essentia Aspect, CPU Analytics, Pattern Buffer & Topology ----
        ctx.registerHandler("storage.overview", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            List<String> bridgeIds = parseStringList(obj.get("bridgeIds"));
            String mode = str(obj, "mode");
            return manager.getStorageOverview(bridgeIds, mode);
        });

        ctx.registerHandler("fluids.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            return manager.listFluids(bridgeId, query);
        });

        ctx.registerHandler("fluids.pin", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String key = str(obj, "key");
            boolean pinned = bool(obj, "pinned", true);
            if (bridgeId == null || key == null) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return manager.pinFluid(bridgeId, key, pinned);
        });

        ctx.registerHandler("fluids.history", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            List<String> keys = parseStringList(obj.get("keys"));
            return manager.getFluidHistory(bridgeId, keys);
        });

        ctx.registerHandler("essentia.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            String filter = str(obj, "filter");
            return manager.listEssentia(bridgeId, query, filter);
        });

        ctx.registerHandler("cpu.analytics", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            int windowHours = intVal(obj, "windowHours", 24);
            String statusFilter = str(obj, "statusFilter");
            return craftCoordinator.getCpuAnalytics(bridgeId, windowHours, statusFilter);
        });

        ctx.registerHandler("pattern.overwrite", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String interfaceId = str(obj, "interfaceId");
            int slot = intVal(obj, "slot", -1);
            if (bridgeId == null || interfaceId == null || slot < 0) {
                throw new IllegalArgumentException("缺少 bridgeId、interfaceId 或有效 slot");
            }
            String mode = str(obj, "mode");
            boolean allowSubstitute = obj.has("allowSubstitute")
                ? bool(obj, "allowSubstitute", false) : bool(obj, "substitute", false);
            boolean beSubstitute = bool(obj, "beSubstitute", false);
            List<AeWorkbenchBridge.SlotInput> ins = parseSlots(obj.get("inputs"));
            List<AeWorkbenchBridge.SlotInput> outs = parseSlots(obj.get("outputs"));
            try {
                AePatternEncodeResult res = workbenchService.overwritePattern(
                    bridgeId, interfaceId, slot, mode, ins, outs, allowSubstitute, beSubstitute, user);
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    interfaceId + "#" + slot,
                    "op=overwrite, bridge=" + bridgeId + ", mode=" + safeAudit(mode, "processing")
                        + ", encoded=" + (res != null && res.encoded)
                        + ", msg=" + safeAudit(res != null ? res.message : null, ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    interfaceId + "#" + slot,
                    "op=overwrite, bridge=" + bridgeId + ", encoded=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("pattern.swap", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String srcInterfaceId = str(obj, "srcInterfaceId");
            int srcSlot = intVal(obj, "srcSlot", -1);
            String dstInterfaceId = str(obj, "dstInterfaceId");
            int dstSlot = intVal(obj, "dstSlot", -1);
            if (bridgeId == null || srcInterfaceId == null || dstInterfaceId == null || srcSlot < 0 || dstSlot < 0) {
                throw new IllegalArgumentException("缺少 bridgeId、源/目标接口或有效槽位");
            }
            String target = srcInterfaceId + "#" + srcSlot + " <-> " + dstInterfaceId + "#" + dstSlot;
            try {
                Map<String, Object> res = workbenchService.swapInterfacePatternSlots(
                    bridgeId, srcInterfaceId, srcSlot, dstInterfaceId, dstSlot);
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.swap",
                    target,
                    "bridge=" + bridgeId + ", swapped=" + res.get("swapped")
                        + ", msg=" + safeAudit(res.get("message"), ""));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.swap",
                    target,
                    "bridge=" + bridgeId + ", swapped=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("pattern.buffer.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            return workbenchService.listPatternBuffer(user, bridgeId);
        });

        ctx.registerHandler("pattern.buffer.stash", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String interfaceId = str(obj, "interfaceId");
            int slot = intVal(obj, "slot", -1);
            if (bridgeId == null || interfaceId == null || slot < 0) {
                throw new IllegalArgumentException("缺少 bridgeId、interfaceId 或有效 slot");
            }
            try {
                Map<String, Object> res = workbenchService.stashPatternToBuffer(user, bridgeId, interfaceId, slot);
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.delete",
                    interfaceId + "#" + slot,
                    "op=buffer.stash, bridge=" + bridgeId + ", stashed=" + res.get("stashed"));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.delete",
                    interfaceId + "#" + slot,
                    "op=buffer.stash, bridge=" + bridgeId + ", stashed=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("pattern.buffer.pop", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            String bufferId = str(obj, "bufferId");
            String interfaceId = str(obj, "interfaceId");
            int slot = intVal(obj, "slot", -1);
            if (bridgeId == null || bufferId == null || interfaceId == null) {
                throw new IllegalArgumentException("缺少 bridgeId、bufferId 或 interfaceId");
            }
            try {
                Map<String, Object> res = workbenchService.popPatternFromBuffer(user, bridgeId, bufferId, interfaceId, slot);
                Object outSlot = res.get("slot");
                String slotStr = outSlot != null ? String.valueOf(outSlot) : String.valueOf(slot);
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    interfaceId + "#" + slotStr,
                    "op=buffer.pop, bridge=" + bridgeId + ", bufferId=" + bufferId + ", popped=" + res.get("popped"));
                return res;
            } catch (Exception e) {
                ctx.recordAudit(
                    "ae",
                    user,
                    "pattern.write",
                    interfaceId + "#" + slot,
                    "op=buffer.pop, bridge=" + bridgeId + ", bufferId=" + bufferId + ", popped=false, error="
                        + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                throw e;
            }
        });

        ctx.registerHandler("topology.snapshot", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            return topologyService.getSnapshot(bridgeId);
        });

        // ---- Public Cross-Extension Contracts ----
        // 1. Read-only contract: ae.storage.query.v1 (MAIN_THREAD)
        ctx.contracts().provide("storage.query", 1, ExecutionMode.MAIN_THREAD, payload -> {
            String bridgeId = null;
            String key = null;
            if (payload instanceof Map) {
                Object b = ((Map<?, ?>) payload).get("bridgeId");
                Object k = ((Map<?, ?>) payload).get("key");
                if (b != null) bridgeId = String.valueOf(b);
                if (k != null) key = String.valueOf(k);
            } else if (payload instanceof String) {
                key = (String) payload;
            }
            return CompletableFuture.completedFuture(ContractResult.ok(manager.queryStorageOnMainThread(bridgeId, key)));
        });

        // 2. Write contract: ae.craft.v1 (ASYNC, Scheme A: 15s internal timeout managed in AeCraftCoordinator)
        ctx.contracts().provide("craft", 1, ExecutionMode.ASYNC, payload -> craftCoordinator.handleCraftContract(payload));

        // 3. Read-only contract: ae.power.query.v1 (MAIN_THREAD, for cross-extension Power Monitor)
        ctx.contracts().provide("power.query", 1, ExecutionMode.MAIN_THREAD,
            payload -> CompletableFuture.completedFuture(ContractResult.ok(manager.queryPowerOnMainThread(payload))));

        // 4. Storage transfer contract: ae.storage.transfer.v1 (MAIN_THREAD, for Questbook Escrow / Rewards & AI Withdraw)
        ctx.contracts().provideWithContext("storage.transfer", 1, ExecutionMode.MAIN_THREAD, (callCtx, payload) -> {
            if (!(payload instanceof Map)) {
                return CompletableFuture.completedFuture(ContractResult.error("INVALID_PAYLOAD", "Expected Map payload"));
            }
            Map<?, ?> mp = (Map<?, ?>) payload;
            String bId = mp.get("bridgeId") != null ? String.valueOf(mp.get("bridgeId")) : null;
            String action = mp.get("action") != null ? String.valueOf(mp.get("action")) : "extract";
            String key = mp.get("key") != null ? String.valueOf(mp.get("key")) : null;
            long cnt = mp.get("count") instanceof Number ? ((Number) mp.get("count")).longValue() : 1L;
            String nbtB64 = mp.get("nbtBase64") != null ? String.valueOf(mp.get("nbtBase64")) : null;
            String callerExt = (callCtx != null && callCtx.callerExtId() != null && !callCtx.callerExtId().isEmpty())
                ? callCtx.callerExtId() : "contract";
            String actor = resolveTransferActor(mp, callerExt);
            boolean isExtract = "extract".equalsIgnoreCase(action);
            boolean isInject = "inject".equalsIgnoreCase(action);
            try {
                Map<String, Object> res = workbenchBridge.transferStorageOnMainThread(bId, action, key, cnt, nbtB64);
                if (isExtract || isInject) {
                    ctx.recordAudit(
                        "ae",
                        actor,
                        isExtract ? "withdraw" : "deposit",
                        safeAudit(key, "unknown") + " x" + cnt,
                        "bridge=" + safeAudit(bId, "auto")
                            + ", caller=" + callerExt
                            + ", transferred=" + (res != null ? res.get("transferred") : Integer.valueOf(0))
                            + ", ok=" + (res != null ? res.get("ok") : Boolean.FALSE));
                }
                return CompletableFuture.completedFuture(ContractResult.ok(res));
            } catch (Exception e) {
                if (isExtract || isInject) {
                    ctx.recordAudit(
                        "ae",
                        actor,
                        isExtract ? "withdraw" : "deposit",
                        safeAudit(key, "unknown") + " x" + cnt,
                        "bridge=" + safeAudit(bId, "auto")
                            + ", caller=" + callerExt
                            + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                }
                return CompletableFuture.completedFuture(ContractResult.error("TRANSFER_FAILED", e.getMessage()));
            }
        });
    }

    private void reportAeBridgeHealth(GridDeckContext ctx) {
        boolean baseOk = bridge != null && bridge.isAvailable();
        boolean craftOk = craftBridge != null && craftBridge.isAvailable();
        boolean wbOk = workbenchBridge != null && workbenchBridge.isAvailable();
        boolean topoOk = topologyBridge != null && topologyBridge.isAvailable();
        String status;
        String detail;
        if (baseOk && craftOk && wbOk && topoOk) {
            status = "ACTIVE";
            detail = ctx.isServerOnlyMode()
                ? "AE2 serverOnlyMode anchorless world-scan active (storage, crafting, workbench/pattern & topology bridges ready; no ae_bridge block required)"
                : "AE2 storage, crafting, workbench/pattern & topology bridges active";
        } else if (baseOk || craftOk || wbOk || topoOk) {
            status = "FALLBACK";
            detail = "Partial AE2 bridges (storage=" + baseOk + ", craft=" + craftOk
                + ", workbench=" + wbOk + ", topology=" + topoOk + ")";
        } else {
            status = "FAILED";
            detail = "appliedenergistics2 not loaded or API probe failed; running fallback bridges";
        }
        ctx.reportBridgeHealth("ae2", status, AeApiProbe.detectAe2ModVersion(), detail);
    }

    private static String resolveTransferActor(Map<?, ?> mp, String callerExt) {
        Object p = mp.get("player");
        if (p == null) p = mp.get("actor");
        if (p == null) p = mp.get("username");
        if (p != null) {
            String s = String.valueOf(p).trim();
            if (!s.isEmpty()) return s;
        }
        return "ext:" + callerExt;
    }

    private static String safeAudit(Object val, String def) {
        if (val == null) return def;
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? def : s;
    }

    @Override
    public void onDisable() {
        if (workbenchService != null) {
            workbenchService.shutdown();
            workbenchService = null;
        }
        if (craftCoordinator != null) {
            craftCoordinator.shutdown();
            craftCoordinator = null;
        }
        if (manager != null) {
            manager.shutdown();
            manager = null;
        }
        topologyService = null;
        topologyBridge = null;
        workbenchBridge = null;
        craftBridge = null;
        bridge = null;
        settingsStore = null;
        if (BridgeAnchorRegistry.isServerOnlyDiscoveryEnabled()) {
            BridgeAnchorRegistry.configureServerOnlyMode(false, null, null);
        }
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("ae.terminal");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        if (bridge != null) caps.addAll(bridge.probedCapabilities());
        if (craftBridge != null) caps.addAll(craftBridge.probedCapabilities());
        if (workbenchBridge != null) caps.addAll(workbenchBridge.probedCapabilities());
        if (topologyBridge != null) caps.addAll(topologyBridge.probedCapabilities());
        return caps;
    }

    private static List<String> parseStringList(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<String> out = new ArrayList<String>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || item.isJsonNull()) continue;
            String s = item.getAsString();
            if (s != null && !s.trim().isEmpty()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static List<AeWorkbenchBridge.SlotInput> parseSlots(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<AeWorkbenchBridge.SlotInput> out = new ArrayList<AeWorkbenchBridge.SlotInput>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String key = str(o, "key");
            if (key == null || key.trim().isEmpty()) continue;
            int slot = intVal(o, "slot", out.size());
            long count = longVal(o, "count", 1L);
            out.add(new AeWorkbenchBridge.SlotInput(slot, key.trim(), count));
        }
        return out;
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static boolean bool(JsonObject obj, String key, boolean def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsBoolean() : def;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
    }

    private static long longVal(JsonObject obj, String key, long def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : def;
    }
}
