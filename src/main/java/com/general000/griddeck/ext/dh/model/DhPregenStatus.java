package com.general000.griddeck.ext.dh.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Distant Horizons pre-generator status reflected from {@code DhServerWorld#getPregenManager()}.
 */
public final class DhPregenStatus {

    public boolean running;
    public String statusString = "Idle";
    public String runningDetail = "";

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("running", Boolean.valueOf(running));
        m.put("statusString", statusString == null ? "" : statusString);
        m.put("runningDetail", runningDetail == null ? "" : runningDetail);
        return m;
    }
}
