package com.general000.griddeck.ext.rts.model;

/**
 * Pure-Java DTO describing an RTS anchor (either a fixed {@code BlockRtsNode} or an external mobile anchor
 * registered via {@code rts.anchor.v1}).
 */
public final class RtsAnchorInfo {
    public String anchorId;          // "fixed:<uuid12>" or "mobile:<callerExtId>:<id>"
    public String kind;              // "fixed" | "mobile"
    public String ownerExt;          // "rts" or host-verified callerExtId
    public String ownerPlayer;       // Player who placed fixed node (optional)
    public String name;
    public int tier;                 // 1 (r=16) | 2 (r=32) | 3 (r=64); 0 for mobile
    public int radius;               // Effective clamped horizontal cylinder radius
    public int dim;
    public int x;
    public int y;
    public int z;
    public boolean hasChunkLoader;
    public boolean virtual;          // True for serverOnlyMode coordinate anchors (no physical BlockRtsNode)
    public boolean loaded;           // True if center chunk TE is currently loaded (always true for active mobile)
    public boolean active;
    public int loadedChunks;
    public int forcedChunks;
    public int unloadedChunks;
    public int voxelCount;
    public int machineCount;
    public int faultCount;
    public long generation;
    public long updatedAt;
    public java.util.List<String> modules = new java.util.ArrayList<String>(); // e.g. ["mallet", "tool", "aelink"]
}
