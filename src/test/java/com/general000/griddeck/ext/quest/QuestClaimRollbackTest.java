package com.general000.griddeck.ext.quest;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import com.general000.griddeck.ext.quest.bridge.QuestBridge;
import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestGraphNode;
import com.general000.griddeck.ext.quest.model.QuestItemRequirement;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestRewardDto;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;
import com.general000.griddeck.ext.quest.model.QuestTaskDto;
import com.general000.griddeck.ext.quest.service.QuestCoordinatorService;
import com.google.gson.JsonObject;

/**
 * Security, anti-dupe rollback, party concurrency, and isolation tests for {@code ext.quest} (v2.6.0).
 */
public final class QuestClaimRollbackTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testMidInjectFailureRollsBackInjectedItemsAndUnclaimsQuest() throws Exception {
        RollbackMockContext ctx = new RollbackMockContext(tmp.newFolder("quest-mid-inject"));
        String steelKey = "item:gregtech:gt.metaitem.01@11305";
        String diamondKey = "item:minecraft:diamond@0";
        ctx.aeStock.put(steelKey, Long.valueOf(10L));
        ctx.aeStock.put(diamondKey, Long.valueOf(5L));
        // 1st inject (steel) succeeds; 2nd inject (diamond) fails mid-claim!
        ctx.failInjectOnCall = 2;

        RollbackMockBridge bridge = new RollbackMockBridge();
        bridge.details.put("q-two-rw", makeTwoRewardQuest("q-two-rw", steelKey, 4L, diamondKey, 2L));

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);
        Map<String, Object> res = svc.claimQuestRewardToAe(
            "q-two-rw", "bridge-alice", Collections.<Integer, Integer>emptyMap(), "Alice", false, false, "OWNER", "");

        Assert.assertEquals(Boolean.FALSE, res.get("ok"));
        Assert.assertEquals("ae_inject_failed", res.get("code"));
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, res.get("state"));
        Assert.assertEquals("Claim must have been marked before inject", 1, bridge.claimCalls.get());
        Assert.assertEquals("Unclaim rollback must restore UNCLAIMED", 1, bridge.unclaimCalls.get());
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, bridge.details.get("q-two-rw").state);
        Assert.assertEquals("First reward (steel) must be extracted back on rollback",
            Long.valueOf(10L), ctx.aeStock.get(steelKey));
        Assert.assertEquals("Second reward (diamond) must remain unchanged",
            Long.valueOf(5L), ctx.aeStock.get(diamondKey));
        Assert.assertEquals(1, ctx.extractCalls.get());
        // Verify caller identity was propagated to AE contract calls
        Assert.assertFalse(ctx.lastTransferReq.isEmpty());
        Assert.assertEquals("Alice", ctx.lastTransferReq.get("actor"));
        Assert.assertEquals("Alice", ctx.lastTransferReq.get("player"));
        Assert.assertEquals(Boolean.FALSE, ctx.lastTransferReq.get("op"));
        Assert.assertEquals("OWNER", ctx.lastTransferReq.get("role"));
    }

    @Test
    public void testClaimMarkFailurePreventsAnyAeInject() throws Exception {
        RollbackMockContext ctx = new RollbackMockContext(tmp.newFolder("quest-claim-mark-fail"));
        String steelKey = "item:gregtech:gt.metaitem.01@11305";
        ctx.aeStock.put(steelKey, Long.valueOf(10L));

        RollbackMockBridge bridge = new RollbackMockBridge();
        bridge.details.put("q-raced", makeSingleRewardQuest("q-raced", steelKey, 4L));
        bridge.failMarkClaim = true; // Simulates simultaneous in-game claim!

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);
        Map<String, Object> res = svc.claimQuestRewardToAe(
            "q-raced", "bridge-alice", Collections.<Integer, Integer>emptyMap(), "Alice", false);

        Assert.assertEquals(Boolean.FALSE, res.get("ok"));
        Assert.assertEquals("claim_mark_failed", res.get("code"));
        Assert.assertEquals(1, bridge.claimCalls.get());
        Assert.assertEquals("Zero AE inject calls must occur if markClaim failed", 0, ctx.injectCalls.get());
        Assert.assertEquals(Long.valueOf(10L), ctx.aeStock.get(steelKey));
    }

    @Test
    public void testPartyConcurrentClaimLockBlocksSecondPartyMember() throws Exception {
        RollbackMockContext ctx = new RollbackMockContext(tmp.newFolder("quest-party-lock"));
        String steelKey = "item:gregtech:gt.metaitem.01@11305";
        ctx.aeStock.put(steelKey, Long.valueOf(0L));

        RollbackMockBridge bridge = new RollbackMockBridge();
        bridge.details.put("q-party", makeSingleRewardQuest("q-party", steelKey, 4L));
        CountDownLatch enteredClaim = new CountDownLatch(1);
        CountDownLatch releaseClaim = new CountDownLatch(1);
        bridge.claimEnteredLatch = enteredClaim;
        bridge.claimReleaseLatch = releaseClaim;

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> aliceFuture = pool.submit(
                () -> svc.claimQuestRewardToAe("q-party", "bridge-alice",
                    Collections.<Integer, Integer>emptyMap(), "Alice", false));
            Assert.assertTrue("Alice should enter markClaim", enteredClaim.await(2, TimeUnit.SECONDS));

            // Party member Bob attempts concurrent claim on the SAME questId -> immediately rejected as busy!
            Map<String, Object> bobRes = svc.claimQuestRewardToAe(
                "q-party", "bridge-bob", Collections.<Integer, Integer>emptyMap(), "Bob", false);
            Assert.assertEquals(Boolean.FALSE, bobRes.get("ok"));
            Assert.assertEquals("busy", bobRes.get("code"));

            releaseClaim.countDown();
            Map<String, Object> aliceRes = aliceFuture.get(3, TimeUnit.SECONDS);
            Assert.assertEquals(Boolean.TRUE, aliceRes.get("ok"));
            Assert.assertEquals(1, bridge.claimCalls.get());
            Assert.assertEquals(1, ctx.injectCalls.get());
            Assert.assertEquals(Long.valueOf(4L), ctx.aeStock.get(steelKey));
        } finally {
            releaseClaim.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void testMainThreadTimeoutGuardPreventsLateDupeOnSubmit() throws Exception {
        RollbackMockContext ctx = new RollbackMockContext(tmp.newFolder("quest-timeout-guard"));
        String ironKey = "item:minecraft:iron_ingot@0";
        ctx.aeStock.put(ironKey, Long.valueOf(100L));

        RollbackMockBridge bridge = new RollbackMockBridge();
        QuestDetail q = new QuestDetail();
        q.questId = "q-timeout";
        q.name = "Iron Delivery";
        q.state = QuestGraphNode.STATE_UNLOCKED;
        q.canSubmit = true;
        QuestTaskDto t = new QuestTaskDto();
        t.index = 0;
        t.type = QuestTaskDto.TYPE_RETRIEVAL;
        t.consume = true;
        t.submittable = true;
        QuestItemRequirement req = new QuestItemRequirement();
        req.index = 0;
        req.stackType = "item";
        req.key = ironKey;
        req.iconKey = ironKey;
        req.displayName = "Iron Ingot";
        req.required = 64L;
        t.items.add(req);
        q.tasks.add(t);
        bridge.details.put("q-timeout", q);

        // Defer the 3rd main-thread call (1=targetDetail, 2=currentDetail, 3=submitTaskOnMainThread)
        ctx.deferMainThreadCallIndex = 3;
        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge, 120L);

        Map<String, Object> res = svc.submitQuestTask("q-timeout", 0, "bridge-alice", false, "Alice", false);
        Assert.assertEquals(Boolean.FALSE, res.get("ok"));
        Assert.assertEquals("submit_timeout", res.get("code"));
        Assert.assertEquals("Escrow must be 100% refunded when timed out before start",
            Long.valueOf(100L), ctx.aeStock.get(ironKey));

        // Now run the deferred main-thread task -> AtomicInteger CAS must abort it with ZERO BQ mutation!
        ctx.flushDeferredMainThreadTasks();
        Assert.assertEquals("Aborted lambda must never invoke bridge.submitTaskOnMainThread",
            0, bridge.submitCalls.get());
        Assert.assertEquals(QuestGraphNode.STATE_UNLOCKED, q.state);
    }

    @Test
    public void testCrossPlayerBridgeIdAndPlayerReadIsolation() throws Exception {
        RollbackMockContext ctx = new RollbackMockContext(tmp.newFolder("quest-isolation"));
        ctx.accessibleNetworksBySession.put("sid-alice", Collections.singletonMap("bridge-alice", Boolean.TRUE));

        RollbackMockBridge bridge = new RollbackMockBridge();
        bridge.details.put("q-iso", makeSingleRewardQuest("q-iso", "item:minecraft:iron_ingot@0", 4L));
        bridge.samePartyPairs.add("alice|bob");

        QuestExtension ext = new QuestExtension(bridge);
        ext.onEnable(ctx);

        // Verify explicit AccessMode registration on every handler
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("lines.list"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("line.graph"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("detail"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("search"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("submit"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("claim"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("claim.all"));

        // 1. Cross-player bridgeId on detail/submit/claim/claim.all MUST be rejected for non-OP Alice
        JsonObject badBridgeDetail = new JsonObject();
        badBridgeDetail.addProperty("questId", "q-iso");
        badBridgeDetail.addProperty("bridgeId", "bridge-charlie");
        try {
            ctx.handlers.get("detail").handle("sid-alice", "Alice", false, badBridgeDetail);
            Assert.fail("Non-OP Alice must not read Charlie's bridgeId");
        } catch (SecurityException expected) {}

        JsonObject badBridgeClaim = new JsonObject();
        badBridgeClaim.addProperty("questId", "q-iso");
        badBridgeClaim.addProperty("bridgeId", "bridge-charlie");
        try {
            ctx.handlers.get("claim").handle("sid-alice", "Alice", false, badBridgeClaim);
            Assert.fail("Non-OP Alice must not claim to Charlie's bridgeId");
        } catch (SecurityException expected) {}

        JsonObject badBridgeClaimAll = new JsonObject();
        badBridgeClaimAll.addProperty("bridgeId", "bridge-charlie");
        try {
            ctx.handlers.get("claim.all").handle("sid-alice", "Alice", false, badBridgeClaimAll);
            Assert.fail("Non-OP Alice must not claim.all to Charlie's bridgeId");
        } catch (SecurityException expected) {}

        // 2. Non-OP Alice CANNOT read Charlie's quests (not in party)
        JsonObject charlieRead = new JsonObject();
        charlieRead.addProperty("player", "Charlie");
        try {
            ctx.handlers.get("lines.list").handle("sid-alice", "Alice", false, charlieRead);
            Assert.fail("Non-OP Alice must not read non-party Charlie's quest lines");
        } catch (SecurityException expected) {}

        // 3. Non-OP Alice CAN read party member Bob's quest lines
        JsonObject bobRead = new JsonObject();
        bobRead.addProperty("player", "Bob");
        Object bobRes = ctx.handlers.get("lines.list").handle("sid-alice", "Alice", false, bobRead);
        Assert.assertTrue(bobRes instanceof Map);

        // 4. Non-OP Alice CAN claim to her own bridge-alice
        JsonObject ownBridgeClaim = new JsonObject();
        ownBridgeClaim.addProperty("questId", "q-iso");
        ownBridgeClaim.addProperty("bridgeId", "bridge-alice");
        Object claimRes = ctx.handlers.get("claim").handle("sid-alice", "Alice", false, ownBridgeClaim);
        Assert.assertEquals(Boolean.TRUE, ((Map<?, ?>) claimRes).get("ok"));
    }

    // ---- Builders & Mocks ----

    private static QuestDetail makeSingleRewardQuest(String id, String key, long count) {
        QuestDetail q = new QuestDetail();
        q.questId = id;
        q.name = "Single Reward";
        q.state = QuestGraphNode.STATE_UNCLAIMED;
        q.canClaimToAe = true;
        QuestRewardDto rw = new QuestRewardDto();
        rw.index = 0;
        rw.rewardId = 0;
        rw.type = QuestRewardDto.TYPE_ITEM;
        rw.aeClaimable = true;
        QuestItemRequirement it = new QuestItemRequirement();
        it.index = 0;
        it.stackType = "item";
        it.key = key;
        it.iconKey = key;
        it.displayName = key;
        it.required = count;
        rw.items.add(it);
        q.rewards.add(rw);
        return q;
    }

    private static QuestDetail makeTwoRewardQuest(String id, String key1, long count1, String key2, long count2) {
        QuestDetail q = makeSingleRewardQuest(id, key1, count1);
        QuestRewardDto rw2 = new QuestRewardDto();
        rw2.index = 1;
        rw2.rewardId = 1;
        rw2.type = QuestRewardDto.TYPE_ITEM;
        rw2.aeClaimable = true;
        QuestItemRequirement it2 = new QuestItemRequirement();
        it2.index = 0;
        it2.stackType = "item";
        it2.key = key2;
        it2.iconKey = key2;
        it2.displayName = key2;
        it2.required = count2;
        rw2.items.add(it2);
        q.rewards.add(rw2);
        return q;
    }

    private static final class RollbackMockBridge implements QuestBridge {

        final Map<String, QuestDetail> details = new LinkedHashMap<String, QuestDetail>();
        final List<String> samePartyPairs = new ArrayList<String>();
        final AtomicInteger claimCalls = new AtomicInteger();
        final AtomicInteger unclaimCalls = new AtomicInteger();
        final AtomicInteger submitCalls = new AtomicInteger();
        boolean failMarkClaim = false;
        volatile CountDownLatch claimEnteredLatch;
        volatile CountDownLatch claimReleaseLatch;

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String unavailableReason() {
            return "";
        }

        @Override
        public String resolvePlayerUuid(String playerName) {
            return "00000000-0000-0000-0000-000000000001";
        }

        @Override
        public List<QuestLineSummary> listQuestLinesOnMainThread(String playerName) {
            return Collections.emptyList();
        }

        @Override
        public QuestGraphData getQuestLineGraphOnMainThread(String lineId, String playerName) {
            return null;
        }

        @Override
        public QuestDetail getQuestDetailOnMainThread(String questId, String playerName) {
            return details.get(questId);
        }

        @Override
        public QuestTaskApplyResult markCheckboxCompleteOnMainThread(String questId, int taskIndex, String playerName) {
            return QuestTaskApplyResult.failure("unused");
        }

        @Override
        public QuestTaskApplyResult markDetectTaskCompleteOnMainThread(String questId, int taskIndex, String playerName) {
            return QuestTaskApplyResult.failure("unused");
        }

        @Override
        public QuestTaskApplyResult submitTaskOnMainThread(String questId, int taskIndex, List<QuestSubmitInput> inputs,
            String playerName) {
            submitCalls.incrementAndGet();
            QuestDetail d = details.get(questId);
            if (d != null) {
                d.state = QuestGraphNode.STATE_COMPLETED;
            }
            QuestTaskApplyResult r = new QuestTaskApplyResult();
            r.ok = true;
            r.taskCompleted = true;
            r.questCompleted = true;
            r.newQuestState = QuestGraphNode.STATE_COMPLETED;
            return r;
        }

        @Override
        public boolean markQuestClaimedAndSyncPartyOnMainThread(String questId, String playerName) {
            claimCalls.incrementAndGet();
            CountDownLatch entered = claimEnteredLatch;
            CountDownLatch release = claimReleaseLatch;
            if (entered != null) entered.countDown();
            if (release != null) {
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
            if (failMarkClaim) {
                return false;
            }
            QuestDetail d = details.get(questId);
            if (d == null || !QuestGraphNode.STATE_UNCLAIMED.equals(d.state)) {
                return false;
            }
            d.state = QuestGraphNode.STATE_COMPLETED;
            return true;
        }

        @Override
        public boolean unclaimQuestAndSyncPartyOnMainThread(String questId, String playerName) {
            unclaimCalls.incrementAndGet();
            QuestDetail d = details.get(questId);
            if (d == null) return false;
            d.state = QuestGraphNode.STATE_UNCLAIMED;
            return true;
        }

        @Override
        public boolean areSamePartyOnMainThread(String playerA, String playerB) {
            if (playerA == null || playerB == null) return false;
            String a = playerA.trim().toLowerCase();
            String b = playerB.trim().toLowerCase();
            return a.equals(b) || samePartyPairs.contains(a + "|" + b) || samePartyPairs.contains(b + "|" + a);
        }

        @Override
        public int getTotalQuestCountOnMainThread() {
            return details.size();
        }
    }

    private static final class RollbackMockContext implements GridDeckContext {

        private final File dataDir;
        private final Logger log = LogManager.getLogger("GridDeck:quest-rollback-test");

        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, Map<String, Boolean>> accessibleNetworksBySession =
            new HashMap<String, Map<String, Boolean>>();
        final Map<String, Long> aeStock = new LinkedHashMap<String, Long>();
        final Map<String, Object> lastTransferReq = new LinkedHashMap<String, Object>();
        final AtomicInteger injectCalls = new AtomicInteger();
        final AtomicInteger extractCalls = new AtomicInteger();
        final AtomicInteger mainThreadCallCounter = new AtomicInteger();
        final List<Runnable> deferredTasks = new ArrayList<Runnable>();
        int failInjectOnCall = -1;
        int deferMainThreadCallIndex = -1;

        RollbackMockContext(File dataDir) {
            this.dataDir = dataDir;
        }

        void flushDeferredMainThreadTasks() {
            for (Runnable r : deferredTasks) {
                r.run();
            }
            deferredTasks.clear();
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "quest";
        }

        @Override
        public Logger logger() {
            return log;
        }

        @Override
        public File dataDir() {
            return dataDir;
        }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            registerHandler(action, AccessMode.WRITE_OWNER, handler);
        }

        @Override
        public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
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
        public boolean canAccessNetwork(String sessionId, String networkId, boolean writeAccess) {
            Map<String, Boolean> map = accessibleNetworksBySession.get(sessionId);
            return map != null && Boolean.TRUE.equals(map.get(networkId));
        }

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return QuestCoordinatorService.CONTRACT_AE_QUERY.equals(contractKey)
                        || QuestCoordinatorService.CONTRACT_AE_TRANSFER.equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    Map<?, ?> req = (payload instanceof Map) ? (Map<?, ?>) payload : Collections.emptyMap();
                    String key = req.get("key") != null ? String.valueOf(req.get("key")) : "";
                    if (QuestCoordinatorService.CONTRACT_AE_QUERY.equals(contractKey)) {
                        long stock = aeStock.containsKey(key) ? aeStock.get(key).longValue() : 0L;
                        Map<String, Object> res = new LinkedHashMap<String, Object>();
                        res.put("found", Boolean.valueOf(stock > 0L));
                        res.put("count", Long.valueOf(stock));
                        res.put("craftable", Boolean.FALSE);
                        return CompletableFuture.completedFuture(ContractResult.ok(res));
                    }
                    if (QuestCoordinatorService.CONTRACT_AE_TRANSFER.equals(contractKey)) {
                        lastTransferReq.clear();
                        for (Map.Entry<?, ?> e : req.entrySet()) {
                            lastTransferReq.put(String.valueOf(e.getKey()), e.getValue());
                        }
                        String action = req.get("action") != null ? String.valueOf(req.get("action")) : "";
                        long count = req.get("count") instanceof Number ? ((Number) req.get("count")).longValue() : 0L;
                        Map<String, Object> res = new LinkedHashMap<String, Object>();
                        if ("simulate_inject".equalsIgnoreCase(action)) {
                            res.put("ok", Boolean.TRUE);
                            res.put("transferred", Long.valueOf(count));
                            res.put("remaining", Long.valueOf(0L));
                            return CompletableFuture.completedFuture(ContractResult.ok(res));
                        }
                        if ("inject".equalsIgnoreCase(action)) {
                            int callNum = injectCalls.incrementAndGet();
                            if (failInjectOnCall > 0 && callNum == failInjectOnCall) {
                                res.put("ok", Boolean.FALSE);
                                res.put("transferred", Long.valueOf(0L));
                                res.put("remaining", Long.valueOf(count));
                                return CompletableFuture.completedFuture(ContractResult.ok(res));
                            }
                            long cur = aeStock.containsKey(key) ? aeStock.get(key).longValue() : 0L;
                            aeStock.put(key, Long.valueOf(cur + count));
                            res.put("ok", Boolean.TRUE);
                            res.put("transferred", Long.valueOf(count));
                            res.put("remaining", Long.valueOf(0L));
                            return CompletableFuture.completedFuture(ContractResult.ok(res));
                        }
                        if ("extract".equalsIgnoreCase(action)) {
                            extractCalls.incrementAndGet();
                            long cur = aeStock.containsKey(key) ? aeStock.get(key).longValue() : 0L;
                            long moved = Math.min(cur, count);
                            aeStock.put(key, Long.valueOf(cur - moved));
                            res.put("ok", Boolean.valueOf(moved > 0L));
                            res.put("transferred", Long.valueOf(moved));
                            res.put("remaining", Long.valueOf(Math.max(0L, count - moved)));
                            return CompletableFuture.completedFuture(ContractResult.ok(res));
                        }
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("unknown", contractKey));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "unused");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override
                public void registerParams(List<ParamDescriptor> params) {}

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
            int seq = mainThreadCallCounter.incrementAndGet();
            CompletableFuture<T> f = new CompletableFuture<T>();
            if (deferMainThreadCallIndex > 0 && seq == deferMainThreadCallIndex) {
                deferredTasks.add(() -> {
                    try {
                        f.complete(task.call());
                    } catch (Throwable t) {
                        f.completeExceptionally(t);
                    }
                });
                return f;
            }
            try {
                f.complete(task.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
            return f;
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {}

        @Override
        public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return null;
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
    }
}
