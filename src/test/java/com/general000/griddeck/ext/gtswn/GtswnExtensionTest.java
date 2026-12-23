package com.general000.griddeck.ext.gtswn;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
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
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.gtswn.bridge.GtswnBridge;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.gtswn}:
 * <ul>
 *   <li>SPI metadata, {@code requiredMods()} containing {@code "gtswn"}, panels &amp; capabilities.</li>
 *   <li>Fallback mode lifecycle ({@code onEnable}/{@code onDisable}) with null/mock Minecraft server.</li>
 *   <li>RPC actions {@code overview}, {@code devices}, {@code quantum}, {@code safety}, and {@code safety.set}.</li>
 *   <li>DIT sorting by {@code |inAvg| + |outAvg|} descending, filtering, limit clamping, and OP-only safety audit.</li>
 * </ul>
 */
public final class GtswnExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataAndRequiredMods() {
        GtswnExtension ext = new GtswnExtension();
        Assert.assertEquals("gtswn", ext.id());
        Assert.assertEquals("GTSWN 无线电网与量子 AE", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());

        Set<String> reqMods = ext.requiredMods();
        Assert.assertEquals(1, reqMods.size());
        Assert.assertTrue("requiredMods must contain 'gtswn'", reqMods.contains("gtswn"));

        Set<String> panels = ext.providedPanels();
        Assert.assertEquals(1, panels.size());
        Assert.assertTrue(panels.contains("gtswn.panel"));

        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.gtswn.overview"));
        Assert.assertTrue(caps.contains("ext.gtswn.devices"));
        Assert.assertTrue(caps.contains("ext.gtswn.quantum"));
        Assert.assertTrue(caps.contains("ext.gtswn.safety"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testFallbackModeLifecycleAndRpcsWithNullServer() throws Exception {
        File dir = tmp.newFolder("gtswn-fallback");
        MockContext ctx = new MockContext(dir);

        // Default constructor uses real GtswnReflectBridge with null MinecraftServer (fallback mode)
        GtswnExtension ext = new GtswnExtension();
        ext.onEnable(ctx);

        // Bridge health must be reported for "gtswn"
        Assert.assertEquals("gtswn", ctx.reportedBridgeName);
        Assert.assertNotNull(ctx.reportedBridgeStatus);
        Assert.assertEquals("FALLBACK", ctx.reportedBridgeStatus);
        Assert.assertNotNull(ctx.reportedBridgeVersion);
        Assert.assertNotNull(ctx.reportedBridgeDetail);

        // Handlers registered
        Assert.assertTrue(ctx.handlers.containsKey("overview"));
        Assert.assertTrue(ctx.handlers.containsKey("devices"));
        Assert.assertTrue(ctx.handlers.containsKey("quantum"));
        Assert.assertTrue(ctx.handlers.containsKey("safety.set"));

        // 1. overview RPC returns clean JSON map without throwing
        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertNotNull(overview);
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));
        Assert.assertTrue(overview.get("wireless") instanceof Map);
        Assert.assertTrue(overview.get("counts") instanceof Map);
        Map<String, Object> wireless = (Map<String, Object>) overview.get("wireless");
        Assert.assertEquals("0", wireless.get("euStored"));
        Assert.assertTrue(wireless.get("history") instanceof List);

        // 2. devices RPC returns clean JSON map with empty list
        Map<String, Object> devices = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertNotNull(devices);
        Assert.assertEquals(Boolean.TRUE, devices.get("ok"));
        Assert.assertEquals(Integer.valueOf(0), devices.get("total"));
        Assert.assertTrue(devices.get("devices") instanceof List);
        Assert.assertTrue(((List<?>) devices.get("devices")).isEmpty());

        // 3. quantum RPC returns clean JSON map with controllers/incorporations/wirelessNodes
        Map<String, Object> quantum = (Map<String, Object>) ctx.handlers.get("quantum")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertNotNull(quantum);
        Assert.assertEquals(Boolean.TRUE, quantum.get("ok"));
        Assert.assertTrue(quantum.get("controllers") instanceof List);
        Assert.assertTrue(quantum.get("incorporations") instanceof List);
        Assert.assertTrue(quantum.get("wirelessNodes") instanceof Map);

        // 4. OP safety toggle works cleanly in fallback mode and records audit
        JsonObject togglePayload = new JsonObject();
        togglePayload.addProperty("enabled", false);
        Map<String, Object> toggleRes = (Map<String, Object>) ctx.handlers.get("safety.set")
            .handle("s1", "AdminOP", true, togglePayload);
        Assert.assertEquals(Boolean.TRUE, toggleRes.get("ok"));
        Assert.assertEquals(Boolean.FALSE, toggleRes.get("enabled"));
        Assert.assertEquals(1, ctx.auditRecords.size());
        Assert.assertEquals("ext|AdminOP|gtswn.safety|off", ctx.auditRecords.get(0).prefix());

        // Clean disable (idempotent)
        ext.onDisable();
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testDeviceSortingFilteringQuantumAndOpSafetyGuards() throws Exception {
        File dir = tmp.newFolder("gtswn-mock");
        MockContext ctx = new MockContext(dir);
        MockGtswnBridge bridge = new MockGtswnBridge();

        GtswnExtension ext = new GtswnExtension(bridge);
        ext.onEnable(ctx);
        Assert.assertEquals("ACTIVE", ctx.reportedBridgeStatus);
        Assert.assertEquals("2.1.45", ctx.reportedBridgeVersion);

        // 1. Overview KPIs
        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, null);
        Assert.assertEquals(Boolean.TRUE, ov.get("ok"));
        Assert.assertEquals(Boolean.TRUE, ov.get("available"));
        Assert.assertEquals(Boolean.TRUE, ov.get("safetyEnabled"));
        Map<String, Object> counts = (Map<String, Object>) ov.get("counts");
        Assert.assertEquals(Integer.valueOf(3), counts.get("devices"));
        Assert.assertEquals(Integer.valueOf(2), counts.get("devicesRunning"));
        Assert.assertEquals(Integer.valueOf(1), counts.get("quantumControllers"));
        Assert.assertEquals(Integer.valueOf(1), counts.get("quantumIncorporations"));
        Assert.assertEquals(Integer.valueOf(5), counts.get("wirelessNodes"));
        Assert.assertEquals(Integer.valueOf(3), counts.get("uplinkNodes"));
        Assert.assertEquals(Integer.valueOf(2), counts.get("downlinkNodes"));

        // 2. Devices sorting by |inAvg| + |outAvg| descending
        Map<String, Object> devAll = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, new JsonObject());
        List<Map<String, Object>> devList = (List<Map<String, Object>>) devAll.get("devices");
        Assert.assertEquals(3, devList.size());
        Assert.assertEquals("Dyson Swarm", devList.get(0).get("name"));
        Assert.assertEquals("Mega EBF", devList.get(1).get("name"));
        Assert.assertEquals("Chemical Reactor", devList.get(2).get("name"));

        // 3. Devices query & stateFilter & limit
        JsonObject devFilter = new JsonObject();
        devFilter.addProperty("query", "ebf");
        devFilter.addProperty("stateFilter", "running");
        devFilter.addProperty("limit", 10);
        Map<String, Object> devFiltered = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, devFilter);
        Assert.assertEquals(Integer.valueOf(3), devFiltered.get("total"));
        Assert.assertEquals(Integer.valueOf(1), devFiltered.get("filtered"));
        List<Map<String, Object>> fList = (List<Map<String, Object>>) devFiltered.get("devices");
        Assert.assertEquals("Mega EBF", fList.get(0).get("name"));

        // Favorite filter
        JsonObject favFilter = new JsonObject();
        favFilter.addProperty("stateFilter", "favorite");
        Map<String, Object> favRes = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, favFilter);
        Assert.assertEquals(Integer.valueOf(1), favRes.get("filtered"));

        // 4. Quantum & Wireless Nodes
        Map<String, Object> qRes = (Map<String, Object>) ctx.handlers.get("quantum")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(1), qRes.get("controllerCount"));
        Assert.assertEquals(Integer.valueOf(1), qRes.get("incorporationCount"));
        Map<String, Object> wn = (Map<String, Object>) qRes.get("wirelessNodes");
        Assert.assertEquals(Integer.valueOf(5), wn.get("totalCount"));
        Assert.assertEquals(Integer.valueOf(3), wn.get("uplinkCount"));
        Assert.assertEquals(Integer.valueOf(2), wn.get("downlinkCount"));

        // 5. Non-OP forbidden on safety.set
        JsonObject disablePayload = new JsonObject();
        disablePayload.addProperty("enabled", false);
        try {
            ctx.handlers.get("safety.set").handle("s2", "NormalPlayer", false, disablePayload);
            Assert.fail("Expected SecurityException for non-OP caller");
        } catch (SecurityException expected) {
            Assert.assertTrue(expected.getMessage().contains("OP"));
        }

        // Guest forbidden even if op flag mistakenly passed
        try {
            ctx.handlers.get("safety.set").handle("s3", "guest", true, disablePayload);
            Assert.fail("Expected SecurityException for guest caller");
        } catch (SecurityException expected) {
            Assert.assertTrue(expected.getMessage().contains("Guest"));
        }

        // Missing enabled field rejected
        try {
            ctx.handlers.get("safety.set").handle("s4", "AdminOP", true, new JsonObject());
            Assert.fail("Expected IllegalArgumentException for missing enabled field");
        } catch (IllegalArgumentException expected) {
            Assert.assertTrue(expected.getMessage().contains("enabled"));
        }

        // OP succeeds & writes audit log
        Assert.assertEquals(0, ctx.auditRecords.size());
        Map<String, Object> setRes = (Map<String, Object>) ctx.handlers.get("safety.set")
            .handle("s4", "AdminOP", true, disablePayload);
        Assert.assertEquals(Boolean.TRUE, setRes.get("ok"));
        Assert.assertEquals(Boolean.FALSE, setRes.get("enabled"));
        Assert.assertFalse(bridge.safetyEnabled);
        Assert.assertEquals(1, ctx.auditRecords.size());
        Assert.assertEquals("ext|AdminOP|gtswn.safety|off", ctx.auditRecords.get(0).prefix());

        ext.onDisable();
    }

    // ---- Test Doubles ----

    private static final class AuditRecord {
        final String category;
        final String actor;
        final String action;
        final String target;
        final String details;

        AuditRecord(String category, String actor, String action, String target, String details) {
            this.category = category;
            this.actor = actor;
            this.action = action;
            this.target = target;
            this.details = details;
        }

        String prefix() {
            return category + "|" + actor + "|" + action + "|" + target;
        }
    }

    private static final class MockGtswnBridge implements GtswnBridge {
        boolean safetyEnabled = true;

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
            return "2.1.45";
        }

        @Override
        public String getHealthDetail() {
            return "Mock active GTSWN bridge";
        }

        @Override
        public Map<String, Object> readMonitorSnapshot(
            String requestedOwner,
            String requestedUuid,
            String callerUser,
            int historyLimit) {

            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.TRUE);
            m.put("online", Boolean.TRUE);
            m.put("networkUuid", "00000000-0000-0000-0000-000000000001");
            m.put("owner", "Steve");
            m.put("euStored", "987654321000000000000");
            m.put("eut", Double.valueOf(524288.0D));
            m.put("eutStr", "524288");
            m.put("avgEut", Double.valueOf(480000.0D));
            m.put("avgEutStr", "480000");

            List<Map<String, Object>> hist = new ArrayList<Map<String, Object>>();
            Map<String, Object> p1 = new LinkedHashMap<String, Object>();
            p1.put("ts", Long.valueOf(1700000000000L));
            p1.put("eut", Double.valueOf(450000.0D));
            p1.put("euStored", "987654320000000000000");
            hist.add(p1);
            Map<String, Object> p2 = new LinkedHashMap<String, Object>();
            p2.put("ts", Long.valueOf(1700000003000L));
            p2.put("eut", Double.valueOf(524288.0D));
            p2.put("euStored", "987654321000000000000");
            hist.add(p2);
            m.put("history", hist);
            m.put("profiles", Collections.emptyList());
            return m;
        }

        @Override
        public List<Map<String, Object>> readDeviceLedger(int maxScan) {
            List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
            // Intentionally unsorted to verify service sorts by |inAvg| + |outAvg| desc
            list.add(device("Chemical Reactor", 1101, 0, 10, 64, 10, "IDLE", 0, 0, 0, 128, false, "DOWNLINK"));
            list.add(device("Dyson Swarm", 14001, 0, 200, 120, -40, "RUNNING", 1000000, 0, 2000000, 0, true, "UPLINK"));
            list.add(device("Mega EBF", 12730, 0, 50, 70, 20, "RUNNING", 0, 32768, 0, 65536, false, "DOWNLINK"));
            return list;
        }

        private Map<String, Object> device(
            String name,
            int mteId,
            int dim,
            int x,
            int y,
            int z,
            String state,
            double instIn,
            double instOut,
            double inAvg,
            double outAvg,
            boolean favorite,
            String nodeType) {

            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("name", name);
            d.put("metaTileId", Integer.valueOf(mteId));
            d.put("dim", Integer.valueOf(dim));
            d.put("x", Integer.valueOf(x));
            d.put("y", Integer.valueOf(y));
            d.put("z", Integer.valueOf(z));
            d.put("state", state);
            d.put("instIn", Double.valueOf(instIn));
            d.put("instOut", Double.valueOf(instOut));
            d.put("inAvg", Double.valueOf(inAvg));
            d.put("outAvg", Double.valueOf(outAvg));
            d.put("recipeIn", "64x Iron Dust");
            d.put("recipeOut", "64x Steel Ingot");
            d.put("tags", Arrays.asList("main", "tier-uv"));
            d.put("favorite", Boolean.valueOf(favorite));
            d.put("linkNodeType", nodeType);
            return d;
        }

        @Override
        public Map<String, Object> readQuantumState() {
            Map<String, Object> q = new LinkedHashMap<String, Object>();
            Map<String, Object> ctrl = new LinkedHashMap<String, Object>();
            ctrl.put("id", "0:0:64:0");
            ctrl.put("name", "Core ME Quantum Controller");
            ctrl.put("dim", Integer.valueOf(0));
            ctrl.put("x", Integer.valueOf(0));
            ctrl.put("y", Integer.valueOf(64));
            ctrl.put("z", Integer.valueOf(0));
            ctrl.put("owner", "Steve");
            ctrl.put("online", Boolean.TRUE);
            ctrl.put("status", "ONLINE");
            ctrl.put("channelsUsed", Integer.valueOf(28));
            ctrl.put("channelsMax", Integer.valueOf(32));
            ctrl.put("nodeCount", Integer.valueOf(12));
            ctrl.put("powerUsage", Double.valueOf(128.5D));
            ctrl.put("securityMode", "SECURE");

            Map<String, Object> inc = new LinkedHashMap<String, Object>();
            inc.put("id", "0:40:64:12");
            inc.put("name", "Ore Processing Subnet");
            inc.put("dim", Integer.valueOf(0));
            inc.put("x", Integer.valueOf(40));
            inc.put("y", Integer.valueOf(64));
            inc.put("z", Integer.valueOf(12));
            inc.put("owner", "Steve");
            inc.put("status", "INCORPORATED");
            inc.put("type", "SUBNET");
            inc.put("enabled", Boolean.TRUE);

            q.put("controllers", Collections.singletonList(ctrl));
            q.put("incorporations", Collections.singletonList(inc));
            q.put("controllerCount", Integer.valueOf(1));
            q.put("onlineControllerCount", Integer.valueOf(1));
            q.put("incorporationCount", Integer.valueOf(1));
            q.put("securityCount", Integer.valueOf(2));
            q.put("safetyEnabled", Boolean.valueOf(safetyEnabled));
            return q;
        }

        @Override
        public Map<String, Object> readWirelessNodes(int sampleLimit) {
            Map<String, Object> wn = new LinkedHashMap<String, Object>();
            List<Map<String, Object>> nodes = new ArrayList<Map<String, Object>>();
            Map<String, Object> n1 = new LinkedHashMap<String, Object>();
            n1.put("dim", Integer.valueOf(0));
            n1.put("x", Integer.valueOf(200));
            n1.put("y", Integer.valueOf(120));
            n1.put("z", Integer.valueOf(-40));
            n1.put("type", "UPLINK");
            nodes.add(n1);
            wn.put("totalCount", Integer.valueOf(5));
            wn.put("uplinkCount", Integer.valueOf(3));
            wn.put("downlinkCount", Integer.valueOf(2));
            wn.put("otherCount", Integer.valueOf(0));
            wn.put("sampled", Boolean.TRUE);
            wn.put("nodes", nodes);
            return wn;
        }

        @Override
        public boolean isQuantumSafetyEnabled() {
            return safetyEnabled;
        }

        @Override
        public Map<String, Object> setQuantumSafety(boolean enabled, String actor) {
            boolean prev = safetyEnabled;
            safetyEnabled = enabled;
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("ok", Boolean.TRUE);
            res.put("enabled", Boolean.valueOf(enabled));
            res.put("previousEnabled", Boolean.valueOf(prev));
            res.put("fallback", Boolean.FALSE);
            res.put("method", "command");
            res.put("message", "Executed: /gtswn safety " + (enabled ? "on" : "off"));
            return res;
        }
    }

    private static final class MockContext implements GridDeckContext {
        private static final Logger LOG = LogManager.getLogger(GtswnExtensionTest.class);
        private final File dir;
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final List<AuditRecord> auditRecords = new ArrayList<AuditRecord>();
        String reportedBridgeName;
        String reportedBridgeStatus;
        String reportedBridgeVersion;
        String reportedBridgeDetail;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "gtswn";
        }

        @Override
        public Logger logger() {
            return LOG;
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
            return null;
        }

        @Override
        public TierRegistry tiers() {
            return null;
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
            this.auditRecords.add(new AuditRecord(category, actor, action, target, details));
        }
    }
}
