package com.general000.griddeck.ext.gt.bridge;

import java.io.File;

import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtBlockInspectResult;
import com.general000.griddeck.ext.gt.model.GtMachineScanResult;
import com.general000.griddeck.ext.gt.model.GtPowerScanResult;

/**
 * Pure-Java boundary interface between {@code ext.gt} services and Minecraft/GT5U runtime state.
 * All methods touching world state must be invoked on the Minecraft server main thread.
 */
public interface GtWorldBridge {

    boolean isGtAvailable();

    default String getHealthStatus() {
        return isGtAvailable() ? "ACTIVE" : "FAILED";
    }

    default String getDetectedVersion() {
        return Gt5uApiProbe.detectGregTechModVersion();
    }

    default String getHealthDetail() {
        return isGtAvailable() ? "GT5U bridge active" : "GT5U bridge unavailable";
    }

    /**
     * Scans loaded worlds for LSC controllers, GT Battery Buffers, and queries GT5U Wireless EU.
     *
     * @param requestedOwner explicit owner filter (may be null/empty)
     * @param callerUser authenticated web caller username (may be null/empty)
     * @return power scan result without triggering implicit chunk loading
     */
    GtPowerScanResult scanPower(String requestedOwner, String callerUser);

    /**
     * Scans loaded worlds for GT singleblock &amp; multiblock machines (excluding pipes &amp; hatches).
     */
    GtMachineScanResult scanMachines();

    /**
     * Enables or disables working state of a loaded GT machine at {@code (dim, x, y, z)}.
     * Never implicitly loads chunks; verifies owner/OP authorization.
     */
    GtActionResult toggleMachine(int dim, int x, int y, int z, boolean enabled, String actor, boolean isOp);

    /**
     * Inspects a single block coordinate if its chunk is already loaded; never triggers chunk loading.
     */
    GtBlockInspectResult inspectBlock(int dim, int x, int y, int z);

    /**
     * Safely teleports an online player within the same dimension to {@code (x + 0.5, y + 1.0, z + 0.5)}.
     * Caller must already have enforced OP permission before invoking.
     */
    GtActionResult teleportPlayer(String playerName, int dim, int x, int y, int z);

    /**
     * Returns the current world save {@code data/} directory if a world is loaded, or {@code null} otherwise.
     */
    File getWorldSaveDataDir();
}
