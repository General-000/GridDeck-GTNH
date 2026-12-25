package com.general000.griddeck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.audit.AuditLogger;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.BlockPlaceholderGuard;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.perf.PerfDiagnosticsProbe;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.core.tier.TierGovernor;

import cpw.mods.fml.relauncher.Side;

/**
 * Unit tests for GridDeck v2.4.0 server-only compatibility, {@link GridDeckMod#isRemoteCompatible},
 * {@link BlockPlaceholderGuard} server-only suppression, {@link GridDeckExtension#defaultEnabled()},
 * bridge health reporting, and per-extension MSPT billing.
 */
public class ServerOnlyCompatTest {

    private Logger log;
    private File tempDir;
    private CoreScheduler scheduler;
    private ExtensionHost host;

    @Before
    public void setUp() throws Exception {
        log = LogManager.getLogger("ServerOnlyCompatTest");
        tempDir = Files.createTempDirectory("griddeck-serveronly-test").toFile();
    }

    @After
    public void tearDown() {
        BlockPlaceholderGuard.setGlobalServerOnlyMode(false);
        if (host != null) {
            host.stopAllForServer();
        }
        if (scheduler != null) {
            scheduler.stop();
        }
        deleteRecursive(tempDir);
    }

    @Test
    public void testRemoteCompatibilityForServerOnlyAndStrictModes() {
        Map<String, String> vanillaMods = Collections.emptyMap();
        Map<String, String> matchingV21 = Collections.singletonMap(GridDeckMod.MODID, "2.1.0");
        Map<String, String> matchingV2 = Collections.singletonMap(GridDeckMod.MODID, "2.4.0");
        Map<String, String> matchingV26 = Collections.singletonMap(GridDeckMod.MODID, "2.6.0-rc1");
        Map<String, String> oldV20 = Collections.singletonMap(GridDeckMod.MODID, "2.0.9");
        Map<String, String> devToken = Collections.singletonMap(GridDeckMod.MODID, "GRADLETOKEN_VERSION");
        Map<String, String> oldV1 = Collections.singletonMap(GridDeckMod.MODID, "1.9.0");
        Map<String, String> futureV3 = Collections.singletonMap(GridDeckMod.MODID, "3.0.0");
        Map<String, String> otherModsOnly = new HashMap<String, String>();
        otherModsOnly.put("gregtech", "5.09.51");

        // Server evaluating incoming CLIENT in serverOnlyMode=true -> any client allowed
        assertTrue(GridDeckMod.isRemoteCompatible(vanillaMods, Side.CLIENT, true));
        assertTrue(GridDeckMod.isRemoteCompatible(otherModsOnly, Side.CLIENT, true));
        assertTrue(GridDeckMod.isRemoteCompatible(matchingV2, Side.CLIENT, true));
        assertTrue(GridDeckMod.isRemoteCompatible(oldV1, Side.CLIENT, true));

        // Server evaluating incoming CLIENT in serverOnlyMode=false -> requires GridDeck 2.1+
        assertFalse(GridDeckMod.isRemoteCompatible(vanillaMods, Side.CLIENT, false));
        assertFalse(GridDeckMod.isRemoteCompatible(otherModsOnly, Side.CLIENT, false));
        assertFalse(GridDeckMod.isRemoteCompatible(oldV1, Side.CLIENT, false));
        assertFalse(GridDeckMod.isRemoteCompatible(oldV20, Side.CLIENT, false));
        assertFalse(GridDeckMod.isRemoteCompatible(futureV3, Side.CLIENT, false));
        assertTrue(GridDeckMod.isRemoteCompatible(matchingV21, Side.CLIENT, false));
        assertTrue(GridDeckMod.isRemoteCompatible(matchingV2, Side.CLIENT, false));
        assertTrue(GridDeckMod.isRemoteCompatible(matchingV26, Side.CLIENT, false));
        // GRADLETOKEN_VERSION is rejected on real release builds and allowed only in dev workspace
        assertFalse(GridDeckMod.isCompatibleVersion("GRADLETOKEN_VERSION", "2.6.0"));
        assertTrue(GridDeckMod.isCompatibleVersion("GRADLETOKEN_VERSION", "GRADLETOKEN_VERSION"));

        // Client evaluating remote SERVER -> allowed to join non-GridDeck server, or matching 2.1+ server
        assertTrue(GridDeckMod.isRemoteCompatible(vanillaMods, Side.SERVER, false));
        assertTrue(GridDeckMod.isRemoteCompatible(otherModsOnly, Side.SERVER, false));
        assertTrue(GridDeckMod.isRemoteCompatible(matchingV2, Side.SERVER, false));
        assertFalse(GridDeckMod.isRemoteCompatible(oldV1, Side.SERVER, false));
        assertFalse(GridDeckMod.isRemoteCompatible(oldV20, Side.SERVER, false));
        assertFalse(GridDeckMod.isRemoteCompatible(devToken, Side.SERVER, false));
    }

    @Test
    public void testVersionHandshakeAcrossMajorVersionsAndPreReleases() {
        // 2.x line remains compatible across 2.1+ and rejects 2.0 / 1.x / 3.x
        assertTrue(GridDeckMod.isCompatibleVersion("2.7.2", "2.7.2"));
        assertTrue(GridDeckMod.isCompatibleVersion("2.1.0", "2.7.2"));
        assertTrue(GridDeckMod.isCompatibleVersion("2.8.0-rc1+abc", "2.7.2"));
        assertFalse(GridDeckMod.isCompatibleVersion("2.0.9", "2.7.2"));
        assertFalse(GridDeckMod.isCompatibleVersion("1.9.9", "2.7.2"));
        assertFalse(GridDeckMod.isCompatibleVersion("3.0.0", "2.7.2"));

        // 3.x line must accept same-major peers (3.0.0 <-> 3.0.0 / 3.1.0) and reject 2.x / 4.x
        assertTrue(GridDeckMod.isCompatibleVersion("3.0.0", "3.0.0"));
        assertTrue(GridDeckMod.isCompatibleVersion("3.1.0", "3.0.0"));
        assertTrue(GridDeckMod.isCompatibleVersion("3.0.0-beta1+42", "3.2.1"));
        assertFalse(GridDeckMod.isCompatibleVersion("2.7.2", "3.0.0"));
        assertFalse(GridDeckMod.isCompatibleVersion("4.0.0", "3.0.0"));

        // Malformed / blank / dev token edge cases
        assertFalse(GridDeckMod.isCompatibleVersion(null, "3.0.0"));
        assertFalse(GridDeckMod.isCompatibleVersion("", "3.0.0"));
        assertFalse(GridDeckMod.isCompatibleVersion("not-a-version", "3.0.0"));
        assertFalse(GridDeckMod.isCompatibleVersion("GRADLETOKEN_VERSION", "3.0.0"));
        assertFalse(GridDeckMod.isCompatibleVersion("3.0.0", "GRADLETOKEN_VERSION"));
    }

    @Test
    public void testDefaultEnabledFalseAndServerOnlyGuardAndBridgeHealthAndMsptBill() throws Exception {
        CoreConfig cfg = new CoreConfig();
        cfg.serverOnlyMode = true;
        assertEquals(1.0D, cfg.serverLimits.maxTickBudgetMs, 0.0001D);
        assertEquals(0.5D, cfg.defaultExtTickQuotaMs, 0.0001D);

        PerfDiagnosticsProbe probe = new PerfDiagnosticsProbe();
        AuditLogger auditLogger = new AuditLogger(log);
        auditLogger.init(tempDir);

        scheduler = new CoreScheduler(log, cfg);
        scheduler.setPerfProbe(probe);
        scheduler.start();
        scheduler.setMainThreadForTesting(Thread.currentThread());

        SessionManager sessions = new SessionManager(cfg);
        ContractBus contracts = new ContractBus(log, cfg, scheduler);
        TierGovernor tiers = new TierGovernor(cfg);
        AssetCacheService assets = new AssetCacheService(log);
        host = new ExtensionHost(GridDeckCore.API_VERSION, log, cfg, scheduler, sessions, contracts, tiers, assets);
        host.attachTelemetry(probe, null, null, auditLogger);

        final boolean[] sawServerOnlyInRegister = new boolean[] { false };
        final boolean[] sawServerOnlyInEnable = new boolean[] { false };

        GridDeckExtension normalExt = new TestExt("core_ok", true) {
            @Override
            public void onRegister(RegistrationContext reg) {
                sawServerOnlyInRegister[0] = reg.isServerOnlyMode();
                // Must skip GameRegistry safely without throwing when serverOnlyMode=true
                reg.registerBlock(null, "test_skipped_block");
                reg.registerItem(null, "test_skipped_item");
                reg.registerTileEntity(null, "test_skipped_tile");
            }

            @Override
            public void onEnable(GridDeckContext ctx) {
                sawServerOnlyInEnable[0] = ctx.isServerOnlyMode();
                ctx.reportBridgeHealth("SampleBridge", "ACTIVE", "2.9.0", "ok");
                ctx.recordAudit("ae", "Tester", "craft.test", "iron", "qty=1");
                ctx.runOnMainThread(() -> "done");
            }
        };

        GridDeckExtension experimentalExt = new TestExt("exp_off", false) {
            @Override
            public void onEnable(GridDeckContext ctx) {
                throw new AssertionError("Extension with defaultEnabled()=false must not auto-start");
            }
        };

        host.discoverExtensions(Arrays.asList(normalExt, experimentalExt));
        host.runPreInitRegistration();
        host.startAllForServer();

        assertTrue(sawServerOnlyInRegister[0]);
        assertTrue(sawServerOnlyInEnable[0]);
        assertTrue(host.getContainer("core_ok").getRegistrationGuard().getRegisteredBlocks().isEmpty());
        assertTrue(host.getContainer("core_ok").getRegistrationGuard().getRegisteredItems().isEmpty());

        assertEquals(ExtensionState.ENABLED, host.getContainer("core_ok").getState());
        assertEquals(ExtensionState.DISABLED, host.getContainer("exp_off").getState());

        // Bridge health registry populated
        List<Map<String, Object>> bridges = host.getBridgeHealthList();
        assertEquals(1, bridges.size());
        assertEquals("core_ok", bridges.get(0).get("extId"));
        assertEquals("SampleBridge", bridges.get(0).get("bridge"));
        assertEquals("ACTIVE", bridges.get(0).get("status"));
        assertEquals("2.9.0", bridges.get(0).get("detectedVersion"));

        // Audit forwarded via ScopedContextImpl
        List<Map<String, Object>> auditEntries = auditLogger.recent(10, "ae");
        assertEquals(1, auditEntries.size());
        assertEquals("craft.test", auditEntries.get(0).get("action"));

        // Per-extension MSPT bill tracks main-thread execution
        List<Map<String, Object>> bill = probe.buildExtMsptBill(host, cfg);
        assertEquals(2, bill.size());
        boolean foundCoreOk = false;
        for (Map<String, Object> row : bill) {
            if ("core_ok".equals(row.get("extId"))) {
                foundCoreOk = true;
                assertTrue(((Number) row.get("executions")).longValue() >= 1L);
                assertEquals(Double.valueOf(0.5D), row.get("quotaMs"));
                assertEquals("ENABLED", row.get("state"));
            }
        }
        assertTrue(foundCoreOk);

        // Null/mock player safely returns false for GridDeck mod detection
        assertFalse(AssetCacheService.hasGridDeckClientMod(null));
    }

    private abstract static class TestExt implements GridDeckExtension {
        private final String id;
        private final boolean defEnabled;

        TestExt(String id, boolean defEnabled) {
            this.id = id;
            this.defEnabled = defEnabled;
        }

        @Override public String id() { return id; }
        @Override public String displayName() { return id; }
        @Override public String version() { return "2.4.0"; }
        @Override public boolean defaultEnabled() { return defEnabled; }
        @Override public void onDisable() {}
        @Override public Set<String> providedPanels() { return Collections.emptySet(); }
        @Override public Set<String> capabilities() { return Collections.emptySet(); }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        f.delete();
    }
}
