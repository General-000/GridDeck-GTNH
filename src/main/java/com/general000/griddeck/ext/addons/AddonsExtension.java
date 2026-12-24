package com.general000.griddeck.ext.addons;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.addons.bridge.AddonReflectUtil;
import com.general000.griddeck.ext.addons.bridge.MessTechBridge;
import com.general000.griddeck.ext.addons.bridge.MessTechGateway;
import com.general000.griddeck.ext.addons.bridge.OthBridge;
import com.general000.griddeck.ext.addons.bridge.OthGateway;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesBridge;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesGateway;
import com.general000.griddeck.ext.addons.service.AddonsTelemetryService;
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
        return "2.6.0";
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

        // Schedule nuclear meltdown / overheat monitor when MessTech is loaded
        if (messTech.isModLoaded()) {
            long periodMs = Math.max(SAFETY_MONITOR_PERIOD_MS, ctx.scanCadenceMs());
            ctx.scheduleAsync(SAFETY_MONITOR_TASK_ID, () -> {
                AddonsTelemetryService svc = this.service;
                if (svc != null && !ctx.isScanningPaused()) {
                    svc.runSafetyMonitorCycle();
                }
            }, periodMs);
        }

        // Cross-extension ops.refresh contract
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(service.getOverview(null, "OP", true)));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.addons.*) ----
        ctx.registerHandler("overview", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getOverview(sid, user, op));

        ctx.registerHandler("proghatch", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getProgHatch(sid, user, op));

        ctx.registerHandler("messtech.reactors", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getMessTechReactors(sid, user, op));

        ctx.registerHandler("messtech.reactor.stop", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (!op && ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                String actor = (user != null && !user.trim().isEmpty()) ? user.trim() : "guest";
                ctx.recordAudit("ext", actor, "messtech.reactor.emergency_stop.denied", "reactor", "reason=guest_session");
                throw new SecurityException("访客只读会话禁止执行核反应堆紧急停堆");
            }
            JsonObject obj = JsonParams.asObj(payload);
            Integer dim = JsonParams.optInt(obj, "dim");
            Integer x = JsonParams.optInt(obj, "x");
            Integer y = JsonParams.optInt(obj, "y");
            Integer z = JsonParams.optInt(obj, "z");
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("messtech.reactor.stop 必须提供 dim、x、y、z 合法整数坐标");
            }
            return service.emergencyStopReactor(
                sid, dim.intValue(), x.intValue(), y.intValue(), z.intValue(), user, op);
        });

        ctx.registerHandler("oth", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> service.getOth(sid, user, op));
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
}
