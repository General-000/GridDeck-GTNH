package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO representing one AE2 crafting CPU cluster.
 */
public final class AeCpuInfo {
    public int index;
    public String name;
    public boolean busy;
    public boolean suspended;
    public boolean fits;
    public long storageBytes;
    public long usedBytes;
    public int coProcessors;
    public String outputName;
    public String outputEnName;
    public String outputKey;
    public String outputIconKey;
    public String outputStackType;
    public String outputUnit;
    public long outputAmount;
    public long remaining;
    public long startCount;
    public double elapsedSec;
    public String sourcePlayer;
}
