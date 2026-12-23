package com.general000.griddeck.ext.gtmb;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;
import com.general000.griddeck.ext.gtmb.bridge.GtmbReflectBridge;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.gtmb}:
 * <ul>
 *   <li>SPI metadata &amp; {@code requiredMods() == ["gtmb"]}.</li>
 *   <li>Empty public blueprint library graceful response &amp; paired PNG thumbnail encoding.</li>
 *   <li>OP-only / non-guest guards, bounds validation, and audit logging on {@code config.set} &amp; {@code recovery}.</li>
 *   <li>BOM cross-check against {@code ae.storage.query.v1} and graceful {@code stock: -1} fallback.</li>
 *   <li>Active construction/demolition/AE jobs telemetry RPC.</li>
 * </ul>
 */
public final class GtmbExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataRequiredModsAndHandlerRegistration() throws Exception {
        File dir = tmp.newFolder("gtmb-spi");
        MockContext ctx = new MockContext(dir);
        MockGtmbBridge bridge = new MockGtmbBridge();
        GtmbExtension ext = new GtmbExtension(bridge);

        Assert.assertEquals("gtmb", ext.id());
        Assert.assertEquals("喵蓝图库 (GTMB)", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("gtmb"), ext.requiredMods());
        Assert.assertEquals(Collections.singleton("gtmb.library"), ext.providedPanels());

        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.gtmb.library"));
        Assert.assertTrue(caps.contains("ext.gtmb.bom"));
        Assert.assertTrue(caps.contains("ext.gtmb.jobs"));
        Assert.assertTrue(caps.contains("ext.gtmb.recovery"));

        ext.onEnable(ctx);
        Assert.assertEquals("gtmb", ctx.lastBridgeName);
        Assert.assertEquals("ACTIVE", ctx.lastBridgeStatus);
        Assert.assertEquals("0.3.62", ctx.lastBridgeVersion);

        Assert.assertTrue(ctx.handlers.containsKey("library"));
        Assert.assertTrue(ctx.handlers.containsKey("blueprint.detail"));
        Assert.assertTrue(ctx.handlers.containsKey("jobs"));
        Assert.assertTrue(ctx.handlers.containsKey("recovery"));
        Assert.assertTrue(ctx.handlers.containsKey("config.set"));

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testEmptyLibraryGracefulResponseAndConfigFileReadWrite() throws Exception {
        File dataDir = tmp.newFolder("gtmb-data");
        File emptyLibDir = tmp.newFolder("MiaoBlueprints");
        File cfgDir = tmp.newFolder("gtmb-cfg");
        Path cfgPath = new File(cfgDir, "server-blueprint-library.cfg").toPath();

        GtmbReflectBridge realBridge = new GtmbReflectBridge(
            LogManager.getLogger("GtmbTest"), emptyLibDir.toPath(), cfgPath);
        MockContext ctx = new MockContext(dataDir);
        GtmbExtension ext = new GtmbExtension(realBridge);
        ext.onEnable(ctx);

        // Empty public library must return ok=true with empty list and default config
        ExtensionMessageHandler libHandler = ctx.handlers.get("library");
        Map<String, Object> res = (Map<String, Object>) libHandler.handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, res.get("ok"));
        Assert.assertEquals(Integer.valueOf(0), res.get("total"));
        List<?> blueprints = (List<?>) res.get("blueprints");
        Assert.assertNotNull(blueprints);
        Assert.assertTrue(blueprints.isEmpty());

        Map<String, Object> cfg = (Map<String, Object>) res.get("config");
        Assert.assertNotNull(cfg);
        Assert.assertEquals(Integer.valueOf(128), cfg.get("uploadKiBPerSecond"));
        Assert.assertEquals(Integer.valueOf(512), cfg.get("downloadKiBPerSecond"));
        Assert.assertEquals(Integer.valueOf(10), cfg.get("maxUploadsPerPlayer"));

        // Paired .gtnb-public + small valid PNG thumbnail (< 256 KiB) should encode as data:image/png;base64,...
        Path pubDir = emptyLibDir.toPath().resolve(".gtmb-public-native-v2");
        Files.createDirectories(pubDir);
        Files.write(pubDir.resolve("demo_ebf.gtnb-public"), "placeholder".getBytes(StandardCharsets.UTF_8));
        byte[] fakePng = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
        };
        Files.write(pubDir.resolve("demo_ebf.png"), fakePng);

        Map<String, Object> resWithDisk = (Map<String, Object>) libHandler.handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(1), resWithDisk.get("total"));
        List<Map<String, Object>> list = (List<Map<String, Object>>) resWithDisk.get("blueprints");
        Assert.assertEquals("demo_ebf", list.get(0).get("id"));
        String thumb = String.valueOf(list.get(0).get("thumbnailDataUrl"));
        Assert.assertTrue("Expected PNG data URL, got: " + thumb, thumb.startsWith("data:image/png;base64,"));

        // OP config.set writes config file fallback cleanly and logs audit
        JsonObject setReq = new JsonObject();
        setReq.addProperty("uploadKiB", 256);
        setReq.addProperty("downloadKiB", 768);
        setReq.addProperty("quota", 25);
        Map<String, Object> setRes = (Map<String, Object>) ctx.handlers.get("config.set")
            .handle("s1", "AdminOp", true, setReq);
        Assert.assertEquals(Boolean.TRUE, setRes.get("ok"));
        Assert.assertTrue(Files.isRegularFile(cfgPath));
        Assert.assertEquals(1, ctx.audits.size());
        Assert.assertTrue(ctx.audits.get(0).contains("ext|AdminOp|gtmb.config.set|library|"));

        // Re-reading library reflects persisted config values
        Map<String, Object> resAfter = (Map<String, Object>) libHandler.handle("s1", "Steve", false, new JsonObject());
        Map<String, Object> cfgAfter = (Map<String, Object>) resAfter.get("config");
        Assert.assertEquals(Integer.valueOf(256), cfgAfter.get("uploadKiBPerSecond"));
        Assert.assertEquals(Integer.valueOf(768), cfgAfter.get("downloadKiBPerSecond"));
        Assert.assertEquals(Integer.valueOf(25), cfgAfter.get("maxUploadsPerPlayer"));

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testOpAndGuestGuardsOnConfigSetAndRecovery() throws Exception {
        File dir = tmp.newFolder("gtmb-op");
        MockContext ctx = new MockContext(dir);
        MockGtmbBridge bridge = new MockGtmbBridge();
        GtmbExtension ext = new GtmbExtension(bridge);
        ext.onEnable(ctx);

        ExtensionMessageHandler configSet = ctx.handlers.get("config.set");
        ExtensionMessageHandler recovery = ctx.handlers.get("recovery");

        JsonObject validReq = new JsonObject();
        validReq.addProperty("uploadKiB", 200);
        validReq.addProperty("downloadKiB", 600);
        validReq.addProperty("quota", 20);

        // 1. Non-OP player rejected
        try {
            configSet.handle("s1", "NormalPlayer", false, validReq);
            Assert.fail("Expected SecurityException for non-OP config.set");
        } catch (SecurityException expected) {
            // expected
        }
        Assert.assertEquals(0, bridge.configUpdateCalls.get());
        Assert.assertTrue(ctx.audits.isEmpty());

        // 2. Guest user rejected defensively even if op flag were somehow true
        try {
            configSet.handle("s2", "Guest@Steve", true, validReq);
            Assert.fail("Expected SecurityException for guest config.set");
        } catch (SecurityException expected) {
            // expected
        }
        Assert.assertEquals(0, bridge.configUpdateCalls.get());

        // 3. Non-OP rejected on recovery
        try {
            recovery.handle("s1", "NormalPlayer", false, new JsonObject());
            Assert.fail("Expected SecurityException for non-OP recovery");
        } catch (SecurityException expected) {
            // expected
        }

        // 4. Out-of-bounds values rejected for OP
        JsonObject badReq = new JsonObject();
        badReq.addProperty("uploadKiB", 2048);
        badReq.addProperty("downloadKiB", 512);
        badReq.addProperty("quota", 10);
        try {
            configSet.handle("s3", "ServerOp", true, badReq);
            Assert.fail("Expected IllegalArgumentException for uploadKiB > 1024");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        Assert.assertEquals(0, bridge.configUpdateCalls.get());

        // 5. Valid OP config.set succeeds and records audit
        Map<String, Object> okRes = (Map<String, Object>) configSet.handle("s3", "ServerOp", true, validReq);
        Assert.assertEquals(Boolean.TRUE, okRes.get("ok"));
        Assert.assertEquals(1, bridge.configUpdateCalls.get());
        Assert.assertEquals(1, ctx.audits.size());
        Assert.assertTrue(ctx.audits.get(0).contains("ServerOp"));
        Assert.assertTrue(ctx.audits.get(0).contains("gtmb.config.set"));
        Assert.assertTrue(ctx.audits.get(0).contains("uploadKiB=200"));

        // 6. OP recovery succeeds
        Map<String, Object> recRes = (Map<String, Object>) recovery.handle("s3", "ServerOp", true, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, recRes.get("ok"));
        Assert.assertEquals(Integer.valueOf(1), recRes.get("total"));

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBlueprintDetailBomAeCrossCheckAndFallback() throws Exception {
        File dir = tmp.newFolder("gtmb-bom");
        MockContext ctx = new MockContext(dir);
        MockGtmbBridge bridge = new MockGtmbBridge();
        GtmbExtension ext = new GtmbExtension(bridge);
        ext.onEnable(ctx);

        ExtensionMessageHandler detailHandler = ctx.handlers.get("blueprint.detail");
        JsonObject req = new JsonObject();
        req.addProperty("id", "mega_ebf");
        req.addProperty("layerY", 1);

        // Case A: AE contract unavailable -> stock = -1 gracefully
        ctx.aeStorageAvailable = false;
        Map<String, Object> resNoAe = (Map<String, Object>) detailHandler.handle("s1", "Steve", false, req);
        Assert.assertEquals(Boolean.TRUE, resNoAe.get("ok"));
        Assert.assertEquals(Boolean.FALSE, resNoAe.get("aeStockAvailable"));
        List<Map<String, Object>> bomNoAe = (List<Map<String, Object>>) resNoAe.get("bom");
        Assert.assertEquals(2, bomNoAe.size());
        Assert.assertEquals(Long.valueOf(-1L), bomNoAe.get(0).get("stock"));
        Assert.assertEquals(Long.valueOf(-1L), bomNoAe.get(1).get("stock"));

        // Case B: AE contract available with partial stock
        ctx.aeStorageAvailable = true;
        ctx.aeStocks.put("item:gregtech:gt.blockcasings@11", Long.valueOf(64L));
        ctx.aeStocks.put("item:gregtech:gt.blockcasings5@0", Long.valueOf(10L));
        ctx.aeCraftable.put("item:gregtech:gt.blockcasings5@0", Boolean.TRUE);

        Map<String, Object> resWithAe = (Map<String, Object>) detailHandler.handle("s1", "Steve", false, req);
        Assert.assertEquals(Boolean.TRUE, resWithAe.get("aeStockAvailable"));
        List<Map<String, Object>> bomAe = (List<Map<String, Object>>) resWithAe.get("bom");
        // Row 0: required 32, stock 64 -> shortage 0
        Assert.assertEquals(Long.valueOf(64L), bomAe.get(0).get("stock"));
        Assert.assertEquals(Long.valueOf(0L), bomAe.get(0).get("shortage"));
        // Row 1: required 16, stock 10 -> shortage 6, craftable true
        Assert.assertEquals(Long.valueOf(10L), bomAe.get(1).get("stock"));
        Assert.assertEquals(Long.valueOf(6L), bomAe.get(1).get("shortage"));
        Assert.assertEquals(Boolean.TRUE, bomAe.get(1).get("craftable"));

        Map<String, Object> bomSum = (Map<String, Object>) resWithAe.get("bomSummary");
        Assert.assertEquals(Integer.valueOf(1), bomSum.get("shortageTypes"));
        Assert.assertEquals(Long.valueOf(6L), bomSum.get("totalShortage"));

        // Jobs telemetry RPC
        Map<String, Object> jobsRes = (Map<String, Object>) ctx.handlers.get("jobs")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, jobsRes.get("ok"));
        Assert.assertEquals(1, ((List<?>) jobsRes.get("placementJobs")).size());

        ext.onDisable();
    }

    // ---- Test Doubles ----

    private static final class MockGtmbBridge implements GtmbBridge {

        final AtomicInteger configUpdateCalls = new AtomicInteger(0);

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public String getHealthStatus() {
            return "ACTIVE";
        }

        @Override
        public String getDetectedVersion() {
            return "0.3.62";
        }

        @Override
        public String getHealthDetail() {
            return "Mock GTMB bridge active";
        }

        @Override
        public Map<String, Object> scanPublicLibrary(String query) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("available", Boolean.TRUE);
            out.put("blueprints", Collections.emptyList());
            out.put("total", Integer.valueOf(0));
            out.put("stats", Collections.emptyMap());
            out.put("config", Collections.emptyMap());
            return out;
        }

        @Override
        public Map<String, Object> loadBlueprintDetail(String id, Integer layerY) {
            Map<String, Object> row1 = new LinkedHashMap<String, Object>();
            row1.put("name", "Heat Proof Machine Casing");
            row1.put("itemKey", "item:gregtech:gt.blockcasings@11");
            row1.put("required", Long.valueOf(32L));

            Map<String, Object> row2 = new LinkedHashMap<String, Object>();
            row2.put("name", "Cupronickel Coil Block");
            row2.put("itemKey", "item:gregtech:gt.blockcasings5@0");
            row2.put("required", Long.valueOf(16L));

            List<Map<String, Object>> bom = new ArrayList<Map<String, Object>>();
            bom.add(row1);
            bom.add(row2);

            Map<String, Object> voxel = new LinkedHashMap<String, Object>();
            voxel.put("x", Integer.valueOf(0));
            voxel.put("y", Integer.valueOf(layerY != null ? layerY.intValue() : 0));
            voxel.put("z", Integer.valueOf(0));
            voxel.put("colorHex", "#f59e0b");
            voxel.put("label", "Electric Blast Furnace");

            Map<String, Object> frame = new LinkedHashMap<String, Object>();
            frame.put("sizeX", Long.valueOf(3L));
            frame.put("sizeY", Long.valueOf(4L));
            frame.put("sizeZ", Long.valueOf(3L));

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("found", Boolean.TRUE);
            out.put("id", id);
            out.put("frame", frame);
            out.put("layerYs", Arrays.asList(Integer.valueOf(0), Integer.valueOf(1), Integer.valueOf(2), Integer.valueOf(3)));
            out.put("selectedLayerY", layerY);
            out.put("bom", bom);
            out.put("voxels", Collections.singletonList(voxel));
            return out;
        }

        @Override
        public Map<String, Object> queryJobsAndMetrics() {
            Map<String, Object> job = new LinkedHashMap<String, Object>();
            job.put("player", "Steve");
            job.put("jobId", Integer.valueOf(1));
            job.put("completed", Integer.valueOf(24));
            job.put("total", Integer.valueOf(48));

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("available", Boolean.TRUE);
            out.put("placementJobs", Collections.singletonList(job));
            out.put("demolitionJobs", Collections.emptyList());
            out.put("aeOrders", Collections.emptyList());
            out.put("runtimeMetrics", Collections.emptyMap());
            out.put("libraryTransferStats", Collections.emptyMap());
            return out;
        }

        @Override
        public Map<String, Object> queryRecoveryReceipts() {
            Map<String, Object> receipt = new LinkedHashMap<String, Object>();
            receipt.put("source", "player_nbt");
            receipt.put("player", "Steve");
            receipt.put("id", "rec-001");
            receipt.put("phase", "interrupted");
            receipt.put("settled", Boolean.FALSE);

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("available", Boolean.TRUE);
            out.put("receipts", Collections.singletonList(receipt));
            out.put("total", Integer.valueOf(1));
            return out;
        }

        @Override
        public Map<String, Object> updateLibraryConfig(int uploadKiB, int downloadKiB, int quota, String actor) {
            configUpdateCalls.incrementAndGet();
            Map<String, Object> cfg = new LinkedHashMap<String, Object>();
            cfg.put("uploadKiBPerSecond", Integer.valueOf(uploadKiB));
            cfg.put("downloadKiBPerSecond", Integer.valueOf(downloadKiB));
            cfg.put("maxUploadsPerPlayer", Integer.valueOf(quota));

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("method", "command");
            out.put("command", "/gtmblibrary set " + uploadKiB + " " + downloadKiB + " " + quota);
            out.put("config", cfg);
            return out;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("GtmbMockCtx");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final List<String> audits = new ArrayList<String>();
        final Map<String, Long> aeStocks = new LinkedHashMap<String, Long>();
        final Map<String, Boolean> aeCraftable = new LinkedHashMap<String, Boolean>();
        boolean aeStorageAvailable = false;
        String lastBridgeName;
        String lastBridgeStatus;
        String lastBridgeVersion;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "gtmb"; }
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
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return aeStorageAvailable && "ae.storage.query.v1".equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (aeStorageAvailable && "ae.storage.query.v1".equals(contractKey) && payload instanceof Map) {
                        Object k = ((Map<?, ?>) payload).get("key");
                        String key = k != null ? String.valueOf(k) : "";
                        Long cnt = aeStocks.get(key);
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("found", Boolean.valueOf(cnt != null));
                        m.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                        m.put("craftable", Boolean.valueOf(Boolean.TRUE.equals(aeCraftable.get(key))));
                        m.put("networksQueried", Integer.valueOf(1));
                        return CompletableFuture.completedFuture(ContractResult.ok(m));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("extension_unavailable", "unavailable"));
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
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.lastBridgeName = bridgeName;
            this.lastBridgeStatus = status;
            this.lastBridgeVersion = detectedVersion;
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            audits.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }
    }
}
