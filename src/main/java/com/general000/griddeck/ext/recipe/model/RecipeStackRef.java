package com.general000.griddeck.ext.recipe.model;

/**
 * Compact, JSON-serializable reference to an item or fluid stack in a recipe.
 * Pure Java POJO with zero Minecraft/Forge/GregTech dependencies.
 */
public final class RecipeStackRef {

    /** Canonical stack key: {@code item:mod:name@meta} or {@code fluid:name}. */
    public String key;

    /** Icon cache lookup key matching Core's {@code AssetCacheService} fallback syntax. */
    public String iconKey;

    /** Resolved display name (client-synced localized name when cached, otherwise server display name). */
    public String name;

    /** Original English display name for bilingual search and tooltip fallback. */
    public String enName;

    /** Raw Minecraft/GT unlocalized name (e.g. {@code item.ingotIron}, {@code gt.metaitem.01.11305}, {@code fluid.phosphoricacid}). */
    public String unlocName;

    /** Item registry name ({@code mod:name}) or Forge fluid registry name ({@code name}). */
    public String regName;

    /** Item metadata (0 for fluids or normalized wildcard damage). */
    public int meta;

    /** Stack count (items) or volume in mB (fluids); 0 denotes non-consumed GT circuit/mold/catalyst. */
    public int amount;

    /** {@code true} for fluid stacks, {@code false} for item stacks. */
    public boolean fluid;

    /** Explicit stack type string ({@code "fluid"} or {@code "item"}) for frontend IndexedDB normalizers. */
    public String stackType;

    /** 0..8 slot index for 3x3 Crafting Table grid; -1 for non-grid recipes. */
    public int slot = -1;

    /** Output chance in basis points (10000 = 100%, 5000 = 50%, 250 = 2.5% from GT5U {@code mChances[i]}). */
    public int chance = 10000;

    /** {@code true} for GT integrated circuits or non-consumed molds/lenses/catalysts ({@code amount == 0}). */
    public boolean catalyst;

    public RecipeStackRef() {}

    public RecipeStackRef(String key, String iconKey, String name, String regName, int meta, int amount, boolean fluid) {
        this.key = key;
        this.iconKey = iconKey;
        this.name = name;
        this.regName = regName;
        this.meta = meta;
        this.amount = amount;
        this.fluid = fluid;
        this.stackType = fluid ? "fluid" : "item";
    }

    public RecipeStackRef copy() {
        RecipeStackRef c = new RecipeStackRef();
        c.key = this.key;
        c.iconKey = this.iconKey;
        c.name = this.name;
        c.enName = this.enName;
        c.unlocName = this.unlocName;
        c.regName = this.regName;
        c.meta = this.meta;
        c.amount = this.amount;
        c.fluid = this.fluid;
        c.stackType = this.stackType;
        c.slot = this.slot;
        c.chance = this.chance > 0 ? this.chance : 10000;
        c.catalyst = this.catalyst;
        return c;
    }
}
