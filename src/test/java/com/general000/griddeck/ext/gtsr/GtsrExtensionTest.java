package com.general000.griddeck.ext.gtsr;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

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
import com.general000.griddeck.ext.gtsr.bridge.GtsrReflectBridge;
import com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge;
import com.general000.griddeck.ext.gtsr.model.GtsrModels;
import com.general000.griddeck.ext.gtsr.service.GtsrTerminalService;
import com.google.gson.JsonObject;

/**
 * Pure-Java JUnit 4 tests for {@code ext.gtsr}:
 * <ul>
 *   <li>SPI metadata: {@code requiredMods() == ["gtsr"]}, panels, capabilities, Core API v3.</li>
 *   <li>Clean empty fallback when GTSR is absent on classpath.</li>
 *   <li>Guest write blocking across {@code hub.action}, {@code drill.action}, and {@code tcds.flow}.</li>
 *   <li>Safe write subset enforcement (teleport/recycle rejected), TCDS flow clamping, and audit logging.</li>
 *   <li>Debounced cluster shortage/booster-failure alert emission via {@code alerts.emit.v1}.</li>
 * </ul>
 */
public final class GtsrExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataAndRequiredMods() {
        GtsrExtension ext = new GtsrExtension();
        Assert.assertEquals("gtsr", ext.id());
        Assert.assertEquals("蒸汽枢纽终端 (GTSR)", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("gtsr"), ext.requiredMods());
        Assert.assertEquals(Collections.singleton("gtsr.hub"), ext.providedPanels());
        Assert.assertTrue(ext.capabilities().contains("ext.gtsr.hub"));
        Assert.assertTrue(ext.capabilities().contains("ext.gtsr.drilling"));
        Assert.assertTrue(ext.capabilities().contains("ext.gtsr.cluster"));
        Assert.assertTrue(ext.capabilities().contains("ext.gtsr.tcds"));
        Assert.assertEquals(4, ext.capabilities().size());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCleanEmptyFallbackWhenGtsrAbsent() throws Exception {
        File dir = tmp.newFolder("gtsr-absent");
        MockContext ctx = new MockContext(dir);

        // Uses real GtsrReflectBridge without GTSR jar on test classpath
        GtsrExtension ext = new GtsrExtension();
        ext.onEnable(ctx);

        Assert.assertEquals("gtsr", ctx.lastBridgeName);
        Assert.assertEquals("SKIPPED", ctx.lastBridgeStatus);
        Assert.assertEquals("not_loaded", ctx.lastBridgeVersion);

        ExtensionMessageHandler overview = ctx.handlers.get("overview");
        Assert.assertNotNull(overview);
        Map<String, Object> res = (Map<String, Object>) overview.handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals(Boolean.FALSE, res.get("gtsrAvailable"));
        Assert.assertTrue(((List<?>) res.get("hubs")).isEmpty());
        Assert.assertTrue(((List<?>) res.get("drills")).isEmpty());
        Assert.assertTrue(((List<?>) res.get("clusters")).isEmpty());
        Assert.assertTrue(((List<?>) res.get("tcds")).isEmpty());

        Map<String, Object> summary = (Map<String, Object>) res.get("summary");
        Assert.assertEquals(Integer.valueOf(0), summary.get("hubs"));
        Assert.assertEquals(Integer.valueOf(0), summary.get("drills"));
        Assert.assertEquals(Integer.valueOf(0), summary.get("clusters"));
        Assert.assertEquals(Integer.valueOf(0), summary.get("tcds"));

        // Direct bridge check: write gracefully fails without exception when GTSR is absent
        GtsrWorldBridge realBridge = GtsrReflectBridge.create(ctx.logger());
        Assert.assertFalse(realBridge.isGtsrAvailable());
        GtsrModels.GtsrActionResult writeRes = realBridge.setTcdsFlow(0, 10, 64, 10, 500);
        Assert.assertFalse(writeRes.ok);
        Assert.assertEquals("gtsr_unavailable", writeRes.code);

        ext.onDisable();
    }

    @Test
    public void testGuestWriteBlockingOnAllWriteRpcs() throws Exception {
        File dir = tmp.newFolder("gtsr-guest");
        MockContext ctx = new MockContext(dir);
        ctx.guestSessions.add("guest-sid");

        MockBridge bridge = new MockBridge();
        GtsrExtension ext = new GtsrExtension(bridge);
        ext.onEnable(ctx);

        ExtensionMessageHandler hubHandler = ctx.handlers.get("hub.action");
        ExtensionMessageHandler drillHandler = ctx.handlers.get("drill.action");
        ExtensionMessageHandler tcdsHandler = ctx.handlers.get("tcds.flow");
        Assert.assertNotNull(hubHandler);
        Assert.assertNotNull(drillHandler);
        Assert.assertNotNull(tcdsHandler);

        JsonObject hubPayload = new JsonObject();
        hubPayload.addProperty("hubDim", 0);
        hubPayload.addProperty("hubX", 10);
        hubPayload.addProperty("hubY", 64);
        hubPayload.addProperty("hubZ", 20);
        hubPayload.addProperty("nodeDim", 0);
        hubPayload.addProperty("nodeX", 15);
        hubPayload.addProperty("nodeY", 64);
        hubPayload.addProperty("nodeZ", 25);
        hubPayload.addProperty("op", "rename");
        hubPayload.addProperty("name", "Hacked");

        // Blocked by SessionQuery.isGuest(sid)
        assertSecurityBlocked(() -> hubHandler.handle("guest-sid", "Viewer1", false, hubPayload));
        // Blocked by Guest@ username fallback
        assertSecurityBlocked(() -> hubHandler.handle("s2", "Guest@Steve", false, hubPayload));

        JsonObject drillPayload = new JsonObject();
        drillPayload.addProperty("hubDim", 0);
        drillPayload.addProperty("hubX", 10);
        drillPayload.addProperty("hubY", 64);
        drillPayload.addProperty("hubZ", 20);
        drillPayload.addProperty("nodeDim", 0);
        drillPayload.addProperty("nodeX", 15);
        drillPayload.addProperty("nodeY", 64);
        drillPayload.addProperty("nodeZ", 25);
        drillPayload.addProperty("op", "toggle");
        drillPayload.addProperty("active", false);

        assertSecurityBlocked(() -> drillHandler.handle("guest-sid", "Viewer1", false, drillPayload));
        assertSecurityBlocked(() -> drillHandler.handle("s2", "Guest@Steve", false, drillPayload));

        JsonObject tcdsPayload = new JsonObject();
        tcdsPayload.addProperty("dim", 0);
        tcdsPayload.addProperty("x", 10);
        tcdsPayload.addProperty("y", 64);
        tcdsPayload.addProperty("z", 20);
        tcdsPayload.addProperty("flow", 500);

        assertSecurityBlocked(() -> tcdsHandler.handle("guest-sid", "Viewer1", false, tcdsPayload));
        assertSecurityBlocked(() -> tcdsHandler.handle("s2", "guest", false, tcdsPayload));

        // Zero bridge writes or audit records occurred
        Assert.assertEquals(0, bridge.writeCalls.get());
        Assert.assertTrue(ctx.auditRecords.isEmpty());
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSafeWritesClampingAuditAndForbiddenOps() throws Exception {
        File dir = tmp.newFolder("gtsr-writes");
        MockContext ctx = new MockContext(dir);
        MockBridge bridge = new MockBridge();
        GtsrExtension ext = new GtsrExtension(bridge);
        ext.onEnable(ctx);

        ExtensionMessageHandler hubHandler = ctx.handlers.get("hub.action");
        ExtensionMessageHandler drillHandler = ctx.handlers.get("drill.action");
        ExtensionMessageHandler tcdsHandler = ctx.handlers.get("tcds.flow");

        // 1. Forbidden ops (teleport / recycle) rejected even for OP
        JsonObject badHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        badHub.addProperty("op", "teleport");
        assertIllegalArg(() -> hubHandler.handle("s1", "Admin", true, badHub));

        JsonObject badDrill = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        badDrill.addProperty("op", "recycle");
        assertIllegalArg(() -> drillHandler.handle("s1", "Admin", true, badDrill));

        // 2. Safe hub writes (rename, set_mode, set_rate, set_capacity, set_auto)
        JsonObject renameHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        renameHub.addProperty("op", "rename");
        renameHub.addProperty("name", "Steam Line A");
        Map<String, Object> r1 = (Map<String, Object>) hubHandler.handle("s1", "Steve", false, renameHub);
        Assert.assertEquals(Boolean.TRUE, r1.get("ok"));

        JsonObject modeHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        modeHub.addProperty("op", "set_mode");
        modeHub.addProperty("mode", "output");
        Map<String, Object> r2 = (Map<String, Object>) hubHandler.handle("s1", "Steve", false, modeHub);
        Assert.assertEquals(Boolean.TRUE, r2.get("ok"));

        JsonObject rateHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        rateHub.addProperty("op", "set_rate");
        rateHub.addProperty("rate", 64000L);
        Map<String, Object> r3 = (Map<String, Object>) hubHandler.handle("s1", "Steve", false, rateHub);
        Assert.assertEquals(Boolean.TRUE, r3.get("ok"));

        JsonObject capHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        capHub.addProperty("op", "set_capacity");
        capHub.addProperty("capacity", 1000000L);
        Map<String, Object> r4 = (Map<String, Object>) hubHandler.handle("s1", "Steve", false, capHub);
        Assert.assertEquals(Boolean.TRUE, r4.get("ok"));

        JsonObject autoHub = baseNodePayload(0, 10, 64, 20, 0, 11, 64, 21);
        autoHub.addProperty("op", "set_auto");
        autoHub.addProperty("auto", true);
        Map<String, Object> r5 = (Map<String, Object>) hubHandler.handle("s1", "Steve", false, autoHub);
        Assert.assertEquals(Boolean.TRUE, r5.get("ok"));

        // 3. Safe drill writes (toggle, rename)
        JsonObject drillToggle = baseNodePayload(0, 30, 70, 40, -1, 100, 60, 200);
        drillToggle.addProperty("op", "toggle");
        drillToggle.addProperty("active", false);
        Map<String, Object> d1 = (Map<String, Object>) drillHandler.handle("s1", "Steve", false, drillToggle);
        Assert.assertEquals(Boolean.TRUE, d1.get("ok"));

        // 4. TCDS flow clamping (<1 -> 1, >1_000_000 -> 1_000_000)
        JsonObject tcdsLow = new JsonObject();
        tcdsLow.addProperty("dim", 0);
        tcdsLow.addProperty("x", 50);
        tcdsLow.addProperty("y", 65);
        tcdsLow.addProperty("z", 60);
        tcdsLow.addProperty("flow", -42);
        Map<String, Object> t1 = (Map<String, Object>) tcdsHandler.handle("s1", "Steve", false, tcdsLow);
        Assert.assertEquals(Boolean.TRUE, t1.get("ok"));
        Assert.assertEquals(Integer.valueOf(1), t1.get("flow"));
        Assert.assertEquals(1, bridge.lastTcdsFlow);

        JsonObject tcdsHigh = new JsonObject();
        tcdsHigh.addProperty("dim", 0);
        tcdsHigh.addProperty("x", 50);
        tcdsHigh.addProperty("y", 65);
        tcdsHigh.addProperty("z", 60);
        tcdsHigh.addProperty("flow", 99_999_999);
        Map<String, Object> t2 = (Map<String, Object>) tcdsHandler.handle("s1", "Steve", false, tcdsHigh);
        Assert.assertEquals(Boolean.TRUE, t2.get("ok"));
        Assert.assertEquals(Integer.valueOf(GtsrTerminalService.MAX_TCDS_FLOW), t2.get("flow"));
        Assert.assertEquals(GtsrTerminalService.MAX_TCDS_FLOW, bridge.lastTcdsFlow);

        // Verify audit trail captured every valid write
        Assert.assertEquals(8, ctx.auditRecords.size());
        Assert.assertTrue(ctx.auditRecords.get(0).startsWith("ext|Steve|gtsr.hub.rename|D0(10,64,20)|"));
        Assert.assertTrue(ctx.auditRecords.get(5).startsWith("ext|Steve|gtsr.drill.toggle|D0(30,70,40)|"));
        Assert.assertTrue(ctx.auditRecords.get(6).endsWith("|flow=1"));
        Assert.assertTrue(ctx.auditRecords.get(7).endsWith("|flow=1000000"));
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testClusterShortageDebouncedAlertEmission() throws Exception {
        File dir = tmp.newFolder("gtsr-alerts");
        MockContext ctx = new MockContext(dir);
        ctx.alertsContractAvailable = true;

        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockBridge bridge = new MockBridge();
        GtsrModels.LogisticsClusterEntry cluster = new GtsrModels.LogisticsClusterEntry();
        cluster.name = "Main Ore Line";
        cluster.dim = 0;
        cluster.x = 120;
        cluster.y = 64;
        cluster.z = -80;
        cluster.active = true;
        cluster.formed = true;
        cluster.heatPct = 100;
        cluster.steamPerSec = 4000;
        cluster.lubePerSec = 20;
        cluster.steamShortage = true;
        cluster.lubeShortage = false;
        cluster.firstFailingLink = "ORE_WASH";
        cluster.firstFailingLinkIndex = 4;
        cluster.orePerSec = 18.5D;
        cluster.boostersActive = 2;
        cluster.boostersFailed = 1;
        cluster.segmentCount = 6;
        bridge.snapshot.clusters.add(cluster);

        GtsrTerminalService svc = new GtsrTerminalService(ctx, bridge, clock::get);

        // First poll -> emits 1 alert
        Map<String, Object> ov1 = svc.getOverview();
        Map<String, Object> sum1 = (Map<String, Object>) ov1.get("summary");
        Assert.assertEquals(Integer.valueOf(1), sum1.get("clusters"));
        Assert.assertEquals(Integer.valueOf(1), sum1.get("warnings"));
        Assert.assertEquals(1, ctx.emittedAlerts.size());
        Assert.assertEquals("gtsr_cluster_shortage", ctx.emittedAlerts.get(0).get("metric"));

        // Second poll within cooldown (60s later) -> debounced (still 1 alert)
        clock.addAndGet(60_000L);
        svc.getOverview();
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        // Third poll after cooldown (301s after first) -> emits 2nd alert
        clock.addAndGet(241_000L);
        svc.getOverview();
        Assert.assertEquals(2, ctx.emittedAlerts.size());
    }

    // ---- Test Helpers ----

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertSecurityBlocked(ThrowingRunnable r) {
        try {
            r.run();
            Assert.fail("Expected SecurityException for guest write");
        } catch (SecurityException expected) {
            // pass
        } catch (Exception other) {
            Assert.fail("Expected SecurityException but got: " + other);
        }
    }

    private static void assertIllegalArg(ThrowingRunnable r) {
        try {
            r.run();
            Assert.fail("Expected IllegalArgumentException for forbidden op");
        } catch (IllegalArgumentException expected) {
            // pass
        } catch (Exception other) {
            Assert.fail("Expected IllegalArgumentException but got: " + other);
        }
    }

    private static JsonObject baseNodePayload(int hDim, int hX, int hY, int hZ,
        int nDim, int nX, int nY, int nZ) {
        JsonObject o = new JsonObject();
        o.addProperty("hubDim", hDim);
        o.addProperty("hubX", hX);
        o.addProperty("hubY", hY);
        o.addProperty("hubZ", hZ);
        o.addProperty("nodeDim", nDim);
        o.addProperty("nodeX", nX);
        o.addProperty("nodeY", nY);
        o.addProperty("nodeZ", nZ);
        return o;
    }

    private static final class MockBridge implements GtsrWorldBridge {
        final GtsrModels.GtsrOverviewSnapshot snapshot = new GtsrModels.GtsrOverviewSnapshot();
        final AtomicInteger writeCalls = new AtomicInteger(0);
        int lastTcdsFlow = -1;

        MockBridge() {
            snapshot.gtsrAvailable = true;
            snapshot.detectedVersion = "1.21.1";
        }

        @Override
        public boolean isGtsrAvailable() {
            return true;
        }

        @Override
        public String getHealthStatus() {
            return "ACTIVE";
        }

        @Override
        public String getDetectedVersion() {
            return "1.21.1";
        }

        @Override
        public String getHealthDetail() {
            return "Mock GTSR bridge";
        }

        @Override
        public GtsrModels.GtsrOverviewSnapshot scanAll() {
            return snapshot;
        }

        @Override
        public GtsrModels.GtsrActionResult performHubAction(int hubDim, int hubX, int hubY, int hubZ,
            int nodeDim, int nodeX, int nodeY, int nodeZ,
            String op, String name, Boolean outputMode, Long rate, Long capacity, Boolean auto) {
            writeCalls.incrementAndGet();
            return GtsrModels.GtsrActionResult.ok("ok", "op=" + op);
        }

        @Override
        public GtsrModels.GtsrActionResult performDrillAction(int hubDim, int hubX, int hubY, int hubZ,
            int nodeDim, int nodeX, int nodeY, int nodeZ,
            String op, Boolean active, String name) {
            writeCalls.incrementAndGet();
            return GtsrModels.GtsrActionResult.ok("ok", "op=" + op);
        }

        @Override
        public GtsrModels.GtsrActionResult setTcdsFlow(int dim, int x, int y, int z, int flow) {
            writeCalls.incrementAndGet();
            lastTcdsFlow = flow;
            return GtsrModels.GtsrActionResult.ok("ok", "flow=" + flow);
        }
    }

    /** Public helper exposing {@code isGuest(String)} like Core's SessionManager. */
    public static final class MockSessionQuery implements SessionQuery {
        private final Set<String> guests;

        MockSessionQuery(Set<String> guests) {
            this.guests = guests;
        }

        public boolean isGuest(String sessionId) {
            return sessionId != null && guests.contains(sessionId);
        }

        @Override
        public int activeSessionCount() {
            return 1;
        }

        @Override
        public boolean isSessionConnected(String sessionId) {
            return true;
        }

        @Override
        public String getUsername(String sessionId) {
            return "Steve";
        }

        @Override
        public boolean isOp(String sessionId) {
            return false;
        }

        @Override
        public Collection<String> getSubscribers(String subTopic) {
            return Collections.emptyList();
        }
    }

    private static final class MockContext implements GridDeckContext {
        private final File dir;
        private final Logger log = LogManager.getLogger("GtsrExtensionTest");
        final Map<String, ExtensionMessageHandler> handlers = new HashMap<String, ExtensionMessageHandler>();
        final Set<String> guestSessions = new HashSet<String>();
        final List<String> auditRecords = new ArrayList<String>();
        final List<Map<String, Object>> emittedAlerts = new ArrayList<Map<String, Object>>();
        boolean alertsContractAvailable = false;
        String lastBridgeName;
        String lastBridgeStatus;
        String lastBridgeVersion;
        String lastBridgeDetail;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "gtsr";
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
                    return alertsContractAvailable && GtsrTerminalService.CONTRACT_ALERTS_EMIT.equals(contractKey);
                }

                @Override
                @SuppressWarnings("unchecked")
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (GtsrTerminalService.CONTRACT_ALERTS_EMIT.equals(contractKey) && payload instanceof Map) {
                        emittedAlerts.add(new LinkedHashMap<String, Object>((Map<String, Object>) payload));
                        return CompletableFuture.completedFuture(ContractResult.ok(Collections.singletonMap("ok", Boolean.TRUE)));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("unavailable", "not available"));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "not implemented");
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
                public void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> f = new CompletableFuture<T>();
                f.completeExceptionally(e);
                return f;
            }
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {}

        @Override
        public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return new MockSessionQuery(guestSessions);
        }

        @Override
        public AssetRegistry assets() {
            return new AssetRegistry() {
                @Override
                public void registerIconDescriptor(String key, String kind, String regName, int meta) {}

                @Override
                public boolean hasCachedIcon(String key) {
                    return false;
                }
            };
        }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.lastBridgeName = bridgeName;
            this.lastBridgeStatus = status;
            this.lastBridgeVersion = detectedVersion;
            this.lastBridgeDetail = detail;
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            auditRecords.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }
    }
}
