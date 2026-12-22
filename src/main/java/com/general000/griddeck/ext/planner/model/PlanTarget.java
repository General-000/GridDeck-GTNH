package com.general000.griddeck.ext.planner.model;

/**
 * Target item or fluid requirement belonging to a {@link PlanEntry}.
 * Pure Java POJO serialized to {@code plans.json}.
 */
public final class PlanTarget {

    public String id = "";
    public String key = "";
    public String name = "";
    public String iconKey = "";
    public long targetAmount = 1L;
    public boolean fluid = false;

    public PlanTarget() {}

    public PlanTarget(String id, String key, String name, long targetAmount, boolean fluid) {
        this(id, key, name, "", targetAmount, fluid);
    }

    public PlanTarget(String id, String key, String name, String iconKey, long targetAmount, boolean fluid) {
        this.id = id != null ? id : "";
        this.key = key != null ? key : "";
        this.name = name != null ? name : "";
        this.iconKey = iconKey != null ? iconKey : "";
        this.targetAmount = targetAmount > 0L ? targetAmount : 1L;
        this.fluid = fluid;
    }

    public PlanTarget copy() {
        return new PlanTarget(this.id, this.key, this.name, this.iconKey, this.targetAmount, this.fluid);
    }
}
