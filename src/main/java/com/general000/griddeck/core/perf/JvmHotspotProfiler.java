package com.general000.griddeck.core.perf;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;

import cpw.mods.fml.common.Loader;

/**
 * Built-in zero-dependency JVM Server-Thread hotspot sampler + GTNH 2.9.0 native Opis detection.
 * Works out of the box on vanilla GTNH 2.9.0 with zero external profiler mods required.
 */
public final class JvmHotspotProfiler {

    public static final class SampleReport {
        public final String id;
        public final long startedAt;
        public final long finishedAt;
        public final int durationSec;
        public final int intervalMs;
        public final int totalSamples;
        public final String targetThread;
        public final double avgTps;
        public final double avgMspt;
        public final Map<String, Double> categoryPct;
        public final List<Map<String, Object>> hotspots;
        public final List<String> suggestions;

        SampleReport(String id, long startedAt, long finishedAt, int durationSec, int intervalMs,
            int totalSamples, String targetThread, double avgTps, double avgMspt,
            Map<String, Double> categoryPct, List<Map<String, Object>> hotspots, List<String> suggestions) {
            this.id = id;
            this.startedAt = startedAt;
            this.finishedAt = finishedAt;
            this.durationSec = durationSec;
            this.intervalMs = intervalMs;
            this.totalSamples = totalSamples;
            this.targetThread = targetThread;
            this.avgTps = avgTps;
            this.avgMspt = avgMspt;
            this.categoryPct = categoryPct;
            this.hotspots = hotspots;
            this.suggestions = suggestions;
        }

        public Map<String, Object> toSummaryMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("startedAt", Long.valueOf(startedAt));
            m.put("finishedAt", Long.valueOf(finishedAt));
            m.put("durationSec", Integer.valueOf(durationSec));
            m.put("intervalMs", Integer.valueOf(intervalMs));
            m.put("totalSamples", Integer.valueOf(totalSamples));
            m.put("targetThread", targetThread);
            m.put("avgTps", Double.valueOf(round1(avgTps)));
            m.put("avgMspt", Double.valueOf(round1(avgMspt)));
            return m;
        }

        public Map<String, Object> toDetailMap() {
            Map<String, Object> m = toSummaryMap();
            m.put("categories", categoryPct);
            m.put("hotspots", hotspots);
            m.put("suggestions", suggestions);
            return m;
        }
    }

    private static final class ActiveRun {
        final String id;
        final long startedAt;
        final long deadlineAt;
        final int durationSec;
        final int intervalMs;
        final long targetThreadId;
        final String targetThreadName;
        final Map<String, Integer> selfCounts = new HashMap<String, Integer>();
        final Map<String, Integer> totalCounts = new HashMap<String, Integer>();
        final Map<String, Integer> categoryCounts = new HashMap<String, Integer>();
        int samples = 0;
        double tpsAccum = 0.0D;
        double msptAccum = 0.0D;
        ScheduledFuture<?> future;

        ActiveRun(String id, int durationSec, int intervalMs, long targetThreadId, String targetThreadName) {
            this.id = id;
            this.startedAt = System.currentTimeMillis();
            this.deadlineAt = this.startedAt + (durationSec * 1000L);
            this.durationSec = durationSec;
            this.intervalMs = intervalMs;
            this.targetThreadId = targetThreadId;
            this.targetThreadName = targetThreadName;
        }
    }

    private final PerfDiagnosticsProbe perfProbe;
    private final AtomicInteger idSeq = new AtomicInteger(0);
    private final List<SampleReport> history = new ArrayList<SampleReport>();
    private final IntSupplier maxHistorySupplier;

    private volatile ActiveRun currentRun;

    public JvmHotspotProfiler(PerfDiagnosticsProbe perfProbe, final int maxHistory) {
        this(perfProbe, new IntSupplier() {
            @Override
            public int getAsInt() {
                return maxHistory;
            }
        });
    }

    public JvmHotspotProfiler(PerfDiagnosticsProbe perfProbe, IntSupplier maxHistorySupplier) {
        this.perfProbe = perfProbe;
        this.maxHistorySupplier = maxHistorySupplier != null ? maxHistorySupplier : new IntSupplier() {
            @Override
            public int getAsInt() {
                return 50;
            }
        };
    }

    private int effectiveMaxHistory() {
        return Math.max(5, Math.min(100, maxHistorySupplier.getAsInt()));
    }

    public synchronized Map<String, Object> getStatus() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("builtinReady", Boolean.TRUE);
        m.put("opisDetected", Boolean.valueOf(isModOrClassPresent("Opis",
            "mcp.mobius.opis.modOpis", "mcp.mobius.opis.OpisMod")));

        ActiveRun run = currentRun;
        m.put("running", Boolean.valueOf(run != null));
        if (run != null) {
            long now = System.currentTimeMillis();
            long elapsedSec = Math.max(0L, (now - run.startedAt) / 1000L);
            long remainingSec = Math.max(0L, (run.deadlineAt - now) / 1000L);
            Map<String, Object> active = new LinkedHashMap<String, Object>();
            active.put("id", run.id);
            active.put("durationSec", Integer.valueOf(run.durationSec));
            active.put("intervalMs", Integer.valueOf(run.intervalMs));
            active.put("elapsedSec", Long.valueOf(elapsedSec));
            active.put("remainingSec", Long.valueOf(remainingSec));
            active.put("samples", Integer.valueOf(run.samples));
            active.put("targetThread", run.targetThreadName);
            m.put("activeRun", active);
        }

        List<Map<String, Object>> hist = new ArrayList<Map<String, Object>>();
        for (int i = history.size() - 1; i >= 0; i--) {
            hist.add(history.get(i).toSummaryMap());
        }
        m.put("history", hist);
        if (!history.isEmpty()) {
            m.put("latest", history.get(history.size() - 1).toDetailMap());
        }

        // JVM heap & CPU overview
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        Map<String, Object> jvm = new LinkedHashMap<String, Object>();
        jvm.put("heapUsedMb", Long.valueOf(heap.getUsed() / (1024L * 1024L)));
        jvm.put("heapMaxMb", Long.valueOf(Math.max(1L, heap.getMax()) / (1024L * 1024L)));
        jvm.put("threadCount", Integer.valueOf(ManagementFactory.getThreadMXBean().getThreadCount()));
        jvm.put("availableProcessors", Integer.valueOf(Runtime.getRuntime().availableProcessors()));
        m.put("jvm", jvm);
        return m;
    }

    public synchronized Map<String, Object> startSampling(ScheduledExecutorService pool, Thread serverThread,
        int durationSec, int intervalMs) {
        if (currentRun != null) {
            throw new IllegalStateException("已有采样任务正在运行: " + currentRun.id);
        }
        int safeDur = Math.max(5, Math.min(300, durationSec));
        int safeInt = Math.max(10, Math.min(100, intervalMs));
        Thread target = serverThread != null ? serverThread : Thread.currentThread();
        String runId = "prof-" + idSeq.incrementAndGet();
        final ActiveRun run = new ActiveRun(runId, safeDur, safeInt, target.getId(), target.getName());
        this.currentRun = run;

        final ThreadMXBean mx = ManagementFactory.getThreadMXBean();
        run.future = pool.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                sampleTick(run, mx);
            }
        }, 0L, safeInt, TimeUnit.MILLISECONDS);

        return getStatus();
    }

    public synchronized Map<String, Object> stopSampling() {
        ActiveRun run = currentRun;
        if (run != null) {
            finalizeRun(run);
        }
        return getStatus();
    }

    public synchronized Map<String, Object> getReport(String id) {
        for (SampleReport r : history) {
            if (r.id.equals(id)) {
                return r.toDetailMap();
            }
        }
        throw new IllegalArgumentException("未找到采样报告: " + id);
    }

    public synchronized Map<String, Object> compareReports(String baseId, String targetId) {
        SampleReport base = null;
        SampleReport target = null;
        for (SampleReport r : history) {
            if (r.id.equals(baseId)) base = r;
            if (r.id.equals(targetId)) target = r;
        }
        if (base == null || target == null) {
            throw new IllegalArgumentException("对比的采样报告不存在");
        }
        Map<String, Double> baseMap = new HashMap<String, Double>();
        for (Map<String, Object> h : base.hotspots) {
            baseMap.put(String.valueOf(h.get("method")), Double.valueOf(((Number) h.get("totalPct")).doubleValue()));
        }
        Map<String, Double> targetMap = new HashMap<String, Double>();
        Map<String, String> catMap = new HashMap<String, String>();
        for (Map<String, Object> h : base.hotspots) {
            catMap.put(String.valueOf(h.get("method")), String.valueOf(h.get("category")));
        }
        for (Map<String, Object> h : target.hotspots) {
            String method = String.valueOf(h.get("method"));
            targetMap.put(method, Double.valueOf(((Number) h.get("totalPct")).doubleValue()));
            catMap.put(method, String.valueOf(h.get("category")));
        }

        List<Map<String, Object>> diffs = new ArrayList<Map<String, Object>>();
        for (String method : catMap.keySet()) {
            double b = baseMap.containsKey(method) ? baseMap.get(method).doubleValue() : 0.0D;
            double t = targetMap.containsKey(method) ? targetMap.get(method).doubleValue() : 0.0D;
            double delta = t - b;
            if (Math.abs(delta) < 0.2D && t < 1.0D && b < 1.0D) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("method", method);
            row.put("category", catMap.get(method));
            row.put("basePct", Double.valueOf(round1(b)));
            row.put("targetPct", Double.valueOf(round1(t)));
            row.put("deltaPct", Double.valueOf(round1(delta)));
            diffs.add(row);
        }
        Collections.sort(diffs, new Comparator<Map<String, Object>>() {
            @Override
            public int compare(Map<String, Object> a, Map<String, Object> b) {
                double da = Math.abs(((Number) a.get("deltaPct")).doubleValue());
                double db = Math.abs(((Number) b.get("deltaPct")).doubleValue());
                return Double.compare(db, da);
            }
        });
        if (diffs.size() > 40) {
            diffs = new ArrayList<Map<String, Object>>(diffs.subList(0, 40));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("base", base.toSummaryMap());
        out.put("target", target.toSummaryMap());
        out.put("msptDelta", Double.valueOf(round1(target.avgMspt - base.avgMspt)));
        out.put("tpsDelta", Double.valueOf(round1(target.avgTps - base.avgTps)));
        out.put("diffs", diffs);
        return out;
    }

    private void sampleTick(ActiveRun run, ThreadMXBean mx) {
        if (currentRun != run) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now >= run.deadlineAt) {
            finalizeRun(run);
            return;
        }
        ThreadInfo info = mx.getThreadInfo(run.targetThreadId, 64);
        if (info == null) {
            return;
        }
        StackTraceElement[] stack = info.getStackTrace();
        if (stack == null || stack.length == 0) {
            return;
        }
        synchronized (this) {
            if (currentRun != run) {
                return;
            }
            run.samples++;
            if (perfProbe != null) {
                run.tpsAccum += perfProbe.getCurrentTps();
                run.msptAccum += perfProbe.getCurrentMspt();
            }

            // Skip idle Thread.sleep wait frames when categorizing active CPU load
            String topMethod = formatFrame(stack[0]);
            boolean idleSleep = topMethod.startsWith("java.lang.Thread.sleep");
            String cat = idleSleep ? "Idle / Tick Sleep" : classifyStack(stack);
            run.categoryCounts.put(cat, Integer.valueOf(run.categoryCounts.getOrDefault(cat, Integer.valueOf(0)).intValue() + 1));

            if (!idleSleep) {
                run.selfCounts.put(topMethod, Integer.valueOf(run.selfCounts.getOrDefault(topMethod, Integer.valueOf(0)).intValue() + 1));
                java.util.Set<String> seenInSample = new java.util.HashSet<String>();
                int limit = Math.min(stack.length, 32);
                for (int i = 0; i < limit; i++) {
                    String m = formatFrame(stack[i]);
                    if (seenInSample.add(m)) {
                        run.totalCounts.put(m, Integer.valueOf(run.totalCounts.getOrDefault(m, Integer.valueOf(0)).intValue() + 1));
                    }
                }
            }
        }
    }

    private synchronized void finalizeRun(ActiveRun run) {
        if (currentRun != run) {
            return;
        }
        currentRun = null;
        if (run.future != null) {
            run.future.cancel(false);
        }
        int total = Math.max(1, run.samples);
        double avgTps = run.samples > 0 ? (run.tpsAccum / run.samples) : 20.0D;
        double avgMspt = run.samples > 0 ? (run.msptAccum / run.samples) : 0.0D;

        Map<String, Double> catPct = new LinkedHashMap<String, Double>();
        List<Map.Entry<String, Integer>> catEntries = new ArrayList<Map.Entry<String, Integer>>(run.categoryCounts.entrySet());
        Collections.sort(catEntries, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue().intValue(), a.getValue().intValue());
            }
        });
        for (Map.Entry<String, Integer> e : catEntries) {
            catPct.put(e.getKey(), Double.valueOf(round1((e.getValue().intValue() * 100.0D) / total)));
        }

        List<Map.Entry<String, Integer>> hotspotEntries = new ArrayList<Map.Entry<String, Integer>>(run.totalCounts.entrySet());
        Collections.sort(hotspotEntries, new Comparator<Map.Entry<String, Integer>>() {
            @Override
            public int compare(Map.Entry<String, Integer> a, Map.Entry<String, Integer> b) {
                return Integer.compare(b.getValue().intValue(), a.getValue().intValue());
            }
        });
        List<Map<String, Object>> hotspots = new ArrayList<Map<String, Object>>();
        int maxRows = Math.min(40, hotspotEntries.size());
        for (int i = 0; i < maxRows; i++) {
            Map.Entry<String, Integer> e = hotspotEntries.get(i);
            String method = e.getKey();
            int totCnt = e.getValue().intValue();
            int selfCnt = run.selfCounts.getOrDefault(method, Integer.valueOf(0)).intValue();
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("method", method);
            row.put("category", classifyClassName(method));
            row.put("totalPct", Double.valueOf(round1((totCnt * 100.0D) / total)));
            row.put("selfPct", Double.valueOf(round1((selfCnt * 100.0D) / total)));
            row.put("samples", Integer.valueOf(totCnt));
            hotspots.add(row);
        }

        List<String> suggestions = buildSmartSuggestions(avgTps, avgMspt, catPct);
        SampleReport report = new SampleReport(
            run.id, run.startedAt, System.currentTimeMillis(), run.durationSec, run.intervalMs,
            run.samples, run.targetThreadName, avgTps, avgMspt, catPct, hotspots, suggestions);
        history.add(report);
        int limit = effectiveMaxHistory();
        while (history.size() > limit) {
            history.remove(0);
        }
    }

    private static List<String> buildSmartSuggestions(double avgTps, double avgMspt, Map<String, Double> catPct) {
        List<String> tips = new ArrayList<String>();
        if (avgMspt < 25.0D && avgTps >= 19.5D) {
            tips.add("服务端主线程健康（平均 MSPT " + round1(avgMspt) + "ms，TPS " + round1(avgTps) + "），当前无明显性能瓶颈。");
        } else if (avgMspt >= 45.0D) {
            tips.add("主线程接近满载（MSPT " + round1(avgMspt) + "ms），建议优先排查占比最高的模组 TileEntity 或实体 AI。");
        }
        if (catPct.getOrDefault("GregTech / GT++", Double.valueOf(0.0D)).doubleValue() > 25.0D) {
            tips.add("GregTech 机器与管道逻辑占比较高，可排查高并发多方块产线、大范围流体管或频繁无配方空转机器。");
        }
        if (catPct.getOrDefault("AE2 / 物流网络", Double.valueOf(0.0D)).doubleValue() > 20.0D) {
            tips.add("AE2 网络与合成计算占比较高，可检查高频导入/导出总线、子网循环刷新或超大规模合成树。");
        }
        if (catPct.getOrDefault("GridDeck 平台", Double.valueOf(0.0D)).doubleValue() > 10.0D) {
            tips.add("GridDeck 自身占比偏高，可在「服务/设置」中降低 Tick 预算或将前端档位切换至 L1/L2。");
        }
        if (catPct.getOrDefault("世界与实体 Tick", Double.valueOf(0.0D)).doubleValue() > 30.0D) {
            tips.add("原版世界区块与实体更新占比较高，建议检查常加载区块数量、刷怪塔掉落物堆积或红石高频时钟。");
        }
        if (tips.isEmpty()) {
            tips.add("采样完成，可结合上方热点方法与两次采样对比定位细粒度波动。");
        }
        return tips;
    }

    private static String classifyStack(StackTraceElement[] stack) {
        for (int i = 0; i < Math.min(stack.length, 24); i++) {
            String cn = stack[i].getClassName();
            String cat = classifyClassName(cn);
            if (!"JVM / 底层系统".equals(cat) && !"其他模组".equals(cat)) {
                return cat;
            }
        }
        return classifyClassName(stack[0].getClassName());
    }

    private static String classifyClassName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.startsWith("com.general000.griddeck.")) return "GridDeck 平台";
        if (n.startsWith("gregtech.") || n.startsWith("gtpluspus.") || n.startsWith("gtplusplus.")
            || n.startsWith("bartworks.") || n.startsWith("tectech.") || n.startsWith("kekztech.")
            || n.startsWith("goodgenerator.") || n.startsWith("gtnh")) {
            return "GregTech / GT++";
        }
        if (n.startsWith("appeng.") || n.startsWith("com.glodblock.") || n.startsWith("thaumicenergistics.")) {
            return "AE2 / 物流网络";
        }
        if (n.startsWith("net.minecraft.world.") || n.startsWith("net.minecraft.entity.")
            || n.startsWith("net.minecraft.tileentity.") || n.startsWith("net.minecraft.server.")) {
            return "世界与实体 Tick";
        }
        if (n.startsWith("io.netty.") || n.startsWith("net.minecraft.network.")) {
            return "网络 I/O";
        }
        if (n.startsWith("java.") || n.startsWith("javax.") || n.startsWith("sun.") || n.startsWith("jdk.")) {
            return "JVM / 底层系统";
        }
        return "其他模组";
    }

    private static String formatFrame(StackTraceElement el) {
        return el.getClassName() + "." + el.getMethodName();
    }

    private static boolean isModOrClassPresent(String modId, String... classNames) {
        try {
            if (Loader.isModLoaded(modId)) {
                return true;
            }
        } catch (Throwable ignored) {
            // Forge Loader not initialized in pure JUnit tests
        }
        for (String cn : classNames) {
            if (isClassPresent(cn)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isClassPresent(String className) {
        try {
            Class.forName(className, false, JvmHotspotProfiler.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
