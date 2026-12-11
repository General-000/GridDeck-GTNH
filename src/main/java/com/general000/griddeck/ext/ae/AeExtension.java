package com.general000.griddeck.ext.ae;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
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
import com.general000.griddeck.ext.ae.bridge.block.BlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.ItemBlockAeBridge;
import com.general000.griddeck.ext.ae.bridge.block.TileAeBridge;
import com.general000.griddeck.ext.ae.bridge.compat.AeApiProbe;
import com.general000.griddeck.ext.ae.service.AeNetworkManager;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import cpw.mods.fml.common.Loader;

/**
 * GridDeck AE Terminal Extension (AE-1: Read-Only).
 * Plugs into GridDeck Core strictly via SPI with zero modifications to {@code core/}.
 */
public final class AeExtension implements GridDeckExtension {

    private AeBridge bridge;
    private AeNetworkManager manager;

    @Override
    public String id() {
        return "ae";
    }

    @Override
    public String displayName() {
        return "AE Terminal (只读)";
    }

    @Override
    public String version() {
        return "1.0.0-alpha.2";
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        BlockAeBridge block = new BlockAeBridge(reg);
        reg.registerBlock(block, ItemBlockAeBridge.class, "ae_bridge");
        if (Loader.isModLoaded("appliedenergistics2")) {
            TileAeBridge.setRegisteredBlockRef(block);
            reg.registerTileEntity(TileAeBridge.class, "griddeck_ae_bridge");
        }
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.bridge = AeApiProbe.createBridge(ctx.logger());
        this.manager = new AeNetworkManager(ctx, bridge);
        this.manager.attachActivityListeners();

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

        // Text RPC handlers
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
            return manager.handleSnapshotRequest(sid, bridgeId);
        });

        ctx.registerHandler("storage.page", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            String query = str(obj, "query");
            String stackType = str(obj, "stackType");
            boolean craftableOnly = obj.has("craftableOnly") && obj.get("craftableOnly").getAsBoolean();
            String sortBy = str(obj, "sortBy");
            String sortDir = str(obj, "sortDir");
            int page = obj.has("page") ? obj.get("page").getAsInt() : 1;
            int pageSize = obj.has("pageSize") ? obj.get("pageSize").getAsInt() : 0;
            return manager.handlePageRequest(sid, bridgeId, query, stackType, craftableOnly, sortBy, sortDir, page, pageSize);
        });

        ctx.registerHandler("terminals.status", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String bridgeId = str(obj, "bridgeId");
            if (bridgeId == null) throw new IllegalArgumentException("缺少 bridgeId");
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("terminals", manager.getTerminals(bridgeId));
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

        // Public read-only cross-extension contract: ae.storage.query.v1 (MAIN_THREAD)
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
    }

    @Override
    public void onDisable() {
        if (manager != null) {
            manager.shutdown();
            manager = null;
        }
        bridge = null;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("ae.terminal");
    }

    @Override
    public Set<String> capabilities() {
        return bridge != null ? bridge.probedCapabilities() : Collections.<String>emptySet();
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : null;
    }
}
