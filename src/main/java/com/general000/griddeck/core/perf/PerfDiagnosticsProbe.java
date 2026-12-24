package com.general000.griddeck.core.perf;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ExtensionHost;

/**
 * Zero-dependency real-time performance & tick phase probe for GridDeck Core.
 * Tracks real server TPS/MSPT, per-phase tick timings, snapshot collector durations,
 * per-extension MSPT billing, and bounded snapshot cache entry counts without touching
 * gameplay/mod classes. Periodic perf log writes are offloaded asynchronously with 5 MiB rotation.
 */
public final class PerfDiagnosticsProbe {

    private static final int TICK_WINDOW = 100; // 5 seconds at 20 TPS
    private static final int STAGE_WINDOW = 120;
    private static final long MAX_PERF_LOG_BYTES = 5L * 1024L * 1024L;
    private static final int MAX_PERF_LOG_BACKUPS = 2;

    private static final class StageStats {
        final String name;
        final double[] ring = new double[STAGE_WINDOW];
        int cursor = 0;
        int filled = 0;
        double lastMs = 0.0D;
        double maxMs = 0.0D;
        long totalCount = 0L;
        long lastRecordedAt = 0L;

        StageStats(String name) {
            this.name = name;
        }

        synchronized void record(double ms, long nowMs) {
            if (ms < 0.0D || !Double.isFinite(ms)) {
                ms = 0.0D;
            }
            lastMs = ms;
            if (ms > maxMs) {
                maxMs = ms;
            }
            ring[cursor] = ms;
            cursor = (cursor + 1) % STAGE_WINDOW;
            if (filled < STAGE_WINDOW) {
                filled++;
            }
            totalCount++;
            lastRecordedAt = nowMs;
        }

        synchronized Map<String, Object> toMap(double refMspt) {
            double sum = 0.0D;
            for (int i = 0; i < filled; i++) {
                sum += ring[i];
            }
            double avg = filled > 0 ? (sum / filled) : 0.0D;
            double share = (refMspt > 0.05D) ? Math.min(100.0D, (avg / refMspt) * 100.0D) : 0.0D;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("stage", name);
            m.put("lastMs", Double.valueOf(round2(lastMs)));
            m.put("avgMs", Double.valueOf(round2(avg)));
            m.put("maxMs", Double.valueOf(round2(maxMs)));
            m.put("msptSharePct", Double.valueOf(round1(share)));
            m.put("totalCount", Long.valueOf(totalCount));
            m.put("lastRecordedAt", Long.valueOf(lastRecordedAt));
            return m;
        }
    }

    private static final class ExtTickStats {
        final double[] ring = new double[STAGE_WINDOW];
        int cursor = 0;
        int filled = 0;
        double lastMs = 0.0D;
        double maxMs = 0.0D;
        long executions = 0L;
        long overBudgetCount = 0L;

        synchronized void record(double ms, boolean overBudget) {
            if (ms < 0.0D || !Double.isFinite(ms)) {
                ms = 0.0D;
            }
            lastMs = ms;
            if (ms > maxMs) {
                maxMs = ms;
            }
            ring[cursor] = ms;
            cursor = (cursor + 1) % STAGE_WINDOW;
            if (filled < STAGE_WINDOW) {
                filled++;
            }
            executions++;
            if (overBudget) {
                overBudgetCount++;
            }
        }

        synchronized Map<String, Object> toBillRow(String extId, String extName, double quotaMs, String state) {
            double sum = 0.0D;
            for (int i = 0; i < filled; i++) {
                sum += ring[i];
            }
            double avg = filled > 0 ? (sum / filled) : 0.0D;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("extId", extId);
            m.put("extName", extName);
            m.put("lastMs", Double.valueOf(round2(lastMs)));
            m.put("avgMs", Double.valueOf(round2(avg)));
            m.put("maxMs", Double.valueOf(round2(maxMs)));
            m.put("quotaMs", Double.valueOf(round2(quotaMs)));
            m.put("executions", Long.valueOf(executions));
            m.put("overBudgetCount", Long.valueOf(overBudgetCount));
            m.put("state", state);
            return m;
        }
    }

    private volatile long startedAtMs = System.currentTimeMillis();
    private final double[] tickDurationRing = new double[TICK_WINDOW];
    private final long[] tickIntervalRing = new long[TICK_WINDOW];
    private int tickCursor = 0;
    private int tickFilled = 0;
    private long lastTickStartNs = 0L;
    private long prevTickEndNs = 0L;
    private final AtomicLong totalTicks = new AtomicLong(0L);
    private final AtomicInteger lastTickTasks = new AtomicInteger(0);

    private final Map<String, StageStats> tickStages = new ConcurrentHashMap<String, StageStats>();
    private final Map<String, StageStats> snapshotStages = new ConcurrentHashMap<String, StageStats>();
    private final Map<String, ExtTickStats> extTickStats = new ConcurrentHashMap<String, ExtTickStats>();
    private final Map<String, Integer> cacheCounts = new ConcurrentHashMap<String, Integer>();

    private final Object perfLogLock = new Object();
    private volatile File perfLogFile;
    private final AtomicLong lastPerfLogWriteMs = new AtomicLong(0L);

    public PerfDiagnosticsProbe() {
        seedCoreTickStages();
    }

    private void seedCoreTickStages() {
        tickStages.put("serverTasks", new StageStats("serverTasks"));
        tickStages.put("snapshotScheduler", new StageStats("snapshotScheduler"));
        tickStages.put("metrics", new StageStats("metrics"));
        tickStages.put("iconDispatch", new StageStats("iconDispatch"));
    }

    public void initLogDir(File configDir) {
        if (configDir == null) {
            return;
        }
        File root = configDir.getParentFile() != null ? configDir.getParentFile() : configDir;
        File logDir = new File(new File(root, "logs"), "griddeck");
        this.perfLogFile = new File(logDir, "perf-diagnostics.log");
    }

    public synchronized void resetForServerStop() {
        startedAtMs = System.currentTimeMillis();
        tickCursor = 0;
        tickFilled = 0;
        lastTickStartNs = 0L;
        prevTickEndNs = 0L;
        totalTicks.set(0L);
        lastTickTasks.set(0);
        tickStages.clear();
        snapshotStages.clear();
        extTickStats.clear();
        cacheCounts.clear();
        seedCoreTickStages();
    }

    public void onServerTickStart() {
        lastTickStartNs = System.nanoTime();
    }

    public void onServerTickEnd(int tasksExecutedThisTick) {
        long nowNs = System.nanoTime();
        long startNs = lastTickStartNs;
        double durationMs = startNs > 0L ? (nowNs - startNs) / 1_000_000.0D : 0.0D;
        long intervalNs = prevTickEndNs > 0L ? (nowNs - prevTickEndNs) : 50_000_000L;
        prevTickEndNs = nowNs;
        lastTickTasks.set(Math.max(0, tasksExecutedThisTick));
        totalTicks.incrementAndGet();

        synchronized (this) {
            tickDurationRing[tickCursor] = Math.max(0.0D, durationMs);
            tickIntervalRing[tickCursor] = Math.max(1_000_000L, intervalNs);
            tickCursor = (tickCursor + 1) % TICK_WINDOW;
            if (tickFilled < TICK_WINDOW) {
                tickFilled++;
            }
        }
    }

    public void recordTickStage(String stage, long elapsedNs) {
        if (stage == null || stage.trim().isEmpty()) {
            return;
        }
        String key = stage.trim();
        StageStats st = tickStages.computeIfAbsent(key, k -> new StageStats(k));
        st.record(elapsedNs / 1_000_000.0D, System.currentTimeMillis());
    }

    public void recordSnapshotStage(String stage, long elapsedNs) {
        if (stage == null || stage.trim().isEmpty()) {
            return;
        }
        String key = stage.trim();
        StageStats st = snapshotStages.computeIfAbsent(key, k -> new StageStats(k));
        st.record(elapsedNs / 1_000_000.0D, System.currentTimeMillis());
    }

    public void recordStage(String category, String stage, long elapsedNs) {
        if ("snapshot".equalsIgnoreCase(category)) {
            recordSnapshotStage(stage, elapsedNs);
        } else {
            recordTickStage(stage, elapsedNs);
        }
    }

    public void recordExtExecution(String extId, long elapsedNs, boolean overBudget) {
        if (extId == null || extId.trim().isEmpty()) {
            return;
        }
        String key = extId.trim();
        ExtTickStats st = extTickStats.computeIfAbsent(key, k -> new ExtTickStats());
        st.record(elapsedNs / 1_000_000.0D, overBudget);
    }

    public List<Map<String, Object>> buildExtMsptBill(ExtensionHost host, CoreConfig config) {
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        if (host == null) {
            return rows;
        }
        double quotaMs = config != null ? config.defaultExtTickQuotaMs : 0.5D;
        for (ExtensionContainer c : host.listContainers()) {
            ExtTickStats st = extTickStats.get(c.id);
            if (st != null) {
                rows.add(st.toBillRow(c.id, c.extension.displayName(), quotaMs, c.getState().name()));
            } else {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("extId", c.id);
                m.put("extName", c.extension.displayName());
                m.put("lastMs", Double.valueOf(0.0D));
                m.put("avgMs", Double.valueOf(0.0D));
                m.put("maxMs", Double.valueOf(0.0D));
                m.put("quotaMs", Double.valueOf(round2(quotaMs)));
                m.put("executions", Long.valueOf(0L));
                m.put("overBudgetCount", Long.valueOf(0L));
                m.put("state", c.getState().name());
                rows.add(m);
            }
        }
        Collections.sort(rows, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                int cmp = Double.compare(
                    ((Number) b.get("avgMs")).doubleValue(),
                    ((Number) a.get("avgMs")).doubleValue());
                if (cmp != 0) {
                    return cmp;
                }
                cmp = Double.compare(
                    ((Number) b.get("maxMs")).doubleValue(),
                    ((Number) a.get("maxMs")).doubleValue());
                if (cmp != 0) {
                    return cmp;
                }
                return String.valueOf(a.get("extId")).compareTo(String.valueOf(b.get("extId")));
            }
        });
        return rows;
    }

    public void recordCacheCount(String key, int entries) {
        if (key == null || key.trim().isEmpty()) {
            return;
        }
        cacheCounts.put(key.trim(), Integer.valueOf(Math.max(0, entries)));
    }

    public int getTotalSnapshotCacheEntries() {
        int sum = 0;
        for (Integer v : cacheCounts.values()) {
            if (v != null) {
                sum += v.intValue();
            }
        }
        return sum;
    }

    public synchronized double getCurrentMspt() {
        if (tickFilled == 0) {
            return 0.0D;
        }
        double sum = 0.0D;
        for (int i = 0; i < tickFilled; i++) {
            sum += tickDurationRing[i];
        }
        return sum / tickFilled;
    }

    public synchronized double getCurrentTps() {
        if (tickFilled == 0) {
            return 20.0D;
        }
        long sumNs = 0L;
        for (int i = 0; i < tickFilled; i++) {
            sumNs += tickIntervalRing[i];
        }
        double avgIntervalSec = (sumNs / (double) tickFilled) / 1_000_000_000.0D;
        if (avgIntervalSec <= 0.0001D) {
            return 20.0D;
        }
        return Math.min(20.0D, 1.0D / avgIntervalSec);
    }

    public int getTasksExecutedLastTick() {
        return lastTickTasks.get();
    }

    public long getUptimeSeconds() {
        return Math.max(0L, (System.currentTimeMillis() - startedAtMs) / 1000L);
    }

    public long getTotalTicks() {
        return totalTicks.get();
    }

    public Map<String, Object> buildSnapshot(int queueDepth, int activeNetworks, int extraCacheEntries,
        Map<String, Object> configSummary) {
        double tps = getCurrentTps();
        double mspt = getCurrentMspt();
        double refMspt = Math.max(mspt, 50.0D);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("tps", Double.valueOf(round1(tps)));
        out.put("mspt", Double.valueOf(round1(mspt)));
        out.put("queueDepth", Integer.valueOf(queueDepth));
        out.put("tasksThisTick", Integer.valueOf(lastTickTasks.get()));
        out.put("activeNetworks", Integer.valueOf(activeNetworks));
        out.put("snapshotCacheEntries", Integer.valueOf(getTotalSnapshotCacheEntries() + Math.max(0, extraCacheEntries)));
        out.put("uptimeSeconds", Long.valueOf(getUptimeSeconds()));
        out.put("totalTicks", Long.valueOf(totalTicks.get()));
        out.put("configSummary", configSummary);

        List<Map<String, Object>> tickList = new ArrayList<Map<String, Object>>();
        for (StageStats st : sortedStages(tickStages)) {
            tickList.add(st.toMap(refMspt));
        }
        out.put("tickStages", tickList);

        List<Map<String, Object>> snapList = new ArrayList<Map<String, Object>>();
        for (StageStats st : sortedStages(snapshotStages)) {
            snapList.add(st.toMap(refMspt));
        }
        out.put("snapshotStages", snapList);

        Map<String, Integer> cacheBreakdown = new LinkedHashMap<String, Integer>(cacheCounts);
        out.put("cacheBreakdown", cacheBreakdown);
        out.put("sampledAt", Long.valueOf(System.currentTimeMillis()));
        return out;
    }

    /**
     * Periodically appends a compact one-line summary to {@code logs/griddeck/perf-diagnostics.log}
     * with automatic 5 MiB size rotation, offloading disk I/O to {@code asyncExecutor} when supplied.
     */
    public void maybeWritePerfLog(boolean enabled, int queueDepth, int activeNetworks) {
        maybeWritePerfLog(enabled, queueDepth, activeNetworks, null);
    }

    public void maybeWritePerfLog(boolean enabled, int queueDepth, int activeNetworks, Executor asyncExecutor) {
        final File target = perfLogFile;
        if (!enabled || target == null) {
            return;
        }
        final long now = System.currentTimeMillis();
        long prev = lastPerfLogWriteMs.get();
        if (now - prev < 60_000L) {
            return;
        }
        if (!lastPerfLogWriteMs.compareAndSet(prev, now)) {
            return;
        }

        final String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date(now));
        final String line = String.format(Locale.ROOT,
            "[%s] TPS=%.1f MSPT=%.2fms queue=%d tasks=%d nets=%d cache=%d%n",
            ts,
            Double.valueOf(getCurrentTps()),
            Double.valueOf(getCurrentMspt()),
            Integer.valueOf(queueDepth),
            Integer.valueOf(lastTickTasks.get()),
            Integer.valueOf(activeNetworks),
            Integer.valueOf(getTotalSnapshotCacheEntries()));

        Runnable writerTask = new Runnable() {
            @Override
            public void run() {
                writePerfLogLine(target, line);
            }
        };

        if (asyncExecutor != null) {
            try {
                asyncExecutor.execute(writerTask);
                return;
            } catch (Throwable ignoredRejected) {
                // Scheduler shutting down — skip optional log line rather than blocking main thread
                return;
            }
        }
        writerTask.run();
    }

    private void writePerfLogLine(File target, String line) {
        synchronized (perfLogLock) {
            try {
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
                if (target.isFile() && target.length() + bytes.length > MAX_PERF_LOG_BYTES) {
                    rotatePerfLog(target);
                }
                try (OutputStreamWriter w = new OutputStreamWriter(
                    new FileOutputStream(target, true), StandardCharsets.UTF_8)) {
                    w.write(line);
                }
            } catch (Exception ignored) {
                // Never fail server tick because of optional perf logging
            }
        }
    }

    private static void rotatePerfLog(File target) {
        File parent = target.getParentFile();
        String name = target.getName();
        File oldest = new File(parent, name + "." + MAX_PERF_LOG_BACKUPS);
        if (oldest.exists()) {
            oldest.delete();
        }
        for (int i = MAX_PERF_LOG_BACKUPS - 1; i >= 1; i--) {
            File src = new File(parent, name + "." + i);
            File dst = new File(parent, name + "." + (i + 1));
            if (src.exists()) {
                if (dst.exists()) dst.delete();
                src.renameTo(dst);
            }
        }
        File first = new File(parent, name + ".1");
        if (first.exists()) {
            first.delete();
        }
        target.renameTo(first);
    }

    private static List<StageStats> sortedStages(Map<String, StageStats> map) {
        List<StageStats> list = new ArrayList<StageStats>(map.values());
        Collections.sort(list, new Comparator<StageStats>() {
            @Override
            public int compare(StageStats a, StageStats b) {
                return a.name.compareTo(b.name);
            }
        });
        return list;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0D) / 100.0D;
    }
}
