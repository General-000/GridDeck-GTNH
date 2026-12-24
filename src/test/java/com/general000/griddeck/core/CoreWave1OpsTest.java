package com.general000.griddeck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.auth.AuthLayer;
import com.general000.griddeck.core.auth.OpResolver;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.ops.QqBotSpiRegistry;
import com.general000.griddeck.core.ops.ServerConsoleService;
import com.general000.griddeck.core.perf.JvmHotspotProfiler;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.security.SecretVault;

/**
 * Unit tests for Core platform ops:
 * PerfDiagnosticsProbe, SecretVault (AES-256-GCM), NetworkRegistry (permanent strict isolation + conservative health),
 * AuthLayer (Owner/Guest non-spoofable tokens + revocation), JvmHotspotProfiler (sampling + diff),
 * ServerConsoleService (default-disabled + namespace stripping + single-use confirmToken + presets),
 * and QqBotSpiRegistry (reserved SPI slot).
 */
public class CoreWave1OpsTest {

    private Logger log;
    private File tempDir;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("CoreWave1OpsTest");
        tempDir = Files.createTempDirectory("griddeck-wave1-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void testPerfDiagnosticsProbe() {
        PerfDiagnosticsProbe probe = new PerfDiagnosticsProbe();
        probe.initLogDir(tempDir);
        probe.onServerTickStart();
        probe.recordTickStage("serverTasks", 1_500_000L);
        probe.recordSnapshotStage("ae", 3_200_000L);
        probe.recordCacheCount("ae.entries", 120);
        probe.onServerTickEnd(4);

        Map<String, Object> snap = probe.buildSnapshot(2, 3, 18, Collections.<String, Object>singletonMap("perfLog", Boolean.FALSE));
        assertEquals(Integer.valueOf(2), snap.get("queueDepth"));
        assertEquals(Integer.valueOf(4), snap.get("tasksThisTick"));
        assertEquals(Integer.valueOf(3), snap.get("activeNetworks"));
        assertEquals(Integer.valueOf(138), snap.get("snapshotCacheEntries"));
        assertTrue(((Number) snap.get("tps")).doubleValue() > 0.0D);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> snapStages = (List<Map<String, Object>>) snap.get("snapshotStages");
        assertEquals(1, snapStages.size());
        assertEquals("ae", snapStages.get(0).get("stage"));
        assertTrue(((Number) snapStages.get(0).get("lastMs")).doubleValue() >= 3.0D);
    }

    @Test
    public void testSecretVaultAesGcmRoundTripAndMasking() {
        SecretVault vault = new SecretVault(log, () -> null);
        vault.init(tempDir);
        vault.putSecret("ai.primary.key", "sk-super-secret-value-9876");
        assertTrue(vault.hasSecret("ai.primary.key"));
        assertEquals("sk-super-secret-value-9876", vault.getSecret("ai.primary.key"));

        List<Map<String, Object>> meta = vault.listMaskedMetadata();
        assertEquals(1, meta.size());
        assertEquals("••••9876", meta.get(0).get("masked"));
        assertFalse(String.valueOf(meta.get(0)).contains("super-secret"));

        // Reload from disk with persisted master key
        SecretVault reloaded = new SecretVault(log, () -> null);
        reloaded.init(tempDir);
        assertEquals("sk-super-secret-value-9876", reloaded.getSecret("ai.primary.key"));
        assertTrue(reloaded.deleteSecret("ai.primary.key"));
        assertFalse(reloaded.hasSecret("ai.primary.key"));
    }

    @Test
    public void testNetworkRegistryStrictIsolationAndConservativeHealth() {
        NetworkRegistry reg = new NetworkRegistry(log);
        reg.init(tempDir);
        reg.reportNetwork("ae", "dim0:10:64:20", "星港主网络", "Alice", "healthy",
            Collections.<String, Object>singletonMap("powered", Boolean.TRUE));
        reg.reportNetwork("ae", "dim0:99:64:99", "Bob分矿", "Bob", "bogus_status", Collections.<String, Object>emptyMap());
        reg.reportNetwork("ae", "dim0:0:64:0", "未归属公共网络", "", "healthy", Collections.<String, Object>emptyMap());
        // Bare un-namespaced alias or wildcard in allowedGuests must NOT grant cross-owner access
        reg.setAllowedGuests("dim0:10:64:20", Arrays.asList("FriendViewer", "*", "guest:Bob:AuthorizedPeer"));

        // OP sees all 3 networks; invalid status normalizes conservatively to unknown
        List<Map<String, Object>> opList = reg.listNetworksFor("Admin", true, "OP", "", 16);
        assertEquals(3, opList.size());
        assertEquals("healthy", opList.get(0).get("status")); // dim0:0:64:0
        assertEquals("healthy", opList.get(1).get("status")); // dim0:10:64:20
        assertEquals("unknown", opList.get(2).get("status")); // dim0:99:64:99

        // Unowned network is strictly OP-only
        assertFalse(reg.canAccess("dim0:0:64:0", "Alice", false, "OWNER", "", false));
        assertFalse(reg.canAccess("dim0:0:64:0", "guest:Alice:Viewer", false, "GUEST", "Alice", false));
        assertTrue(reg.canAccess("dim0:0:64:0", "Admin", true, "OP", "", true));

        // Owner sees only own network
        assertTrue(reg.canAccess("dim0:10:64:20", "Alice", false, "OWNER", "", true));
        assertFalse(reg.canAccess("dim0:99:64:99", "Alice", false, "OWNER", "", false));

        // Alice's guest sees Alice's network read-only, never writable, never Bob's network
        List<Map<String, Object>> aliceGuestList = reg.listNetworksFor("guest:Alice:FriendViewer", false, "GUEST", "Alice", 16);
        assertEquals(1, aliceGuestList.size());
        assertEquals("dim0:10:64:20", aliceGuestList.get(0).get("networkId"));
        assertTrue(reg.canAccess("dim0:10:64:20", "guest:Alice:FriendViewer", false, "GUEST", "Alice", false));
        assertFalse(reg.canAccess("dim0:10:64:20", "guest:Alice:FriendViewer", false, "GUEST", "Alice", true));

        // Bob's guest with colliding bare alias "FriendViewer" MUST NOT access Alice's network!
        assertFalse(reg.canAccess("dim0:10:64:20", "guest:Bob:FriendViewer", false, "GUEST", "Bob", false));
        // Explicitly namespaced guest:Bob:AuthorizedPeer CAN read (but never write) Alice's network
        assertTrue(reg.canAccess("dim0:10:64:20", "guest:Bob:AuthorizedPeer", false, "GUEST", "Bob", false));
        assertFalse(reg.canAccess("dim0:10:64:20", "guest:Bob:AuthorizedPeer", false, "GUEST", "Bob", true));

        // Alias persists across reload
        reg.setAlias("dim0:10:64:20", "主基地核心网");
        NetworkRegistry reloaded = new NetworkRegistry(log);
        reloaded.init(tempDir);
        reloaded.reportNetwork("ae", "dim0:10:64:20", "星港主网络", "Alice", "healthy", Collections.<String, Object>emptyMap());
        assertEquals("主基地核心网", reloaded.listNetworksFor("Alice", false, "OWNER", "", 16).get(0).get("name"));

        // resetLiveEntries clears runtime discoveries while keeping persisted config
        reloaded.resetLiveEntries();
        assertEquals(0, reloaded.activeNetworkCount());
    }

    @Test
    public void testOwnerAndGuestNonSpoofableTokensAndRevocation() {
        CoreConfig cfg = new CoreConfig();
        AuthLayer auth = new AuthLayer(log, cfg);
        auth.init(tempDir);
        auth.attachServerRuntime(true, "Alice", new OpResolver(tempDir, false, "Alice"));
        final Set<String> invalidatedTokens = new HashSet<String>();
        auth.setOnSessionsInvalidated(invalidatedTokens::addAll);

        Map<String, Object> guestIssued = auth.issueAccessToken("Alice", "GUEST", "FriendViewer", "只读访客", 24);
        String guestToken = String.valueOf(guestIssued.get("token"));
        assertTrue(guestToken.startsWith("gdg_"));
        assertEquals("guest:Alice:FriendViewer", guestIssued.get("username"));
        assertEquals("FriendViewer", guestIssued.get("guestAlias"));

        AuthLayer.AuthSession gs = auth.loginWithToken(guestToken, "127.0.0.1");
        assertNotNull(gs);
        assertEquals("GUEST", gs.role);
        assertEquals("Alice", gs.guestOwner);
        assertEquals("guest:Alice:FriendViewer", gs.username);
        assertEquals("FriendViewer", gs.guestAlias);
        assertEquals(String.valueOf(guestIssued.get("id")), gs.sourceTokenId);

        assertEquals(1, auth.listTokens("Alice", false).size());
        assertTrue(auth.revokeToken(String.valueOf(guestIssued.get("id")), "Alice", false));
        assertEquals(0, auth.listTokens("Alice", false).size());
        // Revoking token immediately purges active session and notifies WS teardown callback
        assertNull(auth.validateSession(gs.token));
        assertTrue(invalidatedTokens.contains(gs.token));
    }

    @Test
    public void testJvmHotspotProfilerSampleAndCompare() throws Exception {
        PerfDiagnosticsProbe probe = new PerfDiagnosticsProbe();
        JvmHotspotProfiler profiler = new JvmHotspotProfiler(probe, () -> 10);
        ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor();
        try {
            profiler.startSampling(pool, Thread.currentThread(), 5, 10);
            waitForProfilerSample(profiler);
            Map<String, Object> s1 = profiler.stopSampling();
            assertFalse(Boolean.TRUE.equals(s1.get("running")));

            profiler.startSampling(pool, Thread.currentThread(), 5, 10);
            waitForProfilerSample(profiler);
            Map<String, Object> s2 = profiler.stopSampling();

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hist = (List<Map<String, Object>>) s2.get("history");
            assertEquals(2, hist.size());
            Map<String, Object> cmp = profiler.compareReports(
                String.valueOf(hist.get(1).get("id")),
                String.valueOf(hist.get(0).get("id")));
            assertNotNull(cmp.get("diffs"));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void waitForProfilerSample(JvmHotspotProfiler profiler) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 1500L;
        while (System.currentTimeMillis() < deadline) {
            Map<String, Object> st = profiler.getStatus();
            @SuppressWarnings("unchecked")
            Map<String, Object> active = (Map<String, Object>) st.get("activeRun");
            if (active != null && ((Number) active.get("samples")).intValue() >= 2) {
                return;
            }
            Thread.sleep(10L);
        }
    }

    @Test
    public void testServerConsoleDangerousGateConfirmTokenAndPresets() throws Exception {
        CoreConfig cfg = new CoreConfig();
        // Dedicated server safety default: serverConsoleEnabled is false until explicitly enabled
        assertFalse(cfg.serverConsoleEnabled);
        CoreScheduler sched = new CoreScheduler(log, cfg);
        ServerConsoleService console = new ServerConsoleService(log, cfg, sched);
        console.init(tempDir);

        try {
            console.executeCommand("Admin", "forge tps", false);
            fail("Expected SecurityException when serverConsoleEnabled=false");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("serverConsoleEnabled=false"));
        }

        cfg.serverConsoleEnabled = true;

        assertTrue(console.isDangerousCommand("/stop"));
        assertTrue(console.isDangerousCommand("op BadGuy"));
        assertTrue(console.isDangerousCommand("/minecraft:op BadGuy"));
        assertTrue(console.isDangerousCommand("/gd passwd Admin secret123"));
        assertTrue(console.isDangerousCommand("griddeck:gd token"));
        assertTrue(console.isDangerousCommand("give Alice minecraft:diamond 64"));
        assertTrue(console.isDangerousCommand("setblock 0 64 0 minecraft:air"));
        assertTrue(console.isDangerousCommand("fill 0 60 0 10 70 10 minecraft:air"));
        assertFalse(console.isDangerousCommand("forge tps"));

        // Unconfirmed dangerous command must return confirmation gate + single-use confirmToken
        Map<String, Object> gate = console.executeCommand("Admin", "/stop", false);
        assertEquals(Boolean.TRUE, gate.get("requiresConfirmation"));
        String token = String.valueOf(gate.get("confirmToken"));
        assertNotNull(token);
        assertTrue(token.startsWith("cfm_"));

        // confirmed=true WITHOUT confirmToken must be rejected
        try {
            console.executeCommand("Admin", "/stop", true);
            fail("Expected SecurityException when confirmToken is missing");
        } catch (SecurityException expected) {
            assertNotNull(expected.getMessage());
        }

        // confirmed=true with DIFFERENT actor or command must be rejected (and consumes/invalidates token)
        try {
            console.executeCommand("OtherOp", "/stop", true, token);
            fail("Expected SecurityException for mismatched operator");
        } catch (SecurityException expected) {
            assertNotNull(expected.getMessage());
        }

        // Presets persist cleanly
        int initialCount = console.listPresets().size();
        console.savePreset("custom_1", "检查时间", "time query daytime", "只读查询");
        assertEquals(initialCount + 1, console.listPresets().size());
        console.deletePreset("custom_1");
        assertEquals(initialCount, console.listPresets().size());

        // QQ SPI reserved slot snapshot
        QqBotSpiRegistry qq = new QqBotSpiRegistry();
        Map<String, Object> qqSnap = qq.buildStatusSnapshot(true);
        assertEquals("RESERVED", qqSnap.get("state"));
        assertEquals(Boolean.FALSE, qqSnap.get("installed"));
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
