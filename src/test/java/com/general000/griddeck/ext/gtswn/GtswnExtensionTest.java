package com.general000.griddeck.ext.gtswn;

import java.io.File;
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
 * Unit tests for {@code ext.gtswn}:
 * <ul>
 *   <li>SPI metadata (v2.6.0), explicit {@link AccessMode} registrations, {@code requiredMods()}.</li>
 *   <li>Fallback mode lifecycle with null server ({@code setQuantumSafety} returns {@code ok=false}).</li>
 *   <li>Strict multiplayer read isolation across OWNER, GUEST (via {@link SessionQuery}), and OP.</li>
 *   <li>Main-thread failure returns explicit {@code degraded=true, ok=false} without calling bridge on Netty.</li>
 *   <li>DIT sorting, filtering, and OP-only safety toggle with denied-attempt auditing.</li>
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
        Assert.assertEquals("2.6.0", ext.version());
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

        GtswnExtension ext = new GtswnExtension();
        ext.onEnable(ctx);

        Assert.assertEquals("gtswn", ctx.reportedBridgeName);
        Assert.assertEquals("FALLBACK", ctx.reportedBridgeStatus);

        // Explicit AccessMode check
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("overview"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("devices"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("quantum"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("safety"));
        Assert.assertEquals(AccessMode.ADMIN_OP, ctx.handlerModes.get("safety.set"));

        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("degraded"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));

        Map<String, Object> devices = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, devices.get("ok"));
        Assert.assertEquals(Integer.valueOf(0), devices.get("total"));

        Map<String, Object> quantum = (Map<String, Object>) ctx.handlers.get("quantum")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, quantum.get("ok"));

        // When MinecraftServer is null, safety.set MUST report ok=false (no fake success)
        JsonObject togglePayload = new JsonObject();
        togglePayload.addProperty("enabled", false);
        Map<String, Object> toggleRes = (Map<String, Object>) ctx.handlers.get("safety.set")
            .handle("s1", "AdminOP", true, togglePayload);
        Assert.assertEquals(Boolean.FALSE, toggleRes.get("ok"));
        Assert.assertEquals("unavailable", toggleRes.get("method"));
        Assert.assertEquals(1, ctx.auditRecords.size());
        Assert.assertEquals("ext|AdminOP|gtswn.safety|off", ctx.auditRecords.get(0).prefix());

        ext.onDisable();
        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictIsolationSortingAndOpGuards() throws Exception {
        File dir = tmp.newFolder("gtswn-mock");
        MockContext ctx = new MockContext(dir);
        ctx.sessionQuery.addGuest("s-guest-steve", "Steve");
        MockGtswnBridge bridge = new MockGtswnBridge();

        GtswnExtension ext = new GtswnExtension(bridge);
        ext.onEnable(ctx);

        // 1. Non-OP Steve attempting to spoof owner="Bob" & uuid is strictly forced to Steve
        JsonObject spoof = new JsonObject();
        spoof.addProperty("owner", "Bob");
        spoof.addProperty("uuid", "00000000-0000-0000-0000-000000000002");
        Map<String, Object> steveOv = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, spoof);
        Assert.assertEquals("Steve", bridge.lastRequestedOwner);
        Assert.assertNull(bridge.lastRequestedUuid);
        Map<String, Object> steveCounts = (Map<String, Object>) steveOv.get("counts");
        // Steve owns 3 devices; Bob's device and unowned device are excluded
        Assert.assertEquals(Integer.valueOf(3), steveCounts.get("devices"));
        Assert.assertEquals(Integer.valueOf(1), steveCounts.get("quantumControllers"));
        Assert.assertEquals(Integer.valueOf(1), steveCounts.get("quantumIncorporations"));
        Assert.assertEquals(Integer.valueOf(1), steveCounts.get("wirelessNodes"));
        Assert.assertEquals(Integer.valueOf(1), steveCounts.get("profiles"));

        // 2. GUEST token for Steve sees Steve's data, NOT Bob's
        Map<String, Object> guestDevs = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s-guest-steve", "viewer-token", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(3), guestDevs.get("total"));

        // 3. OP sees all 5 devices (3 Steve + 1 Bob + 1 unowned) and both controllers
        Map<String, Object> opDevs = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s-op", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Integer.valueOf(5), opDevs.get("total"));
        Map<String, Object> opQuantum = (Map<String, Object>) ctx.handlers.get("quantum")
            .handle("s-op", "AdminOP", true, new JsonObject());
        Assert.assertEquals(Integer.valueOf(2), opQuantum.get("controllerCount"));

        // 4. Steve's devices sorted by |inAvg| + |outAvg| descending
        Map<String, Object> devAll = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, new JsonObject());
        List<Map<String, Object>> devList = (List<Map<String, Object>>) devAll.get("devices");
        Assert.assertEquals(3, devList.size());
        Assert.assertEquals("Dyson Swarm", devList.get(0).get("name"));
        Assert.assertEquals("Mega EBF", devList.get(1).get("name"));
        Assert.assertEquals("Chemical Reactor", devList.get(2).get("name"));

        // 5. Filtering
        JsonObject devFilter = new JsonObject();
        devFilter.addProperty("query", "ebf");
        devFilter.addProperty("stateFilter", "running");
        devFilter.addProperty("limit", 10);
        Map<String, Object> devFiltered = (Map<String, Object>) ctx.handlers.get("devices")
            .handle("s1", "Steve", false, devFilter);
        Assert.assertEquals(Integer.valueOf(1), devFiltered.get("filtered"));

        // 6. Non-OP forbidden on safety.set + audit recorded
        JsonObject disablePayload = new JsonObject();
        disablePayload.addProperty("enabled", false);
        try {
            ctx.handlers.get("safety.set").handle("s2", "NormalPlayer", false, disablePayload);
            Assert.fail("Expected SecurityException for non-OP caller");
        } catch (SecurityException expected) {
            Assert.assertTrue(expected.getMessage().contains("OP"));
        }
        Assert.assertEquals(1, ctx.auditRecords.size());
        Assert.assertEquals("ext|NormalPlayer|gtswn.safety.denied|off", ctx.auditRecords.get(0).prefix());

        // 7. GUEST forbidden via real SessionQuery.isGuest(sid) even if username is NOT "guest"
        try {
            ctx.handlers.get("safety.set").handle("s-guest-steve", "NotNamedGuest", true, disablePayload);
            Assert.fail("Expected SecurityException for guest session");
        } catch (SecurityException expected) {
            Assert.assertTrue(expected.getMessage().contains("Guest"));
        }

        // 8. OP succeeds & writes audit log
        Map<String, Object> setRes = (Map<String, Object>) ctx.handlers.get("safety.set")
            .handle("s-op", "AdminOP", true, disablePayload);
        Assert.assertEquals(Boolean.TRUE, setRes.get("ok"));
        Assert.assertEquals(Boolean.FALSE, setRes.get("enabled"));
        Assert.assertFalse(bridge.safetyEnabled);

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testMainThreadFailureDoesNotTouchBridgeOnCallerThread() throws Exception {
        File dir = tmp.newFolder("gtswn-degraded");
        MockContext ctx = new MockContext(dir);
        ctx.failMainThread = true;
        MockGtswnBridge bridge = new MockGtswnBridge();

        GtswnExtension ext = new GtswnExtension(bridge);
        ext.onEnable(ctx);

        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.FALSE, ov.get("ok"));
        Assert.assertEquals(Boolean.TRUE, ov.get("degraded"));
        Assert.assertNotNull(ov.get("error"));
        Assert.assertEquals("Must never call isQuantumSafetyEnabled on Netty fallback",
            0, bridge.safetyReadCalls.get());

        Map<String, Object> safety = (Map<String, Object>) ctx.handlers.get("safety")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.FALSE, safety.get("ok"));
        Assert.assertEquals(Boolean.TRUE, safety.get("degraded"));
        Assert.assertEquals(0, bridge.safetyReadCalls.get());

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

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();

        void addGuest(String sid, String owner) {
            guestOwners.put(sid, owner);
        }

        @Override
        public int activeSessionCount() {
            return 1;
        }

        @Override
        public boolean isSessionConnected(String sessionId) {
            return true;
        }

        @Override
        public String getUsername(String sessionId) {
            return "";
        }

        @Override
        public boolean isOp(String sessionId) {
            return false;
        }

        @Override
        public boolean isGuest(String sessionId) {
            return guestOwners.containsKey(sessionId);
        }

        @Override
        public String getRole(String sessionId) {
            return isGuest(sessionId) ? "GUEST" : "OWNER";
        }

        @Override
        public String getGuestOwner(String sessionId) {
            String v = guestOwners.get(sessionId);
            return v != null ? v : "";
        }

        @Override
        public Collection<String> getSubscribers(String subTopic) {
            return Collections.emptyList();
        }
    }

    private static final class MockGtswnBridge implements GtswnBridge {
        boolean safetyEnabled = true;
        final AtomicInteger safetyReadCalls = new AtomicInteger(0);
        String lastRequestedOwner;
        String lastRequestedUuid;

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

            this.lastRequestedOwner = requestedOwner;
            this.lastRequestedUuid = requestedUuid;

            String owner = (requestedOwner != null && !requestedOwner.isEmpty()) ? requestedOwner : "Steve";
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.TRUE);
            m.put("online", Boolean.TRUE);
            m.put("networkUuid", "00000000-0000-0000-0000-000000000001");
            m.put("owner", owner);
            m.put("euStored", "987654321000000000000");
            m.put("eut", Double.valueOf(524288.0D));
            m.put("eutStr", "524288");
            m.put("avgEut", Double.valueOf(480000.0D));
            m.put("avgEutStr", "480000");
            m.put("history", Collections.emptyList());

            List<Map<String, Object>> profiles = new ArrayList<Map<String, Object>>();
            Map<String, Object> pSteve = new LinkedHashMap<String, Object>();
            pSteve.put("id", "p1");
            pSteve.put("name", "Steve Main");
            pSteve.put("owner", "Steve");
            profiles.add(pSteve);
            Map<String, Object> pBob = new LinkedHashMap<String, Object>();
            pBob.put("id", "p2");
            pBob.put("name", "Bob Main");
            pBob.put("owner", "Bob");
            profiles.add(pBob);
            m.put("profiles", profiles);
            return m;
        }

        @Override
        public List<Map<String, Object>> readDeviceLedger(int maxScan) {
            List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
            list.add(device("Chemical Reactor", "Steve", 1101, 0, 10, 64, 10, "IDLE", 0, 0, 0, 128, false, "DOWNLINK"));
            list.add(device("Dyson Swarm", "Steve", 14001, 0, 200, 120, -40, "RUNNING", 1000000, 0, 2000000, 0, true, "UPLINK"));
            list.add(device("Mega EBF", "Steve", 12730, 0, 50, 70, 20, "RUNNING", 0, 32768, 0, 65536, false, "DOWNLINK"));
            list.add(device("Bob Secret Crusher", "Bob", 12731, 0, 99, 70, 99, "RUNNING", 0, 10000, 0, 500000, false, "DOWNLINK"));
            list.add(device("Unowned Admin Gen", "", 12732, 0, 0, 70, 0, "RUNNING", 500, 0, 500, 0, false, "UPLINK"));
            return list;
        }

        private Map<String, Object> device(
            String name, String owner, int mteId, int dim, int x, int y, int z,
            String state, double instIn, double instOut, double inAvg, double outAvg,
            boolean favorite, String nodeType) {

            Map<String, Object> d = new LinkedHashMap<String, Object>();
            d.put("name", name);
            d.put("owner", owner);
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
            Map<String, Object> ctrlSteve = new LinkedHashMap<String, Object>();
            ctrlSteve.put("id", "0:0:64:0");
            ctrlSteve.put("name", "Steve Quantum");
            ctrlSteve.put("owner", "Steve");
            ctrlSteve.put("online", Boolean.TRUE);

            Map<String, Object> ctrlBob = new LinkedHashMap<String, Object>();
            ctrlBob.put("id", "0:99:64:99");
            ctrlBob.put("name", "Bob Quantum");
            ctrlBob.put("owner", "Bob");
            ctrlBob.put("online", Boolean.TRUE);

            Map<String, Object> incSteve = new LinkedHashMap<String, Object>();
            incSteve.put("id", "0:40:64:12");
            incSteve.put("name", "Steve Subnet");
            incSteve.put("owner", "Steve");

            q.put("controllers", Arrays.asList(ctrlSteve, ctrlBob));
            q.put("incorporations", Collections.singletonList(incSteve));
            q.put("controllerCount", Integer.valueOf(2));
            q.put("onlineControllerCount", Integer.valueOf(2));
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
            n1.put("owner", "Steve");
            n1.put("type", "UPLINK");
            nodes.add(n1);
            Map<String, Object> n2 = new LinkedHashMap<String, Object>();
            n2.put("dim", Integer.valueOf(0));
            n2.put("x", Integer.valueOf(99));
            n2.put("y", Integer.valueOf(64));
            n2.put("z", Integer.valueOf(99));
            n2.put("owner", "Bob");
            n2.put("type", "DOWNLINK");
            nodes.add(n2);
            wn.put("totalCount", Integer.valueOf(2));
            wn.put("uplinkCount", Integer.valueOf(1));
            wn.put("downlinkCount", Integer.valueOf(1));
            wn.put("otherCount", Integer.valueOf(0));
            wn.put("sampled", Boolean.FALSE);
            wn.put("nodes", nodes);
            return wn;
        }

        @Override
        public boolean isQuantumSafetyEnabled() {
            safetyReadCalls.incrementAndGet();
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
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final List<AuditRecord> auditRecords = new ArrayList<AuditRecord>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();
        boolean failMainThread = false;
        String reportedBridgeName;
        String reportedBridgeStatus;
        String reportedBridgeVersion;
        String reportedBridgeDetail;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 4;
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
            if (failMainThread) {
                f.completeExceptionally(new RuntimeException("server tick overloaded"));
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
            return sessionQuery;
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
