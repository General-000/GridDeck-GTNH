package com.general000.griddeck.ext.gtnl;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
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
import com.general000.griddeck.ext.gtnl.bridge.GtnlBridge;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorRow;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.PauseActionResult;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamHistoryPoint;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamTeamBalance;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarBranchSummary;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarUpgradeEntry;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeFrequencyRow;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeSnapshot;
import com.general000.griddeck.ext.gtnl.service.GtnlTelemetryService;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.gtnl} (GTNotLeisure):
 * <ul>
 *   <li>SPI metadata including {@code requiredMods() == ["sciencenotleisure"]}.</li>
 *   <li>Graceful fallback when GTNL mod classes are absent from classpath.</li>
 *   <li>Global wireless steam L/s rate computation and 60-sample rolling history ring buffer.</li>
 *   <li>Wireless ME health, debounced {@code alerts.emit.v1}, non-guest pause control &amp; audit logging.</li>
 *   <li>Energy Monitor collector and Stellar Iris 5-branch upgrade tree serialization.</li>
 * </ul>
 */
public final class GtnlExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testExtensionSpiMetadata() {
        GtnlExtension ext = new GtnlExtension();
        Assert.assertEquals("gtnl", ext.id());
        Assert.assertEquals("GTNL 拓展监控（无线蒸汽 / 无线 ME / 星辉）", ext.displayName());
        Assert.assertEquals("1.0.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());

        Set<String> reqMods = ext.requiredMods();
        Assert.assertEquals(1, reqMods.size());
        Assert.assertTrue(reqMods.contains("sciencenotleisure"));
        Assert.assertFalse(ext.matchAnyRequiredMod());
        Assert.assertTrue(ext.providedPanels().isEmpty());

        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.gtnl.steam"));
        Assert.assertTrue(caps.contains("ext.gtnl.wireless_me"));
        Assert.assertTrue(caps.contains("ext.gtnl.energy_monitor"));
        Assert.assertTrue(caps.contains("ext.gtnl.stellar"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testGracefulFallbackWhenGtnlClassesAbsent() throws Exception {
        File dir = tmp.newFolder("gtnl-fallback");
        MockContext ctx = new MockContext(dir);

        GtnlExtension ext = new GtnlExtension();
        ext.onEnable(ctx);

        // Bridge health reported cleanly without throwing
        Assert.assertEquals("gtnl", ctx.lastBridgeName);
        Assert.assertEquals("SKIPPED", ctx.lastBridgeStatus);
        Assert.assertNotNull(ctx.lastBridgeDetail);

        // All 5 handlers registered
        Assert.assertTrue(ctx.handlers.containsKey("overview"));
        Assert.assertTrue(ctx.handlers.containsKey("steam"));
        Assert.assertTrue(ctx.handlers.containsKey("wireless_me"));
        Assert.assertTrue(ctx.handlers.containsKey("wireless_me.pause"));
        Assert.assertTrue(ctx.handlers.containsKey("stellar"));

        // Every RPC returns clean degraded response
        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));

        Map<String, Object> steam = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, steam.get("ok"));
        Assert.assertEquals(Boolean.FALSE, steam.get("available"));
        Assert.assertEquals("0", steam.get("totalSteam"));

        Map<String, Object> wme = (Map<String, Object>) ctx.handlers.get("wireless_me")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, wme.get("ok"));
        Assert.assertEquals(Boolean.FALSE, wme.get("available"));
        Assert.assertEquals(Integer.valueOf(4096), wme.get("entranceLimit"));

        JsonObject pauseReq = new JsonObject();
        pauseReq.addProperty("frequency", "freq-1");
        pauseReq.addProperty("paused", true);
        Map<String, Object> pauseRes = (Map<String, Object>) ctx.handlers.get("wireless_me.pause")
            .handle("s1", "Steve", false, pauseReq);
        Assert.assertEquals(Boolean.FALSE, pauseRes.get("ok"));
        Assert.assertEquals("gtnl_unavailable", pauseRes.get("code"));

        Map<String, Object> stellar = (Map<String, Object>) ctx.handlers.get("stellar")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, stellar.get("ok"));
        Assert.assertEquals(Boolean.FALSE, stellar.get("available"));

        ext.onDisable();
        Assert.assertTrue(ctx.cancelledTasks.contains(GtnlExtension.POLL_TASK_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSteamRateComputationAndSixtySampleHistoryRing() throws Exception {
        File dir = tmp.newFolder("gtnl-steam");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        MockGtnlBridge bridge = new MockGtnlBridge();

        String teamUuid = "00000000-0000-0000-0000-000000000042";
        bridge.setSteamTeam(teamUuid, "Steve", "10000000000000");

        GtnlExtension ext = new GtnlExtension(bridge, clockMs::get);
        ext.onEnable(ctx);

        // Sample 1: baseline -> rate 0 L/s
        Map<String, Object> s1 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals("10000000000000", s1.get("primarySteam"));
        Assert.assertEquals(0.0D, ((Number) s1.get("primaryRatePerSec")).doubleValue(), 0.01D);

        // Sample 2: +5000ms, +250,000 L -> +50,000.0 L/s
        clockMs.addAndGet(5_000L);
        bridge.setSteamTeam(teamUuid, "Steve", "10000000250000");
        Map<String, Object> s2 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(50_000.0D, ((Number) s2.get("primaryRatePerSec")).doubleValue(), 0.01D);
        Assert.assertEquals("50000", s2.get("primaryRatePerSecStr"));

        // Sample 3: +5000ms, -100,000 L -> -20,000.0 L/s
        clockMs.addAndGet(5_000L);
        bridge.setSteamTeam(teamUuid, "Steve", "10000000150000");
        Map<String, Object> s3 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(-20_000.0D, ((Number) s3.get("primaryRatePerSec")).doubleValue(), 0.01D);
        Assert.assertEquals("-20000", s3.get("primaryRatePerSecStr"));

        // Push 75 more samples to confirm rolling 60-point ring eviction
        long steamVal = 10_000_000_150_000L;
        for (int i = 0; i < 75; i++) {
            clockMs.addAndGet(5_000L);
            steamVal += 5_000L;
            bridge.setSteamTeam(teamUuid, "Steve", String.valueOf(steamVal));
            ctx.handlers.get("steam").handle("s1", "Steve", false, new JsonObject());
        }

        Map<String, Object> sFinal = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        List<SteamHistoryPoint> hist = (List<SteamHistoryPoint>) sFinal.get("history");
        Assert.assertEquals(GtnlTelemetryService.STEAM_HISTORY_CAPACITY, hist.size());
        Assert.assertEquals(clockMs.get(), hist.get(hist.size() - 1).ts);
        Assert.assertTrue("Oldest sample must be evicted", hist.get(0).ts > 1_700_000_010_000L);
        Assert.assertEquals(1_000.0D, hist.get(hist.size() - 1).ratePerSec, 0.01D);

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testWirelessMeAlertsPauseControlGuestGuardAndStellarOverview() throws Exception {
        File dir = tmp.newFolder("gtnl-full");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.alertsContractAvailable = true;
        MockGtnlBridge bridge = new MockGtnlBridge();

        bridge.setSteamTeam("00000000-0000-0000-0000-000000000001", "Alice", "999999999");

        WirelessMeFrequencyRow f1 = new WirelessMeFrequencyRow();
        f1.freq = "freq-alpha";
        f1.groupName = "AliceTeam";
        f1.clusterTitle = "Main AE Backbone";
        f1.entrances = 42;
        f1.nodes = 40;
        f1.devices = 180;
        f1.online = 38;
        f1.missing = 2;
        f1.stable = false;
        f1.paused = false;
        bridge.wirelessMe.frequencies.add(f1);
        bridge.wirelessMe.totalEntrances = 42;
        bridge.wirelessMe.totalFrequencies = 1;
        bridge.wirelessMe.totalOnline = 38;
        bridge.wirelessMe.totalMissing = 2;

        EnergyMonitorRow er = new EnergyMonitorRow();
        er.name = "Eye of Harmony Wireless";
        er.mode = "wireless";
        er.eut = 8_500_000L;
        er.eutStr = "8500000";
        er.active = true;
        bridge.energyMonitor.rows.add(er);
        bridge.energyMonitor.wiredStored = "50000000";
        bridge.energyMonitor.wiredCapacity = "100000000";
        bridge.energyMonitor.wirelessStored = "90000000000000";
        bridge.energyMonitor.totalWirelessEut = 8_500_000L;
        bridge.energyMonitor.totalWirelessEutStr = "8500000";

        bridge.stellar.spendablePoints = 45L;
        bridge.stellar.lifetimePoints = 180L;
        bridge.stellar.tier = 4;
        bridge.stellar.unlockedCount = 2;
        bridge.stellar.totalUpgrades = 87;
        bridge.stellar.upgrades.add(new StellarUpgradeEntry("power_1", "Stellar Power I", 3, 5, "energy"));
        bridge.stellar.upgrades.add(new StellarUpgradeEntry("speed_1", "Parallel Boost I", 2, 5, "parallel"));
        StellarBranchSummary b1 = new StellarBranchSummary("energy");
        b1.unlockedCount = 1;
        b1.totalCount = 1;
        b1.totalLevels = 3;
        bridge.stellar.branches.add(b1);

        GtnlExtension ext = new GtnlExtension(bridge, clockMs::get);
        ext.onEnable(ctx);
        Assert.assertEquals("ACTIVE", ctx.lastBridgeStatus);

        // First wireless_me query emits alert once
        Map<String, Object> wme1 = (Map<String, Object>) ctx.handlers.get("wireless_me")
            .handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(42), wme1.get("totalEntrances"));
        Assert.assertEquals(Integer.valueOf(2), wme1.get("totalMissing"));
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        // Second call within cooldown is debounced
        clockMs.addAndGet(60_000L);
        ctx.handlers.get("wireless_me").handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(1, ctx.emittedAlerts.size());

        // After cooldown expires, alert may emit again
        clockMs.addAndGet(GtnlTelemetryService.MISSING_ALERT_COOLDOWN_MS + 1_000L);
        ctx.handlers.get("wireless_me").handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(2, ctx.emittedAlerts.size());

        // Guest actor is blocked from pausing wireless ME cluster
        JsonObject pausePayload = new JsonObject();
        pausePayload.addProperty("frequency", "freq-alpha");
        pausePayload.addProperty("paused", true);
        boolean guestBlocked = false;
        try {
            ctx.handlers.get("wireless_me.pause").handle("s2", "Guest@Alice", false, pausePayload);
        } catch (SecurityException se) {
            guestBlocked = true;
        }
        Assert.assertTrue("Guest must be blocked from wireless_me.pause", guestBlocked);
        Assert.assertFalse(f1.paused);

        // Non-guest pauses cluster & audit event is recorded
        Map<String, Object> pausedRes = (Map<String, Object>) ctx.handlers.get("wireless_me.pause")
            .handle("s1", "Alice", false, pausePayload);
        Assert.assertEquals(Boolean.TRUE, pausedRes.get("ok"));
        Assert.assertEquals(Boolean.TRUE, pausedRes.get("paused"));
        Assert.assertTrue(f1.paused);
        Assert.assertEquals(1, ctx.auditLog.size());
        Assert.assertEquals("ext|Alice|gtnl.wireless_me.pause|freq-alpha|paused=true", ctx.auditLog.get(0));

        // Unified overview + dedicated stellar RPC
        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("available"));
        Map<String, Object> emMap = (Map<String, Object>) overview.get("energyMonitor");
        Assert.assertEquals("90000000000000", emMap.get("wirelessStored"));
        Assert.assertEquals(Long.valueOf(8_500_000L), emMap.get("totalWirelessEut"));

        Map<String, Object> stellar = (Map<String, Object>) ctx.handlers.get("stellar")
            .handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(Long.valueOf(45L), stellar.get("spendablePoints"));
        Assert.assertEquals(Long.valueOf(180L), stellar.get("lifetimePoints"));
        Assert.assertEquals(Integer.valueOf(4), stellar.get("tier"));
        Assert.assertEquals(Integer.valueOf(2), stellar.get("unlockedCount"));
        Assert.assertEquals(Integer.valueOf(87), stellar.get("totalUpgrades"));

        ext.onDisable();
    }

    private static final class MockGtnlBridge implements GtnlBridge {

        final SteamSnapshot steam = new SteamSnapshot();
        final WirelessMeSnapshot wirelessMe = new WirelessMeSnapshot();
        final EnergyMonitorSnapshot energyMonitor = new EnergyMonitorSnapshot();
        final StellarSnapshot stellar = new StellarSnapshot();

        MockGtnlBridge() {
            steam.available = true;
            wirelessMe.available = true;
            energyMonitor.available = true;
            stellar.available = true;
        }

        void setSteamTeam(String uuid, String name, String amount) {
            steam.teams.clear();
            steam.teams.add(new SteamTeamBalance(uuid, name, amount));
            steam.primaryTeamId = uuid;
            steam.primaryTeamName = name;
            steam.primarySteam = amount;
            steam.totalSteam = amount;
        }

        @Override public boolean isSteamAvailable() { return true; }
        @Override public boolean isWirelessMeAvailable() { return true; }
        @Override public boolean isEnergyMonitorAvailable() { return true; }
        @Override public boolean isStellarAvailable() { return true; }
        @Override public String getHealthStatus() { return "ACTIVE"; }
        @Override public String getDetectedVersion() { return "0.2.7"; }
        @Override public String getHealthDetail() { return "mock-active"; }

        @Override
        public SteamSnapshot readSteamBalances(String requestedOwner) {
            SteamSnapshot copy = new SteamSnapshot();
            copy.available = steam.available;
            copy.primaryTeamId = steam.primaryTeamId;
            copy.primaryTeamName = steam.primaryTeamName;
            copy.primarySteam = steam.primarySteam;
            copy.totalSteam = steam.totalSteam;
            for (SteamTeamBalance b : steam.teams) {
                copy.teams.add(new SteamTeamBalance(b.teamId, b.teamName, b.steam));
            }
            return copy;
        }

        @Override
        public WirelessMeSnapshot readWirelessMe() {
            return wirelessMe;
        }

        @Override
        public PauseActionResult setWirelessMePaused(String frequency, boolean paused) {
            for (WirelessMeFrequencyRow r : wirelessMe.frequencies) {
                if (frequency.equals(r.freq)) {
                    r.paused = paused;
                    return PauseActionResult.ok(frequency, paused, paused ? "paused" : "resumed");
                }
            }
            return PauseActionResult.error("cluster_not_found", frequency, paused, "missing");
        }

        @Override
        public EnergyMonitorSnapshot readEnergyMonitor(String requestedOwner) {
            return energyMonitor;
        }

        @Override
        public StellarSnapshot readStellar(String requestedOwner) {
            return stellar;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("GtnlTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<String> auditLog = new ArrayList<String>();
        final List<Object> emittedAlerts = new ArrayList<Object>();
        boolean alertsContractAvailable = false;
        String lastBridgeName;
        String lastBridgeStatus;
        String lastBridgeVersion;
        String lastBridgeDetail;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "gtnl"; }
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
                    return alertsContractAvailable && "alerts.emit.v1".equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (alertsContractAvailable && "alerts.emit.v1".equals(contractKey)) {
                        emittedAlerts.add(payload);
                        return CompletableFuture.completedFuture(ContractResult.ok(payload));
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

        @Override
        public void cancelTask(String taskId) {
            cancelledTasks.add(taskId);
        }

        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return null; }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            this.lastBridgeName = bridgeName;
            this.lastBridgeStatus = status;
            this.lastBridgeVersion = detectedVersion;
            this.lastBridgeDetail = detail;
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            auditLog.add(category + "|" + actor + "|" + action + "|" + target + "|" + details);
        }
    }
}
