package com.general000.griddeck.ext.dh.bridge;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.general000.griddeck.ext.dh.model.DhBeaconCoord;
import com.general000.griddeck.ext.dh.model.DhCommandResult;
import com.general000.griddeck.ext.dh.model.DhDimensionSqliteStat;
import com.general000.griddeck.ext.dh.model.DhOverviewSnapshot;

/**
 * Pure-Java bridge contract decoupling {@code ext.dh} services from Minecraft, Forge,
 * Distant Horizons reflection, and {@code dh_sqlite.JDBC}.
 */
public interface DhBridge {

    boolean isDhAvailable();

    /** Bridge health status: {@code ACTIVE | FALLBACK | FAILED | SKIPPED}. */
    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    /** Captures live Distant Horizons runtime telemetry (thread pools, queues, pregen, online player sync). */
    DhOverviewSnapshot captureOverview();

    /** Resolves the active world save directory containing {@code data/DistantHorizons.sqlite} and {@code DIM*} folders. */
    File resolveWorldDir();

    /** Resolves {@code config/DistantHorizons.toml}. */
    File resolveConfigFile();

    /** Returns live Forge dimension name if loaded, or {@code null} to fall back to static GTNH table. */
    String resolveDimensionName(int dim);

    /**
     * Snapshots all loaded Forge dimension ID -> display name mappings on the Minecraft main thread
     * so async SQLite directory walks never call {@code DimensionManager} off the server thread.
     */
    default Map<Integer, String> snapshotDimensionNames() {
        return Collections.emptyMap();
    }

    /** Returns {@code true} when {@code dh_sqlite.JDBC} is loadable via reflection. */
    boolean isJdbcDriverAvailable();

    /**
     * Inspects a single {@code DistantHorizons.sqlite} file strictly read-only ({@code open_mode=1} /
     * {@code PRAGMA query_only=ON}), populating row counts and up to {@code maxBeacons} beacon beams
     * while honoring {@code deadlineNs}.
     *
     * @return {@code true} if JDBC inspection ran successfully on this file
     */
    boolean inspectSqliteReadOnly(File sqliteFile, int dim, String dimName, DhDimensionSqliteStat stat,
        List<DhBeaconCoord> beaconOut, int maxBeacons, long deadlineNs);

    /** Executes a pre-validated {@code dh ...} command on the Minecraft server main thread. */
    DhCommandResult executeServerCommand(String operator, String commandWithoutSlash);
}
