package com.general000.griddeck.ext.tst;

import java.io.File;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.tst.bridge.TstBridge;
import com.general000.griddeck.ext.tst.bridge.TstReflectBridge;
import com.general000.griddeck.ext.tst.model.DysonGalaxyEntry;
import com.general000.griddeck.ext.tst.model.TstBridgeSnapshot;
import com.general000.griddeck.ext.tst.model.TstGalaxyCatalog;
import com.general000.griddeck.ext.tst.model.WirelessComputationEntry;
import com.general000.griddeck.ext.tst.service.TstService;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.tst}.
 */
public final class TstExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testExtensionMetadataAndRequiredMods() {
        TstExtension ext = new TstExtension();
        Assert.assertEquals("tst", ext.id());
        Assert.assertEquals("TST 戴森球与无线算力", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("TwistSpaceTechnology"), ext.requiredMods());
        Assert.assertTrue(ext.optional().contains("alerts.emit.v1"));
        Assert.assertTrue(ext.providedPanels().isEmpty());

        Set<String> expectedCaps = new LinkedHashSet<String>(
            Arrays.asList("ext.tst.dyson", "ext.tst.computation"));
        Assert.assertEquals(expectedCaps, ext.capabilities());
    }

    @Test
    public void testLargeDoubleToBigIntegerDoesNotTruncate() {
        BigInteger bi = TstReflectBridge.extractBigInteger(Double.valueOf(1.0e24D));
        Assert.assertTrue("1e24 must exceed Long.MAX_VALUE",
            bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        Assert.assertEquals(BigInteger.ZERO, TstReflectBridge.extractBigInteger(Double.valueOf(Double.NaN)));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCleanFallbackWhenTstAbsent() throws Exception {
        Logger log = LogManager.getLogger("TstAbsentTest");
        TstReflectBridge bridge = new TstReflectBridge(log);
        Assert.assertFalse(bridge.isDysonAvailable());
        Assert.assertFalse(bridge.isComputationAvailable());
        Assert.assertEquals("FAILED", bridge.getHealthStatus());

        MockContext ctx = new MockContext(tmp.newFolder("tst-absent"));
        TstExtension ext = new TstExtension();
        ext.onEnable(ctx);

        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("overview"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("dyson"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("computation"));

        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("degraded"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));

        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains(TstExtension.OVERFLOW_CHECK_TASK_ID));
    }

    @Test
    public void testGalaxyCatalogFormattingAndOverflowMath() {
        List<TstGalaxyCatalog.GalaxyMeta> galaxies = TstGalaxyCatalog.canonicalGalaxies();
        Assert.assertEquals(7, galaxies.size());
        Assert.assertEquals("1.25 Z", TstGalaxyCatalog.formatBigNumber("1250000000000000000000"));
        Assert.assertEquals(440L, TstGalaxyCatalog.computeFallbackSailToDelete(3000L, 10L));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictTeamIsolationDegradedModeAndOverflowShortCircuit() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("tst-dyson"));
        ctx.alertsEmitAvailable = true;
        ctx.sessionQuery.addGuest("s-guest-steve", "Steve");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);

        MockTstBridge bridge = new MockTstBridge();
        bridge.snapshot.dysonAvailable = true;
        bridge.snapshot.computationAvailable = true;
        bridge.snapshot.knownDysonTeams.add("team-steve");
        bridge.snapshot.knownDysonTeams.add("team-bob");
        bridge.snapshot.teamNames.put("team-steve", "Steve Builders");
        bridge.snapshot.ownerNames.put("team-steve", "Steve");
        bridge.snapshot.teamNames.put("team-bob", "Bob Empire");
        bridge.snapshot.ownerNames.put("team-bob", "Bob");

        DysonGalaxyEntry barnarda = new DysonGalaxyEntry();
        barnarda.teamId = "team-steve";
        barnarda.teamName = "Steve Builders";
        barnarda.ownerName = "Steve";
        barnarda.galaxy = "Barnarda";
        barnarda.present = true;
        barnarda.solarSails = 3000L;
        barnarda.nodes = 10L;
        barnarda.solarSailToDelete = 440L;
        barnarda.maxPowerPoint = "1000000000000000000000";
        barnarda.usedPowerPoint = "250000000000000000000";
        barnarda.availablePowerPoint = "750000000000000000000";
        barnarda.refreshDerived();
        bridge.snapshot.dysonGalaxies.add(barnarda);

        DysonGalaxyEntry bobGalaxy = new DysonGalaxyEntry();
        bobGalaxy.teamId = "team-bob";
        bobGalaxy.teamName = "Bob Empire";
        bobGalaxy.ownerName = "Bob";
        bobGalaxy.galaxy = "Vega";
        bobGalaxy.present = true;
        bobGalaxy.solarSails = 9999L;
        bobGalaxy.nodes = 50L;
        bobGalaxy.maxPowerPoint = "500000";
        bobGalaxy.refreshDerived();
        bridge.snapshot.dysonGalaxies.add(bobGalaxy);

        WirelessComputationEntry compSteve = new WirelessComputationEntry();
        compSteve.teamId = "team-steve";
        compSteve.teamName = "Steve Builders";
        compSteve.ownerName = "Steve";
        compSteve.wirelessEnabled = true;
        compSteve.latestUpload = 1000L;
        compSteve.refreshDerived();
        bridge.snapshot.computationNetworks.add(compSteve);

        WirelessComputationEntry compBob = new WirelessComputationEntry();
        compBob.teamId = "team-bob";
        compBob.teamName = "Bob Empire";
        compBob.ownerName = "Bob";
        compBob.wirelessEnabled = true;
        compBob.latestUpload = 9000L;
        compBob.refreshDerived();
        bridge.snapshot.computationNetworks.add(compBob);

        TstService svc = new TstService(ctx, bridge, clockMs::get);

        // 1. Non-OP Steve attempting to pass team="Bob" sees ONLY Steve's team!
        Map<String, Object> steveDyson = svc.getDyson("s1", "Steve", false, "Bob", false);
        Assert.assertEquals(Integer.valueOf(1), steveDyson.get("teamCount"));
        Assert.assertEquals(Long.valueOf(3000L), steveDyson.get("totalSolarSails"));

        Map<String, Object> steveComp = svc.getComputation("s1", "Steve", false, "Bob");
        Assert.assertEquals(Integer.valueOf(1), steveComp.get("networkCount"));
        Assert.assertEquals(Long.valueOf(1000L), steveComp.get("totalUpload"));

        // 2. GUEST for Steve sees Steve's team, NOT Bob's
        Map<String, Object> guestDyson = svc.getDyson("s-guest-steve", "viewer", false, null, false);
        Assert.assertEquals(Integer.valueOf(1), guestDyson.get("teamCount"));
        Assert.assertEquals(Long.valueOf(3000L), guestDyson.get("totalSolarSails"));

        // 3. OP sees both teams
        Map<String, Object> opDyson = svc.getDyson("s-op", "AdminOP", true, null, false);
        Assert.assertEquals(Integer.valueOf(2), opDyson.get("teamCount"));

        // 4. Short-circuit when scanningPaused=true (zero main-thread calls)
        ctx.scanningPaused = true;
        int before = ctx.mainThreadCalls.get();
        Assert.assertEquals(0, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals(before, ctx.mainThreadCalls.get());
        ctx.scanningPaused = false;

        // 5. Overflow alert + cooldown pruning
        Assert.assertEquals(1, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals(1, svc.cooldownEntryCount());
        clockMs.addAndGet(TstService.OVERFLOW_COOLDOWN_MS + 1000L);
        barnarda.solarSailToDelete = 0L;
        Assert.assertEquals(0, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals("Expired cooldown entries must be pruned", 0, svc.cooldownEntryCount());

        // 6. Main-thread error returns ok=false, degraded=true, error != null
        ctx.failMainThread = true;
        Map<String, Object> errDyson = svc.getDyson("s-op", "AdminOP", true, null, false);
        Assert.assertEquals(Boolean.FALSE, errDyson.get("ok"));
        Assert.assertEquals(Boolean.TRUE, errDyson.get("degraded"));
        Assert.assertNotNull(errDyson.get("error"));
    }

    @Test
    public void testReflectiveExtractionHelpers() {
        Map<String, String> teamMap = Collections.singletonMap("team-42", "Quantum Team");
        Map<String, String> uuidMap = Collections.singletonMap("team-42", "Alex");

        DummyBigDspCell dummyCell = new DummyBigDspCell();
        DysonGalaxyEntry extractedCell = TstReflectBridge.readDysonCellReflectively(
            dummyCell, "team-42", "TCeti", teamMap, uuidMap);
        Assert.assertNotNull(extractedCell);
        Assert.assertEquals("Alex", extractedCell.ownerName);
        Assert.assertEquals("5000000000000000000000", extractedCell.maxPowerPoint);

        DummyWirelessPacket dummyPacket = new DummyWirelessPacket();
        WirelessComputationEntry extractedNet = TstReflectBridge.readWirelessPacketReflectively(
            dummyPacket, "team-42", teamMap, uuidMap);
        Assert.assertNotNull(extractedNet);
        Assert.assertEquals("Alex", extractedNet.ownerName);
        Assert.assertEquals(128, extractedNet.x);
    }

    @SuppressWarnings("unused")
    private static final class DummyBigDspCell {
        public String ownerName = "Alex";
        public long amountDSPSolarSail = 10_000L;
        public long amountDSPNode = 20L;
        public long maxDSPPowerPoint = Long.MAX_VALUE;
        public long usedDSPPowerPoint = 0L;
        public BigInteger maxDSPPowerPointBigInteger = new BigInteger("5000000000000000000000");
        public BigInteger usedDSPPowerPointBigInteger = new BigInteger("1000000000000000000000");
        public boolean shouldUseBigInteger() { return true; }
        public long getSolarSailToDelete() { return 4880L; }
    }

    @SuppressWarnings("unused")
    private static final class DummyVec3Impl {
        public int get0() { return 128; }
        public int get1() { return 72; }
        public int get2() { return -256; }
    }

    @SuppressWarnings("unused")
    private static final class DummyWirelessPacket {
        public boolean wirelessEnabled = true;
        public long latestActivatedAstralArray = 4L;
        public long latestUpload = 0L;
        public long previewUploaded = 1_200_000L;
        public long latestDownload = 450_000L;
        public long previewDownloaded = 400_000L;
        public DummyVec3Impl controllerPosition = new DummyVec3Impl();
    }

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();
        void addGuest(String sid, String owner) { guestOwners.put(sid, owner); }
        @Override public int activeSessionCount() { return 1; }
        @Override public boolean isSessionConnected(String sessionId) { return true; }
        @Override public String getUsername(String sessionId) { return ""; }
        @Override public boolean isOp(String sessionId) { return false; }
        @Override public boolean isGuest(String sessionId) { return guestOwners.containsKey(sessionId); }
        @Override public String getRole(String sessionId) { return isGuest(sessionId) ? "GUEST" : "OWNER"; }
        @Override public String getGuestOwner(String sessionId) {
            String v = guestOwners.get(sessionId);
            return v != null ? v : "";
        }
        @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
    }

    private static final class MockTstBridge implements TstBridge {
        final TstBridgeSnapshot snapshot = new TstBridgeSnapshot();
        @Override public boolean isDysonAvailable() { return snapshot.dysonAvailable; }
        @Override public boolean isComputationAvailable() { return snapshot.computationAvailable; }
        @Override public String getHealthStatus() { return "ACTIVE"; }
        @Override public String getDetectedVersion() { return "0.8.3"; }
        @Override public String getHealthDetail() { return "mock"; }
        @Override public TstBridgeSnapshot readSnapshot() { return snapshot; }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final Logger log = LogManager.getLogger("TstTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, Long> scheduledPeriods = new LinkedHashMap<String, Long>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<Map<String, Object>> emittedAlerts = new ArrayList<Map<String, Object>>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();
        final AtomicInteger mainThreadCalls = new AtomicInteger(0);
        boolean alertsEmitAvailable = false;
        boolean scanningPaused = false;
        boolean failMainThread = false;
        String reportedBridgeName;
        String reportedBridgeStatus;

        MockContext(File dir) { this.dir = dir; }

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "tst"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {
            registerHandler(action, AccessMode.WRITE_OWNER, handler);
        }
        @Override public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
        }
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public boolean isScanningPaused() { return scanningPaused; }

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}
                @Override public boolean isAvailable(String contractKey) {
                    return alertsEmitAvailable && TstService.CONTRACT_ALERTS_EMIT.equals(contractKey);
                }
                @Override @SuppressWarnings("unchecked")
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (alertsEmitAvailable && TstService.CONTRACT_ALERTS_EMIT.equals(contractKey)
                        && payload instanceof Map) {
                        emittedAlerts.add((Map<String, Object>) payload);
                        return CompletableFuture.completedFuture(
                            ContractResult.ok(Collections.singletonMap("ok", Boolean.TRUE)));
                    }
                    return CompletableFuture.completedFuture(
                        ContractResult.error("extension_unavailable", "unavailable"));
                }
                @Override public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "unsupported");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            mainThreadCalls.incrementAndGet();
            if (failMainThread) {
                CompletableFuture<T> cf = new CompletableFuture<T>();
                cf.completeExceptionally(new RuntimeException("main thread timeout"));
                return cf;
            }
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> cf = new CompletableFuture<T>();
                cf.completeExceptionally(e);
                return cf;
            }
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledPeriods.put(taskId, Long.valueOf(periodMs));
        }
        @Override public void cancelTask(String taskId) { cancelledTasks.add(taskId); }
        @Override public SessionQuery sessions() { return sessionQuery; }
        @Override public AssetRegistry assets() { return null; }
        @Override public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.reportedBridgeName = bridgeName;
            this.reportedBridgeStatus = status;
        }
    }
}
