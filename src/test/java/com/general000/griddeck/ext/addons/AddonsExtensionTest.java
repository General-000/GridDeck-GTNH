package com.general000.griddeck.ext.addons;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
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
import com.general000.griddeck.ext.addons.bridge.MessTechGateway;
import com.general000.griddeck.ext.addons.bridge.OthGateway;
import com.general000.griddeck.ext.addons.bridge.ProgHatchesGateway;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.addons}:
 * <ul>
 *   <li>Combo OR-semantics SPI metadata ({@code matchAnyRequiredMod() == true}, 3 required modids, zero panels);</li>
 *   <li>Dynamic capability advertisement &amp; bridge health reporting ({@code ACTIVE} vs {@code SKIPPED});</li>
 *   <li>Clean fallback when optional addon mods are absent;</li>
 *   <li>Strict guest blocking on {@code ext.addons.messtech.reactor.stop} + audit logging for non-guest stop;</li>
 *   <li>5-second MessTech safety monitor emitting urgent {@code ERROR} alerts via {@code alerts.emit.v1}
 *       with 60-second per-reactor debounce.</li>
 * </ul>
 */
public final class AddonsExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSpiMetadataAndOrSemantics() {
        AddonsExtension ext = new AddonsExtension();
        assertEquals("addons", ext.id());
        assertEquals("进阶拓展安全与诊断（PH / MessTech / OTH）", ext.displayName());
        assertEquals("1.0.0", ext.version());
        assertEquals(3, ext.minCoreApi());
        assertTrue(ext.matchAnyRequiredMod());

        Set<String> req = ext.requiredMods();
        assertEquals(3, req.size());
        assertTrue(req.contains("programmablehatches"));
        assertTrue(req.contains("MessTech"));
        assertTrue(req.contains("123technology"));

        assertTrue(ext.providedPanels().isEmpty());
        assertTrue(ext.optional().contains("alerts.emit.v1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCleanFallbackWhenAllModsAbsent() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("addons-absent"));
        AddonsExtension ext = new AddonsExtension();

        // None of the optional third-party mods are present in unit test classpath
        assertTrue(ext.capabilities().isEmpty());

        ext.onEnable(ctx);

        // All 3 bridges reported as SKIPPED
        assertEquals("SKIPPED", ctx.bridgeHealth.get("programmablehatches").get("status"));
        assertEquals("SKIPPED", ctx.bridgeHealth.get("messtech_reactor").get("status"));
        assertEquals("SKIPPED", ctx.bridgeHealth.get("oth_123tech").get("status"));

        // Safety monitor should NOT be scheduled when MessTech is absent
        assertFalse(ctx.scheduledTasks.containsKey(AddonsExtension.SAFETY_MONITOR_TASK_ID));

        // All 5 RPC handlers registered
        assertNotNull(ctx.handlers.get("overview"));
        assertNotNull(ctx.handlers.get("proghatch"));
        assertNotNull(ctx.handlers.get("messtech.reactors"));
        assertNotNull(ctx.handlers.get("messtech.reactor.stop"));
        assertNotNull(ctx.handlers.get("oth"));

        // Clean fallback payloads
        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, null);
        assertEquals(Boolean.TRUE, ov.get("ok"));
        assertEquals(Boolean.FALSE, ((Map<String, Object>) ov.get("proghatch")).get("available"));
        assertEquals(Boolean.FALSE, ((Map<String, Object>) ov.get("messtech")).get("available"));
        assertEquals(Boolean.FALSE, ((Map<String, Object>) ov.get("oth")).get("available"));

        Map<String, Object> ph = (Map<String, Object>) ctx.handlers.get("proghatch")
            .handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, ph.get("available"));
        assertTrue(((List<?>) ph.get("anchorAlerts")).isEmpty());
        assertTrue(((List<?>) ph.get("hatchDiagnostics")).isEmpty());

        Map<String, Object> mt = (Map<String, Object>) ctx.handlers.get("messtech.reactors")
            .handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, mt.get("available"));
        assertTrue(((List<?>) mt.get("reactors")).isEmpty());

        Map<String, Object> oth = (Map<String, Object>) ctx.handlers.get("oth")
            .handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, oth.get("available"));
        assertTrue(((List<?>) oth.get("entanglementPoints")).isEmpty());
        assertTrue(((List<?>) oth.get("voidNexusMatrices")).isEmpty());

        // Non-guest emergency stop returns clean mod_not_loaded result
        JsonObject coords = coordPayload(0, 10, 64, 20);
        Map<String, Object> stopRes = (Map<String, Object>) ctx.handlers.get("messtech.reactor.stop")
            .handle("s1", "Steve", false, coords);
        assertEquals(Boolean.FALSE, stopRes.get("ok"));
        assertEquals("mod_not_loaded", stopRes.get("code"));

        ext.onDisable();
    }

    @Test
    public void testDynamicCapabilitiesAndPartialModHealth() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("addons-partial"));
        StubProgHatches ph = new StubProgHatches(false, "not_loaded");
        StubMessTech mt = new StubMessTech(true, "3.4");
        StubOth oth = new StubOth(false, "not_loaded");

        AddonsExtension ext = new AddonsExtension(ph, mt, oth, System::currentTimeMillis);
        Set<String> caps = ext.capabilities();
        assertEquals(1, caps.size());
        assertTrue(caps.contains(AddonsExtension.CAP_MESSTECH));
        assertFalse(caps.contains(AddonsExtension.CAP_PROGHATCH));
        assertFalse(caps.contains(AddonsExtension.CAP_OTH));

        ext.onEnable(ctx);

        assertEquals("SKIPPED", ctx.bridgeHealth.get("programmablehatches").get("status"));
        assertEquals("ACTIVE", ctx.bridgeHealth.get("messtech_reactor").get("status"));
        assertEquals("3.4", ctx.bridgeHealth.get("messtech_reactor").get("version"));
        assertEquals("SKIPPED", ctx.bridgeHealth.get("oth_123tech").get("status"));
        assertTrue(ctx.scheduledTasks.containsKey(AddonsExtension.SAFETY_MONITOR_TASK_ID));
        assertEquals(Long.valueOf(5_000L), ctx.scheduledTasks.get(AddonsExtension.SAFETY_MONITOR_TASK_ID));

        ext.onDisable();
        assertTrue(ctx.cancelledTasks.contains(AddonsExtension.SAFETY_MONITOR_TASK_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testGuestBlockedFromEmergencyStopAndOwnerStopAudited() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("addons-stop"));
        ctx.guestSessionIds.add("sid-guest-token");

        StubProgHatches ph = new StubProgHatches(false, "not_loaded");
        StubMessTech mt = new StubMessTech(true, "3.4");
        mt.stopHeat = 91.5D;
        StubOth oth = new StubOth(false, "not_loaded");

        AddonsExtension ext = new AddonsExtension(ph, mt, oth, System::currentTimeMillis);
        ext.onEnable(ctx);

        ExtensionMessageHandler stopHandler = ctx.handlers.get("messtech.reactor.stop");
        JsonObject coords = coordPayload(0, 120, 64, -40);

        // 1. Blocked via SessionQuery.isGuest(sid)
        try {
            stopHandler.handle("sid-guest-token", "Visitor", false, coords);
            fail("Expected SecurityException for guest session token");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        // 2. Blocked via Guest@Owner username
        try {
            stopHandler.handle("sid-2", "Guest@Steve", false, coords);
            fail("Expected SecurityException for Guest@ username");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        // 3. Blocked via empty username when not OP
        try {
            stopHandler.handle("sid-3", "", false, coords);
            fail("Expected SecurityException for empty non-OP username");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        assertEquals(0, mt.stopCalls.get());
        assertTrue(ctx.audits.isEmpty());

        // 4. Missing coordinates -> IllegalArgumentException
        try {
            stopHandler.handle("sid-owner", "Steve", false, new JsonObject());
            fail("Expected IllegalArgumentException for missing coords");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }

        // 5. Out-of-range Y -> IllegalArgumentException
        try {
            stopHandler.handle("sid-owner", "Steve", false, coordPayload(0, 120, 300, -40));
            fail("Expected IllegalArgumentException for invalid Y");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }

        // 6. Authenticated non-guest owner succeeds and records audit
        Map<String, Object> res = (Map<String, Object>) stopHandler.handle("sid-owner", "Steve", false, coords);
        assertEquals(Boolean.TRUE, res.get("ok"));
        assertEquals("stopped", res.get("code"));
        assertEquals(1, mt.stopCalls.get());
        assertEquals("0:120:64:-40", mt.lastStopTarget);

        assertEquals(1, ctx.audits.size());
        Map<String, String> audit = ctx.audits.get(0);
        assertEquals("ext", audit.get("category"));
        assertEquals("Steve", audit.get("actor"));
        assertEquals("messtech.reactor.emergency_stop", audit.get("action"));
        assertEquals("D0(120,64,-40)", audit.get("target"));
        assertTrue(audit.get("details").contains("heat=91.5"));

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSafetyMonitorEmitsUrgentErrorAlertWith60sDebounce() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        MockContext ctx = new MockContext(tmp.newFolder("addons-monitor"));
        ctx.alertsContractAvailable = true;

        StubProgHatches ph = new StubProgHatches(false, "not_loaded");
        StubMessTech mt = new StubMessTech(true, "3.4");
        mt.reactors.add(reactorRow(0, 10, 64, 20, "Overheating Reactor", 84.5D, false, 0.0D, false));
        mt.reactors.add(reactorRow(0, 30, 64, 40, "Meltdown Reactor", 52.0D, true, 14.5D, false));
        mt.reactors.add(reactorRow(0, 50, 64, 60, "Nominal Reactor", 40.0D, false, 0.0D, true));
        StubOth oth = new StubOth(false, "not_loaded");

        AddonsExtension ext = new AddonsExtension(ph, mt, oth, clock::get);
        ext.onEnable(ctx);

        // First cycle: emits 2 urgent ERROR alerts (Overheating + Meltdown, NOT Nominal)
        int c1 = ext.getServiceForTest().runSafetyMonitorCycle();
        assertEquals(2, c1);
        assertEquals(2, ctx.emittedAlerts.size());

        Map<String, Object> a0 = (Map<String, Object>) ctx.emittedAlerts.get(0);
        Map<String, Object> a1 = (Map<String, Object>) ctx.emittedAlerts.get(1);
        assertEquals("ERROR", a0.get("severity"));
        assertEquals("ERROR", a1.get("severity"));
        assertEquals("messtech_reactor_heat", a0.get("metric"));
        assertEquals("messtech_reactor_meltdown", a1.get("metric"));

        // 30s later: still inside 60s debounce window -> 0 new alerts
        clock.addAndGet(30_000L);
        int c2 = ext.getServiceForTest().runSafetyMonitorCycle();
        assertEquals(0, c2);
        assertEquals(2, ctx.emittedAlerts.size());

        // 60s total elapsed: debounce window expired -> emits 2 alerts again
        clock.addAndGet(30_000L);
        int c3 = ext.getServiceForTest().runSafetyMonitorCycle();
        assertEquals(2, c3);
        assertEquals(4, ctx.emittedAlerts.size());

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testOverviewAggregatesAllThreeSubMods() throws Exception {
        MockContext ctx = new MockContext(tmp.newFolder("addons-overview"));
        StubProgHatches ph = new StubProgHatches(true, "0.2.1p9");
        ph.anchorAlertCount = 2;
        ph.warningAnchorCount = 1;
        ph.diagnosticCount = 4;
        ph.issueCount = 2;

        StubMessTech mt = new StubMessTech(true, "3.4");
        mt.reactors.add(reactorRow(0, 10, 64, 10, "Core A", 88.0D, true, 9.0D, false));
        mt.reactors.add(reactorRow(0, 20, 64, 20, "Core B", 35.0D, false, 0.0D, true));

        StubOth oth = new StubOth(true, "2.2.1.4");
        oth.dimensionCount = 2;
        oth.totalBalance = 4200L;
        oth.totalLaunches = 11;
        oth.matrixCount = 1;

        AddonsExtension ext = new AddonsExtension(ph, mt, oth, System::currentTimeMillis);
        Set<String> caps = ext.capabilities();
        assertEquals(3, caps.size());
        assertTrue(caps.contains(AddonsExtension.CAP_PROGHATCH));
        assertTrue(caps.contains(AddonsExtension.CAP_MESSTECH));
        assertTrue(caps.contains(AddonsExtension.CAP_OTH));

        ext.onEnable(ctx);

        Map<String, Object> ov = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", true, null);
        assertEquals(Boolean.TRUE, ov.get("ok"));

        Map<String, Object> phSum = (Map<String, Object>) ov.get("proghatch");
        assertEquals(Integer.valueOf(2), phSum.get("anchorAlertCount"));
        assertEquals(Integer.valueOf(1), phSum.get("warningAnchorCount"));
        assertEquals(Integer.valueOf(4), phSum.get("diagnosticCount"));
        assertEquals(Integer.valueOf(2), phSum.get("issueCount"));

        Map<String, Object> mtSum = (Map<String, Object>) ov.get("messtech");
        assertEquals(Integer.valueOf(2), mtSum.get("reactorCount"));
        assertEquals(Integer.valueOf(1), mtSum.get("criticalCount"));
        assertEquals(Integer.valueOf(1), mtSum.get("meltdownCount"));
        assertEquals(Double.valueOf(88.0D), mtSum.get("maxHeatPercent"));

        Map<String, Object> othSum = (Map<String, Object>) ov.get("oth");
        assertEquals(Integer.valueOf(2), othSum.get("dimensionCount"));
        assertEquals(Long.valueOf(4200L), othSum.get("totalEntanglementBalance"));
        assertEquals(Integer.valueOf(11), othSum.get("totalCreditedLaunches"));
        assertEquals(Integer.valueOf(1), othSum.get("matrixCount"));

        ext.onDisable();
    }

    // ---- Test Helpers & Stubs ----

    private static JsonObject coordPayload(int dim, int x, int y, int z) {
        JsonObject o = new JsonObject();
        o.addProperty("dim", Integer.valueOf(dim));
        o.addProperty("x", Integer.valueOf(x));
        o.addProperty("y", Integer.valueOf(y));
        o.addProperty("z", Integer.valueOf(z));
        return o;
    }

    private static Map<String, Object> reactorRow(int dim, int x, int y, int z, String name,
        double heat, boolean meltdown, double countdownSec, boolean stable) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", "mt_reactor:" + dim + ":" + x + ":" + y + ":" + z);
        m.put("name", name);
        m.put("dim", Integer.valueOf(dim));
        m.put("x", Integer.valueOf(x));
        m.put("y", Integer.valueOf(y));
        m.put("z", Integer.valueOf(z));
        m.put("hottestPageHeatPercent", Double.valueOf(heat));
        m.put("pageHeatPercents", Collections.singletonList(Double.valueOf(heat)));
        m.put("reactorStable", Boolean.valueOf(stable));
        m.put("cyclesToMeltdown", Integer.valueOf(meltdown ? 3 : -1));
        m.put("meltdownCountdownActive", Boolean.valueOf(meltdown));
        m.put("meltdownCountdownSeconds", Double.valueOf(countdownSec));
        m.put("ratedEUPerTick", Long.valueOf(1_000_000L));
        m.put("fluidMode", Boolean.FALSE);
        m.put("missingLockedComponents", Boolean.FALSE);
        m.put("allowedToWork", Boolean.TRUE);
        m.put("critical", Boolean.valueOf(meltdown || heat >= 80.0D));
        return m;
    }

    private static final class StubProgHatches implements ProgHatchesGateway {
        private final boolean loaded;
        private final String version;
        int anchorAlertCount;
        int warningAnchorCount;
        int diagnosticCount;
        int issueCount;

        StubProgHatches(boolean loaded, String version) {
            this.loaded = loaded;
            this.version = version;
        }

        @Override
        public boolean isModLoaded() {
            return loaded;
        }

        @Override
        public String getHealthStatus() {
            return loaded ? "ACTIVE" : "SKIPPED";
        }

        @Override
        public String getDetectedVersion() {
            return version;
        }

        @Override
        public String getHealthDetail() {
            return loaded ? "stub active" : "programmablehatches not loaded";
        }

        @Override
        public Map<String, Object> scan() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.valueOf(loaded));
            m.put("modVersion", version);
            m.put("anchorAlertCount", Integer.valueOf(anchorAlertCount));
            m.put("warningAnchorCount", Integer.valueOf(warningAnchorCount));
            m.put("diagnosticCount", Integer.valueOf(diagnosticCount));
            m.put("issueCount", Integer.valueOf(issueCount));
            m.put("anchorAlerts", Collections.emptyList());
            m.put("hatchDiagnostics", Collections.emptyList());
            return m;
        }
    }

    private static final class StubMessTech implements MessTechGateway {
        private final boolean loaded;
        private final String version;
        final List<Map<String, Object>> reactors = new ArrayList<Map<String, Object>>();
        final AtomicInteger stopCalls = new AtomicInteger();
        String lastStopTarget = "";
        double stopHeat = 85.0D;

        StubMessTech(boolean loaded, String version) {
            this.loaded = loaded;
            this.version = version;
        }

        @Override
        public boolean isModLoaded() {
            return loaded;
        }

        @Override
        public String getHealthStatus() {
            return loaded ? "ACTIVE" : "SKIPPED";
        }

        @Override
        public String getDetectedVersion() {
            return version;
        }

        @Override
        public String getHealthDetail() {
            return loaded ? "stub active" : "MessTech not loaded";
        }

        @Override
        public Map<String, Object> scanReactors() {
            int crit = 0;
            int melt = 0;
            double maxHeat = 0.0D;
            for (int i = 0; i < reactors.size(); i++) {
                Map<String, Object> r = reactors.get(i);
                double h = ((Number) r.get("hottestPageHeatPercent")).doubleValue();
                if (h > maxHeat) maxHeat = h;
                if (Boolean.TRUE.equals(r.get("critical"))) crit++;
                if (Boolean.TRUE.equals(r.get("meltdownCountdownActive"))) melt++;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.valueOf(loaded));
            m.put("modVersion", version);
            m.put("reactorCount", Integer.valueOf(reactors.size()));
            m.put("criticalCount", Integer.valueOf(crit));
            m.put("meltdownCount", Integer.valueOf(melt));
            m.put("maxHeatPercent", Double.valueOf(maxHeat));
            m.put("reactors", new ArrayList<Map<String, Object>>(reactors));
            return m;
        }

        @Override
        public Map<String, Object> emergencyStopReactor(int dim, int x, int y, int z) {
            stopCalls.incrementAndGet();
            lastStopTarget = dim + ":" + x + ":" + y + ":" + z;
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("ok", Boolean.TRUE);
            m.put("code", "stopped");
            m.put("dim", Integer.valueOf(dim));
            m.put("x", Integer.valueOf(x));
            m.put("y", Integer.valueOf(y));
            m.put("z", Integer.valueOf(z));
            m.put("name", "MTReactor");
            m.put("heatPercent", Double.valueOf(stopHeat));
            m.put("allowedToWork", Boolean.FALSE);
            m.put("message", "stopped");
            return m;
        }
    }

    private static final class StubOth implements OthGateway {
        private final boolean loaded;
        private final String version;
        int dimensionCount;
        long totalBalance;
        int totalLaunches;
        int matrixCount;

        StubOth(boolean loaded, String version) {
            this.loaded = loaded;
            this.version = version;
        }

        @Override
        public boolean isModLoaded() {
            return loaded;
        }

        @Override
        public String getHealthStatus() {
            return loaded ? "ACTIVE" : "SKIPPED";
        }

        @Override
        public String getDetectedVersion() {
            return version;
        }

        @Override
        public String getHealthDetail() {
            return loaded ? "stub active" : "123technology not loaded";
        }

        @Override
        public Map<String, Object> scan() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("available", Boolean.valueOf(loaded));
            m.put("modVersion", version);
            m.put("dimensionCount", Integer.valueOf(dimensionCount));
            m.put("totalEntanglementBalance", Long.valueOf(totalBalance));
            m.put("totalCreditedLaunches", Integer.valueOf(totalLaunches));
            m.put("matrixCount", Integer.valueOf(matrixCount));
            m.put("entanglementPoints", Collections.emptyList());
            m.put("voidNexusMatrices", Collections.emptyList());
            return m;
        }
    }

    /** Custom SessionQuery exposing {@code isGuest(String)} for reflective guest detection test. */
    public static final class GuestAwareSessionQuery implements SessionQuery {
        private final List<String> guestSessionIds;

        GuestAwareSessionQuery(List<String> guestSessionIds) {
            this.guestSessionIds = guestSessionIds;
        }

        public boolean isGuest(String sessionId) {
            return sessionId != null && guestSessionIds.contains(sessionId);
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
            return "Steve";
        }

        @Override
        public boolean isOp(String sessionId) {
            return false;
        }

        @Override
        public Collection<String> getSubscribers(String subTopic) {
            return Collections.emptyList();
        }
    }

    private static final class MockContext implements GridDeckContext {
        private final File dir;
        private final Logger log = LogManager.getLogger("test-addons");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, Map<String, String>> bridgeHealth = new LinkedHashMap<String, Map<String, String>>();
        final Map<String, Long> scheduledTasks = new LinkedHashMap<String, Long>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<Map<String, String>> audits = new ArrayList<Map<String, String>>();
        final List<String> guestSessionIds = new ArrayList<String>();
        final List<Object> emittedAlerts = new ArrayList<Object>();
        boolean alertsContractAvailable = false;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "addons";
        }

        @Override
        public Logger logger() {
            return log;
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
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return alertsContractAvailable && "alerts.emit.v1".equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if ("alerts.emit.v1".equals(contractKey)) {
                        emittedAlerts.add(payload);
                        return CompletableFuture.completedFuture(ContractResult.ok(payload));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("not_found", contractKey));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", contractKey);
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override
                public void registerParams(List<ParamDescriptor> descriptors) {}

                @Override
                public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                    return null;
                }

                @Override
                public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier,
            Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> f = new CompletableFuture<T>();
                f.completeExceptionally(e);
                return f;
            }
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {
            scheduledTasks.put(taskId, Long.valueOf(periodMs));
        }

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override
        public SessionQuery sessions() {
            return new GuestAwareSessionQuery(guestSessionIds);
        }

        @Override
        public AssetRegistry assets() {
            return null;
        }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            Map<String, String> m = new LinkedHashMap<String, String>();
            m.put("status", status);
            m.put("version", detectedVersion);
            m.put("detail", detail);
            bridgeHealth.put(bridgeName, m);
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            Map<String, String> m = new LinkedHashMap<String, String>();
            m.put("category", category);
            m.put("actor", actor);
            m.put("action", action);
            m.put("target", target);
            m.put("details", details);
            audits.add(m);
        }
    }
}
