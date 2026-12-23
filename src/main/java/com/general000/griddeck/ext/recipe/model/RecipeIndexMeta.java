package com.general000.griddeck.ext.recipe.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Persisted metadata for the server-side chunked recipe library ({@code chunks/meta.json}).
 * Pure Java POJO with zero Minecraft/Forge/GregTech dependencies.
 */
public final class RecipeIndexMeta {

    public static final class CategorySummary {
        public String id;
        public String label;
        public String enLabel;
        public boolean core;
        public int count;

        public CategorySummary() {}

        public CategorySummary(String id, String label, int count) {
            this.id = id;
            this.label = label;
            this.count = count;
        }

        public CategorySummary(String id, String label, String enLabel, boolean core, int count) {
            this.id = id;
            this.label = label;
            this.enLabel = enLabel;
            this.core = core;
            this.count = count;
        }
    }

    public boolean available;
    public boolean gtAvailable;

    /** One of {@code "empty"}, {@code "building"}, or {@code "ready"}. */
    public String status = "empty";

    public long revision;
    public int totalRecipes;
    public int chunkCount;
    public int chunkSize = 400;
    public long diskBytes;
    public long builtAt;
    public boolean truncated;
    public String lastError = "";
    public List<CategorySummary> categories = new ArrayList<CategorySummary>();

    public RecipeIndexMeta() {}

    public RecipeIndexMeta copy() {
        RecipeIndexMeta c = new RecipeIndexMeta();
        c.available = this.available;
        c.gtAvailable = this.gtAvailable;
        c.status = this.status;
        c.revision = this.revision;
        c.totalRecipes = this.totalRecipes;
        c.chunkCount = this.chunkCount;
        c.chunkSize = this.chunkSize;
        c.diskBytes = this.diskBytes;
        c.builtAt = this.builtAt;
        c.truncated = this.truncated;
        c.lastError = this.lastError != null ? this.lastError : "";
        if (this.categories != null) {
            c.categories = new ArrayList<CategorySummary>(this.categories.size());
            for (int i = 0; i < this.categories.size(); i++) {
                CategorySummary s = this.categories.get(i);
                if (s != null) {
                    c.categories.add(new CategorySummary(s.id, s.label, s.enLabel, s.core, s.count));
                }
            }
        }
        return c;
    }
}
