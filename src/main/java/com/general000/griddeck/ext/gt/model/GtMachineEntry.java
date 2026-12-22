package com.general000.griddeck.ext.gt.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Snapshot of a loaded GregTech singleblock or multiblock machine (excluding pipes and hatches).
 */
public final class GtMachineEntry {

    public String id;
    public int dim;
    public int x;
    public int y;
    public int z;
    public int metaTileId;
    public String name;
    public String enName;
    public String iconKey;
    public String owner = "";
    public boolean multiblock;
    public boolean lsc;
    public boolean batteryBuffer;

    /** Normalized status: {@code active}, {@code idle}, {@code issue}, {@code disabled}. */
    public String status = "idle";
    public boolean active;
    public boolean allowedToWork = true;
    public boolean hasIssue;
    public boolean structureValid = true;

    public int progress;
    public int maxProgress;
    public int progressPct;

    public long eut;
    public long storedEu;
    public long euCapacity;

    public boolean wasShutdown;
    public String shutDownReason = "";
    public String recipeMessage = "";

    public int repairStatus;
    public int idealStatus;
    public int errorDisplayId;
    public boolean hasMaintenanceChecks;

    /** Six GT5U maintenance tool checks ({@code true} = OK, {@code false} = needs repair). */
    public Map<String, Boolean> maintenance = new LinkedHashMap<String, Boolean>();
    public List<String> missingMaintenance = new ArrayList<String>();

    public List<GtStackSummary> inputItems = new ArrayList<GtStackSummary>();
    public List<GtStackSummary> outputItems = new ArrayList<GtStackSummary>();
    public List<GtStackSummary> inputFluids = new ArrayList<GtStackSummary>();
    public List<GtStackSummary> outputFluids = new ArrayList<GtStackSummary>();
}
