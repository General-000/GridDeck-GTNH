package com.general000.griddeck.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.junit.Test;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionHost;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ExtensionState;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;

/**
 * Wave A verification: optional third-party mod extensions sleep in WAITING_DEP on vanilla GTNH 2.9.0
 * and auto-activate when their required Forge mod(s) are loaded.
 */
public class OptionalModActivationTest {

    private static ExtensionHost newHost(Set<String> loadedMods) {
        CoreConfig cfg = new CoreConfig();
        CoreScheduler sched = new CoreScheduler(LogManager.getLogger("test-sched"), cfg);
        SessionManager sessions = new SessionManager(cfg);
        ContractBus bus = new ContractBus(LogManager.getLogger("test-bus"), cfg, sched);
        TierGovernor tier = new TierGovernor(cfg);
        AssetCacheService cache = new AssetCacheService(LogManager.getLogger("test-cache"));
        ExtensionHost host = new ExtensionHost(
            GridDeckCore.API_VERSION, LogManager.getLogger("test-host"), cfg, sched, sessions, bus, tier, cache);
        host.setModLoadedChecker(loadedMods::contains);
        return host;
    }

    private static final class StubOptionalExt implements GridDeckExtension {

        private final String id;
        private final Set<String> reqMods;
        private final boolean anyMode;
        final AtomicInteger enableCount = new AtomicInteger();

        StubOptionalExt(String id, boolean anyMode, String... mods) {
            this.id = id;
            this.anyMode = anyMode;
            this.reqMods = new LinkedHashSet<String>(Arrays.asList(mods));
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String displayName() {
            return id;
        }

        @Override
        public String version() {
            return "1.0.0";
        }

        @Override
        public Set<String> requiredMods() {
            return reqMods;
        }

        @Override
        public boolean matchAnyRequiredMod() {
            return anyMode;
        }

        @Override
        public void onEnable(GridDeckContext ctx) {
            enableCount.incrementAndGet();
        }

        @Override
        public void onDisable() {}

        @Override
        public Set<String> providedPanels() {
            return Collections.singleton(id + ".panel");
        }

        @Override
        public Set<String> capabilities() {
            return Collections.singleton("ext." + id + ".ready");
        }
    }

    @Test
    public void testVanillaGtnhKeepsOptionalExtensionsSleeping() {
        ExtensionHost host = newHost(Collections.<String>emptySet());
        StubOptionalExt single = new StubOptionalExt("gtswn", false, "gtswn");
        StubOptionalExt combo = new StubOptionalExt("storage_plus", true, "functionalstorage", "wtct");
        host.discoverExtensions(Arrays.<GridDeckExtension>asList(single, combo));
        host.runPreInitRegistration();
        host.startAllForServer();

        assertEquals(ExtensionState.WAITING_DEP, host.getContainer("gtswn").getState());
        assertEquals(ExtensionState.WAITING_DEP, host.getContainer("storage_plus").getState());
        assertEquals(0, single.enableCount.get());
        assertEquals(0, combo.enableCount.get());
        assertTrue(host.aggregateCapabilities().isEmpty());
        assertTrue(host.getContainer("gtswn").getStatusReason().contains("gtswn"));
        host.stopAllForServer();
    }

    @Test
    public void testModPresentActivatesAndOrSemanticsWork() {
        Set<String> loaded = new HashSet<String>(Arrays.asList("gtswn", "wtct"));
        ExtensionHost host = newHost(loaded);
        StubOptionalExt single = new StubOptionalExt("gtswn", false, "gtswn");
        StubOptionalExt combo = new StubOptionalExt("storage_plus", true, "functionalstorage", "wtct");
        StubOptionalExt andMissing = new StubOptionalExt("both_req", false, "gtswn", "gtmb");

        host.discoverExtensions(Arrays.<GridDeckExtension>asList(single, combo, andMissing));
        host.runPreInitRegistration();
        host.startAllForServer();

        assertEquals(ExtensionState.ENABLED, host.getContainer("gtswn").getState());
        assertEquals(ExtensionState.ENABLED, host.getContainer("storage_plus").getState());
        assertEquals(ExtensionState.WAITING_DEP, host.getContainer("both_req").getState());
        assertEquals(1, single.enableCount.get());
        assertEquals(1, combo.enableCount.get());
        assertEquals(0, andMissing.enableCount.get());
        assertTrue(host.aggregateCapabilities().contains("ext.gtswn.ready"));
        assertTrue(host.aggregateCapabilities().contains("ext.storage_plus.ready"));
        assertFalse(host.aggregateCapabilities().contains("ext.both_req.ready"));
        host.stopAllForServer();
    }
}
