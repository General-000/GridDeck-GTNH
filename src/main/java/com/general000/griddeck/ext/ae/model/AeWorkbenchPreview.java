package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO returned by {@code ext.ae.workbench.preview} (Model A: read-only preview, never locks items).
 */
public final class AeWorkbenchPreview {
    public boolean valid;
    public AePatternInfo.StackRef output;
    public long maxCraftable;
    public List<AePatternInfo.StackRef> containersReturned = new ArrayList<AePatternInfo.StackRef>();
    public List<AeWorkbenchSlot> resolvedSlots = new ArrayList<AeWorkbenchSlot>();
    public String error;
}
