package com.general000.griddeck.ext.ae.model;

/**
 * Single rolling telemetry point for 30-minute AE power & entry count history.
 */
public final class AeMetricsPoint {
    public long ts;
    public double avgPowerUsage;
    public double storedPower;
    public int entryCount;

    public AeMetricsPoint() {}

    public AeMetricsPoint(long ts, double avgPowerUsage, double storedPower, int entryCount) {
        this.ts = ts;
        this.avgPowerUsage = avgPowerUsage;
        this.storedPower = storedPower;
        this.entryCount = entryCount;
    }
}
