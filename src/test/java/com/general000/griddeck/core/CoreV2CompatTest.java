package com.general000.griddeck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.ClientSession;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * Verifies Core API v2 additive compatibility:
 * - Host-verified callerExtId delivered via ContractCallContext on BOTH async call() and callOnMainSync()
 * - Legacy minCoreApi=1 extensions load and run unchanged on Core API v2
 * - onServerStopping() fires before onDisable()
 * - SessionManager disconnect hook cleans up TierGovernor session overrides
 */
public class CoreV2CompatTest {

    private Logger log;
    private CoreConfig cfg;
    private CoreScheduler scheduler;
    private ContractBus bus;

    @Before
    public void setUp() {
        log = LogManager.getLogger("CoreV2CompatTest");
        cfg = new CoreConfig();
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        scheduler.setMainThreadForTesting(Thread.currentThread());
        bus = new ContractBus(log, cfg, scheduler);
    }

    @After
    public void tearDown() {
        scheduler.stop();
    }

    @Test
    public void testHostVerifiedCallerExtIdOnAsyncAndMainSyncPaths() throws Exception {
        ContractRegistry providerReg = bus.scoped("rts");
        providerReg.provideWithContext("anchor", 1, ExecutionMode.MAIN_THREAD, (callCtx, payload) ->
            CompletableFuture.completedFuture(
                ContractResult.ok(callCtx.callerExtId() + "|" + callCtx.contractKey() + "|" + callCtx.isMainSyncShortcut())));

        // Even if payload tries to spoof ownerExt="fake", ContractCallContext must report real scoped callerExtId!
        ContractRegistry vehicleReg = bus.scoped("vehicle");
        ContractResult syncRes = vehicleReg.callOnMainSync("rts.anchor.v1", Collections.singletonMap("ownerExt", "fake"));
        assertTrue(syncRes.isOk());
        assertEquals("vehicle|rts.anchor.v1|true", syncRes.getData());

        ContractRegistry exampleReg = bus.scoped("example");
        ContractResult asyncRes = exampleReg.call("rts.anchor.v1", Collections.singletonMap("ownerExt", "rts"), 2000L)
            .get(3, TimeUnit.SECONDS);
        assertTrue(asyncRes.isOk());
        assertEquals("example|rts.anchor.v1|false", asyncRes.getData());
    }

    @Test
    public void testLegacyV1ExtensionRunsOnCoreV2AndServerStoppingOrder() {
        final List<String> events = new ArrayList<String>();
        SessionManager sessions = new SessionManager(cfg);
        TierGovernor tiers = new TierGovernor(cfg);
        final AtomicReference<String> removedSid = new AtomicReference<String>();
        sessions.setOnSessionRemovedListener(sid -> {
            tiers.removeSession(sid);
            removedSid.set(sid);
        });

        ExtensionHost host = new ExtensionHost(
            GridDeckCore.API_VERSION, log, cfg, scheduler, sessions, bus, tiers, new AssetCacheService(log));

        GridDeckExtension legacyExt = new GridDeckExtension() {
            @Override public String id() { return "legacy_v1"; }
            @Override public String displayName() { return "Legacy V1"; }
            @Override public String version() { return "1.0.0"; }
            @Override public int minCoreApi() { return 1; }
            @Override public void onEnable(GridDeckContext ctx) { events.add("enable"); }
            @Override public void onServerStopping() { events.add("stopping"); }
            @Override public void onDisable() { events.add("disable"); }
            @Override public Set<String> providedPanels() { return Collections.emptySet(); }
            @Override public Set<String> capabilities() { return Collections.emptySet(); }
        };

        host.discoverExtensions(Collections.singletonList(legacyExt));
        host.runPreInitRegistration();
        host.startAllForServer();
        assertEquals(ExtensionState.ENABLED, host.getContainer("legacy_v1").getState());

        // Stopping must fire before stopAllForServer (onDisable)
        host.notifyServerStopping();
        host.stopAllForServer();
        assertEquals("enable,stopping,disable", String.join(",", events));

        // Session removal invokes TierGovernor cleanup listener
        ClientSession s = sessions.createSession(null, "127.0.0.1");
        sessions.removeSession(s);
        assertEquals(s.sessionId, removedSid.get());
        assertFalse(sessions.activeCount() > 0);
    }
}
