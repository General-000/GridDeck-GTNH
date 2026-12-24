package com.general000.griddeck.ext.gtnl;

import java.io.File;
import java.math.BigInteger;
import java.util.ArrayList;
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
import java.util.concurrent.atomic.AtomicLong;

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
import com.general000.griddeck.ext.gtnl.bridge.GtnlBridge;
import com.general000.griddeck.ext.gtnl.bridge.GtnlReflectBridge;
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
 * Pure-Java unit tests for {@code ext.gtnl} (GTNotLeisure).
 */
public final class GtnlExtensionTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testExtensionSpiMetadata() {
        GtnlExtension ext = new GtnlExtension();
        Assert.assertEquals("gtnl", ext.id());
        Assert.assertEquals("GTNL 拓展监控（无线蒸汽 / 无线 ME / 星辉）", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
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
    public void testLargeDoubleToBigIntegerDoesNotTruncateToLongMax() {
        BigInteger converted = GtnlReflectBridge.toBigInteger(Double.valueOf(1.0e24D));
        Assert.assertTrue("1e24 must exceed Long.MAX_VALUE",
            converted.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0);
        Assert.assertTrue(converted.compareTo(new BigInteger("999000000000000000000000")) > 0);
        Assert.assertEquals(BigInteger.ZERO, GtnlReflectBridge.toBigInteger(Double.valueOf(Double.NaN)));
        Assert.assertEquals(BigInteger.ZERO, GtnlReflectBridge.toBigInteger(Double.valueOf(Double.POSITIVE_INFINITY)));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testGracefulFallbackWhenGtnlClassesAbsent() throws Exception {
        File dir = tmp.newFolder("gtnl-fallback");
        MockContext ctx = new MockContext(dir);

        GtnlExtension ext = new GtnlExtension();
        ext.onEnable(ctx);

        Assert.assertEquals("gtnl", ctx.lastBridgeName);
        Assert.assertEquals("SKIPPED", ctx.lastBridgeStatus);

        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("overview"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("steam"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("wireless_me"));
        Assert.assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("wireless_me.pause"));
        Assert.assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("stellar"));

        Map<String, Object> overview = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(Boolean.TRUE, overview.get("ok"));
        Assert.assertEquals(Boolean.FALSE, overview.get("available"));

        JsonObject pauseReq = new JsonObject();
        pauseReq.addProperty("frequency", "freq-1");
        pauseReq.addProperty("paused", true);
        Map<String, Object> pauseRes = (Map<String, Object>) ctx.handlers.get("wireless_me.pause")
            .handle("s1", "Steve", false, pauseReq);
        Assert.assertEquals(Boolean.FALSE, pauseRes.get("ok"));
        Assert.assertEquals("gtnl_unavailable", pauseRes.get("code"));
        Assert.assertEquals("Failed pause must still be audited", 1, ctx.auditLog.size());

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

        Map<String, Object> s1 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals("10000000000000", s1.get("primarySteam"));
        Assert.assertEquals(0.0D, ((Number) s1.get("primaryRatePerSec")).doubleValue(), 0.01D);

        clockMs.addAndGet(5_000L);
        bridge.setSteamTeam(teamUuid, "Steve", "10000000250000");
        Map<String, Object> s2 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(50_000.0D, ((Number) s2.get("primaryRatePerSec")).doubleValue(), 0.01D);
        Assert.assertEquals("50000", s2.get("primaryRatePerSecStr"));

        clockMs.addAndGet(5_000L);
        bridge.setSteamTeam(teamUuid, "Steve", "10000000150000");
        Map<String, Object> s3 = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s1", "Steve", false, new JsonObject());
        Assert.assertEquals(-20_000.0D, ((Number) s3.get("primaryRatePerSec")).doubleValue(), 0.01D);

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
        Assert.assertEquals(1_000.0D, hist.get(hist.size() - 1).ratePerSec, 0.01D);

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictIsolationBatchingCachingAndPauseOwnership() throws Exception {
        File dir = tmp.newFolder("gtnl-isolation");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.alertsContractAvailable = true;
        ctx.sessionQuery.addGuest("s-guest-alice", "Alice");
        MockGtnlBridge bridge = new MockGtnlBridge();

        bridge.steam.teams.add(new SteamTeamBalance("00000000-0000-0000-0000-000000000001", "Alice", "999999999"));
        bridge.steam.teams.add(new SteamTeamBalance("00000000-0000-0000-0000-000000000002", "Bob", "111111111"));
        bridge.steam.primaryTeamId = "00000000-0000-0000-0000-000000000001";
        bridge.steam.primaryTeamName = "Alice";
        bridge.steam.primarySteam = "999999999";
        bridge.steam.totalSteam = "1111111110";

        WirelessMeFrequencyRow fAlice = new WirelessMeFrequencyRow();
        fAlice.freq = "freq-alice";
        fAlice.owner = "Alice";
        fAlice.groupName = "Alice";
        fAlice.clusterTitle = "Alice Backbone";
        fAlice.entrances = 42;
        fAlice.online = 40;
        fAlice.missing = 2;
        bridge.wirelessMe.frequencies.add(fAlice);

        WirelessMeFrequencyRow fBob = new WirelessMeFrequencyRow();
        fBob.freq = "freq-bob";
        fBob.owner = "Bob";
        fBob.groupName = "Bob";
        fBob.clusterTitle = "Bob Backbone";
        fBob.entrances = 10;
        fBob.online = 10;
        fBob.missing = 0;
        bridge.wirelessMe.frequencies.add(fBob);

        bridge.wirelessMe.totalEntrances = 52;
        bridge.wirelessMe.totalFrequencies = 2;
        bridge.wirelessMe.totalOnline = 50;
        bridge.wirelessMe.totalMissing = 2;

        EnergyMonitorRow er = new EnergyMonitorRow();
        er.name = "Eye of Harmony Wireless";
        er.mode = "wireless";
        er.eut = 8_500_000L;
        er.eutStr = "8500000";
        er.active = true;
        bridge.energyMonitor.owner = "Alice";
        bridge.energyMonitor.rows.add(er);
        bridge.energyMonitor.wirelessStored = "90000000000000";
        bridge.energyMonitor.totalWirelessEut = 8_500_000L;

        bridge.stellar.teamName = "Alice";
        bridge.stellar.spendablePoints = 45L;
        bridge.stellar.lifetimePoints = 180L;
        bridge.stellar.tier = 4;
        bridge.stellar.unlockedCount = 2;
        bridge.stellar.totalUpgrades = 87;
        bridge.stellar.upgrades.add(new StellarUpgradeEntry("power_1", "Stellar Power I", 3, 5, "energy"));
        StellarBranchSummary b1 = new StellarBranchSummary("energy");
        b1.unlockedCount = 1;
        b1.totalCount = 1;
        b1.totalLevels = 3;
        bridge.stellar.branches.add(b1);

        GtnlExtension ext = new GtnlExtension(bridge, clockMs::get);
        ext.onEnable(ctx);

        // 1. Batched single runOnMainThread call + 3s TTL cache on overview
        int beforeCalls = ctx.mainThreadCalls.get();
        Map<String, Object> ov1 = (Map<String, Object>) ctx.handlers.get("overview")
            .handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals("getOverview must execute in a SINGLE runOnMainThread call",
            beforeCalls + 1, ctx.mainThreadCalls.get());
        Assert.assertEquals(Boolean.TRUE, ov1.get("available"));

        // Second overview within 3s hits TTL cache (zero additional main-thread calls)
        clockMs.addAndGet(1_000L);
        ctx.handlers.get("overview").handle("s1", "Alice", false, new JsonObject());
        Assert.assertEquals(beforeCalls + 1, ctx.mainThreadCalls.get());

        // 2. Bob attempting to read Alice's steam/wireless_me/stellar by spoofing owner/teamId gets ONLY Bob's data
        JsonObject spoof = new JsonObject();
        spoof.addProperty("owner", "Alice");
        spoof.addProperty("teamId", "00000000-0000-0000-0000-000000000001");
        Map<String, Object> bobSteam = (Map<String, Object>) ctx.handlers.get("steam")
            .handle("s-bob", "Bob", false, spoof);
        Assert.assertEquals("111111111", bobSteam.get("totalSteam"));
        Assert.assertEquals("Bob", bobSteam.get("primaryTeamName"));

        Map<String, Object> bobWme = (Map<String, Object>) ctx.handlers.get("wireless_me")
            .handle("s-bob", "Bob", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(1), bobWme.get("totalFrequencies"));
        Assert.assertEquals(Integer.valueOf(10), bobWme.get("totalEntrances"));

        Map<String, Object> bobStellar = (Map<String, Object>) ctx.handlers.get("stellar")
            .handle("s-bob", "Bob", false, spoof);
        Assert.assertEquals(Long.valueOf(0L), bobStellar.get("spendablePoints"));

        // 3. GUEST token for Alice sees Alice's wireless_me, NOT Bob's, and is blocked from pausing via SessionQuery
        Map<String, Object> guestWme = (Map<String, Object>) ctx.handlers.get("wireless_me")
            .handle("s-guest-alice", "viewer-user", false, new JsonObject());
        Assert.assertEquals(Integer.valueOf(1), guestWme.get("totalFrequencies"));
        Assert.assertEquals(Integer.valueOf(42), guestWme.get("totalEntrances"));

        JsonObject pauseAlice = new JsonObject();
        pauseAlice.addProperty("frequency", "freq-alice");
        pauseAlice.addProperty("paused", true);
        try {
            ctx.handlers.get("wireless_me.pause").handle("s-guest-alice", "viewer-user", false, pauseAlice);
            Assert.fail("Guest session must be blocked");
        } catch (SecurityException expected) {}

        // 4. Bob is blocked from pausing Alice's frequency (strict owner check + audit denied!)
        try {
            ctx.handlers.get("wireless_me.pause").handle("s-bob", "Bob", false, pauseAlice);
            Assert.fail("Bob must not pause Alice's wireless ME frequency");
        } catch (SecurityException expected) {}
        Assert.assertFalse(fAlice.paused);
        Assert.assertTrue(ctx.auditLog.size() >= 2);

        // 5. Alice can pause her own frequency
        Map<String, Object> okPause = (Map<String, Object>) ctx.handlers.get("wireless_me.pause")
            .handle("s1", "Alice", false, pauseAlice);
        Assert.assertEquals(Boolean.TRUE, okPause.get("ok"));
        Assert.assertTrue(fAlice.paused);

        // 6. OP can pause anyone's frequency
        JsonObject unpauseAlice = new JsonObject();
        unpauseAlice.addProperty("frequency", "freq-alice");
        unpauseAlice.addProperty("paused", false);
        Map<String, Object> opRes = (Map<String, Object>) ctx.handlers.get("wireless_me.pause")
            .handle("s-op", "AdminOP", true, unpauseAlice);
        Assert.assertEquals(Boolean.TRUE, opRes.get("ok"));
        Assert.assertFalse(fAlice.paused);

        ext.onDisable();
    }

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();

        void addGuest(String sid, String owner) {
            guestOwners.put(sid, owner);
        }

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
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final List<String> auditLog = new ArrayList<String>();
        final List<Object> emittedAlerts = new ArrayList<Object>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();
        final AtomicInteger mainThreadCalls = new AtomicInteger(0);
        boolean alertsContractAvailable = false;
        String lastBridgeName;
        String lastBridgeStatus;
        String lastBridgeVersion;
        String lastBridgeDetail;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "gtnl"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            registerHandler(action, AccessMode.WRITE_OWNER, handler);
        }

        @Override
        public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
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
            mainThreadCalls.incrementAndGet();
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

        @Override public SessionQuery sessions() { return sessionQuery; }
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
