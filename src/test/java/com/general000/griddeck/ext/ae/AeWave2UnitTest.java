package com.general000.griddeck.ext.ae;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.compat.ThaumcraftAspectProbe;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeTopologySnapshot;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;
import com.general000.griddeck.ext.ae.service.AeCpuHistoryStore;
import com.general000.griddeck.ext.ae.service.AeFluidTrendTracker;
import com.general000.griddeck.ext.ae.service.AeNetworkManager;
import com.general000.griddeck.ext.ae.service.AePatternBufferStore;
import com.general000.griddeck.ext.ae.service.AeSettingsStore;
import com.general000.griddeck.ext.ae.service.AeTerminalWorkbenchService;
import com.general000.griddeck.ext.ae.service.AeTopologyService;

/**
 * Pure-Java JUnit 4 unit tests for ext.ae Wave 2 deliverables:
 * 1. AeFluidTrendTracker (persistence, 180-point rolling cap, zero-stock tracking)
 * 2. AeCpuHistoryStore (14-day window, P50/P95, cancel/complete, restart -> unknown, truncation flags)
 * 3. AePatternBufferStore + AeTerminalWorkbenchService (54-slot cap, persistence, atomic pop failure rollback, overwrite/swap)
 * 4. AeTopologyService (pods, spatial zones, P2P pairing, contiguous Controller & CPU multiblock coalescing, bounds)
 * 5. Multi-network storage overview, fluids/essentia listing with Aspect enrichment, and ae.power.query.v1 aggregation
 */
public class AeWave2UnitTest {

    private File tempDir;
    private Logger log;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("griddeck-ae-wave2-test").toFile();
        log = LogManager.getLogger("AeWave2UnitTest");
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void testFluidTrendTrackerPersistenceAndRollingCap() {
        AeFluidTrendTracker tracker = new AeFluidTrendTracker(tempDir, log);
        List<String> pinned = tracker.setPinned("net1", "fluid:oxygen", true);
        assertEquals(Collections.singletonList("fluid:oxygen"), pinned);
        tracker.setPinned("net1", "fluid:hydrogen", true);

        // Reload from fluid-pins.json
        AeFluidTrendTracker reloaded = new AeFluidTrendTracker(tempDir, log);
        assertEquals(Arrays.asList("fluid:oxygen", "fluid:hydrogen"), reloaded.getPinnedKeys("net1"));
        assertTrue(reloaded.isPinned("net1", "fluid:oxygen"));

        // Record 220 samples -> rolling history must cap strictly at 180 latest points
        for (int i = 1; i <= 220; i++) {
            Map<String, Long> amounts = new HashMap<String, Long>();
            amounts.put("fluid:oxygen", Long.valueOf(i * 1000L));
            // fluid:hydrogen omitted -> must record 0L
            reloaded.recordFluidAmounts("net1", amounts, 100_000L + i * 1000L);
        }

        Map<String, List<AeFluidTrendTracker.FluidPoint>> hist = reloaded.getHistory("net1", null);
        List<AeFluidTrendTracker.FluidPoint> oxSeries = hist.get("fluid:oxygen");
        assertNotNull(oxSeries);
        assertEquals(AeFluidTrendTracker.MAX_HISTORY_POINTS, oxSeries.size());
        assertEquals(41_000L, oxSeries.get(0).amount);
        assertEquals(220_000L, oxSeries.get(179).amount);

        List<AeFluidTrendTracker.FluidPoint> hySeries = hist.get("fluid:hydrogen");
        assertNotNull(hySeries);
        assertEquals(AeFluidTrendTracker.MAX_HISTORY_POINTS, hySeries.size());
        assertEquals(0L, hySeries.get(179).amount);

        // Unpin removes fluid from pins & clears its series
        reloaded.setPinned("net1", "fluid:hydrogen", false);
        assertFalse(reloaded.isPinned("net1", "fluid:hydrogen"));
        assertEquals(Collections.singletonList("fluid:oxygen"), reloaded.getPinnedKeys("net1"));
    }

    @Test
    public void testCpuHistoryStore14dPercentilesRestartUnknownAndTruncation() {
        long now = 1_700_000_000_000L;
        AeCpuHistoryStore store = new AeCpuHistoryStore(tempDir, log, 0L);

        // 1. Prune check: entry older than 14 days (15 days ago) must be pruned
        long fifteenDaysAgo = now - (15L * 24L * 3600L * 1000L);
        store.recordBusySample("b1", fifteenDaysAgo, 2, 4);

        // 2. Lifecycle: job starts -> completes; second job starts -> cancelled; third job stays running across restart
        AeCpuInfo cpu0Busy = cpu(0, "CPU #1", true, "item:plate@0", "Iron Plate", 64L, 65536L, 0.0D);
        AeCpuInfo cpu0Idle = cpu(0, "CPU #1", false, null, null, 0L, 65536L, 0.0D);
        AeCpuInfo cpu1Busy = cpu(1, "CPU #2", true, "item:circuit@0", "Circuit", 8L, 262144L, 0.0D);
        AeCpuInfo cpu1Idle = cpu(1, "CPU #2", false, null, null, 0L, 262144L, 0.0D);

        store.observeCpus("b1", Arrays.asList(cpu0Busy, cpu1Idle), now - 60_000L);
        store.observeCpus("b1", Arrays.asList(cpu0Idle, cpu1Busy), now - 50_000L); // cpu0 completes (10s), cpu1 starts
        store.markCancelled("b1", 1, now - 40_000L); // cpu1 cancelled (10s)
        store.observeCpus("b1", Arrays.asList(cpu0Idle, cpu1Idle), now - 39_000L);

        // Add additional completed jobs with known durations: [10, 20, 30, 40, 50] -> P50=30.0, P95=50.0
        double[] durs = new double[] { 20.0D, 30.0D, 40.0D, 50.0D };
        for (int i = 0; i < durs.length; i++) {
            AeCpuHistoryStore.CpuJobRecord j = new AeCpuHistoryStore.CpuJobRecord();
            j.cpuName = "CPU #1";
            j.outputName = "Part " + i;
            j.outputKey = "item:part_" + i + "@0";
            j.amount = 16L;
            j.status = "completed";
            j.startedAt = now - 30_000L + i * 1000L;
            j.endedAt = j.startedAt + (long) (durs[i] * 1000L);
            j.durationSec = durs[i];
            j.storageBytes = 65536L;
            store.recordJob("b1", j);
        }

        // Start a job and leave it "running" when simulating server restart!
        AeCpuInfo cpu0Interrupted = cpu(0, "CPU #1", true, "item:star@0", "Nether Star", 1L, 1048576L, 2.0D);
        store.observeCpus("b1", Arrays.asList(cpu0Interrupted, cpu1Idle), now - 5_000L);
        store.flush();

        // Reload fresh instance simulating server restart -> "running" job MUST become "unknown" (NEVER "completed"!)
        AeCpuHistoryStore reloaded = new AeCpuHistoryStore(tempDir, log, 0L);
        Map<String, Object> analytics = reloaded.queryAnalytics("b1", 336, null, now);
        assertEquals(Boolean.TRUE, analytics.get("hasUnknown"));
        assertEquals(Boolean.FALSE, analytics.get("truncated"));

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) analytics.get("summary");
        assertEquals(Double.valueOf(30.0D), summary.get("p50DurationSec"));
        assertEquals(Double.valueOf(50.0D), summary.get("p95DurationSec"));
        assertEquals(Integer.valueOf(2), summary.get("totalCpus"));
        assertEquals(Integer.valueOf(1), summary.get("peakConcurrency"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> unknownOnly = (List<Map<String, Object>>) reloaded
            .queryAnalytics("b1", 336, "unknown", now).get("jobs");
        assertEquals(1, unknownOnly.size());
        assertEquals("unknown", unknownOnly.get(0).get("status"));
        assertEquals("item:star@0", unknownOnly.get(0).get("outputKey"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cancelledOnly = (List<Map<String, Object>>) reloaded
            .queryAnalytics("b1", 336, "cancelled", now).get("jobs");
        assertEquals(1, cancelledOnly.size());
        assertEquals("cancelled", cancelledOnly.get(0).get("status"));

        // 3. Truncation check: >500 jobs and >1000 snapshots must bound output & set truncated=true
        AeCpuHistoryStore bigStore = new AeCpuHistoryStore(tempDir, log, 0L);
        for (int i = 0; i < 1100; i++) {
            bigStore.recordBusySample("b2", now - (1100 - i) * 1000L, i % 4, 4);
        }
        for (int i = 0; i < 550; i++) {
            AeCpuHistoryStore.CpuJobRecord j = new AeCpuHistoryStore.CpuJobRecord();
            j.cpuName = "CPU #1";
            j.outputName = "Job " + i;
            j.outputKey = "item:j_" + i + "@0";
            j.amount = 1L;
            j.status = "completed";
            j.startedAt = now - (550 - i) * 1000L;
            j.endedAt = j.startedAt + 500L;
            j.durationSec = 0.5D;
            bigStore.recordJob("b2", j);
        }
        Map<String, Object> bigRes = bigStore.queryAnalytics("b2", 24, null, now);
        assertEquals(Boolean.TRUE, bigRes.get("truncated"));
        @SuppressWarnings("unchecked")
        List<?> bigSeries = (List<?>) bigRes.get("busySeries");
        @SuppressWarnings("unchecked")
        List<?> bigJobs = (List<?>) bigRes.get("jobs");
        assertEquals(AeCpuHistoryStore.MAX_QUERY_SNAPSHOTS, bigSeries.size());
        assertEquals(AeCpuHistoryStore.MAX_QUERY_JOBS, bigJobs.size());
    }

    @Test
    public void testPatternBuffer54CapPersistenceAndAtomicRollback() throws Exception {
        AePatternBufferStore store = new AePatternBufferStore(tempDir, log);
        for (int i = 0; i < AePatternBufferStore.MAX_SLOTS; i++) {
            AePatternBufferStore.BufferEntry e = new AePatternBufferStore.BufferEntry();
            e.nbtBase64 = "BASE64_PAT_" + i;
            e.primaryOutputName = "Pattern " + i;
            e.sourceInterfaceId = "0:1:64:1:-1";
            e.sourceSlot = i % 9;
            store.stash("Alice", "net1", e);
        }
        assertEquals(54, store.count("Alice", "net1"));
        assertFalse(store.hasCapacity("Alice", "net1"));

        // 55th pattern must be rejected
        try {
            AePatternBufferStore.BufferEntry overflow = new AePatternBufferStore.BufferEntry();
            overflow.nbtBase64 = "OVERFLOW";
            store.stash("Alice", "net1", overflow);
            fail("Expected IllegalStateException at 55th pattern");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("54"));
        }

        // Reload from pattern-buffer.json
        AePatternBufferStore reloaded = new AePatternBufferStore(tempDir, log);
        assertEquals(54, reloaded.count("Alice", "net1"));

        // Atomic pop rollback when target interface is full (returns slot=-1) vs success when empty
        final boolean[] ifaceFull = new boolean[] { true };
        final List<String> reinsertedLog = new ArrayList<String>();
        final boolean[] overwriteCalled = new boolean[] { false };
        final boolean[] swapCalled = new boolean[] { false };

        AeWorkbenchBridge mockWb = new AeWorkbenchBridge() {
            @Override public boolean isAvailable() { return true; }
            @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.pattern.buffer"); }
            @Override public AeTerminalAccess inspectTerminalAccessOnMainThread(String bridgeId, boolean req) {
                return AeTerminalAccess.evaluate(req, 1, 1, 1, 1, 10L);
            }
            @Override public AeWorkbenchPreview previewWorkbenchOnMainThread(String b, List<SlotInput> s, AssetRegistry a) { return new AeWorkbenchPreview(); }
            @Override public AeWorkbenchCraftResult craftWorkbenchOnMainThread(String b, List<SlotInput> s, int t, AssetRegistry a) { return new AeWorkbenchCraftResult(); }
            @Override public List<AeRecipeSummary> searchRecipesOnMainThread(String b, String q, int l, AssetRegistry a) { return Collections.emptyList(); }
            @Override public List<AeCatalogEntry> searchCatalogOnMainThread(String b, String q, String st, int l, AssetRegistry a) { return Collections.emptyList(); }
            @Override public void invalidateCatalogCache() {}
            @Override public AePatternEncodeResult encodePatternOnMainThread(String b, String m, List<SlotInput> i, List<SlotInput> o, boolean sub, boolean be, String d, String iface, String auth, AssetRegistry a) {
                AePatternEncodeResult r = new AePatternEncodeResult(); r.encoded = true; return r;
            }
            @Override public RemovePatternOutcome removeInterfacePatternOnMainThread(String b, String iface, int slot, boolean c) {
                return new RemovePatternOutcome(true, true, "ok");
            }
            @Override public AePatternEncodeResult overwritePatternInSlot(String b, String iface, int slot, String mode, List<SlotInput> ins, List<SlotInput> outs, boolean sub, boolean be, String auth, AssetRegistry a) {
                overwriteCalled[0] = true;
                AePatternEncodeResult r = new AePatternEncodeResult();
                r.encoded = true;
                r.slot = slot;
                r.blankPatternsRemaining = 10L; // unchanged!
                return r;
            }
            @Override public SwapOutcome swapInterfacePatternSlots(String b, String srcI, int srcS, String dstI, int dstS) {
                swapCalled[0] = true;
                return new SwapOutcome(true, "swapped");
            }
            @Override public ExtractedPattern extractPatternNbtFromSlot(String b, String iface, int slot, AssetRegistry a) {
                return new ExtractedPattern(true, "NEW_NBT_B64", false, "Steel Plate", "item:steel_plate@0",
                    "item:steel_plate@0", iface, "Bender", slot, Collections.<AePatternInfo.StackRef>emptyList(),
                    Collections.<AePatternInfo.StackRef>emptyList(), "stashed");
            }
            @Override public InsertPatternOutcome insertPatternNbtToSlot(String b, String iface, int slot, String nbtBase64) {
                if (ifaceFull[0]) {
                    return new InsertPatternOutcome(false, -1, iface, "Bender", "full");
                }
                reinsertedLog.add(nbtBase64);
                return new InsertPatternOutcome(true, slot >= 0 ? slot : 3, iface, "Bender", "inserted");
            }
        };

        AeSettingsStore settings = new AeSettingsStore(tempDir, log);
        AeTerminalWorkbenchService svc = new AeTerminalWorkbenchService(
            new InlineContext(tempDir, log), mockWb, settings, reloaded);

        // First buffer entry pop fails because interface is full -> entry MUST NOT be lost!
        List<Map<String, Object>> entries = reloaded.listPublic("Alice", "net1");
        String firstBufId = String.valueOf(entries.get(0).get("bufferId"));
        Map<String, Object> failedPop = svc.popPatternFromBuffer("Alice", "net1", firstBufId, "0:1:64:1:-1", -1);
        assertEquals(Boolean.FALSE, failedPop.get("popped"));
        assertEquals(Integer.valueOf(-1), failedPop.get("slot"));
        assertEquals("Failed pop MUST preserve entry in buffer", 54, reloaded.count("Alice", "net1"));

        // Now interface has space -> pop succeeds and decrements buffer to 53
        ifaceFull[0] = false;
        Map<String, Object> okPop = svc.popPatternFromBuffer("Alice", "net1", firstBufId, "0:1:64:1:-1", -1);
        assertEquals(Boolean.TRUE, okPop.get("popped"));
        assertEquals(Integer.valueOf(3), okPop.get("slot"));
        assertEquals(53, reloaded.count("Alice", "net1"));
        assertEquals(1, reinsertedLog.size());

        // Stash 1 new pattern into the freed slot -> back to 54
        Map<String, Object> stashed = svc.stashPatternToBuffer("Alice", "net1", "0:1:64:1:-1", 2);
        assertEquals(Boolean.TRUE, stashed.get("stashed"));
        assertEquals(54, reloaded.count("Alice", "net1"));

        // Overwrite & Swap delegation
        AePatternEncodeResult ov = svc.overwritePattern("net1", "0:1:64:1:-1", 0, "processing",
            Collections.singletonList(new AeWorkbenchBridge.SlotInput(0, "item:iron@0", 1L)),
            Collections.singletonList(new AeWorkbenchBridge.SlotInput(0, "item:plate@0", 1L)),
            false, false, "Alice");
        assertTrue(overwriteCalled[0]);
        assertTrue(ov.encoded);
        assertEquals(10L, ov.blankPatternsRemaining);

        Map<String, Object> sw = svc.swapInterfacePatternSlots("net1", "0:1:64:1:-1", 0, "0:1:64:1:-1", 1);
        assertTrue(swapCalled[0]);
        assertEquals(Boolean.TRUE, sw.get("swapped"));
    }

    @Test
    public void testTopology4ViewsAndMultiblockCoalescing() {
        AeTopologySnapshot.RawTopologyData raw = new AeTopologySnapshot.RawTopologyData();
        raw.bridgeId = "net1";
        raw.name = "Main AE";
        raw.active = true;
        raw.powered = true;
        raw.controllerState = "CONTROLLER_ONLINE";
        raw.networkBooting = false;

        // 2x2x2 contiguous ME Controller (8 blocks) -> must coalesce into 1 MapDevice with blockCount=8
        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    raw.nodes.add(rawNode("ME Controller", "controllers", false, 0, 10 + dx, 64 + dy, 20 + dz, true, true, 12));
                }
            }
        }
        // Separate CPU cluster #1 (2 blocks in negative chunk: chunkX=-2, chunkZ=-1)
        raw.nodes.add(rawNode("64k Crafting Storage", "cpus", false, 0, -20, 64, -5, true, true, 1));
        raw.nodes.add(rawNode("Crafting Co-Processing Unit", "cpus", false, 0, -19, 64, -5, true, true, 1));

        // Separate CPU cluster #2 (3 blocks at x=40, z=40..42)
        raw.nodes.add(rawNode("256k Crafting Storage", "cpus", false, 0, 40, 64, 40, true, true, 1));
        raw.nodes.add(rawNode("256k Crafting Storage", "cpus", false, 0, 40, 64, 41, true, true, 1));
        raw.nodes.add(rawNode("Crafting Monitor", "cpus", false, 0, 40, 64, 42, true, true, 1));

        // Regular devices + channel issue + pure cables
        raw.nodes.add(rawNode("ME Interface", "interfaces", false, 0, 12, 64, 20, true, true, 1));
        raw.nodes.add(rawNode("ME Drive", "drives", false, 0, 13, 64, 20, true, false, 1)); // channel issue!
        raw.nodes.add(rawNode("ME Smart Cable", "other", true, 0, 14, 64, 20, true, true, 4));
        raw.nodes.add(rawNode("ME Smart Cable", "other", true, 0, 15, 64, 20, true, true, 4));

        // Paired P2P Tunnels (ME freq 0x1A2B: 1 in, 2 out)
        AeTopologySnapshot.RawNode p2pIn = rawNode("P2P ME", "p2p", false, 0, 10, 66, 20, true, true, 1);
        p2pIn.isP2p = true; p2pIn.p2pFreq = 0x1A2BL; p2pIn.p2pOutput = false; p2pIn.p2pType = "ME"; p2pIn.p2pCustomName = "Main Trunk";
        AeTopologySnapshot.RawNode p2pOut1 = rawNode("P2P ME", "p2p", false, 0, 40, 66, 40, true, true, 1);
        p2pOut1.isP2p = true; p2pOut1.p2pFreq = 0x1A2BL; p2pOut1.p2pOutput = true; p2pOut1.p2pType = "ME";
        AeTopologySnapshot.RawNode p2pOut2 = rawNode("P2P ME", "p2p", false, 0, -20, 66, -5, true, true, 1);
        p2pOut2.isP2p = true; p2pOut2.p2pFreq = 0x1A2BL; p2pOut2.p2pOutput = true; p2pOut2.p2pType = "ME";
        raw.nodes.add(p2pIn);
        raw.nodes.add(p2pOut1);
        raw.nodes.add(p2pOut2);

        raw.totalNodes = raw.nodes.size();
        raw.scannedNodes = raw.nodes.size();

        AeTopologySnapshot snap = AeTopologyService.buildFromRaw(raw);

        assertEquals(2, snap.cableCount);
        assertEquals(1, snap.channelIssueCount);
        assertEquals(10, snap.pods.size());

        // Verify pods
        AeTopologySnapshot.RolePod ctrlPod = findPod(snap.pods, "controllers");
        assertNotNull(ctrlPod);
        assertEquals(8, ctrlPod.count);

        AeTopologySnapshot.RolePod drivePod = findPod(snap.pods, "drives");
        assertNotNull(drivePod);
        assertEquals(1, drivePod.count);
        assertEquals(1, drivePod.channelIssues);

        // Verify negative chunk spatial zone (-20 -> -2, -5 -> -1)
        AeTopologySnapshot.SpatialZone negZone = null;
        for (AeTopologySnapshot.SpatialZone z : snap.spatialZones) {
            if ("0:-2:-1".equals(z.zoneId)) {
                negZone = z;
                break;
            }
        }
        assertNotNull("Negative-coord chunk zone 0:-2:-1 must exist", negZone);
        assertEquals(3, negZone.deviceCount); // 2 CPU blocks + 1 P2P output

        // Verify P2P pairing
        assertEquals(1, snap.p2pTunnels.size());
        AeTopologySnapshot.P2pTunnelPair pair = snap.p2pTunnels.get(0);
        assertEquals("1A2B", pair.freq);
        assertEquals("ME", pair.type);
        assertEquals("Main Trunk", pair.customName);
        assertEquals(1, pair.inputs.size());
        assertEquals(2, pair.outputs.size());

        // Verify coalesced mapDevices: 1 controller (blockCount=8) + 2 CPUs (blockCount=2 & 3) + 1 interface + 1 drive + 3 p2p = 8 devices (cables excluded!)
        assertEquals(8, snap.mapDevices.size());
        int ctrlDevices = 0;
        int cpuDevices = 0;
        for (AeTopologySnapshot.MapDevice md : snap.mapDevices) {
            if ("controllers".equals(md.role)) {
                ctrlDevices++;
                assertEquals(8, md.blockCount);
                assertEquals(8, md.coords.size());
            } else if ("cpus".equals(md.role)) {
                cpuDevices++;
                assertTrue(md.blockCount == 2 || md.blockCount == 3);
            }
        }
        assertEquals(1, ctrlDevices);
        assertEquals(2, cpuDevices);

        // Verify bounds: x in [-20, 40], z in [-5, 42]
        assertEquals(-20, snap.bounds.minX);
        assertEquals(40, snap.bounds.maxX);
        assertEquals(-5, snap.bounds.minZ);
        assertEquals(42, snap.bounds.maxZ);
    }

    @Test
    public void testMultiNetworkOverviewEssentiaAndPowerQueryContract() throws Exception {
        AeBridge mockBridge = new AeBridge() {
            @Override public boolean isAvailable() { return true; }
            @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.storage.read"); }
            @Override public boolean renameNetwork(String id, String name) { return false; }

            @Override
            public List<AeNetworkSummary> listNetworks() {
                AeNetworkSummary n1 = new AeNetworkSummary();
                n1.bridgeId = "net1"; n1.name = "Main"; n1.active = true; n1.powered = true;
                n1.nodeCount = 50; n1.avgPowerUsage = 120.5D; n1.storedPower = 50000.0D; n1.maxStoredPower = 100000.0D;

                AeNetworkSummary n2 = new AeNetworkSummary();
                n2.bridgeId = "net2"; n2.name = "Chem"; n2.active = true; n2.powered = true;
                n2.nodeCount = 30; n2.avgPowerUsage = 80.5D; n2.storedPower = 25000.0D; n2.maxStoredPower = 50000.0D;

                AeNetworkSummary n3 = new AeNetworkSummary();
                n3.bridgeId = "net3"; n3.name = "Offline"; n3.active = false; n3.powered = false;
                n3.storedPower = 99999.0D;
                return Arrays.asList(n1, n2, n3);
            }

            @Override
            public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assets) {
                AeSnapshotData s = new AeSnapshotData();
                AeNetworkSummary ov = new AeNetworkSummary();
                ov.bridgeId = bridgeId;
                ov.name = "net1".equals(bridgeId) ? "Main" : "Chem";
                ov.active = !"net3".equals(bridgeId);
                ov.powered = ov.active;
                ov.nodeCount = "net1".equals(bridgeId) ? 50 : 30;
                ov.avgPowerUsage = "net1".equals(bridgeId) ? 120.5D : 80.5D;
                ov.storedPower = "net1".equals(bridgeId) ? 50000.0D : 25000.0D;
                ov.maxStoredPower = "net1".equals(bridgeId) ? 100000.0D : 50000.0D;
                s.overview = ov;

                if ("net1".equals(bridgeId)) {
                    s.items = Arrays.asList(
                        entry("item:minecraft:iron_ingot@0", "item", "Iron Ingot", "minecraft:iron_ingot", 1000L, true),
                        entry("fluid:water", "fluid", "Water", "water", 64000L, false),
                        entry("essentia:ignis@0", "essentia", "Ignis", "ignis", 120L, false),
                        entry("essentia:metallum@0", "essentia", "Metallum", "metallum", 45L, false));
                } else if ("net2".equals(bridgeId)) {
                    s.items = Arrays.asList(
                        entry("item:minecraft:iron_ingot@0", "item", "Iron Ingot", "minecraft:iron_ingot", 500L, false),
                        entry("fluid:oxygen", "fluid", "Oxygen", "oxygen", 16000L, false));
                }
                return s;
            }
        };

        ThaumcraftAspectProbe.AspectLookup mockAspects = new ThaumcraftAspectProbe.AspectLookup() {
            @Override public boolean isAvailable() { return true; }
            @Override public ThaumcraftAspectProbe.AspectInfo resolve(String hint) {
                if (hint == null) return null;
                String h = hint.toLowerCase();
                if (h.contains("ignis")) {
                    return new ThaumcraftAspectProbe.AspectInfo("ignis", "#ff5a01", true, new String[0], "Ignis");
                }
                if (h.contains("metallum")) {
                    return new ThaumcraftAspectProbe.AspectInfo("metallum", "#b5b5cd", false, new String[] { "terra", "vitreus" }, "Metallum");
                }
                return null;
            }
        };

        AeFluidTrendTracker tracker = new AeFluidTrendTracker(tempDir, log);
        AeNetworkManager mgr = new AeNetworkManager(new InlineContext(tempDir, log), mockBridge, tracker, mockAspects);

        // 1. Multi-network storage overview (merged deduplicates shared iron_ingot key -> itemTypes=1, totalItems=1500)
        Map<String, Object> overview = mgr.getStorageOverview(Arrays.asList("net1", "net2"), "merged");
        assertEquals("merged", overview.get("mode"));
        @SuppressWarnings("unchecked")
        Map<String, Object> merged = (Map<String, Object>) overview.get("merged");
        assertEquals(Integer.valueOf(1), merged.get("itemTypes"));
        assertEquals(Long.valueOf(1500L), merged.get("totalItems"));
        assertEquals(Integer.valueOf(2), merged.get("fluidTypes"));
        assertEquals(Long.valueOf(80000L), merged.get("totalFluidsMb"));
        assertEquals(Integer.valueOf(2), merged.get("essentiaTypes"));
        assertEquals(Long.valueOf(165L), merged.get("totalEssentia"));

        // 2. Essentia list with Aspect metadata + primal/compound filtering
        Map<String, Object> primalRes = mgr.listEssentia("net1", null, "primal");
        assertEquals(Integer.valueOf(1), primalRes.get("aspectTypes"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> primalList = (List<Map<String, Object>>) primalRes.get("essentia");
        assertEquals("ignis", primalList.get(0).get("aspectTag"));
        assertEquals("#ff5a01", primalList.get(0).get("colorHex"));
        assertEquals(Boolean.TRUE, primalList.get(0).get("primal"));

        Map<String, Object> compRes = mgr.listEssentia("net1", null, "compound");
        assertEquals(Integer.valueOf(1), compRes.get("aspectTypes"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> compList = (List<Map<String, Object>>) compRes.get("essentia");
        assertEquals("metallum", compList.get(0).get("aspectTag"));
        assertEquals(Arrays.asList("terra", "vitreus"), compList.get(0).get("components"));

        // 3. ae.power.query.v1 contract aggregates active networks (net1 + net2, ignoring offline net3)
        Map<String, Object> power = mgr.queryPowerOnMainThread(null);
        assertEquals(Boolean.TRUE, power.get("available"));
        assertEquals(Double.valueOf(75000.0D), power.get("storedAe"));
        assertEquals(Double.valueOf(150000.0D), power.get("maxStoredAe"));
        assertEquals(Double.valueOf(201.0D), power.get("avgUsageAePerTick"));
        assertEquals(Integer.valueOf(2), power.get("networksCount"));
    }

    // ---- Helpers ----

    private static AeCpuInfo cpu(int idx, String name, boolean busy, String outKey, String outName,
        long amount, long bytes, double elapsedSec) {
        AeCpuInfo c = new AeCpuInfo();
        c.index = idx;
        c.name = name;
        c.busy = busy;
        c.outputKey = outKey;
        c.outputName = outName;
        c.outputAmount = amount;
        c.storageBytes = bytes;
        c.elapsedSec = elapsedSec;
        return c;
    }

    private static AeTopologySnapshot.RawNode rawNode(String name, String role, boolean cable,
        int dim, int x, int y, int z, boolean active, boolean meetsChannel, int usedCh) {
        AeTopologySnapshot.RawNode n = new AeTopologySnapshot.RawNode();
        n.name = name;
        n.role = role;
        n.cable = cable;
        n.dim = dim;
        n.x = x;
        n.y = y;
        n.z = z;
        n.active = active;
        n.meetsChannel = meetsChannel;
        n.usedChannels = usedCh;
        return n;
    }

    private static AeTopologySnapshot.RolePod findPod(List<AeTopologySnapshot.RolePod> pods, String role) {
        for (AeTopologySnapshot.RolePod p : pods) {
            if (role.equals(p.role)) return p;
        }
        return null;
    }

    private static AeStackEntry entry(String key, String type, String name, String reg, long count, boolean craftable) {
        AeStackEntry e = new AeStackEntry();
        e.key = key;
        e.stackType = type;
        e.displayName = name;
        e.enName = name;
        e.regName = reg;
        e.count = count;
        e.craftable = craftable;
        e.iconKey = key;
        return e;
    }

    private static final class InlineContext implements GridDeckContext {
        private final File dataDir;
        private final Logger log;

        InlineContext(File dataDir, Logger log) {
            this.dataDir = dataDir;
            this.log = log;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "ae"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dataDir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public ContractRegistry contracts() { return null; }
        @Override public TierRegistry tiers() { return null; }
        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            CompletableFuture<T> f = new CompletableFuture<T>();
            try {
                f.complete(task.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
            return f;
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 0; }
                @Override public boolean isSessionConnected(String sessionId) { return false; }
                @Override public String getUsername(String sessionId) { return "test"; }
                @Override public boolean isOp(String sessionId) { return true; }
                @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
        }

        @Override
        public AssetRegistry assets() {
            return new AssetRegistry() {
                @Override public void registerIconDescriptor(String key, String kind, String regName, int meta) {}
                @Override public boolean hasCachedIcon(String key) { return false; }
            };
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
