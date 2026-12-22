package com.general000.griddeck.ext.alerts.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Persistent multi-source alert rule persisted in {@code ctx.dataDir()/rules.json}.
 * Pure Java POJO with zero Minecraft or third-party mod dependencies.
 */
public final class AlertRule {

    public String id = "";
    public String name = "";
    public String metric = "";
    public String operator = "lt";
    public double threshold = 0.0D;
    public String severity = "warn";
    public int cooldownSec = 180;
    public boolean enabled = true;
    public long lastTriggeredAt = 0L;
    public int triggerCount = 0;

    public AlertRule() {}

    public AlertRule(String id, String name, String metric, String operator, double threshold,
        String severity, int cooldownSec, boolean enabled) {
        this.id = id != null ? id : "";
        this.name = name != null ? name : "";
        this.metric = metric != null ? metric : "";
        this.operator = operator != null ? operator : "lt";
        this.threshold = threshold;
        this.severity = severity != null ? severity : "warn";
        this.cooldownSec = cooldownSec;
        this.enabled = enabled;
    }

    public AlertRule copy() {
        AlertRule c = new AlertRule();
        c.id = this.id;
        c.name = this.name;
        c.metric = this.metric;
        c.operator = this.operator;
        c.threshold = this.threshold;
        c.severity = this.severity;
        c.cooldownSec = this.cooldownSec;
        c.enabled = this.enabled;
        c.lastTriggeredAt = this.lastTriggeredAt;
        c.triggerCount = this.triggerCount;
        return c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("name", name != null ? name : "");
        m.put("metric", metric != null ? metric : "");
        m.put("operator", operator != null ? operator : "lt");
        m.put("threshold", Double.valueOf(threshold));
        m.put("severity", severity != null ? severity : "warn");
        m.put("cooldownSec", Integer.valueOf(cooldownSec));
        m.put("enabled", Boolean.valueOf(enabled));
        m.put("lastTriggeredAt", Long.valueOf(lastTriggeredAt));
        m.put("triggerCount", Integer.valueOf(triggerCount));
        return m;
    }
}
