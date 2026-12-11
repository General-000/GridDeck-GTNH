package com.general000.griddeck.ext.ae.bridge.compat;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;

/**
 * Safe no-op fallback bridge used when AE2 is absent or API probe fails.
 */
public final class FallbackAeBridge implements AeBridge {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public Set<String> probedCapabilities() {
        return Collections.emptySet();
    }

    @Override
    public List<AeNetworkSummary> listNetworks() {
        return Collections.emptyList();
    }

    @Override
    public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry) {
        return null;
    }

    @Override
    public boolean renameNetwork(String bridgeId, String newName) {
        return false;
    }
}
