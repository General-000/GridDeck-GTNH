package com.general000.griddeck.ext.addons;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.addons.bridge.AddonReflectUtil;
import com.general000.griddeck.ext.addons.bridge.MessTechBridge;
import com.general000.griddeck.ext.addons.bridge.MessTechGateway;
import com.general000.griddeck.ext.addons.bridge.OthBridge;
import com.general000.griddeck.ext.addons.bridge.OthGateway;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesBridge;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesGateway;
import com.general000.griddeck.ext.addons.service.AddonsTelemetryService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.addons} — Combo Optional Addon Telemetry &amp; Safety Extension
 * (ProgrammableHatches + MessTech Nuclear Meltdown Safety + 123Technology / OTH).
 * <p>
 * Activates using OR semantics ({@link #matchAnyRequiredMod()} = {@code true}) whenever at least one of
 * {@code programmablehatches}, {@code MessTech}, or {@code 123technology} is loaded, and remains silently
 * dormant ({@code WAITING_DEP}) on pure vanilla GTNH 2.9.0.
 */
public final class AddonsExtension implements GridDeckExtension {

    public static final String MOD_PROGHATCH = ProgHatchesBridge.MOD_ID;
    public static final String MOD_MESSTECH = MessTechBridge.MOD_ID;
    public static final String MOD_OTH = OthBridge.MOD_ID;

    public static final String CAP_PROGHATCH = "ext.addons.proghatch";
    public static final String CAP_MESSTECH = "ext.addons.messtech";
    public static final String CAP_OTH = "ext.addons.oth";

    public static final String SAFETY_MONITOR_TASK_ID = "addons_messtech_safety";
    public static final long SAFETY_MONITOR_PERIOD_MS = 5_000L;

    private static final Set<String> REQUIRED_MODS = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList(MOD_PROGHATCH, MOD_MESSTECH, MOD_OTH)));

    private final boolean injectedGateways;
    private volatile ProgHatchesGateway progHatches;
    private volatile MessTechGateway messTech;
    private volatile OthGateway oth;
    private final LongSupplier clockMs;

    private GridDeckContext ctx;
    private AddonsTelemetryService service;

    /** ServiceLoader constructor. */
    public AddonsExtension() {
        this.injectedGateways = false;
        this.clockMs = System::currentTimeMillis;
    }

    /** Package-private constructor for deterministic unit testing with mock gateways. */
    AddonsExtension(ProgHatchesGateway progHatches, MessTechGateway messTech, OthGateway oth, LongSupplier clockMs) {
        this.injectedGateways = true;
        this.progHatches = progHatches;
        this.messTech = messTech;
        this.oth = oth;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    @Override
    public String id() {
        return "addons";
    }

    @Override
    public String displayName() {
        return "进阶拓展安全与诊断（PH / MessTech / OTH）";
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
        return REQUIRED_MODS;
    }

    @Override
    public boolean matchAnyRequiredMod() {
        return true;
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton(AddonsTelemetryService.CONTRACT_ALERTS_EMIT);
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        if (isProgHatchActive()) {
            caps.add(CAP_PROGHATCH);
        }
        if (isMessTechActive()) {
            caps.add(CAP_MESSTECH);
        }
        if (isOthActive()) {
            caps.add(CAP_OTH);
        }
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        if (!injectedGateways) {
            this.progHatches = ProgHatchesBridge.create(ctx.logger());
            this.messTech = MessTechBridge.create(ctx.logger());
            this.oth = OthBridge.create(ctx.logger());
        }

        ctx.reportBridgeHealth(
            "programmablehatches",
            progHatches.getHealthStatus(),
            progHatches.getDetectedVersion(),
            progHatches.getHealthDetail());
        ctx.reportBridgeHealth(
            "messtech_reactor",
            messTech.getHealthStatus(),
            messTech.getDetectedVersion(),
            messTech.getHealthDetail());
        ctx.reportBridgeHealth(
            "oth_123tech",
            oth.getHealthStatus(),
            oth.getDetectedVersion(),
            oth.getHealthDetail());

        this.service = new AddonsTelemetryService(ctx, progHatches, messTech, oth, clockMs);

        // Schedule 5s nuclear meltdown / overheat monitor when MessTech is loaded
        if (messTech.isModLoaded()) {
            ctx.scheduleAsync(SAFETY_MONITOR_TASK_ID, () -> {
                AddonsTelemetryService svc = this.service;
                if (svc != null) {
                    svc.runSafetyMonitorCycle();
                }
            }, SAFETY_MONITOR_PERIOD_MS);
        }

        // Cross-extension ops.refresh contract
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(service.getOverview()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.addons.*) ----
        ctx.registerHandler("overview", (sid, user, op, payload) -> service.getOverview());

        ctx.registerHandler("proghatch", (sid, user, op, payload) -> service.getProgHatch());

        ctx.registerHandler("messtech.reactors", (sid, user, op, payload) -> service.getMessTechReactors());

        ctx.registerHandler("messtech.reactor.stop", (sid, user, op, payload) -> {
            boolean isGuest = isGuestSession(ctx, sid, user, op);
            if (isGuest) {
                throw new SecurityException("访客只读会话禁止执行核反应堆紧急停堆");
            }
            JsonObject obj = asObj(payload);
            Integer dim = optInt(obj, "dim");
            Integer x = optInt(obj, "x");
            Integer y = optInt(obj, "y");
            Integer z = optInt(obj, "z");
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("messtech.reactor.stop 必须提供 dim、x、y、z 坐标");
            }
            return service.emergencyStopReactor(
                dim.intValue(), x.intValue(), y.intValue(), z.intValue(), user, op, false);
        });

        ctx.registerHandler("oth", (sid, user, op, payload) -> service.getOth());
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask(SAFETY_MONITOR_TASK_ID);
            ctx = null;
        }
        if (service != null) {
            service.shutdown();
            service = null;
        }
        if (!injectedGateways) {
            progHatches = null;
            messTech = null;
            oth = null;
        }
    }

    /** Exposed package-privately for unit tests to trigger a safety monitor sweep directly. */
    AddonsTelemetryService getServiceForTest() {
        return service;
    }

    // ---- Helpers ----

    private boolean isProgHatchActive() {
        ProgHatchesGateway g = this.progHatches;
        return g != null ? g.isModLoaded() : AddonReflectUtil.isModLoaded(MOD_PROGHATCH);
    }

    private boolean isMessTechActive() {
        MessTechGateway g = this.messTech;
        return g != null ? g.isModLoaded() : AddonReflectUtil.isModLoaded(MOD_MESSTECH);
    }

    private boolean isOthActive() {
        OthGateway g = this.oth;
        return g != null ? g.isModLoaded() : AddonReflectUtil.isModLoaded(MOD_OTH);
    }

    private static boolean isGuestSession(GridDeckContext ctx, String sid, String user, boolean op) {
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
        String norm = user.trim().toLowerCase(Locale.ROOT);
        return norm.startsWith("guest@") || "guest".equals(norm);
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            throw new IllegalArgumentException("字段 " + key + " 必须为合法整数");
        }
    }
}
