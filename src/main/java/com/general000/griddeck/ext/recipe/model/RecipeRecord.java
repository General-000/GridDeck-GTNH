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

    /** Original English category label for bilingual search and fallback. */
    public String catEnLabel;

    /** Alias of {@link #catLabel} for frontend IndexedDB normalizer compatibility. */
    public String categoryName;

    /** EU/t power requirement (0 for vanilla crafting/smelting). */
    public long eut;

    /** GT5U amperage requirement (default 1). */
    public int amps = 1;

    /** Recipe duration in game ticks (200 for vanilla smelting, 0 for crafting). */
    public int durationTicks;

    /** GT5U {@code mSpecialValue} (e.g. EBF coil heat in K, cleanroom flag, fusion startup EU). */
    public int special;

    /** Non-zero special value mirror for frontend IndexedDB normalizer compatibility. */
    public Integer specialValue;

    /** Crafting grid width (e.g. 2 or 3 for shaped crafting, 0 otherwise). */
    public int gridWidth;

    /** Crafting grid height (e.g. 2 or 3 for shaped crafting, 0 otherwise). */
    public int gridHeight;

    /** {@code true} for shapeless crafting recipes. */
    public boolean shapeless;

    public List<RecipeStackRef> inputs = new ArrayList<RecipeStackRef>();

    public List<RecipeStackRef> outputs = new ArrayList<RecipeStackRef>();

    public RecipeRecord() {}

    public RecipeRecord copy() {
        RecipeRecord c = new RecipeRecord();
        c.id = this.id;
        c.cat = this.cat;
        c.category = this.category;
        c.catLabel = this.catLabel;
        c.catEnLabel = this.catEnLabel;
        c.categoryName = this.categoryName;
        c.eut = this.eut;
        c.amps = this.amps > 0 ? this.amps : 1;
        c.durationTicks = this.durationTicks;
        c.special = this.special;
        c.specialValue = this.specialValue;
        c.gridWidth = this.gridWidth;
        c.gridHeight = this.gridHeight;
        c.shapeless = this.shapeless;
        if (this.inputs != null) {
            c.inputs = new ArrayList<RecipeStackRef>(this.inputs.size());
            for (int i = 0; i < this.inputs.size(); i++) {
                RecipeStackRef s = this.inputs.get(i);
                if (s != null) {
                    c.inputs.add(s.copy());
                }
            }
        }
        if (this.outputs != null) {
            c.outputs = new ArrayList<RecipeStackRef>(this.outputs.size());
            for (int i = 0; i < this.outputs.size(); i++) {
                RecipeStackRef s = this.outputs.get(i);
                if (s != null) {
                    c.outputs.add(s.copy());
                }
            }
        }
        return c;
    }
}
