package com.general000.griddeck.ext.gtmb;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
import com.general000.griddeck.ext.gtmb.bridge.GtmbBridge;
import com.general000.griddeck.ext.gtmb.bridge.GtmbReflectBridge;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.gtmb}.
 */
public final class GtmbExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataRequiredModsAndAccessModes() throws Exception {
        File dir = tmp.newFolder("gtmb-spi");
        MockContext ctx = new MockContext(dir);
        MockGtmbBridge bridge = new MockGtmbBridge();
        GtmbExtension ext = new GtmbExtension(bridge);

        Assert.assertEquals("gtmb", ext.id());
        Assert.assertEquals("喵蓝图库 (GTMB)", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("gtmb"), ext.requiredMods());
        Assert.assertEquals(Collections.singleton("gtmb.library"), ext.providedPanels());
        Assert.assertTrue(ext.optional().contains("ae.storage.query_batch.v1"));

        ext.onEnable(ctx);
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("library"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("blueprint.detail"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("jobs"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("recovery"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("config.set"));

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testConfigBraceDepthAtomicWriteAndPathTraversalGuard() throws Exception {
        File dataDir = tmp.newFolder("gtmb-data");
        File emptyLibDir = tmp.newFolder("MiaoBlueprints");
        File cfgDir = tmp.newFolder("gtmb-cfg");
        Path cfgPath = new File(cfgDir, "server-blueprint-library.cfg").toPath();

        // Pre-seed config with serverblueprintlibrary followed by a trailing section
        String existingCfg = "# Configuration file\n\n"
            + "serverblueprintlibrary {\n"
            + "    I:uploadKiBPerSecond=64\n"
            + "}\n\n"
            + "unrelated {\n"
            + "    I:other=1\n"
            + "}\n";
        Files.write(cfgPath, existingCfg.getBytes(StandardCharsets.UTF_8));

        GtmbReflectBridge realBridge = new GtmbReflectBridge(
            LogManager.getLogger("GtmbTest"), emptyLibDir.toPath(), cfgPath);

        // Write config updates -> missing keys must be inserted inside serverblueprintlibrary, NOT inside unrelated
        realBridge.writeLibraryConfigFile(cfgPath, 256, 768, 25);
        String updated = new String(Files.readAllBytes(cfgPath), StandardCharsets.UTF_8);
        int idxSec = updated.indexOf("serverblueprintlibrary {");
        int idxUnrel = updated.indexOf("unrelated {");
        int idxDown = updated.indexOf("I:downloadKiBPerSecond=768");
        int idxQuota = updated.indexOf("I:maxUploadsPerPlayer=25");
        Assert.assertTrue("downloadKiB must be inserted inside serverblueprintlibrary section",
            idxDown > idxSec && idxDown < idxUnrel);
        Assert.assertTrue("quota must be inserted inside serverblueprintlibrary section",
            idxQuota > idxSec && idxQuota < idxUnrel);
        // AtomicJsonStore creates a .bak backup when overwriting existing file
        Assert.assertTrue(new File(cfgDir, "server-blueprint-library.cfg.bak").isFile());

        // Traversal / NUL / colon IDs must be rejected cleanly
        Map<String, Object> badColon = realBridge.loadBlueprintDetail("C:evil", null);
        Assert.assertEquals(Boolean.FALSE, badColon.get("found"));
        Map<String, Object> badNul = realBridge.loadBlueprintDetail("demo\0.gtnb", null);
        Assert.assertEquals(Boolean.FALSE, badNul.get("found"));
        Map<String, Object> badDot = realBridge.loadBlueprintDetail("../secret", null);
        Assert.assertEquals(Boolean.FALSE, badDot.get("found"));

        // Paired PNG thumbnail still encodes properly
        Path pubDir = emptyLibDir.toPath().resolve(".gtmb-public-native-v2");
        Files.createDirectories(pubDir);
        Files.write(pubDir.resolve("demo_ebf.gtnb-public"), "placeholder".getBytes(StandardCharsets.UTF_8));
        byte[] fakePng = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
        };
        Files.write(pubDir.resolve("demo_ebf.png"), fakePng);

        MockContext ctx = new MockContext(dataDir);
        GtmbExtension ext = new GtmbExtension(realBridge);
        ext.onEnable(ctx);
        Map<String, Object> resWithDisk = (Map<String, Object>) ctx.handlers.get("library")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(1), resWithDisk.get("total"));
        List<Map<String, Object>> list = (List<Map<String, Object>>) resWithDisk.get("blueprints");
        Assert.assertTrue(String.valueOf(list.get(0).get("thumbnailDataUrl")).startsWith("data:image/png;base64,"));
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testBatchAeBomAclStrictJobsIsolationAndRealGuestCheck() throws Exception {
        File dir = tmp.newFolder("gtmb-bom");
        MockContext ctx = new MockContext(dir);
        ctx.sessionQuery.addGuest("s-guest-steve", "Steve");
        ctx.aeBatchAvailable = true;
        ctx.aeStocks.put("item:gregtech:gt.blockcasings@11", Long.valueOf(64L));
        ctx.aeStocks.put("item:gregtech:gt.blockcasings5@0", Long.valueOf(10L));
        ctx.aeCraftable.put("item:gregtech:gt.blockcasings5@0", Boolean.TRUE);
        ctx.deniedBridges.add("bridge-bob");

        MockGtmbBridge bridge = new MockGtmbBridge();
        GtmbExtension ext = new GtmbExtension(bridge);
        ext.onEnable(ctx);

        // 1. Network ACL blocks blueprint.detail when bridgeId is unauthorized
        JsonObject deniedReq = new JsonObject();
        deniedReq.addProperty("id", "mega_ebf");
        deniedReq.addProperty("bridgeId", "bridge-bob");
        try {
            ctx.handlers.get("blueprint.detail").handle("s1", "Steve", false, deniedReq);
            Assert.fail("Unauthorized bridgeId must throw SecurityException");
        } catch (SecurityException expected) {}

        // 2. Single ae.storage.query_batch.v1 call with actor/op/role/guestOwner metadata
        JsonObject okReq = new JsonObject();
        okReq.addProperty("id", "mega_ebf");
        okReq.addProperty("layerY", 1);
        okReq.addProperty("bridgeId", "bridge-steve");
        Map<String, Object> res = (Map<String, Object>) ctx.handlers.get("blueprint.detail")
            .handle("s-guest-steve", "viewer-user", false, okReq);

        Assert.assertEquals("Must issue exactly ONE ae.storage.query_batch.v1 call", 1, ctx.batchCalls.get());
        Assert.assertEquals("viewer-user", ctx.lastBatchPayload.get("actor"));
        Assert.assertEquals(Boolean.FALSE, ctx.lastBatchPayload.get("op"));
        Assert.assertEquals("GUEST", ctx.lastBatchPayload.get("role"));
        Assert.assertEquals("Steve", ctx.lastBatchPayload.get("guestOwner"));
        Assert.assertEquals(Boolean.TRUE, res.get("aeStockAvailable"));
        List<Map<String, Object>> bom = (List<Map<String, Object>>) res.get("bom");
        Assert.assertEquals(Long.valueOf(64L), bom.get(0).get("stock"));
        Assert.assertEquals(Long.valueOf(0L), bom.get(0).get("shortage"));
        Assert.assertEquals(Long.valueOf(10L), bom.get(1).get("stock"));
        Assert.assertEquals(Long.valueOf(6L), bom.get(1).get("shortage"));
        Assert.assertEquals(Boolean.TRUE, bom.get(1).get("craftable"));

        // 3. Jobs strict isolation: Steve sees only Steve's job; GUEST for Steve sees Steve's; OP sees both
        Map<String, Object> steveJobs = (Map<String, Object>) ctx.handlers.get("jobs")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(1, ((List<?>) steveJobs.get("placementJobs")).size());
        Map<String, Object> guestJobs = (Map<String, Object>) ctx.handlers.get("jobs")
            .handle("s-guest-steve", "viewer-user", false, new JsonObject());
        Assert.assertEquals(1, ((List<?>) guestJobs.get("placementJobs")).size());
        Map<String, Object> opJobs = (Map<String, Object>) ctx.handlers.get("jobs")
            .handle("s-op", "AdminOP", true, new JsonObject());
        Assert.assertEquals(2, ((List<?>) opJobs.get("placementJobs")).size());

        // 4. Real SessionQuery.isGuest(sid) blocks guest on config.set even with non-"guest" username
        JsonObject validCfg = new JsonObject();
        validCfg.addProperty("uploadKiB", 200);
        validCfg.addProperty("downloadKiB", 600);
        validCfg.addProperty("quota", 20);
        try {
            ctx.handlers.get("config.set").handle("s-guest-steve", "NotNamedGuest", true, validCfg);
            Assert.fail("Guest session must be blocked on config.set");
        } catch (SecurityException expected) {}

        ext.onDisable();
    }

    // ---- Test Doubles ----

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();
        void addGuest(String sid, String owner) { guestOwners.put(sid, owner); }
        @Override public int activeSessionCount() { return 1; }
        @Override public boolean isSessionConnected(String sessionId) { return true; }
        @Override public String getUsername(String sessionId) { return ""; }
        @Override public boolean isOp(String sessionId) { return false; }
        @Override public boolean isGuest(String sessionId) { return guestOwners.containsKey(sessionId); }
        @Override public String getRole(String sessionId) { return isGuest(sessionId) ? "GUEST" : "OWNER"; }
        @Override public String getGuestOwner(String sessionId) {
            String v = guestOwners.get(sessionId);
            return v != null ? v : "";
        }
        @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
    }

    private static final class MockGtmbBridge implements GtmbBridge {
        final AtomicInteger configUpdateCalls = new AtomicInteger(0);
        @Override public boolean isAvailable() { return true; }
        @Override public String getHealthStatus() { return "ACTIVE"; }
        @Override public String getDetectedVersion() { return "0.3.62"; }
        @Override public String getHealthDetail() { return "Mock GTMB bridge active"; }

        @Override
        public Map<String, Object> scanPublicLibrary(String query) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("available", Boolean.TRUE);
            out.put("blueprints", Collections.emptyList());
            out.put("total", Integer.valueOf(0));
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

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("found", Boolean.TRUE);
            out.put("id", id);
            out.put("bom", new ArrayList<Map<String, Object>>(Arrays.asList(row1, row2)));
            out.put("voxels", Collections.emptyList());
            return out;
        }

        @Override
        public Map<String, Object> queryJobsAndMetrics() {
            Map<String, Object> jSteve = new LinkedHashMap<String, Object>();
            jSteve.put("player", "Steve");
            jSteve.put("jobId", Integer.valueOf(1));
            Map<String, Object> jBob = new LinkedHashMap<String, Object>();
            jBob.put("player", "Bob");
            jBob.put("jobId", Integer.valueOf(2));

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("available", Boolean.TRUE);
            out.put("placementJobs", Arrays.asList(jSteve, jBob));
            out.put("demolitionJobs", Collections.emptyList());
            out.put("aeOrders", Collections.emptyList());
            out.put("runtimeMetrics", Collections.singletonMap("enabled", Boolean.TRUE));
            out.put("libraryTransferStats", Collections.singletonMap("activeUploads", Integer.valueOf(1)));
            return out;
        }

        @Override
        public Map<String, Object> queryRecoveryReceipts() {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("receipts", Collections.emptyList());
            out.put("total", Integer.valueOf(0));
            return out;
        }

        @Override
        public Map<String, Object> updateLibraryConfig(int uploadKiB, int downloadKiB, int quota, String actor) {
            configUpdateCalls.incrementAndGet();
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("method", "command");
            return out;
        }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final Logger log = LogManager.getLogger("GtmbMockCtx");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final List<String> audits = new ArrayList<String>();
        final Map<String, Long> aeStocks = new LinkedHashMap<String, Long>();
        final Map<String, Boolean> aeCraftable = new LinkedHashMap<String, Boolean>();
        final List<String> deniedBridges = new ArrayList<String>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();
        final AtomicInteger batchCalls = new AtomicInteger(0);
        Map<?, ?> lastBatchPayload;
        boolean aeBatchAvailable = false;

        MockContext(File dir) { this.dir = dir; }

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "gtmb"; }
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
        public boolean canAccessNetwork(String sessionId, String networkId, boolean writeAccess) {
            return !deniedBridges.contains(networkId);
        }

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}
                @Override public boolean isAvailable(String contractKey) {
                    return aeBatchAvailable && "ae.storage.query_batch.v1".equals(contractKey);
                }
                @Override @SuppressWarnings("unchecked")
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (aeBatchAvailable && "ae.storage.query_batch.v1".equals(contractKey) && payload instanceof Map) {
                        batchCalls.incrementAndGet();
                        lastBatchPayload = (Map<?, ?>) payload;
                        List<String> keys = (List<String>) lastBatchPayload.get("keys");
                        Map<String, Object> results = new LinkedHashMap<String, Object>();
                        for (String key : keys) {
                            Long cnt = aeStocks.get(key);
                            Map<String, Object> item = new LinkedHashMap<String, Object>();
                            item.put("found", Boolean.valueOf(cnt != null));
                            item.put("count", Long.valueOf(cnt != null ? cnt.longValue() : 0L));
                            item.put("craftable", Boolean.valueOf(Boolean.TRUE.equals(aeCraftable.get(key))));
                            results.put(key, item);
                        }
                        Map<String, Object> resp = new LinkedHashMap<String, Object>();
                        resp.put("networksQueried", Integer.valueOf(1));
                        resp.put("results", results);
                        return CompletableFuture.completedFuture(ContractResult.ok(resp));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("extension_unavailable", "unavailable"));
                }
                @Override public ContractResult callOnMainSync(String contractKey, Object payload) {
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
        @Override public SessionQuery sessions() { return sessionQuery; }
        @Override public AssetRegistry assets() { return null; }
        @Override public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {}
        @Override public void recordAudit(String category, String actor, String action, String target, String details) {
            audits.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }
    }
}
