package com.general000.griddeck.ext.faulttest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;

/**
 * Fault-injection test extension compiled ONLY when {@code -PenableFaultTest} is passed to Gradle.
 * Used to verify V4 (circuit breaker TRIPPED isolation) and V5 (watchdog >50ms & tick quota DEGRADED).
 */
public final class FaultTestExtension implements GridDeckExtension {

    @Override
    public String id() {
        return "faulttest";
    }

    @Override
    public String displayName() {
        return "Fault Injection Harness";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public void onEnable(final GridDeckContext ctx) {
        ctx.registerHandler("throw_once", (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("OP required to trigger fault injection");
            }
            throw new RuntimeException("Deliberate fault injection exception");
        });

        ctx.registerHandler("hog_slice", (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("OP required to trigger quota overrun");
            }
            final int[] remaining = new int[] { 25 };
            ctx.scheduleTickSliced("hog_job", budgetNanos -> {
                long until = System.nanoTime() + 3_000_000L; // 3ms > 1ms default ext quota
                while (System.nanoTime() < until) {
                    // busy wait to trigger tick quota overrun
                }
                remaining[0]--;
                return remaining[0] > 0;
            });
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("scheduled", Boolean.TRUE);
            return m;
        });

        ctx.registerHandler("slow_watchdog", (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("OP required");
            }
            ctx.runOnMainThread(() -> {
                Thread.sleep(65L); // >50ms watchdog threshold
                return "done";
            }).get();
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("watchdogTriggered", Boolean.TRUE);
            return m;
        });
    }

    @Override
    public void onDisable() {}

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        return Collections.singleton("ext.faulttest.inject");
    }
}
