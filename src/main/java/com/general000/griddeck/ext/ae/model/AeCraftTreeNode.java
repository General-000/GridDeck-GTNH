package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO for a node in a recursive crafting dependency tree (depth-limited & cycle-guarded).
 */
public final class AeCraftTreeNode {
    public String key;
    public String displayName;
    public String enName;
    public String iconKey;
    public String stackType;
    public String unit;
    public long required;
    public long stored;
    public long missing;
    public boolean craftable;
    public boolean cycle;
    public boolean depthTruncated;
    public List<AeCraftTreeNode> children = new ArrayList<AeCraftTreeNode>();
}
