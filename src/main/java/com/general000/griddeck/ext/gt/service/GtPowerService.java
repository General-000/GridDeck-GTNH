package com.general000.griddeck.ext.gt.service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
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
import com.general000.griddeck.ext.gt.model.WirelessPowerInfo;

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
    public static final long DEFAULT_SCAN_CACHE_TTL_MS = 3_000L;
    public static final int MAX_WIRELESS_CACHE = 128;
    private static final int MAX_SCAN_CACHE_ENTRIES = 64;
    private static final long MAX_DELTA_WINDOW_MS = 600_000L;
    private static final long POLL_IDLE_GAP_MS = 4_500L;
    private static final BigInteger MAX_LONG_BI = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger MIN_LONG_BI = BigInteger.valueOf(Long.MIN_VALUE);

    private static final class CachedScan {
        final GtPowerScanResult scan;
        final long fetchedAtMs;

        CachedScan(GtPowerScanResult scan, long fetchedAtMs) {
            this.scan = scan;
            this.fetchedAtMs = fetchedAtMs;
        }
    }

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
    private final long scanCacheTtlMs;

    private final ArrayDeque<PowerHistoryPoint> historyRing = new ArrayDeque<PowerHistoryPoint>(HISTORY_CAPACITY);
    private final ConcurrentHashMap<String, WirelessSample> lastWireless = new ConcurrentHashMap<String, WirelessSample>();
    private final ConcurrentHashMap<String, CachedScan> scanCache = new ConcurrentHashMap<String, CachedScan>();
    private volatile long lastSampleAtMs = 0L;

    public GtPowerService(GridDeckContext ctx, GtWorldBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis, DEFAULT_SCAN_CACHE_TTL_MS);
    }

    public GtPowerService(GridDeckContext ctx, GtWorldBridge bridge, LongSupplier clockMs) {
        this(ctx, bridge, clockMs, DEFAULT_SCAN_CACHE_TTL_MS);
    }

    public GtPowerService(GridDeckContext ctx, GtWorldBridge bridge, LongSupplier clockMs, long scanCacheTtlMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.scanCacheTtlMs = Math.max(0L, scanCacheTtlMs);
    }

    public Map<String, Object> getSnapshot(String requestedOwner, String callerUser, String bridgeId) throws Exception {
        return getSnapshot(requestedOwner, callerUser, bridgeId, true, "OP", "");
    }

    public Map<String, Object> getSnapshot(String requestedOwner, String callerUser, String bridgeId,
        boolean isOp, String role, String guestOwner) throws Exception {
        long t0 = System.nanoTime();
        long nowMs = clockMs.getAsLong();

        // Strict multiplayer isolation: non-OP callers CANNOT pass another player's owner
        final String effectiveOwner;
        final String scanRequestedOwner;
        final String scanCaller;
        if (isOp) {
            effectiveOwner = notBlank(requestedOwner) ? requestedOwner.trim() : "";
            scanRequestedOwner = notBlank(requestedOwner) ? requestedOwner.trim() : null;
            scanCaller = notBlank(callerUser) ? callerUser.trim() : null;
        } else {
            effectiveOwner = "GUEST".equalsIgnoreCase(safeStr(role).trim())
                ? safeStr(guestOwner).trim()
                : safeStr(callerUser).trim();
            scanRequestedOwner = notBlank(effectiveOwner) ? effectiveOwner : null;
            scanCaller = notBlank(effectiveOwner) ? effectiveOwner : null;
        }

        GtPowerScanResult scan = getOrScanPower(scanRequestedOwner, scanCaller, isOp, nowMs);

        // 1. Filter & aggregate LSC totals (strictly by GT5U owner for non-OP) using BigInteger
        List<Map<String, Object>> lscItemMaps = new ArrayList<Map<String, Object>>();
        BigInteger lscStoredTotal = BigInteger.ZERO;
        BigInteger lscCapTotal = BigInteger.ZERO;
        long lscInTotal = 0L;
        long lscOutTotal = 0L;
        for (int i = 0; i < scan.lscs.size(); i++) {
            LscInfo lsc = scan.lscs.get(i);
            if (lsc == null) continue;
            if (!canAccessOwner(lsc.owner, effectiveOwner, isOp)) continue;
            lscStoredTotal = lscStoredTotal.add(parseBigInt(lsc.storedEu));
            lscCapTotal = lscCapTotal.add(parseBigInt(lsc.capacityEu));
            lscInTotal = saturatingAdd(lscInTotal, lsc.inputEuPerTick);
            lscOutTotal = saturatingAdd(lscOutTotal, lsc.outputEuPerTick);
            // Convert LscInfo -> Map<String, Object> so MonitorBindingService.findLscItemMetric matches individual LSCs
            lscItemMaps.add(lsc.toMap());
        }
        double lscFillPct = computeFillPct(lscStoredTotal, lscCapTotal);
        long lscNetTotal = saturatingSub(lscInTotal, lscOutTotal);

        // 2. Filter & aggregate Battery Buffer totals
        List<BatteryBufferInfo> visibleBats = new ArrayList<BatteryBufferInfo>();
        BigInteger batStoredTotal = BigInteger.ZERO;
        BigInteger batCapTotal = BigInteger.ZERO;
        for (int i = 0; i < scan.batteryBuffers.size(); i++) {
            BatteryBufferInfo bat = scan.batteryBuffers.get(i);
            if (bat == null) continue;
            if (!canAccessOwner(bat.owner, effectiveOwner, isOp)) continue;
            visibleBats.add(bat);
            batStoredTotal = batStoredTotal.add(BigInteger.valueOf(Math.max(0L, bat.storedEu)));
            batCapTotal = batCapTotal.add(BigInteger.valueOf(Math.max(0L, bat.capacityEu)));
        }
        double batFillPct = computeFillPct(batStoredTotal, batCapTotal);

        // 3. Filter Wireless EU strictly to effectiveOwner for non-OP & compute live EU/t delta
        List<WirelessPowerInfo> visibleWirelessOwners = new ArrayList<WirelessPowerInfo>();
        String resolvedWirelessOwner = "";
        String resolvedWirelessUuid = "";
        BigInteger currentWirelessEu = BigInteger.ZERO;
        if (isOp) {
            if (scan.wirelessOwners != null) {
                visibleWirelessOwners.addAll(scan.wirelessOwners);
            }
            resolvedWirelessOwner = safeStr(scan.primaryWirelessOwner);
            resolvedWirelessUuid = safeStr(scan.primaryWirelessUuid);
            currentWirelessEu = parseBigInt(scan.primaryWirelessStoredEu);
        } else if (notBlank(effectiveOwner)) {
            if (scan.wirelessOwners != null) {
                for (int i = 0; i < scan.wirelessOwners.size(); i++) {
                    WirelessPowerInfo wpi = scan.wirelessOwners.get(i);
                    if (wpi != null && notBlank(wpi.owner) && wpi.owner.equalsIgnoreCase(effectiveOwner)) {
                        visibleWirelessOwners.add(wpi);
                        resolvedWirelessOwner = wpi.owner;
                        resolvedWirelessUuid = safeStr(wpi.uuid);
                        currentWirelessEu = parseBigInt(wpi.storedEu);
                        break;
                    }
                }
            }
            if (visibleWirelessOwners.isEmpty() && notBlank(scan.primaryWirelessOwner)
                && scan.primaryWirelessOwner.equalsIgnoreCase(effectiveOwner)) {
                resolvedWirelessOwner = scan.primaryWirelessOwner;
                resolvedWirelessUuid = safeStr(scan.primaryWirelessUuid);
                currentWirelessEu = parseBigInt(scan.primaryWirelessStoredEu);
            }
        }

        String wirelessKey = normalizeOwnerKey(resolvedWirelessOwner);
        BigInteger wirelessDeltaBi = (scan.wirelessAvailable && notBlank(wirelessKey))
            ? computeAndStoreWirelessDelta(wirelessKey, currentWirelessEu, nowMs)
            : BigInteger.ZERO;
        long wirelessDeltaLong = clampToLong(wirelessDeltaBi);

        // 4. Optional AE2 power contract query (ae.power.query.v1) with graceful degradation & caller identity
        Map<String, Object> aeSection = queryAePower(bridgeId, callerUser, isOp, role, guestOwner);
        double aeUsage = asDouble(aeSection.get("avgUsageAePerTick"), 0.0D);

        // 5. Push sample into 180-point rolling ring buffer
        recordHistoryPoint(new PowerHistoryPoint(
            nowMs, lscInTotal, lscOutTotal, lscFillPct, wirelessDeltaLong, aeUsage));
        lastSampleAtMs = nowMs;

        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "gt.power", elapsedNs);
        ctx.recordCacheCount("lsc", lscItemMaps.size());

        // 6. Build response envelope
        Map<String, Object> wirelessMap = new LinkedHashMap<String, Object>();
        wirelessMap.put("available", Boolean.valueOf(scan.wirelessAvailable));
        wirelessMap.put("owner", resolvedWirelessOwner);
        wirelessMap.put("uuid", resolvedWirelessUuid);
        wirelessMap.put("storedEu", currentWirelessEu.toString());
        wirelessMap.put("deltaEuPerTick", Long.valueOf(wirelessDeltaLong));
        wirelessMap.put("deltaEuPerTickStr", wirelessDeltaBi.toString());
        wirelessMap.put("owners", visibleWirelessOwners);

        Map<String, Object> lscMap = new LinkedHashMap<String, Object>();
        lscMap.put("count", Integer.valueOf(lscItemMaps.size()));
        lscMap.put("totalStoredEu", lscStoredTotal.toString());
        lscMap.put("totalCapacityEu", lscCapTotal.toString());
        lscMap.put("fillPct", Double.valueOf(lscFillPct));
        lscMap.put("totalInputEuPerTick", Long.valueOf(lscInTotal));
        lscMap.put("totalOutputEuPerTick", Long.valueOf(lscOutTotal));
        lscMap.put("netEuPerTick", Long.valueOf(lscNetTotal));
        lscMap.put("items", lscItemMaps);

        Map<String, Object> batMap = new LinkedHashMap<String, Object>();
        batMap.put("count", Integer.valueOf(visibleBats.size()));
        batMap.put("totalStoredEu", batStoredTotal.toString());
        batMap.put("totalCapacityEu", batCapTotal.toString());
        batMap.put("fillPct", Double.valueOf(batFillPct));
        batMap.put("items", visibleBats);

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

    private GtPowerScanResult getOrScanPower(String requestedOwner, String callerUser, boolean isOp, long nowMs)
        throws Exception {
        String cacheKey = (isOp ? "op:" : "u:") + normalizeOwnerKey(requestedOwner) + "|" + normalizeOwnerKey(callerUser);
        if (scanCacheTtlMs > 0L) {
            CachedScan cached = scanCache.get(cacheKey);
            if (cached != null && (nowMs - cached.fetchedAtMs) >= 0L && (nowMs - cached.fetchedAtMs) < scanCacheTtlMs) {
                return cached.scan;
            }
        }
        GtPowerScanResult scan = ctx.runOnMainThread(() -> bridge.scanPower(requestedOwner, callerUser))
            .get(4, TimeUnit.SECONDS);
        if (scan == null) {
            scan = new GtPowerScanResult();
        }
        if (scanCacheTtlMs > 0L) {
            if (scanCache.size() >= MAX_SCAN_CACHE_ENTRIES) {
                scanCache.clear();
            }
            scanCache.put(cacheKey, new CachedScan(scan, nowMs));
        }
        return scan;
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
     * accumulates recent history when active WebSocket sessions exist (hibernates at 0 sessions or when paused).
     */
    public void pollSampleIfIdle() {
        if (ctx != null) {
            if (ctx.isScanningPaused()) {
                return;
            }
            if (ctx.sessions() != null && ctx.sessions().activeSessionCount() == 0) {
                return;
            }
        }
        long now = clockMs.getAsLong();
        if (lastSampleAtMs > 0L && (now - lastSampleAtMs) < POLL_IDLE_GAP_MS) {
            return;
        }
        try {
            getSnapshot(null, null, null, true, "OP", "");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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
        scanCache.clear();
        lastSampleAtMs = 0L;
    }

    public int wirelessCacheSize() {
        return lastWireless.size();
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
        if (!notBlank(key)) {
            return BigInteger.ZERO;
        }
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
        if (!lastWireless.containsKey(key) && lastWireless.size() >= MAX_WIRELESS_CACHE) {
            pruneOldestWirelessEntry();
        }
        lastWireless.put(key, new WirelessSample(currentEu, nowMs, deltaPerTick));
        return deltaPerTick;
    }

    private void pruneOldestWirelessEntry() {
        String oldestKey = null;
        long oldestTs = Long.MAX_VALUE;
        Iterator<Map.Entry<String, WirelessSample>> it = lastWireless.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WirelessSample> e = it.next();
            WirelessSample ws = e.getValue();
            if (ws == null || ws.tsMs < oldestTs) {
                oldestTs = ws != null ? ws.tsMs : Long.MIN_VALUE;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            lastWireless.remove(oldestKey);
        }
    }

    private static boolean canAccessOwner(String resourceOwner, String effectiveOwner, boolean isOp) {
        if (isOp) {
            return true;
        }
        return notBlank(resourceOwner) && notBlank(effectiveOwner)
            && resourceOwner.trim().equalsIgnoreCase(effectiveOwner.trim());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> queryAePower(String bridgeId, String callerUser, boolean isOp,
        String role, String guestOwner) {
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
            if (notBlank(callerUser)) {
                req.put("actor", callerUser.trim());
            }
            req.put("op", Boolean.valueOf(isOp));
            req.put("role", notBlank(role) ? role.trim() : (isOp ? "OP" : "OWNER"));
            if (notBlank(guestOwner)) {
                req.put("guestOwner", guestOwner.trim());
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
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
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

    private static String safeStr(String s) {
        return s != null ? s : "";
    }
}
