package com.general000.griddeck.ext.planner;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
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
import com.general000.griddeck.ext.planner.model.PlanTarget;
import com.general000.griddeck.ext.planner.service.PlannerService;

/**
 * Pure-Java unit tests for {@code ext.planner}:
 * <ul>
 *   <li>Disk persistence &amp; reload from {@code ctx.dataDir()/plans.json}</li>
 *   <li>AE stock enrichment, deficit math, and graceful degradation when {@code ae.storage.query.v1} is absent</li>
 *   <li>CRUD, target add/remove, group/query filters, cache count reporting, and 200-plan cap</li>
 *   <li>{@code planner.manage.v1} contract actions ({@code list|create|complete|delete}) &amp; SPI metadata</li>
 * </ul>
 */
public final class PlannerServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testPersistenceReloadAndAeStockDeficitMath() throws Exception {
        File dir = tmp.newFolder("planner-persist");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;
        ctx.aeStock.put("item:gregtech:gt.metaitem.01@11305", Long.valueOf(250L));
        ctx.aeStock.put("item:minecraft:iron_ingot@0", Long.valueOf(1500L));
        ctx.aeStock.put("fluid:sulfuricacid", Long.valueOf(4000L));

        PlannerService svc = new PlannerService(ctx, clock::get);

        // 1. Create plan with initial target
        List<PlanTarget> initTargets = new ArrayList<PlanTarget>();
        initTargets.add(new PlanTarget("", "item:gregtech:gt.metaitem.01@11305", "Polyethylene Sheet", 1000L, false));
        Map<String, Object> createdRes = svc.createPlan(
            "石化产线升级", "产线升级", "优先补齐聚乙烯和硫酸", "high", initTargets, "Alice");
        Assert.assertEquals(Boolean.TRUE, createdRes.get("ok"));
        Map<String, Object> createdPlan = (Map<String, Object>) createdRes.get("plan");
        String planId = String.valueOf(createdPlan.get("id"));
        Assert.assertTrue(new File(dir, PlannerService.FILE_NAME).isFile());
        Assert.assertEquals(Integer.valueOf(1), ctx.cacheCounts.get("plans"));

        // 2. Add surplus item target & fluid target
        clock.addAndGet(1000L);
        Map<String, Object> addIron = svc.addTarget(planId, "item:minecraft:iron_ingot@0", "Iron Ingot", 1000L, false);
        Assert.assertEquals(Boolean.TRUE, addIron.get("ok"));
        String ironTargetId = String.valueOf(((Map<String, Object>) addIron.get("target")).get("id"));

        Map<String, Object> addAcid = svc.addTarget(planId, "sulfuricacid", "Sulfuric Acid", 10000L, true);
        Assert.assertEquals(Boolean.TRUE, addAcid.get("ok"));

        // 3. Create a second plan in another group & toggle it done
        clock.addAndGet(1000L);
        Map<String, Object> plan2Res = svc.createPlan("LV 蒸汽时代收尾", "LV/MV", "建完高炉", "low", null, "Bob");
        String plan2Id = String.valueOf(((Map<String, Object>) plan2Res.get("plan")).get("id"));
        svc.togglePlan(plan2Id, Boolean.TRUE);
        Assert.assertEquals(Integer.valueOf(2), ctx.cacheCounts.get("plans"));

        // 4. Reload from disk into a fresh PlannerService instance
        PlannerService reloaded = new PlannerService(ctx, clock::get);
        Assert.assertEquals(2, reloaded.totalCount());

        // 5. Verify live AE stock enrichment & exact deficit math
        Map<String, Object> listed = reloaded.listPlans("bridge-main", "产线升级", null);
        Assert.assertEquals(Boolean.TRUE, listed.get("ok"));
        Assert.assertEquals(Boolean.TRUE, listed.get("aeAvailable"));
        Assert.assertEquals(Integer.valueOf(2), listed.get("total"));
        Assert.assertEquals(Integer.valueOf(1), listed.get("filtered"));
        Assert.assertEquals(Integer.valueOf(1), listed.get("doneCount"));
        Assert.assertEquals(Integer.valueOf(1), listed.get("activeCount"));

        List<Map<String, Object>> plans = (List<Map<String, Object>>) listed.get("plans");
        Assert.assertEquals(1, plans.size());
        Map<String, Object> p0 = plans.get(0);
        Assert.assertEquals("石化产线升级", p0.get("title"));
        Assert.assertEquals(Integer.valueOf(3), p0.get("targetsTotal"));
        Assert.assertEquals(Integer.valueOf(1), p0.get("targetsMet"));
        // Average progress: (25.0 + 100.0 + 40.0) / 3 = 55.0%
        Assert.assertEquals(55.0D, ((Number) p0.get("progressPct")).doubleValue(), 0.01D);

        List<Map<String, Object>> targets = (List<Map<String, Object>>) p0.get("targets");
        Assert.assertEquals(3, targets.size());

        // Target 0: Polyethylene 250 / 1000 -> deficit 750, progress 25.0%
        Assert.assertEquals(Long.valueOf(250L), targets.get(0).get("have"));
        Assert.assertEquals(Long.valueOf(750L), targets.get(0).get("deficit"));
        Assert.assertEquals(25.0D, ((Number) targets.get(0).get("progressPct")).doubleValue(), 0.01D);
        Assert.assertEquals(Boolean.TRUE, targets.get(0).get("aeAvailable"));

        // Target 1: Iron 1500 / 1000 -> deficit 0, progress capped at 100.0%
        Assert.assertEquals(Long.valueOf(1500L), targets.get(1).get("have"));
        Assert.assertEquals(Long.valueOf(0L), targets.get(1).get("deficit"));
        Assert.assertEquals(100.0D, ((Number) targets.get(1).get("progressPct")).doubleValue(), 0.01D);

        // Target 2: Fluid "sulfuricacid" -> fallback "fluid:sulfuricacid" = 4000 / 10000 -> deficit 6000, 40.0%
        Assert.assertEquals(Long.valueOf(4000L), targets.get(2).get("have"));
        Assert.assertEquals(Long.valueOf(6000L), targets.get(2).get("deficit"));
        Assert.assertEquals(40.0D, ((Number) targets.get(2).get("progressPct")).doubleValue(), 0.01D);
        Assert.assertEquals(Boolean.TRUE, targets.get(2).get("fluid"));

        // 6. Graceful degradation when AE contract becomes unavailable
        ctx.aeAvailable = false;
        Map<String, Object> degraded = reloaded.listPlans("bridge-main", "产线升级", null);
        Assert.assertEquals(Boolean.FALSE, degraded.get("aeAvailable"));
        List<Map<String, Object>> degTargets = (List<Map<String, Object>>) ((List<Map<String, Object>>) degraded.get("plans"))
            .get(0).get("targets");
        Assert.assertEquals(Long.valueOf(0L), degTargets.get(0).get("have"));
        Assert.assertEquals(Long.valueOf(1000L), degTargets.get(0).get("deficit"));
        Assert.assertEquals(0.0D, ((Number) degTargets.get(0).get("progressPct")).doubleValue(), 0.01D);

        // 7. Remove target & verify persisted
        reloaded.removeTarget(planId, ironTargetId);
        PlannerService reloaded2 = new PlannerService(ctx, clock::get);
        Map<String, Object> afterRemove = reloaded2.listPlans(null, null, "石化");
        List<Map<String, Object>> afterPlans = (List<Map<String, Object>>) afterRemove.get("plans");
        Assert.assertEquals(1, afterPlans.size());
        Assert.assertEquals(Integer.valueOf(2), afterPlans.get(0).get("targetsTotal"));

        // 8. Update plan fields & owner delete check
        reloaded2.updatePlan(planId, "石化产线二期", null, "已更新备注", "normal", null, null, "Alice", false);
        boolean nonOwnerBlocked = false;
        try {
            reloaded2.deletePlan(planId, "Bob", false);
        } catch (SecurityException se) {
            nonOwnerBlocked = true;
        }
        Assert.assertTrue("Non-owner non-OP delete must throw SecurityException", nonOwnerBlocked);

        Map<String, Object> deleted = reloaded2.deletePlan(planId, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, deleted.get("deleted"));
        Assert.assertEquals(Integer.valueOf(1), ctx.cacheCounts.get("plans"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testPlannerManageContractAndExtensionLifecycle() throws Exception {
        File dir = tmp.newFolder("planner-contract");
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;
        ctx.aeStock.put("item:minecraft:diamond@0", Long.valueOf(32L));

        PlannerExtension ext = new PlannerExtension();
        Assert.assertEquals("planner", ext.id());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("planner.board"), ext.providedPanels());
        Assert.assertTrue(ext.optional().contains("ae.storage.query.v1"));
        Assert.assertTrue(ext.optional().contains("ae.storage.query_batch.v1"));

        ext.onEnable(ctx);

        // Verify all expected RPCs & contracts registered
        Set<String> rpcs = ctx.handlers.keySet();
        Assert.assertTrue(rpcs.contains("list"));
        Assert.assertTrue(rpcs.contains("create"));
        Assert.assertTrue(rpcs.contains("update"));
        Assert.assertTrue(rpcs.contains("toggle"));
        Assert.assertTrue(rpcs.contains("delete"));
        Assert.assertTrue(rpcs.contains("target.add"));
        Assert.assertTrue(rpcs.contains("target.remove"));

        ContractHandler manageHandler = ctx.providedContracts.get("planner.manage.v1");
        Assert.assertNotNull("planner.manage.v1 must be registered", manageHandler);
        ContractHandler refreshHandler = ctx.providedContracts.get("planner.ops.refresh.v1");
        Assert.assertNotNull("planner.ops.refresh.v1 must be registered", refreshHandler);

        // 1. Contract action: create
        Map<String, Object> createReq = new LinkedHashMap<String, Object>();
        createReq.put("action", "create");
        createReq.put("title", "AI 自动规划：钻石电路产线");
        createReq.put("group", "任务目标");
        createReq.put("priority", "high");
        createReq.put("owner", "AI_Assistant");
        Map<String, Object> tgt = new LinkedHashMap<String, Object>();
        tgt.put("key", "item:minecraft:diamond@0");
        tgt.put("name", "Diamond");
        tgt.put("targetAmount", Long.valueOf(64L));
        createReq.put("targets", Collections.singletonList(tgt));

        ContractResult rCreate = manageHandler.handle(createReq).get();
        Assert.assertTrue(rCreate.isOk());
        Map<String, Object> createdData = (Map<String, Object>) rCreate.getData();
        String planId = String.valueOf(((Map<String, Object>) createdData.get("plan")).get("id"));

        // 2. Contract action: list (enriched with AE diamond stock 32/64 = 50%)
        Map<String, Object> listReq = new LinkedHashMap<String, Object>();
        listReq.put("action", "list");
        listReq.put("group", "任务目标");
        listReq.put("actor", "AI_Assistant");
        ContractResult rList = manageHandler.handle(listReq).get();
        Assert.assertTrue(rList.isOk());
        List<Map<String, Object>> listedPlans = (List<Map<String, Object>>) ((Map<String, Object>) rList.getData()).get("plans");
        Assert.assertEquals(1, listedPlans.size());
        Assert.assertEquals(50.0D, ((Number) listedPlans.get(0).get("progressPct")).doubleValue(), 0.01D);

        // 2b. Default isOp=false must DENY another actor deleting or completing AI_Assistant's plan
        Map<String, Object> evilComplete = new LinkedHashMap<String, Object>();
        evilComplete.put("action", "complete");
        evilComplete.put("id", planId);
        evilComplete.put("actor", "Mallory");
        ContractResult rEvilComplete = manageHandler.handle(evilComplete).get();
        Assert.assertFalse(rEvilComplete.isOk());
        Assert.assertEquals("forbidden", rEvilComplete.getErrorCode());

        Map<String, Object> evilDelete = new LinkedHashMap<String, Object>();
        evilDelete.put("action", "delete");
        evilDelete.put("id", planId);
        evilDelete.put("actor", "Mallory");
        ContractResult rEvilDelete = manageHandler.handle(evilDelete).get();
        Assert.assertFalse(rEvilDelete.isOk());
        Assert.assertEquals("forbidden", rEvilDelete.getErrorCode());

        // 3. Contract action: complete (by owner)
        Map<String, Object> completeReq = new LinkedHashMap<String, Object>();
        completeReq.put("action", "complete");
        completeReq.put("id", planId);
        completeReq.put("actor", "AI_Assistant");
        ContractResult rComplete = manageHandler.handle(completeReq).get();
        Assert.assertTrue(rComplete.isOk());
        Assert.assertEquals(Boolean.TRUE, ((Map<String, Object>) rComplete.getData()).get("done"));

        // 4. Contract ops.refresh
        ContractResult rRefresh = refreshHandler.handle(Collections.singletonMap("force", Boolean.TRUE)).get();
        Assert.assertTrue(rRefresh.isOk());
        Assert.assertEquals(Integer.valueOf(1), ((Map<String, Object>) rRefresh.getData()).get("plans"));
        Assert.assertEquals(Integer.valueOf(1), ((Map<String, Object>) rRefresh.getData()).get("done"));

        // 5. Contract action: delete (by owner)
        Map<String, Object> deleteReq = new LinkedHashMap<String, Object>();
        deleteReq.put("action", "delete");
        deleteReq.put("id", planId);
        deleteReq.put("actor", "AI_Assistant");
        ContractResult rDelete = manageHandler.handle(deleteReq).get();
        Assert.assertTrue(rDelete.isOk());
        Assert.assertEquals(Boolean.TRUE, ((Map<String, Object>) rDelete.getData()).get("deleted"));

        // 6. Invalid action returns ContractResult.error
        ContractResult rInvalid = manageHandler.handle(Collections.singletonMap("action", "unknown_op")).get();
        Assert.assertFalse(rInvalid.isOk());
        Assert.assertEquals("invalid_payload", rInvalid.getErrorCode());

        ext.onServerStopping();
        ext.onDisable();
    }

    @Test
    public void testMaxPlansCapEnforcement() throws Exception {
        File dir = tmp.newFolder("planner-cap");
        MockContext ctx = new MockContext(dir);
        PlannerService svc = new PlannerService(ctx);

        for (int i = 0; i < PlannerService.MAX_PLANS; i++) {
            svc.createPlan("Plan #" + i, "LV/MV", "", "normal", null, "Alice");
        }
        Assert.assertEquals(PlannerService.MAX_PLANS, svc.totalCount());

        boolean threw = false;
        try {
            svc.createPlan("Overflow Plan", "LV/MV", "", "normal", null, "Alice");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        Assert.assertTrue("Creating more than MAX_PLANS must fail", threw);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictOwnershipIsolationAndBatchAeQuery() throws Exception {
        File dir = tmp.newFolder("planner-isolation");
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;
        ctx.aeBatchAvailable = true;
        ctx.aeStock.put("item:minecraft:iron_ingot@0", Long.valueOf(500L));
        ctx.aeStock.put("item:minecraft:gold_ingot@0", Long.valueOf(100L));

        PlannerService svc = new PlannerService(ctx);
        List<PlanTarget> aliceTargets = new ArrayList<PlanTarget>();
        aliceTargets.add(new PlanTarget("", "item:minecraft:iron_ingot@0", "Iron", 1000L, false));
        aliceTargets.add(new PlanTarget("", "item:minecraft:gold_ingot@0", "Gold", 200L, false));
        Map<String, Object> pAlice = (Map<String, Object>) svc.createPlan("Alice Plan", "G1", "", "high", aliceTargets, "Alice").get("plan");
        String aliceId = String.valueOf(pAlice.get("id"));
        String aliceTgtId = String.valueOf(((List<Map<String, Object>>) pAlice.get("targets")).get(0).get("id"));

        Map<String, Object> pBob = (Map<String, Object>) svc.createPlan("Bob Plan", "G2", "", "normal", null, "Bob").get("plan");
        String bobId = String.valueOf(pBob.get("id"));
        Map<String, Object> pUnowned = (Map<String, Object>) svc.createPlan("Server Unowned", "G3", "", "low", null, "").get("plan");
        String unownedId = String.valueOf(pUnowned.get("id"));

        // Alice sees ONLY her own plan and uses batch AE query (1 batch call, 0 single calls)
        Map<String, Object> aliceList = svc.listPlans("b1", null, null, "Alice", false, "OWNER", "");
        Assert.assertEquals(Integer.valueOf(1), aliceList.get("total"));
        Assert.assertEquals(1, ((List<?>) aliceList.get("plans")).size());
        Assert.assertEquals(1, ctx.aeBatchCalls.get());
        Assert.assertEquals(0, ctx.aeQueryCalls.get());

        // GUEST scoped to Alice sees Alice's plan only
        Map<String, Object> guestList = svc.listPlans("b1", null, null, "guest@Alice", false, "GUEST", "Alice");
        Assert.assertEquals(Integer.valueOf(1), guestList.get("total"));

        // OP sees all 3 plans (including unowned)
        Map<String, Object> opList = svc.listPlans("b1", null, null, "Admin", true, "OP", "");
        Assert.assertEquals(Integer.valueOf(3), opList.get("total"));

        // Bob CANNOT update, toggle, addTarget, removeTarget, or delete Alice's plan OR unowned plan
        assertForbidden(() -> svc.updatePlan(aliceId, "Hacked", null, null, null, null, null, "Bob", false));
        assertForbidden(() -> svc.togglePlan(aliceId, Boolean.TRUE, "Bob", false));
        assertForbidden(() -> svc.addTarget(aliceId, "item:minecraft:dirt@0", "Dirt", "", 10L, false, "Bob", false));
        assertForbidden(() -> svc.removeTarget(aliceId, aliceTgtId, "Bob", false));
        assertForbidden(() -> svc.deletePlan(aliceId, "Bob", false));
        assertForbidden(() -> svc.updatePlan(unownedId, "Hacked", null, null, null, null, null, "Bob", false));
        assertForbidden(() -> svc.deletePlan(unownedId, "Bob", false));

        // Bob CAN update his own plan
        Map<String, Object> bobUpdated = svc.updatePlan(bobId, "Bob Plan v2", null, null, null, null, null, "Bob", false);
        Assert.assertEquals(Boolean.TRUE, bobUpdated.get("ok"));
    }

    private static void assertForbidden(Runnable r) {
        boolean denied = false;
        try {
            r.run();
        } catch (SecurityException se) {
            denied = true;
        }
        Assert.assertTrue("Cross-player / unowned mutation must throw SecurityException", denied);
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("PlannerTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, ContractHandler> providedContracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, Integer> cacheCounts = new LinkedHashMap<String, Integer>();
        final Map<String, Long> aeStock = new LinkedHashMap<String, Long>();
        final AtomicInteger aeQueryCalls = new AtomicInteger(0);
        final AtomicInteger aeBatchCalls = new AtomicInteger(0);
        boolean aeAvailable = false;
        boolean aeBatchAvailable = false;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "planner"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                    providedContracts.put("planner." + name + ".v" + version, handler);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    if (aeBatchAvailable && PlannerService.CONTRACT_AE_STORAGE_BATCH.equals(contractKey)) return true;
                    return aeAvailable && PlannerService.CONTRACT_AE_STORAGE.equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (aeBatchAvailable && PlannerService.CONTRACT_AE_STORAGE_BATCH.equals(contractKey)) {
                        aeBatchCalls.incrementAndGet();
                        Map<String, Object> results = new LinkedHashMap<String, Object>();
                        if (payload instanceof Map && ((Map<?, ?>) payload).get("keys") instanceof List) {
                            List<?> keys = (List<?>) ((Map<?, ?>) payload).get("keys");
                            for (Object ko : keys) {
                                String key = String.valueOf(ko);
                                Long cnt = aeStock.get(key);
                                Map<String, Object> entry = new LinkedHashMap<String, Object>();
                                entry.put("found", Boolean.valueOf(cnt != null));
                                entry.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                                entry.put("craftable", Boolean.valueOf(cnt != null));
                                entry.put("displayName", key);
                                results.put(key, entry);
                            }
                        }
                        return CompletableFuture.completedFuture(
                            ContractResult.ok(Collections.singletonMap("results", results)));
                    }
                    if (aeAvailable && PlannerService.CONTRACT_AE_STORAGE.equals(contractKey)) {
                        aeQueryCalls.incrementAndGet();
                        String key = null;
                        if (payload instanceof Map) {
                            Object k = ((Map<?, ?>) payload).get("key");
                            if (k != null) key = String.valueOf(k);
                        }
                        Long cnt = key != null ? aeStock.get(key) : null;
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("found", Boolean.valueOf(cnt != null));
                        m.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                        m.put("craftable", Boolean.valueOf(cnt != null));
                        m.put("displayName", key != null ? key : "");
                        return CompletableFuture.completedFuture(ContractResult.ok(m));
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
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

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

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}
        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return null; }

        @Override
        public void recordCacheCount(String cacheKey, int entries) {
            cacheCounts.put(cacheKey, Integer.valueOf(entries));
        }
    }
}
