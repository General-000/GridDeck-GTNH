package com.general000.griddeck.ext.gtnl.bridge;

import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.PauseActionResult;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeSnapshot;

/**
 * Isolated bridge interface encapsulating all Minecraft/Forge and pure-reflection GTNL calls.
 * All concrete implementations must reside strictly under {@code ext/gtnl/bridge/}.
 */
public interface GtnlBridge {

    boolean isSteamAvailable();

    boolean isWirelessMeAvailable();

    boolean isEnergyMonitorAvailable();

    boolean isStellarAvailable();

    default boolean isAnyAvailable() {
        return isSteamAvailable()
            || isWirelessMeAvailable()
            || isEnergyMonitorAvailable()
            || isStellarAvailable();
    }

    /** Bridge health status for Core diagnostics: ACTIVE | FALLBACK | FAILED | SKIPPED. */
    String getHealthStatus();

    /** Detected Forge mod version of {@code sciencenotleisure}, or {@code not_loaded}. */
    String getDetectedVersion();

    /** Human-readable reflection probe diagnostics string. */
    String getHealthDetail();

    /** Reads global wireless steam balances (must run on Minecraft server main thread). */
    SteamSnapshot readSteamBalances(String requestedOwner);

    /** Reads global wireless ME frequencies, channels, and cluster statistics (main thread). */
    WirelessMeSnapshot readWirelessMe();

    /** Toggles pause state on a wireless ME cluster (main thread). */
    PauseActionResult setWirelessMePaused(String frequency, boolean paused);

    /** Collects GTNL EnergyMonitorCollector telemetry for a team/player (main thread). */
    EnergyMonitorSnapshot readEnergyMonitor(String requestedOwner);

    /** Reads team Stellar Iris upgrade tree snapshot (main thread). */
    StellarSnapshot readStellar(String requestedOwner);
}
