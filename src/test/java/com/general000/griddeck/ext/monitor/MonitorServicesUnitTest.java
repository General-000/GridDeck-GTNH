package com.general000.griddeck.ext.monitor;

import java.io.File;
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
import com.general000.griddeck.ext.monitor.service.MonitorBindingService;

/**
 * Pure-Java unit tests for {@code ext.monitor}:
 * <ul>
 *   <li>Disk persistence &amp; reload from {@code ctx.dataDir()/bindings.json}</li>
 *   <li>Sampling all 6 source types ({@code ae_item|ae_fluid|gt_wireless_eu|gt_lsc_fill|gt_lsc_net|ae_power_usage})</li>
 *   <li>Strict 240-point cap in monitor ring buffer with oldest-point eviction &amp; row deltas</li>
 *   <li>Immediate sample on empty {@code previewBinding(id)}, zero-binding idle skip, and SPI metadata</li>
 * </ul>
 */
public final class MonitorServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testPersistenceReloadAllSourceTypesAndPreviewPayload() throws Exception {
        File dir = tmp.newFolder("monitor-persist");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;
        ctx.gtAvailable = true;
        ctx.aeStock.put("item:minecraft:iron_ingot@0", Long.valueOf(2500L));
        ctx.aeStock.put("fluid:oxygen", Long.valueOf(64000L));
        ctx.wirelessStoredEu = "120000000000000000000"; // 1.2e20 EU (> Long.MAX_VALUE)
        ctx.lscFillPct = 78.5D;
        ctx.lscNetEuPerTick = 250_000L;
        ctx.aePowerUsage = 1420.5D;

        MonitorBindingService svc = new MonitorBindingService(ctx, clock::get);

        // Idle sampler must do zero contract calls when no bindings exist
        Assert.assertEquals(0, svc.sampleAllBindings());
        Assert.assertEquals(0, ctx.contractCalls.get());

        // Create bindings covering all 6 source types
        String idAeItem = idOf(svc.saveBinding(
            null, "铁锭库存", "ae_item", "b1", "item:minecraft:iron_ingot@0", "line", "个", 10000.0D, "Alice", false));
        String idAeFluid = idOf(svc.saveBinding(
            null, "氧气存量", "ae_fluid", "b1", "oxygen", "pie", "mB", 100000.0D, "Alice", false));
        String idWireless = idOf(svc.saveBinding(
            null, "无线电网储能", "gt_wireless_eu", "", "Alice", "value", "EU", 0.0D, "Alice", false));
        String idLscFill = idOf(svc.saveBinding(
            null, "主超容电量", "gt_lsc_fill", "", "", "progress", "%", 0.0D, "Alice", false));
        String idLscNet = idOf(svc.saveBinding(
            null, "超容净输出", "gt_lsc_net", "", "", "bar", "EU/t", 500000.0D, "Alice", false));
        String idAePower = idOf(svc.saveBinding(
            null, "AE 功耗", "ae_power_usage", "b1", "", "table", "AE/t", 2000.0D, "Alice", false));

        Assert.assertTrue(new File(dir, MonitorBindingService.FILE_NAME).isFile());
        Assert.assertEquals(6, svc.totalCount());

        // Reload from disk into a fresh service instance
        MonitorBindingService reloaded = new MonitorBindingService(ctx, clock::get);
        Assert.assertEquals(6, reloaded.totalCount());

        // Preview on empty ring buffer triggers an immediate sample
        Map<String, Object> prevItem = reloaded.previewBinding(idAeItem);
        Assert.assertEquals(Boolean.TRUE, prevItem.get("ok"));
        Assert.assertEquals(Boolean.TRUE, prevItem.get("available"));
        Assert.assertEquals(2500.0D, ((Number) prevItem.get("latestValue")).doubleValue(), 0.01D);
        Assert.assertEquals(10000.0D, ((Number) prevItem.get("targetValue")).doubleValue(), 0.01D);
        Assert.assertEquals(25.0D, ((Number) prevItem.get("progressPct")).doubleValue(), 0.01D);
        Assert.assertEquals(1, ((List<?>) prevItem.get("points")).size());
        Assert.assertEquals(1, ((List<?>) prevItem.get("rows")).size());
        Assert.assertFalse(((List<?>) prevItem.get("categories")).isEmpty());
        Assert.assertEquals(Long.valueOf(clock.get()), prevItem.get("sampledAt"));

        // Verify fluid pie chart categories
        Map<String, Object> prevFluid = reloaded.previewBinding(idAeFluid);
        Assert.assertEquals(64000.0D, ((Number) prevFluid.get("latestValue")).doubleValue(), 0.01D);
        Assert.assertEquals(64.0D, ((Number) prevFluid.get("progressPct")).doubleValue(), 0.01D);
        List<Map<String, Object>> pieCats = (List<Map<String, Object>>) prevFluid.get("categories");
        Assert.assertEquals(2, pieCats.size());
        Assert.assertEquals(64000.0D, ((Number) pieCats.get(0).get("value")).doubleValue(), 0.01D);
        Assert.assertEquals(36000.0D, ((Number) pieCats.get(1).get("value")).doubleValue(), 0.01D);

        // Verify huge BigInteger wireless EU survives round2Safe without Long.MAX_VALUE truncation
        Map<String, Object> prevWireless = reloaded.previewBinding(idWireless);
        Assert.assertEquals(1.2e20D, ((Number) prevWireless.get("latestValue")).doubleValue(), 1.0e15D);

        // Verify LSC fill, LSC net, and AE power usage
        Map<String, Object> prevLscFill = reloaded.previewBinding(idLscFill);
        Assert.assertEquals(78.5D, ((Number) prevLscFill.get("latestValue")).doubleValue(), 0.01D);
        Assert.assertEquals(78.5D, ((Number) prevLscFill.get("progressPct")).doubleValue(), 0.01D);

        Map<String, Object> prevLscNet = reloaded.previewBinding(idLscNet);
        Assert.assertEquals(250000.0D, ((Number) prevLscNet.get("latestValue")).doubleValue(), 0.01D);
        Assert.assertEquals(50.0D, ((Number) prevLscNet.get("progressPct")).doubleValue(), 0.01D);

        Map<String, Object> prevAePower = reloaded.previewBinding(idAePower);
        Assert.assertEquals(1420.5D, ((Number) prevAePower.get("latestValue")).doubleValue(), 0.01D);

        // Verify listBindings reflects latestValue & pointCount
        Map<String, Object> listed = reloaded.listBindings();
        Assert.assertEquals(Integer.valueOf(6), listed.get("total"));
        List<Map<String, Object>> listRows = (List<Map<String, Object>>) listed.get("bindings");
        Assert.assertEquals(6, listRows.size());
        Assert.assertEquals(Integer.valueOf(1), listRows.get(0).get("pointCount"));

        // Delete persists across reload
        reloaded.deleteBinding(idAePower);
        MonitorBindingService afterDel = new MonitorBindingService(ctx, clock::get);
        Assert.assertEquals(5, afterDel.totalCount());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testRingBuffer240PointCapAndRowDeltas() throws Exception {
        File dir = tmp.newFolder("monitor-ring");
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;

        MonitorBindingService svc = new MonitorBindingService(ctx, clock::get);
        String id = idOf(svc.saveBinding(
            null, "铜锭监控", "ae_item", "b1", "item:gregtech:ingot_copper@0", "line", "个", 5000.0D, "Alice", false));

        // Sample 300 times (values 10, 20, 30, ..., 3000) -> ring buffer MUST stay capped at 240
        for (int i = 1; i <= 300; i++) {
            clock.addAndGet(10_000L);
            ctx.aeStock.put("item:gregtech:ingot_copper@0", Long.valueOf(i * 10L));
            int sampled = svc.sampleAllBindings();
            Assert.assertEquals(1, sampled);
        }

        Map<String, Object> preview = svc.previewBinding(id);
        Assert.assertEquals(Integer.valueOf(240), preview.get("pointCount"));
        Assert.assertEquals(Integer.valueOf(240), preview.get("maxPoints"));

        List<Map<String, Object>> points = (List<Map<String, Object>>) preview.get("points");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) preview.get("rows");
        Assert.assertEquals(MonitorBindingService.MAX_HISTORY_POINTS, points.size());
        Assert.assertEquals(MonitorBindingService.MAX_HISTORY_POINTS, rows.size());

        // Oldest 60 points evicted -> first kept sample is i=61 (value 610), last is i=300 (value 3000)
        Assert.assertEquals(610.0D, ((Number) points.get(0).get("value")).doubleValue(), 0.01D);
        Assert.assertEquals(3000.0D, ((Number) points.get(239).get("value")).doubleValue(), 0.01D);
        Assert.assertEquals(clock.get(), ((Number) points.get(239).get("ts")).longValue());

        // Row deltas: first row delta=0, subsequent rows delta=+10
        Assert.assertEquals(0.0D, ((Number) rows.get(0).get("delta")).doubleValue(), 0.01D);
        Assert.assertEquals(10.0D, ((Number) rows.get(1).get("delta")).doubleValue(), 0.01D);
        Assert.assertEquals(10.0D, ((Number) rows.get(239).get("delta")).doubleValue(), 0.01D);

        // Changing targetKey resets stale ring buffer
        svc.saveBinding(id, "铜锭监控", "ae_item", "b1", "item:gregtech:ingot_tin@0", "line", "个", 5000.0D, "Alice", false);
        Map<String, Object> listed = svc.listBindings();
        List<Map<String, Object>> bindings = (List<Map<String, Object>>) listed.get("bindings");
        Assert.assertEquals(Integer.valueOf(0), bindings.get(0).get("pointCount"));
    }

    @Test
    public void testMaxBindingsCapAndExtensionSpiMetadata() throws Exception {
        File dir = tmp.newFolder("monitor-spi");
        MockContext ctx = new MockContext(dir);

        MonitorExtension ext = new MonitorExtension();
        Assert.assertEquals("monitor", ext.id());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("monitor.bindings"), ext.providedPanels());
        Assert.assertTrue(ext.optional().contains("ae.storage.query.v1"));
        Assert.assertTrue(ext.optional().contains("ae.storage.query_batch.v1"));
        Assert.assertTrue(ext.optional().contains("gt.power.query.v1"));

        ext.onEnable(ctx);
        Set<String> rpcs = ctx.handlers.keySet();
        Assert.assertTrue(rpcs.contains("list"));
        Assert.assertTrue(rpcs.contains("save"));
        Assert.assertTrue(rpcs.contains("delete"));
        Assert.assertTrue(rpcs.contains("preview"));
        Assert.assertNotNull(ctx.providedContracts.get("monitor.ops.refresh.v1"));
        Assert.assertEquals(Long.valueOf(10_000L), ctx.scheduledPeriods.get("monitor_sample"));

        ContractResult refreshRes = ctx.providedContracts.get("monitor.ops.refresh.v1")
            .handle(Collections.singletonMap("force", Boolean.TRUE)).get();
        Assert.assertTrue(refreshRes.isOk());

        ext.onServerStopping();
        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains("monitor_sample"));

        // Verify 120-binding cap
        MonitorBindingService capSvc = new MonitorBindingService(ctx);
        for (int i = 0; i < MonitorBindingService.MAX_BINDINGS; i++) {
            capSvc.saveBinding(null, "Slot " + i, "gt_lsc_fill", "", "", "progress", "%", 100.0D, "Alice", false);
        }
        boolean threw = false;
        try {
            capSvc.saveBinding(null, "Overflow", "gt_lsc_fill", "", "", "progress", "%", 100.0D, "Alice", false);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        Assert.assertTrue("Exceeding MAX_BINDINGS must fail", threw);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictOwnershipIsolationBatchAeAndHibernation() throws Exception {
        File dir = tmp.newFolder("monitor-isolation");
        MockContext ctx = new MockContext(dir);
        ctx.aeAvailable = true;
        ctx.aeBatchAvailable = true;
        ctx.aeStock.put("item:minecraft:iron_ingot@0", Long.valueOf(100L));
        ctx.aeStock.put("item:minecraft:gold_ingot@0", Long.valueOf(200L));

        MonitorBindingService svc = new MonitorBindingService(ctx);
        String aliceId1 = idOf(svc.saveBinding(
            null, "Alice Iron", "ae_item", "b1", "item:minecraft:iron_ingot@0", "line", "个", 500.0D, "Alice", false));
        String aliceId2 = idOf(svc.saveBinding(
            null, "Alice Gold", "ae_item", "b1", "item:minecraft:gold_ingot@0", "line", "个", 500.0D, "Alice", false));
        String bobId = idOf(svc.saveBinding(
            null, "Bob LSC", "gt_lsc_fill", "", "", "progress", "%", 100.0D, "Bob", false));
        String unownedId = idOf(svc.saveBinding(
            null, "Unowned LSC", "gt_lsc_fill", "", "", "progress", "%", 100.0D, "", true));

        // Non-OP cannot bind another player's wireless EU
        boolean wirelessBlocked = false;
        try {
            svc.saveBinding(null, "Spy", "gt_wireless_eu", "", "Bob", "value", "EU", 0.0D, "Alice", false);
        } catch (SecurityException se) {
            wirelessBlocked = true;
        }
        Assert.assertTrue("Non-OP binding another player's gt_wireless_eu must throw SecurityException", wirelessBlocked);

        // Read isolation: Alice sees ONLY her 2 bindings; GUEST for Alice sees 2; OP sees all 4
        Assert.assertEquals(Integer.valueOf(2), svc.listBindings("Alice", false, "OWNER", "").get("total"));
        Assert.assertEquals(Integer.valueOf(2), svc.listBindings("guest@Alice", false, "GUEST", "Alice").get("total"));
        Assert.assertEquals(Integer.valueOf(4), svc.listBindings("Admin", true, "OP", "").get("total"));

        // Cross-player & unowned preview/update/delete MUST throw SecurityException
        assertForbidden(() -> svc.previewBinding(bobId, false, "Alice", false, "OWNER", ""));
        assertForbidden(() -> svc.previewBinding(unownedId, false, "Alice", false, "OWNER", ""));
        assertForbidden(() -> svc.saveBinding(bobId, "Hacked", "gt_lsc_fill", "", "", "progress", "%", 100.0D, "Alice", false));
        assertForbidden(() -> svc.deleteBinding(bobId, "Alice", false));
        assertForbidden(() -> svc.deleteBinding(unownedId, "Alice", false));

        // Zero-session hibernation skips sampling completely
        ctx.activeSessions = 0;
        Assert.assertEquals(0, svc.sampleAllBindings());
        Assert.assertEquals(0, ctx.contractCalls.get());

        // Scanning paused skips sampling even with active sessions
        ctx.activeSessions = 2;
        ctx.scanningPaused = true;
        Assert.assertEquals(0, svc.sampleAllBindings());
        Assert.assertEquals(0, ctx.contractCalls.get());

        // Active sessions + unpaused -> samples Alice's 2 AE bindings in 1 single batch call!
        ctx.scanningPaused = false;
        int sampled = svc.sampleAllBindings();
        Assert.assertEquals(2, sampled);
        Assert.assertEquals(1, ctx.aeBatchCalls.get());
        Assert.assertEquals(0, ctx.aeSingleCalls.get());
        Assert.assertEquals(100.0D,
            ((Number) svc.previewBinding(aliceId1, false, "Alice", false, "OWNER", "").get("latestValue")).doubleValue(), 0.01D);
        Assert.assertEquals(200.0D,
            ((Number) svc.previewBinding(aliceId2, false, "Alice", false, "OWNER", "").get("latestValue")).doubleValue(), 0.01D);
    }

    private static void assertForbidden(Runnable r) {
        boolean denied = false;
        try {
            r.run();
        } catch (SecurityException se) {
            denied = true;
        }
        Assert.assertTrue("Cross-player / unowned access must throw SecurityException", denied);
    }

    @SuppressWarnings("unchecked")
    private static String idOf(Map<String, Object> saveResult) {
        Map<String, Object> b = (Map<String, Object>) saveResult.get("binding");
        return String.valueOf(b.get("id"));
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("MonitorTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, ContractHandler> providedContracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, Long> scheduledPeriods = new LinkedHashMap<String, Long>();
        final java.util.List<String> cancelledTasks = new java.util.ArrayList<String>();
        final Map<String, Long> aeStock = new LinkedHashMap<String, Long>();
        final AtomicInteger contractCalls = new AtomicInteger(0);
        final AtomicInteger aeBatchCalls = new AtomicInteger(0);
        final AtomicInteger aeSingleCalls = new AtomicInteger(0);

        boolean aeAvailable = false;
        boolean aeBatchAvailable = false;
        boolean gtAvailable = false;
        boolean scanningPaused = false;
        int activeSessions = 1;
        String wirelessStoredEu = "0";
        double lscFillPct = 0.0D;
        long lscNetEuPerTick = 0L;
        double aePowerUsage = 0.0D;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "monitor"; }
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
                    providedContracts.put("monitor." + name + ".v" + version, handler);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    if (aeBatchAvailable && MonitorBindingService.CONTRACT_AE_STORAGE_BATCH.equals(contractKey)) return true;
                    if (MonitorBindingService.CONTRACT_AE_STORAGE.equals(contractKey)) return aeAvailable;
                    if (MonitorBindingService.CONTRACT_GT_POWER.equals(contractKey)) return gtAvailable;
                    return false;
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    contractCalls.incrementAndGet();
                    if (aeBatchAvailable && MonitorBindingService.CONTRACT_AE_STORAGE_BATCH.equals(contractKey)) {
                        aeBatchCalls.incrementAndGet();
                        Map<String, Object> results = new LinkedHashMap<String, Object>();
                        if (payload instanceof Map && ((Map<?, ?>) payload).get("keys") instanceof List) {
                            List<?> keys = (List<?>) ((Map<?, ?>) payload).get("keys");
                            for (Object ko : keys) {
                                String key = String.valueOf(ko);
                                Long cnt = aeStock.get(key);
                                Map<String, Object> m = new LinkedHashMap<String, Object>();
                                m.put("found", Boolean.valueOf(cnt != null));
                                m.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                                results.put(key, m);
                            }
                        }
                        return CompletableFuture.completedFuture(
                            ContractResult.ok(Collections.singletonMap("results", results)));
                    }
                    if (aeAvailable && MonitorBindingService.CONTRACT_AE_STORAGE.equals(contractKey)) {
                        aeSingleCalls.incrementAndGet();
                        String key = null;
                        if (payload instanceof Map) {
                            Object k = ((Map<?, ?>) payload).get("key");
                            if (k != null) key = String.valueOf(k);
                        }
                        Long cnt = key != null ? aeStock.get(key) : null;
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("found", Boolean.valueOf(cnt != null));
                        m.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                        return CompletableFuture.completedFuture(ContractResult.ok(m));
                    }
                    if (gtAvailable && MonitorBindingService.CONTRACT_GT_POWER.equals(contractKey)) {
                        Map<String, Object> wireless = new LinkedHashMap<String, Object>();
                        wireless.put("available", Boolean.TRUE);
                        wireless.put("storedEu", wirelessStoredEu);

                        Map<String, Object> lsc = new LinkedHashMap<String, Object>();
                        lsc.put("fillPct", Double.valueOf(lscFillPct));
                        lsc.put("netEuPerTick", Long.valueOf(lscNetEuPerTick));

                        Map<String, Object> ae = new LinkedHashMap<String, Object>();
                        ae.put("available", Boolean.TRUE);
                        ae.put("avgUsageAePerTick", Double.valueOf(aePowerUsage));

                        Map<String, Object> snap = new LinkedHashMap<String, Object>();
                        snap.put("ok", Boolean.TRUE);
                        snap.put("wireless", wireless);
                        snap.put("lsc", lsc);
                        snap.put("ae", ae);
                        return CompletableFuture.completedFuture(ContractResult.ok(snap));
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

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledPeriods.put(taskId, Long.valueOf(periodMs));
        }

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override
        public boolean isScanningPaused() {
            return scanningPaused;
        }

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return activeSessions; }
                @Override public boolean isSessionConnected(String sessionId) { return true; }
                @Override public String getUsername(String sessionId) { return "Alice"; }
                @Override public boolean isOp(String sessionId) { return false; }
                @Override public java.util.Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
        }
        @Override public AssetRegistry assets() { return null; }
    }
}
