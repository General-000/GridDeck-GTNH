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

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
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
        return "1.0.0-alpha.7";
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

        // 2. rts.marker.v1 (RTS-2: shared tactical markers & zones for future VEH-1 drones/vehicles)
        ctx.contracts().provideWithContext("marker", 1, ExecutionMode.MAIN_THREAD,
            (callCtx, payload) -> CompletableFuture.completedFuture(markerStore.handleContract(callCtx, payload)));

        // ---- RTS-1 Text RPC Handlers ----
        ctx.registerHandler("nodes.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            int page = intVal(obj, "page", 1);
            int pageSize = intVal(obj, "pageSize", 0);
            return coordinator.handleNodesList(page, pageSize);
        });

        ctx.registerHandler("nodes.rename", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleNodeRename(str(obj, "anchorId"), str(obj, "name"), user, op);
        });

        ctx.registerHandler("nodes.create", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            if (!obj.has("x") || !obj.has("z")) {
                throw new IllegalArgumentException("nodes.create 必须提供整数坐标 x, z（可选 dim, y, tier, name）");
            }
            return coordinator.handleVirtualNodeCreate(
                str(obj, "name"),
                intVal(obj, "dim", 0),
                obj.get("x").getAsInt(),
                intVal(obj, "y", 64),
                obj.get("z").getAsInt(),
                intVal(obj, "tier", 2),
                user,
                op);
        });

        ctx.registerHandler("nodes.delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleVirtualNodeDelete(str(obj, "anchorId"), user, op);
        });

        ctx.registerHandler("view.open", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleViewOpen(sid, user, op, str(obj, "anchorId"));
        });

        ctx.registerHandler("view.close", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleViewClose(sid, str(obj, "viewId"));
        });

        ctx.registerHandler("node.sync", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String viewId = str(obj, "viewId");
            int epoch = intVal(obj, "epoch", 0);
            int knownPaletteRev = intVal(obj, "knownPaletteRev", 0);
            Map<String, Integer> knownChunks = parseKnownChunks(obj.get("knownChunks"));
            return coordinator.handleNodeSync(sid, viewId, epoch, knownPaletteRev, knownChunks);
        });

        ctx.registerHandler("view.slice", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String viewId = str(obj, "viewId");
            int epoch = intVal(obj, "epoch", 0);
            int yMin = intVal(obj, "yMin", 0);
            int yMax = intVal(obj, "yMax", 255);
            return coordinator.handleViewSlice(sid, viewId, epoch, yMin, yMax);
        });

        ctx.registerHandler("machines.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleMachinesList(
                sid,
                str(obj, "anchorId"),
                str(obj, "viewId"),
                str(obj, "status"),
                intVal(obj, "page", 1),
                intVal(obj, "pageSize", 50));
        });

        ctx.registerHandler("inspect.block", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            if (!obj.has("dim") || !obj.has("x") || !obj.has("y") || !obj.has("z")) {
                throw new IllegalArgumentException("inspect.block 必须提供整数坐标 dim, x, y, z");
            }
            return coordinator.handleInspectBlock(
                sid,
                str(obj, "anchorId"),
                str(obj, "viewId"),
                obj.get("dim").getAsInt(),
                obj.get("x").getAsInt(),
                obj.get("y").getAsInt(),
                obj.get("z").getAsInt());
        });

        ctx.registerHandler("settings.get", (sid, user, op, payload) -> coordinator.handleSettingsGet());

        ctx.registerHandler("settings.set", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleSettingsSet(
                op,
                optInt(obj, "maxRadius"),
                optInt(obj, "maxForcedChunksPerNode"),
                optInt(obj, "maxForcedChunksGlobal"),
                optBool(obj, "allowPersistentChunkLoading"),
                optInt(obj, "sessionBinaryBudgetBytesPerSec"),
                optBool(obj, "requireNodeToolModules"),
                optBool(obj, "allowRemoteMaintenanceFix"),
                optInt(obj, "maxBatchControlCount"));
        });

        // ---- RTS-2 Factory Batch Control, Cross-Extension AE Restock & Tactical Markers ----
        ctx.registerHandler("control.batch", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String anchorId = str(obj, "anchorId");
            String action = str(obj, "action");
            List<RtsControlService.TargetCoord> targets = parseTargets(obj.get("targets"));
            return controlService.executeBatch(sid, user, op, anchorId, action, targets);
        });

        ctx.registerHandler("ae.status", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return aeBridgeService.getStatus(str(obj, "anchorId"));
        });

        ctx.registerHandler("ae.query", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return aeBridgeService.queryStorage(str(obj, "anchorId"), str(obj, "bridgeId"), str(obj, "key"));
        });

        ctx.registerHandler("ae.order", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return aeBridgeService.orderRestock(
                str(obj, "anchorId"),
                str(obj, "bridgeId"),
                str(obj, "key"),
                longVal(obj, "amount", 1L),
                boolVal(obj, "ignoreMissing", false),
                boolVal(obj, "liteMode", false),
                user,
                str(obj, "sourceLabel"));
        });

        ctx.registerHandler("markers.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("markers", markerStore.list(optInt(obj, "dim"), str(obj, "anchorId")));
            return out;
        });

        ctx.registerHandler("markers.upsert", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            RtsMarkerInfo m = new RtsMarkerInfo();
            m.id = str(obj, "id");
            m.anchorId = str(obj, "anchorId");
            m.kind = str(obj, "kind");
            m.name = str(obj, "name");
            m.color = str(obj, "color");
            m.dim = intVal(obj, "dim", 0);
            m.x = intVal(obj, "x", 0);
            m.y = intVal(obj, "y", 64);
            m.z = intVal(obj, "z", 0);
            m.x2 = intVal(obj, "x2", m.x);
            m.z2 = intVal(obj, "z2", m.z);
            m.radius = intVal(obj, "radius", 4);
            RtsMarkerInfo saved = markerStore.upsert(m, user, "rts", op);
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("marker", saved);
            return out;
        });

        ctx.registerHandler("markers.delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            boolean removed = markerStore.delete(str(obj, "id"), user, "rts", op);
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
            if (!o.has("x") || !o.has("y") || !o.has("z")) continue;
            out.add(new RtsControlService.TargetCoord(
                o.get("x").getAsInt(),
                o.get("y").getAsInt(),
                o.get("z").getAsInt()));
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

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : def;
    }

    private static long longVal(JsonObject obj, String key, long def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : def;
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsBoolean() : def;
    }

    private static Integer optInt(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? Integer.valueOf(obj.get(key).getAsInt()) : null;
    }

    private static Boolean optBool(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? Boolean.valueOf(obj.get(key).getAsBoolean()) : null;
    }
}
