package com.general000.griddeck.core.scheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.spi.TickSliceJob;

/**
 * Unified Core scheduler enforcing:
 * - Bounded server main-thread task queue with 50ms slow-task watchdog
 * - Global per-tick slicing budget (default 1.0ms) and per-extension tick quota (default 0.5ms)
 * - Shared daemon ScheduledExecutorService (extensions never spawn raw threads)
 */
public final class CoreScheduler {

    public static final long WATCHDOG_THRESHOLD_NS = 50_000_000L; // 50ms
    private static final int MAX_MAIN_QUEUE_SIZE = 2048;

    public interface ExtensionFaultSink {
        void onExtensionException(String extId, String context, Throwable t);
        void onExtensionWatchdogSlow(String extId, String context, double elapsedMs);
        void onExtensionTickQuotaOverrun(String extId, double elapsedMs);
        void onExtensionTickHealthy(String extId);
    }

    private static final class MainTask<T> {
        final String extId;
        final String label;
        final Callable<T> callable;
        final CompletableFuture<T> future;

        MainTask(String extId, String label, Callable<T> callable, CompletableFuture<T> future) {
            this.extId = extId;
            this.label = label;
            this.callable = callable;
            this.future = future;
        }
    }

    private static final class SliceEntry {
        final String extId;
        final String jobId;
        final TickSliceJob job;

        SliceEntry(String extId, String jobId, TickSliceJob job) {
            this.extId = extId;
            this.jobId = jobId;
            this.job = job;
        }
    }

    private static final class ExtExecStats {
        private static final int WINDOW = 120;
        final double[] ring = new double[WINDOW];
        int cursor = 0;
        int filled = 0;
        double lastMs = 0.0D;
        double maxMs = 0.0D;
        long executions = 0L;
        long overBudgetCount = 0L;

        synchronized void record(double ms, boolean overBudget) {
            if (ms < 0.0D) {
                ms = 0.0D;
            }
            lastMs = ms;
            if (ms > maxMs) {
                maxMs = ms;
            }
            ring[cursor] = ms;
            cursor = (cursor + 1) % WINDOW;
            if (filled < WINDOW) {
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
            m.put("lastMs", Double.valueOf(Math.round(lastMs * 100.0D) / 100.0D));
            m.put("avgMs", Double.valueOf(Math.round(avg * 100.0D) / 100.0D));
            m.put("maxMs", Double.valueOf(Math.round(maxMs * 100.0D) / 100.0D));
            m.put("quotaMs", Double.valueOf(Math.round(quotaMs * 100.0D) / 100.0D));
            m.put("executions", Long.valueOf(executions));
            m.put("overBudgetCount", Long.valueOf(overBudgetCount));
            m.put("state", state);
            return m;
        }
    }

    private final Logger log;
    private final CoreConfig config;
    private final ConcurrentLinkedQueue<MainTask<?>> mainQueue = new ConcurrentLinkedQueue<MainTask<?>>();
    private final AtomicInteger mainQueueSize = new AtomicInteger(0);
    private final Map<String, SliceEntry> sliceJobs = new ConcurrentHashMap<String, SliceEntry>();
    private final Map<String, ScheduledFuture<?>> asyncTasks = new ConcurrentHashMap<String, ScheduledFuture<?>>();
    private final Map<String, AtomicInteger> extTaskCounts = new ConcurrentHashMap<String, AtomicInteger>();
    private final Map<String, ExtExecStats> extExecStats = new ConcurrentHashMap<String, ExtExecStats>();

    private volatile Thread serverMainThread;
    private volatile ScheduledExecutorService asyncPool;
    private volatile ExtensionFaultSink faultSink;
    private volatile PerfDiagnosticsProbe perfProbe;
    private volatile double lastTickUsedMs;
    private volatile int tasksExecutedLastTick;

    public CoreScheduler(Logger log, CoreConfig config) {
        this.log = log;
        this.config = config;
    }

    public void setPerfProbe(PerfDiagnosticsProbe probe) {
        this.perfProbe = probe;
    }

    public void setFaultSink(ExtensionFaultSink sink) {
        this.faultSink = sink;
    }

    public synchronized void start() {
        if (asyncPool != null && !asyncPool.isShutdown()) {
            return;
        }
        final AtomicInteger idx = new AtomicInteger(0);
        this.asyncPool = Executors.newScheduledThreadPool(4, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "GridDeck-Async-" + idx.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    public synchronized void stop() {
        for (ScheduledFuture<?> f : asyncTasks.values()) {
            f.cancel(false);
        }
        asyncTasks.clear();
        sliceJobs.clear();
        extTaskCounts.clear();

        MainTask<?> pending;
        while ((pending = mainQueue.poll()) != null) {
            mainQueueSize.decrementAndGet();
            pending.future.completeExceptionally(new IllegalStateException("GridDeck scheduler stopped"));
        }

        if (asyncPool != null) {
            asyncPool.shutdownNow();
            try {
                asyncPool.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            asyncPool = null;
        }
        serverMainThread = null;
    }

    public ScheduledExecutorService getAsyncPool() {
        if (asyncPool == null || asyncPool.isShutdown()) {
            start();
        }
        return asyncPool;
    }

    public boolean isOnMainThread() {
        Thread main = serverMainThread;
        return main != null && Thread.currentThread() == main;
    }

    public void setMainThreadForTesting(Thread t) {
        this.serverMainThread = t;
    }

    public double getLastTickUsedMs() {
        return lastTickUsedMs;
    }

    public int getMainQueueDepth() {
        return Math.max(0, mainQueueSize.get());
    }

    public int getTasksExecutedLastTick() {
        return tasksExecutedLastTick;
    }

    public int getSliceJobCount() {
        return sliceJobs.size();
    }

    public int getAsyncTaskCount() {
        return asyncTasks.size();
    }

    public Thread getServerMainThread() {
        return serverMainThread;
    }

    public int getExtensionTaskCount(String extId) {
        AtomicInteger c = extTaskCounts.get(extId);
        return c == null ? 0 : c.get();
    }

    public <T> CompletableFuture<T> runOnMainThread(String extId, String label, Callable<T> task) {
        CompletableFuture<T> future = new CompletableFuture<T>();
        if (isOnMainThread()) {
            executeMainCallable(extId, label, task, future);
            return future;
        }
        if (mainQueueSize.get() >= MAX_MAIN_QUEUE_SIZE) {
            future.completeExceptionally(new IllegalStateException("Main thread queue full"));
            return future;
        }
        mainQueueSize.incrementAndGet();
        mainQueue.add(new MainTask<T>(extId, label, task, future));
        return future;
    }

    public void scheduleTickSliced(String extId, String jobId, TickSliceJob job) {
        String key = extId + ":" + jobId;
        if (!sliceJobs.containsKey(key)) {
            checkAndIncrementTaskQuota(extId);
        }
        sliceJobs.put(key, new SliceEntry(extId, jobId, job));
    }

    public void scheduleAsync(final String extId, final String taskId, final Runnable task, long periodMs) {
        String key = extId + ":" + taskId;
        ScheduledFuture<?> prev = asyncTasks.remove(key);
        if (prev != null) {
            prev.cancel(false);
        } else {
            checkAndIncrementTaskQuota(extId);
        }
        long safePeriod = Math.max(50L, periodMs);
        ScheduledFuture<?> future = getAsyncPool().scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    ExtensionFaultSink sink = faultSink;
                    if (sink != null) {
                        sink.onExtensionException(extId, "async:" + taskId, t);
                    } else {
                        log.warn("Async task failed [" + extId + ":" + taskId + "]", t);
                    }
                }
            }
        }, safePeriod, safePeriod, TimeUnit.MILLISECONDS);
        asyncTasks.put(key, future);
    }

    public void cancelTask(String extId, String taskId) {
        String key = extId + ":" + taskId;
        boolean removed = false;
        ScheduledFuture<?> f = asyncTasks.remove(key);
        if (f != null) {
            f.cancel(false);
            removed = true;
        }
        if (sliceJobs.remove(key) != null) {
            removed = true;
        }
        if (removed) {
            decrementTaskQuota(extId);
        }
    }

    public void cancelAllForExtension(String extId) {
        String prefix = extId + ":";
        Iterator<Map.Entry<String, ScheduledFuture<?>>> ait = asyncTasks.entrySet().iterator();
        while (ait.hasNext()) {
            Map.Entry<String, ScheduledFuture<?>> e = ait.next();
            if (e.getKey().startsWith(prefix)) {
                e.getValue().cancel(false);
                ait.remove();
            }
        }
        Iterator<Map.Entry<String, SliceEntry>> sit = sliceJobs.entrySet().iterator();
        while (sit.hasNext()) {
            if (sit.next().getKey().startsWith(prefix)) {
                sit.remove();
            }
        }
        extTaskCounts.remove(extId);
    }

    /**
     * Called once per server tick on the Minecraft server main thread.
     */
    public void onServerTick() {
        serverMainThread = Thread.currentThread();
        long tickStart = System.nanoTime();
        long globalBudgetNs = (long) (config.serverLimits.maxTickBudgetMs * 1_000_000.0D);
        long extBudgetNs = (long) (config.defaultExtTickQuotaMs * 1_000_000.0D);

        // 1. Drain bounded main-thread tasks within budget (always run at least 1 if present)
        long tasksStartNs = System.nanoTime();
        int drained = 0;
        while (drained < 64) {
            MainTask<?> task = mainQueue.poll();
            if (task == null) {
                break;
            }
            mainQueueSize.decrementAndGet();
            executeMainTask(task);
            drained++;
            if (System.nanoTime() - tickStart >= globalBudgetNs) {
                break;
            }
        }
        long tasksElapsedNs = System.nanoTime() - tasksStartNs;
        tasksExecutedLastTick = drained;
        PerfDiagnosticsProbe probe = perfProbe;
        if (probe != null) {
            probe.recordTickStage("serverTasks", tasksElapsedNs);
        }

        // 2. Run cooperative tick-sliced jobs within remaining global and per-extension budget
        long slicePhaseStartNs = System.nanoTime();
        int slicesRan = 0;
        if (!sliceJobs.isEmpty()) {
            Map<String, Long> usedPerExt = new ConcurrentHashMap<String, Long>();
            List<Map.Entry<String, SliceEntry>> snapshot = new ArrayList<Map.Entry<String, SliceEntry>>(sliceJobs.entrySet());
            for (Map.Entry<String, SliceEntry> entry : snapshot) {
                long elapsedGlobal = System.nanoTime() - tickStart;
                if (elapsedGlobal >= globalBudgetNs) {
                    break;
                }
                SliceEntry se = entry.getValue();
                long extUsed = usedPerExt.containsKey(se.extId) ? usedPerExt.get(se.extId).longValue() : 0L;
                if (extUsed >= extBudgetNs) {
                    continue;
                }
                long remaining = Math.min(globalBudgetNs - elapsedGlobal, extBudgetNs - extUsed);
                long sliceStart = System.nanoTime();
                boolean keep = false;
                try {
                    keep = se.job.runSlice(remaining);
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    ExtensionFaultSink sink = faultSink;
                    if (sink != null) {
                        sink.onExtensionException(se.extId, "slice:" + se.jobId, t);
                    }
                    keep = false;
                }
                slicesRan++;
                long sliceElapsed = System.nanoTime() - sliceStart;
                long totalExtNs = extUsed + sliceElapsed;
                usedPerExt.put(se.extId, Long.valueOf(totalExtNs));
                recordExtTickExecution(se.extId, sliceElapsed, totalExtNs > extBudgetNs);

                ExtensionFaultSink sink = faultSink;
                if (sink != null) {
                    if (sliceElapsed > WATCHDOG_THRESHOLD_NS) {
                        sink.onExtensionWatchdogSlow(se.extId, "slice:" + se.jobId, sliceElapsed / 1_000_000.0D);
                    }
                    if (totalExtNs > extBudgetNs) {
                        sink.onExtensionTickQuotaOverrun(se.extId, totalExtNs / 1_000_000.0D);
                    } else {
                        sink.onExtensionTickHealthy(se.extId);
                    }
                }
                if (!keep) {
                    if (sliceJobs.remove(entry.getKey(), se)) {
                        decrementTaskQuota(se.extId);
                    }
                }
            }
        }
        long slicePhaseElapsedNs = System.nanoTime() - slicePhaseStartNs;
        tasksExecutedLastTick = drained + slicesRan;
        if (probe != null) {
            probe.recordTickStage("snapshotScheduler", slicePhaseElapsedNs);
        }

        lastTickUsedMs = (System.nanoTime() - tickStart) / 1_000_000.0D;
    }

    private <T> void executeMainTask(MainTask<T> task) {
        executeMainCallable(task.extId, task.label, task.callable, task.future);
    }

    private <T> void executeMainCallable(String extId, String label, Callable<T> callable, CompletableFuture<T> future) {
        long start = System.nanoTime();
        try {
            T result = callable.call();
            future.complete(result);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            future.completeExceptionally(t);
            ExtensionFaultSink sink = faultSink;
            if (sink != null && extId != null) {
                sink.onExtensionException(extId, label, t);
            }
        } finally {
            long elapsed = System.nanoTime() - start;
            if (extId != null && !extId.isEmpty()) {
                long extBudgetNs = (long) (config.defaultExtTickQuotaMs * 1_000_000.0D);
                recordExtTickExecution(extId, elapsed, elapsed > extBudgetNs);
            }
            ExtensionFaultSink sink = faultSink;
            if (sink != null && extId != null && elapsed > WATCHDOG_THRESHOLD_NS) {
                sink.onExtensionWatchdogSlow(extId, label, elapsed / 1_000_000.0D);
            }
        }
    }

    private void recordExtTickExecution(String extId, long elapsedNs, boolean overBudget) {
        if (extId == null || extId.isEmpty()) {
            return;
        }
        ExtExecStats st = extExecStats.computeIfAbsent(extId, k -> new ExtExecStats());
        st.record(elapsedNs / 1_000_000.0D, overBudget);
        PerfDiagnosticsProbe probe = perfProbe;
        if (probe != null) {
            probe.recordExtExecution(extId, elapsedNs, overBudget);
        }
    }

    public List<Map<String, Object>> buildExtMsptBill(ExtensionHost host, CoreConfig cfg) {
        PerfDiagnosticsProbe probe = perfProbe;
        if (probe != null) {
            return probe.buildExtMsptBill(host, cfg);
        }
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>();
        if (host == null) {
            return rows;
        }
        double quotaMs = cfg != null ? cfg.defaultExtTickQuotaMs : config.defaultExtTickQuotaMs;
        double roundedQuota = Math.round(quotaMs * 100.0D) / 100.0D;
        for (ExtensionContainer c : host.listContainers()) {
            ExtExecStats st = extExecStats.get(c.id);
            if (st != null) {
                rows.add(st.toBillRow(c.id, c.extension.displayName(), quotaMs, c.getState().name()));
            } else {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("extId", c.id);
                m.put("extName", c.extension.displayName());
                m.put("lastMs", Double.valueOf(0.0D));
                m.put("avgMs", Double.valueOf(0.0D));
                m.put("maxMs", Double.valueOf(0.0D));
                m.put("quotaMs", Double.valueOf(roundedQuota));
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

    private void checkAndIncrementTaskQuota(String extId) {
        AtomicInteger counter = extTaskCounts.computeIfAbsent(extId, k -> new AtomicInteger(0));
        int current = counter.get();
        if (current >= config.defaultExtMaxTasks) {
            throw new IllegalStateException("Extension '" + extId + "' exceeded max scheduled tasks quota (" + config.defaultExtMaxTasks + ")");
        }
        counter.incrementAndGet();
    }

    private void decrementTaskQuota(String extId) {
        AtomicInteger counter = extTaskCounts.get(extId);
        if (counter != null) {
            counter.updateAndGet(v -> Math.max(0, v - 1));
        }
    }
}
