package com.general000.griddeck.ext.ae;

import static org.junit.Assert.*;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ScopedContextImpl;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.service.AeDeltaEngine;
import com.general000.griddeck.ext.ae.service.AeFlowRateTracker;
import com.general000.griddeck.ext.ae.service.AeNetworkManager;
import com.general000.griddeck.ext.ae.service.AeQueryService;
import com.general000.griddeck.ext.ae.service.AeScaleProfiler;

public class AeServicesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void scaleProfilerRespectsTopDownOrder() {
        assertEquals(ScaleLevel.MEGA, AeScaleProfiler.classify(13000, 10).level);
        assertEquals(TierLevel.L1, AeScaleProfiler.classify(100, 1600).recommendedTier);
        assertEquals(ScaleLevel.LARGE, AeScaleProfiler.classify(6000, 50).level);
        // 1000 items (<1500) but 200 nodes (>=150) -> MEDIUM (NOT SMALL!)
        assertEquals(ScaleLevel.MEDIUM, AeScaleProfiler.classify(1000, 200).level);
        assertEquals(ScaleLevel.SMALL, AeScaleProfiler.classify(1000, 100).level);
        assertEquals(TierLevel.L3, AeScaleProfiler.classify(1000, 100).recommendedTier);
    }

    @Test
    public void deltaEngineAndQueryServiceWorkCleanly() {
        AeStackEntry iron = stack("item:minecraft:iron_ingot@0", "item", "铁锭", "minecraft:iron_ingot", 1000, true);
        AeStackEntry water = stack("fluid:water", "fluid", "水", "water", 50000, false);

        AeDeltaEngine engine = new AeDeltaEngine();
        AeDeltaEngine.Delta d1 = engine.computeDelta(Arrays.asList(iron, water));
        assertEquals(1L, d1.rev);
        assertEquals(2, d1.upserts.size());
        assertTrue(d1.removals.isEmpty());

        AeStackEntry iron2 = stack("item:minecraft:iron_ingot@0", "item", "铁锭", "minecraft:iron_ingot", 1200, true);
        AeDeltaEngine.Delta d2 = engine.computeDelta(Collections.singletonList(iron2));
        assertEquals(2L, d2.rev);
        assertEquals(1, d2.upserts.size());
        assertEquals(Collections.singletonList("fluid:water"), d2.removals);

        AeQueryService.PageSlice page = AeQueryService.query(
            Arrays.asList(iron2, water), "水", "fluid", false, "count", "desc", 1, 50);
        assertEquals(1, page.total);
        assertEquals("fluid:water", page.items.get(0).key);
    }

    @Test
    public void flowRateTrackerComputesSlidingWindow() {
        AeFlowRateTracker tracker = new AeFlowRateTracker();
        Map<String, Long> t0 = new HashMap<String, Long>();
        t0.put("k1", Long.valueOf(100L));
        tracker.recordAndCompute("b1", t0, 10_000L);

        Map<String, Long> t1 = new HashMap<String, Long>();
        t1.put("k1", Long.valueOf(200L));
        Map<String, Double> rates = tracker.recordAndCompute("b1", t1, 15_000L);
        assertEquals(20.0D, rates.get("k1").doubleValue(), 0.1D);
    }

    @Test
    public void storageQueryContractPassesAllThreeE8Assertions() throws Exception {
        AeBridge mockBridge = new AeBridge() {
            @Override public boolean isAvailable() { return true; }
            @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.storage.read"); }
            @Override public boolean renameNetwork(String id, String name) { return false; }

            @Override
            public List<AeNetworkSummary> listNetworks() {
                AeNetworkSummary n1 = new AeNetworkSummary(); n1.bridgeId = "net1"; n1.active = true;
                AeNetworkSummary n2 = new AeNetworkSummary(); n2.bridgeId = "net2"; n2.active = true;
                return Arrays.asList(n1, n2);
            }

            @Override
            public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry) {
                AeSnapshotData s = new AeSnapshotData();
                if ("net1".equals(bridgeId)) {
                    s.items = Collections.singletonList(
                        stack("item:minecraft:iron_ingot@0", "item", "铁锭", "minecraft:iron_ingot", 1000, true));
                } else if ("net2".equals(bridgeId)) {
                    s.items = Collections.singletonList(
                        stack("item:minecraft:iron_ingot@0", "item", "铁锭", "minecraft:iron_ingot", 500, false));
                }
                return s;
            }
        };

        Logger log = LogManager.getLogger("AeTest");
        CoreConfig cfg = new CoreConfig();
        File cfgDir = tmp.newFolder("griddeck-cfg");
        cfg.setConfigDirForTest(cfgDir);
        CoreScheduler sched = new CoreScheduler(log, cfg);
        ExtensionContainer c = new ExtensionContainer("ae", new GridDeckExtension() {
            @Override public String id() { return "ae"; }
            @Override public String displayName() { return "AE"; }
            @Override public String version() { return "1.0"; }
            @Override public void onEnable(GridDeckContext ctx) {}
            @Override public void onDisable() {}
            @Override public Set<String> providedPanels() { return Collections.emptySet(); }
            @Override public Set<String> capabilities() { return Collections.emptySet(); }
        });
        GridDeckContext ctx = new ScopedContextImpl(
            1, c, cfg, sched, new SessionManager(cfg), new ContractBus(log, cfg, sched),
            new TierGovernor(cfg), new AssetCacheService(log), null);

        AeNetworkManager mgr = new AeNetworkManager(ctx, mockBridge);

        // Assertion 1: known item in net1 -> count=1000, craftable=true
        Map<String, Object> q1 = mgr.queryStorageOnMainThread("net1", "item:minecraft:iron_ingot@0");
        assertEquals(Boolean.TRUE, q1.get("found"));
        assertEquals(Long.valueOf(1000L), q1.get("count"));
        assertEquals(Boolean.TRUE, q1.get("craftable"));

        // Assertion 2: missing item -> found=false
        Map<String, Object> q2 = mgr.queryStorageOnMainThread("net1", "item:minecraft:nether_star@0");
        assertEquals(Boolean.FALSE, q2.get("found"));
        assertEquals(Long.valueOf(0L), q2.get("count"));

        // Assertion 3: omitted bridgeId -> aggregates net1 (1000) + net2 (500) = 1500
        Map<String, Object> q3 = mgr.queryStorageOnMainThread(null, "minecraft:iron_ingot");
        assertEquals(Boolean.TRUE, q3.get("found"));
        assertEquals(Long.valueOf(1500L), q3.get("count"));
        assertEquals(Integer.valueOf(2), q3.get("networksQueried"));
    }

    private static AeStackEntry stack(String key, String type, String name, String reg, long count, boolean craftable) {
        AeStackEntry e = new AeStackEntry();
        e.key = key;
        e.stackType = type;
        e.displayName = name;
        e.regName = reg;
        e.count = count;
        e.craftable = craftable;
        e.iconKey = key;
        return e;
    }
}
