package com.general000.griddeck.ext.ae.bridge;

import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;

/**
 * Pure-DTO bridge facade isolating all AE2 API calls inside {@code ext/ae/bridge/}.
 */
public interface AeBridge {

    boolean isAvailable();

    Set<String> probedCapabilities();

    List<AeNetworkSummary> listNetworks();

    AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry);

    boolean renameNetwork(String bridgeId, String newName);
}
