package com.general000.griddeck.ext.addons.service;

import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.addons.bridge.MessTechGateway;
import com.general000.griddeck.ext.addons.bridge.OthGateway;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesGateway;

/**
 * Pure-Java coordinator for {@code ext.addons}:
 * <ul>
 *   <li>Overview aggregation across ProgrammableHatches, MessTech, and 123Technology (OTH);</li>
 *   <li>5-second MessTech {@code MTReactor} nuclear meltdown/overheat safety monitor emitting urgent
 *       {@code ERROR} alerts via {@code alerts.emit.v1} with 60-second per-reactor debounce;</li>
 *   <li>Non-guest emergency reactor shutdown with persistent {@code ctx.recordAudit} trail.</li>
 * </ul>
 */
public final class AddonsTelemetryService {

    public static final String CONTRACT_ALERTS_EMIT = "alerts.emit.v1";
    public static final double CRITICAL_HEAT_PERCENT = 80.0D;
    public static final long ALERT_DEBOUNCE_MS = 60_000L;
    private static final long STALE_DEBOUNCE_PRUNE_MS = 600_000L;
    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;

    private final GridDeckContext ctx;
    private final ProgHatchesGateway progHatches;
    private final MessTechGateway messTech;
    private final OthGateway oth;
    private final LongSupplier clockMs;

    private final Map<String, Long> lastReactorAlertMs = new ConcurrentHashMap<String, Long>();
    private final AtomicBoolean monitorInFlight = new AtomicBoolean(false);

    public AddonsTelemetryService(GridDeckContext ctx, ProgHatchesGateway progHatches,
        MessTechGateway messTech, OthGateway oth) {
        this(ctx, progHatches, messTech, oth, System::currentTimeMillis);
    }

    public AddonsTelemetryService(GridDeckContext ctx, ProgHatchesGateway progHatches,
        MessTechGateway messTech, OthGateway oth, LongSupplier clockMs) {
        this.ctx = ctx;
        this.progHatches = progHatches;
        this.messTech = messTech;
        this.oth = oth;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    public Map<String, Object> getOverview() throws Exception {
        Map<String, Object> phScan = progHatches.isModLoaded() ? getProgHatch() : emptyProgHatch();
        Map<String, Object> mtScan = messTech.isModLoaded() ? getMessTechReactors() : emptyMessTech();
        Map<String, Object> othScan = oth.isModLoaded() ? getOth() : emptyOth();

        Map<String, Object> mods = new LinkedHashMap<String, Object>();
        mods.put("programmablehatches", modMeta(progHatches.isModLoaded(),
            progHatches.getHealthStatus(), progHatches.getDetectedVersion()));
        mods.put("messtech", modMeta(messTech.isModLoaded(),
            messTech.getHealthStatus(), messTech.getDetectedVersion()));
        mods.put("oth", modMeta(oth.isModLoaded(),
            oth.getHealthStatus(), oth.getDetectedVersion()));

        Map<String, Object> phSummary = new LinkedHashMap<String, Object>();
        phSummary.put("available", Boolean.valueOf(progHatches.isModLoaded()));
        phSummary.put("anchorAlertCount", Integer.valueOf(asInt(phScan.get("anchorAlertCount"), 0)));
        phSummary.put("warningAnchorCount", Integer.valueOf(asInt(phScan.get("warningAnchorCount"), 0)));
        phSummary.put("diagnosticCount", Integer.valueOf(asInt(phScan.get("diagnosticCount"), 0)));
        phSummary.put("issueCount", Integer.valueOf(asInt(phScan.get("issueCount"), 0)));

        Map<String, Object> mtSummary = new LinkedHashMap<String, Object>();
        mtSummary.put("available", Boolean.valueOf(messTech.isModLoaded()));
        mtSummary.put("reactorCount", Integer.valueOf(asInt(mtScan.get("reactorCount"), 0)));
        mtSummary.put("criticalCount", Integer.valueOf(asInt(mtScan.get("criticalCount"), 0)));
        mtSummary.put("meltdownCount", Integer.valueOf(asInt(mtScan.get("meltdownCount"), 0)));
        mtSummary.put("maxHeatPercent", Double.valueOf(asDouble(mtScan.get("maxHeatPercent"), 0.0D)));

        Map<String, Object> othSummary = new LinkedHashMap<String, Object>();
        othSummary.put("available", Boolean.valueOf(oth.isModLoaded()));
        othSummary.put("dimensionCount", Integer.valueOf(asInt(othScan.get("dimensionCount"), 0)));
        othSummary.put("totalEntanglementBalance", Long.valueOf(asLong(othScan.get("totalEntanglementBalance"), 0L)));
        othSummary.put("totalCreditedLaunches", Integer.valueOf(asInt(othScan.get("totalCreditedLaunches"), 0)));
        othSummary.put("matrixCount", Integer.valueOf(asInt(othScan.get("matrixCount"), 0)));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("mods", mods);
        out.put("proghatch", phSummary);
        out.put("messtech", mtSummary);
        out.put("oth", othSummary);
        return out;
    }

    public Map<String, Object> getProgHatch() throws Exception {
        if (!progHatches.isModLoaded()) {
            return emptyProgHatch();
        }
        long t0 = System.nanoTime();
        Map<String, Object> res = ctx.runOnMainThread(() -> progHatches.scan())
            .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "addons.proghatch", System.nanoTime() - t0);
        if (res == null) {
            return emptyProgHatch();
        }
        res.put("ok", Boolean.TRUE);
        return res;
    }

    public Map<String, Object> getMessTechReactors() throws Exception {
        if (!messTech.isModLoaded()) {
            return emptyMessTech();
        }
        long t0 = System.nanoTime();
        Map<String, Object> res = ctx.runOnMainThread(() -> messTech.scanReactors())
            .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "addons.messtech", System.nanoTime() - t0);
        if (res == null) {
            return emptyMessTech();
        }
        res.put("ok", Boolean.TRUE);
        return res;
    }

    public Map<String, Object> emergencyStopReactor(int dim, int x, int y, int z,
        String username, boolean isOp, boolean isGuest) throws Exception {
        if (isGuest) {
            throw new SecurityException("访客只读会话禁止执行 MessTech 核反应堆紧急停堆");
        }
        if (y < 0 || y > 255) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 范围内");
        }

        String actor = (username != null && !username.trim().isEmpty())
            ? username.trim() : (isOp ? "OP" : "unknown");
        String coord = "D" + dim + "(" + x + "," + y + "," + z + ")";

        if (!messTech.isModLoaded()) {
            Map<String, Object> notLoaded = new LinkedHashMap<String, Object>();
            notLoaded.put("ok", Boolean.FALSE);
            notLoaded.put("code", "mod_not_loaded");
            notLoaded.put("message", "MessTech 模组未加载");
            notLoaded.put("dim", Integer.valueOf(dim));
            notLoaded.put("x", Integer.valueOf(x));
            notLoaded.put("y", Integer.valueOf(y));
            notLoaded.put("z", Integer.valueOf(z));
            return notLoaded;
        }

        Map<String, Object> res = ctx.runOnMainThread(() -> messTech.emergencyStopReactor(dim, x, y, z))
            .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        if (res == null) {
            res = new LinkedHashMap<String, Object>();
            res.put("ok", Boolean.FALSE);
            res.put("code", "internal_error");
            res.put("message", "紧急停堆调用未返回结果");
            res.put("dim", Integer.valueOf(dim));
            res.put("x", Integer.valueOf(x));
            res.put("y", Integer.valueOf(y));
            res.put("z", Integer.valueOf(z));
        }

        double heat = asDouble(res.get("heatPercent"), 0.0D);
        boolean ok = Boolean.TRUE.equals(res.get("ok"));
        String code = res.get("code") != null ? String.valueOf(res.get("code")) : (ok ? "stopped" : "failed");
        ctx.recordAudit("ext", actor, "messtech.reactor.emergency_stop", coord,
            "heat=" + heat + " ok=" + ok + " code=" + code);

        if (ctx.logger() != null) {
            ctx.logger().warn(
                "[ext.addons] messtech.reactor.emergency_stop actor={} op={} target={} heat={} ok={} code={}",
                actor, Boolean.valueOf(isOp), coord, Double.valueOf(heat), Boolean.valueOf(ok), code);
        }
        return res;
    }

    public Map<String, Object> getOth() throws Exception {
        if (!oth.isModLoaded()) {
            return emptyOth();
        }
        long t0 = System.nanoTime();
        Map<String, Object> res = ctx.runOnMainThread(() -> oth.scan())
            .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "addons.oth", System.nanoTime() - t0);
        if (res == null) {
            return emptyOth();
        }
        res.put("ok", Boolean.TRUE);
        return res;
    }

    /**
     * Periodic 5-second safety monitor for MessTech {@code MTReactor}s.
     * Emits urgent {@code ERROR} alerts via {@code alerts.emit.v1} (60-second per-reactor debounce)
     * whenever any loaded reactor has {@code meltdownCountdownActive == true} or
     * {@code hottestPageHeatPercent >= 80}.
     *
     * @return number of alerts emitted in this cycle
     */
    @SuppressWarnings("unchecked")
    public int runSafetyMonitorCycle() {
        if (!messTech.isModLoaded()) {
            return 0;
        }
        if (!monitorInFlight.compareAndSet(false, true)) {
            return 0;
        }
        try {
            Map<String, Object> scan = ctx.runOnMainThread(() -> messTech.scanReactors())
                .get(3L, TimeUnit.SECONDS);
            if (scan == null) {
                return 0;
            }
            Object rawList = scan.get("reactors");
            if (!(rawList instanceof List)) {
                return 0;
            }
            List<?> reactors = (List<?>) rawList;
            long now = clockMs.getAsLong();
            int emitted = 0;

            for (int i = 0; i < reactors.size(); i++) {
                Object item = reactors.get(i);
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<String, Object> r = (Map<String, Object>) item;
                boolean meltdown = Boolean.TRUE.equals(r.get("meltdownCountdownActive"));
                double heat = asDouble(r.get("hottestPageHeatPercent"), 0.0D);
                if (!meltdown && heat < CRITICAL_HEAT_PERCENT) {
                    continue;
                }

                int dim = asInt(r.get("dim"), 0);
                int x = asInt(r.get("x"), 0);
                int y = asInt(r.get("y"), 0);
                int z = asInt(r.get("z"), 0);
                String coordKey = "D" + dim + ":" + x + ":" + y + ":" + z;

                Long prev = lastReactorAlertMs.get(coordKey);
                if (prev != null && (now - prev.longValue()) < ALERT_DEBOUNCE_MS) {
                    continue;
                }

                if (ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_ALERTS_EMIT)) {
                    lastReactorAlertMs.put(coordKey, Long.valueOf(now));
                    String name = r.get("name") != null ? String.valueOf(r.get("name")) : "MTReactor";
                    double countdownSec = asDouble(r.get("meltdownCountdownSeconds"), 0.0D);
                    boolean stable = !Boolean.FALSE.equals(r.get("reactorStable"));
                    String coordDisp = "D" + dim + "(" + x + "," + y + "," + z + ")";

                    String title = meltdown
                        ? ("[核堆熔毁倒计时] " + name + " " + coordDisp)
                        : ("[核堆过热紧急告警] " + name + " " + coordDisp);
                    StringBuilder msg = new StringBuilder();
                    msg.append("MessTech MTReactor 最高页热量 ").append(heat).append("%");
                    if (meltdown) {
                        msg.append("，熔毁倒计时已激活 (剩余 ").append(countdownSec).append("s)");
                    }
                    if (!stable) {
                        msg.append("，反应堆状态不稳定");
                    }
                    msg.append("，坐标 ").append(coordDisp).append("，请立即前往 GridDeck 执行紧急停堆！");

                    Map<String, Object> alertPayload = new LinkedHashMap<String, Object>();
                    alertPayload.put("severity", "ERROR");
                    alertPayload.put("title", title);
                    alertPayload.put("message", msg.toString());
                    alertPayload.put("source", "ext.addons.messtech");
                    alertPayload.put("metric", meltdown ? "messtech_reactor_meltdown" : "messtech_reactor_heat");
                    alertPayload.put("value", Double.valueOf(heat));
                    alertPayload.put("threshold", Double.valueOf(CRITICAL_HEAT_PERCENT));
                    alertPayload.put("ruleId", "addons:messtech:" + coordKey);
                    alertPayload.put("ruleName", "MessTech MTReactor 核安全监测");

                    ctx.contracts().call(CONTRACT_ALERTS_EMIT, alertPayload, 3000L);
                    emitted++;
                }
            }

            if (lastReactorAlertMs.size() > 64) {
                Iterator<Map.Entry<String, Long>> it = lastReactorAlertMs.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().longValue() > STALE_DEBOUNCE_PRUNE_MS) {
                        it.remove();
                    }
                }
            }
            return emitted;
        } catch (Throwable t) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.addons] MessTech safety monitor cycle skipped: {}", t.getMessage());
            }
            return 0;
        } finally {
            monitorInFlight.set(false);
        }
    }

    public void shutdown() {
        lastReactorAlertMs.clear();
    }

    // ---- Empty Fallbacks & Converters ----

    private Map<String, Object> emptyProgHatch() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.FALSE);
        out.put("modVersion", progHatches.getDetectedVersion());
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("scannedTileEntities", Integer.valueOf(0));
        out.put("truncated", Boolean.FALSE);
        out.put("anchorAlertCount", Integer.valueOf(0));
        out.put("warningAnchorCount", Integer.valueOf(0));
        out.put("diagnosticCount", Integer.valueOf(0));
        out.put("issueCount", Integer.valueOf(0));
        out.put("anchorAlerts", Collections.emptyList());
        out.put("hatchDiagnostics", Collections.emptyList());
        return out;
    }

    private Map<String, Object> emptyMessTech() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.FALSE);
        out.put("modVersion", messTech.getDetectedVersion());
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("scannedTileEntities", Integer.valueOf(0));
        out.put("truncated", Boolean.FALSE);
        out.put("reactorCount", Integer.valueOf(0));
        out.put("criticalCount", Integer.valueOf(0));
        out.put("meltdownCount", Integer.valueOf(0));
        out.put("maxHeatPercent", Double.valueOf(0.0D));
        out.put("reactors", Collections.emptyList());
        return out;
    }

    private Map<String, Object> emptyOth() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.FALSE);
        out.put("modVersion", oth.getDetectedVersion());
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("scannedTileEntities", Integer.valueOf(0));
        out.put("truncated", Boolean.FALSE);
        out.put("totalEntanglementBalance", Long.valueOf(0L));
        out.put("totalCreditedLaunches", Integer.valueOf(0));
        out.put("dimensionCount", Integer.valueOf(0));
        out.put("matrixCount", Integer.valueOf(0));
        out.put("entanglementPoints", Collections.emptyList());
        out.put("voidNexusMatrices", Collections.emptyList());
        return out;
    }

    private static Map<String, Object> modMeta(boolean loaded, String status, String version) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("loaded", Boolean.valueOf(loaded));
        m.put("status", status != null ? status : (loaded ? "ACTIVE" : "SKIPPED"));
        m.put("version", version != null ? version : "");
        return m;
    }

    private static int asInt(Object v, int def) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        return def;
    }

    private static long asLong(Object v, long def) {
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        return def;
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
        }
        return def;
    }
}
