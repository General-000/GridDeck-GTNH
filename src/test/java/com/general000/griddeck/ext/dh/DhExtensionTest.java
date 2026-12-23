package com.general000.griddeck.ext.dh;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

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
    public void testExtensionMetadataRequiredModsAndBridgeHealth() throws Exception {
        File dir = tmp.newFolder("dh-meta");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        DhExtension ext = new DhExtension(bridge);

        Assert.assertEquals("dh", ext.id());
        Assert.assertEquals("Distant Horizons 远景运维", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("distanthorizons"), ext.requiredMods());
        Assert.assertTrue(ext.providedPanels().isEmpty());

        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.dh.ops"));
        Assert.assertTrue(caps.contains("ext.dh.pregen"));
        Assert.assertTrue(caps.contains("ext.dh.sqlite"));

        MockContext ctx = new MockContext(dir);
        ext.onEnable(ctx);

        Assert.assertEquals("distanthorizons", ctx.reportedBridgeName);
        Assert.assertEquals("ACTIVE", ctx.reportedBridgeStatus);
        Assert.assertEquals("2.4.0-preview8", ctx.reportedBridgeVersion);
        Assert.assertTrue(ctx.handlers.containsKey("overview"));
        Assert.assertTrue(ctx.handlers.containsKey("sqlite"));
        Assert.assertTrue(ctx.handlers.containsKey("pregen.start"));
        Assert.assertTrue(ctx.handlers.containsKey("pregen.stop"));
        Assert.assertTrue(ctx.handlers.containsKey("config.set"));

        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains("dh_sqlite_refresh"));
    }

    @Test
    public void testNonOpAndGuestRejectedAcrossAllRpcs() throws Exception {
        File dir = tmp.newFolder("dh-auth");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        MockContext ctx = new MockContext(dir);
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

        // 1. Non-OP player rejected on all 5 RPCs
        assertSecurityRejected(ctx.handlers.get("overview"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("sqlite"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("pregen.start"), "s1", "Steve", false, pregenPayload);
        assertSecurityRejected(ctx.handlers.get("pregen.stop"), "s1", "Steve", false, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("config.set"), "s1", "Steve", false, cfgPayload);

        // 2. Guest username rejected even if op flag were somehow true
        assertSecurityRejected(ctx.handlers.get("overview"), "s2", "Guest@Steve", true, new JsonObject());
        assertSecurityRejected(ctx.handlers.get("pregen.start"), "s2", "guest", true, pregenPayload);
        assertSecurityRejected(ctx.handlers.get("config.set"), "s2", "Guest@Admin", true, cfgPayload);

        // 3. Connected session downgraded in SessionQuery is also rejected
        ctx.sessionOpOverride = Boolean.FALSE;
        assertSecurityRejected(ctx.handlers.get("overview"), "s3", "Admin", true, new JsonObject());

        Assert.assertTrue(bridge.executedCommands.isEmpty());
        Assert.assertTrue(ctx.auditRecords.isEmpty());
        ext.onDisable();
    }

    @Test
    public void testConfigAllowlistValidationAndAudit() throws Exception {
        // Valid allowlist values
        DhOpsService.ValidatedConfigEntry e1 = DhOpsService.validateConfigEntry("numberOfThreads", "4");
        Assert.assertEquals("numberOfThreads", e1.key);
        Assert.assertEquals("4", e1.value);

        DhOpsService.ValidatedConfigEntry e2 = DhOpsService.validateConfigEntry("threadRunTimeRatio", "0.5");
        Assert.assertEquals("0.5", e2.value);

        DhOpsService.ValidatedConfigEntry e3 = DhOpsService.validateConfigEntry("playerBandwidthLimit", "500");
        Assert.assertEquals("500", e3.value);

        DhOpsService.ValidatedConfigEntry e4 = DhOpsService.validateConfigEntry("globalBandwidthLimit", "0");
        Assert.assertEquals("0", e4.value);

        DhOpsService.ValidatedConfigEntry e5 = DhOpsService.validateConfigEntry("generatorPlan", "surface");
        Assert.assertEquals("SURFACE", e5.value);

        // Disallowed keys & out-of-range values
        assertInvalidConfig("enableServerGeneration", "true");
        assertInvalidConfig("databasePath", "/etc/passwd");
        assertInvalidConfig("numberOfThreads; stop", "4");
        assertInvalidConfig("", "4");
        assertInvalidConfig("numberOfThreads", "0");
        assertInvalidConfig("numberOfThreads", "9");
        assertInvalidConfig("numberOfThreads", "2.5");
        assertInvalidConfig("threadRunTimeRatio", "0.05");
        assertInvalidConfig("threadRunTimeRatio", "1.05");
        assertInvalidConfig("threadRunTimeRatio", "NaN");
        assertInvalidConfig("playerBandwidthLimit", "49");
        assertInvalidConfig("playerBandwidthLimit", "5001");
        assertInvalidConfig("globalBandwidthLimit", "-1");
        assertInvalidConfig("globalBandwidthLimit", "50001");
        assertInvalidConfig("generatorPlan", "FULL");

        // End-to-end OP RPC execution & audit check
        File dir = tmp.newFolder("dh-cfg-rpc");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        MockContext ctx = new MockContext(dir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        JsonObject req = new JsonObject();
        req.addProperty("key", "generatorPlan");
        req.addProperty("value", "internal_server");
        @SuppressWarnings("unchecked")
        Map<String, Object> res = (Map<String, Object>) ctx.handlers.get("config.set")
            .handle("op-sid", "AdminOP", true, req);

        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals("/dh config generatorPlan INTERNAL_SERVER", res.get("command"));
        Assert.assertEquals(1, bridge.executedCommands.size());
        Assert.assertEquals("dh config generatorPlan INTERNAL_SERVER", bridge.executedCommands.get(0));
        Assert.assertEquals(1, ctx.auditRecords.size());
        Assert.assertEquals("admin|AdminOP|dh.config.set|generatorPlan", ctx.auditRecords.get(0));
        ext.onDisable();
    }

    @Test
    public void testPregenClampingInjectionGuardAndAudit() throws Exception {
        Assert.assertEquals(8, DhOpsService.clampChunkRadius(1));
        Assert.assertEquals(8, DhOpsService.clampChunkRadius(-10));
        Assert.assertEquals(64, DhOpsService.clampChunkRadius(64));
        Assert.assertEquals(512, DhOpsService.clampChunkRadius(9999));

        File dir = tmp.newFolder("dh-pregen");
        MockDhBridge bridge = new MockDhBridge(dir, null);
        MockContext ctx = new MockContext(dir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        // Clamped low -> 8
        JsonObject startLow = new JsonObject();
        startLow.addProperty("dimension", 0);
        startLow.addProperty("x", 120);
        startLow.addProperty("z", -340);
        startLow.addProperty("chunkRadius", 2);
        @SuppressWarnings("unchecked")
        Map<String, Object> rLow = (Map<String, Object>) ctx.handlers.get("pregen.start")
            .handle("op-sid", "AdminOP", true, startLow);
        Assert.assertEquals(Boolean.TRUE, rLow.get("ok"));
        Assert.assertEquals(Integer.valueOf(8), rLow.get("chunkRadius"));
        Assert.assertEquals(Boolean.TRUE, rLow.get("clamped"));
        Assert.assertEquals("/dh pregen start 0 120 -340 8", rLow.get("command"));

        // Clamped high -> 512
        JsonObject startHigh = new JsonObject();
        startHigh.addProperty("dimension", "-1");
        startHigh.addProperty("x", 0);
        startHigh.addProperty("z", 0);
        startHigh.addProperty("chunkRadius", 2048);
        @SuppressWarnings("unchecked")
        Map<String, Object> rHigh = (Map<String, Object>) ctx.handlers.get("pregen.start")
            .handle("op-sid", "AdminOP", true, startHigh);
        Assert.assertEquals(Integer.valueOf(512), rHigh.get("chunkRadius"));
        Assert.assertEquals("/dh pregen start -1 0 0 512", rHigh.get("command"));

        // Stop pregen
        @SuppressWarnings("unchecked")
        Map<String, Object> rStop = (Map<String, Object>) ctx.handlers.get("pregen.stop")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, rStop.get("ok"));
        Assert.assertEquals("/dh pregen stop", rStop.get("command"));

        // Command injection in dimension must fail before execution
        JsonObject badDim = new JsonObject();
        badDim.addProperty("dimension", "0; stop");
        badDim.addProperty("x", 0);
        badDim.addProperty("z", 0);
        badDim.addProperty("chunkRadius", 32);
        try {
            ctx.handlers.get("pregen.start").handle("op-sid", "AdminOP", true, badDim);
            Assert.fail("Expected IllegalArgumentException for unsafe dimension token");
        } catch (IllegalArgumentException expected) {
            // ok
        }

        Assert.assertEquals(3, bridge.executedCommands.size());
        Assert.assertEquals(3, ctx.auditRecords.size());
        Assert.assertEquals("admin|AdminOP|dh.pregen.start|dim=0 (120,-340) r=8", ctx.auditRecords.get(0));
        Assert.assertEquals("admin|AdminOP|dh.pregen.start|dim=-1 (0,0) r=512", ctx.auditRecords.get(1));
        Assert.assertEquals("admin|AdminOP|dh.pregen.stop|pregen", ctx.auditRecords.get(2));
        ext.onDisable();
    }

    @Test
    public void testTomlConfigParserAndOverviewRpc() throws Exception {
        File dir = tmp.newFolder("dh-toml");
        File toml = new File(dir, "DistantHorizons.toml");
        writeText(toml,
            "# Distant Horizons Server Config\n"
                + "[common.multiThreading]\n"
                + "numberOfThreads = 6 # safe cores\n"
                + "threadRunTimeRatio = 0.75\n"
                + "[server]\n"
                + "playerBandwidthLimit = 1200\n"
                + "globalBandwidthLimit = 6000\n"
                + "generatorPlan = \"INTERNAL_SERVER\"\n"
                + "limitIfServerUnhealthy = true\n");

        Map<String, Object> parsed = DhOpsService.parseDhConfigToml(toml);
        Assert.assertEquals(Boolean.TRUE, parsed.get("found"));
        Assert.assertEquals(Integer.valueOf(6), parsed.get("numberOfThreads"));
        Assert.assertEquals(Double.valueOf(0.75D), parsed.get("threadRunTimeRatio"));
        Assert.assertEquals(Integer.valueOf(1200), parsed.get("playerBandwidthLimit"));
        Assert.assertEquals(Integer.valueOf(6000), parsed.get("globalBandwidthLimit"));
        Assert.assertEquals("INTERNAL_SERVER", parsed.get("generatorPlan"));
        Assert.assertEquals(Boolean.TRUE, parsed.get("limitIfServerUnhealthy"));

        MockDhBridge bridge = new MockDhBridge(dir, toml);
        MockContext ctx = new MockContext(dir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        @SuppressWarnings("unchecked")
        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, ov.get("ok"));
        Assert.assertEquals("ACTIVE", ov.get("healthStatus"));
        @SuppressWarnings("unchecked")
        Map<String, Object> world = (Map<String, Object>) ov.get("world");
        Assert.assertEquals(Integer.valueOf(3), world.get("loadedLevelCount"));
        Assert.assertEquals(Integer.valueOf(42), world.get("chunkUpdateQueuedCount"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pools = (List<Map<String, Object>>) ov.get("threadPools");
        Assert.assertEquals(1, pools.size());
        Assert.assertEquals("fileHandler", pools.get(0).get("id"));
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSqliteDiskScannerOnTempDirsAndCaching() throws Exception {
        File worldDir = tmp.newFolder("dh-world");
        // Dim 0 (Overworld): 2048 sqlite + 512 wal = 2560
        writeDummyBytes(new File(worldDir, "data/DistantHorizons.sqlite"), 2048);
        writeDummyBytes(new File(worldDir, "data/DistantHorizons.sqlite-wal"), 512);

        // Dim -1 (Nether): 4096 sqlite = 4096 (largest!)
        writeDummyBytes(new File(worldDir, "DIM-1/data/DistantHorizons.sqlite"), 4096);

        // Dim 28 (Moon): 0 bytes empty placeholder
        writeDummyBytes(new File(worldDir, "DIM28/data/DistantHorizons.sqlite"), 0);

        // Dim -100 (Deep Dark): 1024 sqlite + 256 wal = 1280
        writeDummyBytes(new File(worldDir, "DIM-100/data/DistantHorizons.sqlite"), 1024);
        writeDummyBytes(new File(worldDir, "DIM-100/data/DistantHorizons.sqlite-wal"), 256);

        // Unrelated region folder should be skipped
        writeDummyBytes(new File(worldDir, "region/r.0.0.mca"), 8192);

        // 1. Disk-only scan without JDBC driver
        DhSqliteSummary diskOnly = DhOpsService.scanSqliteDisk(worldDir, null, 2_000L);
        Assert.assertTrue(diskOnly.worldDirFound);
        Assert.assertFalse(diskOnly.jdbcAvailable);
        Assert.assertEquals(4, diskOnly.dimensionCount);
        Assert.assertEquals(3, diskOnly.populatedCount);
        Assert.assertEquals(2560L + 4096L + 0L + 1280L, diskOnly.totalBytes);

        // Ranked largest first: DIM-1 (4096), Dim 0 (2560), DIM-100 (1280), DIM28 (0)
        Assert.assertEquals(-1, diskOnly.dimensions.get(0).dim);
        Assert.assertEquals("Nether", diskOnly.dimensions.get(0).name);
        Assert.assertEquals(4096L, diskOnly.dimensions.get(0).totalBytes);

        Assert.assertEquals(0, diskOnly.dimensions.get(1).dim);
        Assert.assertEquals("Overworld", diskOnly.dimensions.get(1).name);
        Assert.assertEquals(2048L, diskOnly.dimensions.get(1).sqliteBytes);
        Assert.assertEquals(512L, diskOnly.dimensions.get(1).walBytes);
        Assert.assertEquals(2560L, diskOnly.dimensions.get(1).totalBytes);

        Assert.assertEquals(-100, diskOnly.dimensions.get(2).dim);
        Assert.assertEquals("Deep Dark", diskOnly.dimensions.get(2).name);
        Assert.assertEquals(1280L, diskOnly.dimensions.get(2).totalBytes);

        Assert.assertEquals(28, diskOnly.dimensions.get(3).dim);
        Assert.assertEquals("Moon", diskOnly.dimensions.get(3).name);
        Assert.assertFalse(diskOnly.dimensions.get(3).populated);

        // 2. End-to-end RPC with mock JDBC inspector & 30s caching
        MockDhBridge bridge = new MockDhBridge(worldDir, null);
        bridge.jdbcAvailable = true;
        MockContext ctx = new MockContext(worldDir);
        DhExtension ext = new DhExtension(bridge);
        ext.onEnable(ctx);

        Map<String, Object> first = (Map<String, Object>) ctx.handlers.get("sqlite")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, first.get("ok"));
        Assert.assertEquals(Boolean.FALSE, first.get("cached"));
        Assert.assertEquals(Boolean.TRUE, first.get("jdbcAvailable"));
        Assert.assertEquals(Integer.valueOf(4), first.get("dimensionCount"));
        Assert.assertEquals(Long.valueOf(300L), first.get("totalFullDataRows"));
        Assert.assertEquals(Long.valueOf(150L), first.get("totalChunkHashRows"));

        List<Map<String, Object>> beacons = (List<Map<String, Object>>) first.get("beacons");
        Assert.assertEquals(3, beacons.size());
        Assert.assertEquals("#40dcff", beacons.get(0).get("colorHex"));
        int inspectCountAfterFirst = bridge.jdbcInspectCalls;
        Assert.assertEquals(3, inspectCountAfterFirst);

        // Second call within 30s returns cached result without touching JDBC again
        Map<String, Object> second = (Map<String, Object>) ctx.handlers.get("sqlite")
            .handle("op-sid", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, second.get("cached"));
        Assert.assertEquals(inspectCountAfterFirst, bridge.jdbcInspectCalls);

        ext.onDisable();
    }

    // ---- Test Helpers ----

    private static void assertSecurityRejected(ExtensionMessageHandler handler, String sid, String user,
        boolean op, JsonObject payload) throws Exception {
        try {
            handler.handle(sid, user, op, payload);
            Assert.fail("Expected SecurityException for user=" + user + " op=" + op);
        } catch (SecurityException expected) {
            // expected
        }
    }

    private static void assertInvalidConfig(String key, String value) {
        try {
            DhOpsService.validateConfigEntry(key, value);
            Assert.fail("Expected IllegalArgumentException for key=" + key + " value=" + value);
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void writeText(File f, String content) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            w.write(content);
        }
    }

    private static void writeDummyBytes(File f, int size) throws Exception {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            if (size > 0) {
                fos.write(new byte[size]);
            }
        }
    }

    private static final class MockDhBridge implements DhBridge {

        final File worldDir;
        final File configFile;
        final List<String> executedCommands = new ArrayList<String>();
        boolean jdbcAvailable = false;
        int jdbcInspectCalls = 0;

        MockDhBridge(File worldDir, File configFile) {
            this.worldDir = worldDir;
            this.configFile = configFile;
        }

        @Override
        public boolean isDhAvailable() {
            return true;
        }

        @Override
        public String getHealthStatus() {
            return "ACTIVE";
        }

        @Override
        public String getDetectedVersion() {
            return "2.4.0-preview8";
        }

        @Override
        public String getHealthDetail() {
            return "SharedApi=true, ThreadPoolUtil=true";
        }

        @Override
        public DhOverviewSnapshot captureOverview() {
            DhOverviewSnapshot snap = new DhOverviewSnapshot();
            snap.available = true;
            snap.serverWorldLoaded = true;
            snap.loadedLevelCount = 3;
            snap.loadedLevels.add("Overworld");
            snap.loadedLevels.add("DIM-1");
            snap.loadedLevels.add("DIM28");
            snap.chunkUpdateQueuedCount = 42;
            snap.pregen.running = false;
            snap.pregen.statusString = "Idle";

            DhThreadPoolStat pool = new DhThreadPoolStat("fileHandler", "File Handler");
            pool.available = true;
            pool.activeThreads = 1;
            pool.poolSize = 4;
            pool.maxPoolSize = 4;
            pool.queueSize = 7;
            pool.avgRunTimeMs = 1.25D;
            snap.threadPools.add(pool);

            snap.playersAvailable = true;
            snap.connectedPlayerCount = 1;
            snap.readyPlayerCount = 1;
            DhPlayerSyncStat p = new DhPlayerSyncStat();
            p.name = "AdminOP";
            p.dimension = "Overworld";
            p.ready = true;
            p.transferQueueSize = 3;
            snap.players.add(p);
            return snap;
        }

        @Override
        public File resolveWorldDir() {
            return worldDir;
        }

        @Override
        public File resolveConfigFile() {
            return configFile;
        }

        @Override
        public String resolveDimensionName(int dim) {
            return null;
        }

        @Override
        public boolean isJdbcDriverAvailable() {
            return jdbcAvailable;
        }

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
        final List<String> auditRecords = new ArrayList<String>();
        final List<String> cancelledTasks = new ArrayList<String>();
        String reportedBridgeName;
        String reportedBridgeStatus;
        String reportedBridgeVersion;
        String reportedBridgeDetail;
        Boolean sessionOpOverride = null;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "dh";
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
                public boolean isAvailable(String fullKey) {
                    return false;
                }

                @Override
                public CompletableFuture<ContractResult> call(String fullKey, Object payload, long timeoutMs) {
                    return CompletableFuture.completedFuture(ContractResult.error("UNAVAILABLE", "mock"));
                }

                @Override
                public ContractResult callOnMainSync(String fullKey, Object payload) {
                    return ContractResult.error("UNAVAILABLE", "mock");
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
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> fut = new CompletableFuture<T>();
                fut.completeExceptionally(e);
                return fut;
            }
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {}

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override
                public int activeSessionCount() {
                    return 1;
                }

                @Override
                public boolean isSessionConnected(String sessionId) {
                    return sessionOpOverride != null;
                }

                @Override
                public String getUsername(String sessionId) {
                    return "Admin";
                }

                @Override
                public boolean isOp(String sessionId) {
                    return sessionOpOverride == null || sessionOpOverride.booleanValue();
                }

                @Override
                public Collection<String> getSubscribers(String subTopic) {
                    return Collections.emptyList();
                }
            };
        }

        @Override
        public AssetRegistry assets() {
            return null;
        }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.reportedBridgeName = bridgeName;
            this.reportedBridgeStatus = status;
            this.reportedBridgeVersion = detectedVersion;
            this.reportedBridgeDetail = detail;
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            auditRecords.add(category + "|" + actor + "|" + action + "|" + target);
        }
    }
}
