package com.general000.griddeck.ext.gt.model;

import java.util.LinkedHashMap;
import java.util.Map;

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

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", id != null ? id : "");
        m.put("dim", Integer.valueOf(dim));
        m.put("x", Integer.valueOf(x));
        m.put("y", Integer.valueOf(y));
        m.put("z", Integer.valueOf(z));
        m.put("name", name != null ? name : "");
        m.put("owner", owner != null ? owner : "");
        m.put("iconKey", iconKey != null ? iconKey : "");
        m.put("active", Boolean.valueOf(active));
        m.put("allowedToWork", Boolean.valueOf(allowedToWork));
        m.put("structureValid", Boolean.valueOf(structureValid));
        m.put("storedEu", storedEu != null ? storedEu : "0");
        m.put("capacityEu", capacityEu != null ? capacityEu : "0");
        m.put("fillPct", Double.valueOf(fillPct));
        m.put("inputEuPerTick", Long.valueOf(inputEuPerTick));
        m.put("outputEuPerTick", Long.valueOf(outputEuPerTick));
        m.put("netEuPerTick", Long.valueOf(netEuPerTick));
        m.put("wirelessMode", Boolean.valueOf(wirelessMode));
        m.put("wirelessValue", wirelessValue != null ? wirelessValue : "0");
        return m;
    }
}
