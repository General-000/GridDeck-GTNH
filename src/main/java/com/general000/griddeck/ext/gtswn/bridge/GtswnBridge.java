package com.general000.griddeck.ext.gtswn.bridge;

import java.util.List;
import java.util.Map;

/**
 * Pure-Java boundary interface between {@code ext.gtswn} services and the GTSWN 2.1.x runtime.
 * <p>
 * All methods touching Minecraft world state or GTSWN registries must be invoked on the
 * Minecraft server main thread via {@code GridDeckContext.runOnMainThread(...)}.
 */
public interface GtswnBridge {

    /** Returns {@code true} when at least one core GTSWN reflection target is active. */
    boolean isAvailable();

    /** Returns bridge health status: {@code ACTIVE}, {@code FALLBACK}, or {@code FAILED}. */
    String getHealthStatus();

    /** Returns detected GTSWN Forge mod version string (or {@code "not_loaded"} / {@code "unknown"}). */
    String getDetectedVersion();

    /** Returns human-readable probe detail string for diagnostics reporting. */
    String getHealthDetail();

    /**
     * Reads wireless EU &amp; AE monitor snapshot, history sparkline samples, average EU/t,
     * and optional monitoring profiles from {@code GtswnApi.getMonitorApi()} and
     * {@code gtswn_monitor_profiles}.
     *
     * @param requestedOwner explicit player/owner filter (may be null)
     * @param requestedUuid explicit network UUID string (may be null)
     * @param callerUser authenticated GridDeck caller username (may be null)
     * @param historyLimit maximum number of sparkline history samples to retrieve
     * @return clean JSON-serializable map (never null)
     */
    Map<String, Object> readMonitorSnapshot(
        String requestedOwner,
        String requestedUuid,
        String callerUser,
        int historyLimit);

    /**
     * Reads bound factory machines from GTSWN Device Information Terminal (DIT) storage
     * ({@code gtswn_device_terminal_data} / {@code gtswn_device_registry}).
     *
     * @param maxScan hard upper bound on reflected entries to inspect
     * @return list of normalized machine maps (never null)
     */
    List<Map<String, Object>> readDeviceLedger(int maxScan);

    /**
     * Reads ME Quantumization state from {@code gtswn_quantum_controllers},
     * {@code gtswn_quantum_incorporation}, {@code gtswn_quantum_security}, and
     * {@code QuantumNetworkData.assemble(dim, x, y, z)}.
     *
     * @return map containing {@code controllers}, {@code incorporations}, {@code securityCount},
     *         and {@code safetyEnabled} (never null)
     */
    Map<String, Object> readQuantumState();

    /**
     * Reads wireless cover nodes from {@code WirelessNodeRegistry} ({@code gtswn_wireless_nodes}).
     *
     * @param sampleLimit maximum number of individual node entries to include in the sample list
     * @return map containing counts and sampled node list (never null)
     */
    Map<String, Object> readWirelessNodes(int sampleLimit);

    /** Returns whether GTSWN quantum safety protection is currently enabled. */
    boolean isQuantumSafetyEnabled();

    /**
     * Sets GTSWN quantum safety protection state via GTSWN command or reflected registry/config.
     * Caller must have already verified OP authorization.
     *
     * @param enabled target safety state
     * @param actor OP username initiating the change
     * @return result map containing {@code ok}, {@code enabled}, {@code previousEnabled},
     *         {@code method}, and {@code message}
     */
    Map<String, Object> setQuantumSafety(boolean enabled, String actor);
}
