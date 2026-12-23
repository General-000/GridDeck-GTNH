package com.general000.griddeck.ext.tst;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.tst.bridge.TstBridge;
import com.general000.griddeck.ext.tst.bridge.TstReflectBridge;
import com.general000.griddeck.ext.tst.service.TstService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.tst} — Twist Space Technology (TST) Dyson Sphere Program &amp; Wireless Computation Extension.
 * <p>
 * Sleeps in {@code WAITING_DEP} on vanilla GTNH 2.9.0 and auto-activates when Forge mod
 * {@code TwistSpaceTechnology} is present. Uses 100% pure Java reflection inside {@code ext/tst/bridge/}
 * with zero chunk-loading and zero compile-time {@code com.Nxer.*} dependencies.
 */
public final class TstExtension implements GridDeckExtension {

    public static final String MOD_ID = "TwistSpaceTechnology";
    public static final String OVERFLOW_CHECK_TASK_ID = "tst_dyson_overflow_check";
    public static final long OVERFLOW_CHECK_PERIOD_MS = 15_000L;

    private final TstBridge bridgeOverride;
    private GridDeckContext ctx;
    private TstBridge bridge;
    private TstService service;

    public TstExtension() {
        this(null);
    }

    TstExtension(TstBridge bridgeOverride) {
        this.bridgeOverride = bridgeOverride;
    }

    @Override
    public String id() {
        return "tst";
    }

    @Override
    public String displayName() {
        return "TST 戴森球与无线算力";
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
        return Collections.singleton(MOD_ID);
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton(TstService.CONTRACT_ALERTS_EMIT);
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.tst.dyson");
        caps.add("ext.tst.computation");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = this.bridgeOverride != null ? this.bridgeOverride : new TstReflectBridge(ctx.logger());
        ctx.reportBridgeHealth(
            "tst",
            this.bridge.getHealthStatus(),
            this.bridge.getDetectedVersion(),
            this.bridge.getHealthDetail());

        this.service = new TstService(ctx, this.bridge);

        // Periodic 15s Dyson solar-sail overflow check (5-min cooldown per team+galaxy)
        ctx.scheduleAsync(OVERFLOW_CHECK_TASK_ID, () -> {
            TstService svc = this.service;
            if (svc != null) {
                svc.checkAndEmitOverflowAlerts();
            }
        }, OVERFLOW_CHECK_PERIOD_MS);

        // ---- WebSocket RPC Handlers (ext.tst.*) ----
        ctx.registerHandler("overview", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String team = str(obj, "team");
            return this.service.getOverview(team);
        });

        ctx.registerHandler("dyson", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String team = str(obj, "team");
            boolean onlyActive = boolVal(obj, "onlyActive", false);
            return this.service.getDyson(team, onlyActive);
        });

        ctx.registerHandler("computation", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String team = str(obj, "team");
            return this.service.getComputation(team);
        });
    }

    @Override
    public void onDisable() {
        if (this.ctx != null) {
            this.ctx.cancelTask(OVERFLOW_CHECK_TASK_ID);
            this.ctx = null;
        }
        this.service = null;
        this.bridge = null;
    }

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }
}
