package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO grouping patterns by an {@code IInterfaceViewable} target block/machine.
 */
public final class AeInterfaceGroup {
    public String interfaceId;
    public String name;
    public String rawName;
    public int dim;
    public int x;
    public int y;
    public int z;
    public int side = -1; // ForgeDirection ordinal for PartInterface, -1 for full block
    public int rows;
    public int rowSize;
    public int priority;
    public int freeSlots;
    public List<AePatternInfo> patterns = new ArrayList<AePatternInfo>();
}
