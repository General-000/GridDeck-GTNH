package com.general000.griddeck.ext.recipe.bridge;

import java.util.Collections;
import java.util.List;

import com.general000.griddeck.ext.recipe.model.RecipeRecord;

/**
 * Isolation bridge interface for collecting normalized vanilla and GregTech 5U recipes.
 * Pure Java contract so {@code ext/recipe/service/} stays 100% decoupled from Minecraft/Forge/GT.
 */
public interface RecipeCollectorBridge {

    int DEFAULT_MAX_RECIPES = 120_000;

    final class CollectionResult {
        public final List<RecipeRecord> recipes;
        public final boolean gtAvailable;
        public final boolean truncated;
        public final int skippedCount;

        public CollectionResult(List<RecipeRecord> recipes, boolean gtAvailable, boolean truncated, int skippedCount) {
            this.recipes = recipes != null ? recipes : Collections.<RecipeRecord>emptyList();
            this.gtAvailable = gtAvailable;
            this.truncated = truncated;
            this.skippedCount = Math.max(0, skippedCount);
        }
    }

    /** Returns {@code true} if the underlying recipe registries can be queried. */
    boolean isAvailable();

    /** Returns {@code true} if vanilla GTNH 2.9.0 GT5U {@code RecipeMap} reflection succeeded. */
    boolean isGtAvailable();

    /** Returns detected GregTech/MC version string for bridge health reporting. */
    default String getDetectedVersion() {
        return isGtAvailable() ? "gt5u" : (isAvailable() ? "mc1.7.10" : "unavailable");
    }

    /**
     * Collects up to {@code maxRecipes} normalized recipe records.
     * Intended to be called on the server main thread via {@code ctx.runOnMainThread(...)}.
     */
    CollectionResult collect(int maxRecipes);
}
