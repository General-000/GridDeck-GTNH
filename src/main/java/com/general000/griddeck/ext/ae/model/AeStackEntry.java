package com.general000.griddeck.ext.ae.model;

import java.util.Objects;

/**
 * Unified pure Java DTO representing an AE2 stored or craftable stack (Item, Fluid, Essentia, etc.).
 */
public final class AeStackEntry {

    public String key;
    public String stackType;
    public String unit;
    public String displayName;
    public String enName;
    public String modId;
    public String regName;
    public int meta;
    public long count;
    public boolean craftable;
    public double flowPerSec;
    public String iconKey;

    public int contentHash() {
        return Objects.hash(key, stackType, displayName, Long.valueOf(count), Boolean.valueOf(craftable),
            Integer.valueOf((int) Math.round(flowPerSec * 10.0D)));
    }

    public AeStackEntry copyWithFlow(double flow) {
        AeStackEntry c = new AeStackEntry();
        c.key = this.key;
        c.stackType = this.stackType;
        c.unit = this.unit;
        c.displayName = this.displayName;
        c.enName = this.enName;
        c.modId = this.modId;
        c.regName = this.regName;
        c.meta = this.meta;
        c.count = this.count;
        c.craftable = this.craftable;
        c.flowPerSec = flow;
        c.iconKey = this.iconKey;
        return c;
    }
}
