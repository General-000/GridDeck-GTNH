package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO representing a live entity inside RTS anchor bounds,
 * encoded using integer anchor origin + relative float32 offsets for full precision at far coordinates.
 */
public final class RtsEntityMarker {
    public static final int KIND_PLAYER = 0;
    public static final int KIND_MOB = 1;
    public static final int KIND_ANIMAL = 2;
    public static final int KIND_ITEM = 3;
    public static final int KIND_OTHER = 4;

    public int id;
    public int kind;
    public String name;
    public double worldX;
    public double worldY;
    public double worldZ;
    public float yaw;
}
