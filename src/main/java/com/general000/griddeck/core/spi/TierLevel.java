package com.general000.griddeck.core.spi;

/**
 * Built-in display and bandwidth load tiers governed by Core.
 */
public enum TierLevel {
    L1(1),
    L2(2),
    L3(3),
    CUSTOM(3);

    private final int rank;

    TierLevel(int rank) {
        this.rank = rank;
    }

    public int rank() {
        return rank;
    }

    public static TierLevel parseOrDefault(String raw, TierLevel fallback) {
        if (raw == null) {
            return fallback;
        }
        String up = raw.trim().toUpperCase();
        for (TierLevel t : values()) {
            if (t.name().equals(up)) {
                return t;
            }
        }
        return fallback;
    }
}
