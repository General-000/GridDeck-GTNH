package com.general000.griddeck.ext.gtsr.bridge;

import com.general000.griddeck.ext.gtsr.model.GtsrModels;

/**
 * Pure-Java boundary between {@code ext.gtsr} services and the Minecraft/GTSR reflection bridge.
 * Enables deterministic unit testing with mock bridges while keeping all Minecraft/Forge/reflection
 * logic strictly caged inside {@link GtsrReflectBridge}.
 */
public interface GtsrWorldBridge {

    boolean isGtsrAvailable();

    /** Returns {@code ACTIVE}, {@code FALLBACK}, {@code FAILED}, or {@code SKIPPED}. */
    String getHealthStatus();

    String getDetectedVersion();

    String getHealthDetail();

    /** Scans loaded tile entities across all loaded dimensions without force-loading any chunk. */
    GtsrModels.GtsrOverviewSnapshot scanAll();

    /**
     * Executes a safe hub-array bound-node action ({@code rename}, {@code set_mode}, {@code set_rate},
     * {@code set_capacity}, {@code set_auto}) on the server main thread after verifying ownership.
     * Teleport and recycle are never supported.
     */
    GtsrModels.GtsrActionResult performHubAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, String name, Boolean outputMode, Long rate, Long capacity, Boolean auto,
        String callerUser, boolean isOp);

    /**
     * Executes a safe singularity-drilling-hub bound-node action ({@code toggle}, {@code rename})
     * on the server main thread after verifying ownership. Recycle and teleport are never supported.
     */
    GtsrModels.GtsrActionResult performDrillAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, Boolean active, String name,
        String callerUser, boolean isOp);

    /**
     * Updates the flow setpoint of a Thermo-Chemical Dense Steam Generator ({@code setFlow(int)})
     * on the server main thread after verifying ownership.
     */
    GtsrModels.GtsrActionResult setTcdsFlow(int dim, int x, int y, int z, int flow,
        String callerUser, boolean isOp);
}
