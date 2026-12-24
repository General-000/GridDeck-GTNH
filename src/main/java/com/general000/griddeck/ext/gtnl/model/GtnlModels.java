package com.general000.griddeck.ext.gtnl.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java data transfer objects for {@code ext.gtnl} (GTNotLeisure / ScienceNotLeisure).
 * Zero Minecraft, Forge, or third-party mod dependencies.
 */
public final class GtnlModels {

    private GtnlModels() {}

    /** Global wireless steam balance for a single team / player UUID. */
    public static final class SteamTeamBalance {
        public String teamId = "";
        public String teamName = "";
        public String steam = "0";
        public double ratePerSec = 0.0D;
        public String ratePerSecStr = "0";

        public SteamTeamBalance() {}

        public SteamTeamBalance(String teamId, String teamName, String steam) {
            this.teamId = teamId != null ? teamId : "";
            this.teamName = teamName != null ? teamName : "";
            this.steam = steam != null ? steam : "0";
        }
    }

    /** Single rolling-window sample for global wireless steam trend charts. */
    public static final class SteamHistoryPoint {
        public long ts;
        public String steam;
        public double ratePerSec;

        public SteamHistoryPoint() {
            this.steam = "0";
        }

        public SteamHistoryPoint(long ts, String steam, double ratePerSec) {
            this.ts = ts;
            this.steam = steam != null ? steam : "0";
            this.ratePerSec = ratePerSec;
        }
    }

    /** Raw main-thread snapshot of GTNL global wireless steam network balances. */
    public static final class SteamSnapshot {
        public boolean available;
        public String primaryTeamId = "";
        public String primaryTeamName = "";
        public String primarySteam = "0";
        public String totalSteam = "0";
        public List<SteamTeamBalance> teams = new ArrayList<SteamTeamBalance>();
    }

    /** Health &amp; capacity row for a single GTNL Wireless ME frequency / cluster. */
    public static final class WirelessMeFrequencyRow {
        public String freq = "";
        public String owner = "";
        public String groupName = "";
        public String clusterTitle = "";
        public int entrances;
        public int nodes;
        public int devices;
        public int online;
        public int missing;
        public boolean stable;
        public boolean paused;
    }

    /** Snapshot of GTNL global wireless ME network channels and clusters. */
    public static final class WirelessMeSnapshot {
        public static final int DEFAULT_ENTRANCE_LIMIT = 4096;

        public boolean available;
        public int entranceLimit = DEFAULT_ENTRANCE_LIMIT;
        public int totalEntrances;
        public int totalFrequencies;
        public int totalOnline;
        public int totalMissing;
        public int pausedCount;
        public List<WirelessMeFrequencyRow> frequencies = new ArrayList<WirelessMeFrequencyRow>();
    }

    /** Single multiblock / cover row reported by GTNL {@code EnergyMonitorCollector}. */
    public static final class EnergyMonitorRow {
        public String name = "";
        public String mode = "wireless";
        public long eut;
        public String eutStr = "0";
        public String stored = "0";
        public String capacity = "0";
        public boolean active;
        public int dim;
        public int x;
        public int y;
        public int z;
        public String status = "idle";
    }

    /** Snapshot collected from GTNL {@code EnergyMonitorCollector.collect(UUID)}. */
    public static final class EnergyMonitorSnapshot {
        public boolean available;
        public String owner = "";
        public String ownerUuid = "";
        public String wiredStored = "0";
        public String wiredCapacity = "0";
        public String wirelessStored = "0";
        public long totalWirelessEut;
        public String totalWirelessEutStr = "0";
        public long totalWiredEut;
        public String totalWiredEutStr = "0";
        public List<EnergyMonitorRow> rows = new ArrayList<EnergyMonitorRow>();
    }

    /** Single node inside the GTNL Stellar Iris team upgrade tree. */
    public static final class StellarUpgradeEntry {
        public String id = "";
        public String name = "";
        public int level;
        public int maxLevel;
        public String branch = "general";
        public boolean unlocked;

        public StellarUpgradeEntry() {}

        public StellarUpgradeEntry(String id, String name, int level, int maxLevel, String branch) {
            this.id = id != null ? id : "";
            this.name = (name != null && !name.isEmpty()) ? name : this.id;
            this.level = Math.max(0, level);
            this.maxLevel = Math.max(0, maxLevel);
            this.branch = (branch != null && !branch.isEmpty()) ? branch : "general";
            this.unlocked = this.level > 0;
        }
    }

    /** Aggregated per-branch progress summary for Stellar Iris. */
    public static final class StellarBranchSummary {
        public String branch = "";
        public int unlockedCount;
        public int totalCount;
        public int totalLevels;

        public StellarBranchSummary() {}

        public StellarBranchSummary(String branch) {
            this.branch = branch != null ? branch : "";
        }
    }

    /** Team Stellar Iris 5-branch upgrade tree snapshot. */
    public static final class StellarSnapshot {
        public boolean available;
        public String teamId = "";
        public String teamName = "";
        public long spendablePoints;
        public long lifetimePoints;
        public int tier;
        public int unlockedCount;
        public int totalUpgrades;
        public List<StellarBranchSummary> branches = new ArrayList<StellarBranchSummary>();
        public List<StellarUpgradeEntry> upgrades = new ArrayList<StellarUpgradeEntry>();
    }

    /** Result of toggling pause state on a GTNL Wireless ME cluster. */
    public static final class PauseActionResult {
        public boolean ok;
        public String code = "";
        public String message = "";
        public String frequency = "";
        public boolean paused;

        public static PauseActionResult ok(String frequency, boolean paused, String message) {
            PauseActionResult r = new PauseActionResult();
            r.ok = true;
            r.code = "ok";
            r.frequency = frequency != null ? frequency : "";
            r.paused = paused;
            r.message = message != null ? message : "";
            return r;
        }

        public static PauseActionResult error(String code, String frequency, boolean paused, String message) {
            PauseActionResult r = new PauseActionResult();
            r.ok = false;
            r.code = code != null ? code : "error";
            r.frequency = frequency != null ? frequency : "";
            r.paused = paused;
            r.message = message != null ? message : "";
            return r;
        }
    }
}
