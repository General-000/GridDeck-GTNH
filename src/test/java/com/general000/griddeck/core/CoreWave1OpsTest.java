package com.general000.griddeck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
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
 * Unit tests for Wave 1 Core 2.0 platform upgrades:
 * PerfDiagnosticsProbe, SecretVault (AES-256-GCM), NetworkRegistry (ACL + conservative health),
 * AuthLayer (Owner/Guest tokens), JvmHotspotProfiler (sampling + diff), ServerConsoleService (safety gate + presets),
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
        SecretVault vault = new SecretVault(log);
        vault.init(tempDir);
        vault.putSecret("ai.primary.key", "sk-super-secret-value-9876");
        assertTrue(vault.hasSecret("ai.primary.key"));
        assertEquals("sk-super-secret-value-9876", vault.getSecret("ai.primary.key"));

        List<Map<String, Object>> meta = vault.listMaskedMetadata();
        assertEquals(1, meta.size());
        assertEquals("••••9876", meta.get(0).get("masked"));
        assertFalse(String.valueOf(meta.get(0)).contains("super-secret"));

        // Reload from disk with persisted master key
        SecretVault reloaded = new SecretVault(log);
        reloaded.init(tempDir);
        assertEquals("sk-super-secret-value-9876", reloaded.getSecret("ai.primary.key"));
        assertTrue(reloaded.deleteSecret("ai.primary.key"));
        assertFalse(reloaded.hasSecret("ai.primary.key"));
    }

    @Test
    public void testNetworkRegistryAclAndConservativeHealth() {
        NetworkRegistry reg = new NetworkRegistry(log);
        reg.init(tempDir);
        reg.reportNetwork("ae", "dim0:10:64:20", "星港主网络", "Alice", "healthy",
            Collections.<String, Object>singletonMap("powered", Boolean.TRUE));
        reg.reportNetwork("ae", "dim0:99:64:99", "Bob分矿", "Bob", "bogus_status", Collections.<String, Object>emptyMap());
        reg.setAllowedGuests("dim0:10:64:20", Arrays.asList("GuestVisitor"));

        // Invalid status must normalize conservatively to unknown
        List<Map<String, Object>> opList = reg.listNetworksFor("Admin", true, "OP", "", 16);
        assertEquals(2, opList.size());
        assertEquals("healthy", opList.get(0).get("status"));
        assertEquals("unknown", opList.get(1).get("status"));

        // Guest only sees networks explicitly allowed or matching guestOwner
        List<Map<String, Object>> guestList = reg.listNetworksFor("GuestVisitor", false, "GUEST", "Alice", 16);
        assertEquals(1, guestList.size());
        assertEquals("dim0:10:64:20", guestList.get(0).get("networkId"));

        // Alias persists across reload
        reg.setAlias("dim0:10:64:20", "主基地核心网");
        NetworkRegistry reloaded = new NetworkRegistry(log);
        reloaded.init(tempDir);
        reloaded.reportNetwork("ae", "dim0:10:64:20", "星港主网络", "Alice", "healthy", Collections.<String, Object>emptyMap());
        assertEquals("主基地核心网", reloaded.listNetworksFor("Alice", false, "OWNER", "", 16).get(0).get("name"));
    }

    @Test
    public void testOwnerAndGuestTokens() {
        CoreConfig cfg = new CoreConfig();
        AuthLayer auth = new AuthLayer(log, cfg);
        auth.init(tempDir);
        auth.attachServerRuntime(true, "Alice", new OpResolver(tempDir, false, "Alice"));

        Map<String, Object> guestIssued = auth.issueAccessToken("Alice", "GUEST", "FriendViewer", "只读访客", 24);
        String guestToken = String.valueOf(guestIssued.get("token"));
        assertTrue(guestToken.startsWith("gdg_"));

        AuthLayer.AuthSession gs = auth.loginWithToken(guestToken, "127.0.0.1");
        assertNotNull(gs);
        assertEquals("GUEST", gs.role);
        assertEquals("Alice", gs.guestOwner);
        assertEquals("FriendViewer", gs.username);

        assertEquals(1, auth.listTokens("Alice", false).size());
        assertTrue(auth.revokeToken(String.valueOf(guestIssued.get("id")), "Alice", false));
        assertEquals(0, auth.listTokens("Alice", false).size());
    }

    @Test
    public void testJvmHotspotProfilerSampleAndCompare() throws Exception {
        PerfDiagnosticsProbe probe = new PerfDiagnosticsProbe();
        JvmHotspotProfiler profiler = new JvmHotspotProfiler(probe, 10);
        ScheduledExecutorService pool = Executors.newSingleThreadScheduledExecutor();
        try {
            profiler.startSampling(pool, Thread.currentThread(), 5, 10);
            Thread.sleep(90L);
            Map<String, Object> s1 = profiler.stopSampling();
            assertFalse(Boolean.TRUE.equals(s1.get("running")));

            profiler.startSampling(pool, Thread.currentThread(), 5, 10);
            Thread.sleep(90L);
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

    @Test
    public void testServerConsoleDangerousGateAndPresets() throws Exception {
        CoreConfig cfg = new CoreConfig();
        CoreScheduler sched = new CoreScheduler(log, cfg);
        ServerConsoleService console = new ServerConsoleService(log, cfg, sched);
        console.init(tempDir);

        assertTrue(console.isDangerousCommand("/stop"));
        assertTrue(console.isDangerousCommand("op BadGuy"));
        assertFalse(console.isDangerousCommand("forge tps"));

        // Unconfirmed dangerous command must return confirmation gate without executing
        Map<String, Object> gate = console.executeCommand("Admin", "/stop", false);
        assertEquals(Boolean.TRUE, gate.get("requiresConfirmation"));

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
