package com.general000.griddeck.ext.addons.bridge;

import java.util.Map;

/**
 * Pure-Java boundary interface for ProgrammableHatches telemetry.
 */
public interface ProgHatchesGateway {

    boolean isModLoaded();

    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    Map<String, Object> scan();
}
