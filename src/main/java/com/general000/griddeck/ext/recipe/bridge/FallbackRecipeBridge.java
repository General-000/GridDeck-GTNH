package com.general000.griddeck.ext.recipe.bridge;

import java.util.Collections;

import com.general000.griddeck.ext.recipe.model.RecipeRecord;

/**
 * Safe no-op fallback bridge used when Minecraft/Forge recipe registries are unavailable.
 */
public final class FallbackRecipeBridge implements RecipeCollectorBridge {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public boolean isGtAvailable() {
        return false;
    }

    @Override
    public CollectionResult collect(int maxRecipes) {
        return new CollectionResult(Collections.<RecipeRecord>emptyList(), false, false, 0);
    }
}
