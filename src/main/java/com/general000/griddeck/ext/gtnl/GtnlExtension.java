package com.general000.griddeck.ext.gtnl;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.gtnl.bridge.GtnlBridge;
import com.general000.griddeck.ext.gtnl.bridge.GtnlReflectBridge;
import com.general000.griddeck.ext.gtnl.service.GtnlTelemetryService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.gtnl} — Optional GTNotLeisure ({@code sciencenotleisure}) Telemetry &amp; Control Extension.
 * <p>
 * Auto-activates only when Forge mod {@code sciencenotleisure} is loaded; stays cleanly dormant on
 * pure vanilla GTNH 2.9.0 with zero blocks/items registered and zero compile-time mod dependencies.
 * All third-party calls are isolated inside {@link GtnlReflectBridge} via pure Java reflection.
 */
public final class GtnlExtension implements GridDeckExtension {

    public static final String MOD_ID_GTNL = "sciencenotleisure";
    public static final String POLL_TASK_ID = "gtnl_steam_poll";
    public static final long POLL_PERIOD_MS = 5_000L;

    private final GtnlBridge injectedBridge;
    private final LongSupplier clockMs;

    private GridDeckContext ctx;
    private GtnlBridge bridge;
    private GtnlTelemetryService telemetryService;

    /** Public no-arg constructor required by {@link java.util.ServiceLoader}. */
    public GtnlExtension() {
        this(null, System::currentTimeMillis);
    }

    /** Package-private constructor for unit testing with mock bridge and deterministic clock. */
    GtnlExtension(GtnlBridge bridge, LongSupplier clockMs) {
        this.injectedBridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    @Override
    public String id() {
        return "gtnl";
    }

    @Override
    public String displayName() {
        return "GTNL 拓展监控（无线蒸汽 / 无线 ME / 星辉）";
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
        return Collections.singleton(MOD_ID_GTNL);
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton("alerts.emit.v1");
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.gtnl.steam");
        caps.add("ext.gtnl.wireless_me");
        caps.add("ext.gtnl.energy_monitor");
        caps.add("ext.gtnl.stellar");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = injectedBridge != null ? injectedBridge : new GtnlReflectBridge(ctx.logger());
        ctx.reportBridgeHealth(
            "gtnl",
            this.bridge.getHealthStatus(),
            this.bridge.getDetectedVersion(),
            this.bridge.getHealthDetail());

        this.telemetryService = new GtnlTelemetryService(ctx, this.bridge, this.clockMs);

        // Lightweight 5-second background sampler for steam L/s rate ring & missing ME alerts
        ctx.scheduleAsync(POLL_TASK_ID, () -> {
            GtnlTelemetryService svc = this.telemetryService;
            if (svc != null) {
                svc.pollBackgroundIfIdle();
            }
        }, POLL_PERIOD_MS);

        // ---- WebSocket RPC Handlers (ext.gtnl.*) ----
        ctx.registerHandler("overview", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String owner = str(obj, "owner");
            return telemetryService.getOverview(owner, user);
        });

        ctx.registerHandler("steam", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String owner = str(obj, "owner");
            String teamId = str(obj, "teamId");
            int limit = intVal(obj, "limit", GtnlTelemetryService.STEAM_HISTORY_CAPACITY);
            return telemetryService.getSteam(owner, user, teamId, limit);
        });

        ctx.registerHandler("wireless_me", (sid, user, op, payload) -> telemetryService.getWirelessMe());

        ctx.registerHandler("wireless_me.pause", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String frequency = str(obj, "frequency");
            if (frequency == null) {
                frequency = str(obj, "freq");
            }
            Boolean paused = optBool(obj, "paused");
            if (frequency == null || paused == null) {
                throw new IllegalArgumentException("wireless_me.pause 必须提供 frequency 和 paused 参数");
            }
            return telemetryService.setWirelessMePaused(frequency, paused.booleanValue(), user, op);
        });

        ctx.registerHandler("stellar", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String owner = str(obj, "owner");
            return telemetryService.getStellar(owner, user);
        });
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask(POLL_TASK_ID);
            ctx = null;
        }
        if (telemetryService != null) {
            telemetryService.shutdown();
            telemetryService = null;
        }
        bridge = null;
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

    private static int intVal(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }
}
