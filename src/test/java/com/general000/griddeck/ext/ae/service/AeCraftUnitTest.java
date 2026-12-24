package com.general000.griddeck.ext.ae.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.ae.bridge.AeCraftBridge;
import com.general000.griddeck.ext.ae.model.AeCpuInfo;
import com.general000.griddeck.ext.ae.model.AeCraftPlanItem;
import com.general000.griddeck.ext.ae.model.AeCraftSimResult;
import com.general000.griddeck.ext.ae.model.AeCraftTreeNode;
import com.general000.griddeck.ext.ae.model.AeInterfaceGroup;
import com.general000.griddeck.ext.ae.model.AeOrderRecord;

/**
 * Pure-Java unit tests for AE-2 (B2):
 * - 64-entry LRU cache eviction (65 simulations -> #1 evicted, #65 submittable)
 * - Single-use submit consumption (anti-double-order)
 * - Internal async timeout cancelling underlying AE2 Future (Scheme A)
 * - Order history JSON persistence & reload
 * - Recursive crafting tree cycle detection (A -> B -> A) and maxDepth truncation (C6)
 * - {@code ae.craft.v1} ASYNC contract (simulate, maxBytes guard, request + order history)
 */
public class AeCraftUnitTest {

    private File tempDir;
    private ScheduledExecutorService pool;
    private StubContext ctx;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("griddeck-ae2-test").toFile();
        pool = Executors.newScheduledThreadPool(2);
        ctx = new StubContext(tempDir, pool);
    }

    @After
    public void tearDown() {
        pool.shutdownNow();
        deleteRecursive(tempDir);
    }

    @Test
    public void testLruCacheEvictsOldestAt65AndAllowsSubmitOfLatest() throws Exception {
        StubCraftBridge bridge = new StubCraftBridge();
        AeOrderHistoryStore store = new AeOrderHistoryStore(tempDir, ctx.logger());
        AeCraftCoordinator coord = new AeCraftCoordinator(ctx, bridge, store, 64, 60_000L, 5000L);
        try {
            String firstSimId = null;
            String lastSimId = null;
            for (int i = 1; i <= 65; i++) {
                AeCraftSimResult res = coord.simulateBlocking("b1", "item:test:item_" + i + "@0", 1L, false, false);
                assertTrue("Simulation #" + i + " should be submittable", res.canSubmit);
                assertNotNull(res.simId);
                if (i == 1) firstSimId = res.simId;
                if (i == 65) lastSimId = res.simId;
            }
            assertEquals(64, coord.getCacheSizeForTest());
            assertFalse("1st simulation should have been evicted by LRU", coord.hasSimInCacheForTest(firstSimId));
            assertTrue("65th simulation should remain cached", coord.hasSimInCacheForTest(lastSimId));

            // 65th submits cleanly; second submit of same simId is rejected (single-use)
            Map<String, Object> submitted = coord.submitBlocking("b1", lastSimId, -1, "Starshards456", "web");
            assertEquals(Boolean.TRUE, submitted.get("submitted"));
            try {
                coord.submitBlocking("b1", lastSimId, -1, "Starshards456", "web");
                fail("Expected second submit of same simId to fail");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("已过期"));
            }
        } finally {
            coord.shutdown();
        }
    }

    @Test
    public void testInternalTimeoutCancelsUnderlyingFuture() throws Exception {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        StubCraftBridge hangingBridge = new StubCraftBridge() {
            @Override
            public StartedSimulation beginSimulationOnMainThread(String bridgeId, String key, long amount,
                boolean ignoreMissing, boolean liteMode, AssetRegistry assets) {
                CompletableFuture<Object> neverDone = new CompletableFuture<Object>();
                Future<?> cancelHook = new CompletableFuture<Object>() {
                    @Override
                    public boolean cancel(boolean mayInterruptIfRunning) {
                        cancelled.set(true);
                        return super.cancel(mayInterruptIfRunning);
                    }
                };
                return new StartedSimulation(neverDone, cancelHook, "Slow Item", "Slow Item", "item:slow@0", "item", "");
            }
        };
        AeOrderHistoryStore store = new AeOrderHistoryStore(tempDir, ctx.logger());
        AeCraftCoordinator coord = new AeCraftCoordinator(ctx, hangingBridge, store, 64, 60_000L, 400L);
        try {
            AeCraftSimResult res = coord.simulateAsync("b1", "item:slow@0", 16L, false, false).get(3, TimeUnit.SECONDS);
            assertFalse(res.canSubmit);
            assertNotNull(res.error);
            assertTrue("Error should indicate timeout", res.error.contains("超时"));
            assertTrue("Underlying AE2 future must be cancelled on timeout", cancelled.get());
        } finally {
            coord.shutdown();
        }
    }

    @Test
    public void testOrderHistoryPersistenceAndReload() {
        AeOrderHistoryStore store1 = new AeOrderHistoryStore(tempDir, ctx.logger(), 10);
        for (int i = 1; i <= 12; i++) {
            AeOrderRecord r = new AeOrderRecord();
            r.id = "ord-" + i;
            r.ts = 1000L + i;
            r.bridgeId = (i % 2 == 0) ? "b2" : "b1";
            r.player = "Starshards456";
            r.requester = "web";
            r.key = "item:minecraft:diamond_block@0";
            r.displayName = "钻石块";
            r.amount = i;
            r.status = "submitted";
            store1.record(r);
        }
        assertEquals(10, store1.size());

        // Reload from disk into a fresh store instance
        AeOrderHistoryStore store2 = new AeOrderHistoryStore(tempDir, ctx.logger(), 10);
        assertEquals(10, store2.size());
        List<AeOrderRecord> all = store2.list(null, 50);
        assertEquals("ord-12", all.get(0).id);
        assertEquals("ord-3", all.get(9).id);

        List<AeOrderRecord> onlyB1 = store2.list("b1", 50);
        assertEquals(5, onlyB1.size());
        for (AeOrderRecord r : onlyB1) {
            assertEquals("b1", r.bridgeId);
        }
    }

    @Test
    public void testCraftTreeCycleProtectionAndDepthTruncation() {
        final Map<String, AeCraftTreeBuilder.StackMeta> metas = new HashMap<String, AeCraftTreeBuilder.StackMeta>();
        for (String id : Arrays.asList("A", "B", "D0", "D1", "D2", "D3", "D4", "D5", "D6", "D7", "D8", "D9", "D10")) {
            metas.put(id, new AeCraftTreeBuilder.StackMeta(id, id, id, "", "item", ""));
        }

        // Case 1: Cycle A -> B -> A must terminate cleanly and mark cycle = true
        AeCraftTreeBuilder.DataSource cycleDs = new AeCraftTreeBuilder.DataSource() {
            @Override
            public AeCraftTreeBuilder.StackMeta resolveMeta(String key) {
                return metas.get(key);
            }

            @Override
            public long getStoredCount(String key) {
                return 0L;
            }

            @Override
            public AeCraftTreeBuilder.RecipeLookup findRecipe(String key) {
                if ("A".equals(key)) {
                    return new AeCraftTreeBuilder.RecipeLookup(1L,
                        Collections.singletonList(new AeCraftTreeBuilder.Ingredient(metas.get("B"), 1L)));
                }
                if ("B".equals(key)) {
                    return new AeCraftTreeBuilder.RecipeLookup(1L,
                        Collections.singletonList(new AeCraftTreeBuilder.Ingredient(metas.get("A"), 1L)));
                }
                return null;
            }
        };
        AeCraftTreeBuilder.BuildOutput cycleOut = AeCraftTreeBuilder.build("A", 1L, 8, cycleDs);
        assertTrue(cycleOut.truncated);
        AeCraftTreeNode backEdgeA = cycleOut.root.children.get(0).children.get(0);
        assertEquals("A", backEdgeA.key);
        assertTrue("Back-edge must be marked cycle", backEdgeA.cycle);
        assertTrue(backEdgeA.children.isEmpty());

        // Case 2: Deep chain D0 -> D1 -> ... -> D10 must truncate at maxDepth = 8
        AeCraftTreeBuilder.DataSource deepDs = new AeCraftTreeBuilder.DataSource() {
            @Override
            public AeCraftTreeBuilder.StackMeta resolveMeta(String key) {
                return metas.get(key);
            }

            @Override
            public long getStoredCount(String key) {
                return 0L;
            }

            @Override
            public AeCraftTreeBuilder.RecipeLookup findRecipe(String key) {
                int idx = Integer.parseInt(key.substring(1));
                if (idx < 10) {
                    return new AeCraftTreeBuilder.RecipeLookup(1L,
                        Collections.singletonList(new AeCraftTreeBuilder.Ingredient(metas.get("D" + (idx + 1)), 2L)));
                }
                return null;
            }
        };
        AeCraftTreeBuilder.BuildOutput deepOut = AeCraftTreeBuilder.build("D0", 1L, 12, deepDs);
        assertTrue(deepOut.truncated);
        int depth = 0;
        AeCraftTreeNode cur = deepOut.root;
        while (!cur.children.isEmpty()) {
            cur = cur.children.get(0);
            depth++;
        }
        assertEquals(AeCraftTreeBuilder.MAX_DEPTH_HARD_CAP, depth);
        assertTrue(cur.depthTruncated);
    }

    @Test
    public void testAeCraftV1ContractRequestAndMaxBytesGuard() throws Exception {
        StubCraftBridge bridge = new StubCraftBridge();
        AeOrderHistoryStore store = new AeOrderHistoryStore(tempDir, ctx.logger());
        AeCraftCoordinator coord = new AeCraftCoordinator(ctx, bridge, store, 64, 60_000L, 5000L);
        try {
            // 0. Strict ACL: missing op / unauthorized actor or GUEST must be rejected with FORBIDDEN
            Map<String, Object> guestReq = new LinkedHashMap<String, Object>();
            guestReq.put("action", "request");
            guestReq.put("key", "item:minecraft:diamond_block@0");
            guestReq.put("amount", Long.valueOf(4L));
            guestReq.put("actor", "guest:Alice:viewer");
            guestReq.put("role", "GUEST");
            guestReq.put("guestOwner", "Alice");
            guestReq.put("op", Boolean.FALSE);
            ContractResult guestRes = coord.handleCraftContract(guestReq).get(3, TimeUnit.SECONDS);
            assertFalse("GUEST must be forbidden from ae.craft.v1", guestRes.isOk());
            assertEquals("FORBIDDEN", guestRes.getErrorCode());

            // 1. maxBytes guard rejects oversized job
            Map<String, Object> overReq = new LinkedHashMap<String, Object>();
            overReq.put("action", "request");
            overReq.put("key", "item:minecraft:diamond_block@0");
            overReq.put("amount", Long.valueOf(16L));
            overReq.put("maxBytes", Long.valueOf(100L)); // StubCraftBridge reports 1024 bytes
            overReq.put("requester", "example");
            overReq.put("actor", "example");
            overReq.put("op", Boolean.TRUE);
            ContractResult overRes = coord.handleCraftContract(overReq).get(3, TimeUnit.SECONDS);
            assertFalse(overRes.isOk());
            assertEquals("invalid_payload", overRes.getErrorCode());

            // 2. Normal request auto-resolves bridgeId, submits, and writes requester="example" to order history
            Map<String, Object> okReq = new LinkedHashMap<String, Object>();
            okReq.put("action", "request");
            okReq.put("key", "item:minecraft:diamond_block@0");
            okReq.put("amount", Long.valueOf(4L));
            okReq.put("requester", "example");
            okReq.put("actor", "example");
            okReq.put("op", Boolean.TRUE);
            ContractResult okRes = coord.handleCraftContract(okReq).get(3, TimeUnit.SECONDS);
            assertTrue("Expected contract success, got: " + okRes.getErrorMessage(), okRes.isOk());
            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) okRes.getData();
            assertEquals(Boolean.TRUE, data.get("submitted"));
            assertEquals("CPU #1", data.get("cpuName"));

            List<AeOrderRecord> hist = coord.getOrderHistory(null, 10);
            assertEquals(1, hist.size());
            assertEquals("example", hist.get(0).requester);
            assertEquals(4L, hist.get(0).amount);
        } finally {
            coord.shutdown();
        }
    }

    @Test
    public void testListInterfacesCopiesMetadataAndSubmitValidatesBeforeEvictingSimId() throws Exception {
        StubCraftBridge bridge = new StubCraftBridge() {
            @Override
            public List<AeInterfaceGroup> listInterfacesOnMainThread(String bridgeId, AssetRegistry assets) {
                AeInterfaceGroup g = new AeInterfaceGroup();
                g.interfaceId = "0:10:64:20:3";
                g.name = "Bender";
                g.rawName = "gt.bender";
                g.dim = 0;
                g.x = 10;
                g.y = 64;
                g.z = 20;
                g.side = 3;
                g.rows = 1;
                g.rowSize = 9;
                g.priority = 5;
                g.freeSlots = 8;
                com.general000.griddeck.ext.ae.model.AePatternInfo p = new com.general000.griddeck.ext.ae.model.AePatternInfo();
                p.slot = 0;
                com.general000.griddeck.ext.ae.model.AePatternInfo.StackRef out = new com.general000.griddeck.ext.ae.model.AePatternInfo.StackRef();
                out.key = "item:gt:plate_iron@0";
                out.displayName = "Iron Plate";
                p.outputs.add(out);
                g.patterns.add(p);
                return Collections.singletonList(g);
            }
        };
        AeOrderHistoryStore store = new AeOrderHistoryStore(tempDir, ctx.logger());
        AeCraftCoordinator coord = new AeCraftCoordinator(ctx, bridge, store, 64, 60_000L, 5000L);
        try {
            // 1. Filtered listInterfaces MUST preserve interfaceId, side, and freeSlots
            Map<String, Object> filtered = coord.listInterfaces("b1", "plate");
            @SuppressWarnings("unchecked")
            List<AeInterfaceGroup> groups = (List<AeInterfaceGroup>) filtered.get("groups");
            assertEquals(1, groups.size());
            AeInterfaceGroup copy = groups.get(0);
            assertEquals("0:10:64:20:3", copy.interfaceId);
            assertEquals(3, copy.side);
            assertEquals(8, copy.freeSlots);

            // 2. Mismatched bridgeId or playerName MUST NOT consume simId from cache!
            AeCraftSimResult sim = coord.simulateBlocking("b1", "item:test:circuit@0", 1L, false, false, "Alice");
            assertTrue(sim.canSubmit);
            assertNotNull(sim.simId);

            try {
                coord.submitBlocking(null, "wrong_bridge", sim.simId, -1, "Alice", false, "web");
                fail("Expected IllegalArgumentException for wrong bridgeId");
            } catch (IllegalArgumentException expected) {}
            assertTrue("simId must remain in cache after wrong bridgeId", coord.hasSimInCacheForTest(sim.simId));

            try {
                coord.submitBlocking(null, "b1", sim.simId, -1, "Bob", false, "web");
                fail("Expected SecurityException for mismatched playerName");
            } catch (SecurityException expected) {}
            assertTrue("simId must remain in cache after mismatched playerName", coord.hasSimInCacheForTest(sim.simId));

            Map<String, Object> ok = coord.submitBlocking(null, "b1", sim.simId, -1, "Alice", false, "web");
            assertEquals(Boolean.TRUE, ok.get("submitted"));
            assertFalse("simId must be consumed after valid submit", coord.hasSimInCacheForTest(sim.simId));
        } finally {
            coord.shutdown();
        }
    }

    @Test
    public void testCraftTreeCapsAmountAndAvoidsOverflow() {
        final AeCraftTreeBuilder.StackMeta rootMeta = new AeCraftTreeBuilder.StackMeta("R", "Root", "Root", "", "item", "");
        final AeCraftTreeBuilder.StackMeta leafMeta = new AeCraftTreeBuilder.StackMeta("L", "Leaf", "Leaf", "", "item", "");
        AeCraftTreeBuilder.DataSource ds = new AeCraftTreeBuilder.DataSource() {
            @Override public AeCraftTreeBuilder.StackMeta resolveMeta(String key) { return "R".equals(key) ? rootMeta : leafMeta; }
            @Override public long getStoredCount(String key) { return 0L; }
            @Override public AeCraftTreeBuilder.RecipeLookup findRecipe(String key) {
                if ("R".equals(key)) {
                    return new AeCraftTreeBuilder.RecipeLookup(Long.MAX_VALUE / 4L,
                        Collections.singletonList(new AeCraftTreeBuilder.Ingredient(leafMeta, 1L)));
                }
                return null;
            }
        };
        AeCraftTreeBuilder.BuildOutput out = AeCraftTreeBuilder.build("R", Long.MAX_VALUE, 4, ds);
        assertEquals(AeCraftTreeBuilder.MAX_AMOUNT_HARD_CAP, out.root.required);
        assertEquals(1, out.root.children.size());
        assertEquals(1L, out.root.children.get(0).required);
    }

    // ---- Test Doubles ----

    private static class StubCraftBridge implements AeCraftBridge {
        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public Set<String> probedCapabilities() {
            return Collections.singleton("ext.ae.craft.simulate");
        }

        @Override
        public String findFirstBridgeWithPatternOnMainThread(String key) {
            return "b1";
        }

        @Override
        public StartedSimulation beginSimulationOnMainThread(String bridgeId, String key, long amount,
            boolean ignoreMissing, boolean liteMode, AssetRegistry assets) {
            CompletableFuture<Object> done = CompletableFuture.completedFuture(new Object());
            return new StartedSimulation(done, done, key, key, key, "item", "");
        }

        @Override
        public AeCraftSimResult inspectSimulationOnMainThread(String bridgeId, String targetKey, long amount,
            boolean ignoreMissing, boolean liteMode, StartedSimulation started, Object jobHandle, AssetRegistry assets) {
            AeCraftSimResult r = new AeCraftSimResult();
            r.bridgeId = bridgeId;
            r.targetKey = targetKey;
            r.displayName = targetKey;
            r.enName = targetKey;
            r.iconKey = targetKey;
            r.stackType = "item";
            r.unit = "";
            r.amount = amount;
            r.byteTotal = 1024L;
            r.simulation = false;
            r.canSubmit = true;
            AeCraftPlanItem line = new AeCraftPlanItem();
            line.key = targetKey;
            line.displayName = targetKey;
            line.toCraft = amount;
            r.plan.add(line);
            AeCpuInfo cpu = new AeCpuInfo();
            cpu.index = 0;
            cpu.name = "CPU #1";
            cpu.storageBytes = 65536L;
            cpu.coProcessors = 4;
            cpu.fits = true;
            r.compatibleCpus.add(cpu);
            return r;
        }

        @Override
        public SubmitOutcome submitJobOnMainThread(String bridgeId, Object jobHandle, int cpuIndex, String playerName) {
            return new SubmitOutcome(true, "CPU #1", "已提交至 CPU #1");
        }

        @Override
        public List<AeCpuInfo> listCpusOnMainThread(String bridgeId, AssetRegistry assets) {
            return Collections.emptyList();
        }

        @Override
        public boolean cancelCpuOnMainThread(String bridgeId, int cpuIndex) {
            return true;
        }

        @Override
        public boolean toggleSuspendCpuOnMainThread(String bridgeId, int cpuIndex) {
            return true;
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

    private static final class StubContext implements GridDeckContext {
        private final File dataDir;
        private final ScheduledExecutorService pool;
        private final Logger log = LogManager.getLogger("AeCraftUnitTest");
        private final Map<String, ScheduledFuture<?>> tasks = new HashMap<String, ScheduledFuture<?>>();

        StubContext(File dataDir, ScheduledExecutorService pool) {
            this.dataDir = dataDir;
            this.pool = pool;
        }

        @Override public int coreApiVersion() { return 1; }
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
            pool.execute(() -> {
                try {
                    f.complete(task.call());
                } catch (Throwable t) {
                    f.completeExceptionally(t);
                }
            });
            return f;
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public synchronized void scheduleAsync(String taskId, Runnable task, long periodMs) {
            cancelTask(taskId);
            tasks.put(taskId, pool.scheduleAtFixedRate(task, periodMs, periodMs, TimeUnit.MILLISECONDS));
        }

        @Override
        public synchronized void cancelTask(String taskId) {
            ScheduledFuture<?> f = tasks.remove(taskId);
            if (f != null) f.cancel(false);
        }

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
                @Override public void registerIconDescriptor(String iconKey, String kind, String regName, int meta) {}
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
