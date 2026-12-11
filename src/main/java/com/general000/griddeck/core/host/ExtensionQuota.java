package com.general000.griddeck.core.host;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks per-extension tick overrun streaks, watchdog violations, and outbound byte counters.
 */
public final class ExtensionQuota {

    public static final int DEGRADE_AFTER_CONSECUTIVE_OVERRUNS = 20;

    private final AtomicInteger consecutiveTickOverruns = new AtomicInteger(0);
    private final AtomicLong totalWatchdogAlerts = new AtomicLong(0L);
    private final AtomicLong totalTickOverruns = new AtomicLong(0L);
    private volatile double maxObservedSliceMs = 0.0D;

    /**
     * Records a tick budget overrun. Returns true when consecutive overruns reach the DEGRADED threshold.
     */
    public boolean recordTickOverrun(double elapsedMs) {
        if (elapsedMs > maxObservedSliceMs) {
            maxObservedSliceMs = elapsedMs;
        }
        totalTickOverruns.incrementAndGet();
        return consecutiveTickOverruns.incrementAndGet() >= DEGRADE_AFTER_CONSECUTIVE_OVERRUNS;
    }

    public void recordTickHealthy() {
        consecutiveTickOverruns.set(0);
    }

    public void recordWatchdogAlert(double elapsedMs) {
        if (elapsedMs > maxObservedSliceMs) {
            maxObservedSliceMs = elapsedMs;
        }
        totalWatchdogAlerts.incrementAndGet();
    }

    public void reset() {
        consecutiveTickOverruns.set(0);
        totalWatchdogAlerts.set(0L);
        totalTickOverruns.set(0L);
        maxObservedSliceMs = 0.0D;
    }

    public Map<String, Object> snapshot(int scheduledTasks) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheduledTasks", Integer.valueOf(scheduledTasks));
        m.put("consecutiveTickOverruns", Integer.valueOf(consecutiveTickOverruns.get()));
        m.put("totalTickOverruns", Long.valueOf(totalTickOverruns.get()));
        m.put("watchdogAlerts", Long.valueOf(totalWatchdogAlerts.get()));
        m.put("maxSliceMs", Double.valueOf(Math.round(maxObservedSliceMs * 100.0D) / 100.0D));
        return m;
    }
}
