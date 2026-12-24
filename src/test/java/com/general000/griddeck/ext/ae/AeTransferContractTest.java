package com.general000.griddeck.ext.ae;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ScopedContextImpl;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.AccessMode;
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
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.impl.Ae2_9x_WorkbenchBridge;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AeNetworkSummary;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AePatternInfo;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeSnapshotData;
import com.general000.griddeck.ext.ae.model.AeStackEntry;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;
import com.general000.griddeck.ext.ae.service.AePatternBufferStore;
import com.general000.griddeck.ext.ae.service.AeSettingsStore;
import com.general000.griddeck.ext.ae.service.AeTerminalWorkbenchService;

/**
 * Security, anti-dupe, and contract regression tests for Wave 2A:
 * 1. P0-5 transferStorageOnMainThread action whitelist, count <= 0 rejection, explicit bridgeId requirement
 * 2. Declarative AccessMode + permanent strict ACL across ae.storage.transfer.v1, ae.storage.query.v1,
 *    and NEW ae.storage.query_batch.v1 (single-pass verification!)
 * 3. P0-6 pattern buffer timeout race anti-dupe & anti-loss guard + 53/54 concurrent stash reservation
 */
public class AeTransferContractTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Logger log;
    private ExecutorService exec;

    @Before
    public void setUp() {
        log = LogManager.getLogger("AeTransferContractTest");
        exec = Executors.newFixedThreadPool(4);
    }

    @After
    public void tearDown() {
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    @Test
    public void testTransferActionWhitelistCountAndBridgeStrictness() {
        // Unknown / typo / blank actions MUST be rejected with ok=false
        Map<String, Object> typo = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "simulate_extract_typo", "item:minecraft:iron_ingot@0", 1L, null);
        assertEquals(Boolean.FALSE, typo.get("ok"));
        assertTrue(String.valueOf(typo.get("message")).contains("不支持的操作"));

        Map<String, Object> blankAction = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "", "item:minecraft:iron_ingot@0", 1L, null);
        assertEquals(Boolean.FALSE, blankAction.get("ok"));

        Map<String, Object> nullAction = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", null, "item:minecraft:iron_ingot@0", 1L, null);
        assertEquals(Boolean.FALSE, nullAction.get("ok"));

        // Non-positive count MUST return ok=false (never ok=true!)
        Map<String, Object> zeroCount = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "extract", "item:minecraft:iron_ingot@0", 0L, null);
        assertEquals(Boolean.FALSE, zeroCount.get("ok"));
        assertEquals(Long.valueOf(0L), zeroCount.get("transferred"));

        Map<String, Object> negCount = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "inject", "item:minecraft:iron_ingot@0", -5L, null);
        assertEquals(Boolean.FALSE, negCount.get("ok"));

        // Missing/blank bridgeId MUST be rejected (never fall back to first active bridge!)
        Map<String, Object> noBridge = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "", "extract", "item:minecraft:iron_ingot@0", 1L, null);
        assertEquals(Boolean.FALSE, noBridge.get("ok"));

        Map<String, Object> nullBridge = com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            null, "simulate_extract", "item:minecraft:iron_ingot@0", 1L, null);
        assertEquals(Boolean.FALSE, nullBridge.get("ok"));

        // Valid whitelisted actions pass pre-validation
        assertEquals(null, com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "extract", "item:minecraft:iron_ingot@0", 8L, null));
        assertEquals(null, com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "simulate_extract", "item:minecraft:iron_ingot@0", 8L, null));
        assertEquals(null, com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "inject", "item:minecraft:iron_ingot@0", 8L, null));
        assertEquals(null, com.general000.griddeck.ext.ae.service.AeTransferValidator.validateRequest(
            "net_alice", "simulate_inject", "item:minecraft:iron_ingot@0", 8L, null));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testEndToEndContractStrictAclQueryBatchAndDeclarativeAccessModes() throws Exception {
        File cfgDir = tmp.newFolder("cfg");
        CoreConfig cfg = new CoreConfig();
        cfg.setConfigDirForTest(cfgDir);

        CoreScheduler sched = new CoreScheduler(log, cfg);
        sched.start();
        sched.onServerTick(); // Bind current test thread as server main thread for callOnMainSync

        SessionManager sessions = new SessionManager(cfg);
        ContractBus bus = new ContractBus(log, cfg, sched);
        TierGovernor tiers = new TierGovernor(cfg);
        AssetCacheService assets = new AssetCacheService(log);
        NetworkRegistry netReg = new NetworkRegistry(log);
        netReg.init(cfgDir);

        netReg.reportNetwork("ae", "net_alice", "Alice Net", "Alice", "healthy", Collections.<String, Object>emptyMap());
        netReg.reportNetwork("ae", "net_bob", "Bob Net", "Bob", "healthy", Collections.<String, Object>emptyMap());
        netReg.reportNetwork("ae", "net_unowned", "Unowned Net", "", "healthy", Collections.<String, Object>emptyMap());

        final AtomicInteger snapshotReads = new AtomicInteger(0);
        AeBridge mockBridge = new AeBridge() {
            @Override public boolean isAvailable() { return true; }
            @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.storage.read"); }
            @Override public boolean renameNetwork(String id, String name) { return true; }

            @Override
            public List<AeNetworkSummary> listNetworks() {
                return Arrays.asList(
                    summary("net_alice", "Alice Net", "Alice"),
                    summary("net_bob", "Bob Net", "Bob"),
                    summary("net_unowned", "Unowned Net", ""));
            }

            @Override
            public AeSnapshotData readNetworkSnapshot(String bridgeId, AssetRegistry assetRegistry) {
                snapshotReads.incrementAndGet();
                AeSnapshotData s = new AeSnapshotData();
                if ("net_alice".equals(bridgeId)) {
                    s.items = Arrays.asList(
                        stack("item:minecraft:iron_ingot@0", "iron", 1000L, true),
                        stack("item:minecraft:gold_ingot@0", "gold", 250L, false));
                } else if ("net_bob".equals(bridgeId)) {
                    s.items = Collections.singletonList(
                        stack("item:minecraft:iron_ingot@0", "iron", 500L, false));
                } else if ("net_unowned".equals(bridgeId)) {
                    s.items = Collections.singletonList(
                        stack("item:minecraft:iron_ingot@0", "iron", 200L, false));
                }
                return s;
            }
        };

        final AtomicInteger transferExecutions = new AtomicInteger(0);
        AeWorkbenchBridge mockWb = new StubWbBridge() {
            @Override
            public Map<String, Object> transferStorageOnMainThread(String bridgeId, String action, String key,
                long count, String nbtBase64) {
                transferExecutions.incrementAndGet();
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("ok", Boolean.TRUE);
                m.put("transferred", Long.valueOf(count));
                m.put("remaining", Long.valueOf(0L));
                return m;
            }
        };

        AeExtension ext = new AeExtension();
        assertEquals("2.6.0", ext.version());
        ExtensionContainer container = new ExtensionContainer("ae", ext);
        GridDeckContext ctx = new ScopedContextImpl(
            4, container, cfg, sched, sessions, bus, tiers, assets, null, netReg, null);

        ext.enableWithBridges(ctx, mockBridge, new FallbackAeCraftBridge(), mockWb, new FallbackAeTopologyBridge());
        try {
            // 1. Verify declarative AccessMode on key handlers
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("networks.list"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("storage.snapshot"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("storage.page"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("fluids.list"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("essentia.list"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("cpu.status"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("cpu.analytics"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("orders.history"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("topology.snapshot"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("craft.simulate"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("craft.tree"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("interfaces.list"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("workbench.recipes"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("catalog.search"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("pattern.buffer.list"));
            assertEquals(AccessMode.READ_ONLY, container.getTextHandlerAccessMode("settings.get"));

            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("networks.rename"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("fluids.pin"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("craft.submit"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("cpu.cancel"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("cpu.suspend"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("workbench.craft"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("pattern.encode"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("pattern.overwrite"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("pattern.swap"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("interfaces.remove_pattern"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("pattern.buffer.stash"));
            assertEquals(AccessMode.WRITE_OWNER, container.getTextHandlerAccessMode("pattern.buffer.pop"));

            assertEquals(AccessMode.ADMIN_OP, container.getTextHandlerAccessMode("settings.set"));
            assertEquals(AccessMode.ADMIN_OP, container.getTextHandlerAccessMode("catalog.reload"));

            // 2. Strict ACL on ae.storage.transfer.v1
            // Missing bridgeId -> INVALID_PAYLOAD
            ContractResult noBid = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload(null, "extract", "item:minecraft:iron_ingot@0", 1L, "Alice", false, "OWNER", ""));
            assertFalse(noBid.isOk());
            assertEquals("INVALID_PAYLOAD", noBid.getErrorCode());

            // Non-owner Bob targeting net_alice -> FORBIDDEN
            ContractResult bobDenied = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload("net_alice", "extract", "item:minecraft:iron_ingot@0", 1L, "Bob", false, "OWNER", ""));
            assertFalse(bobDenied.isOk());
            assertEquals("FORBIDDEN", bobDenied.getErrorCode());

            // GUEST of Alice targeting net_alice -> FORBIDDEN (write access denied to GUEST!)
            ContractResult guestDenied = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload("net_alice", "extract", "item:minecraft:iron_ingot@0", 1L,
                    "guest:Alice:viewer", false, "GUEST", "Alice"));
            assertFalse(guestDenied.isOk());
            assertEquals("FORBIDDEN", guestDenied.getErrorCode());

            // Unowned network by non-OP Alice -> FORBIDDEN
            ContractResult unownedDenied = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload("net_unowned", "extract", "item:minecraft:iron_ingot@0", 1L, "Alice", false, "OWNER", ""));
            assertFalse(unownedDenied.isOk());
            assertEquals("FORBIDDEN", unownedDenied.getErrorCode());
            assertEquals("No denied transfer may invoke underlying bridge", 0, transferExecutions.get());

            // Owner Alice targeting net_alice -> ALLOWED
            ContractResult aliceOk = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload("net_alice", "extract", "item:minecraft:iron_ingot@0", 5L, "Alice", false, "OWNER", ""));
            assertTrue(aliceOk.isOk());
            assertEquals(1, transferExecutions.get());

            // OP targeting net_unowned -> ALLOWED
            ContractResult opOk = bus.callOnMainSync("quest", "ae.storage.transfer.v1",
                transferPayload("net_unowned", "extract", "item:minecraft:iron_ingot@0", 5L, "Admin", true, "OP", ""));
            assertTrue(opOk.isOk());
            assertEquals(2, transferExecutions.get());

            // 3. Strict ACL on ae.storage.query.v1
            Map<String, Object> anonQuery = new LinkedHashMap<String, Object>();
            anonQuery.put("key", "item:minecraft:iron_ingot@0");
            ContractResult anonRes = bus.callOnMainSync("planner", "ae.storage.query.v1", anonQuery);
            assertFalse("Anonymous non-OP query must be FORBIDDEN", anonRes.isOk());
            assertEquals("FORBIDDEN", anonRes.getErrorCode());

            ContractResult bobReadAlice = bus.callOnMainSync("planner", "ae.storage.query.v1",
                queryPayload("net_alice", "item:minecraft:iron_ingot@0", "Bob", false, "OWNER", ""));
            assertFalse(bobReadAlice.isOk());
            assertEquals("FORBIDDEN", bobReadAlice.getErrorCode());

            ContractResult guestReadAlice = bus.callOnMainSync("planner", "ae.storage.query.v1",
                queryPayload("net_alice", "item:minecraft:iron_ingot@0", "guest:Alice:viewer", false, "GUEST", "Alice"));
            assertTrue("Alice's GUEST must be allowed to read net_alice", guestReadAlice.isOk());
            assertEquals(Long.valueOf(1000L), ((Map<String, Object>) guestReadAlice.getData()).get("count"));

            ContractResult guestReadBob = bus.callOnMainSync("planner", "ae.storage.query.v1",
                queryPayload("net_bob", "item:minecraft:iron_ingot@0", "guest:Alice:viewer", false, "GUEST", "Alice"));
            assertFalse("Alice's GUEST must be FORBIDDEN from reading net_bob", guestReadBob.isOk());
            assertEquals("FORBIDDEN", guestReadBob.getErrorCode());

            // 4. NEW ae.storage.query_batch.v1: single-pass + strict actor isolation
            snapshotReads.set(0);
            Map<String, Object> batchReq = new LinkedHashMap<String, Object>();
            batchReq.put("keys", Arrays.asList(
                "item:minecraft:iron_ingot@0",
                "item:minecraft:gold_ingot@0",
                "item:minecraft:diamond@0"));
            batchReq.put("actor", "Alice");
            batchReq.put("op", Boolean.FALSE);
            batchReq.put("role", "OWNER");

            ContractResult batchRes = bus.callOnMainSync("gtmb", "ae.storage.query_batch.v1", batchReq);
            assertTrue(batchRes.isOk());
            Map<String, Object> bData = (Map<String, Object>) batchRes.getData();
            assertEquals(Boolean.TRUE, bData.get("ok"));
            assertEquals("Alice must only query net_alice (never Bob/unowned)", Integer.valueOf(1), bData.get("networksQueried"));
            assertTrue("Batch query must reuse cached snapshot or read at most once", snapshotReads.get() <= 1);
            Map<String, Map<String, Object>> results = (Map<String, Map<String, Object>>) bData.get("results");
            assertEquals(Long.valueOf(1000L), results.get("item:minecraft:iron_ingot@0").get("count"));
            assertEquals(Boolean.TRUE, results.get("item:minecraft:iron_ingot@0").get("craftable"));
            assertEquals(Long.valueOf(250L), results.get("item:minecraft:gold_ingot@0").get("count"));
            assertEquals(Boolean.FALSE, results.get("item:minecraft:gold_ingot@0").get("craftable"));
            assertEquals(Long.valueOf(0L), results.get("item:minecraft:diamond@0").get("count"));

            // OP batch across omitted bridgeId aggregates all 3 networks (1000 + 500 + 200 = 1700)
            Map<String, Object> opBatch = new LinkedHashMap<String, Object>();
            opBatch.put("keys", Collections.singletonList("item:minecraft:iron_ingot@0"));
            opBatch.put("actor", "Admin");
            opBatch.put("op", Boolean.TRUE);
            ContractResult opBatchRes = bus.callOnMainSync("gtmb", "ae.storage.query_batch.v1", opBatch);
            assertTrue(opBatchRes.isOk());
            Map<String, Object> opData = (Map<String, Object>) opBatchRes.getData();
            assertEquals(Integer.valueOf(3), opData.get("networksQueried"));
            Map<String, Map<String, Object>> opResults = (Map<String, Map<String, Object>>) opData.get("results");
            assertEquals(Long.valueOf(1700L), opResults.get("item:minecraft:iron_ingot@0").get("count"));
        } finally {
            ext.onDisable();
            sched.stop();
        }
    }

    @Test
    public void testPatternBufferTimeoutBeforeStartAbortsWithoutMutatingInventory() throws Exception {
        File dataDir = tmp.newFolder("buf-pre-start");
        AeSettingsStore settings = new AeSettingsStore(dataDir, log);
        AePatternBufferStore store = new AePatternBufferStore(dataDir, log);

        AePatternBufferStore.BufferEntry entry = new AePatternBufferStore.BufferEntry();
        entry.nbtBase64 = "PAT_NBT_1";
        entry.primaryOutputName = "Iron Plate";
        AePatternBufferStore.BufferEntry saved = store.stash("Alice", "net1", entry);

        final CountDownLatch releaseQueuedMainTask = new CountDownLatch(1);
        final CountDownLatch queuedTaskDone = new CountDownLatch(1);
        final AtomicInteger insertCalls = new AtomicInteger(0);

        GridDeckContext delayedCtx = new TestAsyncContext(dataDir, log) {
            @Override
            public <T> CompletableFuture<T> runOnMainThread(final Callable<T> task) {
                final CompletableFuture<T> f = new CompletableFuture<T>();
                exec.submit(() -> {
                    try {
                        releaseQueuedMainTask.await(5, TimeUnit.SECONDS);
                        f.complete(task.call());
                    } catch (Throwable t) {
                        f.completeExceptionally(t);
                    } finally {
                        queuedTaskDone.countDown();
                    }
                });
                return f;
            }
        };

        AeWorkbenchBridge wb = new StubWbBridge() {
            @Override
            public InsertPatternOutcome insertPatternNbtToSlot(String b, String iface, int slot, String nbtBase64) {
                insertCalls.incrementAndGet();
                return new InsertPatternOutcome(true, 0, iface, "Bender", "ok");
            }
        };

        AeTerminalWorkbenchService svc = new AeTerminalWorkbenchService(delayedCtx, wb, settings, store, 60L, 500L);

        // 1. Pop times out BEFORE main-thread lambda starts -> CAS(0 -> 2) succeeds, reservation aborted cleanly
        try {
            svc.popPatternFromBuffer("Alice", "net1", saved.bufferId, "0:1:64:1:-1", -1);
            fail("Expected timeout exception when main thread task has not started");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("超时"));
        }

        // 2. Release queued main-thread lambda -> CAS(0 -> 1) MUST fail so insertPatternNbtToSlot is NEVER called!
        releaseQueuedMainTask.countDown();
        assertTrue(queuedTaskDone.await(3, TimeUnit.SECONDS));
        assertEquals("Timed-out lambda MUST NOT mutate IInventory!", 0, insertCalls.get());
        assertEquals("Pattern must remain intact in buffer", 1, store.count("Alice", "net1"));
        assertFalse("Pop reservation must be released after safe pre-start abort", store.isReservedForPop(saved.bufferId));
    }

    @Test
    public void testPatternBufferTimeoutAfterStartReconcilesAndPreReservesStashCapacity() throws Exception {
        File dataDir = tmp.newFolder("buf-post-start");
        AeSettingsStore settings = new AeSettingsStore(dataDir, log);
        AePatternBufferStore store = new AePatternBufferStore(dataDir, log);

        AePatternBufferStore.BufferEntry entry = new AePatternBufferStore.BufferEntry();
        entry.nbtBase64 = "PAT_NBT_STARTED";
        entry.primaryOutputName = "Circuit";
        AePatternBufferStore.BufferEntry saved = store.stash("Alice", "net1", entry);

        final CountDownLatch enteredInsert = new CountDownLatch(1);
        final CountDownLatch allowInsertFinish = new CountDownLatch(1);
        final AtomicInteger insertCalls = new AtomicInteger(0);

        GridDeckContext asyncCtx = new TestAsyncContext(dataDir, log) {
            @Override
            public <T> CompletableFuture<T> runOnMainThread(final Callable<T> task) {
                final CompletableFuture<T> f = new CompletableFuture<T>();
                exec.submit(() -> {
                    try {
                        f.complete(task.call());
                    } catch (Throwable t) {
                        f.completeExceptionally(t);
                    }
                });
                return f;
            }
        };

        AeWorkbenchBridge slowWb = new StubWbBridge() {
            @Override
            public InsertPatternOutcome insertPatternNbtToSlot(String b, String iface, int slot, String nbtBase64) {
                insertCalls.incrementAndGet();
                enteredInsert.countDown();
                try {
                    allowInsertFinish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return new InsertPatternOutcome(true, 4, iface, "Assembler", "ok");
            }

            @Override
            public ExtractedPattern extractPatternNbtFromSlot(String b, String iface, int slot, AssetRegistry a) {
                enteredInsert.countDown();
                try {
                    allowInsertFinish.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return new ExtractedPattern(true, "EXTRACTED_NBT", false, "Motor", "item:motor@0", "item:motor@0",
                    iface, "Assembler", slot, Collections.<AePatternInfo.StackRef>emptyList(),
                    Collections.<AePatternInfo.StackRef>emptyList(), "stashed");
            }
        };

        // Short mainThreadTimeoutMs=60ms, generous reconcileTimeoutMs=2000ms
        AeTerminalWorkbenchService svc = new AeTerminalWorkbenchService(asyncCtx, slowWb, settings, store, 60L, 2000L);

        // Case 1: Pop starts on main thread -> caller hits 60ms timeout AFTER OP_STARTED -> reconciles instead of aborting!
        Future<Map<String, Object>> popFut = exec.submit(
            () -> svc.popPatternFromBuffer("Alice", "net1", saved.bufferId, "0:1:64:1:-1", -1));
        assertTrue("Main thread must enter insertPatternNbtToSlot", enteredInsert.await(3, TimeUnit.SECONDS));
        Thread.sleep(110L); // Exceed 60ms mainThreadTimeoutMs while lambda is ALREADY in OP_STARTED
        allowInsertFinish.countDown();

        Map<String, Object> popRes = popFut.get(3, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, popRes.get("popped"));
        assertEquals(Integer.valueOf(4), popRes.get("slot"));
        assertEquals(1, insertCalls.get());
        assertEquals("Reconciled pop MUST remove entry from buffer (zero duplication!)", 0, store.count("Alice", "net1"));

        // Case 2: 53/54 concurrent stash reservation prevents overflow BEFORE touching main thread!
        for (int i = 0; i < AePatternBufferStore.MAX_SLOTS - 1; i++) {
            AePatternBufferStore.BufferEntry fill = new AePatternBufferStore.BufferEntry();
            fill.nbtBase64 = "FILL_" + i;
            store.stash("Alice", "net1", fill);
        }
        assertEquals(53, store.count("Alice", "net1"));

        final CountDownLatch stash1InProgress = new CountDownLatch(1);
        final CountDownLatch releaseStash1 = new CountDownLatch(1);
        final AtomicInteger extractCalls = new AtomicInteger(0);

        AeWorkbenchBridge stashWb = new StubWbBridge() {
            @Override
            public ExtractedPattern extractPatternNbtFromSlot(String b, String iface, int slot, AssetRegistry a) {
                extractCalls.incrementAndGet();
                stash1InProgress.countDown();
                try {
                    releaseStash1.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
                return new ExtractedPattern(true, "SLOT_54_NBT", false, "Hull", "item:hull@0", "item:hull@0",
                    iface, "Assembler", slot, Collections.<AePatternInfo.StackRef>emptyList(),
                    Collections.<AePatternInfo.StackRef>emptyList(), "stashed");
            }
        };

        AeTerminalWorkbenchService stashSvc = new AeTerminalWorkbenchService(asyncCtx, stashWb, settings, store, 2000L, 2000L);
        Future<Map<String, Object>> stash1 = exec.submit(
            () -> stashSvc.stashPatternToBuffer("Alice", "net1", "0:1:64:1:-1", 0));
        assertTrue(stash1InProgress.await(3, TimeUnit.SECONDS));

        // While stash #1 holds reserved slot #54 in-flight, concurrent stash #2 MUST be rejected immediately!
        try {
            stashSvc.stashPatternToBuffer("Alice", "net1", "0:1:64:1:-1", 1);
            fail("Concurrent 54th/55th stash MUST be rejected by pre-reserved capacity!");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("54"));
        }
        assertEquals("Rejected concurrent stash must NOT invoke extractPatternNbtFromSlot", 1, extractCalls.get());

        releaseStash1.countDown();
        Map<String, Object> stash1Res = stash1.get(3, TimeUnit.SECONDS);
        assertEquals(Boolean.TRUE, stash1Res.get("stashed"));
        assertEquals(54, store.count("Alice", "net1"));
    }

    // ---- Helpers ----

    private static AeNetworkSummary summary(String id, String name, String owner) {
        AeNetworkSummary s = new AeNetworkSummary();
        s.bridgeId = id;
        s.name = name;
        s.owner = owner;
        s.active = true;
        s.powered = true;
        return s;
    }

    private static AeStackEntry stack(String key, String name, long count, boolean craftable) {
        AeStackEntry e = new AeStackEntry();
        e.key = key;
        e.iconKey = key;
        e.stackType = "item";
        e.displayName = name;
        e.regName = key;
        e.count = count;
        e.craftable = craftable;
        return e;
    }

    private static Map<String, Object> transferPayload(String bridgeId, String action, String key, long count,
        String actor, boolean op, String role, String guestOwner) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (bridgeId != null) m.put("bridgeId", bridgeId);
        m.put("action", action);
        m.put("key", key);
        m.put("count", Long.valueOf(count));
        m.put("actor", actor);
        m.put("op", Boolean.valueOf(op));
        m.put("role", role);
        m.put("guestOwner", guestOwner);
        return m;
    }

    private static Map<String, Object> queryPayload(String bridgeId, String key, String actor, boolean op,
        String role, String guestOwner) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (bridgeId != null) m.put("bridgeId", bridgeId);
        m.put("key", key);
        m.put("actor", actor);
        m.put("op", Boolean.valueOf(op));
        m.put("role", role);
        m.put("guestOwner", guestOwner);
        return m;
    }

    private static class StubWbBridge implements AeWorkbenchBridge {
        @Override public boolean isAvailable() { return true; }
        @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.pattern.buffer"); }
        @Override public AeTerminalAccess inspectTerminalAccessOnMainThread(String b, boolean req) {
            return AeTerminalAccess.evaluate(req, 1, 1, 1, 1, 10L);
        }
        @Override public AeWorkbenchPreview previewWorkbenchOnMainThread(String b, List<SlotInput> s, AssetRegistry a) {
            return new AeWorkbenchPreview();
        }
        @Override public AeWorkbenchCraftResult craftWorkbenchOnMainThread(String b, List<SlotInput> s, int t, AssetRegistry a) {
            return new AeWorkbenchCraftResult();
        }
        @Override public List<AeRecipeSummary> searchRecipesOnMainThread(String b, String q, int l, AssetRegistry a) {
            return Collections.emptyList();
        }
        @Override public List<AeCatalogEntry> searchCatalogOnMainThread(String b, String q, String st, int l, AssetRegistry a) {
            return Collections.emptyList();
        }
        @Override public void invalidateCatalogCache() {}
        @Override public AePatternEncodeResult encodePatternOnMainThread(String b, String m, List<SlotInput> i,
            List<SlotInput> o, boolean sub, boolean be, String d, String iface, String auth, AssetRegistry a) {
            return new AePatternEncodeResult();
        }
        @Override public RemovePatternOutcome removeInterfacePatternOnMainThread(String b, String iface, int slot, boolean c) {
            return new RemovePatternOutcome(true, true, "ok");
        }
    }

    private abstract static class TestAsyncContext implements GridDeckContext {
        private final File dataDir;
        private final Logger log;

        TestAsyncContext(File dataDir, Logger log) {
            this.dataDir = dataDir;
            this.log = log;
        }

        @Override public int coreApiVersion() { return 4; }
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
        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 0; }
                @Override public boolean isSessionConnected(String sessionId) { return false; }
                @Override public String getUsername(String sessionId) { return "Alice"; }
                @Override public boolean isOp(String sessionId) { return false; }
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
}
