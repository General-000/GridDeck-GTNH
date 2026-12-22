package com.general000.griddeck.ext.ae.bridge.compat;

import java.util.Collections;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeTopologyBridge;
import com.general000.griddeck.ext.ae.model.AeTopologySnapshot;

/**
 * Safe fallback topology bridge when AE2 is absent or API probing fails.
 */
public final class FallbackAeTopologyBridge implements AeTopologyBridge {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public Set<String> probedCapabilities() {
        return Collections.emptySet();
    }

    @Override
    public AeTopologySnapshot.RawTopologyData readRawTopologyOnMainThread(String bridgeId, AssetRegistry assets) {
        return null;
    }
}
