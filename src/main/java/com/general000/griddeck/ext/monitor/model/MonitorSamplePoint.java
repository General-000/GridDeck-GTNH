package com.general000.griddeck.ext.monitor.model;

/**
 * Single timestamped telemetry sample stored in a binding's bounded ring buffer.
 */
public final class MonitorSamplePoint {

    public final long ts;
    public final double value;

    public MonitorSamplePoint(long ts, double value) {
        this.ts = ts;
        this.value = Double.isNaN(value) || Double.isInfinite(value) ? 0.0D : value;
    }
}
