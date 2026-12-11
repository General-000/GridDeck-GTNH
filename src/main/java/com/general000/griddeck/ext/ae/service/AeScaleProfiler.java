package com.general000.griddeck.ext.ae.service;

import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;

/**
 * Classifies AE network workload strictly in top-down order:
 * {@code MEGA -> LARGE -> MEDIUM -> SMALL}.
 * {@code SMALL} requires BOTH {@code entries < 1500} AND {@code nodes < 150}.
 */
public final class AeScaleProfiler {

    public static final class Profile {
        public final ScaleLevel level;
        public final TierLevel recommendedTier;

        public Profile(ScaleLevel level, TierLevel recommendedTier) {
            this.level = level;
            this.recommendedTier = recommendedTier;
        }
    }

    private AeScaleProfiler() {}

    public static Profile classify(int storageEntries, int nodeCount) {
        if (storageEntries > 12000 || nodeCount > 1500) {
            return new Profile(ScaleLevel.MEGA, TierLevel.L1);
        }
        if (storageEntries > 5000 || nodeCount > 600) {
            return new Profile(ScaleLevel.LARGE, TierLevel.L2);
        }
        if (storageEntries >= 1500 || nodeCount >= 150) {
            return new Profile(ScaleLevel.MEDIUM, TierLevel.L2);
        }
        return new Profile(ScaleLevel.SMALL, TierLevel.L3);
    }
}
