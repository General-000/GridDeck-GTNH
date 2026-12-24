package com.general000.griddeck.ext.quest;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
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
import com.general000.griddeck.ext.quest.bridge.BqReflectBridge;
import com.general000.griddeck.ext.quest.bridge.QuestBridge;
import com.general000.griddeck.ext.quest.model.QuestDetail;
import com.general000.griddeck.ext.quest.model.QuestExternalPrereq;
import com.general000.griddeck.ext.quest.model.QuestGraphData;
import com.general000.griddeck.ext.quest.model.QuestGraphEdge;
import com.general000.griddeck.ext.quest.model.QuestGraphNode;
import com.general000.griddeck.ext.quest.model.QuestItemRequirement;
import com.general000.griddeck.ext.quest.model.QuestLangKeys;
import com.general000.griddeck.ext.quest.model.QuestLineSummary;
import com.general000.griddeck.ext.quest.model.QuestRewardDto;
import com.general000.griddeck.ext.quest.model.QuestSearchHit;
import com.general000.griddeck.ext.quest.model.QuestSubmitInput;
import com.general000.griddeck.ext.quest.model.QuestTaskApplyResult;
import com.general000.griddeck.ext.quest.model.QuestTaskDto;
import com.general000.griddeck.ext.quest.service.QuestCoordinatorService;

/**
 * Pure-Java JUnit 4 tests for {@code ext.quest}:
 * <ul>
 *   <li>Line progress counts, graph external edges, and AE stock enrichment on detail.</li>
 *   <li>Escrow rollback refund on failed/throwing and partial-accept BQ submissions.</li>
 *   <li>Detect-only ({@code consume=false}) task completion without AE extraction.</li>
 *   <li>Claim-to-AE rejects when {@code simulate_inject} fails (leaving quest {@code UNCLAIMED}).</li>
 *   <li>Claim-to-AE succeeds with {@code RewardItem} + {@code RewardChoice} selection.</li>
 *   <li>Guest write rejection, topological prerequisite chain submit, max-16 guard, and escrow mutex.</li>
 *   <li>Extension SPI metadata and color-code formatting helpers.</li>
 * </ul>
 */
public final class QuestServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testLineProgressCountsGraphAndAeStockEnrichment() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-lines"));
        ctx.aeStock.put("item:minecraft:iron_ingot@0", Long.valueOf(128L));
        ctx.aeStock.put("fluid:water", Long.valueOf(500L));
        ctx.aeCraftable.put("fluid:water", Boolean.TRUE);

        MockQuestBridge bridge = new MockQuestBridge();
        QuestLineSummary l1 = new QuestLineSummary();
        l1.lineId = "line-steam";
        l1.name = "Steam Age";
        l1.completedCount = 12;
        l1.totalCount = 42;
        l1.unclaimedCount = 3;
        bridge.lines.add(l1);

        QuestGraphData graph = new QuestGraphData();
        graph.lineId = "line-steam";
        graph.name = "Steam Age";
        graph.completedCount = 12;
        graph.totalCount = 42;
        graph.unclaimedCount = 3;
        QuestGraphNode node = new QuestGraphNode();
        node.questId = "q-boiler";
        node.name = "Bronze Boiler";
        node.isMain = true;
        node.state = QuestGraphNode.STATE_UNLOCKED;
        node.prereqs.add("q-stone-ext");
        node.externalPrereqs.add(new QuestExternalPrereq(
            "q-stone-ext", "Stone Age Finale", "item:minecraft:cobblestone@0",
            QuestGraphNode.STATE_COMPLETED, "line-stone", "Stone Age"));
        graph.nodes.add(node);
        graph.edges.add(new QuestGraphEdge("q-stone-ext", "q-boiler", true));
        bridge.graphs.put("line-steam", graph);

        QuestDetail detail = new QuestDetail();
        detail.questId = "q-boiler";
        detail.name = "Bronze Boiler";
        detail.state = QuestGraphNode.STATE_UNLOCKED;
        detail.canSubmit = true;

        QuestTaskDto tItem = new QuestTaskDto();
        tItem.index = 0;
        tItem.type = QuestTaskDto.TYPE_RETRIEVAL;
        tItem.consume = true;
        tItem.submittable = true;
        tItem.items.add(makeItemReq(0, "item", "item:minecraft:iron_ingot@0", "Iron Ingot", 64L, 0L));
        detail.tasks.add(tItem);

        QuestTaskDto tFluid = new QuestTaskDto();
        tFluid.index = 1;
        tFluid.type = QuestTaskDto.TYPE_FLUID;
        tFluid.consume = true;
        tFluid.submittable = true;
        tFluid.items.add(makeItemReq(0, "fluid", "fluid:water", "Water", 1000L, 0L));
        detail.tasks.add(tFluid);
        bridge.details.put("q-boiler", detail);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        Map<String, Object> linesRes = svc.listLines("Alice");
        Assert.assertEquals(Boolean.TRUE, linesRes.get("available"));
        Assert.assertEquals(Integer.valueOf(1), linesRes.get("totalLines"));
        List<QuestLineSummary> lines = (List<QuestLineSummary>) linesRes.get("lines");
        Assert.assertEquals(12, lines.get(0).completedCount);
        Assert.assertEquals(42, lines.get(0).totalCount);

        Map<String, Object> graphRes = svc.getLineGraph("line-steam", "Alice");
        Assert.assertEquals(Integer.valueOf(12), graphRes.get("completedCount"));
        Assert.assertEquals(Integer.valueOf(42), graphRes.get("totalCount"));
        List<QuestGraphEdge> edges = (List<QuestGraphEdge>) graphRes.get("edges");
        Assert.assertEquals(1, edges.size());
        Assert.assertTrue(edges.get(0).external);

        Map<String, Object> detailRes = svc.getQuestDetail("q-boiler", "b1", "Alice");
        Assert.assertEquals(Boolean.TRUE, detailRes.get("aeAvailable"));
        List<QuestTaskDto> tasks = (List<QuestTaskDto>) detailRes.get("tasks");
        QuestItemRequirement ironReq = tasks.get(0).items.get(0);
        Assert.assertEquals(128L, ironReq.aeStock);
        Assert.assertTrue(ironReq.enoughInAe);

        QuestItemRequirement waterReq = tasks.get(1).items.get(0);
        Assert.assertEquals(500L, waterReq.aeStock);
        Assert.assertFalse(waterReq.enoughInAe);
        Assert.assertTrue(waterReq.craftableInAe);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testEscrowRollbackRefundOnFailedAndPartialSubmit() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-escrow"));
        String ironKey = "item:minecraft:iron_ingot@0";
        ctx.aeStock.put(ironKey, Long.valueOf(100L));

        MockQuestBridge bridge = new MockQuestBridge();
        QuestDetail q = new QuestDetail();
        q.questId = "q-consume";
        q.name = "Iron Delivery";
        q.state = QuestGraphNode.STATE_UNLOCKED;
        q.canSubmit = true;
        QuestTaskDto t = new QuestTaskDto();
        t.index = 0;
        t.type = QuestTaskDto.TYPE_RETRIEVAL;
        t.consume = true;
        t.submittable = true;
        t.items.add(makeItemReq(0, "item", ironKey, "Iron Ingot", 64L, 0L));
        q.tasks.add(t);
        bridge.details.put("q-consume", q);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // 1. BQ throws exception during submitTaskOnMainThread -> 100% of extracted 64 MUST be refunded to AE!
        bridge.throwOnSubmit = true;
        Map<String, Object> resErr = svc.submitQuestTask("q-consume", 0, "b1", false, "Alice", false);
        Assert.assertEquals(Boolean.FALSE, resErr.get("ok"));
        Assert.assertEquals("submit_error", resErr.get("code"));
        Assert.assertEquals("AE stock must be 100% restored after BQ throw",
            Long.valueOf(100L), ctx.aeStock.get(ironKey));
        List<Map<String, Object>> refunds1 = (List<Map<String, Object>>) resErr.get("refunded");
        Assert.assertEquals(1, refunds1.size());
        Assert.assertEquals(Long.valueOf(64L), refunds1.get(0).get("refunded"));

        // 2. BQ accepts only 20 out of 64 (unconsumed=44) -> exact 44 MUST be refunded so net AE stock = 80!
        bridge.throwOnSubmit = false;
        bridge.partialAcceptCap = 20L;
        Map<String, Object> resPartial = svc.submitQuestTask("q-consume", 0, "b1", false, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, resPartial.get("ok"));
        Assert.assertEquals("AE stock must reflect only 20 consumed (44 refunded)",
            Long.valueOf(80L), ctx.aeStock.get(ironKey));
        List<Map<String, Object>> refunds2 = (List<Map<String, Object>>) resPartial.get("refunded");
        Assert.assertEquals(1, refunds2.size());
        Assert.assertEquals(Long.valueOf(44L), refunds2.get(0).get("refunded"));
    }

    @Test
    public void testDetectOnlySubmitCompletesWithoutExtraction() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-detect"));
        String circuitKey = "item:gregtech:gt.metaitem.01@32700";
        ctx.aeStock.put(circuitKey, Long.valueOf(2L));

        MockQuestBridge bridge = new MockQuestBridge();
        QuestDetail q = new QuestDetail();
        q.questId = "q-detect";
        q.name = "Craft MV Circuit";
        q.state = QuestGraphNode.STATE_UNLOCKED;
        q.canSubmit = true;
        QuestTaskDto t = new QuestTaskDto();
        t.index = 0;
        t.type = QuestTaskDto.TYPE_RETRIEVAL;
        t.consume = false; // detect-only!
        t.submittable = true;
        t.items.add(makeItemReq(0, "item", circuitKey, "MV Circuit", 4L, 0L));
        q.tasks.add(t);
        bridge.details.put("q-detect", q);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // Insufficient stock (2 < 4) -> rejected without completing or touching transfer contract
        Map<String, Object> lowRes = svc.submitQuestTask("q-detect", 0, "b1", false, "Alice", false);
        Assert.assertEquals(Boolean.FALSE, lowRes.get("ok"));
        Assert.assertEquals("insufficient_stock", lowRes.get("code"));
        Assert.assertEquals(0, ctx.transferCallCount.get());
        Assert.assertEquals(0, bridge.detectCompleteCalls.get());

        // Sufficient stock (4 >= 4) -> completes detect task with ZERO ae.storage.transfer.v1 calls!
        ctx.aeStock.put(circuitKey, Long.valueOf(4L));
        Map<String, Object> okRes = svc.submitQuestTask("q-detect", 0, "b1", false, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, okRes.get("ok"));
        Assert.assertEquals(0, ctx.transferCallCount.get());
        Assert.assertEquals(1, bridge.detectCompleteCalls.get());
        Assert.assertEquals("Items must remain untouched in AE", Long.valueOf(4L), ctx.aeStock.get(circuitKey));
    }

    @Test
    public void testClaimToAeRejectsWhenSimulateInjectFailsLeavingUnclaimed() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-claim-full"));
        ctx.simulateInjectFails = true;

        MockQuestBridge bridge = new MockQuestBridge();
        QuestDetail q = makeUnclaimedRewardQuest("q-reward-full", false);
        bridge.details.put("q-reward-full", q);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);
        Map<String, Object> res = svc.claimQuestRewardToAe("q-reward-full", "b1", Collections.emptyMap(), "Alice", false);

        Assert.assertEquals(Boolean.FALSE, res.get("ok"));
        Assert.assertEquals("ae_space_insufficient", res.get("code"));
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, res.get("state"));
        Assert.assertEquals("simulate_inject must have been called", 1, ctx.simulateInjectCalls.get());
        Assert.assertEquals("inject must NEVER be called when simulation fails", 0, ctx.injectCalls.get());
        Assert.assertEquals("Quest must NOT be marked claimed", 0, bridge.claimCalls.get());
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, bridge.details.get("q-reward-full").state);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testClaimToAeSucceedsWithChoiceSelectionAndRejectsNonItemReward() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-claim-ok"));
        String steelKey = "item:gregtech:gt.metaitem.01@11305";
        String diamondKey = "item:minecraft:diamond@0";
        ctx.aeStock.put(steelKey, Long.valueOf(10L));
        ctx.aeStock.put(diamondKey, Long.valueOf(0L));

        MockQuestBridge bridge = new MockQuestBridge();
        QuestDetail q = makeUnclaimedRewardQuest("q-reward-choice", true);
        bridge.details.put("q-reward-choice", q);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // 1. Missing choice selection -> cleanly asks for choice, leaves UNCLAIMED
        Map<String, Object> needChoice = svc.claimQuestRewardToAe(
            "q-reward-choice", "b1", Collections.emptyMap(), "Alice", false);
        Assert.assertEquals(Boolean.FALSE, needChoice.get("ok"));
        Assert.assertEquals("choice_required", needChoice.get("code"));
        Assert.assertEquals(0, bridge.claimCalls.get());

        // 2. Valid choice selection { rewardIndex 1 -> choice 1 (Diamond x2) } -> succeeds!
        Map<Integer, Integer> choices = new LinkedHashMap<Integer, Integer>();
        choices.put(Integer.valueOf(1), Integer.valueOf(1));
        Map<String, Object> okRes = svc.claimQuestRewardToAe("q-reward-choice", "b1", choices, "Alice", false);

        Assert.assertEquals(Boolean.TRUE, okRes.get("ok"));
        Assert.assertEquals(QuestGraphNode.STATE_COMPLETED, okRes.get("state"));
        Assert.assertEquals(1, bridge.claimCalls.get());
        Assert.assertEquals(2, ctx.simulateInjectCalls.get());
        Assert.assertEquals(2, ctx.injectCalls.get());
        Assert.assertEquals(Long.valueOf(14L), ctx.aeStock.get(steelKey));
        Assert.assertEquals(Long.valueOf(2L), ctx.aeStock.get(diamondKey));
        List<Map<String, Object>> claimed = (List<Map<String, Object>>) okRes.get("claimedItems");
        Assert.assertEquals(2, claimed.size());

        // 3. Non-item reward (e.g. RewardXP) -> rejected cleanly leaving UNCLAIMED!
        QuestDetail xpQuest = new QuestDetail();
        xpQuest.questId = "q-reward-xp";
        xpQuest.name = "XP Quest";
        xpQuest.state = QuestGraphNode.STATE_UNCLAIMED;
        QuestRewardDto xpRw = new QuestRewardDto();
        xpRw.index = 0;
        xpRw.type = QuestRewardDto.TYPE_OTHER;
        xpRw.className = "RewardXP";
        xpRw.aeClaimable = false;
        xpQuest.rewards.add(xpRw);
        bridge.details.put("q-reward-xp", xpQuest);

        Map<String, Object> xpRes = svc.claimQuestRewardToAe("q-reward-xp", "b1", Collections.emptyMap(), "Alice", false);
        Assert.assertEquals(Boolean.FALSE, xpRes.get("ok"));
        Assert.assertEquals("unsupported_reward", xpRes.get("code"));
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, xpRes.get("state"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testGuestRejectionChainPrereqsAndEscrowMutex() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-chain-mutex"));
        MockQuestBridge bridge = new MockQuestBridge();

        // Quest A (unlocked checkbox) -> Quest B (locked checkbox depending on A)
        QuestDetail qA = makeCheckboxQuest("q-a", "Step A", QuestGraphNode.STATE_UNLOCKED, null);
        QuestDetail qB = makeCheckboxQuest("q-b", "Step B", QuestGraphNode.STATE_LOCKED, "q-a");
        bridge.details.put("q-a", qA);
        bridge.details.put("q-b", qB);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // 1. Guest rejected for submit & claim
        try {
            svc.submitQuestTask("q-a", 0, "b1", false, "Guest@Alice", true);
            Assert.fail("Expected SecurityException for GUEST submit");
        } catch (SecurityException expected) {}

        try {
            svc.claimQuestRewardToAe("q-a", "b1", Collections.emptyMap(), "Guest@Alice", true);
            Assert.fail("Expected SecurityException for GUEST claim");
        } catch (SecurityException expected) {}

        // 2. Topological chain submit unlocks & completes q-a -> q-b in order
        Map<String, Object> chainRes = svc.submitQuestTask("q-b", 0, "b1", true, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, chainRes.get("ok"));
        List<String> done = (List<String>) chainRes.get("completedQuests");
        Assert.assertEquals(Arrays.asList("q-a", "q-b"), done);
        Assert.assertEquals(QuestGraphNode.STATE_COMPLETED, qA.state);
        Assert.assertEquals(QuestGraphNode.STATE_COMPLETED, qB.state);

        // 3. Chain exceeding MAX_CHAIN_QUESTS (17 incomplete quests) is blocked safely
        for (int i = 0; i < 17; i++) {
            String prev = i == 0 ? null : ("chain-" + (i - 1));
            String st = i == 0 ? QuestGraphNode.STATE_UNLOCKED : QuestGraphNode.STATE_LOCKED;
            bridge.details.put("chain-" + i, makeCheckboxQuest("chain-" + i, "C" + i, st, prev));
        }
        Map<String, Object> tooLong = svc.submitQuestTask("chain-16", 0, "b1", true, "Alice", false);
        Assert.assertEquals(Boolean.FALSE, tooLong.get("ok"));
        Assert.assertEquals("chain_limit_exceeded", tooLong.get("code"));

        // 4. Virtual Escrow Mutex blocks concurrent double-submit on same (player, questId)
        QuestDetail qSlow = makeCheckboxQuest("q-slow", "Slow Quest", QuestGraphNode.STATE_UNLOCKED, null);
        bridge.details.put("q-slow", qSlow);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        bridge.checkboxEnteredLatch = entered;
        bridge.checkboxReleaseLatch = release;

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Map<String, Object>> f1 = pool.submit(
                () -> svc.submitQuestTask("q-slow", 0, "b1", false, "Alice", false));
            Assert.assertTrue("First submit should enter bridge", entered.await(2, TimeUnit.SECONDS));

            Map<String, Object> concurrentRes = svc.submitQuestTask("q-slow", 0, "b1", false, "Alice", false);
            Assert.assertEquals(Boolean.FALSE, concurrentRes.get("ok"));
            Assert.assertEquals("busy", concurrentRes.get("code"));

            release.countDown();
            Map<String, Object> firstRes = f1.get(3, TimeUnit.SECONDS);
            Assert.assertEquals(Boolean.TRUE, firstRes.get("ok"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void testExtensionMetadataAndColorStripping() {
        QuestExtension ext = new QuestExtension();
        Assert.assertEquals("quest", ext.id());
        Assert.assertEquals("BetterQuesting", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("quest.book"), ext.providedPanels());
        Assert.assertTrue(ext.optional().contains("ae.storage.query.v1"));
        Assert.assertTrue(ext.optional().contains("ae.storage.transfer.v1"));

        Assert.assertEquals("Steam Age Chapter", BqReflectBridge.stripColorCodes("\u00A76\u00A7lSteam Age \u00A7rChapter"));
        Assert.assertEquals("\u00A76", BqReflectBridge.extractFirstColorCode("\u00A76\u00A7lSteam Age"));
    }

    @Test
    public void testUuidBase64UrlNoPadKeysAndRichDescriptionFormatting() {
        UUID zeroUuid = UUID.fromString("00000000-0000-0000-0000-000000000000");
        UUID hex1baUuid = UUID.fromString("00000000-0000-0000-0000-0000000001ba");

        Assert.assertEquals("AAAAAAAAAAAAAAAAAAAAAA", QuestLangKeys.encodeUuidBase64Url(zeroUuid));
        Assert.assertEquals("AAAAAAAAAAAAAAAAAAAAAA", BqReflectBridge.encodeUuidBase64Url(zeroUuid));
        Assert.assertEquals("AAAAAAAAAAAAAAAAAAABug", QuestLangKeys.encodeUuidBase64Url(hex1baUuid));
        Assert.assertEquals("AAAAAAAAAAAAAAAAAAABug", BqReflectBridge.encodeUuidBase64Url(hex1baUuid));

        Assert.assertEquals("betterquesting.questline.AAAAAAAAAAAAAAAAAAAAAA.name",
            QuestLangKeys.questLineNameKey(zeroUuid));
        Assert.assertEquals("betterquesting.questline.AAAAAAAAAAAAAAAAAAAAAA.desc",
            QuestLangKeys.questLineDescKey(zeroUuid));
        Assert.assertEquals("betterquesting.quest.AAAAAAAAAAAAAAAAAAABug.name",
            QuestLangKeys.questNameKey(hex1baUuid));
        Assert.assertEquals("betterquesting.quest.AAAAAAAAAAAAAAAAAAABug.desc",
            QuestLangKeys.questDescKey(hex1baUuid));

        Assert.assertTrue(QuestLangKeys.looksLikeLangKey("betterquesting.quest.foo.name"));
        Assert.assertTrue(QuestLangKeys.looksLikeLangKey("gtnh.quest.steam.desc"));
        Assert.assertTrue(QuestLangKeys.looksLikeLangKey("quest.custom.title"));
        Assert.assertFalse(QuestLangKeys.looksLikeLangKey("Tier 0 - Stone Age"));

        String rawBqDesc = "\u00A76欢迎来到 GTNH！%n[note]记得合成工作台[/note]\r\n[warn]小心爆炸[/warn]%n[url]https://gtnh.miraheze.org[/url]";
        String rich = QuestLangKeys.normalizeRichDescription(rawBqDesc);
        Assert.assertTrue(rich.contains("\u00A76欢迎来到 GTNH！\n[note]记得合成工作台[/note]\n[warn]小心爆炸[/warn]\n[url]https://gtnh.miraheze.org[/url]"));
        String plain = QuestLangKeys.toPlainDescription(rawBqDesc);
        Assert.assertEquals("欢迎来到 GTNH！\n记得合成工作台\n小心爆炸\nhttps://gtnh.miraheze.org", plain);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testQuestSearchFilteringAndDetailParityFields() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-search"));
        MockQuestBridge bridge = new MockQuestBridge();

        bridge.searchPool.add(new QuestSearchHit(
            "q-ebbf", "电力高炉", "Electric Blast Furnace", "\u00A7e",
            "line-lv", "LV 阶段", QuestGraphNode.STATE_UNLOCKED, true, "item:gregtech:gt.blockmachines@1000"));
        bridge.searchPool.add(new QuestSearchHit(
            "q-ebbf-coil", "白铜线圈", "Cupronickel Coil", "\u00A76",
            "line-lv", "LV 阶段", QuestGraphNode.STATE_COMPLETED, false, "item:gregtech:gt.blockcasings5@0"));
        bridge.searchPool.add(new QuestSearchHit(
            "q-boiler", "青铜锅炉", "Bronze Boiler", "\u00A76",
            "line-steam", "蒸汽时代", QuestGraphNode.STATE_UNCLAIMED, true, "item:gregtech:gt.blockmachines@100"));

        QuestDetail d = new QuestDetail();
        d.questId = "q-ebbf";
        d.name = "电力高炉";
        d.enName = "Electric Blast Furnace";
        d.richDescription = "\u00A7e多方块机器%n[warn]需要白铜线圈[/warn]";
        d.description = "多方块机器\n需要白铜线圈";
        d.state = QuestGraphNode.STATE_UNLOCKED;
        d.partyName = "GTNH Builders";
        d.partyMembers.add("Alice");
        d.partyMembers.add("Bob");
        d.dependents.add(new QuestExternalPrereq(
            "q-aluminium", "铝锭", "Aluminium Ingot", "item:gregtech:gt.metaitem.01@11019",
            QuestGraphNode.STATE_LOCKED, "line-mv", "MV 阶段"));
        bridge.details.put("q-ebbf", d);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // Search by Chinese + state + mainOnly
        Map<String, Object> s1 = svc.searchQuests("高炉", QuestGraphNode.STATE_UNLOCKED, true, 10, "Alice");
        Assert.assertEquals(Boolean.TRUE, s1.get("ok"));
        Assert.assertEquals(Boolean.TRUE, s1.get("available"));
        Assert.assertEquals(Integer.valueOf(1), s1.get("totalMatched"));
        List<QuestSearchHit> hits1 = (List<QuestSearchHit>) s1.get("results");
        Assert.assertEquals(1, hits1.size());
        Assert.assertEquals("q-ebbf", hits1.get(0).questId);
        Assert.assertEquals("Electric Blast Furnace", hits1.get(0).enName);

        // Search by English multi-token across chapters
        Map<String, Object> s2 = svc.searchQuests("bronze boiler", "", false, 10, "Alice");
        Assert.assertEquals(Integer.valueOf(1), s2.get("totalMatched"));
        List<QuestSearchHit> hits2 = (List<QuestSearchHit>) s2.get("results");
        Assert.assertEquals("q-boiler", hits2.get(0).questId);

        // Filter mainOnly with empty query and limit=1
        Map<String, Object> s3 = svc.searchQuests("", "", true, 1, "Alice");
        List<QuestSearchHit> hits3 = (List<QuestSearchHit>) s3.get("results");
        Assert.assertEquals(1, hits3.size());

        // Verify new QuestDetail parity fields in coordinator map
        Map<String, Object> detailRes = svc.getQuestDetail("q-ebbf", "b1", "Alice");
        Assert.assertEquals("Electric Blast Furnace", detailRes.get("enName"));
        Assert.assertEquals("\u00A7e多方块机器%n[warn]需要白铜线圈[/warn]", detailRes.get("richDescription"));
        Assert.assertEquals("GTNH Builders", detailRes.get("partyName"));
        Assert.assertEquals(Arrays.asList("Alice", "Bob"), detailRes.get("partyMembers"));
        List<QuestExternalPrereq> deps = (List<QuestExternalPrereq>) detailRes.get("dependents");
        Assert.assertEquals(1, deps.size());
        Assert.assertEquals("line-mv", deps.get(0).lineId);
        Assert.assertEquals("MV 阶段", deps.get(0).lineName);
        Assert.assertEquals("line-mv", deps.get(0).sourceLineId);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testClaimAllSkipsChoiceAndUnsupportedAndStopsOnSpaceLimit() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-claim-all"));
        MockQuestBridge bridge = new MockQuestBridge();

        // q1: pure item reward -> claimed
        QuestDetail q1 = makeUnclaimedRewardQuest("q-item-1", false);
        q1.name = "钢铁里程碑 1";
        // q2: multi-choice reward -> skippedChoiceCount++
        QuestDetail q2 = makeUnclaimedRewardQuest("q-choice-2", true);
        q2.name = "多选一任务";
        // q3: non-item XP reward -> skippedUnsupportedCount++
        QuestDetail q3 = new QuestDetail();
        q3.questId = "q-xp-3";
        q3.name = "经验任务";
        q3.state = QuestGraphNode.STATE_UNCLAIMED;
        QuestRewardDto xpRw = new QuestRewardDto();
        xpRw.index = 0;
        xpRw.type = QuestRewardDto.TYPE_OTHER;
        xpRw.className = "RewardXP";
        xpRw.aeClaimable = false;
        q3.rewards.add(xpRw);
        // q4: pure item reward -> fails simulate_inject (AE full!) -> skippedSpaceCount++ and stops early!
        QuestDetail q4 = makeUnclaimedRewardQuest("q-item-4", false);
        q4.name = "钢铁里程碑 4";
        // q5: pure item reward -> should NOT even be attempted after q4 hit space limit!
        QuestDetail q5 = makeUnclaimedRewardQuest("q-item-5", false);
        q5.name = "钢铁里程碑 5";

        bridge.details.put(q1.questId, q1);
        bridge.details.put(q2.questId, q2);
        bridge.details.put(q3.questId, q3);
        bridge.details.put(q4.questId, q4);
        bridge.details.put(q5.questId, q5);

        // Allow only the first simulate_inject call (for q1) to succeed; second call (for q4) fails space check!
        ctx.failSimulateInjectAfter = 1;

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        // Guest rejected cleanly
        try {
            svc.claimAllUnclaimedToAe("b1", "", "Guest@Alice", true);
            Assert.fail("Expected SecurityException for GUEST claim.all");
        } catch (SecurityException expected) {}

        Map<String, Object> res = svc.claimAllUnclaimedToAe("b1", "", "Alice", false);
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals(Integer.valueOf(1), res.get("claimedCount"));
        Assert.assertEquals(Integer.valueOf(1), res.get("skippedChoiceCount"));
        Assert.assertEquals(Integer.valueOf(1), res.get("skippedUnsupportedCount"));
        Assert.assertEquals(Integer.valueOf(1), res.get("skippedSpaceCount"));

        List<Map<String, Object>> claimedQuests = (List<Map<String, Object>>) res.get("claimedQuests");
        Assert.assertEquals(1, claimedQuests.size());
        Assert.assertEquals("q-item-1", claimedQuests.get(0).get("questId"));
        Assert.assertEquals("钢铁里程碑 1", claimedQuests.get(0).get("name"));
        Assert.assertEquals(Integer.valueOf(1), claimedQuests.get(0).get("itemCount"));

        Assert.assertEquals(QuestGraphNode.STATE_COMPLETED, q1.state);
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, q2.state);
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, q3.state);
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, q4.state);
        Assert.assertEquals(QuestGraphNode.STATE_UNCLAIMED, q5.state);
        Assert.assertEquals("Should stop immediately after q4 space failure without probing q5",
            2, ctx.simulateInjectCalls.get());
        Assert.assertEquals(1, ctx.injectCalls.get());
    }

    @Test
    public void testCheckboxSubmitSucceedsWithoutAeContracts() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("quest-checkbox-no-ae"));
        ctx.aeContractsAvailable = false;

        MockQuestBridge bridge = new MockQuestBridge();
        QuestDetail qCheck = makeCheckboxQuest("q-check-only", "阅读说明", QuestGraphNode.STATE_UNLOCKED, null);
        bridge.details.put("q-check-only", qCheck);

        QuestCoordinatorService svc = new QuestCoordinatorService(ctx, bridge);

        Map<String, Object> detailRes = svc.getQuestDetail("q-check-only", "", "Alice");
        Assert.assertEquals(Boolean.FALSE, detailRes.get("aeAvailable"));
        Assert.assertEquals(Boolean.TRUE, detailRes.get("canSubmit"));

        Map<String, Object> submitRes = svc.submitQuestTask("q-check-only", 0, "", false, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, submitRes.get("ok"));
        Assert.assertEquals(QuestGraphNode.STATE_COMPLETED, submitRes.get("state"));
        Assert.assertEquals(0, ctx.queryCallCount.get());
        Assert.assertEquals(0, ctx.transferCallCount.get());
    }

    // ---- Test Builders & Mocks ----

    private static QuestItemRequirement makeItemReq(int idx, String stackType, String key, String name,
        long required, long progress) {
        QuestItemRequirement r = new QuestItemRequirement();
        r.index = idx;
        r.stackType = stackType;
        r.key = key;
        r.iconKey = key;
        r.displayName = name;
        r.required = required;
        r.progress = progress;
        r.remaining = Math.max(0L, required - progress);
        r.unit = "fluid".equals(stackType) ? "mB" : "";
        return r;
    }

    private static QuestDetail makeCheckboxQuest(String id, String name, String state, String prereqId) {
        QuestDetail d = new QuestDetail();
        d.questId = id;
        d.name = name;
        d.state = state;
        d.canSubmit = QuestGraphNode.STATE_UNLOCKED.equals(state);
        if (prereqId != null) {
            d.prereqs.add(prereqId);
        }
        QuestTaskDto t = new QuestTaskDto();
        t.index = 0;
        t.type = QuestTaskDto.TYPE_CHECKBOX;
        t.submittable = true;
        d.tasks.add(t);
        return d;
    }

    private static QuestDetail makeUnclaimedRewardQuest(String id, boolean includeChoice) {
        QuestDetail q = new QuestDetail();
        q.questId = id;
        q.name = "Steel Milestone";
        q.state = QuestGraphNode.STATE_UNCLAIMED;
        q.canClaimToAe = true;

        QuestRewardDto itemRw = new QuestRewardDto();
        itemRw.index = 0;
        itemRw.rewardId = 0;
        itemRw.type = QuestRewardDto.TYPE_ITEM;
        itemRw.aeClaimable = true;
        itemRw.items.add(makeItemReq(0, "item", "item:gregtech:gt.metaitem.01@11305", "Steel Ingot", 4L, 0L));
        q.rewards.add(itemRw);

        if (includeChoice) {
            QuestRewardDto choiceRw = new QuestRewardDto();
            choiceRw.index = 1;
            choiceRw.rewardId = 1;
            choiceRw.type = QuestRewardDto.TYPE_CHOICE;
            choiceRw.aeClaimable = true;
            choiceRw.items.add(makeItemReq(0, "item", "item:minecraft:copper_ingot@0", "Copper Ingot", 8L, 0L));
            choiceRw.items.add(makeItemReq(1, "item", "item:minecraft:diamond@0", "Diamond", 2L, 0L));
            q.rewards.add(choiceRw);
        }
        return q;
    }

    private static final class MockQuestBridge implements QuestBridge {

        final List<QuestLineSummary> lines = new ArrayList<QuestLineSummary>();
        final Map<String, QuestGraphData> graphs = new LinkedHashMap<String, QuestGraphData>();
        final Map<String, QuestDetail> details = new LinkedHashMap<String, QuestDetail>();
        final List<QuestSearchHit> searchPool = new ArrayList<QuestSearchHit>();

        boolean throwOnSubmit = false;
        long partialAcceptCap = Long.MAX_VALUE;
        final AtomicInteger detectCompleteCalls = new AtomicInteger();
        final AtomicInteger claimCalls = new AtomicInteger();
        volatile CountDownLatch checkboxEnteredLatch;
        volatile CountDownLatch checkboxReleaseLatch;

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
            return lines;
        }

        @Override
        public QuestGraphData getQuestLineGraphOnMainThread(String lineId, String playerName) {
            return graphs.get(lineId);
        }

        @Override
        public QuestDetail getQuestDetailOnMainThread(String questId, String playerName) {
            return details.get(questId);
        }

        @Override
        public QuestTaskApplyResult markCheckboxCompleteOnMainThread(String questId, int taskIndex, String playerName) {
            CountDownLatch entered = checkboxEnteredLatch;
            CountDownLatch release = checkboxReleaseLatch;
            if (entered != null) {
                entered.countDown();
            }
            if (release != null) {
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
            QuestDetail d = details.get(questId);
            if (d == null) return QuestTaskApplyResult.failure("not found");
            d.tasks.get(taskIndex).completed = true;
            d.state = QuestGraphNode.STATE_COMPLETED;
            unlockDependents(questId);
            QuestTaskApplyResult r = new QuestTaskApplyResult();
            r.ok = true;
            r.taskCompleted = true;
            r.questCompleted = true;
            r.newQuestState = d.state;
            return r;
        }

        @Override
        public QuestTaskApplyResult markDetectTaskCompleteOnMainThread(String questId, int taskIndex, String playerName) {
            detectCompleteCalls.incrementAndGet();
            QuestDetail d = details.get(questId);
            if (d == null) return QuestTaskApplyResult.failure("not found");
            d.tasks.get(taskIndex).completed = true;
            d.state = QuestGraphNode.STATE_COMPLETED;
            unlockDependents(questId);
            QuestTaskApplyResult r = new QuestTaskApplyResult();
            r.ok = true;
            r.taskCompleted = true;
            r.questCompleted = true;
            r.newQuestState = d.state;
            return r;
        }

        @Override
        public QuestTaskApplyResult submitTaskOnMainThread(String questId, int taskIndex, List<QuestSubmitInput> inputs,
            String playerName) {
            if (throwOnSubmit) {
                throw new RuntimeException("Simulated BQ failure");
            }
            QuestTaskApplyResult r = new QuestTaskApplyResult();
            r.ok = true;
            boolean allFull = true;
            for (QuestSubmitInput in : inputs) {
                long consumed = Math.min(in.count, partialAcceptCap);
                long unconsumed = Math.max(0L, in.count - consumed);
                r.consumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(consumed));
                r.unconsumedByReqIndex.put(Integer.valueOf(in.requirementIndex), Long.valueOf(unconsumed));
                if (unconsumed > 0L) allFull = false;
            }
            QuestDetail d = details.get(questId);
            if (d != null && allFull) {
                d.tasks.get(taskIndex).completed = true;
                d.state = QuestGraphNode.STATE_COMPLETED;
                unlockDependents(questId);
                r.taskCompleted = true;
                r.questCompleted = true;
            }
            r.newQuestState = d != null ? d.state : QuestGraphNode.STATE_UNLOCKED;
            return r;
        }

        @Override
        public boolean markQuestClaimedAndSyncPartyOnMainThread(String questId, String playerName) {
            claimCalls.incrementAndGet();
            QuestDetail d = details.get(questId);
            if (d == null || !QuestGraphNode.STATE_UNCLAIMED.equals(d.state)) {
                return false;
            }
            d.state = QuestGraphNode.STATE_COMPLETED;
            return true;
        }

        @Override
        public int getTotalQuestCountOnMainThread() {
            return details.size();
        }

        @Override
        public List<QuestSearchHit> searchQuestsOnMainThread(String query, String stateFilter, boolean mainOnly,
            int limit, String playerName) {
            String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";
            String[] tokens = q.isEmpty() ? new String[0] : q.split("\\s+");
            String st = stateFilter != null ? stateFilter.trim().toUpperCase(Locale.ROOT) : "";
            boolean filterState = !st.isEmpty() && !"ALL".equals(st);
            int cap = limit <= 0 ? Integer.MAX_VALUE : limit;

            List<QuestSearchHit> out = new ArrayList<QuestSearchHit>();
            for (QuestSearchHit hit : searchPool) {
                if (mainOnly && !hit.isMain) continue;
                if (filterState && !st.equalsIgnoreCase(hit.state)) continue;
                if (tokens.length > 0) {
                    String hay = (hit.name + " " + hit.enName + " " + hit.questId + " " + hit.lineName)
                        .toLowerCase(Locale.ROOT);
                    boolean match = true;
                    for (String tk : tokens) {
                        if (!tk.isEmpty() && hay.indexOf(tk) < 0) {
                            match = false;
                            break;
                        }
                    }
                    if (!match) continue;
                }
                out.add(hit);
                if (out.size() >= cap) break;
            }
            return out;
        }

        @Override
        public List<String> listUnclaimedQuestIdsOnMainThread(String lineIdFilter, String playerName) {
            List<String> out = new ArrayList<String>();
            for (QuestDetail d : details.values()) {
                if (QuestGraphNode.STATE_UNCLAIMED.equals(d.state)) {
                    if (lineIdFilter != null && !lineIdFilter.trim().isEmpty()
                        && !lineIdFilter.trim().equals(d.lineId)) {
                        continue;
                    }
                    out.add(d.questId);
                }
            }
            return out;
        }

        private void unlockDependents(String completedQuestId) {
            for (QuestDetail other : details.values()) {
                if (QuestGraphNode.STATE_LOCKED.equals(other.state) && other.prereqs.contains(completedQuestId)) {
                    boolean allMet = true;
                    for (String p : other.prereqs) {
                        QuestDetail pd = details.get(p);
                        if (pd == null || (!QuestGraphNode.STATE_COMPLETED.equals(pd.state)
                            && !QuestGraphNode.STATE_UNCLAIMED.equals(pd.state))) {
                            allMet = false;
                            break;
                        }
                    }
                    if (allMet) {
                        other.state = QuestGraphNode.STATE_UNLOCKED;
                        other.canSubmit = true;
                    }
                }
            }
        }
    }

    private static final class MockContext implements GridDeckContext {

        private final File dataDir;
        private final Logger log = LogManager.getLogger("GridDeck:quest-test");

        final Map<String, Long> aeStock = new LinkedHashMap<String, Long>();
        final Map<String, Boolean> aeCraftable = new LinkedHashMap<String, Boolean>();
        final AtomicInteger queryCallCount = new AtomicInteger();
        final AtomicInteger transferCallCount = new AtomicInteger();
        final AtomicInteger simulateInjectCalls = new AtomicInteger();
        final AtomicInteger injectCalls = new AtomicInteger();
        final AtomicInteger extractCalls = new AtomicInteger();
        boolean simulateInjectFails = false;
        int failSimulateInjectAfter = -1;
        boolean aeContractsAvailable = true;

        MockContext(File dataDir) {
            this.dataDir = dataDir;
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
        public void registerHandler(String action, ExtensionMessageHandler handler) {}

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
                    if (!aeContractsAvailable) return false;
                    return QuestCoordinatorService.CONTRACT_AE_QUERY.equals(contractKey)
                        || QuestCoordinatorService.CONTRACT_AE_TRANSFER.equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    Map<?, ?> req = (payload instanceof Map) ? (Map<?, ?>) payload : Collections.emptyMap();
                    String key = req.get("key") != null ? String.valueOf(req.get("key")) : "";

                    if (QuestCoordinatorService.CONTRACT_AE_QUERY.equals(contractKey)) {
                        queryCallCount.incrementAndGet();
                        long stock = aeStock.containsKey(key) ? aeStock.get(key).longValue() : 0L;
                        boolean craftable = Boolean.TRUE.equals(aeCraftable.get(key));
                        Map<String, Object> res = new LinkedHashMap<String, Object>();
                        res.put("found", Boolean.valueOf(stock > 0L || craftable));
                        res.put("count", Long.valueOf(stock));
                        res.put("craftable", Boolean.valueOf(craftable));
                        return CompletableFuture.completedFuture(ContractResult.ok(res));
                    }

                    if (QuestCoordinatorService.CONTRACT_AE_TRANSFER.equals(contractKey)) {
                        transferCallCount.incrementAndGet();
                        String action = req.get("action") != null ? String.valueOf(req.get("action")) : "extract";
                        long count = req.get("count") instanceof Number ? ((Number) req.get("count")).longValue() : 0L;
                        Map<String, Object> res = new LinkedHashMap<String, Object>();

                        if ("simulate_inject".equalsIgnoreCase(action)) {
                            int callNum = simulateInjectCalls.incrementAndGet();
                            boolean failSpace = simulateInjectFails
                                || (failSimulateInjectAfter >= 0 && callNum > failSimulateInjectAfter);
                            if (failSpace) {
                                res.put("ok", Boolean.FALSE);
                                res.put("transferred", Long.valueOf(0L));
                                res.put("remaining", Long.valueOf(count));
                            } else {
                                res.put("ok", Boolean.TRUE);
                                res.put("transferred", Long.valueOf(count));
                                res.put("remaining", Long.valueOf(0L));
                            }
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

                        if ("inject".equalsIgnoreCase(action)) {
                            injectCalls.incrementAndGet();
                            long cur = aeStock.containsKey(key) ? aeStock.get(key).longValue() : 0L;
                            aeStock.put(key, Long.valueOf(cur + count));
                            res.put("ok", Boolean.TRUE);
                            res.put("transferred", Long.valueOf(count));
                            res.put("remaining", Long.valueOf(0L));
                            return CompletableFuture.completedFuture(ContractResult.ok(res));
                        }
                    }

                    return CompletableFuture.completedFuture(
                        ContractResult.error("extension_unavailable", "Unknown contract: " + contractKey));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "Not used in unit tests");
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
            CompletableFuture<T> f = new CompletableFuture<T>();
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
