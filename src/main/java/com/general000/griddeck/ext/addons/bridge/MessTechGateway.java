package com.general000.griddeck.ext.addons.bridge;

import java.util.Map;

/**
 * Pure-Java boundary interface for MessTech MTReactor telemetry &amp; emergency stop.
 */
public interface MessTechGateway {

    boolean isModLoaded();

    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    Map<String, Object> scanReactors();

    Map<String, Object> emergencyStopReactor(int dim, int x, int y, int z, String callerUser, boolean isOp);
}
