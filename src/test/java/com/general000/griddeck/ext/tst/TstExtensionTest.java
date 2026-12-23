package com.general000.griddeck.ext.tst;

import java.io.File;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
 * Pure-Java unit tests for {@code ext.tst}:
 * <ul>
 *   <li>SPI metadata ({@code requiredMods() == ["TwistSpaceTechnology"]}, panels, capabilities).</li>
 *   <li>Clean degraded fallback when TwistSpaceTechnology is absent from the classpath.</li>
 *   <li>7-galaxy canonical catalog, Chinese display names, BigInteger power formatting, and overflow detection.</li>
 *   <li>Periodic solar-sail overflow alert emission via {@code alerts.emit.v1} with 5-minute cooldown.</li>
 *   <li>Wireless computation aggregation and reflection extraction helpers (DSP cell + WirelessDataPacket + Vec3).</li>
 * </ul>
 */
public final class TstExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testExtensionMetadataAndRequiredMods() {
        TstExtension ext = new TstExtension();
        Assert.assertEquals("tst", ext.id());
        Assert.assertEquals("TST 戴森球与无线算力", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("TwistSpaceTechnology"), ext.requiredMods());
        Assert.assertTrue(ext.optional().contains("alerts.emit.v1"));
        Assert.assertTrue(ext.providedPanels().isEmpty());

        Set<String> expectedCaps = new LinkedHashSet<String>(
            Arrays.asList("ext.tst.dyson", "ext.tst.computation"));
        Assert.assertEquals(expectedCaps, ext.capabilities());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCleanFallbackWhenTstAbsent() throws Exception {
        Logger log = LogManager.getLogger("TstAbsentTest");
        TstReflectBridge bridge = new TstReflectBridge(log);
        Assert.assertFalse(bridge.isDysonAvailable());
        Assert.assertFalse(bridge.isComputationAvailable());
        Assert.assertEquals("FAILED", bridge.getHealthStatus());
        Assert.assertNotNull(bridge.getDetectedVersion());
        Assert.assertNotNull(bridge.getHealthDetail());

        TstBridgeSnapshot snap = bridge.readSnapshot();
        Assert.assertFalse(snap.dysonAvailable);
        Assert.assertFalse(snap.computationAvailable);
        Assert.assertTrue(snap.dysonGalaxies.isEmpty());
        Assert.assertTrue(snap.computationNetworks.isEmpty());

        MockContext ctx = new MockContext(tmp.newFolder("tst-absent"));
        TstExtension ext = new TstExtension();
        ext.onEnable(ctx);

        Assert.assertEquals("tst", ctx.reportedBridgeName);
        Assert.assertEquals("FAILED", ctx.reportedBridgeStatus);
        Assert.assertTrue(ctx.handlers.containsKey("overview"));
        Assert.assertTrue(ctx.handlers.containsKey("dyson"));
        Assert.assertTrue(ctx.handlers.containsKey("computation"));
        Assert.assertEquals(
            Long.valueOf(TstExtension.OVERFLOW_CHECK_PERIOD_MS),
            ctx.scheduledPeriods.get(TstExtension.OVERFLOW_CHECK_TASK_ID));

        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));

        Map<String, Object> dyson = (Map<String, Object>) ctx.handlers.get("dyson")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, dyson.get("ok"));
        Assert.assertEquals(Boolean.FALSE, dyson.get("available"));
        Assert.assertEquals(Integer.valueOf(0), dyson.get("teamCount"));

        Map<String, Object> comp = (Map<String, Object>) ctx.handlers.get("computation")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, comp.get("ok"));
        Assert.assertEquals(Boolean.FALSE, comp.get("available"));
        Assert.assertEquals(Integer.valueOf(0), comp.get("networkCount"));

        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains(TstExtension.OVERFLOW_CHECK_TASK_ID));
    }

    @Test
    public void testGalaxyCatalogFormattingAndOverflowMath() {
        List<TstGalaxyCatalog.GalaxyMeta> galaxies = TstGalaxyCatalog.canonicalGalaxies();
        Assert.assertEquals(7, galaxies.size());

        String[][] expected = new String[][] {
            new String[] { "SolarSystem", "太阳系" },
            new String[] { "Ross128", "罗斯128" },
            new String[] { "Barnarda", "巴纳德" },
            new String[] { "Vega", "织女星" },
            new String[] { "TCeti", "天仓五" },
            new String[] { "CentauriB", "半人马座B" },
            new String[] { "AmunRa", "阿蒙拉" }
        };
        for (int i = 0; i < expected.length; i++) {
            Assert.assertEquals(expected[i][0], galaxies.get(i).id);
            Assert.assertEquals(expected[i][1], galaxies.get(i).nameZh);
            TstGalaxyCatalog.GalaxyMeta resolved = TstGalaxyCatalog.resolve(expected[i][0]);
            Assert.assertEquals(expected[i][1], resolved.nameZh);
        }

        // BigInteger formatting beyond Long.MAX_VALUE
        Assert.assertEquals("0", TstGalaxyCatalog.formatBigNumber(BigInteger.ZERO));
        Assert.assertEquals("999", TstGalaxyCatalog.formatBigNumber("999"));
        Assert.assertEquals("1.5 K", TstGalaxyCatalog.formatBigNumber("1500"));
        Assert.assertEquals("1.25 G", TstGalaxyCatalog.formatBigNumber("1250000000"));
        Assert.assertEquals("1.25 Z", TstGalaxyCatalog.formatBigNumber("1250000000000000000000"));
        Assert.assertEquals("1.00e30", TstGalaxyCatalog.formatBigNumber("1000000000000000000000000000000"));

        // 256 * nodes sail capacity & fallback overflow calculation
        Assert.assertEquals(BigInteger.valueOf(2560L), TstGalaxyCatalog.computeMaxSailCapacity(10L));
        Assert.assertEquals(0L, TstGalaxyCatalog.computeFallbackSailToDelete(2560L, 10L));
        Assert.assertEquals(440L, TstGalaxyCatalog.computeFallbackSailToDelete(3000L, 10L));
        Assert.assertEquals(500L, TstGalaxyCatalog.computeFallbackSailToDelete(500L, 0L));

        // Arbitrary-precision utilization %
        double pct = TstGalaxyCatalog.computeUtilizationPct(
            new BigInteger("250000000000000000000"),
            new BigInteger("1000000000000000000000"));
        Assert.assertEquals(25.0D, pct, 0.001D);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testDysonAggregationOverflowDetectionAndAlertCooldown() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("tst-dyson"));
        ctx.alertsEmitAvailable = true;
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);

        MockTstBridge bridge = new MockTstBridge();
        bridge.snapshot.dysonAvailable = true;
        bridge.snapshot.computationAvailable = true;
        bridge.snapshot.knownDysonTeams.add("team-uuid-1");
        bridge.snapshot.teamNames.put("team-uuid-1", "GTNH Builders");
        bridge.snapshot.ownerNames.put("team-uuid-1", "Steve");

        DysonGalaxyEntry solar = new DysonGalaxyEntry();
        solar.teamId = "team-uuid-1";
        solar.teamName = "GTNH Builders";
        solar.ownerName = "Steve";
        solar.galaxy = "SolarSystem";
        solar.present = true;
        solar.solarSails = 1000L;
        solar.nodes = 10L;
        solar.solarSailToDelete = 0L;
        solar.maxPowerPoint = "500000";
        solar.usedPowerPoint = "100000";
        solar.availablePowerPoint = "400000";
        solar.refreshDerived();

        DysonGalaxyEntry barnarda = new DysonGalaxyEntry();
        barnarda.teamId = "team-uuid-1";
        barnarda.teamName = "GTNH Builders";
        barnarda.ownerName = "Steve";
        barnarda.galaxy = "Barnarda";
        barnarda.present = true;
        barnarda.solarSails = 3000L;
        barnarda.nodes = 10L;
        barnarda.solarSailToDelete = 440L;
        barnarda.usingBigInteger = true;
        barnarda.maxPowerPoint = "1000000000000000000000";
        barnarda.usedPowerPoint = "250000000000000000000";
        barnarda.availablePowerPoint = "750000000000000000000";
        barnarda.refreshDerived();

        bridge.snapshot.dysonGalaxies.add(solar);
        bridge.snapshot.dysonGalaxies.add(barnarda);

        TstService svc = new TstService(ctx, bridge, clockMs::get);

        // Full 7-galaxy expansion for team
        Map<String, Object> dyson = svc.getDyson(null, false);
        Assert.assertEquals(Boolean.TRUE, dyson.get("ok"));
        Assert.assertEquals(Boolean.TRUE, dyson.get("available"));
        Assert.assertEquals(Integer.valueOf(1), dyson.get("teamCount"));
        Assert.assertEquals(Integer.valueOf(2), dyson.get("activeGalaxyCount"));
        Assert.assertEquals(Long.valueOf(4000L), dyson.get("totalSolarSails"));
        Assert.assertEquals(Long.valueOf(20L), dyson.get("totalNodes"));
        Assert.assertEquals(Integer.valueOf(1), dyson.get("overflowGalaxyCount"));
        Assert.assertEquals(Long.valueOf(440L), dyson.get("totalSolarSailToDelete"));
        Assert.assertEquals("750000000000000400000", dyson.get("totalAvailablePowerPoint"));

        List<Map<String, Object>> galaxies = (List<Map<String, Object>>) dyson.get("galaxies");
        Assert.assertEquals(7, galaxies.size());
        Assert.assertEquals("太阳系", galaxies.get(0).get("galaxyZh"));
        Assert.assertEquals("罗斯128", galaxies.get(1).get("galaxyZh"));
        Assert.assertEquals("巴纳德", galaxies.get(2).get("galaxyZh"));
        Assert.assertEquals(Boolean.TRUE, galaxies.get(2).get("overflowing"));
        Assert.assertEquals(Long.valueOf(440L), galaxies.get(2).get("solarSailToDelete"));
        Assert.assertEquals("阿蒙拉", galaxies.get(6).get("galaxyZh"));

        // onlyActive filter returns only the 2 built galaxies
        Map<String, Object> activeOnly = svc.getDyson(null, true);
        Assert.assertEquals(2, ((List<?>) activeOnly.get("galaxies")).size());

        // First periodic overflow check -> emits 1 alert via alerts.emit.v1
        Assert.assertEquals(1, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals(1, ctx.emittedAlerts.size());
        Map<String, Object> alert = ctx.emittedAlerts.get(0);
        Assert.assertEquals("error", alert.get("severity"));
        Assert.assertEquals("ext.tst", alert.get("source"));
        Assert.assertTrue(String.valueOf(alert.get("title")).contains("巴纳德"));
        Assert.assertTrue(String.valueOf(alert.get("message")).contains("440"));

        // Re-check 60s later -> suppressed by 5-min cooldown
        clockMs.addAndGet(60_000L);
        Assert.assertEquals(0, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        // Re-check at +300s from initial trigger -> emits again
        clockMs.addAndGet(240_000L);
        Assert.assertEquals(1, svc.checkAndEmitOverflowAlerts());
        Assert.assertEquals(2, ctx.emittedAlerts.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testWirelessComputationAndReflectiveExtractionHelpers() throws Exception {
        Map<String, String> teamMap = Collections.singletonMap("team-42", "Quantum Team");
        Map<String, String> uuidMap = Collections.singletonMap("team-42", "Alex");

        // 1. Verify reflective extraction on synthetic BigInteger DSP_DataCell POJO
        DummyBigDspCell dummyCell = new DummyBigDspCell();
        DysonGalaxyEntry extractedCell = TstReflectBridge.readDysonCellReflectively(
            dummyCell, "team-42", "TCeti", teamMap, uuidMap);
        Assert.assertNotNull(extractedCell);
        Assert.assertEquals("Quantum Team", extractedCell.teamName);
        Assert.assertEquals("Alex", extractedCell.ownerName);
        Assert.assertEquals("TCeti", extractedCell.galaxy);
        Assert.assertEquals("天仓五", extractedCell.galaxyZh);
        Assert.assertEquals(10_000L, extractedCell.solarSails);
        Assert.assertEquals(20L, extractedCell.nodes);
        Assert.assertEquals(4880L, extractedCell.solarSailToDelete);
        Assert.assertTrue(extractedCell.overflowing);
        Assert.assertTrue(extractedCell.usingBigInteger);
        Assert.assertEquals("5000000000000000000000", extractedCell.maxPowerPoint);
        Assert.assertEquals("1000000000000000000000", extractedCell.usedPowerPoint);
        Assert.assertEquals("4000000000000000000000", extractedCell.availablePowerPoint);
        Assert.assertEquals(20.0D, extractedCell.powerUtilPct, 0.01D);

        // 2. Verify reflective extraction on synthetic WirelessDataPacket + StructureLib-style Vec3Impl
        DummyWirelessPacket dummyPacket = new DummyWirelessPacket();
        WirelessComputationEntry extractedNet = TstReflectBridge.readWirelessPacketReflectively(
            dummyPacket, "team-42", teamMap, uuidMap);
        Assert.assertNotNull(extractedNet);
        Assert.assertEquals("Quantum Team", extractedNet.teamName);
        Assert.assertTrue(extractedNet.wirelessEnabled);
        Assert.assertTrue(extractedNet.astralArrayActive);
        Assert.assertEquals(4L, extractedNet.latestActivatedAstralArray);
        Assert.assertEquals(1_200_000L, extractedNet.upload);
        Assert.assertEquals(450_000L, extractedNet.download);
        Assert.assertEquals(750_000L, extractedNet.netHeadroom);
        Assert.assertTrue(extractedNet.hasPosition);
        Assert.assertEquals(128, extractedNet.x);
        Assert.assertEquals(72, extractedNet.y);
        Assert.assertEquals(-256, extractedNet.z);

        // 3. Verify TstService.getComputation + getOverview aggregation with deficit & surplus teams
        MockContext ctx = new MockContext(tmp.newFolder("tst-comp"));
        MockTstBridge bridge = new MockTstBridge();
        bridge.snapshot.dysonAvailable = true;
        bridge.snapshot.computationAvailable = true;
        bridge.snapshot.computationNetworks.add(extractedNet);

        WirelessComputationEntry deficit = new WirelessComputationEntry();
        deficit.teamId = "team-99";
        deficit.teamName = "Overclockers";
        deficit.wirelessEnabled = true;
        deficit.latestUpload = 100_000L;
        deficit.latestDownload = 150_000L;
        deficit.refreshDerived();
        bridge.snapshot.computationNetworks.add(deficit);

        TstService svc = new TstService(ctx, bridge);
        Map<String, Object> compRes = svc.getComputation(null);
        Assert.assertEquals(Boolean.TRUE, compRes.get("ok"));
        Assert.assertEquals(Boolean.TRUE, compRes.get("available"));
        Assert.assertEquals(Integer.valueOf(2), compRes.get("networkCount"));
        Assert.assertEquals(Integer.valueOf(2), compRes.get("enabledCount"));
        Assert.assertEquals(Integer.valueOf(1), compRes.get("astralArrayActiveCount"));
        Assert.assertEquals(Long.valueOf(1_300_000L), compRes.get("totalUpload"));
        Assert.assertEquals(Long.valueOf(600_000L), compRes.get("totalDownload"));
        Assert.assertEquals(Long.valueOf(700_000L), compRes.get("totalNetHeadroom"));

        List<Map<String, Object>> nets = (List<Map<String, Object>>) compRes.get("networks");
        Assert.assertEquals("Quantum Team", nets.get(0).get("teamName"));
        Assert.assertEquals(Long.valueOf(-50_000L), nets.get(1).get("netHeadroom"));

        // Metric array/collection sum helper check
        Assert.assertEquals(60L, TstReflectBridge.extractMetricLong(new long[] { 10L, 20L, 30L }));
        Assert.assertEquals(15L, TstReflectBridge.extractMetricLong(Arrays.asList(Long.valueOf(5L), Long.valueOf(10L))));
    }

    // ---- Synthetic Reflection Fixtures (Zero com.Nxer.* dependencies) ----

    @SuppressWarnings("unused")
    private static final class DummyBigDspCell {

        public String ownerName = "Alex";
        public long amountDSPSolarSail = 10_000L;
        public long amountDSPNode = 20L;
        public long maxDSPPowerPoint = Long.MAX_VALUE;
        public long usedDSPPowerPoint = 0L;
        public BigInteger maxDSPPowerPointBigInteger = new BigInteger("5000000000000000000000");
        public BigInteger usedDSPPowerPointBigInteger = new BigInteger("1000000000000000000000");

        public boolean shouldUseBigInteger() {
            return true;
        }

        public long getSolarSailToDelete() {
            return 4880L;
        }
    }

    @SuppressWarnings("unused")
    private static final class DummyVec3Impl {

        public int get0() {
            return 128;
        }

        public int get1() {
            return 72;
        }

        public int get2() {
            return -256;
        }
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

    // ---- Test Doubles ----

    private static final class MockTstBridge implements TstBridge {

        final TstBridgeSnapshot snapshot = new TstBridgeSnapshot();

        @Override
        public boolean isDysonAvailable() {
            return snapshot.dysonAvailable;
        }

        @Override
        public boolean isComputationAvailable() {
            return snapshot.computationAvailable;
        }

        @Override
        public String getHealthStatus() {
            if (snapshot.dysonAvailable && snapshot.computationAvailable) {
                return "ACTIVE";
            }
            if (snapshot.dysonAvailable || snapshot.computationAvailable) {
                return "FALLBACK";
            }
            return "FAILED";
        }

        @Override
        public String getDetectedVersion() {
            return "0.8.3";
        }

        @Override
        public String getHealthDetail() {
            return "mock";
        }

        @Override
        public TstBridgeSnapshot readSnapshot() {
            return snapshot;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("TstTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, Long> scheduledPeriods = new LinkedHashMap<String, Long>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<Map<String, Object>> emittedAlerts = new ArrayList<Map<String, Object>>();
        boolean alertsEmitAvailable = false;
        String reportedBridgeName;
        String reportedBridgeStatus;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "tst";
        }

        @Override
        public Logger logger() {
            return log;
        }

        @Override
        public File dataDir() {
            return dir;
        }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override
        public void registerBinaryHandler(BinaryMessageHandler handler) {}

        @Override
        public void publishText(String subTopic, String eventAction, Object payload) {}

        @Override
        public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}

        @Override
        public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return alertsEmitAvailable && TstService.CONTRACT_ALERTS_EMIT.equals(contractKey);
                }

                @Override
                @SuppressWarnings("unchecked")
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

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "unsupported");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override
                public void registerParams(List<ParamDescriptor> descriptors) {}

                @Override
                public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                    return null;
                }

                @Override
                public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier,
            Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> cf = new CompletableFuture<T>();
                cf.completeExceptionally(e);
                return cf;
            }
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledPeriods.put(taskId, Long.valueOf(periodMs));
        }

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override
        public SessionQuery sessions() {
            return null;
        }

        @Override
        public AssetRegistry assets() {
            return null;
        }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.reportedBridgeName = bridgeName;
            this.reportedBridgeStatus = status;
        }
    }
}
