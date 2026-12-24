package com.general000.griddeck.core.scheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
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
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.spi.TickSliceJob;

/**
 * Unified Core scheduler enforcing:
 * - Bounded server main-thread task queue with 50ms slow-task watchdog
 * - Fair round-robin cooperative tick slicing within global (default 1.0ms) and per-extension (default 0.5ms) budgets
 * - Shared daemon {@link ScheduledExecutorService} with explicit stop latch preventing post-stop resurrection
 * - Single-source per-extension MSPT billing delegated directly to {@link PerfDiagnosticsProbe}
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

    private final Logger log;
    private final CoreConfig config;
    private final ConcurrentLinkedQueue<MainTask<?>> mainQueue = new ConcurrentLinkedQueue<MainTask<?>>();
    private final AtomicInteger mainQueueSize = new AtomicInteger(0);
    private final Map<String, SliceEntry> sliceJobs = new ConcurrentHashMap<String, SliceEntry>();
    private final Map<String, ScheduledFuture<?>> asyncTasks = new ConcurrentHashMap<String, ScheduledFuture<?>>();
    private final Map<String, AtomicInteger> extTaskCounts = new ConcurrentHashMap<String, AtomicInteger>();
    /** Reused exclusively on the server main thread inside {@link #onServerTick()} to avoid per-tick allocations. */
    private final Map<String, Long> reusableUsedPerExt = new HashMap<String, Long>();

    private final PerfDiagnosticsProbe fallbackProbe = new PerfDiagnosticsProbe();

    private volatile Thread serverMainThread;
    private volatile ScheduledExecutorService asyncPool;
    private volatile boolean stopped = false;
    private volatile ExtensionFaultSink faultSink;
    private volatile PerfDiagnosticsProbe perfProbe;
    private volatile double lastTickUsedMs;
    private volatile int tasksExecutedLastTick;
    private int sliceCursor = 0;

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
        stopped = false;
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

    /**
     * Marks scheduler as stopping immediately so no new main-thread or async tasks are accepted
     * while downstream subsystems (webServer, extensions) tear down.
     */
    public synchronized void beginStop() {
        stopped = true;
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
    }

    public synchronized void stop() {
        beginStop();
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

    public synchronized void resetForServerStop() {
        lastTickUsedMs = 0.0D;
        tasksExecutedLastTick = 0;
        sliceCursor = 0;
        reusableUsedPerExt.clear();
        fallbackProbe.resetForServerStop();
    }

    public boolean isStopped() {
        return stopped;
    }

    public ScheduledExecutorService getAsyncPool() {
        if (stopped) {
            throw new IllegalStateException("GridDeck scheduler is stopped");
        }
        ScheduledExecutorService pool = asyncPool;
        if (pool == null || pool.isShutdown()) {
            synchronized (this) {
                if (stopped) {
                    throw new IllegalStateException("GridDeck scheduler is stopped");
                }
                if (asyncPool == null || asyncPool.isShutdown()) {
                    start();
                }
                pool = asyncPool;
            }
        }
        return pool;
    }

    /** Non-throwing accessor returning the async pool only when currently active (null if stopped). */
    public ScheduledExecutorService getAsyncPoolIfActive() {
        if (stopped) {
            return null;
        }
        ScheduledExecutorService pool = asyncPool;
        return (pool != null && !pool.isShutdown()) ? pool : null;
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
        if (stopped) {
            future.completeExceptionally(new IllegalStateException("GridDeck scheduler stopped"));
            return future;
        }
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
        if (stopped) {
            throw new IllegalStateException("GridDeck scheduler stopped");
        }
        String key = extId + ":" + jobId;
        SliceEntry next = new SliceEntry(extId, jobId, job);
        SliceEntry prev = sliceJobs.put(key, next);
        if (prev == null) {
            try {
                checkAndIncrementTaskQuota(extId);
            } catch (IllegalStateException quotaErr) {
                sliceJobs.remove(key, next);
                throw quotaErr;
            }
        }
    }

    public void scheduleAsync(final String extId, final String taskId, final Runnable task, long periodMs) {
        if (stopped) {
            throw new IllegalStateException("GridDeck scheduler stopped");
        }
        String key = extId + ":" + taskId;
        ScheduledFuture<?> prev = asyncTasks.remove(key);
        boolean incremented = false;
        if (prev != null) {
            prev.cancel(false);
        } else {
            checkAndIncrementTaskQuota(extId);
            incremented = true;
        }
        long safePeriod = Math.max(50L, periodMs);
        try {
            ScheduledFuture<?> future = getAsyncPool().scheduleAtFixedRate(new Runnable() {
                @Override
                public void run() {
                    if (stopped) {
                        return;
                    }
                    try {
                        task.run();
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                        ExtensionFaultSink sink = faultSink;
                        if (sink != null) {
                            sink.onExtensionException(extId, "async:" + taskId, t);
                        } else if (log != null) {
                            log.warn("Async task failed [" + extId + ":" + taskId + "]", t);
                        }
                    }
                }
            }, safePeriod, safePeriod, TimeUnit.MILLISECONDS);
            asyncTasks.put(key, future);
        } catch (RuntimeException e) {
            if (incremented) {
                decrementTaskQuota(extId);
            }
            throw e;
        }
    }

    public void cancelTask(String extId, String taskId) {
        String key = extId + ":" + taskId;
        ScheduledFuture<?> f = asyncTasks.remove(key);
        if (f != null) {
            f.cancel(false);
            decrementTaskQuota(extId);
        }
        if (sliceJobs.remove(key) != null) {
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
        if (stopped) {
            return;
        }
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

        // 2. Run cooperative tick-sliced jobs using round-robin cursor to prevent tail starvation
        long slicePhaseStartNs = System.nanoTime();
        int slicesRan = 0;
        if (!sliceJobs.isEmpty()) {
            reusableUsedPerExt.clear();
            List<Map.Entry<String, SliceEntry>> snapshot = new ArrayList<Map.Entry<String, SliceEntry>>(sliceJobs.entrySet());
            int totalJobs = snapshot.size();
            int startIdx = (totalJobs > 0) ? ((sliceCursor & 0x7FFFFFFF) % totalJobs) : 0;
            int visited = 0;

            for (int offset = 0; offset < totalJobs; offset++) {
                long elapsedGlobal = System.nanoTime() - tickStart;
                if (elapsedGlobal >= globalBudgetNs) {
                    break;
                }
                int idx = (startIdx + offset) % totalJobs;
                visited = offset + 1;
                Map.Entry<String, SliceEntry> entry = snapshot.get(idx);
                SliceEntry se = entry.getValue();
                Long prevUsed = reusableUsedPerExt.get(se.extId);
                long extUsed = prevUsed != null ? prevUsed.longValue() : 0L;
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
                reusableUsedPerExt.put(se.extId, Long.valueOf(totalExtNs));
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
            if (totalJobs > 0 && visited > 0) {
                sliceCursor = (startIdx + visited) % totalJobs;
            }
            reusableUsedPerExt.clear();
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
        PerfDiagnosticsProbe probe = perfProbe != null ? perfProbe : fallbackProbe;
        probe.recordExtExecution(extId, elapsedNs, overBudget);
    }

    public List<Map<String, Object>> buildExtMsptBill(ExtensionHost host, CoreConfig cfg) {
        PerfDiagnosticsProbe probe = perfProbe != null ? perfProbe : fallbackProbe;
        return probe.buildExtMsptBill(host, cfg != null ? cfg : config);
    }

    private void checkAndIncrementTaskQuota(String extId) {
        AtomicInteger counter = extTaskCounts.computeIfAbsent(extId, k -> new AtomicInteger(0));
        int limit = config.defaultExtMaxTasks;
        while (true) {
            int current = counter.get();
            if (current >= limit) {
                throw new IllegalStateException(
                    "Extension '" + extId + "' exceeded max scheduled tasks quota (" + limit + ")");
            }
            if (counter.compareAndSet(current, current + 1)) {
                return;
            }
        }
    }

    private void decrementTaskQuota(String extId) {
        AtomicInteger counter = extTaskCounts.get(extId);
        if (counter != null) {
            counter.updateAndGet(v -> Math.max(0, v - 1));
        }
    }
}
