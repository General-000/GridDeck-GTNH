package com.general000.griddeck.ext.ae.bridge.compat;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeCraftSimResult;
import com.general000.griddeck.ext.ae.model.AeInterfaceGroup;

/**
 * Safe fallback crafting bridge used when AE2 is absent or API probing fails.
 */
public final class FallbackAeCraftBridge implements AeCraftBridge {

    @Override
    public boolean isAvailable() {
        return false;
    }

    @Override
    public Set<String> probedCapabilities() {
        return Collections.emptySet();
    }

    @Override
    public String findFirstBridgeWithPatternOnMainThread(String key) {
        return null;
    }

    @Override
    public StartedSimulation beginSimulationOnMainThread(String bridgeId, String key, long amount,
        boolean ignoreMissing, boolean liteMode, AssetRegistry assets) {
        throw new IllegalStateException("AE2 合成桥接不可用");
    }

    @Override
    public AeCraftSimResult inspectSimulationOnMainThread(String bridgeId, String targetKey, long amount,
        boolean ignoreMissing, boolean liteMode, StartedSimulation started, Object jobHandle, AssetRegistry assets) {
        AeCraftSimResult r = new AeCraftSimResult();
        r.error = "AE2 合成桥接不可用";
        return r;
    }

    @Override
    public SubmitOutcome submitJobOnMainThread(String bridgeId, Object jobHandle, int cpuIndex, String playerName) {
        return new SubmitOutcome(false, "", "AE2 合成桥接不可用");
    }

    @Override
    public List<AeCpuInfo> listCpusOnMainThread(String bridgeId, AssetRegistry assets) {
        return Collections.emptyList();
    }

    @Override
    public boolean cancelCpuOnMainThread(String bridgeId, int cpuIndex) {
        return false;
    }

    @Override
    public boolean toggleSuspendCpuOnMainThread(String bridgeId, int cpuIndex) {
        return false;
    }

    @Override
    public List<AeInterfaceGroup> listInterfacesOnMainThread(String bridgeId, AssetRegistry assets) {
        return Collections.emptyList();
    }

    @Override
    public CraftTreeResult buildCraftTreeOnMainThread(String bridgeId, String key, long amount, int maxDepth,
        AssetRegistry assets) {
        return new CraftTreeResult(null, false);
    }
}
