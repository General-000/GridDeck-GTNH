package com.general000.griddeck.ext.recipe.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Normalized vanilla/GT5U recipe record stored in chunked JSON files and synced to browser IndexedDB.
 * Pure Java POJO with zero Minecraft/Forge/GregTech dependencies.
 */
public final class RecipeRecord {

    /** Deterministic unique recipe identifier (e.g. {@code gt.recipe.assembler:42}). */
    public String id;

    /** Category identifier (e.g. {@code gt.recipe.assembler}, {@code minecraft.crafting}, {@code minecraft.smelting}). */
    public String cat;

    /** Alias of {@link #cat} for frontend IndexedDB normalizer compatibility. */
    public String category;

    /** Human-readable category display label. */
    public String catLabel;

    /** Alias of {@link #catLabel} for frontend IndexedDB normalizer compatibility. */
    public String categoryName;

    /** EU/t power requirement (0 for vanilla crafting/smelting). */
    public long eut;

    /** Recipe duration in game ticks (200 for vanilla smelting, 0 for crafting). */
    public int durationTicks;

    /** GT5U {@code mSpecialValue} (e.g. EBF coil heat in K, cleanroom flag, fusion startup EU). */
    public int special;

    /** Non-zero special value mirror for frontend IndexedDB normalizer compatibility. */
    public Integer specialValue;

    public List<RecipeStackRef> inputs = new ArrayList<RecipeStackRef>();

    public List<RecipeStackRef> outputs = new ArrayList<RecipeStackRef>();

    public RecipeRecord() {}
}
