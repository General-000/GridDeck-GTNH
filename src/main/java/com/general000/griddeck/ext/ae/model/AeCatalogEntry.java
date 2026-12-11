package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO for unified item/fluid catalog search (ME stock first + full game registry).
 */
public final class AeCatalogEntry {
    public String key;
    public String iconKey;
    public String displayName;
    public String enName;
    public String modId;
    public String regName;
    public int meta;
    public String stackType; // "item" | "fluid"
    public String unit;
    public long inStock;
}
