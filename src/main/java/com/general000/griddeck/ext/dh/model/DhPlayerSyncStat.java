package com.general000.griddeck.ext.dh.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-player Distant Horizons LOD sync state reflected from {@code ServerPlayerStateManager}.
 */
public final class DhPlayerSyncStat {

    public String name;
    public String dimension;
    public boolean ready;
    public int transferQueueSize;
    public int bandwidthLimitKBps;
    public int renderDistance;

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name == null ? "" : name);
        m.put("dimension", dimension == null ? "" : dimension);
        m.put("ready", Boolean.valueOf(ready));
        m.put("transferQueueSize", Integer.valueOf(Math.max(0, transferQueueSize)));
        m.put("bandwidthLimitKBps", Integer.valueOf(Math.max(0, bandwidthLimitKBps)));
        m.put("renderDistance", Integer.valueOf(Math.max(0, renderDistance)));
        return m;
    }
}
