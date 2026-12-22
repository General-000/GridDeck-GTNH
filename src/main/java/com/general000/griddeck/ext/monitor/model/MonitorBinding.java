package com.general000.griddeck.ext.monitor.model;

/**
 * Persistent Web telemetry monitor slot binding stored in {@code ctx.dataDir()/bindings.json}.
 * Pure Java POJO with zero in-world blocks or mod dependencies.
 */
public final class MonitorBinding {

    public String id = "";
    public String name = "";
    public String sourceType = "ae_item";
    public String bridgeId = "";
    public String targetKey = "";
    public String chartType = "line";
    public String unit = "";
    public double targetValue = 0.0D;
    public String owner = "";
    public long updatedAt = 0L;

    public MonitorBinding() {}

    public MonitorBinding copy() {
        MonitorBinding c = new MonitorBinding();
        c.id = this.id;
        c.name = this.name;
        c.sourceType = this.sourceType;
        c.bridgeId = this.bridgeId;
        c.targetKey = this.targetKey;
        c.chartType = this.chartType;
        c.unit = this.unit;
        c.targetValue = this.targetValue;
        c.owner = this.owner;
        c.updatedAt = this.updatedAt;
        return c;
    }
}
