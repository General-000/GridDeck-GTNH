package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO representing one slot (0..8) in the 3x3 Web Crafting Terminal or recipe preview.
 */
public final class AeWorkbenchSlot {
    public int slot;
    public String key;
    public String displayName;
    public String enName;
    public String iconKey;
    public long count = 1L;
    public long availableInMe;
}
