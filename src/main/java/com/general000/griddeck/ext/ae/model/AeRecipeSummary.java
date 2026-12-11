package com.general000.griddeck.ext.ae.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO representing one indexed crafting table recipe for Web NEI '+' autofill.
 */
public final class AeRecipeSummary {
    public int recipeId;
    public AePatternInfo.StackRef output;
    public List<AeWorkbenchSlot> grid = new ArrayList<AeWorkbenchSlot>();
    public boolean shapeless;
    public boolean craftableInMe;
}
