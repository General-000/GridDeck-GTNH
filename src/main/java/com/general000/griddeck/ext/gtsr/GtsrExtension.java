package com.general000.griddeck.ext.gtsr;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.gtsr.bridge.GtsrReflectBridge;
import com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge;
import com.general000.griddeck.ext.gtsr.service.GtsrTerminalService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.gtsr} — Optional GT Steam Reborn ({@code gtsr}) Web HubTerminal,
 * Singularity Drilling Hub, Steam Mineral Logistics Cluster, and TCDS extension.
 * <p>
 * Pure reflection bridge under {@code ext/gtsr/bridge/}; zero compile-time third-party dependencies;
 * zero cross-extension Java imports; activates automatically only when Forge mod {@code gtsr} is loaded.
 */
public final class GtsrExtension implements GridDeckExtension {

    private final GtsrWorldBridge bridgeOverride;
    private GridDeckContext ctx;
    private GtsrWorldBridge bridge;
    private GtsrTerminalService service;

    /** Default no-arg constructor required by {@link java.util.ServiceLoader}. */
    public GtsrExtension() {
        this(null);
    }

    /** Testable constructor allowing injection of a mock {@link GtsrWorldBridge}. */
    GtsrExtension(GtsrWorldBridge bridgeOverride) {
        this.bridgeOverride = bridgeOverride;
    }

    @Override
    public String id() {
        return "gtsr";
    }

    @Override
    public String displayName() {
        return "蒸汽枢纽终端 (GTSR)";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> requiredMods() {
        return Collections.singleton("gtsr");
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton(GtsrTerminalService.CONTRACT_ALERTS_EMIT);
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("gtsr.hub");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.gtsr.hub");
        caps.add("ext.gtsr.drilling");
        caps.add("ext.gtsr.cluster");
        caps.add("ext.gtsr.tcds");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = this.bridgeOverride != null
            ? this.bridgeOverride
            : GtsrReflectBridge.create(ctx.logger());
        ctx.reportBridgeHealth(
            "gtsr",
            bridge.getHealthStatus(),
            bridge.getDetectedVersion(),
            bridge.getHealthDetail());
        this.service = new GtsrTerminalService(ctx, bridge);

        // ---- Read-only Overview RPC (ext.gtsr.overview) ----
        ctx.registerHandler("overview", (sid, user, op, payload) -> service.getOverview());

        // ---- Hub Array Safe Write RPC (ext.gtsr.hub.action, non-guest) ----
        ctx.registerHandler("hub.action", (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, op, "ext.gtsr.hub.action");
            JsonObject obj = asObj(payload);
            int hubDim = reqInt(obj, "hubDim", "dim");
            int hubX = reqInt(obj, "hubX", "x");
            int hubY = reqInt(obj, "hubY", "y");
            int hubZ = reqInt(obj, "hubZ", "z");
            int nodeDim = reqInt(obj, "nodeDim", null);
            int nodeX = reqInt(obj, "nodeX", null);
            int nodeY = reqInt(obj, "nodeY", null);
            int nodeZ = reqInt(obj, "nodeZ", null);
            String actionOp = str(obj, "op");
            String name = str(obj, "name");
            Boolean outputMode = resolveOutputMode(obj);
            Long rate = optLong(obj, "rate");
            Long capacity = optLong(obj, "capacity");
            if (capacity == null) {
                capacity = optLong(obj, "cap");
            }
            Boolean auto = optBool(obj, "auto");
            return service.performHubAction(
                hubDim, hubX, hubY, hubZ,
                nodeDim, nodeX, nodeY, nodeZ,
                actionOp, name, outputMode, rate, capacity, auto, user);
        });

        // ---- Drilling Hub Safe Write RPC (ext.gtsr.drill.action, non-guest) ----
        ctx.registerHandler("drill.action", (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, op, "ext.gtsr.drill.action");
            JsonObject obj = asObj(payload);
            int hubDim = reqInt(obj, "hubDim", "dim");
            int hubX = reqInt(obj, "hubX", "x");
            int hubY = reqInt(obj, "hubY", "y");
            int hubZ = reqInt(obj, "hubZ", "z");
            int nodeDim = reqInt(obj, "nodeDim", null);
            int nodeX = reqInt(obj, "nodeX", null);
            int nodeY = reqInt(obj, "nodeY", null);
            int nodeZ = reqInt(obj, "nodeZ", null);
            String actionOp = str(obj, "op");
            Boolean active = optBool(obj, "active");
            if (active == null) {
                active = optBool(obj, "enabled");
            }
            String name = str(obj, "name");
            return service.performDrillAction(
                hubDim, hubX, hubY, hubZ,
                nodeDim, nodeX, nodeY, nodeZ,
                actionOp, active, name, user);
        });

        // ---- TCDS Flow Setpoint RPC (ext.gtsr.tcds.flow, non-guest) ----
        ctx.registerHandler("tcds.flow", (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, op, "ext.gtsr.tcds.flow");
            JsonObject obj = asObj(payload);
            int dim = reqInt(obj, "dim", null);
            int x = reqInt(obj, "x", null);
            int y = reqInt(obj, "y", null);
            int z = reqInt(obj, "z", null);
            int flow = reqInt(obj, "flow", null);
            return service.setTcdsFlow(dim, x, y, z, flow, user);
        });
    }

    @Override
    public void onDisable() {
        if (service != null) {
            service.shutdown();
            service = null;
        }
        bridge = null;
        ctx = null;
    }

    // ---- Security & JSON Helpers ----

    private static void requireNonGuest(GridDeckContext ctx, String sid, String user, boolean op, String rpc) {
        if (isGuestSession(ctx, sid, user, op)) {
            throw new SecurityException("访客只读会话不允许执行写操作: " + rpc);
        }
    }

    static boolean isGuestSession(GridDeckContext ctx, String sid, String user, boolean op) {
        if (op) {
            return false;
        }
        if (ctx != null && ctx.sessions() != null && sid != null) {
            SessionQuery sq = ctx.sessions();
            try {
                Method m = sq.getClass().getMethod("isGuest", String.class);
                Object r = m.invoke(sq, sid);
                if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        if (user == null || user.trim().isEmpty()) {
            return true;
        }
        String lower = user.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("guest@") || "guest".equals(lower);
    }

    private static Boolean resolveOutputMode(JsonObject obj) {
        Boolean out = optBool(obj, "out");
        if (out != null) {
            return out;
        }
        Boolean outputMode = optBool(obj, "outputMode");
        if (outputMode != null) {
            return outputMode;
        }
        String mode = str(obj, "mode");
        if (mode != null) {
            String m = mode.trim().toLowerCase(Locale.ROOT);
            if ("output".equals(m) || "out".equals(m) || "true".equals(m)) {
                return Boolean.TRUE;
            }
            if ("input".equals(m) || "in".equals(m) || "false".equals(m)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static int reqInt(JsonObject obj, String key, String alias) {
        Integer v = optInt(obj, key);
        if (v == null && alias != null) {
            v = optInt(obj, alias);
        }
        if (v == null) {
            throw new IllegalArgumentException("缺少必需整数参数: " + key);
        }
        return v.intValue();
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            throw new IllegalArgumentException("参数 " + key + " 必须为合法整数");
        }
    }

    private static Long optLong(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Long.valueOf(obj.get(key).getAsLong());
        } catch (Exception e) {
            throw new IllegalArgumentException("参数 " + key + " 必须为合法长整数");
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }
}
