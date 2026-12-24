package com.general000.griddeck.ext.ae.bridge;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;

/**
 * Pure-DTO bridge facade isolating all AE2 API calls inside {@code ext/ae/bridge/}.
 */
public interface AeBridge {

    final class StackQueryResult {
        public final boolean found;
        public final long count;
        public final boolean craftable;
        public final String stackType;
        public final String displayName;

        public StackQueryResult(boolean found, long count, boolean craftable, String stackType, String displayName) {
            this.found = found;
            this.count = Math.max(0L, count);
            this.craftable = craftable;
            this.stackType = stackType != null ? stackType : "item";
            this.displayName = displayName != null ? displayName : "";
        }
    }

    boolean isAvailable();

    Set<String> probedCapabilities();

    List<AeNetworkSummary> listNetworks();

    AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry);

    boolean renameNetwork(String bridgeId, String newName);

    /**
     * Lightweight main-thread lookup of one or more stack keys directly against AE2 {@code IMEMonitor}
     * without scanning terminals or allocating full storage snapshots.
     *
     * @return map of {@code requestedKey -> StackQueryResult}, or {@code null} if this bridge implementation
     *         does not support direct lookup (caller falls back to cached snapshot).
     */
    default Map<String, StackQueryResult> queryStacksOnMainThread(String bridgeId, Collection<String> keys) {
        return null;
    }
}
