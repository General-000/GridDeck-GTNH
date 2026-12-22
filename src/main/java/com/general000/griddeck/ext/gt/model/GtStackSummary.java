package com.general000.griddeck.ext.gt.model;

/**
 * Compact item or fluid stack summary exposed on GT machine IO lists.
 */
public final class GtStackSummary {

    public String name;
    public long amount;
    public boolean fluid;

    public GtStackSummary() {}

    public GtStackSummary(String name, long amount, boolean fluid) {
        this.name = name;
        this.amount = amount;
        this.fluid = fluid;
    }
}
