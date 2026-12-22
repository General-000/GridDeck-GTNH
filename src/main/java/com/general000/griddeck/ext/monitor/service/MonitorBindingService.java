package com.general000.griddeck.ext.monitor.service;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.monitor.model.MonitorBinding;
import com.general000.griddeck.ext.monitor.model.MonitorSamplePoint;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Pure-Java Web telemetry monitor binding &amp; read-only chart preview service.
 * <ul>
 *   <li>Persists up to {@value #MAX_BINDINGS} bindings in {@code ctx.dataDir()/bindings.json}.</li>
 *   <li>Samples bindings on demand or via scheduled background ticker strictly through optional
 *       cross-extension contracts ({@code ae.storage.query.v1} and {@code gt.power.query.v1},
 *       with {@code ae.power.query.v1} fallback for {@code ae_power_usage}).</li>
 *   <li>Maintains a strictly bounded {@value #MAX_HISTORY_POINTS}-point ring buffer per binding.</li>
 * </ul>
 */
public final class MonitorBindingService {

    public static final int MAX_BINDINGS = 120;
    public static final int MAX_HISTORY_POINTS = 240;
    public static final String FILE_NAME = "bindings.json";
    public static final String CONTRACT_AE_STORAGE = "ae.storage.query.v1";
    public static final String CONTRACT_GT_POWER = "gt.power.query.v1";
    public static final String CONTRACT_AE_POWER = "ae.power.query.v1";

    public static final Set<String> VALID_SOURCE_TYPES = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList(
            "ae_item", "ae_fluid", "gt_wireless_eu", "gt_lsc_fill", "gt_lsc_net", "ae_power_usage")));

    public static final Set<String> VALID_CHART_TYPES = Collections.unmodifiableSet(
        new LinkedHashSet<String>(Arrays.asList(
            "value", "progress", "line", "bar", "pie", "table")));

    private static final long CONTRACT_TIMEOUT_MS = 1500L;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static final class FilePayload {
        int schemaVersion = 1;
        List<MonitorBinding> bindings = new ArrayList<MonitorBinding>();
    }

    private static final class RingState {
        final ArrayDeque<MonitorSamplePoint> ring = new ArrayDeque<MonitorSamplePoint>(MAX_HISTORY_POINTS);
        double latestValue = 0.0D;
        long lastSampledAt = 0L;
        boolean lastSampleOk = false;

        void append(MonitorSamplePoint pt) {
            while (ring.size() >= MAX_HISTORY_POINTS) {
                ring.removeFirst();
            }
            ring.addLast(pt);
            latestValue = pt.value;
            lastSampledAt = pt.ts;
            lastSampleOk = true;
        }
    }

    private static final class SampleOutcome {
        final boolean available;
        final double value;

        SampleOutcome(boolean available, double value) {
            this.available = available;
            this.value = sanitizeDouble(value);
        }

        static SampleOutcome unavailable() {
            return new SampleOutcome(false, 0.0D);
        }
    }

    private final GridDeckContext ctx;
    private final LongSupplier clockMs;
    private final File file;
    private final Map<String, MonitorBinding> bindings = new LinkedHashMap<String, MonitorBinding>();
    private final Map<String, RingState> histories = new LinkedHashMap<String, RingState>();

    public MonitorBindingService(GridDeckContext ctx) {
        this(ctx, System::currentTimeMillis);
    }

    public MonitorBindingService(GridDeckContext ctx, LongSupplier clockMs) {
        this.ctx = ctx;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        File dir = ctx != null ? ctx.dataDir() : null;
        this.file = dir != null ? new File(dir, FILE_NAME) : null;
        loadLocked();
        recordCacheCount(bindings.size());
    }

    public Map<String, Object> listBindings() {
        List<Map<String, Object>> rows;
        int total;
        synchronized (this) {
            total = bindings.size();
            rows = new ArrayList<Map<String, Object>>(total);
            for (MonitorBinding b : bindings.values()) {
                RingState rs = histories.get(b.id);
                rows.add(toBindingSummaryMap(b, rs));
            }
        }
        recordCacheCount(total);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("total", Integer.valueOf(total));
        out.put("maxBindings", Integer.valueOf(MAX_BINDINGS));
        out.put("maxPoints", Integer.valueOf(MAX_HISTORY_POINTS));
        out.put("aeAvailable", Boolean.valueOf(isContractAvailable(CONTRACT_AE_STORAGE)));
        out.put("gtAvailable", Boolean.valueOf(isContractAvailable(CONTRACT_GT_POWER)));
        out.put("bindings", rows);
        return out;
    }

    public Map<String, Object> saveBinding(String id, String name, String sourceType, String bridgeId,
        String targetKey, String chartType, String unit, double targetValue, String actor) {
        return saveBinding(id, name, sourceType, bridgeId, targetKey, chartType, unit, targetValue, actor, true);
    }

    public synchronized Map<String, Object> saveBinding(String id, String name, String sourceType, String bridgeId,
        String targetKey, String chartType, String unit, double targetValue, String actor, boolean isOp) {
        if (!notBlank(name)) {
            throw new IllegalArgumentException("监控绑定名称不能为空");
        }
        String normSource = validateSourceType(sourceType);
        String normChart = validateChartType(chartType);
        String normBridge = notBlank(bridgeId) ? truncate(bridgeId.trim(), 96) : "";
        String normTargetKey = notBlank(targetKey) ? truncate(targetKey.trim(), 160) : "";
        if (("ae_item".equals(normSource) || "ae_fluid".equals(normSource)) && normTargetKey.isEmpty()) {
            throw new IllegalArgumentException("AE 监控源 (" + normSource + ") 必须提供 targetKey");
        }
        String normUnit = notBlank(unit) ? truncate(unit.trim(), 24) : defaultUnitFor(normSource);
        double normTargetVal = sanitizeTargetValue(targetValue);
        String normName = truncate(name.trim(), 80);
        long now = clockMs.getAsLong();

        MonitorBinding existing = notBlank(id) ? bindings.get(id.trim()) : null;
        boolean updated;
        MonitorBinding saved;
        if (existing != null) {
            if (!isOp && notBlank(existing.owner) && notBlank(actor)
                && !existing.owner.equalsIgnoreCase(actor.trim())) {
                throw new SecurityException("仅绑定创建者 (" + existing.owner + ") 或 OP 可修改此监控绑定");
            }
            boolean sourceChanged = !existing.sourceType.equals(normSource)
                || !safeStr(existing.bridgeId).equals(normBridge)
                || !safeStr(existing.targetKey).equals(normTargetKey);
            existing.name = normName;
            existing.sourceType = normSource;
            existing.bridgeId = normBridge;
            existing.targetKey = normTargetKey;
            existing.chartType = normChart;
            existing.unit = normUnit;
            existing.targetValue = normTargetVal;
            existing.updatedAt = now;
            if (sourceChanged) {
                histories.remove(existing.id);
            }
            saved = existing;
            updated = true;
        } else {
            if (bindings.size() >= MAX_BINDINGS) {
                throw new IllegalArgumentException("监控绑定数量已达上限 (" + MAX_BINDINGS + ")");
            }
            MonitorBinding created = new MonitorBinding();
            created.id = newBindingId();
            created.name = normName;
            created.sourceType = normSource;
            created.bridgeId = normBridge;
            created.targetKey = normTargetKey;
            created.chartType = normChart;
            created.unit = normUnit;
            created.targetValue = normTargetVal;
            created.owner = notBlank(actor) ? truncate(actor.trim(), 48) : "";
            created.updatedAt = now;
            bindings.put(created.id, created);
            saved = created;
            updated = false;
        }

        saveLocked();
        recordCacheCount(bindings.size());

        RingState rs = histories.get(saved.id);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("updated", Boolean.valueOf(updated));
        out.put("binding", toBindingSummaryMap(saved, rs));
        return out;
    }

    public Map<String, Object> deleteBinding(String id) {
        return deleteBinding(id, null, true);
    }

    public synchronized Map<String, Object> deleteBinding(String id, String actor, boolean isOp) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少监控绑定 id");
        }
        String key = id.trim();
        MonitorBinding existing = bindings.get(key);
        if (existing == null) {
            throw new IllegalArgumentException("未找到指定监控绑定: " + id);
        }
        if (!isOp && notBlank(existing.owner) && notBlank(actor)
            && !existing.owner.equalsIgnoreCase(actor.trim())) {
            throw new SecurityException("仅绑定创建者 (" + existing.owner + ") 或 OP 可删除此监控绑定");
        }
        bindings.remove(key);
        histories.remove(key);
        saveLocked();
        recordCacheCount(bindings.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("deleted", Boolean.TRUE);
        out.put("id", key);
        return out;
    }

    public Map<String, Object> previewBinding(String id) {
        return previewBinding(id, false);
    }

    public Map<String, Object> previewBinding(String id, boolean forceSample) {
        if (!notBlank(id)) {
            throw new IllegalArgumentException("缺少监控绑定 id");
        }
        String key = id.trim();
        MonitorBinding bindingCopy;
        boolean needSample;
        synchronized (this) {
            MonitorBinding b = bindings.get(key);
            if (b == null) {
                throw new IllegalArgumentException("未找到指定监控绑定: " + id);
            }
            bindingCopy = b.copy();
            RingState rs = histories.get(key);
            needSample = forceSample || rs == null || rs.ring.isEmpty();
        }

        if (needSample) {
            sampleSingleBinding(bindingCopy, new HashMap<String, Map<?, ?>>());
        }

        List<MonitorSamplePoint> snapshotPoints;
        double latestValue;
        long sampledAt;
        boolean available;
        synchronized (this) {
            MonitorBinding current = bindings.get(key);
            if (current != null) {
                bindingCopy = current.copy();
            }
            RingState rs = histories.get(key);
            if (rs != null) {
                snapshotPoints = copyPointsCapped(rs.ring);
                latestValue = rs.latestValue;
                sampledAt = rs.lastSampledAt;
                available = rs.lastSampleOk;
            } else {
                snapshotPoints = Collections.emptyList();
                latestValue = 0.0D;
                sampledAt = clockMs.getAsLong();
                available = false;
            }
        }

        double progressPct = computeProgressPct(bindingCopy, latestValue);

        List<Map<String, Object>> pointsOut = new ArrayList<Map<String, Object>>(snapshotPoints.size());
        List<Map<String, Object>> rowsOut = new ArrayList<Map<String, Object>>(snapshotPoints.size());
        double prevVal = 0.0D;
        for (int i = 0; i < snapshotPoints.size(); i++) {
            MonitorSamplePoint pt = snapshotPoints.get(i);
            double v = round2Safe(pt.value);
            double delta = (i == 0) ? 0.0D : round2Safe(pt.value - prevVal);
            prevVal = pt.value;

            Map<String, Object> pMap = new LinkedHashMap<String, Object>();
            pMap.put("ts", Long.valueOf(pt.ts));
            pMap.put("value", Double.valueOf(v));
            pointsOut.add(pMap);

            Map<String, Object> rMap = new LinkedHashMap<String, Object>();
            rMap.put("ts", Long.valueOf(pt.ts));
            rMap.put("value", Double.valueOf(v));
            rMap.put("delta", Double.valueOf(delta));
            rowsOut.add(rMap);
        }

        List<Map<String, Object>> categoriesOut = buildCategories(bindingCopy, snapshotPoints, latestValue);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(available));
        out.put("binding", toBindingMap(bindingCopy));
        out.put("latestValue", Double.valueOf(round2Safe(latestValue)));
        out.put("targetValue", Double.valueOf(round2Safe(bindingCopy.targetValue)));
        out.put("progressPct", Double.valueOf(progressPct));
        out.put("pointCount", Integer.valueOf(pointsOut.size()));
        out.put("maxPoints", Integer.valueOf(MAX_HISTORY_POINTS));
        out.put("points", pointsOut);
        out.put("categories", categoriesOut);
        out.put("rows", rowsOut);
        out.put("sampledAt", Long.valueOf(sampledAt));
        return out;
    }

    /**
     * Background sampler invoked periodically via {@code ctx.scheduleAsync("monitor_sample", ..., 10000L)}.
     * Immediately no-ops when no bindings exist.
     *
     * @return number of bindings successfully sampled in this cycle
     */
    public int sampleAllBindings() {
        List<MonitorBinding> snapshot;
        synchronized (this) {
            if (bindings.isEmpty()) {
                return 0;
            }
            snapshot = new ArrayList<MonitorBinding>(bindings.size());
            for (MonitorBinding b : bindings.values()) {
                snapshot.add(b.copy());
            }
        }

        long t0 = System.nanoTime();
        Map<String, Map<?, ?>> cycleCache = new HashMap<String, Map<?, ?>>();
        int sampled = 0;
        for (int i = 0; i < snapshot.size(); i++) {
            if (sampleSingleBinding(snapshot.get(i), cycleCache)) {
                sampled++;
            }
        }
        recordStageTiming("snapshot", "monitor.sample", System.nanoTime() - t0);
        return sampled;
    }

    public Map<String, Object> refreshOps() {
        synchronized (this) {
            if (file != null && file.isFile()) {
                loadLocked();
            }
        }
        int sampled = sampleAllBindings();
        int total = totalCount();
        recordCacheCount(total);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("bindings", Integer.valueOf(total));
        out.put("sampled", Integer.valueOf(sampled));
        out.put("aeAvailable", Boolean.valueOf(isContractAvailable(CONTRACT_AE_STORAGE)));
        out.put("gtAvailable", Boolean.valueOf(isContractAvailable(CONTRACT_GT_POWER)));
        return out;
    }

    public synchronized int totalCount() {
        return bindings.size();
    }

    public synchronized void flush() {
        saveLocked();
    }

    public synchronized void shutdown() {
        saveLocked();
        histories.clear();
    }

    // ---- Sampling & Contract Calls ----

    private boolean sampleSingleBinding(MonitorBinding binding, Map<String, Map<?, ?>> cycleCache) {
        if (binding == null) return false;
        SampleOutcome outcome = fetchMetricValue(binding, cycleCache);
        long now = clockMs.getAsLong();

        synchronized (this) {
            if (!bindings.containsKey(binding.id)) {
                return false;
            }
            RingState rs = histories.get(binding.id);
            if (rs == null) {
                rs = new RingState();
                histories.put(binding.id, rs);
            }
            if (outcome.available) {
                rs.append(new MonitorSamplePoint(now, outcome.value));
                return true;
            }
            rs.lastSampledAt = now;
            rs.lastSampleOk = false;
            return false;
        }
    }

    private SampleOutcome fetchMetricValue(MonitorBinding b, Map<String, Map<?, ?>> cycleCache) {
        String st = b.sourceType;
        if ("ae_item".equals(st)) {
            return queryAeStorageValue(b.bridgeId, b.targetKey, false, cycleCache);
        }
        if ("ae_fluid".equals(st)) {
            return queryAeStorageValue(b.bridgeId, b.targetKey, true, cycleCache);
        }
        if ("gt_wireless_eu".equals(st)) {
            String owner = notBlank(b.targetKey) ? b.targetKey : b.owner;
            Map<?, ?> snap = queryGtPowerCached(owner, b.bridgeId, cycleCache);
            if (snap == null) return SampleOutcome.unavailable();
            Map<?, ?> wireless = asMap(snap.get("wireless"));
            if (wireless != null) {
                Object val = wireless.get("storedEu");
                return new SampleOutcome(true, parseDoubleFlexible(val, 0.0D));
            }
            return new SampleOutcome(true, parseDoubleFlexible(snap.get("storedEu"), 0.0D));
        }
        if ("gt_lsc_fill".equals(st)) {
            Map<?, ?> snap = queryGtPowerCached(b.owner, b.bridgeId, cycleCache);
            if (snap == null) return SampleOutcome.unavailable();
            Map<?, ?> lsc = asMap(snap.get("lsc"));
            if (lsc != null) {
                Double specific = findLscItemMetric(lsc.get("items"), b.targetKey, "fillPct");
                if (specific != null) {
                    return new SampleOutcome(true, specific.doubleValue());
                }
                return new SampleOutcome(true, parseDoubleFlexible(lsc.get("fillPct"), 0.0D));
            }
            return new SampleOutcome(true, parseDoubleFlexible(snap.get("fillPct"), 0.0D));
        }
        if ("gt_lsc_net".equals(st)) {
            Map<?, ?> snap = queryGtPowerCached(b.owner, b.bridgeId, cycleCache);
            if (snap == null) return SampleOutcome.unavailable();
            Map<?, ?> lsc = asMap(snap.get("lsc"));
            if (lsc != null) {
                Double specific = findLscItemMetric(lsc.get("items"), b.targetKey, "netEuPerTick");
                if (specific != null) {
                    return new SampleOutcome(true, specific.doubleValue());
                }
                if (lsc.containsKey("netEuPerTick")) {
                    return new SampleOutcome(true, parseDoubleFlexible(lsc.get("netEuPerTick"), 0.0D));
                }
                double in = parseDoubleFlexible(lsc.get("totalInputEuPerTick"), 0.0D);
                double out = parseDoubleFlexible(lsc.get("totalOutputEuPerTick"), 0.0D);
                return new SampleOutcome(true, in - out);
            }
            return new SampleOutcome(true, parseDoubleFlexible(snap.get("netEuPerTick"), 0.0D));
        }
        if ("ae_power_usage".equals(st)) {
            Map<?, ?> gtSnap = queryGtPowerCached(b.owner, b.bridgeId, cycleCache);
            if (gtSnap != null) {
                Map<?, ?> ae = asMap(gtSnap.get("ae"));
                if (ae != null && !Boolean.FALSE.equals(ae.get("available"))) {
                    return new SampleOutcome(true, firstDouble(ae,
                        "avgUsageAePerTick", "avgPowerUsage", "avgUsage", "usage"));
                }
            }
            Map<?, ?> aePower = queryAePowerCached(b.bridgeId, cycleCache);
            if (aePower != null && !Boolean.FALSE.equals(aePower.get("available"))) {
                return new SampleOutcome(true, firstDouble(aePower,
                    "avgUsageAePerTick", "avgPowerUsage", "avgUsage", "usage"));
            }
            return SampleOutcome.unavailable();
        }
        return SampleOutcome.unavailable();
    }

    private SampleOutcome queryAeStorageValue(String bridgeId, String targetKey, boolean fluid,
        Map<String, Map<?, ?>> cycleCache) {
        if (!notBlank(targetKey) || !isContractAvailable(CONTRACT_AE_STORAGE)) {
            return SampleOutcome.unavailable();
        }
        String key = targetKey.trim();
        Map<?, ?> data = queryAeStorageCached(bridgeId, key, cycleCache);
        if (data == null) {
            return SampleOutcome.unavailable();
        }
        boolean found = Boolean.TRUE.equals(data.get("found"));
        if (!found && fluid && !key.contains(":")) {
            Map<?, ?> prefixed = queryAeStorageCached(bridgeId, "fluid:" + key, cycleCache);
            if (prefixed != null && Boolean.TRUE.equals(prefixed.get("found"))) {
                data = prefixed;
            }
        }
        return new SampleOutcome(true, parseDoubleFlexible(data.get("count"), 0.0D));
    }

    private Map<?, ?> queryAeStorageCached(String bridgeId, String key, Map<String, Map<?, ?>> cycleCache) {
        String ck = "ae_storage:" + safeStr(bridgeId) + "|" + key;
        if (cycleCache.containsKey(ck)) {
            return cycleCache.get(ck);
        }
        if (!isContractAvailable(CONTRACT_AE_STORAGE)) {
            cycleCache.put(ck, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (notBlank(bridgeId)) {
            req.put("bridgeId", bridgeId.trim());
        }
        req.put("key", key);
        Map<?, ?> res = invokeContractMap(CONTRACT_AE_STORAGE, req);
        cycleCache.put(ck, res);
        return res;
    }

    private Map<?, ?> queryGtPowerCached(String owner, String bridgeId, Map<String, Map<?, ?>> cycleCache) {
        String ck = "gt_power:" + safeStr(owner) + "|" + safeStr(bridgeId);
        if (cycleCache.containsKey(ck)) {
            return cycleCache.get(ck);
        }
        if (!isContractAvailable(CONTRACT_GT_POWER)) {
            cycleCache.put(ck, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (notBlank(owner)) {
            req.put("owner", owner.trim());
        }
        if (notBlank(bridgeId)) {
            req.put("bridgeId", bridgeId.trim());
        }
        Map<?, ?> res = invokeContractMap(CONTRACT_GT_POWER, req);
        cycleCache.put(ck, res);
        return res;
    }

    private Map<?, ?> queryAePowerCached(String bridgeId, Map<String, Map<?, ?>> cycleCache) {
        String ck = "ae_power:" + safeStr(bridgeId);
        if (cycleCache.containsKey(ck)) {
            return cycleCache.get(ck);
        }
        if (!isContractAvailable(CONTRACT_AE_POWER)) {
            cycleCache.put(ck, null);
            return null;
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        if (notBlank(bridgeId)) {
            req.put("bridgeId", bridgeId.trim());
        }
        Map<?, ?> res = invokeContractMap(CONTRACT_AE_POWER, req);
        cycleCache.put(ck, res);
        return res;
    }

    private Map<?, ?> invokeContractMap(String contractKey, Map<String, Object> req) {
        try {
            ContractResult cr = ctx.contracts().call(contractKey, req, CONTRACT_TIMEOUT_MS).get(2, TimeUnit.SECONDS);
            if (cr != null && cr.isOk() && cr.getData() instanceof Map) {
                return (Map<?, ?>) cr.getData();
            }
        } catch (Throwable t) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.monitor] Contract {} degraded: {}", contractKey, t.getMessage());
            }
        }
        return null;
    }

    private boolean isContractAvailable(String contractKey) {
        return ctx != null && ctx.contracts() != null && ctx.contracts().isAvailable(contractKey);
    }

    // ---- View & Chart Mapping ----

    private static List<MonitorSamplePoint> copyPointsCapped(ArrayDeque<MonitorSamplePoint> ring) {
        int size = ring.size();
        int skip = Math.max(0, size - MAX_HISTORY_POINTS);
        List<MonitorSamplePoint> out = new ArrayList<MonitorSamplePoint>(Math.min(size, MAX_HISTORY_POINTS));
        int idx = 0;
        for (MonitorSamplePoint pt : ring) {
            if (idx >= skip) {
                out.add(pt);
            }
            idx++;
        }
        return out;
    }

    private static List<Map<String, Object>> buildCategories(MonitorBinding b, List<MonitorSamplePoint> points,
        double latestValue) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if ("pie".equals(b.chartType)) {
            if (b.targetValue > 0.0D) {
                double done = Math.max(0.0D, Math.min(latestValue, b.targetValue));
                double rem = Math.max(0.0D, b.targetValue - done);
                out.add(categoryEntry("当前", round2Safe(done)));
                out.add(categoryEntry("缺口", round2Safe(rem)));
                return out;
            }
            if ("gt_lsc_fill".equals(b.sourceType)) {
                double filled = Math.max(0.0D, Math.min(100.0D, latestValue));
                out.add(categoryEntry("已存储 (%)", round2Safe(filled)));
                out.add(categoryEntry("剩余 (%)", round2Safe(100.0D - filled)));
                return out;
            }
            out.add(categoryEntry(safeStr(b.name), round2Safe(Math.max(0.0D, latestValue))));
            return out;
        }

        if (points.isEmpty()) {
            out.add(categoryEntry("当前值", round2Safe(latestValue)));
            if (b.targetValue > 0.0D) {
                out.add(categoryEntry("目标值", round2Safe(b.targetValue)));
            }
            return out;
        }

        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        double sum = 0.0D;
        for (int i = 0; i < points.size(); i++) {
            double v = points.get(i).value;
            if (v < min) min = v;
            if (v > max) max = v;
            sum += v;
        }
        double avg = sum / (double) points.size();

        out.add(categoryEntry("最小值", round2Safe(min)));
        out.add(categoryEntry("平均值", round2Safe(avg)));
        out.add(categoryEntry("当前值", round2Safe(latestValue)));
        out.add(categoryEntry("最大值", round2Safe(max)));
        if (b.targetValue > 0.0D) {
            out.add(categoryEntry("目标值", round2Safe(b.targetValue)));
        }
        return out;
    }

    private static Map<String, Object> categoryEntry(String label, double value) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("label", label);
        m.put("value", Double.valueOf(sanitizeDouble(value)));
        return m;
    }

    private static Map<String, Object> toBindingMap(MonitorBinding b) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", safeStr(b.id));
        m.put("name", safeStr(b.name));
        m.put("sourceType", safeStr(b.sourceType));
        m.put("bridgeId", safeStr(b.bridgeId));
        m.put("targetKey", safeStr(b.targetKey));
        m.put("chartType", safeStr(b.chartType));
        m.put("unit", safeStr(b.unit));
        m.put("targetValue", Double.valueOf(round2Safe(b.targetValue)));
        m.put("owner", safeStr(b.owner));
        m.put("updatedAt", Long.valueOf(b.updatedAt));
        return m;
    }

    private static Map<String, Object> toBindingSummaryMap(MonitorBinding b, RingState rs) {
        Map<String, Object> m = toBindingMap(b);
        double latest = rs != null ? rs.latestValue : 0.0D;
        int ptCount = rs != null ? rs.ring.size() : 0;
        long lastTs = rs != null ? rs.lastSampledAt : 0L;
        boolean lastOk = rs != null && rs.lastSampleOk;
        m.put("latestValue", Double.valueOf(round2Safe(latest)));
        m.put("progressPct", Double.valueOf(computeProgressPct(b, latest)));
        m.put("pointCount", Integer.valueOf(ptCount));
        m.put("lastSampledAt", Long.valueOf(lastTs));
        m.put("lastSampleOk", Boolean.valueOf(lastOk));
        return m;
    }

    public static double computeProgressPct(MonitorBinding b, double latestValue) {
        if (b == null) return 0.0D;
        if (b.targetValue > 0.0D) {
            if (latestValue <= 0.0D) return 0.0D;
            double pct = (latestValue * 100.0D) / b.targetValue;
            return round2Safe(clampPct(pct));
        }
        if ("gt_lsc_fill".equals(b.sourceType)) {
            return round2Safe(clampPct(latestValue));
        }
        return 0.0D;
    }

    // ---- Disk Persistence ----

    private void loadLocked() {
        bindings.clear();
        if (file == null || !file.isFile()) {
            return;
        }
        try (Reader r = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            FilePayload fp = GSON.fromJson(r, FilePayload.class);
            if (fp != null && fp.bindings != null) {
                for (int i = 0; i < fp.bindings.size() && bindings.size() < MAX_BINDINGS; i++) {
                    MonitorBinding b = fp.bindings.get(i);
                    if (b == null || !notBlank(b.id) || !notBlank(b.name)) continue;
                    String src = normalizeSourceTypeOrNull(b.sourceType);
                    if (src == null) continue;
                    b.id = b.id.trim();
                    b.name = truncate(b.name.trim(), 80);
                    b.sourceType = src;
                    b.bridgeId = b.bridgeId != null ? truncate(b.bridgeId.trim(), 96) : "";
                    b.targetKey = b.targetKey != null ? truncate(b.targetKey.trim(), 160) : "";
                    b.chartType = normalizeChartTypeOrDefault(b.chartType);
                    b.unit = notBlank(b.unit) ? truncate(b.unit.trim(), 24) : defaultUnitFor(src);
                    b.targetValue = sanitizeTargetValue(b.targetValue);
                    b.owner = b.owner != null ? truncate(b.owner.trim(), 48) : "";
                    bindings.put(b.id, b);
                }
            }
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.monitor] Failed to load bindings from {}: {}",
                    file.getAbsolutePath(), e.getMessage());
            }
        }
        histories.keySet().retainAll(bindings.keySet());
    }

    private void saveLocked() {
        if (file == null) return;
        FilePayload fp = new FilePayload();
        fp.bindings = new ArrayList<MonitorBinding>(bindings.values());
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.monitor] Failed to write bindings tmp file: {}", e.getMessage());
            }
            return;
        }
        if (file.exists() && !file.delete()) {
            writeDirect(fp);
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            writeDirect(fp);
            tmp.delete();
        }
    }

    private void writeDirect(FilePayload fp) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            GSON.toJson(fp, w);
        } catch (Exception e) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.monitor] Failed to write bindings file: {}", e.getMessage());
            }
        }
    }

    // ---- Validation & Utility Helpers ----

    private void recordCacheCount(int count) {
        if (ctx != null) {
            ctx.recordCacheCount("monitor_bindings", count);
        }
    }

    private void recordStageTiming(String category, String stage, long elapsedNs) {
        if (ctx != null) {
            ctx.recordStageTiming(category, stage, elapsedNs);
        }
    }

    private static String validateSourceType(String raw) {
        String s = normalizeSourceTypeOrNull(raw);
        if (s == null) {
            throw new IllegalArgumentException(
                "不支持的数据源类型 sourceType: " + raw
                    + " (允许: ae_item|ae_fluid|gt_wireless_eu|gt_lsc_fill|gt_lsc_net|ae_power_usage)");
        }
        return s;
    }

    private static String normalizeSourceTypeOrNull(String raw) {
        if (!notBlank(raw)) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_SOURCE_TYPES.contains(s) ? s : null;
    }

    private static String validateChartType(String raw) {
        if (!notBlank(raw)) return "line";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (!VALID_CHART_TYPES.contains(s)) {
            throw new IllegalArgumentException(
                "不支持的图表类型 chartType: " + raw + " (允许: value|progress|line|bar|pie|table)");
        }
        return s;
    }

    private static String normalizeChartTypeOrDefault(String raw) {
        if (!notBlank(raw)) return "line";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        return VALID_CHART_TYPES.contains(s) ? s : "line";
    }

    private static String defaultUnitFor(String sourceType) {
        if ("ae_item".equals(sourceType)) return "个";
        if ("ae_fluid".equals(sourceType)) return "mB";
        if ("gt_wireless_eu".equals(sourceType)) return "EU";
        if ("gt_lsc_fill".equals(sourceType)) return "%";
        if ("gt_lsc_net".equals(sourceType)) return "EU/t";
        if ("ae_power_usage".equals(sourceType)) return "AE/t";
        return "";
    }

    private static Double findLscItemMetric(Object itemsObj, String targetKey, String field) {
        if (!notBlank(targetKey) || !(itemsObj instanceof List)) return null;
        String needle = targetKey.trim();
        List<?> items = (List<?>) itemsObj;
        for (int i = 0; i < items.size(); i++) {
            Object it = items.get(i);
            if (!(it instanceof Map)) continue;
            Map<?, ?> m = (Map<?, ?>) it;
            String id = m.get("id") != null ? String.valueOf(m.get("id")) : "";
            String name = m.get("name") != null ? String.valueOf(m.get("name")) : "";
            if (needle.equalsIgnoreCase(id) || needle.equalsIgnoreCase(name)) {
                return Double.valueOf(parseDoubleFlexible(m.get(field), 0.0D));
            }
        }
        return null;
    }

    private static Map<?, ?> asMap(Object obj) {
        return (obj instanceof Map) ? (Map<?, ?>) obj : null;
    }

    private static double firstDouble(Map<?, ?> m, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            if (m.containsKey(keys[i])) {
                return parseDoubleFlexible(m.get(keys[i]), 0.0D);
            }
        }
        return 0.0D;
    }

    private static double parseDoubleFlexible(Object obj, double def) {
        if (obj == null) return def;
        if (obj instanceof Number) {
            return sanitizeDouble(((Number) obj).doubleValue());
        }
        String s = String.valueOf(obj).trim();
        if (s.isEmpty()) return def;
        try {
            return sanitizeDouble(new BigDecimal(s).doubleValue());
        } catch (NumberFormatException ignored) {
            try {
                return sanitizeDouble(Double.parseDouble(s));
            } catch (NumberFormatException ignored2) {
                return def;
            }
        }
    }

    private static double sanitizeTargetValue(double v) {
        double s = sanitizeDouble(v);
        return s > 0.0D ? s : 0.0D;
    }

    private static double sanitizeDouble(double v) {
        if (Double.isNaN(v)) return 0.0D;
        if (Double.isInfinite(v)) return v > 0.0D ? Double.MAX_VALUE : -Double.MAX_VALUE;
        return v;
    }

    private static double clampPct(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v <= 0.0D) return 0.0D;
        return Math.min(100.0D, v);
    }

    private static double round2Safe(double v) {
        double s = sanitizeDouble(v);
        if (Math.abs(s) >= 1.0e14D) {
            return s;
        }
        return Math.round(s * 100.0D) / 100.0D;
    }

    private static String newBindingId() {
        return "mon_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
