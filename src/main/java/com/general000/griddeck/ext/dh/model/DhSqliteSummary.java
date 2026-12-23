package com.general000.griddeck.ext.dh.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregated multi-dimension SQLite disk usage, coverage row counts, and beacon locations.
 */
public final class DhSqliteSummary {

    public long scannedAtMs;
    public long scanDurationMs;
    public boolean worldDirFound;
    public boolean jdbcAvailable;
    public boolean jdbcTimeBudgetReached;
    public long totalBytes;
    public int dimensionCount;
    public int populatedCount;
    public long totalFullDataRows;
    public long totalChunkHashRows;
    public final List<DhDimensionSqliteStat> dimensions = new ArrayList<DhDimensionSqliteStat>();
    public final List<DhBeaconCoord> beacons = new ArrayList<DhBeaconCoord>();

    public Map<String, Object> toMap(boolean cached, long cacheTtlMs) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.TRUE);
        m.put("scannedAt", Long.valueOf(scannedAtMs));
        m.put("cached", Boolean.valueOf(cached));
        m.put("cacheTtlMs", Long.valueOf(cacheTtlMs));
        m.put("scanDurationMs", Long.valueOf(Math.max(0L, scanDurationMs)));
        m.put("worldDirFound", Boolean.valueOf(worldDirFound));
        m.put("jdbcAvailable", Boolean.valueOf(jdbcAvailable));
        m.put("jdbcTimeBudgetReached", Boolean.valueOf(jdbcTimeBudgetReached));
        m.put("totalBytes", Long.valueOf(Math.max(0L, totalBytes)));
        double totalGb = Math.max(0L, totalBytes) / (1024.0D * 1024.0D * 1024.0D);
        m.put("totalGb", Double.valueOf(Math.round(totalGb * 1000.0D) / 1000.0D));
        m.put("dimensionCount", Integer.valueOf(dimensionCount));
        m.put("populatedCount", Integer.valueOf(populatedCount));
        m.put("totalFullDataRows", Long.valueOf(Math.max(0L, totalFullDataRows)));
        m.put("totalChunkHashRows", Long.valueOf(Math.max(0L, totalChunkHashRows)));
        m.put("totalBeaconCount", Integer.valueOf(beacons.size()));

        List<Map<String, Object>> dimRows = new ArrayList<Map<String, Object>>(dimensions.size());
        for (int i = 0; i < dimensions.size(); i++) {
            dimRows.add(dimensions.get(i).toMap());
        }
        m.put("dimensions", dimRows);

        List<Map<String, Object>> beaconRows = new ArrayList<Map<String, Object>>(beacons.size());
        for (int i = 0; i < beacons.size(); i++) {
            beaconRows.add(beacons.get(i).toMap());
        }
        m.put("beacons", beaconRows);
        return m;
    }
}
