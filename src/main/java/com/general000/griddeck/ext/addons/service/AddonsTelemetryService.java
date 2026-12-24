package com.general000.griddeck.ext.addons.service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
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
    public static final long OVERVIEW_CACHE_TTL_MS = 3_000L;
    private static final long STALE_DEBOUNCE_PRUNE_MS = 600_000L;
    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;

    private static final class RawOverviewSnapshot {
        final long capturedAtMs;
        final Map<String, Object> progHatch;
        final Map<String, Object> messTech;
        final Map<String, Object> oth;

        RawOverviewSnapshot(long capturedAtMs, Map<String, Object> progHatch,
            Map<String, Object> messTech, Map<String, Object> oth) {
            this.capturedAtMs = capturedAtMs;
            this.progHatch = progHatch;
            this.messTech = messTech;
            this.oth = oth;
        }
    }

    private final GridDeckContext ctx;
    private final ProgHatchesGateway progHatches;
    private final MessTechGateway messTech;
    private final OthGateway oth;
    private final LongSupplier clockMs;

    private final Map<String, Long> lastReactorAlertMs = new ConcurrentHashMap<String, Long>();
    private final AtomicBoolean monitorInFlight = new AtomicBoolean(false);
    private volatile RawOverviewSnapshot cachedOverview;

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

    /**
     * Batched overview across ProgrammableHatches, MessTech, and OTH using a SINGLE
     * {@code ctx.runOnMainThread} pass with a 3-second TTL raw snapshot cache, strictly filtered
     * per caller ownership for non-OP sessions.
     */
    public Map<String, Object> getOverview(String sid, String username, boolean isOp) throws Exception {
        String effectiveOwner = resolveEffectiveOwner(sid, username, isOp);
        RawOverviewSnapshot raw = getOrFetchOverviewRaw();

        Map<String, Object> phScan = progHatches.isModLoaded()
            ? filterProgHatch(raw.progHatch, effectiveOwner) : emptyProgHatch();
        Map<String, Object> mtScan = messTech.isModLoaded()
            ? filterMessTech(raw.messTech, effectiveOwner) : emptyMessTech();
        Map<String, Object> othScan = oth.isModLoaded()
            ? filterOth(raw.oth, effectiveOwner) : emptyOth();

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
        if (Boolean.TRUE.equals(mtScan.get("degraded")) || Boolean.TRUE.equals(mtScan.get("truncated"))) {
            mtSummary.put("degraded", Boolean.TRUE);
            if (mtScan.get("warning") != null) {
                mtSummary.put("warning", mtScan.get("warning"));
            }
        }

        Map<String, Object> othSummary = new LinkedHashMap<String, Object>();
        othSummary.put("available", Boolean.valueOf(oth.isModLoaded()));
        othSummary.put("dimensionCount", Integer.valueOf(asInt(othScan.get("dimensionCount"), 0)));
        othSummary.put("totalEntanglementBalance", Long.valueOf(asLong(othScan.get("totalEntanglementBalance"), 0L)));
        othSummary.put("totalEntanglementBalanceText",
            othScan.get("totalEntanglementBalanceText") != null
                ? String.valueOf(othScan.get("totalEntanglementBalanceText"))
                : String.valueOf(asLong(othScan.get("totalEntanglementBalance"), 0L)));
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

    public Map<String, Object> getProgHatch(String sid, String username, boolean isOp) throws Exception {
        if (!progHatches.isModLoaded()) {
            return emptyProgHatch();
        }
        String effectiveOwner = resolveEffectiveOwner(sid, username, isOp);
        RawOverviewSnapshot cached = getFreshCacheOrNull();
        Map<String, Object> raw;
        if (cached != null && cached.progHatch != null) {
            raw = cached.progHatch;
        } else {
            long t0 = System.nanoTime();
            raw = ctx.runOnMainThread(() -> progHatches.scan())
                .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            ctx.recordStageTiming("snapshot", "addons.proghatch", System.nanoTime() - t0);
        }
        if (raw == null) {
            return emptyProgHatch();
        }
        return filterProgHatch(raw, effectiveOwner);
    }

    public Map<String, Object> getMessTechReactors(String sid, String username, boolean isOp) throws Exception {
        if (!messTech.isModLoaded()) {
            return emptyMessTech();
        }
        String effectiveOwner = resolveEffectiveOwner(sid, username, isOp);
        RawOverviewSnapshot cached = getFreshCacheOrNull();
        Map<String, Object> raw;
        if (cached != null && cached.messTech != null) {
            raw = cached.messTech;
        } else {
            long t0 = System.nanoTime();
            raw = ctx.runOnMainThread(() -> messTech.scanReactors())
                .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            ctx.recordStageTiming("snapshot", "addons.messtech", System.nanoTime() - t0);
        }
        if (raw == null) {
            return emptyMessTech();
        }
        return filterMessTech(raw, effectiveOwner);
    }

    public Map<String, Object> emergencyStopReactor(String sid, int dim, int x, int y, int z,
        String username, boolean isOp) throws Exception {
        boolean isGuest = !isOp && ctx != null && ctx.sessions() != null && sid != null
            && ctx.sessions().isGuest(sid);
        String actor = (username != null && !username.trim().isEmpty())
            ? username.trim() : (isOp ? "OP" : "unknown");
        String coord = "D" + dim + "(" + x + "," + y + "," + z + ")";

        if (isGuest) {
            auditDeniedStop(actor, coord, "guest_session");
            throw new SecurityException("访客只读会话禁止执行 MessTech 核反应堆紧急停堆");
        }
        if (!isOp && (username == null || username.trim().isEmpty())) {
            auditDeniedStop(actor, coord, "empty_username");
            throw new SecurityException("未认证会话禁止执行 MessTech 核反应堆紧急停堆");
        }
        if (y < 0 || y > 255) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 范围内");
        }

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

        Map<String, Object> res;
        try {
            res = ctx.runOnMainThread(() -> messTech.emergencyStopReactor(dim, x, y, z, actor, isOp))
                .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof SecurityException) {
                auditDeniedStop(actor, coord, cause.getMessage());
                throw (SecurityException) cause;
            }
            if (cause instanceof IllegalArgumentException) {
                throw (IllegalArgumentException) cause;
            }
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        } finally {
            this.cachedOverview = null;
        }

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

    public Map<String, Object> getOth(String sid, String username, boolean isOp) throws Exception {
        if (!oth.isModLoaded()) {
            return emptyOth();
        }
        String effectiveOwner = resolveEffectiveOwner(sid, username, isOp);
        RawOverviewSnapshot cached = getFreshCacheOrNull();
        Map<String, Object> raw;
        if (cached != null && cached.oth != null) {
            raw = cached.oth;
        } else {
            long t0 = System.nanoTime();
            raw = ctx.runOnMainThread(() -> oth.scan())
                .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
            ctx.recordStageTiming("snapshot", "addons.oth", System.nanoTime() - t0);
        }
        if (raw == null) {
            return emptyOth();
        }
        return filterOth(raw, effectiveOwner);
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
        if (ctx != null && ctx.isScanningPaused()) {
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
        cachedOverview = null;
        lastReactorAlertMs.clear();
    }

    // ---- Batched Main-Thread Snapshot & Strict Owner Filtering ----

    private RawOverviewSnapshot getFreshCacheOrNull() {
        RawOverviewSnapshot snap = this.cachedOverview;
        if (snap == null) {
            return null;
        }
        long age = clockMs.getAsLong() - snap.capturedAtMs;
        if (age >= 0L && age < OVERVIEW_CACHE_TTL_MS) {
            return snap;
        }
        return null;
    }

    private RawOverviewSnapshot getOrFetchOverviewRaw() throws Exception {
        RawOverviewSnapshot cached = getFreshCacheOrNull();
        if (cached != null) {
            return cached;
        }
        boolean anyLoaded = progHatches.isModLoaded() || messTech.isModLoaded() || oth.isModLoaded();
        if (!anyLoaded) {
            RawOverviewSnapshot empty = new RawOverviewSnapshot(
                clockMs.getAsLong(), emptyProgHatch(), emptyMessTech(), emptyOth());
            this.cachedOverview = empty;
            return empty;
        }

        long t0 = System.nanoTime();
        RawOverviewSnapshot fresh = ctx.runOnMainThread(() -> {
            Map<String, Object> ph = progHatches.isModLoaded() ? progHatches.scan() : emptyProgHatch();
            Map<String, Object> mt = messTech.isModLoaded() ? messTech.scanReactors() : emptyMessTech();
            Map<String, Object> ot = oth.isModLoaded() ? oth.scan() : emptyOth();
            return new RawOverviewSnapshot(
                clockMs.getAsLong(),
                ph != null ? ph : emptyProgHatch(),
                mt != null ? mt : emptyMessTech(),
                ot != null ? ot : emptyOth());
        }).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        ctx.recordStageTiming("snapshot", "addons.overview", System.nanoTime() - t0);
        this.cachedOverview = fresh;
        return fresh;
    }

    private String resolveEffectiveOwner(String sid, String username, boolean isOp) {
        if (isOp) {
            return null;
        }
        if (ctx != null && ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
            String guestOwner = ctx.sessions().getGuestOwner(sid);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return username != null ? username.trim() : "";
    }

    private static boolean ownerMatches(String effectiveOwner, Object rawRowOwner) {
        if (effectiveOwner == null) {
            return true;
        }
        if (effectiveOwner.isEmpty()) {
            return false;
        }
        String rowOwner = rawRowOwner != null ? String.valueOf(rawRowOwner).trim() : "";
        if (rowOwner.isEmpty()) {
            return false;
        }
        return rowOwner.equalsIgnoreCase(effectiveOwner);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> filterProgHatch(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) {
            return emptyProgHatch();
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        out.put("ok", Boolean.TRUE);
        if (effectiveOwner == null) {
            return out;
        }

        List<Map<String, Object>> filteredAnchors = new ArrayList<Map<String, Object>>();
        int warningAnchors = 0;
        Object rawAnchors = raw.get("anchorAlerts");
        if (rawAnchors instanceof List) {
            for (Object item : (List<?>) rawAnchors) {
                if (item instanceof Map) {
                    Map<String, Object> row = (Map<String, Object>) item;
                    if (ownerMatches(effectiveOwner, row.get("owner"))) {
                        filteredAnchors.add(row);
                        if (Boolean.TRUE.equals(row.get("hasWarning"))) {
                            warningAnchors++;
                        }
                    }
                }
            }
        }

        List<Map<String, Object>> filteredDiags = new ArrayList<Map<String, Object>>();
        int issueCount = 0;
        Object rawDiags = raw.get("hatchDiagnostics");
        if (rawDiags instanceof List) {
            for (Object item : (List<?>) rawDiags) {
                if (item instanceof Map) {
                    Map<String, Object> row = (Map<String, Object>) item;
                    if (ownerMatches(effectiveOwner, row.get("owner"))) {
                        filteredDiags.add(row);
                        if (Boolean.TRUE.equals(row.get("hasIssue"))) {
                            issueCount++;
                        }
                    }
                }
            }
        }

        out.put("anchorAlerts", filteredAnchors);
        out.put("hatchDiagnostics", filteredDiags);
        out.put("anchorAlertCount", Integer.valueOf(filteredAnchors.size()));
        out.put("warningAnchorCount", Integer.valueOf(warningAnchors));
        out.put("diagnosticCount", Integer.valueOf(filteredDiags.size()));
        out.put("issueCount", Integer.valueOf(issueCount));
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> filterMessTech(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) {
            return emptyMessTech();
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        out.put("ok", Boolean.TRUE);
        if (effectiveOwner == null) {
            return out;
        }

        List<Map<String, Object>> filteredReactors = new ArrayList<Map<String, Object>>();
        int criticalCount = 0;
        int meltdownCount = 0;
        double maxHeat = 0.0D;
        Object rawReactors = raw.get("reactors");
        if (rawReactors instanceof List) {
            for (Object item : (List<?>) rawReactors) {
                if (item instanceof Map) {
                    Map<String, Object> row = (Map<String, Object>) item;
                    if (ownerMatches(effectiveOwner, row.get("owner"))) {
                        filteredReactors.add(row);
                        double h = asDouble(row.get("hottestPageHeatPercent"), 0.0D);
                        if (h > maxHeat) {
                            maxHeat = h;
                        }
                        if (Boolean.TRUE.equals(row.get("critical"))) {
                            criticalCount++;
                        }
                        if (Boolean.TRUE.equals(row.get("meltdownCountdownActive"))) {
                            meltdownCount++;
                        }
                    }
                }
            }
        }

        out.put("reactors", filteredReactors);
        out.put("reactorCount", Integer.valueOf(filteredReactors.size()));
        out.put("criticalCount", Integer.valueOf(criticalCount));
        out.put("meltdownCount", Integer.valueOf(meltdownCount));
        out.put("maxHeatPercent", Double.valueOf(Math.round(maxHeat * 10.0D) / 10.0D));
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> filterOth(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) {
            return emptyOth();
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        out.put("ok", Boolean.TRUE);
        if (effectiveOwner == null) {
            return out;
        }

        List<Map<String, Object>> filteredPoints = new ArrayList<Map<String, Object>>();
        BigInteger totalBalanceBig = BigInteger.ZERO;
        long totalLaunchesLong = 0L;
        Object rawPoints = raw.get("entanglementPoints");
        if (rawPoints instanceof List) {
            for (Object item : (List<?>) rawPoints) {
                if (item instanceof Map) {
                    Map<String, Object> row = (Map<String, Object>) item;
                    if (ownerMatches(effectiveOwner, row.get("owner"))) {
                        filteredPoints.add(row);
                        Object balVal = row.get("balanceText") != null ? row.get("balanceText") : row.get("balance");
                        totalBalanceBig = totalBalanceBig.add(asBigInteger(balVal));
                        totalLaunchesLong += Math.max(0, asInt(row.get("creditedLaunches"), 0));
                    }
                }
            }
        }

        List<Map<String, Object>> filteredMatrices = new ArrayList<Map<String, Object>>();
        Object rawMatrices = raw.get("voidNexusMatrices");
        if (rawMatrices instanceof List) {
            for (Object item : (List<?>) rawMatrices) {
                if (item instanceof Map) {
                    Map<String, Object> row = (Map<String, Object>) item;
                    if (ownerMatches(effectiveOwner, row.get("owner"))) {
                        filteredMatrices.add(row);
                    }
                }
            }
        }

        out.put("entanglementPoints", filteredPoints);
        out.put("voidNexusMatrices", filteredMatrices);
        out.put("dimensionCount", Integer.valueOf(filteredPoints.size()));
        out.put("totalEntanglementBalance", Long.valueOf(clampToLong(totalBalanceBig)));
        out.put("totalEntanglementBalanceText", totalBalanceBig.toString());
        out.put("totalCreditedLaunches", Integer.valueOf((int) Math.min((long) Integer.MAX_VALUE, totalLaunchesLong)));
        out.put("matrixCount", Integer.valueOf(filteredMatrices.size()));
        return out;
    }

    private void auditDeniedStop(String actor, String coord, String reason) {
        if (ctx != null) {
            ctx.recordAudit("ext", actor, "messtech.reactor.emergency_stop.denied", coord,
                "reason=" + (reason != null ? reason : "denied"));
            if (ctx.logger() != null) {
                ctx.logger().warn("[ext.addons] Denied messtech.reactor.emergency_stop actor={} target={} reason={}",
                    actor, coord, reason);
            }
        }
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
        out.put("degraded", Boolean.FALSE);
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
        out.put("totalEntanglementBalanceText", "0");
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

    private static BigInteger asBigInteger(Object v) {
        if (v == null) {
            return BigInteger.ZERO;
        }
        if (v instanceof BigInteger) {
            return (BigInteger) v;
        }
        if (v instanceof BigDecimal) {
            return ((BigDecimal) v).toBigInteger();
        }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? BigInteger.ZERO : BigDecimal.valueOf(d).toBigInteger();
        }
        if (v instanceof Number) {
            return BigInteger.valueOf(((Number) v).longValue());
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if (!s.isEmpty()) {
                try {
                    return new BigInteger(s);
                } catch (NumberFormatException ignored) {
                    try {
                        return new BigDecimal(s).toBigInteger();
                    } catch (NumberFormatException ignored2) {}
                }
            }
        }
        return BigInteger.ZERO;
    }

    private static long clampToLong(BigInteger bi) {
        if (bi == null) {
            return 0L;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            return Long.MAX_VALUE;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0) {
            return Long.MIN_VALUE;
        }
        return bi.longValue();
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
        }
        return def;
    }
}
