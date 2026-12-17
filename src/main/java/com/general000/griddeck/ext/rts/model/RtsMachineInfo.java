package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO representing a GT5U machine/multiblock/hatch/pipe or AE device detected in RTS range.
 * Large EU values are serialized as decimal strings to avoid JS IEEE-754 precision loss above 2^53 - 1.
 */
public final class RtsMachineInfo {
    public int x;
    public int y;
    public int z;
    public String kind;            // "multiblock" | "machine" | "hatch" | "pipe" | "ae"
    public int metaTileId;         // GT5U MetaTileID (-1 for non-GT)
    public String displayName;
    public String enName;
    public String iconKey;
    public String facing;          // "NORTH" | "SOUTH" | "EAST" | "WEST" | "UP" | "DOWN" | "UNKNOWN"
    public int color = -1;         // GT colorization 0..15 or -1 uncolored
    public String status;          // "running" | "idle" | "warning" | "error" | "disabled" | "pipe"
    public int statusCode;         // 0=idle, 1=running, 2=warning, 3=error, 4=disabled, 5=pipe
    public int progress;
    public int maxProgress;
    public int progressPct;
    public String storedEU = "0";
    public String euCapacity = "0";
    public String eut = "0";       // Supports both mEUt (int) and MTEExtendedPowerMultiBlockBase.lEUt (long)
    public boolean multiblock;
    public boolean structureValid; // MTEMultiBlockBase.mMachine
    public int repairStatus;
    public int idealStatus;
    public int errorDisplayId;
    public String recipeMessage;
    public String shutDownReason;
    public boolean wasShutdown;
    public String ownerName;

    // RTS-2 diagnostic & tool control state
    public boolean muffled;
    public boolean privateAccess;
    public boolean supportsBatch;
    public boolean batchMode;
    public boolean supportsModeSwitch;
    public int machineMode;
    public String voidingMode;
    public boolean hasMaintenanceChecks;
    public java.util.List<String> maintMissing = new java.util.ArrayList<String>(); // wrench|screwdriver|soft_mallet|hard_hammer|soldering|crowbar
}
