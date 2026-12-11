package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO for an AE2 crafting simulation result.
 */
public final class AeCraftSimResult {
    public String simId;
    public String bridgeId;
    public String targetKey;
    public String displayName;
    public String enName;
    public String iconKey;
    public String stackType;
    public String unit;
    public long amount;
    public long byteTotal;
    public boolean simulation;
    public boolean ignoreMissing;
    public boolean liteMode;
    public boolean canSubmit;
    public String error;
    public List<AeCpuInfo> compatibleCpus = new ArrayList<AeCpuInfo>();
    public List<AeCraftPlanItem> plan = new ArrayList<AeCraftPlanItem>();
}
