package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO describing one resource line in an AE2 crafting simulation plan.
 */
public final class AeCraftPlanItem {
    public String key;
    public String displayName;
    public String enName;
    public String iconKey;
    public String stackType;
    public String unit;
    public long stored;
    public long toCraft;
    public long missing;
}
