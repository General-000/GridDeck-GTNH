package com.general000.griddeck.ext.rts;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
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
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.bridge.block.BlockRtsNode;
import com.general000.griddeck.ext.rts.bridge.block.ItemBlockRtsNode;
import com.general000.griddeck.ext.rts.bridge.block.ItemRtsUpgradeCard;
import com.general000.griddeck.ext.rts.bridge.block.TileRtsNode;
import com.general000.griddeck.ext.rts.bridge.world.Rts1_7_WorldBridge;
import com.general000.griddeck.ext.rts.bridge.world.RtsChunkTicketManager;
import com.general000.griddeck.ext.rts.model.RtsMarkerInfo;
import com.general000.griddeck.ext.rts.service.RtsAeBridgeService;
import com.general000.griddeck.ext.rts.service.RtsAnchorRegistry;
import com.general000.griddeck.ext.rts.service.RtsControlService;
import com.general000.griddeck.ext.rts.service.RtsMarkerStore;
import com.general000.griddeck.ext.rts.service.RtsSandboxCoordinator;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * GridDeck RTS Base Sandbox &amp; Factory Command Extension ({@code ext.rts} · {@code minCoreApi = 2}):
 * <ul>
 *   <li>RTS-1: Upgradable Command Node, multi-ticket governance, zero-implicit-load cylinder scanner, GT5U reflection bridge,
 *       per-session binary protocol v2, Three.js 3D sandbox, {@code rts.anchor.v1}</li>
 *   <li>RTS-2: Plug-in tool module cards (Soft Mallet / Maintenance &amp; Tool / AE Logistics Link), batch GT5U control,
 *       real block face textures + tactical dual mode, classic RTS controls &amp; minimap/fog, cross-extension AE restock,
 *       tactical markers/zones &amp; {@code rts.marker.v1}</li>
 * </ul>
 */
public final class RtsExtension implements GridDeckExtension {

    private RtsSettingsStore settingsStore;
    private RtsWorldBridge worldBridge;
    private RtsAnchorRegistry anchorRegistry;
    private RtsSandboxCoordinator coordinator;
    private RtsControlService controlService;
    private RtsAeBridgeService aeBridgeService;
    private RtsMarkerStore markerStore;

    @Override
    public String id() {
        return "rts";
    }

    @Override
    public String displayName() {
        return "RTS Base Sandbox";
    }

    @Override
    public String version() {
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 2;
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        if (reg != null && reg.isServerOnlyMode()) {
            RtsChunkTicketManager.ensureForgeCallbackRegistered();
            return;
        }
        ItemRtsUpgradeCard card = new ItemRtsUpgradeCard();
        BlockRtsNode nodeBlock = new BlockRtsNode(reg, card);
        reg.registerItem(card, "rts_upgrade_card");
        reg.registerBlock(nodeBlock, ItemBlockRtsNode.class, "rts_node");
        reg.registerTileEntity(TileRtsNode.class, "griddeck_rts_node");
        RtsChunkTicketManager.ensureForgeCallbackRegistered();
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.settingsStore = new RtsSettingsStore(ctx.dataDir(), ctx.logger());
        this.worldBridge = new Rts1_7_WorldBridge(settingsStore, ctx.assets(), ctx.logger(), ctx.isServerOnlyMode());
        this.anchorRegistry = new RtsAnchorRegistry(worldBridge, settingsStore);
        this.coordinator = new RtsSandboxCoordinator(ctx, worldBridge, settingsStore, anchorRegistry);
        this.controlService = new RtsControlService(ctx, worldBridge, settingsStore, anchorRegistry);
        this.aeBridgeService = new RtsAeBridgeService(ctx, settingsStore, anchorRegistry);
        this.markerStore = new RtsMarkerStore(worldBridge.getWorldSaveDataDir(), ctx.logger());
        this.coordinator.setPeriodicCleanupHook(controlService::pruneDisconnectedSessions);

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.MAIN_THREAD, payload -> {
            long t0 = System.nanoTime();
            int nodes = anchorRegistry.listAllAnchors().size();
            ctx.recordStageTiming("snapshot", "rts", System.nanoTime() - t0);
            ctx.recordCacheCount("anchors", nodes);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("anchors", Integer.valueOf(nodes));
            return CompletableFuture.completedFuture(ContractResult.ok(m));
        });

        // Register 6 orthogonal tier parameters rendered dynamically in Web UI Custom Drawer
        ctx.tiers().registerParams(Arrays.asList(
            ParamDescriptor.builder("maxVisibleRadius", "最大可视半径 (格)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(16), Integer.valueOf(32), Integer.valueOf(64))
                .range(8, 64)
                .build(),
            ParamDescriptor.builder("voxelRefreshMs", "脏块/滚动复核周期 (ms)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(6000), Integer.valueOf(2500), Integer.valueOf(1000))
                .range(500, 15000)
                .build(),
            ParamDescriptor.builder("entityHz", "实体与机器刷新频率 (Hz)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(5))
                .range(1, 10)
                .build(),
            ParamDescriptor.builder("showPipes", "显示 GT 管道与线缆", ParamDescriptor.ParamType.BOOL)
                .presets(Boolean.FALSE, Boolean.TRUE, Boolean.TRUE)
                .build(),
            ParamDescriptor.builder("renderQuality", "3D 渲染质量", ParamDescriptor.ParamType.ENUM)
                .presets("low", "medium", "high")
                .options(Arrays.asList("low", "medium", "high"))
                .build(),
            ParamDescriptor.builder("visualMode", "沙盘默认视觉风格", ParamDescriptor.ParamType.ENUM)
                .presets("tactical", "textures", "textures")
                .options(Arrays.asList("textures", "tactical"))
                .build()));

        // ---- Public cross-extension contracts (Core auto-prefixes extId + ".") ----
        // 1. rts.anchor.v1
        ctx.contracts().provideWithContext("anchor", 1, ExecutionMode.MAIN_THREAD,
            (callCtx, payload) -> CompletableFuture.completedFuture(anchorRegistry.handleContract(callCtx, payload)));

        // 2. rts.marker.v1 (RTS-2: shared tactical markers & zones for ext.vehicle drones/vehicles)
        ctx.contracts().provideWithContext("marker", 1, ExecutionMode.MAIN_THREAD,
            (callCtx, payload) -> CompletableFuture.completedFuture(markerStore.handleContract(callCtx, payload)));

        // ---- RTS-1 Text RPC Handlers (Explicit Declarative AccessMode on every handler) ----
        ctx.registerHandler("nodes.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            int page = JsonParams.intVal(obj, "page", 1);
            int pageSize = JsonParams.intVal(obj, "pageSize", 0);
            return coordinator.handleNodesList(sid, user, op, page, pageSize);
        });

        ctx.registerHandler("nodes.rename", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleNodeRename(JsonParams.str(obj, "anchorId"), JsonParams.str(obj, "name"), user, op);
        });

        ctx.registerHandler("nodes.create", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            Integer x = JsonParams.optInt(obj, "x");
            Integer z = JsonParams.optInt(obj, "z");
            if (x == null || z == null) {
                throw new IllegalArgumentException("nodes.create 必须提供整数坐标 x, z（可选 dim, y, tier, name）");
            }
            return coordinator.handleVirtualNodeCreate(
                JsonParams.str(obj, "name"),
                JsonParams.intVal(obj, "dim", 0),
                x.intValue(),
                JsonParams.intVal(obj, "y", 64),
                z.intValue(),
                JsonParams.intVal(obj, "tier", 2),
                user,
                op);
        });

        ctx.registerHandler("nodes.delete", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleVirtualNodeDelete(JsonParams.str(obj, "anchorId"), user, op);
        });

        ctx.registerHandler("view.open", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleViewOpen(sid, user, op, JsonParams.str(obj, "anchorId"));
        });

        ctx.registerHandler("view.close", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleViewClose(sid, JsonParams.str(obj, "viewId"));
        });

        ctx.registerHandler("node.sync", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String viewId = JsonParams.str(obj, "viewId");
            int epoch = JsonParams.intVal(obj, "epoch", 0);
            int knownPaletteRev = JsonParams.intVal(obj, "knownPaletteRev", 0);
            Map<String, Integer> knownChunks = parseKnownChunks(obj.get("knownChunks"));
            return coordinator.handleNodeSync(sid, viewId, epoch, knownPaletteRev, knownChunks);
        });

        ctx.registerHandler("view.slice", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String viewId = JsonParams.str(obj, "viewId");
            int epoch = JsonParams.intVal(obj, "epoch", 0);
            int yMin = JsonParams.intVal(obj, "yMin", 0);
            int yMax = JsonParams.intVal(obj, "yMax", 255);
            return coordinator.handleViewSlice(sid, viewId, epoch, yMin, yMax);
        });

        ctx.registerHandler("machines.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleMachinesList(
                sid,
                user,
                op,
                JsonParams.str(obj, "anchorId"),
                JsonParams.str(obj, "viewId"),
                JsonParams.str(obj, "status"),
                JsonParams.intVal(obj, "page", 1),
                JsonParams.intVal(obj, "pageSize", 50));
        });

        ctx.registerHandler("inspect.block", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            Integer dim = JsonParams.optInt(obj, "dim");
            Integer x = JsonParams.optInt(obj, "x");
            Integer y = JsonParams.optInt(obj, "y");
            Integer z = JsonParams.optInt(obj, "z");
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("inspect.block 必须提供整数坐标 dim, x, y, z");
            }
            return coordinator.handleInspectBlock(
                sid,
                user,
                op,
                JsonParams.str(obj, "anchorId"),
                JsonParams.str(obj, "viewId"),
                dim.intValue(),
                x.intValue(),
                y.intValue(),
                z.intValue());
        });

        ctx.registerHandler("settings.get", AccessMode.READ_ONLY, (sid, user, op, payload) -> coordinator.handleSettingsGet());

        ctx.registerHandler("settings.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleSettingsSet(
                op,
                JsonParams.optInt(obj, "maxRadius"),
                JsonParams.optInt(obj, "maxForcedChunksPerNode"),
                JsonParams.optInt(obj, "maxForcedChunksGlobal"),
                JsonParams.optBool(obj, "allowPersistentChunkLoading"),
                JsonParams.optInt(obj, "sessionBinaryBudgetBytesPerSec"),
                JsonParams.optBool(obj, "requireNodeToolModules"),
                JsonParams.optBool(obj, "allowRemoteMaintenanceFix"),
                JsonParams.optInt(obj, "maxBatchControlCount"));
        });

        // ---- RTS-2 Factory Batch Control, Cross-Extension AE Restock & Tactical Markers ----
        ctx.registerHandler("control.batch", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String anchorId = JsonParams.str(obj, "anchorId");
            String action = JsonParams.str(obj, "action");
            List<RtsControlService.TargetCoord> targets = parseTargets(obj.get("targets"));
            return controlService.executeBatch(sid, user, op, anchorId, action, targets);
        });

        ctx.registerHandler("ae.status", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return aeBridgeService.getStatus(sid, user, op, JsonParams.str(obj, "anchorId"));
        });

        ctx.registerHandler("ae.query", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return aeBridgeService.queryStorage(
                sid,
                user,
                op,
                JsonParams.str(obj, "anchorId"),
                JsonParams.str(obj, "bridgeId"),
                JsonParams.str(obj, "key"));
        });

        ctx.registerHandler("ae.order", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return aeBridgeService.orderRestock(
                sid,
                user,
                op,
                JsonParams.str(obj, "anchorId"),
                JsonParams.str(obj, "bridgeId"),
                JsonParams.str(obj, "key"),
                JsonParams.longVal(obj, "amount", 1L),
                JsonParams.boolVal(obj, "ignoreMissing", false),
                JsonParams.boolVal(obj, "liteMode", false),
                JsonParams.str(obj, "sourceLabel"));
        });

        ctx.registerHandler("markers.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String role = RtsAnchorRegistry.resolveRole(ctx, sid, op);
            String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sid);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("markers", markerStore.listForActor(
                JsonParams.optInt(obj, "dim"),
                JsonParams.str(obj, "anchorId"),
                user,
                op,
                role,
                guestOwner));
            return out;
        });

        ctx.registerHandler("markers.upsert", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            RtsMarkerInfo m = new RtsMarkerInfo();
            m.id = JsonParams.str(obj, "id");
            m.anchorId = JsonParams.str(obj, "anchorId");
            m.kind = JsonParams.str(obj, "kind");
            m.name = JsonParams.str(obj, "name");
            m.color = JsonParams.str(obj, "color");
            m.dim = JsonParams.intVal(obj, "dim", 0);
            m.x = JsonParams.intVal(obj, "x", 0);
            m.y = JsonParams.intVal(obj, "y", 64);
            m.z = JsonParams.intVal(obj, "z", 0);
            m.x2 = JsonParams.intVal(obj, "x2", m.x);
            m.z2 = JsonParams.intVal(obj, "z2", m.z);
            m.radius = JsonParams.intVal(obj, "radius", 4);
            RtsMarkerInfo saved = markerStore.upsert(m, user, "rts", op);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("marker", saved);
            return out;
        });

        ctx.registerHandler("markers.delete", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            boolean removed = markerStore.delete(JsonParams.str(obj, "id"), user, "rts", op);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("removed", Boolean.valueOf(removed));
            return out;
        });

        coordinator.start();
        if (ctx.isServerOnlyMode()) {
            ctx.reportBridgeHealth(
                "rts_nodes",
                "ACTIVE",
                "serverOnlyMode",
                "Virtual coordinate anchors & on-demand chunk tickets active (no custom blocks required)");
        } else {
            ctx.reportBridgeHealth(
                "rts_nodes",
                "ACTIVE",
                "mc1.7.10",
                "RTS node blocks & 3D voxel scanner ready");
        }
    }

    @Override
    public void onServerStopping() {
        if (coordinator != null) {
            coordinator.onServerStopping();
        }
    }

    @Override
    public void onDisable() {
        if (coordinator != null) {
            coordinator.shutdown();
            coordinator = null;
        }
        markerStore = null;
        aeBridgeService = null;
        controlService = null;
        anchorRegistry = null;
        worldBridge = null;
        settingsStore = null;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("rts.sandbox");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        if (worldBridge != null) {
            caps.addAll(worldBridge.probedCapabilities());
        }
        return caps;
    }

    private static List<RtsControlService.TargetCoord> parseTargets(JsonElement el) {
        if (el == null || !el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<RtsControlService.TargetCoord> out = new ArrayList<RtsControlService.TargetCoord>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            Integer x = JsonParams.optInt(o, "x");
            Integer y = JsonParams.optInt(o, "y");
            Integer z = JsonParams.optInt(o, "z");
            if (x == null || y == null || z == null) continue;
            out.add(new RtsControlService.TargetCoord(x.intValue(), y.intValue(), z.intValue()));
        }
        return out;
    }

    private static Map<String, Integer> parseKnownChunks(JsonElement el) {
        if (el == null || !el.isJsonObject()) return Collections.emptyMap();
        JsonObject obj = el.getAsJsonObject();
        Map<String, Integer> out = new HashMap<String, Integer>();
        for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
            if (e.getValue() != null && e.getValue().isJsonPrimitive()) {
                try {
                    out.put(e.getKey(), Integer.valueOf(e.getValue().getAsInt()));
                } catch (Exception ignored) {}
            }
        }
        return out;
    }
}
