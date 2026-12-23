package com.general000.griddeck.ext.dh.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-dimension {@code DistantHorizons.sqlite} (and {@code -wal}/{@code -shm}) disk &amp; coverage diagnostics.
 */
public final class DhDimensionSqliteStat {

    public int dim;
    public boolean hasDimId;
    public String name;
    public String folder;
    public long sqliteBytes;
    public long walBytes;
    public long shmBytes;
    public long totalBytes;
    public boolean populated;
    public boolean jdbcInspected;
    public long fullDataRows = -1L;
    public long chunkHashRows = -1L;
    public int beaconCount;
    public long lastModifiedMs;

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("dim", Integer.valueOf(dim));
        m.put("hasDimId", Boolean.valueOf(hasDimId));
        m.put("name", name == null ? "" : name);
        m.put("folder", folder == null ? "" : folder);
        m.put("sqliteBytes", Long.valueOf(Math.max(0L, sqliteBytes)));
        m.put("walBytes", Long.valueOf(Math.max(0L, walBytes)));
        m.put("shmBytes", Long.valueOf(Math.max(0L, shmBytes)));
        m.put("totalBytes", Long.valueOf(Math.max(0L, totalBytes)));
        m.put("totalMb", Double.valueOf(Math.round((Math.max(0L, totalBytes) / (1024.0D * 1024.0D)) * 100.0D) / 100.0D));
        m.put("populated", Boolean.valueOf(populated));
        m.put("jdbcInspected", Boolean.valueOf(jdbcInspected));
        m.put("fullDataRows", fullDataRows >= 0L ? Long.valueOf(fullDataRows) : null);
        m.put("chunkHashRows", chunkHashRows >= 0L ? Long.valueOf(chunkHashRows) : null);
        m.put("beaconCount", Integer.valueOf(Math.max(0, beaconCount)));
        m.put("lastModifiedMs", Long.valueOf(Math.max(0L, lastModifiedMs)));
        return m;
    }
}
