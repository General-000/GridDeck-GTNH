package com.general000.griddeck.ext.ae;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.block.BlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;
import com.general000.griddeck.ext.ae.bridge.block.ItemBlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.TileAeBridge;
import com.general000.griddeck.ext.ae.bridge.compat.AeApiProbe;
import com.general000.griddeck.ext.ae.model.AeOrderRecord;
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
 * - AE-1: Read-Only storage terminal, scale profiling, delta/paged sync, {@code ae.storage.query.v1}, {@code ae.storage.query_batch.v1}
 * - AE-2: Remote crafting simulation/submit, CPU control, ME Interfaces, Craft Tree, {@code ae.craft.v1}
 * - AE-3: Web 3x3 Crafting Terminal, Web Pattern Terminal (Crafting + Processing), Physical Terminal Gating
 * - Declarative {@link AccessMode} + permanent strict multiplayer network ACL across all RPCs and contracts.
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
        return "2.6.0";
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
        AeBridge b = AeApiProbe.createBridge(ctx.logger());
        AeCraftBridge cb = AeApiProbe.createCraftBridge(ctx.logger());
        AeWorkbenchBridge wb = AeApiProbe.createWorkbenchBridge(ctx.logger());
        AeTopologyBridge tb = AeApiProbe.createTopologyBridge(ctx.logger());
        enableWithBridges(ctx, b, cb, wb, tb);
    }

    void enableWithBridges(GridDeckContext ctx, AeBridge b, AeCraftBridge cb, AeWorkbenchBridge wb,
        AeTopologyBridge tb) {
        this.bridge = b;
        this.craftBridge = cb;
        this.workbenchBridge = wb;
        this.topologyBridge = tb;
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

        // ---- Ops Refresh Contract ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> CompletableFuture.supplyAsync(() -> {
            try {
                return ContractResult.ok(manager.forceRefreshAll());
            } catch (Exception e) {
                return ContractResult.error("REFRESH_FAILED", e.getMessage());
            }
        }));

        // ---- AE-1 Storage & Network RPC Handlers ----
        ctx.registerHandler("networks.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.valueOf(bridge.isAvailable()));
            m.put("networks", manager.listNetworksForSession(sid));
            return m;
        });

        ctx.registerHandler("networks.rename", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String name = JsonParams.str(obj, "name");
            if (name == null || name.trim().isEmpty()) {
                throw new IllegalArgumentException("bridgeId 和 name 不能为空");
            }
            boolean ok = manager.renameNetwork(bridgeId, name.trim());
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("renamed", Boolean.valueOf(ok));
            return m;
        });

        ctx.registerHandler("storage.snapshot", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            Map<String, Object> snap = manager.handleSnapshotRequest(sid, bridgeId);
            snap.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return snap;
        });

        ctx.registerHandler("storage.page", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            String stackType = JsonParams.str(obj, "stackType");
            boolean craftableOnly = JsonParams.boolVal(obj, "craftableOnly", false);
            String sortBy = JsonParams.str(obj, "sortBy");
            String sortDir = JsonParams.str(obj, "sortDir");
            int page = JsonParams.intVal(obj, "page", 1);
            int pageSize = JsonParams.intVal(obj, "pageSize", 0);
            Map<String, Object> res = manager.handlePageRequest(
                sid, bridgeId, query, stackType, craftableOnly, sortBy, sortDir, page, pageSize);
            res.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return res;
        });

        ctx.registerHandler("terminals.status", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("terminals", manager.getTerminals(bridgeId));
            m.put("terminalAccess", workbenchService.getTerminalAccess(bridgeId));
            return m;
        });

        ctx.registerHandler("metrics.history", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("points", manager.getMetricsHistory(bridgeId));
            return m;
        });

        // ---- AE-2 Crafting, CPU Control, ME Interfaces, Craft Tree & Order History Handlers ----
        ctx.registerHandler("craft.simulate", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String key = JsonParams.str(obj, "key");
            long amount = JsonParams.longVal(obj, "amount", 1L);
            boolean ignoreMissing = JsonParams.boolVal(obj, "ignoreMissing", false);
            boolean liteMode = JsonParams.boolVal(obj, "liteMode", false);
            if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return craftCoordinator.simulateBlocking(bridgeId, key, amount, ignoreMissing, liteMode, user);
        });

        ctx.registerHandler("craft.submit", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String rawBridgeId = JsonParams.str(obj, "bridgeId");
            String bridgeId = (rawBridgeId != null && !rawBridgeId.trim().isEmpty())
                ? requireNetworkAccess(ctx, sid, rawBridgeId, true) : null;
            String simId = JsonParams.str(obj, "simId");
            int cpuIndex = JsonParams.intVal(obj, "cpuIndex", -1);
            if (simId == null || simId.trim().isEmpty()) throw new IllegalArgumentException("缺少 simId");
            try {
                return craftCoordinator.submitBlocking(sid, bridgeId, simId, cpuIndex, user, op, "web");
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

        ctx.registerHandler("craft.tree", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String key = JsonParams.str(obj, "key");
            long amount = JsonParams.longVal(obj, "amount", 1L);
            int maxDepth = JsonParams.intVal(obj, "maxDepth", 8);
            if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return craftCoordinator.buildCraftTree(bridgeId, key, amount, maxDepth);
        });

        ctx.registerHandler("cpu.status", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("cpus", craftCoordinator.listCpus(bridgeId));
            return m;
        });

        ctx.registerHandler("cpu.cancel", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            int cpuIndex = JsonParams.intVal(obj, "cpuIndex", -1);
            if (cpuIndex < 0) throw new IllegalArgumentException("缺少 bridgeId 或有效 cpuIndex");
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

        ctx.registerHandler("cpu.suspend", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            int cpuIndex = JsonParams.intVal(obj, "cpuIndex", -1);
            if (cpuIndex < 0) throw new IllegalArgumentException("缺少 bridgeId 或有效 cpuIndex");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("suspended", Boolean.valueOf(craftCoordinator.toggleSuspendCpu(bridgeId, cpuIndex)));
            return m;
        });

        ctx.registerHandler("interfaces.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            return craftCoordinator.listInterfaces(bridgeId, query);
        });

        ctx.registerHandler("orders.history", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String rawBridgeId = JsonParams.str(obj, "bridgeId");
            int limit = JsonParams.intVal(obj, "limit", 50);
            List<AeOrderRecord> orders;
            if (rawBridgeId != null && !rawBridgeId.trim().isEmpty()) {
                String cleanBridge = requireNetworkAccess(ctx, sid, rawBridgeId, false);
                orders = craftCoordinator.getOrderHistory(cleanBridge, limit);
            } else {
                List<AeOrderRecord> all = craftCoordinator.getOrderHistory(null, Math.max(limit, 200));
                List<AeOrderRecord> filtered = new ArrayList<AeOrderRecord>();
                int cap = Math.max(1, Math.min(200, limit <= 0 ? 50 : limit));
                for (AeOrderRecord r : all) {
                    if (r != null && r.bridgeId != null && ctx.canAccessNetwork(sid, r.bridgeId, false)) {
                        filtered.add(r);
                        if (filtered.size() >= cap) break;
                    }
                }
                orders = filtered;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("orders", orders);
            return m;
        });

        // ---- AE-3 Web Crafting Terminal, Pattern Terminal, Catalog & Terminal Gating Handlers ----
        ctx.registerHandler("settings.get", AccessMode.READ_ONLY, (sid, user, op, payload) -> workbenchService.getSettings());

        ctx.registerHandler("settings.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            boolean reqPhys = JsonParams.boolVal(obj, "requirePhysicalTerminal", true);
            return workbenchService.setSettings(op, reqPhys);
        });

        ctx.registerHandler("workbench.preview", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            return workbenchService.previewWorkbench(bridgeId, parseSlots(obj.get("slots")));
        });

        ctx.registerHandler("workbench.craft", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            int times = JsonParams.intVal(obj, "times", 1);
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

        ctx.registerHandler("workbench.recipes", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            int limit = JsonParams.intVal(obj, "limit", 30);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("recipes", workbenchService.searchRecipes(bridgeId, query, limit));
            return m;
        });

        ctx.registerHandler("catalog.search", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            String stackType = JsonParams.str(obj, "stackType");
            int limit = JsonParams.intVal(obj, "limit", 40);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("entries", workbenchService.searchCatalog(bridgeId, query, stackType, limit));
            return m;
        });

        ctx.registerHandler("catalog.reload", AccessMode.ADMIN_OP,
            (sid, user, op, payload) -> workbenchService.reloadCatalog(op));

        ctx.registerHandler("pattern.encode", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String mode = JsonParams.str(obj, "mode");
            boolean substitute = JsonParams.boolVal(obj, "substitute", false);
            boolean beSubstitute = JsonParams.boolVal(obj, "beSubstitute", false);
            String destination = JsonParams.str(obj, "destination");
            String interfaceId = JsonParams.str(obj, "interfaceId");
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

        ctx.registerHandler("interfaces.remove_pattern", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String interfaceId = JsonParams.str(obj, "interfaceId");
            int slot = JsonParams.intVal(obj, "slot", -1);
            boolean clearToBlank = JsonParams.boolVal(obj, "clearToBlank", false);
            if (interfaceId == null || interfaceId.trim().isEmpty() || slot < 0) {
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
        ctx.registerHandler("storage.overview", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            List<String> bridgeIds = JsonParams.strList(obj, "bridgeIds");
            String mode = JsonParams.str(obj, "mode");
            return manager.getStorageOverviewForSession(sid, bridgeIds, mode);
        });

        ctx.registerHandler("fluids.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            return manager.listFluids(bridgeId, query);
        });

        ctx.registerHandler("fluids.pin", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String key = JsonParams.str(obj, "key");
            boolean pinned = JsonParams.boolVal(obj, "pinned", true);
            if (key == null || key.trim().isEmpty()) throw new IllegalArgumentException("缺少 bridgeId 或 key");
            return manager.pinFluid(bridgeId, key, pinned);
        });

        ctx.registerHandler("fluids.history", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            List<String> keys = JsonParams.strList(obj, "keys");
            return manager.getFluidHistory(bridgeId, keys);
        });

        ctx.registerHandler("essentia.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            String query = JsonParams.str(obj, "query");
            String filter = JsonParams.str(obj, "filter");
            return manager.listEssentia(bridgeId, query, filter);
        });

        ctx.registerHandler("cpu.analytics", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            int windowHours = JsonParams.intVal(obj, "windowHours", 24);
            String statusFilter = JsonParams.str(obj, "statusFilter");
            return craftCoordinator.getCpuAnalytics(bridgeId, windowHours, statusFilter);
        });

        ctx.registerHandler("pattern.overwrite", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String interfaceId = JsonParams.str(obj, "interfaceId");
            int slot = JsonParams.intVal(obj, "slot", -1);
            if (interfaceId == null || interfaceId.trim().isEmpty() || slot < 0) {
                throw new IllegalArgumentException("缺少 bridgeId、interfaceId 或有效 slot");
            }
            String mode = JsonParams.str(obj, "mode");
            boolean allowSubstitute = obj.has("allowSubstitute")
                ? JsonParams.boolVal(obj, "allowSubstitute", false)
                : JsonParams.boolVal(obj, "substitute", false);
            boolean beSubstitute = JsonParams.boolVal(obj, "beSubstitute", false);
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

        ctx.registerHandler("pattern.swap", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String srcInterfaceId = JsonParams.str(obj, "srcInterfaceId");
            int srcSlot = JsonParams.intVal(obj, "srcSlot", -1);
            String dstInterfaceId = JsonParams.str(obj, "dstInterfaceId");
            int dstSlot = JsonParams.intVal(obj, "dstSlot", -1);
            if (srcInterfaceId == null || srcInterfaceId.trim().isEmpty()
                || dstInterfaceId == null || dstInterfaceId.trim().isEmpty()
                || srcSlot < 0 || dstSlot < 0) {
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

        ctx.registerHandler("pattern.buffer.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            return workbenchService.listPatternBuffer(user, bridgeId);
        });

        ctx.registerHandler("pattern.buffer.stash", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String interfaceId = JsonParams.str(obj, "interfaceId");
            int slot = JsonParams.intVal(obj, "slot", -1);
            if (interfaceId == null || interfaceId.trim().isEmpty() || slot < 0) {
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

        ctx.registerHandler("pattern.buffer.pop", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), true);
            String bufferId = JsonParams.str(obj, "bufferId");
            String interfaceId = JsonParams.str(obj, "interfaceId");
            int slot = JsonParams.intVal(obj, "slot", -1);
            if (bufferId == null || bufferId.trim().isEmpty()
                || interfaceId == null || interfaceId.trim().isEmpty()) {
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

        ctx.registerHandler("topology.snapshot", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String bridgeId = requireNetworkAccess(ctx, sid, JsonParams.str(obj, "bridgeId"), false);
            return topologyService.getSnapshot(bridgeId);
        });

        // ---- Public Cross-Extension Contracts (Strict Actor ACL Enforced) ----
        // 1. Read-only contract: ae.storage.query.v1 (MAIN_THREAD)
        ctx.contracts().provide("storage.query", 1, ExecutionMode.MAIN_THREAD, payload -> {
            if (!(payload instanceof Map)) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("FORBIDDEN", "ae.storage.query.v1 必须传入包含身份信息的 Map 参数"));
            }
            Map<?, ?> mp = (Map<?, ?>) payload;
            String bridgeId = mapStr(mp, "bridgeId");
            String key = mapStr(mp, "key");
            String actor = extractActor(mp);
            boolean op = mapBool(mp, "op", false);
            String role = mapStrOrDefault(mp, "role", op ? "OP" : "OWNER");
            String guestOwner = mapStrOrDefault(mp, "guestOwner", "");
            return CompletableFuture.completedFuture(
                manager.queryStorageContractOnMainThread(bridgeId, key, actor, op, role, guestOwner));
        });

        // 2. NEW Batch Read-only contract: ae.storage.query_batch.v1 (MAIN_THREAD)
        ctx.contracts().provide("storage.query_batch", 1, ExecutionMode.MAIN_THREAD, payload -> {
            if (!(payload instanceof Map)) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("INVALID_PAYLOAD", "ae.storage.query_batch.v1 必须传入 Map 参数"));
            }
            Map<?, ?> mp = (Map<?, ?>) payload;
            String bridgeId = mapStr(mp, "bridgeId");
            List<String> keys = extractStringList(mp.get("keys"));
            String actor = extractActor(mp);
            boolean op = mapBool(mp, "op", false);
            String role = mapStrOrDefault(mp, "role", op ? "OP" : "OWNER");
            String guestOwner = mapStrOrDefault(mp, "guestOwner", "");
            return CompletableFuture.completedFuture(
                manager.queryStorageBatchContractOnMainThread(bridgeId, keys, actor, op, role, guestOwner));
        });

        // 3. Write contract: ae.craft.v1 (ASYNC, Scheme A: 15s internal timeout + strict write ACL)
        ctx.contracts().provide("craft", 1, ExecutionMode.ASYNC, payload -> craftCoordinator.handleCraftContract(payload));

        // 4. Read-only contract: ae.power.query.v1 (MAIN_THREAD, for cross-extension Power Monitor)
        ctx.contracts().provide("power.query", 1, ExecutionMode.MAIN_THREAD,
            payload -> CompletableFuture.completedFuture(ContractResult.ok(manager.queryPowerOnMainThread(payload))));

        // 5. Storage transfer contract: ae.storage.transfer.v1 (MAIN_THREAD, strict write ACL + explicit bridgeId)
        ctx.contracts().provideWithContext("storage.transfer", 1, ExecutionMode.MAIN_THREAD, (callCtx, payload) -> {
            if (!(payload instanceof Map)) {
                return CompletableFuture.completedFuture(ContractResult.error("INVALID_PAYLOAD", "Expected Map payload"));
            }
            Map<?, ?> mp = (Map<?, ?>) payload;
            String bId = mapStr(mp, "bridgeId");
            if (bId == null || bId.trim().isEmpty()) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("INVALID_PAYLOAD", "ae.storage.transfer.v1 必须指定非空 bridgeId"));
            }
            String cleanBridge = bId.trim();
            String action = mapStrOrDefault(mp, "action", "");
            String key = mapStr(mp, "key");
            long cnt = mapLong(mp, "count", 0L);
            String nbtB64 = mapStr(mp, "nbtBase64");
            String callerExt = (callCtx != null && callCtx.callerExtId() != null && !callCtx.callerExtId().isEmpty())
                ? callCtx.callerExtId() : "contract";
            String actor = extractActor(mp);
            boolean op = mapBool(mp, "op", false);
            String role = mapStrOrDefault(mp, "role", op ? "OP" : "OWNER");
            String guestOwner = mapStrOrDefault(mp, "guestOwner", "");

            if (!op && actor.isEmpty()) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("FORBIDDEN", "缺少有效操作身份 (actor/player/op)"));
            }
            if (!ctx.canAccessNetworkByActor(actor, op, role, guestOwner, cleanBridge, true)) {
                String auditActor = !actor.isEmpty() ? actor : ("ext:" + callerExt);
                ctx.recordAudit(
                    "ae",
                    auditActor,
                    "transfer.denied",
                    cleanBridge + ":" + safeAudit(key, "unknown"),
                    "action=" + safeAudit(action, "") + ", caller=" + callerExt + ", role=" + role);
                return CompletableFuture.completedFuture(
                    ContractResult.error("FORBIDDEN", "无权操作 AE 网络: " + cleanBridge));
            }

            String auditActor = !actor.isEmpty() ? actor : ("ext:" + callerExt);
            Map<String, Object> invalid = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
                cleanBridge, action, key, cnt, nbtB64);
            if (invalid != null) {
                return CompletableFuture.completedFuture(ContractResult.ok(invalid));
            }
            boolean isExtract = "extract".equalsIgnoreCase(action.trim());
            boolean isInject = "inject".equalsIgnoreCase(action.trim());
            try {
                Map<String, Object> res = workbenchBridge.transferStorageOnMainThread(
                    cleanBridge, action, key, cnt, nbtB64);
                if ((isExtract || isInject) && res != null && Boolean.TRUE.equals(res.get("ok"))) {
                    manager.invalidateSnapshotCache(cleanBridge);
                }
                if (isExtract || isInject) {
                    ctx.recordAudit(
                        "ae",
                        auditActor,
                        isExtract ? "withdraw" : "deposit",
                        safeAudit(key, "unknown") + " x" + cnt,
                        "bridge=" + cleanBridge
                            + ", caller=" + callerExt
                            + ", transferred=" + (res != null ? res.get("transferred") : Integer.valueOf(0))
                            + ", ok=" + (res != null ? res.get("ok") : Boolean.FALSE));
                }
                return CompletableFuture.completedFuture(ContractResult.ok(res));
            } catch (Exception e) {
                if (isExtract || isInject) {
                    ctx.recordAudit(
                        "ae",
                        auditActor,
                        isExtract ? "withdraw" : "deposit",
                        safeAudit(key, "unknown") + " x" + cnt,
                        "bridge=" + cleanBridge
                            + ", caller=" + callerExt
                            + ", ok=false, error=" + safeAudit(e.getMessage(), e.getClass().getSimpleName()));
                }
                return CompletableFuture.completedFuture(ContractResult.error("TRANSFER_FAILED", e.getMessage()));
            }
        });
    }

    private static String requireNetworkAccess(GridDeckContext ctx, String sid, String bridgeId, boolean writeAccess) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 bridgeId");
        }
        String clean = bridgeId.trim();
        if (!ctx.canAccessNetwork(sid, clean, writeAccess)) {
            throw new SecurityException("无权" + (writeAccess ? "操作" : "访问") + " AE 网络: " + clean);
        }
        return clean;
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

    private static String extractActor(Map<?, ?> mp) {
        Object a = mp.get("actor");
        if (a == null) a = mp.get("player");
        if (a == null) a = mp.get("username");
        return a != null ? String.valueOf(a).trim() : "";
    }

    private static String mapStr(Map<?, ?> mp, String key) {
        Object v = mp.get(key);
        return v != null ? String.valueOf(v) : null;
    }

    private static String mapStrOrDefault(Map<?, ?> mp, String key, String def) {
        Object v = mp.get(key);
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static boolean mapBool(Map<?, ?> mp, String key, boolean def) {
        Object v = mp.get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) return Boolean.parseBoolean(((String) v).trim());
        return def;
    }

    private static long mapLong(Map<?, ?> mp, String key, long def) {
        Object v = mp.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static List<String> extractStringList(Object raw) {
        if (!(raw instanceof Collection)) {
            return Collections.emptyList();
        }
        Collection<?> col = (Collection<?>) raw;
        List<String> out = new ArrayList<String>(col.size());
        for (Object item : col) {
            if (item == null) continue;
            String s = String.valueOf(item).trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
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

    private static List<AeWorkbenchBridge.SlotInput> parseSlots(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<AeWorkbenchBridge.SlotInput> out = new ArrayList<AeWorkbenchBridge.SlotInput>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            String key = JsonParams.str(o, "key");
            if (key == null || key.trim().isEmpty()) continue;
            int slot = JsonParams.intVal(o, "slot", out.size());
            long count = JsonParams.longVal(o, "count", 1L);
            out.add(new AeWorkbenchBridge.SlotInput(slot, key.trim(), count));
        }
        return out;
    }
}
