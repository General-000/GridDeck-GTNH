package com.general000.griddeck.ext.gt.service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.model.BatteryBufferInfo;
import com.general000.griddeck.ext.gt.model.GtPowerScanResult;
import com.general000.griddeck.ext.gt.model.LscInfo;
import com.general000.griddeck.ext.gt.model.PowerHistoryPoint;

/**
 * Pure-Java GregTech power telemetry service:
 * <ul>
 *   <li>Aggregates loaded LSC supercapacitors, GT Battery Buffers, and GT5U Wireless EU.</li>
 *   <li>Computes live {@code wirelessDeltaEuPerTick} across consecutive {@link BigInteger} samples.</li>
 *   <li>Optionally enriches with AE2 power via {@code ae.power.query.v1} (graceful degradation).</li>
 *   <li>Maintains a 180-point rolling history ring buffer ({@code ts, lscIn, lscOut, lscFillPct, wirelessDelta, aeUsage}).</li>
 * </ul>
 */
public final class GtPowerService {

    public static final int HISTORY_CAPACITY = 180;
    private static final long MAX_DELTA_WINDOW_MS = 600_000L;
    private static final long POLL_IDLE_GAP_MS = 4_500L;
    private static final BigInteger MAX_LONG_BI = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger MIN_LONG_BI = BigInteger.valueOf(Long.MIN_VALUE);

    private static final class WirelessSample {
        final BigInteger eu;
        final long tsMs;
        final BigInteger lastDeltaPerTick;

        WirelessSample(BigInteger eu, long tsMs, BigInteger lastDeltaPerTick) {
            this.eu = eu;
            this.tsMs = tsMs;
            this.lastDeltaPerTick = lastDeltaPerTick;
        }
    }

    private final GridDeckContext ctx;
    private final GtWorldBridge bridge;
    private final LongSupplier clockMs;

    private final ArrayDeque<PowerHistoryPoint> historyRing = new ArrayDeque<PowerHistoryPoint>(HISTORY_CAPACITY);
    private final ConcurrentHashMap<String, WirelessSample> lastWireless = new ConcurrentHashMap<String, WirelessSample>();
    private volatile long lastSampleAtMs = 0L;

    public GtPowerService(GridDeckContext ctx, GtWorldBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis);
    }

    public GtPowerService(GridDeckContext ctx, GtWorldBridge bridge, LongSupplier clockMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    public Map<String, Object> getSnapshot(String requestedOwner, String callerUser, String bridgeId) throws Exception {
        long t0 = System.nanoTime();
        GtPowerScanResult scan = ctx.runOnMainThread(() -> bridge.scanPower(requestedOwner, callerUser))
            .get(4, TimeUnit.SECONDS);
        if (scan == null) {
            scan = new GtPowerScanResult();
        }
        long nowMs = clockMs.getAsLong();

        // 1. Aggregate LSC totals using BigInteger to support endgame capacities > 2^63
        BigInteger lscStoredTotal = BigInteger.ZERO;
        BigInteger lscCapTotal = BigInteger.ZERO;
        long lscInTotal = 0L;
        long lscOutTotal = 0L;
        for (int i = 0; i < scan.lscs.size(); i++) {
            LscInfo lsc = scan.lscs.get(i);
            lscStoredTotal = lscStoredTotal.add(parseBigInt(lsc.storedEu));
            lscCapTotal = lscCapTotal.add(parseBigInt(lsc.capacityEu));
            lscInTotal = saturatingAdd(lscInTotal, lsc.inputEuPerTick);
            lscOutTotal = saturatingAdd(lscOutTotal, lsc.outputEuPerTick);
        }
        double lscFillPct = computeFillPct(lscStoredTotal, lscCapTotal);
        long lscNetTotal = saturatingSub(lscInTotal, lscOutTotal);

        // 2. Aggregate Battery Buffer totals
        BigInteger batStoredTotal = BigInteger.ZERO;
        BigInteger batCapTotal = BigInteger.ZERO;
        for (int i = 0; i < scan.batteryBuffers.size(); i++) {
            BatteryBufferInfo bat = scan.batteryBuffers.get(i);
            batStoredTotal = batStoredTotal.add(BigInteger.valueOf(Math.max(0L, bat.storedEu)));
            batCapTotal = batCapTotal.add(BigInteger.valueOf(Math.max(0L, bat.capacityEu)));
        }
        double batFillPct = computeFillPct(batStoredTotal, batCapTotal);

        // 3. Compute live wireless EU/t delta from consecutive BigInteger readings
        String wirelessKey = normalizeOwnerKey(
            notBlank(requestedOwner) ? requestedOwner : scan.primaryWirelessOwner);
        BigInteger currentWirelessEu = parseBigInt(scan.primaryWirelessStoredEu);
        BigInteger wirelessDeltaBi = computeAndStoreWirelessDelta(wirelessKey, currentWirelessEu, nowMs);
        long wirelessDeltaLong = clampToLong(wirelessDeltaBi);

        // 4. Optional AE2 power contract query (ae.power.query.v1) with graceful degradation
        Map<String, Object> aeSection = queryAePower(bridgeId);
        double aeUsage = asDouble(aeSection.get("avgUsageAePerTick"), 0.0D);

        // 5. Push sample into 180-point rolling ring buffer
        recordHistoryPoint(new PowerHistoryPoint(
            nowMs, lscInTotal, lscOutTotal, lscFillPct, wirelessDeltaLong, aeUsage));
        lastSampleAtMs = nowMs;

        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "gt.power", elapsedNs);
        ctx.recordCacheCount("lsc", scan.lscs.size());

        // 6. Build response envelope
        Map<String, Object> wirelessMap = new LinkedHashMap<String, Object>();
        wirelessMap.put("available", Boolean.valueOf(scan.wirelessAvailable));
        wirelessMap.put("owner", scan.primaryWirelessOwner != null ? scan.primaryWirelessOwner : "");
        wirelessMap.put("uuid", scan.primaryWirelessUuid != null ? scan.primaryWirelessUuid : "");
        wirelessMap.put("storedEu", currentWirelessEu.toString());
        wirelessMap.put("deltaEuPerTick", Long.valueOf(wirelessDeltaLong));
        wirelessMap.put("deltaEuPerTickStr", wirelessDeltaBi.toString());
        wirelessMap.put("owners", scan.wirelessOwners);

        Map<String, Object> lscMap = new LinkedHashMap<String, Object>();
        lscMap.put("count", Integer.valueOf(scan.lscs.size()));
        lscMap.put("totalStoredEu", lscStoredTotal.toString());
        lscMap.put("totalCapacityEu", lscCapTotal.toString());
        lscMap.put("fillPct", Double.valueOf(lscFillPct));
        lscMap.put("totalInputEuPerTick", Long.valueOf(lscInTotal));
        lscMap.put("totalOutputEuPerTick", Long.valueOf(lscOutTotal));
        lscMap.put("netEuPerTick", Long.valueOf(lscNetTotal));
        lscMap.put("items", scan.lscs);

        Map<String, Object> batMap = new LinkedHashMap<String, Object>();
        batMap.put("count", Integer.valueOf(scan.batteryBuffers.size()));
        batMap.put("totalStoredEu", batStoredTotal.toString());
        batMap.put("totalCapacityEu", batCapTotal.toString());
        batMap.put("fillPct", Double.valueOf(batFillPct));
        batMap.put("items", scan.batteryBuffers);

        Map<String, Object> scanMeta = new LinkedHashMap<String, Object>();
        scanMeta.put("scannedTileEntities", Integer.valueOf(scan.scannedTileEntities));
        scanMeta.put("truncated", Boolean.valueOf(scan.truncated));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("gtAvailable", Boolean.valueOf(scan.gtAvailable));
        out.put("timestamp", Long.valueOf(nowMs));
        out.put("wireless", wirelessMap);
        out.put("lsc", lscMap);
        out.put("batteryBuffers", batMap);
        out.put("ae", aeSection);
        out.put("scanMeta", scanMeta);
        return out;
    }

    public Map<String, Object> getHistory(int limit) {
        int clamped = Math.max(1, Math.min(HISTORY_CAPACITY, limit > 0 ? limit : HISTORY_CAPACITY));
        List<PowerHistoryPoint> points = snapshotHistoryPoints(clamped);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("capacity", Integer.valueOf(HISTORY_CAPACITY));
        out.put("count", Integer.valueOf(points.size()));
        out.put("points", points);
        return out;
    }

    public List<PowerHistoryPoint> snapshotHistoryPoints(int limit) {
        int clamped = Math.max(1, Math.min(HISTORY_CAPACITY, limit > 0 ? limit : HISTORY_CAPACITY));
        synchronized (historyRing) {
            int size = historyRing.size();
            int skip = Math.max(0, size - clamped);
            List<PowerHistoryPoint> out = new ArrayList<PowerHistoryPoint>(Math.min(size, clamped));
            int idx = 0;
            for (PowerHistoryPoint pt : historyRing) {
                if (idx >= skip) {
                    out.add(pt);
                }
                idx++;
            }
            return out;
        }
    }

    /**
     * Lightweight background sampler invoked periodically by {@code GtExtension} so the power chart
     * accumulates recent history even before the user opens the Power panel.
     */
    public void pollSampleIfIdle() {
        long now = clockMs.getAsLong();
        if (lastSampleAtMs > 0L && (now - lastSampleAtMs) < POLL_IDLE_GAP_MS) {
            return;
        }
        try {
            getSnapshot(null, null, null);
        } catch (Throwable t) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gt] Background power sample skipped: {}", t.getMessage());
            }
        }
    }

    public void shutdown() {
        synchronized (historyRing) {
            historyRing.clear();
        }
        lastWireless.clear();
        lastSampleAtMs = 0L;
    }

    private void recordHistoryPoint(PowerHistoryPoint point) {
        synchronized (historyRing) {
            if (historyRing.size() >= HISTORY_CAPACITY) {
                historyRing.removeFirst();
            }
            historyRing.addLast(point);
        }
    }

    private BigInteger computeAndStoreWirelessDelta(String key, BigInteger currentEu, long nowMs) {
        WirelessSample prev = lastWireless.get(key);
        BigInteger deltaPerTick = BigInteger.ZERO;
        if (prev != null) {
            long elapsedMs = nowMs - prev.tsMs;
            if (elapsedMs > 0L && elapsedMs <= MAX_DELTA_WINDOW_MS) {
                BigInteger diff = currentEu.subtract(prev.eu);
                BigDecimal rate = new BigDecimal(diff)
                    .multiply(BigDecimal.valueOf(50L))
                    .divide(BigDecimal.valueOf(elapsedMs), 0, RoundingMode.HALF_UP);
                deltaPerTick = rate.toBigInteger();
            } else if (elapsedMs == 0L && prev.lastDeltaPerTick != null) {
                deltaPerTick = prev.lastDeltaPerTick;
            }
        }
        lastWireless.put(key, new WirelessSample(currentEu, nowMs, deltaPerTick));
        return deltaPerTick;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> queryAePower(String bridgeId) {
        Map<String, Object> fallback = new LinkedHashMap<String, Object>();
        fallback.put("available", Boolean.FALSE);
        fallback.put("storedAe", Double.valueOf(0.0D));
        fallback.put("capacityAe", Double.valueOf(0.0D));
        fallback.put("avgUsageAePerTick", Double.valueOf(0.0D));
        fallback.put("networks", Collections.emptyList());

        if (ctx.contracts() == null || !ctx.contracts().isAvailable("ae.power.query.v1")) {
            return fallback;
        }

        try {
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            if (notBlank(bridgeId)) {
                req.put("bridgeId", bridgeId.trim());
            }
            ContractResult cr = ctx.contracts().call("ae.power.query.v1", req, 1500L).get(2, TimeUnit.SECONDS);
            if (cr == null || !cr.isOk() || !(cr.getData() instanceof Map)) {
                return fallback;
            }
            Map<?, ?> raw = (Map<?, ?>) cr.getData();
            double stored = firstDouble(raw, "totalStoredAe", "storedAe", "storedPower", "stored", "totalStored");
            double cap = firstDouble(raw, "totalCapacityAe", "capacityAe", "maxStoredPower", "capacity", "totalCapacity");
            double usage = firstDouble(raw, "avgUsageAePerTick", "avgPowerUsage", "avgUsage", "idlePowerUsage", "usage");

            Map<String, Object> ae = new LinkedHashMap<String, Object>();
            Object availObj = raw.get("available");
            boolean avail = !(availObj instanceof Boolean) || ((Boolean) availObj).booleanValue();
            ae.put("available", Boolean.valueOf(avail));
            ae.put("storedAe", Double.valueOf(round2(stored)));
            ae.put("capacityAe", Double.valueOf(round2(cap)));
            ae.put("avgUsageAePerTick", Double.valueOf(round2(usage)));
            Object nets = raw.get("networks");
            ae.put("networks", nets instanceof List ? nets : Collections.emptyList());
            return ae;
        } catch (Throwable t) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gt] Optional ae.power.query.v1 call degraded: {}", t.getMessage());
            }
            return fallback;
        }
    }

    private static double firstDouble(Map<?, ?> m, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            Object v = m.get(keys[i]);
            if (v instanceof Number) {
                double d = ((Number) v).doubleValue();
                if (!Double.isNaN(d) && !Double.isInfinite(d)) return d;
            }
        }
        return 0.0D;
    }

    private static double asDouble(Object v, double def) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) return d;
        }
        return def;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }

    private static double computeFillPct(BigInteger stored, BigInteger capacity) {
        if (stored == null || capacity == null || capacity.signum() <= 0 || stored.signum() <= 0) {
            return 0.0D;
        }
        if (stored.compareTo(capacity) >= 0) {
            return 100.0D;
        }
        BigDecimal pct = new BigDecimal(stored)
            .multiply(BigDecimal.valueOf(100L))
            .divide(new BigDecimal(capacity), 2, RoundingMode.HALF_UP);
        return Math.max(0.0D, Math.min(100.0D, pct.doubleValue()));
    }

    private static BigInteger parseBigInt(String s) {
        if (s == null || s.trim().isEmpty()) return BigInteger.ZERO;
        try {
            return new BigInteger(s.trim());
        } catch (NumberFormatException ignored) {
            return BigInteger.ZERO;
        }
    }

    private static long clampToLong(BigInteger bi) {
        if (bi == null) return 0L;
        if (bi.compareTo(MAX_LONG_BI) > 0) return Long.MAX_VALUE;
        if (bi.compareTo(MIN_LONG_BI) < 0) return Long.MIN_VALUE;
        return bi.longValue();
    }

    private static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    private static long saturatingSub(long a, long b) {
        long r = a - b;
        if (((a ^ b) & (a ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    private static String normalizeOwnerKey(String owner) {
        return owner == null ? "" : owner.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
