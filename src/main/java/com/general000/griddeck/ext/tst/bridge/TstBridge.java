package com.general000.griddeck.ext.tst.bridge;

import com.general000.griddeck.ext.tst.model.TstBridgeSnapshot;

/**
 * Bridge contract isolating all reflection against Twist Space Technology ({@code TwistSpaceTechnology}).
 */
public interface TstBridge {

    boolean isDysonAvailable();

    boolean isComputationAvailable();

    /** Returns {@code ACTIVE}, {@code FALLBACK}, or {@code FAILED}. */
    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    /**
     * Reads TST's in-memory {@code WorldSavedData} maps without loading any chunks.
     */
    TstBridgeSnapshot readSnapshot();
}
