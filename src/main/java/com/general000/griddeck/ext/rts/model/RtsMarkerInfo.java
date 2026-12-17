package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO for a persistent tactical marker or planning zone in the RTS sandbox,
 * shared with future {@code ext.vehicle} (VEH-1) extensions via {@code rts.marker.v1}.
 */
public final class RtsMarkerInfo {
    public String id;
    public String anchorId;  // optional associated anchor
    public String kind;      // "rally" | "alert" | "zone"
    public String name;
    public String color;     // hex e.g. "#22d3ee"
    public int dim;
    public int x;
    public int y;
    public int z;
    public int x2;           // for rectangular "zone"
    public int z2;           // for rectangular "zone"
    public int radius;       // for circular "rally"/"zone"
    public String owner;     // player name
    public String ownerExt;  // "rts" or host-verified callerExtId
    public long createdAt;
}
