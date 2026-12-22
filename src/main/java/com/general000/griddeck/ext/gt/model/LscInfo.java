package com.general000.griddeck.ext.gt.model;

/**
 * Snapshot of a loaded KekzTech/GT5U Lapotronic Supercapacitor (LSC) controller.
 * Large EU quantities are stored as decimal strings to avoid 64-bit overflow on endgame capacitors.
 */
public final class LscInfo {

    public String id;
    public int dim;
    public int x;
    public int y;
    public int z;
    public String name;
    public String owner;
    public String iconKey;
    public boolean active;
    public boolean allowedToWork;
    public boolean structureValid;
    public String storedEu = "0";
    public String capacityEu = "0";
    public double fillPct;
    public long inputEuPerTick;
    public long outputEuPerTick;
    public long netEuPerTick;
    public boolean wirelessMode;
    public String wirelessValue = "0";
}
