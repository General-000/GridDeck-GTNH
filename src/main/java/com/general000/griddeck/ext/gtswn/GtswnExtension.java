package com.general000.griddeck.ext.gtswn;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.gtswn.bridge.GtswnBridge;
import com.general000.griddeck.ext.gtswn.bridge.GtswnReflectBridge;
import com.general000.griddeck.ext.gtswn.service.GtswnService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.gtswn} — GTSWN (GT Simple Wireless Network) Wireless EU Monitor, Factory Device Ledger (DIT),
 * ME Quantumization Network &amp; Wireless Cover Node Extension.
 * <p>
 * Pure reflection bridge under {@code ext/gtswn/bridge/}; zero compile-time {@code com.miaokatze.*},
 * {@code gregtech.*}, or {@code appeng.*} imports; zero cross-extension Java imports.
 */
public final class GtswnExtension implements GridDeckExtension {

    private final GtswnBridge customBridge;

    private GridDeckContext ctx;
    private GtswnBridge bridge;
    private GtswnService service;

    /** Default SPI constructor invoked by ServiceLoader. */
    public GtswnExtension() {
        this(null);
    }

    /** Constructor allowing unit tests to inject a custom {@link GtswnBridge}. */
    public GtswnExtension(GtswnBridge customBridge) {
        this.customBridge = customBridge;
    }

    @Override
    public String id() {
        return "gtswn";
    }

    @Override
    public String displayName() {
        return "GTSWN 无线电网与量子 AE";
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
        return Collections.singleton("gtswn");
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("gtswn.panel");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.gtswn.overview");
        caps.add("ext.gtswn.devices");
        caps.add("ext.gtswn.quantum");
        caps.add("ext.gtswn.safety");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = (this.customBridge != null)
            ? this.customBridge
            : GtswnReflectBridge.create(ctx.logger());

        ctx.reportBridgeHealth(
            "gtswn",
            this.bridge.getHealthStatus(),
            this.bridge.getDetectedVersion(),
            this.bridge.getHealthDetail());

        this.service = new GtswnService(ctx, this.bridge);
        final GtswnService svc = this.service;

        // ext.gtswn.overview
        ctx.registerHandler("overview", new ExtensionMessageHandler() {
            @Override
            public Object handle(String sid, String user, boolean op, JsonElement payload) {
                JsonObject obj = asObj(payload);
                String owner = str(obj, "owner");
                String uuid = str(obj, "uuid");
                int historyLimit = intVal(obj, "historyLimit", GtswnService.DEFAULT_HISTORY_LIMIT);
                return svc.getOverview(user, owner, uuid, historyLimit);
            }
        });

        // ext.gtswn.devices
        ctx.registerHandler("devices", new ExtensionMessageHandler() {
            @Override
            public Object handle(String sid, String user, boolean op, JsonElement payload) {
                JsonObject obj = asObj(payload);
                String query = str(obj, "query");
                String stateFilter = str(obj, "stateFilter");
                int limit = intVal(obj, "limit", GtswnService.MAX_DEVICES_RETURN);
                return svc.listDevices(query, stateFilter, limit);
            }
        });

        // ext.gtswn.quantum
        ctx.registerHandler("quantum", new ExtensionMessageHandler() {
            @Override
            public Object handle(String sid, String user, boolean op, JsonElement payload) {
                JsonObject obj = asObj(payload);
                int nodeLimit = intVal(obj, "nodeLimit", GtswnService.DEFAULT_NODE_LIMIT);
                return svc.getQuantumAndNodes(nodeLimit);
            }
        });

        // ext.gtswn.safety (read-only status)
        ctx.registerHandler("safety", new ExtensionMessageHandler() {
            @Override
            public Object handle(String sid, String user, boolean op, JsonElement payload) {
                return svc.getSafetyStatus();
            }
        });

        // ext.gtswn.safety.set (OP-only toggle)
        ctx.registerHandler("safety.set", new ExtensionMessageHandler() {
            @Override
            public Object handle(String sid, String user, boolean op, JsonElement payload) {
                JsonObject obj = asObj(payload);
                Boolean enabled = optBool(obj, "enabled");
                if (enabled == null) {
                    throw new IllegalArgumentException("safety.set 必须提供 boolean 字段 enabled");
                }
                return svc.setSafety(enabled.booleanValue(), user, op);
            }
        });
    }

    @Override
    public void onDisable() {
        this.service = null;
        this.bridge = null;
        this.ctx = null;
    }

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }
}
