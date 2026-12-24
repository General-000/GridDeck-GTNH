package com.general000.griddeck.ext.ae.model;

/**
 * Pure DTO describing a single AE Network Hub anchor and its real-time status/scale.
 */
public final class AeNetworkSummary {
    public String bridgeId;
    public String name;
    public String owner = "";
    public int dim;
    public int x;
    public int y;
    public int z;
    public boolean active;
    public boolean powered;
    public double idlePower;
    public double avgPowerUsage;
    public double avgPowerInjection;
    public double storedPower;
    public double maxStoredPower;
    public int nodeCount;
    public int entryCount;
    public String scale;           // small | medium | large | mega
    public String recommendedTier; // L1 | L2 | L3
    public long updatedAt;
}
