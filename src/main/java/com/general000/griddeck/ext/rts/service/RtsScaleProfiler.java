package com.general000.griddeck.ext.rts.service;

import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;

/**
 * Hysteresis-stabilized scale profiler for {@code ext.rts} reporting aggregate sanitized metrics
 * under target {@code "rts:active"} (never exposing private node coordinates or usernames).
 */
public final class RtsScaleProfiler {

    public static final class ProfileResult {
        public final ScaleLevel level;
        public final TierLevel recommendedTier;

        public ProfileResult(ScaleLevel level, TierLevel recommendedTier) {
            this.level = level;
            this.recommendedTier = recommendedTier;
        }
    }

    private ScaleLevel lastLevel = ScaleLevel.SMALL;

    public synchronized ProfileResult evaluate(int loadedChunks, int totalVoxels, int totalMachines) {
        ScaleLevel raw = classifyRaw(loadedChunks, totalVoxels, totalMachines);
        if (raw.ordinal() >= lastLevel.ordinal()) {
            lastLevel = raw;
        } else {
            // Apply ~20% downward hysteresis to avoid tier thrashing
            ScaleLevel down = classifyWithHysteresis(loadedChunks, totalVoxels, totalMachines);
            if (down.ordinal() < lastLevel.ordinal()) {
                lastLevel = down;
            }
        }
        TierLevel rec;
        switch (lastLevel) {
            case MEGA:
                rec = TierLevel.L1;
                break;
            case LARGE:
                rec = TierLevel.L2;
                break;
            default:
                rec = TierLevel.L3;
                break;
        }
        return new ProfileResult(lastLevel, rec);
    }

    private static ScaleLevel classifyRaw(int chunks, int voxels, int machines) {
        if (chunks >= 49 || voxels >= 120_000 || machines >= 500) {
            return ScaleLevel.MEGA;
        }
        if (chunks >= 25 || voxels >= 50_000 || machines >= 180) {
            return ScaleLevel.LARGE;
        }
        if (chunks >= 9 || voxels >= 15_000 || machines >= 40) {
            return ScaleLevel.MEDIUM;
        }
        return ScaleLevel.SMALL;
    }

    private static ScaleLevel classifyWithHysteresis(int chunks, int voxels, int machines) {
        if (chunks >= 40 || voxels >= 96_000 || machines >= 400) {
            return ScaleLevel.MEGA;
        }
        if (chunks >= 20 || voxels >= 40_000 || machines >= 140) {
            return ScaleLevel.LARGE;
        }
        if (chunks >= 7 || voxels >= 12_000 || machines >= 30) {
            return ScaleLevel.MEDIUM;
        }
        return ScaleLevel.SMALL;
    }
}
