package com.general000.griddeck.ext.gtsr.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java data transfer models for {@code ext.gtsr} (GT Steam Reborn Web HubTerminal,
 * Singularity Drilling Hub, Steam Mineral Logistics Cluster, and TCDS).
 */
public final class GtsrModels {

    private GtsrModels() {}

    /** Bound cache node belonging to a Steam or Water Hub Array ({@code MTEHubArrayBase}). */
    public static final class HubNodeEntry {
        public int idx;
        public String name = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        /** {@code "input"} or {@code "output"}. */
        public String mode = "input";
        public boolean out;
        public boolean modeLocked;
        /** Effective hub transfer rate (L/t). */
        public long rate;
        public int ratePct;
        public long maxRate;
        public long stored;
        /** Effective fluid capacity limit (L). */
        public long capacity;
        public long maxCap;
        public int capPct;
        public String fluid = "";
        public String type = "";
        public boolean auto;
    }

    /** Steam or Water Hub Array controller ({@code MTESteamHubArray} / {@code MTEWaterHubArray}). */
    public static final class HubArrayEntry {
        /** {@code "steam"} or {@code "water"}. */
        public String kind = "steam";
        public String name = "";
        public String owner = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        public long stored;
        public long capacity;
        public String fluidName = "";
        public boolean active;
        public boolean formed;
        public List<HubNodeEntry> boundNodes = new ArrayList<HubNodeEntry>();
    }

    /** Bound worker node belonging to a Singularity Drilling Hub ({@code MTESingularityDrillingHub}). */
    public static final class DrillNodeEntry {
        public int idx;
        public String name = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        /** Whether the node is allowed/enabled to run. */
        public boolean active;
        /** Whether the node is actively executing right now. */
        public boolean working;
        public boolean isMiner;
        public int tier;
    }

    /** Singularity Drilling Hub controller ({@code MTESingularityDrillingHub}). */
    public static final class DrillingHubEntry {
        public String name = "";
        public String owner = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        public int steamCost;
        public boolean steamInsufficient;
        public boolean superheated;
        public boolean active;
        public List<DrillNodeEntry> boundNodes = new ArrayList<DrillNodeEntry>();
    }

    /** Steam Mineral Logistics Cluster controller ({@code MTESteamMineralLogisticsCluster}). */
    public static final class LogisticsClusterEntry {
        public String name = "";
        public String owner = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        public boolean active;
        public boolean formed;
        public int heatPct;
        public int steamPerSec;
        public int lubePerSec;
        public boolean steamShortage;
        public boolean lubeShortage;
        /** Human-readable failing link name (e.g. {@code "ORE_WASH"}), or empty when healthy. */
        public String firstFailingLink = "";
        public int firstFailingLinkIndex;
        public double orePerSec;
        public int boostersActive;
        public int boostersFailed;
        public int segmentCount;
    }

    /** Thermo-Chemical Dense Steam Generator ({@code MTEThermoChemicalDenseSteamGenerator} / TCDS). */
    public static final class TcdsEntry {
        public String name = "";
        public String owner = "";
        public int dim;
        public int x;
        public int y;
        public int z;
        public boolean active;
        public double heat;
        public int maxHeat;
        public String heatCap = "";
        public int outputTier;
        public int flow;
        public double efficiency;
        public int outputEquivalent;
        public boolean superheated;
        public long steamBuffer;
    }

    /** Full world scan snapshot returned by {@link com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge#scanAll()}. */
    public static final class GtsrOverviewSnapshot {
        public boolean gtsrAvailable;
        public String detectedVersion = "not_loaded";
        public int scannedTileEntities;
        public boolean truncated;
        public List<HubArrayEntry> hubs = new ArrayList<HubArrayEntry>();
        public List<DrillingHubEntry> drills = new ArrayList<DrillingHubEntry>();
        public List<LogisticsClusterEntry> clusters = new ArrayList<LogisticsClusterEntry>();
        public List<TcdsEntry> tcds = new ArrayList<TcdsEntry>();
    }

    /** Outcome of a safe GTSR controller mutation. */
    public static final class GtsrActionResult {
        public final boolean ok;
        public final String code;
        public final String message;
        public final String detail;

        public GtsrActionResult(boolean ok, String code, String message, String detail) {
            this.ok = ok;
            this.code = code != null ? code : (ok ? "ok" : "error");
            this.message = message != null ? message : "";
            this.detail = detail != null ? detail : "";
        }

        public static GtsrActionResult ok(String message, String detail) {
            return new GtsrActionResult(true, "ok", message, detail);
        }

        public static GtsrActionResult error(String code, String message) {
            return new GtsrActionResult(false, code, message, "");
        }
    }
}
