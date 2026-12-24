package com.general000.griddeck.ext.ae.bridge;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeCraftSimResult;
import com.general000.griddeck.ext.ae.model.AeCraftTreeNode;
import com.general000.griddeck.ext.ae.model.AeInterfaceGroup;

/**
 * Pure-Java facade for AE2 crafting simulation, job submission, CPU control, ME Interface patterns,
 * and crafting tree inspection. Implementations are caged strictly inside {@code ext/ae/bridge/}.
 */
public interface AeCraftBridge {

    final class StartedSimulation {
        public final CompletableFuture<Object> completedJobHandle;
        public final Future<?> cancellableFuture;
        public final String displayName;
        public final String enName;
        public final String iconKey;
        public final String stackType;
        public final String unit;

        public StartedSimulation(CompletableFuture<Object> completedJobHandle, Future<?> cancellableFuture,
            String displayName, String enName, String iconKey, String stackType, String unit) {
            this.completedJobHandle = completedJobHandle;
            this.cancellableFuture = cancellableFuture;
            this.displayName = displayName;
            this.enName = enName;
            this.iconKey = iconKey;
            this.stackType = stackType;
            this.unit = unit;
        }
    }

    final class SubmitOutcome {
        public final boolean submitted;
        public final String cpuName;
        public final String message;

        public SubmitOutcome(boolean submitted, String cpuName, String message) {
            this.submitted = submitted;
            this.cpuName = cpuName;
            this.message = message;
        }
    }

    final class CraftTreeResult {
        public final AeCraftTreeNode root;
        public final boolean truncated;

        public CraftTreeResult(AeCraftTreeNode root, boolean truncated) {
            this.root = root;
            this.truncated = truncated;
        }
    }

    boolean isAvailable();

    Set<String> probedCapabilities();

    String findFirstBridgeWithPatternOnMainThread(String key);

    /**
     * Returns all active bridgeIds containing a crafting pattern for {@code key} so callers
     * can filter by actor ACL before simulating/submitting.
     */
    default List<String> findBridgesWithPatternOnMainThread(String key) {
        String first = findFirstBridgeWithPatternOnMainThread(key);
        return (first != null && !first.isEmpty())
            ? java.util.Collections.singletonList(first)
            : java.util.Collections.<String>emptyList();
    }

    StartedSimulation beginSimulationOnMainThread(String bridgeId, String key, long amount, boolean ignoreMissing,
        boolean liteMode, AssetRegistry assets);

    AeCraftSimResult inspectSimulationOnMainThread(String bridgeId, String targetKey, long amount,
        boolean ignoreMissing, boolean liteMode, StartedSimulation started, Object jobHandle, AssetRegistry assets);

    SubmitOutcome submitJobOnMainThread(String bridgeId, Object jobHandle, int cpuIndex, String playerName);

    List<AeCpuInfo> listCpusOnMainThread(String bridgeId, AssetRegistry assets);

    boolean cancelCpuOnMainThread(String bridgeId, int cpuIndex);

    boolean toggleSuspendCpuOnMainThread(String bridgeId, int cpuIndex);

    List<AeInterfaceGroup> listInterfacesOnMainThread(String bridgeId, AssetRegistry assets);

    CraftTreeResult buildCraftTreeOnMainThread(String bridgeId, String key, long amount, int maxDepth,
        AssetRegistry assets);
}
