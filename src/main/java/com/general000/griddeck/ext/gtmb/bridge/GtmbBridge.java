package com.general000.griddeck.ext.gtmb.bridge;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java boundary interface between {@code ext.gtmb} services and GT-Miao-Blueprint (GTMB) runtime state.
 * <p>
 * Strictly read-only for world structures: never triggers blind world placement from Web requests.
 */
public interface GtmbBridge {

    boolean isAvailable();

    /** Bridge health status: {@code ACTIVE | FALLBACK | FAILED | SKIPPED}. */
    String getHealthStatus();

    /** Detected Forge mod version string for {@code gtmb}. */
    String getDetectedVersion();

    /** Concise diagnostic summary for Admin Console bridge health table. */
    String getHealthDetail();

    /**
     * Captures a thread-safe pure-Java snapshot of live {@code HologramServerLibrary} state on the
     * Minecraft server main thread so off-main-thread library scanning never races live server maps.
     */
    default Map<String, Object> snapshotLiveLibraryOnMainThread() {
        return null;
    }

    /**
     * Scans the GTMB public blueprint library ({@code MiaoBlueprints/.gtmb-public-native-v2/} and live
     * {@code HologramServerLibrary} index), returning entries (including small Base64 PNG thumbnails),
     * aggregate library stats, and current bandwidth/quota configuration.
     *
     * @param query optional case-insensitive search query (may be null or empty)
     * @return structured response map
     */
    Map<String, Object> scanPublicLibrary(String query);

    /**
     * Scans the GTMB public blueprint library using a pre-captured main-thread live library snapshot.
     */
    default Map<String, Object> scanPublicLibraryWithSnapshot(String query, Map<String, Object> liveSnapshot) {
        return scanPublicLibrary(query);
    }

    /**
     * Loads full detail for a single public blueprint: metadata, frame dimensions, {@code layerYs},
     * aggregated BOM rows, and sampled voxel preview points (capped at {@code <= 4000} points).
     *
     * @param id blueprint identifier
     * @param layerY optional Y-layer slice selector (null for full 3D bounding preview)
     * @return structured detail map
     */
    Map<String, Object> loadBlueprintDetail(String id, Integer layerY);

    /**
     * Resolves uncached item/block display names on the Minecraft server main thread for BOM rows.
     */
    default Map<String, String> resolveLocalizedNamesOnMainThread(List<Map<String, Object>> bomRows) {
        return Collections.emptyMap();
    }

    /**
     * Queries live construction placement sessions, demolition jobs, AE2 crafting orders,
     * library transfer stats, and GTMB runtime metrics.
     * Must be called on the Minecraft server main thread when running inside a live server.
     *
     * @return structured jobs &amp; metrics map
     */
    Map<String, Object> queryJobsAndMetrics();

    /**
     * Queries pending crash-recovery journal receipts ({@code gtmbConstructionRecovery}) from online
     * players and world save disk storage. OP-only enforcement is performed by the service layer.
     *
     * @return structured recovery receipts map
     */
    Map<String, Object> queryRecoveryReceipts();

    /**
     * Updates server blueprint library bandwidth limits and per-player upload quota.
     * OP-only enforcement and audit logging are performed by the service layer.
     *
     * @param uploadKiB global upload rate limit in KiB/s (1..1024)
     * @param downloadKiB global download rate limit in KiB/s (1..1024)
     * @param quota maximum public uploads per player (1..1000)
     * @param actor authenticated OP username executing the change
     * @return structured update result map
     */
    Map<String, Object> updateLibraryConfig(int uploadKiB, int downloadKiB, int quota, String actor);
}
