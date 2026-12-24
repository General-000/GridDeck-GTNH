package com.general000.griddeck.ext.dh;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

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
import com.general000.griddeck.ext.dh.bridge.DhBridge;
import com.general000.griddeck.ext.dh.model.DhBeaconCoord;
import com.general000.griddeck.ext.dh.model.DhCommandResult;
import com.general000.griddeck.ext.dh.model.DhDimensionSqliteStat;
import com.general000.griddeck.ext.dh.model.DhOverviewSnapshot;
import com.general000.griddeck.ext.dh.model.DhPlayerSyncStat;
import com.general000.griddeck.ext.dh.model.DhSqliteSummary;
import com.general000.griddeck.ext.dh.model.DhThreadPoolStat;
import com.general000.griddeck.ext.dh.service.DhOpsService;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.dh} (Distant Horizons Server Ops &amp; 59-Dim SQLite Diagnostics).
 */
public final class DhExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testExtensionMetadataRequiredModsAndAccessModes() throws Exception {
        File dir = tmp.newFolder("dh-meta");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        DhExtension ext = new DhExtension(bridge);

        Assert.assertEquals("dh", ext.id());
        Assert.assertEquals("Distant Horizons 远景运维", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("distanthorizons"), ext.requiredMods());
        Assert.assertTrue(ext.providedPanels().isEmpty());

        MockContext ctx = new MockContext(dir);
        ext.onEnable(ctx);

        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("overview"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("sqlite"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("pregen.start"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("pregen.stop"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("config.set"));
        Assert.assertTrue(ctx.scheduledTasks.containsKey(DhExtension.SQLITE_REFRESH_TASK_ID));

        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains(DhExtension.SQLITE_REFRESH_TASK_ID));
    }

    @Test
    public void testNonOpAndRealSessionQueryGuestRejectedAcrossAllRpcs() throws Exception {
        File dir = tmp.newFolder("dh-auth");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        MockContext ctx = new MockContext(dir);
        ctx.guestSessions.add("s-guest");
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        JsonObject pregenPayload = new JsonObject();
        pregenPayload.addProperty("dimension", "0");
        pregenPayload.addProperty("x", 0);
        pregenPayload.addProperty("z", 0);
        pregenPayload.addProperty("chunkRadius", 32);

        JsonObject cfgPayload = new JsonObject();
        cfgPayload.addProperty("key", "numberOfThreads");
        cfgPayload.addProperty("value", "4");

        // Non-OP player rejected
        assertSecurityRejected(ctx.handlers.get("overview"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("sqlite"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("pregen.start"), "s1", "Steve", false, pregenPayload);
        assertSecurityRejected(ctx.handlers.get("pregen.stop"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("config.set"), "s1", "Steve", false, cfgPayload);

        // Real SessionQuery.isGuest(sid) blocks guest even if username is NOT "guest" and op flag mistakenly true
        assertSecurityRejected(ctx.handlers.get("overview"), "s-guest", "NotNamedGuest", true, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("pregen.start"), "s-guest", "NotNamedGuest", true, pregenPayload);
        assertSecurityRejected(ctx.handlers.get("config.set"), "s-guest", "NotNamedGuest", true, cfgPayload);

        // Connected session downgraded in SessionQuery is also rejected
        ctx.sessionOpOverride = Boolean.FALSE;
        assertSecurityRejected(ctx.handlers.get("overview"), "s3", "Admin", true, new JsonObject());

        Assert.assertTrue(bridge.executedCommands.isEmpty());
        Assert.assertTrue("Denied attempts must be audited", ctx.auditRecords.size() >= 8);
        ext.onDisable();
    }

    @Test
    public void testTomlSectionPrecedenceAndMainThreadOverview() throws Exception {
        File dir = tmp.newFolder("dh-toml");
        File toml = new File(dir, "DistantHorizons.toml");
        // [client.*] appears AFTER [common.*] & [server.*], yet common/server MUST take precedence!
        writeText(toml,
            "[common.multiThreading]\n"
                + "numberOfThreads = 6\n"
                + "threadRunTimeRatio = 0.75\n"
                + "[server]\n"
                + "playerBandwidthLimit = 1200\n"
                + "globalBandwidthLimit = 6000\n"
                + "generatorPlan = \"INTERNAL_SERVER\"\n"
                + "limitIfServerUnhealthy = true\n"
                + "[client.multiThreading]\n"
                + "numberOfThreads = 1\n"
                + "threadRunTimeRatio = 0.15\n"
                + "[client.advanced]\n"
                + "playerBandwidthLimit = 99\n");

        Map<String, Object> parsed = DhOpsService.parseDhConfigToml(toml);
        Assert.assertEquals(Boolean.TRUE, parsed.get("found"));
        Assert.assertEquals("common.multiThreading must beat later client.multiThreading",
            Integer.valueOf(6), parsed.get("numberOfThreads"));
        Assert.assertEquals(Double.valueOf(0.75D), parsed.get("threadRunTimeRatio"));
        Assert.assertEquals("server must beat later client.advanced",
            Integer.valueOf(1200), parsed.get("playerBandwidthLimit"));
        Assert.assertEquals(Integer.valueOf(6000), parsed.get("globalBandwidthLimit"));
        Assert.assertEquals("INTERNAL_SERVER", parsed.get("generatorPlan"));
        Assert.assertEquals(Boolean.TRUE, parsed.get("limitIfServerUnhealthy"));

        MockDhBridge bridge = new MockDhBridge(dir, toml);
        MockContext ctx = new MockContext(dir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        int beforeMain = ctx.mainThreadCalls.get();
        @SuppressWarnings("unchecked")
        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, ov.get("ok"));
        Assert.assertEquals("captureOverview MUST execute via ctx.runOnMainThread",
            beforeMain + 1, ctx.mainThreadCalls.get());
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testNonBlockingSqliteRefreshAndAsyncWorkerFlow() throws Exception {
        File worldDir = tmp.newFolder("dh-world");
        writeDummyBytes(new File(worldDir, "data/DistantHorizons.sqlite"), 2048);
        writeDummyBytes(new File(worldDir, "data/DistantHorizons.sqlite-wal"), 512);
        writeDummyBytes(new File(worldDir, "DIM-1/data/DistantHorizons.sqlite"), 4096);
        writeDummyBytes(new File(worldDir, "DIM28/data/DistantHorizons.sqlite"), 0);
        writeDummyBytes(new File(worldDir, "DIM-100/data/DistantHorizons.sqlite"), 1024);
        writeDummyBytes(new File(worldDir, "DIM-100/data/DistantHorizons.sqlite-wal"), 256);

        // 1. Direct disk scan check
        DhSqliteSummary diskOnly = DhOpsService.scanSqliteDisk(worldDir, null, 2_000L);
        Assert.assertEquals(4, diskOnly.dimensionCount);
        Assert.assertEquals(3, diskOnly.populatedCount);
        Assert.assertEquals(-1, diskOnly.dimensions.get(0).dim);

        // 2. RPC never blocks Netty: first call returns refreshing=true immediately; scheduled worker populates cache
        MockDhBridge bridge = new MockDhBridge(worldDir, null);
        bridge.jdbcAvailable = true;
        MockContext ctx = new MockContext(worldDir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        Map<String, Object> immediate = (Map<String, Object>) ctx.handlers.get("sqlite")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, immediate.get("ok"));
        Assert.assertEquals(Boolean.TRUE, immediate.get("refreshing"));
        Assert.assertEquals("Must not run JDBC synchronously on Netty thread", 0, bridge.jdbcInspectCalls);

        // Run the Core scheduled async task
        ctx.scheduledTasks.get(DhExtension.SQLITE_REFRESH_TASK_ID).run();
        Assert.assertEquals(3, bridge.jdbcInspectCalls);
        Assert.assertTrue("Dimension names must be snapshotted on main thread", bridge.dimSnapshotCalls.get() >= 1);

        // Subsequent RPC returns populated cached snapshot immediately
        Map<String, Object> cached = (Map<String, Object>) ctx.handlers.get("sqlite")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, cached.get("cached"));
        Assert.assertEquals(Boolean.FALSE, cached.get("refreshing"));
        Assert.assertEquals(Integer.valueOf(4), cached.get("dimensionCount"));
        Assert.assertEquals(Long.valueOf(300L), cached.get("totalFullDataRows"));

        ext.onDisable();
    }

    @Test
    public void testConfigAllowlistAndPregenClamping() throws Exception {
        Assert.assertEquals(8, DhOpsService.clampChunkRadius(1));
        Assert.assertEquals(512, DhOpsService.clampChunkRadius(9999));

        File dir = tmp.newFolder("dh-pregen");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        MockContext ctx = new MockContext(dir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        JsonObject badDim = new JsonObject();
        badDim.addProperty("dimension", "0; stop");
        badDim.addProperty("x", 0);
        badDim.addProperty("z", 0);
        badDim.addProperty("chunkRadius", 32);
        try {
            ctx.handlers.get("pregen.start").handle("op-sid", "AdminOP", true, badDim);
            Assert.fail("Expected IllegalArgumentException for unsafe dimension token");
        } catch (IllegalArgumentException expected) {}

        JsonObject req = new JsonObject();
        req.addProperty("key", "generatorPlan");
        req.addProperty("value", "internal_server");
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) ctx.handlers.get("config.set")
            .handle("op-sid", "AdminOP", true, req);
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals("dh config generatorPlan INTERNAL_SERVER", bridge.executedCommands.get(0));

        ext.onDisable();
    }

    private static void assertSecurityRejected(ExtensionMessageHandler handler, String sid, String user,
        boolean op, JsonObject payload) throws Exception {
        try {
            handler.handle(sid, user, op, payload);
            Assert.fail("Expected SecurityException for user=" + user + " op=" + op);
        } catch (SecurityException expected) {}
    }

    private static void writeText(File f, String content) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(content);
        }
    }

    private static void writeDummyBytes(File f, int size) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (FileOutputStream fos = new FileOutputStream(f)) {
            if (size > 0) fos.write(new byte[size]);
        }
    }

    private static final class MockDhBridge implements DhBridge {
        final File worldDir;
        final File configFile;
        final List<String> executedCommands = new ArrayList<String>();
        final AtomicInteger dimSnapshotCalls = new AtomicInteger(0);
        boolean jdbcAvailable = false;
        int jdbcInspectCalls = 0;

        MockDhBridge(File worldDir, File configFile) {
            this.worldDir = worldDir;
            this.configFile = configFile;
        }

        @Override public boolean isDhAvailable() { return true; }
        @Override public String getHealthStatus() { return "ACTIVE"; }
        @Override public String getDetectedVersion() { return "2.4.0-preview8"; }
        @Override public String getHealthDetail() { return "SharedApi=true, ThreadPoolUtil=true"; }

        @Override
        public DhOverviewSnapshot captureOverview() {
            DhOverviewSnapshot snap = new DhOverviewSnapshot();
            snap.available = true;
            snap.serverWorldLoaded = true;
            snap.loadedLevelCount = 3;
            snap.chunkUpdateQueuedCount = 42;
            DhThreadPoolStat pool = new DhThreadPoolStat("fileHandler", "File Handler");
            pool.available = true;
            snap.threadPools.add(pool);
            snap.playersAvailable = true;
            snap.connectedPlayerCount = 1;
            snap.readyPlayerCount = 1;
            DhPlayerSyncStat p = new DhPlayerSyncStat();
            p.name = "AdminOP";
            p.ready = true;
            snap.players.add(p);
            return snap;
        }

        @Override public File resolveWorldDir() { return worldDir; }
        @Override public File resolveConfigFile() { return configFile; }
        @Override public String resolveDimensionName(int dim) { return null; }

        @Override
        public Map<Integer, String> snapshotDimensionNames() {
            dimSnapshotCalls.incrementAndGet();
            return Collections.singletonMap(Integer.valueOf(0), "Overworld");
        }

        @Override public boolean isJdbcDriverAvailable() { return jdbcAvailable; }

        @Override
        public boolean inspectSqliteReadOnly(File sqliteFile, int dim, String dimName, DhDimensionSqliteStat stat,
            List<DhBeaconCoord> beaconOut, int maxBeacons, long deadlineNs) {
            jdbcInspectCalls++;
            stat.fullDataRows = 100L;
            stat.chunkHashRows = 50L;
            stat.beaconCount = 1;
            stat.jdbcInspected = true;
            if (beaconOut != null && beaconOut.size() < maxBeacons) {
                beaconOut.add(new DhBeaconCoord(dim, dimName, 64, 70, -128, 64, 220, 255));
            }
            return true;
        }

        @Override
        public DhCommandResult executeServerCommand(String operator, String commandWithoutSlash) {
            executedCommands.add(commandWithoutSlash);
            DhCommandResult r = new DhCommandResult();
            r.ok = true;
            r.command = "/" + commandWithoutSlash;
            r.resultCount = 1;
            r.lines.add("OK: " + commandWithoutSlash);
            return r;
        }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final Logger log = LogManager.getLogger("dh-test");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, Runnable> scheduledTasks = new LinkedHashMap<String, Runnable>();
        final List<String> auditRecords = new ArrayList<String>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final Set<String> guestSessions = new HashSet<String>();
        final AtomicInteger mainThreadCalls = new AtomicInteger(0);
        Boolean sessionOpOverride = null;

        MockContext(File dir) { this.dir = dir; }

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "dh"; }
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
                @Override public boolean isAvailable(String fullKey) { return false; }
                @Override public CompletableFuture<ContractResult> call(String fullKey, Object payload, long timeoutMs) {
                    return CompletableFuture.completedFuture(ContractResult.error("UNAVAILABLE", "mock"));
                }
                @Override public ContractResult callOnMainSync(String fullKey, Object payload) {
                    return ContractResult.error("UNAVAILABLE", "mock");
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
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> fut = new CompletableFuture<T>();
                fut.completeExceptionally(e);
                return fut;
            }
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledTasks.put(taskId, task);
        }
        @Override public void cancelTask(String taskId) { cancelledTasks.add(taskId); }

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 1; }
                @Override public boolean isSessionConnected(String sessionId) { return sessionOpOverride != null; }
                @Override public String getUsername(String sessionId) { return "Admin"; }
                @Override public boolean isOp(String sessionId) {
                    return sessionOpOverride == null || sessionOpOverride.booleanValue();
                }
                @Override public boolean isGuest(String sessionId) { return guestSessions.contains(sessionId); }
                @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
        }

        @Override public AssetRegistry assets() { return null; }
        @Override public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {}
        @Override public void recordAudit(String category, String actor, String action, String target, String details) {
            auditRecords.add(category + "|" + actor + "|" + action + "|" + target);
        }
    }
}
