package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO describing one entry in an RTS region's dynamic string palette (EndlessIDs safe).
 */
public final class RtsPaletteEntry {

    public static final int CAT_TERRAIN = 0;
    public static final int CAT_BUILDING = 1;
    public static final int CAT_MACHINE = 2;
    public static final int CAT_MULTIBLOCK = 3;
    public static final int CAT_PIPE = 4;
    public static final int CAT_AE = 5;
    public static final int CAT_FLUID = 6;
    public static final int CAT_NODE = 7;

    public int id;           // uint16: 1..65535 (0 reserved)
    public String key;       // e.g. "minecraft:stone@0" or "gt:mte:1001"
    public int category;
    public int flags;        // bit0 = translucent
    public int rgb;          // 0xRRGGBB
    public String displayName;
    public String enName;
    public String iconKey;
}
