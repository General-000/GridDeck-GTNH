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
}
