package com.general000.griddeck.ext.ae.bridge;

import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeTopologySnapshot;

/**
 * Pure-Java facade for AE2 Network Topology inspection.
 * Implementations are strictly caged inside {@code ext/ae/bridge/}.
 */
public interface AeTopologyBridge {

    boolean isAvailable();

    Set<String> probedCapabilities();

    AeTopologySnapshot.RawTopologyData readRawTopologyOnMainThread(String bridgeId, AssetRegistry assets);
}
