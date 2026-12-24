package com.general000.griddeck.ext.ae;

import static org.junit.Assert.*;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeTopologyBridge;
import com.general000.griddeck.ext.quest.QuestExtension;
import com.general000.griddeck.ext.quest.bridge.QuestBridge;
import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestGraphNode;
import com.general000.griddeck.ext.quest.model.QuestItemRequirement;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;
import com.general000.griddeck.ext.quest.model.QuestTaskDto;
import com.general000.griddeck.ext.quest.service.QuestCoordinatorService;

/**
 * Regression suite for GD-01 (W1-W4):
 * - Queued contract timeout MUST NOT debit AE inventory on a subsequent tick.
 * - In-flight write timeout MUST preserve operation outcome & prevent duplicate debits.
 * - Partial refund MUST report exact refunded and remaining shortfall (never claim full refund).
 */
public class QuestContractTimeoutRegressionTest {

    private static final String IRON = "item:minecraft:iron_ingot@0";
    private static final String COPPER = "item:minecraft:copper_ingot@0";
    private static final String NET = "test_net";

    private final Logger log = LogManager.getLogger("QuestContractTimeoutRegression");
    private final CoreConfig cfg = new CoreConfig();
    private final NetworkRegistry networks = new NetworkRegistry(log);
    private final AeExtension ae = new AeExtension();
    private final AtomicLong ironStock = new AtomicLong(100);
    private final AtomicLong copperStock = new AtomicLong(100);
    private final AtomicInteger submissions = new AtomicInteger();
    private final List<Integer> querySizes = new CopyOnWriteArrayList<Integer>();

    private volatile boolean failSecondItemExtract = false;
    private volatile long maxIronRefundCap = Long.MAX_VALUE;
    private volatile CountDownLatch extractStartedLatch = null;
    private volatile CountDownLatch releaseExtractLatch = null;

    private CoreScheduler scheduler;
    private ContractBus bus;
    private SessionManager sessions;
    private TierGovernor tiers;
    private AssetCacheService assets;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private GridDeckContext context(GridDeckExtension ext) {
        return new ScopedContextImpl(4, new ExtensionContainer(ext.id(), ext),
            cfg, scheduler, sessions, bus, tiers, assets, null, networks, null);
    }

    @Before
    public void start() throws Exception {
        File dir = tmp.newFolder("cfg");
        cfg.setConfigDirForTest(dir);
        networks.init(dir);
        networks.reportNetwork("ae", NET, "Test", "Alice", "healthy", Collections.<String, Object>emptyMap());
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        scheduler.onServerTick();
        bus = new ContractBus(log, cfg, scheduler);
        sessions = new SessionManager(cfg);
        tiers = new TierGovernor(cfg);
        assets = new AssetCacheService(log);

        AeBridge read = stub(AeBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "probedCapabilities":
                    return Collections.singleton("ext.ae.storage.read");
                case "listNetworks":
                    return Collections.emptyList();
                case "queryStacksOnMainThread":
                    Collection<?> keys = (Collection<?>) a[1];
                    querySizes.add(Integer.valueOf(keys.size()));
                    Map<String, AeBridge.StackQueryResult> rows = new HashMap<String, AeBridge.StackQueryResult>();
                    for (Object key : keys) {
                        String k = key.toString();
                        long amt = COPPER.equals(k) ? copperStock.get() : ironStock.get();
                        rows.put(k, new AeBridge.StackQueryResult(true, amt, false, "item", k));
                    }
                    // Consume the 1ms default tick budget so the next main-thread write waits for a new tick.
                    if (keys.contains(IRON)) {
                        Thread.sleep(5);
                    }
                    return rows;
                default:
                    throw new AssertionError("Unexpected AeBridge method: " + method.getName());
            }
        });

        AeWorkbenchBridge write = stub(AeWorkbenchBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "probedCapabilities":
                    return Collections.emptySet();
                case "invalidateCatalogCache":
                    return null;
                case "transferStorageOnMainThread":
                    assertEquals(NET, a[0]);
                    String action = String.valueOf(a[1]);
                    String key = String.valueOf(a[2]);
                    long amount = ((Number) a[3]).longValue();
                    if ("extract".equals(action)) {
                        CountDownLatch started = extractStartedLatch;
                        CountDownLatch release = releaseExtractLatch;
                        if (started != null) {
                            started.countDown();
                        }
                        if (release != null) {
                            release.await(5, TimeUnit.SECONDS);
                        }
                        if (COPPER.equals(key) && failSecondItemExtract) {
                            Map<String, Object> fail = new HashMap<String, Object>();
                            fail.put("ok", Boolean.FALSE);
                            fail.put("transferred", Long.valueOf(0L));
                            fail.put("remaining", Long.valueOf(amount));
                            fail.put("message", "Simulated concurrent depletion");
                            return fail;
                        }
                        if (COPPER.equals(key)) {
                            copperStock.addAndGet(-amount);
                        } else {
                            ironStock.addAndGet(-amount);
                        }
                        Map<String, Object> res = new HashMap<String, Object>();
                        res.put("ok", Boolean.TRUE);
                        res.put("transferred", Long.valueOf(amount));
                        res.put("remaining", Long.valueOf(0L));
                        return res;
                    } else if ("inject".equals(action)) {
                        long accepted = IRON.equals(key) ? Math.min(amount, maxIronRefundCap) : amount;
                        long rem = amount - accepted;
                        if (COPPER.equals(key)) {
                            copperStock.addAndGet(accepted);
                        } else {
                            ironStock.addAndGet(accepted);
                        }
                        Map<String, Object> res = new HashMap<String, Object>();
                        res.put("ok", Boolean.valueOf(rem == 0L));
                        res.put("transferred", Long.valueOf(accepted));
                        res.put("remaining", Long.valueOf(rem));
                        if (rem > 0L) {
                            res.put("message", "AE storage full");
                        }
                        return res;
                    } else {
                        throw new AssertionError("Unexpected transfer action: " + action);
                    }
                default:
                    throw new AssertionError("Unexpected AeWorkbenchBridge method: " + method.getName());
            }
        });

        ae.enableWithBridges(context(ae), read, new FallbackAeCraftBridge(), write, new FallbackAeTopologyBridge());
    }

    @After
    public void stop() {
        try {
            ae.onDisable();
        } finally {
            if (scheduler != null) {
                scheduler.stop();
            }
        }
    }

    @Test
    public void normalTicksChargeOnceAndCompleteTheQuest() throws Exception {
        checkSingleItemQuest(false);
    }

    @Test
    public void aFailedQuestMustNotDebitInventoryOnTheNextTick() throws Exception {
        checkSingleItemQuest(true);
    }

    @Test
    public void partialRefundReportsExactRefundedAndRemainingShortfall() throws Exception {
        failSecondItemExtract = true;
        maxIronRefundCap = 40L;

        QuestDetail quest = buildTwoItemQuest();
        QuestBridge bq = stub(QuestBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                default:
                    throw new AssertionError("Unexpected QuestBridge method: " + method.getName());
            }
        });

        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq, 1500L);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> req = worker.submit(
                () -> service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!req.isDone() && System.nanoTime() < until) {
                scheduler.onServerTick();
                Thread.sleep(2);
            }
            Map<String, Object> response = req.get(2, TimeUnit.SECONDS);
            assertEquals(Boolean.FALSE, response.get("ok"));
            // 100 - 64 + 40 = 76
            assertEquals(76L, ironStock.get());
            assertEquals(100L, copperStock.get());

            String msg = String.valueOf(response.get("message"));
            assertFalse("Partial refund MUST NOT claim full refund: " + msg, msg.contains("已全额退回"));
            assertTrue("Message must mention refunded 40: " + msg, msg.contains("40"));
            assertTrue("Message must mention remaining 24: " + msg, msg.contains("24"));

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> refunded = (List<Map<String, Object>>) response.get("refunded");
            assertNotNull(refunded);
            assertEquals(1, refunded.size());
            assertEquals(Long.valueOf(64L), refunded.get(0).get("requestedRefund"));
            assertEquals(Long.valueOf(40L), refunded.get(0).get("refunded"));
            assertEquals(Long.valueOf(24L), refunded.get(0).get("remaining"));
            assertEquals(Boolean.FALSE, refunded.get(0).get("ok"));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void inFlightSubmitTimeoutReconcilesOnSettlementAndPreventsDuplicateDebit() throws Exception {
        final CountDownLatch submitStarted = new CountDownLatch(1);
        final CountDownLatch releaseSubmit = new CountDownLatch(1);
        QuestDetail quest = buildSingleItemQuest();

        QuestBridge bq = stub(QuestBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                case "submitTaskOnMainThread":
                    submitStarted.countDown();
                    releaseSubmit.await(5, TimeUnit.SECONDS);
                    submissions.incrementAndGet();
                    QuestSubmitInput input = (QuestSubmitInput) ((List<?>) a[2]).get(0);
                    QuestTaskApplyResult result = new QuestTaskApplyResult();
                    result.ok = result.taskCompleted = result.questCompleted = true;
                    result.newQuestState = quest.state = QuestGraphNode.STATE_COMPLETED;
                    result.consumedByReqIndex.put(Integer.valueOf(input.requirementIndex), Long.valueOf(input.count));
                    result.unconsumedByReqIndex.put(Integer.valueOf(input.requirementIndex), Long.valueOf(0L));
                    return result;
                default:
                    throw new AssertionError("Unexpected QuestBridge method: " + method.getName());
            }
        });

        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq, 120L);
        ExecutorService ticker = Executors.newSingleThreadExecutor();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> firstCall = worker.submit(
                () -> service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-1"));
            Future<?> tickLoop = ticker.submit(() -> {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (submitStarted.getCount() > 0 && System.nanoTime() < end) {
                    scheduler.onServerTick();
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            });

            assertTrue("Expected submitTaskOnMainThread to start", submitStarted.await(3, TimeUnit.SECONDS));
            Map<String, Object> firstResp = firstCall.get(3, TimeUnit.SECONDS);
            assertEquals(Boolean.FALSE, firstResp.get("ok"));
            assertEquals("submit_timeout_uncertain", firstResp.get("code"));
            assertEquals(Boolean.TRUE, firstResp.get("uncertain"));
            assertEquals("op-1", firstResp.get("operationId"));
            // Items were extracted (36 remaining) and MUST NOT be auto-refunded while BQ is in-flight!
            assertEquals(36L, ironStock.get());

            // Duplicate click while still in-flight (both same opId and new opId) MUST NOT debit again!
            Map<String, Object> dupSame = service.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-1");
            assertEquals(Boolean.FALSE, dupSame.get("ok"));
            assertEquals("operation_uncertain", dupSame.get("code"));
            assertEquals(36L, ironStock.get());

            Map<String, Object> dupNew = service.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-2");
            assertEquals(Boolean.FALSE, dupNew.get("ok"));
            assertEquals("operation_uncertain", dupNew.get("code"));
            assertEquals("op-1", dupNew.get("operationId"));
            assertEquals(36L, ironStock.get());

            // Releasing the main thread lets BQ finish cleanly; op-1 settles to COMPLETED!
            releaseSubmit.countDown();
            tickLoop.get(3, TimeUnit.SECONDS);

            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Map<String, Object> status = null;
            while (System.nanoTime() < waitUntil) {
                status = service.getOperationStatus("op-1", "Alice", false);
                if ("COMPLETED".equals(status.get("status"))) {
                    break;
                }
                Thread.sleep(5);
            }
            assertNotNull(status);
            assertEquals("COMPLETED", status.get("status"));

            // Retrying with same op-1 returns the settled COMPLETED result with ZERO extra debit!
            Map<String, Object> replay = service.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-1");
            assertEquals(Boolean.TRUE, replay.get("ok"));
            assertEquals(Boolean.TRUE, replay.get("replayed"));
            assertEquals(36L, ironStock.get());
            assertEquals(1, submissions.get());

            // Same op-1 with different parameters MUST be rejected (W2)!
            Map<String, Object> conflict = service.submitQuestTask(
                quest.questId, 1, NET, false, "Alice", false, false, "OWNER", "", "op-1");
            assertEquals(Boolean.FALSE, conflict.get("ok"));
            assertEquals("operation_conflict", conflict.get("code"));

            // Another non-OP player querying Alice's op-1 MUST be rejected (W2)!
            try {
                service.getOperationStatus("op-1", "Bob", false);
                fail("Bob must not read Alice's operation status");
            } catch (SecurityException expected) {
                // expected
            }
        } finally {
            releaseSubmit.countDown();
            worker.shutdownNow();
            ticker.shutdownNow();
        }
    }

    @Test
    public void inFlightExtractTimeoutWithholdsAutoRefundAndBlocksDuplicateDebit() throws Exception {
        extractStartedLatch = new CountDownLatch(1);
        releaseExtractLatch = new CountDownLatch(1);

        QuestDetail quest = buildSingleItemQuest();
        QuestBridge bq = stub(QuestBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                default:
                    throw new AssertionError("BQ submit must not run after uncertain extract: " + method.getName());
            }
        });

        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq, 120L);
        ExecutorService ticker = Executors.newSingleThreadExecutor();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> call = worker.submit(
                () -> service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-ext"));
            Future<?> tickLoop = ticker.submit(() -> {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (extractStartedLatch.getCount() > 0 && System.nanoTime() < end) {
                    scheduler.onServerTick();
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            });

            assertTrue("Expected AE extract to start", extractStartedLatch.await(3, TimeUnit.SECONDS));
            Map<String, Object> resp = call.get(3, TimeUnit.SECONDS);
            assertEquals(Boolean.FALSE, resp.get("ok"));
            assertEquals("extract_timeout_uncertain", resp.get("code"));
            assertEquals(Boolean.TRUE, resp.get("uncertain"));
            assertEquals("op-ext", resp.get("operationId"));

            // Duplicate click while extract outcome is uncertain MUST be blocked
            Map<String, Object> dup = service.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-ext");
            assertEquals(Boolean.FALSE, dup.get("ok"));
            assertEquals("operation_uncertain", dup.get("code"));

            // Let in-flight extract finish; settlement note is recorded on op-ext, no duplicate debit occurred
            releaseExtractLatch.countDown();
            tickLoop.get(3, TimeUnit.SECONDS);
            assertEquals(36L, ironStock.get());
            assertEquals(0, submissions.get());

            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Map<String, Object> st = null;
            while (System.nanoTime() < waitUntil) {
                st = service.getOperationStatus("op-ext", "Alice", false);
                String note = st.get("settlementNote") != null ? String.valueOf(st.get("settlementNote")) : "";
                if (note.contains("transferred=64")) {
                    break;
                }
                Thread.sleep(5);
            }
            assertNotNull(st);
            assertEquals("UNCERTAIN", st.get("status"));
            assertTrue("Expected settlement note with transferred=64, got: " + st.get("settlementNote"),
                String.valueOf(st.get("settlementNote")).contains("transferred=64"));

            // Simulate server restart (W3): a fresh QuestCoordinatorService instance reloads the persisted UNCERTAIN
            // journal from disk and STILL blocks duplicate submit with zero extra debit!
            QuestCoordinatorService restarted = new QuestCoordinatorService(context(new QuestExtension()), bq, 120L);
            Map<String, Object> postRestartStatus = restarted.getOperationStatus("op-ext", "Alice", false);
            assertEquals("UNCERTAIN", postRestartStatus.get("status"));
            Map<String, Object> blockedAfterRestart = restarted.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "op-ext-retry");
            assertEquals(Boolean.FALSE, blockedAfterRestart.get("ok"));
            assertEquals("operation_uncertain", blockedAfterRestart.get("code"));
            assertEquals(36L, ironStock.get());
        } finally {
            releaseExtractLatch.countDown();
            worker.shutdownNow();
            ticker.shutdownNow();
        }
    }

    private void checkSingleItemQuest(boolean pauseAfterStockCheck) throws Exception {
        QuestDetail quest = buildSingleItemQuest();
        QuestBridge bq = stub(QuestBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                case "submitTaskOnMainThread":
                    submissions.incrementAndGet();
                    QuestSubmitInput input = (QuestSubmitInput) ((List<?>) a[2]).get(0);
                    assertEquals(IRON, input.key);
                    assertEquals(64L, input.count);
                    QuestTaskApplyResult result = new QuestTaskApplyResult();
                    result.ok = result.taskCompleted = result.questCompleted = true;
                    result.newQuestState = quest.state = QuestGraphNode.STATE_COMPLETED;
                    result.consumedByReqIndex.put(Integer.valueOf(input.requirementIndex), Long.valueOf(input.count));
                    result.unconsumedByReqIndex.put(Integer.valueOf(input.requirementIndex), Long.valueOf(0L));
                    return result;
                default:
                    throw new AssertionError("Unexpected QuestBridge method: " + method.getName());
            }
        });

        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> request = worker.submit(
                () -> service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (querySizes.isEmpty() && !request.isDone() && System.nanoTime() < until) {
                scheduler.onServerTick();
                Thread.sleep(1);
            }
            assertFalse("Expected a successful preflight stock query", querySizes.isEmpty());
            if (!pauseAfterStockCheck) {
                while (!request.isDone() && System.nanoTime() < until) {
                    scheduler.onServerTick();
                    Thread.sleep(1);
                }
                assertEquals(Boolean.TRUE, request.get(2, TimeUnit.SECONDS).get("ok"));
                assertEquals(1, submissions.get());
                assertEquals(36L, ironStock.get());
                assertEquals(QuestGraphNode.STATE_COMPLETED, quest.state);
                return;
            }
            Map<String, Object> response = request.get(8, TimeUnit.SECONDS);
            assertEquals(Boolean.FALSE, response.get("ok"));
            assertEquals(100L, ironStock.get());
            String msg = String.valueOf(response.get("message"));
            assertFalse("No deduction happened; must not claim full refund: " + msg, msg.contains("已全额退回"));
            scheduler.onServerTick();
            assertEquals(0, submissions.get());
            assertEquals("A rejected quest must not take iron later", 100L, ironStock.get());
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void partialProgressWithImmediateReceiptReturnsTheRemainder() throws Exception {
        checkPartialProgress(false);
    }

    @Test
    public void partialProgressWithLateReceiptMustAccountForTheRemainder() throws Exception {
        checkPartialProgress(true);
    }

    @Test
    public void lateReceiptPartialRefundShortfallRemainsUncertainAndAccountsConservation() throws Exception {
        QuestDetail quest = buildSingleItemQuest();
        maxIronRefundCap = 10L; // AE can only accept 10 of the 24 unconsumed items -> shortfall 14!
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        QuestBridge bq = stub(QuestBridge.class, (p, method, args) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                case "submitTaskOnMainThread":
                    QuestSubmitInput in = (QuestSubmitInput) ((List<?>) args[2]).get(0);
                    assertEquals(64L, in.count);
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    submissions.incrementAndGet();
                    QuestTaskApplyResult r = new QuestTaskApplyResult();
                    r.ok = true;
                    r.taskCompleted = r.questCompleted = false;
                    r.newQuestState = quest.state = QuestGraphNode.STATE_UNLOCKED;
                    quest.tasks.get(0).items.get(0).progress = 40L;
                    r.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(40L));
                    r.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(24L));
                    return r;
                default:
                    throw new AssertionError(method.getName());
            }
        });

        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq, 250L);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> request = workers.submit(() ->
                service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "partial-shortfall"));
            Future<?> ticks = workers.submit(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    scheduler.onServerTick();
                    Thread.sleep(2);
                }
                return null;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            Map<String, Object> reply = request.get(4, TimeUnit.SECONDS);
            assertEquals("submit_timeout_uncertain", reply.get("code"));
            assertEquals(36L, ironStock.get());

            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Map<String, Object> status = null;
            while (System.nanoTime() < deadline) {
                Thread.sleep(10);
                status = service.getOperationStatus("partial-shortfall", "Alice", false);
                if (ironStock.get() == 46L && status.get("refundSummary") != null) break;
            }
            ticks.cancel(true);
            assertEquals(1, submissions.get());
            assertEquals("Initial 100 - extracted 64 + capped refund 10 must equal 46", 46L, ironStock.get());
            assertEquals("Shortfall must keep operation UNCERTAIN, never COMPLETED", "UNCERTAIN", status.get("status"));
            assertEquals(Boolean.TRUE, status.get("uncertain"));
            @SuppressWarnings("unchecked")
            Map<String, Object> rsum = (Map<String, Object>) status.get("refundSummary");
            assertNotNull("Expected refundSummary in operation status", rsum);
            assertEquals(Long.valueOf(24L), Long.valueOf(((Number) rsum.get("totalRequested")).longValue()));
            assertEquals(Long.valueOf(10L), Long.valueOf(((Number) rsum.get("totalRefunded")).longValue()));
            assertEquals(Long.valueOf(14L), Long.valueOf(((Number) rsum.get("totalRemaining")).longValue()));
            assertEquals(Boolean.FALSE, rsum.get("allRefunded"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> accounting = (List<Map<String, Object>>) status.get("itemAccounting");
            assertNotNull("Expected per-item conservation ledger", accounting);
            assertEquals(1, accounting.size());
            Map<String, Object> item = accounting.get(0);
            long extracted = ((Number) item.get("extracted")).longValue();
            long consumed = ((Number) item.get("consumed")).longValue();
            long refunded = ((Number) item.get("refunded")).longValue();
            long pending = ((Number) item.get("pendingShortfall")).longValue();
            assertEquals(64L, extracted);
            assertEquals(40L, consumed);
            assertEquals(10L, refunded);
            assertEquals(14L, pending);
            assertEquals("Conservation invariant: extracted == consumed + refunded + pendingShortfall",
                extracted, consumed + refunded + pending);
        } finally {
            release.countDown();
            workers.shutdownNow();
            workers.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    private void checkPartialProgress(boolean late) throws Exception {
        QuestDetail quest = buildSingleItemQuest();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(late ? 1 : 0);
        QuestBridge bq = stub(QuestBridge.class, (p, method, args) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "getQuestDetailOnMainThread":
                    return quest;
                case "submitTaskOnMainThread":
                    QuestSubmitInput in = (QuestSubmitInput) ((List<?>) args[2]).get(0);
                    assertEquals(64L, in.count);
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    submissions.incrementAndGet();
                    QuestTaskApplyResult r = new QuestTaskApplyResult();
                    r.ok = true;
                    r.taskCompleted = r.questCompleted = false;
                    r.newQuestState = quest.state = QuestGraphNode.STATE_UNLOCKED;
                    quest.tasks.get(0).items.get(0).progress = 40L;
                    r.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(40L));
                    r.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(24L));
                    return r;
                default:
                    throw new AssertionError(method.getName());
            }
        });
        QuestCoordinatorService service = new QuestCoordinatorService(context(new QuestExtension()), bq, 250L);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> request = workers.submit(() ->
                service.submitQuestTask(quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "partial"));
            Future<?> ticks = workers.submit(() -> {
                while (!Thread.currentThread().isInterrupted()) {
                    scheduler.onServerTick();
                    Thread.sleep(2);
                }
                return null;
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            Map<String, Object> reply = request.get(4, TimeUnit.SECONDS);
            if (late) {
                assertEquals("submit_timeout_uncertain", reply.get("code"));
                assertEquals(36L, ironStock.get());
            } else {
                assertEquals(Boolean.TRUE, reply.get("ok"));
            }
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            Map<String, Object> status;
            do {
                Thread.sleep(5);
                status = service.getOperationStatus("partial", "Alice", false);
                if ("COMPLETED".equals(status.get("status")) && ironStock.get() == 60L) break;
            } while (System.nanoTime() < deadline);
            // Repeated status queries & replay must never double-refund
            Map<String, Object> statusAgain = service.getOperationStatus("partial", "Alice", false);
            Map<String, Object> replay = service.submitQuestTask(
                quest.questId, 0, NET, false, "Alice", false, false, "OWNER", "", "partial");
            ticks.cancel(true);
            assertEquals(1, submissions.get());
            assertEquals("COMPLETED", status.get("status"));
            assertEquals("COMPLETED", statusAgain.get("status"));
            assertEquals(Boolean.TRUE, replay.get("ok"));
            assertEquals("A completed operation must account for 24 unconsumed items without double refund",
                60L, ironStock.get());
        } finally {
            release.countDown();
            workers.shutdownNow();
            workers.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    private static QuestDetail buildSingleItemQuest() {
        QuestDetail quest = new QuestDetail();
        quest.questId = "delivery";
        quest.name = "Delivery";
        quest.state = QuestGraphNode.STATE_UNLOCKED;
        quest.canSubmit = true;
        QuestTaskDto task = new QuestTaskDto();
        task.index = 0;
        task.type = QuestTaskDto.TYPE_RETRIEVAL;
        task.consume = true;
        task.submittable = true;
        QuestItemRequirement req = new QuestItemRequirement();
        req.index = 0;
        req.key = req.iconKey = IRON;
        req.stackType = "item";
        req.displayName = "Iron";
        req.required = 64;
        task.items.add(req);
        quest.tasks.add(task);
        return quest;
    }

    private static QuestDetail buildTwoItemQuest() {
        QuestDetail quest = buildSingleItemQuest();
        QuestItemRequirement req2 = new QuestItemRequirement();
        req2.index = 1;
        req2.key = req2.iconKey = COPPER;
        req2.stackType = "item";
        req2.displayName = "Copper";
        req2.required = 32;
        quest.tasks.get(0).items.add(req2);
        return quest;
    }
}
