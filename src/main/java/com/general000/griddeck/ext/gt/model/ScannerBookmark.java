package com.general000.griddeck.ext.gt.model;

/**
 * Persistent bookmark scanned via {@code griddeck:link_scanner} or added manually via Web UI.
 */
public final class ScannerBookmark {

    public String id;
    public String label;
    /** Category: {@code lsc}, {@code gt_machine}, {@code ae_node}, {@code other}. */
    public String category;
    public int dim;
    public int x;
    public int y;
    public int z;
    public String blockName;
    public String iconKey;
    public String owner;
    public long createdAt;
    public long updatedAt;

    public ScannerBookmark copy() {
        ScannerBookmark c = new ScannerBookmark();
        c.id = this.id;
        c.label = this.label;
        c.category = this.category;
        c.dim = this.dim;
        c.x = this.x;
        c.y = this.y;
        c.z = this.z;
        c.blockName = this.blockName;
        c.iconKey = this.iconKey;
        c.owner = this.owner;
        c.createdAt = this.createdAt;
        c.updatedAt = this.updatedAt;
        return c;
    }
}
