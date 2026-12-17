package com.general000.griddeck.ext.rts;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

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
import com.general000.griddeck.ext.rts.service.RtsAnchorRegistry;
import com.general000.griddeck.ext.rts.service.RtsSandboxCoordinator;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * GridDeck RTS Base Sandbox Extension ({@code ext.rts} · {@code minCoreApi = 2}):
 * <ul>
 *   <li>Upgradable Command Node ({@link BlockRtsNode}) + 3 Upgrade Cards ({@link ItemRtsUpgradeCard})</li>
 *   <li>Per-save isolated fixed node index &amp; multi-ticket {@code ForgeChunkManager} governance</li>
 *   <li>Zero-implicit-load horizontal cylinder surface &amp; Y-slice scanner + GT5U reflection bridge</li>
 *   <li>Per-session isolated binary stream v2 ({@code view:<randomViewId>:world})</li>
 *   <li>Host-verified public cross-extension anchor contract {@code rts.anchor.v1}</li>
 * </ul>
 */
public final class RtsExtension implements GridDeckExtension {

    private RtsSettingsStore settingsStore;
    private RtsWorldBridge worldBridge;
    private RtsAnchorRegistry anchorRegistry;
    private RtsSandboxCoordinator coordinator;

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
        return "1.0.0-alpha.6";
    }

    @Override
    public int minCoreApi() {
        return 2;
    }

    @Override
    public void onRegister(RegistrationContext reg) {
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
        this.worldBridge = new Rts1_7_WorldBridge(settingsStore, ctx.assets(), ctx.logger());
        this.anchorRegistry = new RtsAnchorRegistry(worldBridge, settingsStore);
        this.coordinator = new RtsSandboxCoordinator(ctx, worldBridge, settingsStore, anchorRegistry);

        // Register 5 orthogonal tier parameters rendered dynamically in Web UI Custom Drawer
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
                .build()));

        // ---- Public cross-extension contract: rts.anchor.v1 (Core auto-prefixes extId + ".") ----
        ctx.contracts().provideWithContext("anchor", 1, ExecutionMode.MAIN_THREAD,
            (callCtx, payload) -> CompletableFuture.completedFuture(anchorRegistry.handleContract(callCtx, payload)));

        // ---- Text RPC Handlers ----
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
                optInt(obj, "sessionBinaryBudgetBytesPerSec"));
        });

        coordinator.start();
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

    private static Integer optInt(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? Integer.valueOf(obj.get(key).getAsInt()) : null;
    }

    private static Boolean optBool(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? Boolean.valueOf(obj.get(key).getAsBoolean()) : null;
    }
}
