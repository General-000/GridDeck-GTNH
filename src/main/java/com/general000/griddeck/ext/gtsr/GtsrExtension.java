package com.general000.griddeck.ext.gtsr;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.gtsr.bridge.GtsrReflectBridge;
import com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge;
import com.general000.griddeck.ext.gtsr.service.GtsrTerminalService;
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
        return "2.6.0";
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
        ctx.registerHandler("overview", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getOverview(sid, user, op));

        // ---- Hub Array Safe Write RPC (ext.gtsr.hub.action, owner or OP) ----
        ctx.registerHandler("hub.action", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, "ext.gtsr.hub.action");
            JsonObject obj = JsonParams.asObj(payload);
            int hubDim = reqInt(obj, "hubDim", "dim");
            int hubX = reqInt(obj, "hubX", "x");
            int hubY = reqInt(obj, "hubY", "y");
            int hubZ = reqInt(obj, "hubZ", "z");
            int nodeDim = reqInt(obj, "nodeDim", null);
            int nodeX = reqInt(obj, "nodeX", null);
            int nodeY = reqInt(obj, "nodeY", null);
            int nodeZ = reqInt(obj, "nodeZ", null);
            String actionOp = JsonParams.str(obj, "op");
            String name = JsonParams.str(obj, "name");
            Boolean outputMode = resolveOutputMode(obj);
            Long rate = JsonParams.optLong(obj, "rate");
            Long capacity = JsonParams.optLong(obj, "capacity");
            if (capacity == null) {
                capacity = JsonParams.optLong(obj, "cap");
            }
            Boolean auto = JsonParams.optBool(obj, "auto");
            return service.performHubAction(
                hubDim, hubX, hubY, hubZ,
                nodeDim, nodeX, nodeY, nodeZ,
                actionOp, name, outputMode, rate, capacity, auto, user, op);
        });

        // ---- Drilling Hub Safe Write RPC (ext.gtsr.drill.action, owner or OP) ----
        ctx.registerHandler("drill.action", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, "ext.gtsr.drill.action");
            JsonObject obj = JsonParams.asObj(payload);
            int hubDim = reqInt(obj, "hubDim", "dim");
            int hubX = reqInt(obj, "hubX", "x");
            int hubY = reqInt(obj, "hubY", "y");
            int hubZ = reqInt(obj, "hubZ", "z");
            int nodeDim = reqInt(obj, "nodeDim", null);
            int nodeX = reqInt(obj, "nodeX", null);
            int nodeY = reqInt(obj, "nodeY", null);
            int nodeZ = reqInt(obj, "nodeZ", null);
            String actionOp = JsonParams.str(obj, "op");
            Boolean active = JsonParams.optBool(obj, "active");
            if (active == null) {
                active = JsonParams.optBool(obj, "enabled");
            }
            String name = JsonParams.str(obj, "name");
            return service.performDrillAction(
                hubDim, hubX, hubY, hubZ,
                nodeDim, nodeX, nodeY, nodeZ,
                actionOp, active, name, user, op);
        });

        // ---- TCDS Flow Setpoint RPC (ext.gtsr.tcds.flow, owner or OP) ----
        ctx.registerHandler("tcds.flow", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            requireNonGuest(ctx, sid, user, "ext.gtsr.tcds.flow");
            JsonObject obj = JsonParams.asObj(payload);
            int dim = reqInt(obj, "dim", null);
            int x = reqInt(obj, "x", null);
            int y = reqInt(obj, "y", null);
            int z = reqInt(obj, "z", null);
            int flow = reqInt(obj, "flow", null);
            return service.setTcdsFlow(dim, x, y, z, flow, user, op);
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

    private static void requireNonGuest(GridDeckContext ctx, String sid, String user, String rpc) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        boolean guest = sq != null && sid != null && sq.isGuest(sid);
        if (guest || user == null || user.trim().isEmpty()) {
            if (ctx != null) {
                ctx.recordAudit("ext", (user == null || user.trim().isEmpty()) ? "unknown" : user.trim(),
                    rpc + ".denied", "gtsr", guest ? "guest_session" : "unauthenticated");
            }
            throw new SecurityException("访客只读会话不允许执行写操作: " + rpc);
        }
    }

    private static Boolean resolveOutputMode(JsonObject obj) {
        Boolean out = JsonParams.optBool(obj, "out");
        if (out != null) {
            return out;
        }
        Boolean outputMode = JsonParams.optBool(obj, "outputMode");
        if (outputMode != null) {
            return outputMode;
        }
        String mode = JsonParams.str(obj, "mode");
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

    private static int reqInt(JsonObject obj, String key, String alias) {
        Integer v = JsonParams.optInt(obj, key);
        if (v == null && alias != null) {
            v = JsonParams.optInt(obj, alias);
        }
        if (v == null) {
            throw new IllegalArgumentException("缺少必需整数参数: " + key);
        }
        return v.intValue();
    }
}
