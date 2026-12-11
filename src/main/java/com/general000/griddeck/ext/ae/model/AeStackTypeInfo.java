package com.general000.griddeck.ext.ae.model;

/**
 * Pure DTO describing an AE2 stack type (e.g., item, fluid, essentia).
 */
public final class AeStackTypeInfo {
    public String id;
    public String displayName;
    public String unit;

    public AeStackTypeInfo() {}

    public AeStackTypeInfo(String id, String displayName, String unit) {
        this.id = id;
        this.displayName = displayName;
        this.unit = unit == null ? "" : unit;
    }
}
