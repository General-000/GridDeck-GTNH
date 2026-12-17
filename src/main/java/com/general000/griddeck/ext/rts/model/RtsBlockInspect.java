package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO returned by {@code ext.rts.inspect.block} when inspecting one integer coordinate inside bounds.
 */
public final class RtsBlockInspect {
    public int dim;
    public int x;
    public int y;
    public int z;
    public String regName;
    public int meta;
    public String displayName;
    public String enName;
    public String iconKey;
    public String category;
    public int rgb;
    public boolean air;
    public RtsMachineInfo machine; // nullable
}
