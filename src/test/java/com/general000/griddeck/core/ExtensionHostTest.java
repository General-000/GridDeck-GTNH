package com.general000.griddeck.core;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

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
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * SPI Contract & ExtensionHost lifecycle test suite:
 * - Out-of-order WAITING_DEP auto-recovery on provide()
 * - Circular dependency safety
 * - Incompatible minCoreApi -> REJECTED
 * - Simulated legacy v1 extension compatibility
 * - Circuit breaker isolation without affecting sibling extensions
 */
public class ExtensionHostTest {

    private CoreScheduler scheduler;
    private ExtensionHost host;

    @Before
    public void setUp() {
        Logger log = LogManager.getLogger("ExtHostTest");
        CoreConfig cfg = new CoreConfig();
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        SessionManager sessions = new SessionManager(cfg);
        ContractBus contracts = new ContractBus(log, cfg, scheduler);
        TierGovernor tiers = new TierGovernor(cfg);
        AssetCacheService assets = new AssetCacheService(log);
        host = new ExtensionHost(1, log, cfg, scheduler, sessions, contracts, tiers, assets);
    }

    @After
    public void tearDown() {
        host.stopAllForServer();
        scheduler.stop();
    }

    @Test
    public void waitingDepAutoRecoversAndLegacyApiRemainsCompatible() {
        // Discovered BEFORE provider!
        GridDeckExtension consumer = new SimpleExt("consumer", 1, Collections.singleton("provider.ping.v1")) {
            @Override
            public void onEnable(GridDeckContext ctx) {}
        };
        GridDeckExtension provider = new SimpleExt("provider", 1, Collections.<String>emptySet()) {
            @Override
            public void onEnable(GridDeckContext ctx) {
                ctx.contracts().provide("ping", 1, ExecutionMode.MAIN_THREAD,
                    p -> CompletableFuture.completedFuture(ContractResult.ok("pong")));
            }
        };
        GridDeckExtension tooNew = new SimpleExt("future_ext", 999, Collections.<String>emptySet()) {
            @Override
            public void onEnable(GridDeckContext ctx) {}
        };
        // Circular pair must remain WAITING_DEP without hanging
        GridDeckExtension cycA = new SimpleExt("cyc_a", 1, Collections.singleton("cyc_b.x.v1")) {
            @Override
            public void onEnable(GridDeckContext ctx) {}
        };
        GridDeckExtension cycB = new SimpleExt("cyc_b", 1, Collections.singleton("cyc_a.x.v1")) {
            @Override
            public void onEnable(GridDeckContext ctx) {}
        };

        host.discoverExtensions(Arrays.asList(consumer, provider, tooNew, cycA, cycB));
        host.runPreInitRegistration();
        host.startAllForServer();

        assertEquals(ExtensionState.ENABLED, host.getContainer("provider").getState());
        assertEquals(ExtensionState.ENABLED, host.getContainer("consumer").getState());
        assertEquals(ExtensionState.REJECTED, host.getContainer("future_ext").getState());
        assertEquals(ExtensionState.WAITING_DEP, host.getContainer("cyc_a").getState());
        assertEquals(ExtensionState.WAITING_DEP, host.getContainer("cyc_b").getState());

        // Trip consumer with 10 faults; provider must stay ENABLED
        for (int i = 0; i < 10; i++) {
            host.onExtensionException("consumer", "test", new RuntimeException("boom " + i));
        }
        assertEquals(ExtensionState.TRIPPED, host.getContainer("consumer").getState());
        assertEquals(ExtensionState.ENABLED, host.getContainer("provider").getState());
    }

    private abstract static class SimpleExt implements GridDeckExtension {
        private final String id;
        private final int minApi;
        private final Set<String> reqs;

        SimpleExt(String id, int minApi, Set<String> reqs) {
            this.id = id;
            this.minApi = minApi;
            this.reqs = reqs;
        }

        @Override public String id() { return id; }
        @Override public String displayName() { return id; }
        @Override public String version() { return "1.0.0"; }
        @Override public int minCoreApi() { return minApi; }
        @Override public Set<String> requires() { return reqs; }
        @Override public void onDisable() {}
        @Override public Set<String> providedPanels() { return Collections.emptySet(); }
        @Override public Set<String> capabilities() { return Collections.singleton("ext." + id + ".ok"); }
    }
}
