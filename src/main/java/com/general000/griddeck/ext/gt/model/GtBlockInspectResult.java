package com.general000.griddeck.ext.gt.model;

/**
 * Result of inspecting a block coordinate without triggering implicit chunk loading.
 */
public final class GtBlockInspectResult {

    public boolean loaded;
    public int dim;
    public int x;
    public int y;
    public int z;
    public String displayName = "";
    public String blockId = "";
    /** Auto-classified category: {@code lsc}, {@code gt_machine}, {@code ae_node}, {@code other}. */
    public String category = "other";
    public boolean active;
    public String owner = "";
    public String iconKey = "";

    public static GtBlockInspectResult unloaded(int dim, int x, int y, int z) {
        GtBlockInspectResult r = new GtBlockInspectResult();
        r.loaded = false;
        r.dim = dim;
        r.x = x;
        r.y = y;
        r.z = z;
        r.displayName = "未加载区块 (" + x + ", " + y + ", " + z + ")";
        r.category = "other";
        return r;
    }
}
