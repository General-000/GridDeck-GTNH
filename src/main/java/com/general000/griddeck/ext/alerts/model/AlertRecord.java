package com.general000.griddeck.ext.alerts.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persistent alert history event record stored newest-first in {@code ctx.dataDir()/history.json}.
 */
public final class AlertRecord {

    public String id = "";
    public long ts = 0L;
    public String ruleId = "";
    public String ruleName = "";
    public String metric = "";
    public String severity = "warn";
    public String title = "";
    public String message = "";
    public double value = 0.0D;
    public double threshold = 0.0D;
    public boolean acknowledged = false;
    public String ackBy = "";
    public long ackAt = 0L;
    public List<String> channels = new ArrayList<String>();

    public AlertRecord() {}

    public AlertRecord copy() {
        AlertRecord c = new AlertRecord();
        c.id = this.id;
        c.ts = this.ts;
        c.ruleId = this.ruleId;
        c.ruleName = this.ruleName;
        c.metric = this.metric;
        c.severity = this.severity;
        c.title = this.title;
        c.message = this.message;
        c.value = this.value;
        c.threshold = this.threshold;
        c.acknowledged = this.acknowledged;
        c.ackBy = this.ackBy;
        c.ackAt = this.ackAt;
        c.channels = this.channels != null ? new ArrayList<String>(this.channels) : new ArrayList<String>();
        return c;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("ts", Long.valueOf(ts));
        m.put("ruleId", ruleId != null ? ruleId : "");
        m.put("ruleName", ruleName != null ? ruleName : "");
        m.put("metric", metric != null ? metric : "");
        m.put("severity", severity != null ? severity : "warn");
        m.put("title", title != null ? title : "");
        m.put("message", message != null ? message : "");
        m.put("value", Double.valueOf(value));
        m.put("threshold", Double.valueOf(threshold));
        m.put("acknowledged", Boolean.valueOf(acknowledged));
        m.put("ackBy", ackBy != null ? ackBy : "");
        m.put("ackAt", Long.valueOf(ackAt));
        m.put("channels", channels != null ? new ArrayList<String>(channels) : new ArrayList<String>());
        return m;
    }
}
