package com.general000.griddeck.ext.gt.model;

/**
 * Single point in the 180-point rolling GT/AE power history ring buffer.
 */
public final class PowerHistoryPoint {

    public long ts;
    public long lscIn;
    public long lscOut;
    public double lscFillPct;
    public long wirelessDelta;
    public double aeUsage;

    public PowerHistoryPoint() {}

    public PowerHistoryPoint(long ts, long lscIn, long lscOut, double lscFillPct, long wirelessDelta, double aeUsage) {
        this.ts = ts;
        this.lscIn = lscIn;
        this.lscOut = lscOut;
        this.lscFillPct = lscFillPct;
        this.wirelessDelta = wirelessDelta;
        this.aeUsage = aeUsage;
    }
}
