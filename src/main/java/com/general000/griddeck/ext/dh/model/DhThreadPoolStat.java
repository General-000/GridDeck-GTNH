package com.general000.griddeck.ext.dh.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot metrics for a single Distant Horizons {@code ThreadPoolUtil} executor.
 */
public final class DhThreadPoolStat {

    public String id;
    public String name;
    public boolean available;
    public int activeThreads;
    public int poolSize;
    public int maxPoolSize;
    public int queueSize;
    public long completedTasks;
    public double avgRunTimeMs = -1.0D;
    public boolean shutdown;

    public DhThreadPoolStat() {}

    public DhThreadPoolStat(String id, String name) {
        this.id = id;
        this.name = name;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id == null ? "" : id);
        m.put("name", name == null ? "" : name);
        m.put("available", Boolean.valueOf(available));
        m.put("activeThreads", Integer.valueOf(Math.max(0, activeThreads)));
        m.put("poolSize", Integer.valueOf(Math.max(0, poolSize)));
        m.put("maxPoolSize", Integer.valueOf(Math.max(0, maxPoolSize)));
        m.put("queueSize", Integer.valueOf(Math.max(0, queueSize)));
        m.put("completedTasks", Long.valueOf(Math.max(0L, completedTasks)));
        if (avgRunTimeMs >= 0.0D && !Double.isNaN(avgRunTimeMs) && !Double.isInfinite(avgRunTimeMs)) {
            m.put("avgRunTimeMs", Double.valueOf(Math.round(avgRunTimeMs * 100.0D) / 100.0D));
        } else {
            m.put("avgRunTimeMs", null);
        }
        m.put("shutdown", Boolean.valueOf(shutdown));
        return m;
    }
}
