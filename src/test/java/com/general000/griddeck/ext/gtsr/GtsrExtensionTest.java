package com.general000.griddeck.ext.gtsr;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import net.minecraft.nbt.NBTTagCompound;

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
import com.general000.griddeck.ext.gtsr.bridge.GtsrReflectBridge;
import com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge;
import com.general000.griddeck.ext.gtsr.model.GtsrModels;
import com.general000.griddeck.ext.gtsr.service.GtsrTerminalService;
import com.google.gson.JsonObject;

/**
 * Pure-Java JUnit 4 tests for {@code ext.gtsr}.
 */
public final class GtsrExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataAndRequiredMods() {
        GtsrExtension ext = new GtsrExtension();
        Assert.assertEquals("gtsr", ext.id());
        Assert.assertEquals("蒸汽枢纽终端 (GTSR)", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("gtsr"), ext.requiredMods());
        Assert.assertEquals(Collections.singleton("gtsr.hub"), ext.providedPanels());
        Assert.assertEquals(4, ext.capabilities().size());
    }

    @Test
    public void testParseHubNodeTagPreservesZeroActualRate() {
        NBTTagCompound tagWithZero = new NBTTagCompound();
        tagWithZero.setInteger("x", 10);
        tagWithZero.setInteger("y", 64);
        tagWithZero.setInteger("z", 20);
        tagWithZero.setInteger("dim", 0);
        tagWithZero.setInteger("rate", 100); // 100%
        tagWithZero.setLong("actualRate", 0L); // 0 L/t actual!
        GtsrModels.HubNodeEntry parsedZero = GtsrReflectBridge.parseHubNodeTag(0, tagWithZero);
        Assert.assertEquals(100, parsedZero.ratePct);
        Assert.assertEquals("Must preserve actualRate==0 instead of substituting ratePct", 0L, parsedZero.rate);

        NBTTagCompound tagNoActual = new NBTTagCompound();
        tagNoActual.setInteger("rate", 75);
        GtsrModels.HubNodeEntry parsedFallback = GtsrReflectBridge.parseHubNodeTag(1, tagNoActual);
        Assert.assertEquals(75L, parsedFallback.rate);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCleanEmptyFallbackAndAccessModes() throws Exception {
        File dir = tmp.newFolder("gtsr-absent");
        MockContext ctx = new MockContext(dir);

        GtsrExtension ext = new GtsrExtension();
        ext.onEnable(ctx);

        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("overview"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("hub.action"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("drill.action"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("tcds.flow"));

        Map<String, Object> res = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals(Boolean.FALSE, res.get("gtsrAvailable"));

        GtsrWorldBridge realBridge = GtsrReflectBridge.create(ctx.logger());
        Assert.assertFalse(realBridge.isGtsrAvailable());
        GtsrModels.GtsrActionResult writeRes = realBridge.setTcdsFlow(0, 10, 64, 10, 500, "Steve", false);
        Assert.assertFalse(writeRes.ok);
        Assert.assertEquals("gtsr_unavailable", writeRes.code);

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictReadWriteIsolationAndRealSessionQueryGuest() throws Exception {
        File dir = tmp.newFolder("gtsr-iso");
        MockContext ctx = new MockContext(dir);
        ctx.sessionQuery.addGuest("guest-sid", "Steve");

        MockBridge bridge = new MockBridge();
        GtsrModels.HubArrayEntry steveHub = new GtsrModels.HubArrayEntry();
        steveHub.name = "Steve Steam Hub";
        steveHub.owner = "Steve";
        steveHub.dim = 0;
        steveHub.x = 10;
        steveHub.y = 64;
        steveHub.z = 20;

        GtsrModels.HubArrayEntry bobHub = new GtsrModels.HubArrayEntry();
        bobHub.name = "Bob Steam Hub";
        bobHub.owner = "Bob";
        bobHub.dim = 0;
        bobHub.x = 99;
        bobHub.y = 64;
        bobHub.z = 99;

        bridge.snapshot.hubs.add(steveHub);
        bridge.snapshot.hubs.add(bobHub);

        GtsrExtension ext = new GtsrExtension(bridge);
        ext.onEnable(ctx);

        // 1. Read isolation: Steve sees only Steve's hub; GUEST for Steve sees Steve's; OP sees both
        Map<String, Object> steveOv = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(1, ((List<?>) steveOv.get("hubs")).size());

        Map<String, Object> guestOv = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("guest-sid", "Viewer1", false, new JsonObject());
        Assert.assertEquals(1, ((List<?>) guestOv.get("hubs")).size());

        Map<String, Object> opOv = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s-op", "Admin", true, new JsonObject());
        Assert.assertEquals(2, ((List<?>) opOv.get("hubs")).size());

        // 2. Guest write blocked via real SessionQuery.isGuest(sid) + audited
        JsonObject hubPayload = baseNodePayload(0, 10, 64, 20, 0, 15, 64, 25);
        hubPayload.addProperty("op", "rename");
        hubPayload.addProperty("name", "Hacked");
        assertSecurityBlocked(() -> ctx.handlers.get("hub.action").handle("guest-sid", "Viewer1", false, hubPayload));

        // 3. Cross-player write blocked (Bob trying to mutate Steve's hub at 10,64,20) + audited!
        assertSecurityBlocked(() -> ctx.handlers.get("hub.action").handle("s-bob", "Bob", false, hubPayload));
        Assert.assertEquals(0, bridge.writeCalls.get());
        Assert.assertTrue(ctx.auditRecords.size() >= 2);

        // 4. Owner Steve succeeds on Steve's hub
        Map<String, Object> okRes = (Map<String, Object>) ctx.handlers.get("hub.action")
            .handle("s1", "Steve", false, hubPayload);
        Assert.assertEquals(Boolean.TRUE, okRes.get("ok"));
        Assert.assertEquals(1, bridge.writeCalls.get());

        // 5. OP succeeds on Steve's hub
        Map<String, Object> opRes = (Map<String, Object>) ctx.handlers.get("hub.action")
            .handle("s-op", "Admin", true, hubPayload);
        Assert.assertEquals(Boolean.TRUE, opRes.get("ok"));
        Assert.assertEquals(2, bridge.writeCalls.get());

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
        cluster.owner = "Steve";
        cluster.dim = 0;
        cluster.x = 120;
        cluster.y = 64;
        cluster.z = -80;
        cluster.active = true;
        cluster.formed = true;
        cluster.steamShortage = true;
        cluster.firstFailingLink = "ORE_WASH";
        cluster.boostersFailed = 1;
        bridge.snapshot.clusters.add(cluster);

        GtsrTerminalService svc = new GtsrTerminalService(ctx, bridge, clock::get);

        Map<String, Object> ov1 = svc.getOverview("s1", "Steve", false);
        Map<String, Object> sum1 = (Map<String, Object>) ov1.get("summary");
        Assert.assertEquals(Integer.valueOf(1), sum1.get("clusters"));
        Assert.assertEquals(Integer.valueOf(1), sum1.get("warnings"));
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        clock.addAndGet(60_000L);
        svc.getOverview("s1", "Steve", false);
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        clock.addAndGet(241_000L);
        svc.getOverview("s1", "Steve", false);
        Assert.assertEquals(2, ctx.emittedAlerts.size());
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertSecurityBlocked(ThrowingRunnable r) {
        try {
            r.run();
            Assert.fail("Expected SecurityException");
        } catch (SecurityException expected) {
            // pass
        } catch (Exception other) {
            Assert.fail("Expected SecurityException but got: " + other);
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

        @Override public boolean isGtsrAvailable() { return true; }
        @Override public String getHealthStatus() { return "ACTIVE"; }
        @Override public String getDetectedVersion() { return "1.21.1"; }
        @Override public String getHealthDetail() { return "Mock GTSR bridge"; }
        @Override public GtsrModels.GtsrOverviewSnapshot scanAll() { return snapshot; }

        @Override
        public GtsrModels.GtsrActionResult performHubAction(int hubDim, int hubX, int hubY, int hubZ,
            int nodeDim, int nodeX, int nodeY, int nodeZ,
            String op, String name, Boolean outputMode, Long rate, Long capacity, Boolean auto,
            String callerUser, boolean isOp) {
            if (!isOp) {
                for (GtsrModels.HubArrayEntry h : snapshot.hubs) {
                    if (h.dim == hubDim && h.x == hubX && h.y == hubY && h.z == hubZ) {
                        if (h.owner == null || !h.owner.equalsIgnoreCase(callerUser)) {
                            throw new SecurityException("Owner mismatch");
                        }
                    }
                }
            }
            writeCalls.incrementAndGet();
            return GtsrModels.GtsrActionResult.ok("ok", "op=" + op);
        }

        @Override
        public GtsrModels.GtsrActionResult performDrillAction(int hubDim, int hubX, int hubY, int hubZ,
            int nodeDim, int nodeX, int nodeY, int nodeZ,
            String op, Boolean active, String name, String callerUser, boolean isOp) {
            writeCalls.incrementAndGet();
            return GtsrModels.GtsrActionResult.ok("ok", "op=" + op);
        }

        @Override
        public GtsrModels.GtsrActionResult setTcdsFlow(int dim, int x, int y, int z, int flow,
            String callerUser, boolean isOp) {
            writeCalls.incrementAndGet();
            lastTcdsFlow = flow;
            return GtsrModels.GtsrActionResult.ok("ok", "flow=" + flow);
        }
    }

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();
        void addGuest(String sid, String owner) { guestOwners.put(sid, owner); }
        @Override public int activeSessionCount() { return 1; }
        @Override public boolean isSessionConnected(String sessionId) { return true; }
        @Override public String getUsername(String sessionId) { return "Steve"; }
        @Override public boolean isOp(String sessionId) { return false; }
        @Override public boolean isGuest(String sessionId) { return guestOwners.containsKey(sessionId); }
        @Override public String getRole(String sessionId) { return isGuest(sessionId) ? "GUEST" : "OWNER"; }
        @Override public String getGuestOwner(String sessionId) {
            String v = guestOwners.get(sessionId);
            return v != null ? v : "";
        }
        @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
    }

    private static final class MockContext implements GridDeckContext {
        private final File dir;
        private final Logger log = LogManager.getLogger("GtsrExtensionTest");
        final Map<String, ExtensionMessageHandler> handlers = new HashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new HashMap<String, AccessMode>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();
        final List<String> auditRecords = new ArrayList<String>();
        final List<Map<String, Object>> emittedAlerts = new ArrayList<Map<String, Object>>();
        boolean alertsContractAvailable = false;

        MockContext(File dir) { this.dir = dir; }

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "gtsr"; }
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

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}
                @Override public boolean isAvailable(String contractKey) {
                    return alertsContractAvailable && GtsrTerminalService.CONTRACT_ALERTS_EMIT.equals(contractKey);
                }
                @Override @SuppressWarnings("unchecked")
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (GtsrTerminalService.CONTRACT_ALERTS_EMIT.equals(contractKey) && payload instanceof Map) {
                        emittedAlerts.add(new LinkedHashMap<String, Object>((Map<String, Object>) payload));
                        return CompletableFuture.completedFuture(ContractResult.ok(Collections.singletonMap("ok", Boolean.TRUE)));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("unavailable", "not available"));
                }
                @Override public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "not implemented");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
                @Override public void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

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

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}
        @Override public SessionQuery sessions() { return sessionQuery; }
        @Override public AssetRegistry assets() {
            return new AssetRegistry() {
                @Override public void registerIconDescriptor(String key, String kind, String regName, int meta) {}
                @Override public boolean hasCachedIcon(String key) { return false; }
            };
        }
        @Override public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {}
        @Override public void recordAudit(String category, String actor, String action, String target, String details) {
            auditRecords.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }
    }
}
