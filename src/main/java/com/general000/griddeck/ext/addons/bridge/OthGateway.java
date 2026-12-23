package com.general000.griddeck.ext.addons.bridge;

import java.util.Map;

/**
 * Pure-Java boundary interface for 123Technology (OTH) entanglement points &amp; Void Nexus Matrix telemetry.
 */
public interface OthGateway {

    boolean isModLoaded();

    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    Map<String, Object> scan();
}
