package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO returned by {@code ext.ae.workbench.craft}.
 */
public final class AeWorkbenchCraftResult {
    public boolean ok;
    public int craftedBatches;
    public long totalProduced;
    public AePatternInfo.StackRef output;
    public List<AePatternInfo.StackRef> returnedContainers = new ArrayList<AePatternInfo.StackRef>();
    public String message;
}
