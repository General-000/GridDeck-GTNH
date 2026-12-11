package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO grouping patterns by an {@code IInterfaceViewable} target block/machine.
 */
public final class AeInterfaceGroup {
    public String name;
    public String rawName;
    public int dim;
    public int x;
    public int y;
    public int z;
    public int rows;
    public int rowSize;
    public int priority;
    public List<AePatternInfo> patterns = new ArrayList<AePatternInfo>();
}
