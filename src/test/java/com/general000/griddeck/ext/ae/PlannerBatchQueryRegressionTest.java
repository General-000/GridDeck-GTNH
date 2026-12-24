package com.general000.griddeck.ext.ae;

import static org.junit.Assert.*;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.asset.AssetCacheService;
import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.host.ExtensionContainer;
import com.general000.griddeck.core.host.ScopedContextImpl;
import com.general000.griddeck.core.network.NetworkRegistry;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.session.SessionManager;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.tier.TierGovernor;
import com.general000.griddeck.ext.ae.bridge.AeBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeCraftBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeTopologyBridge;
import com.general000.griddeck.ext.ae.bridge.compat.FallbackAeWorkbenchBridge;
import com.general000.griddeck.ext.planner.PlannerExtension;
import com.general000.griddeck.ext.planner.model.PlanTarget;
import com.general000.griddeck.ext.planner.service.PlannerService;

/**
 * Regression suite for GD-03 (D2):
 * - Planner batches AE query keys in <= 512 chunks with zero false deficits for 511, 512, 513, 550 items.
 * - Partial batch failure keeps batch 1 accurate and marks batch 2 items as unavailable (unknown), not confirmed 0.
 * - AE provider rejects > 512 keys explicitly rather than silently truncating.
 */
public class PlannerBatchQueryRegressionTest {

    private static final String NET = "test_net";

    private final Logger log = LogManager.getLogger("PlannerBatchQueryRegression");
    private final CoreConfig cfg = new CoreConfig();
    private final NetworkRegistry networks = new NetworkRegistry(log);
    private final AeExtension ae = new AeExtension();
    private final AtomicLong stock = new AtomicLong(100);
    private final List<Integer> querySizes = new ArrayList<Integer>();
    private final AtomicInteger batchCallCount = new AtomicInteger(0);
    private volatile boolean failSecondBatch = false;
    private volatile boolean emptySecondResponse = false;
    private volatile boolean explicitZero = false;
    private volatile int omitEveryNthKey = 0;

    private CoreScheduler scheduler;
    private ContractBus bus;
    private SessionManager sessions;
    private TierGovernor tiers;
    private AssetCacheService assets;

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, handler));
    }

    private GridDeckContext context(GridDeckExtension ext) {
        return new ScopedContextImpl(4, new ExtensionContainer(ext.id(), ext),
            cfg, scheduler, sessions, bus, tiers, assets, null, networks, null);
    }

    @Before
    public void start() throws Exception {
        File dir = tmp.newFolder("cfg");
        cfg.setConfigDirForTest(dir);
        networks.init(dir);
        networks.reportNetwork("ae", NET, "Test", "Alice", "healthy", Collections.<String, Object>emptyMap());
        scheduler = new CoreScheduler(log, cfg);
        scheduler.start();
        scheduler.onServerTick();
        bus = new ContractBus(log, cfg, scheduler);
        sessions = new SessionManager(cfg);
        tiers = new TierGovernor(cfg);
        assets = new AssetCacheService(log);

        AeBridge read = stub(AeBridge.class, (p, method, a) -> {
            switch (method.getName()) {
                case "isAvailable":
                    return Boolean.TRUE;
                case "probedCapabilities":
                    return Collections.singleton("ext.ae.storage.read");
                case "listNetworks":
                    return Collections.emptyList();
                case "queryStacksOnMainThread":
                    int callNum = batchCallCount.incrementAndGet();
                    Collection<?> keys = (Collection<?>) a[1];
                    querySizes.add(Integer.valueOf(keys.size()));
                    if (emptySecondResponse && callNum == 2) {
                        // Same response as Ae2_9x_Bridge when the selected bridge is inactive.
                        return Collections.emptyMap();
                    }
                    if (failSecondBatch && callNum >= 2) {
                        throw new RuntimeException("Simulated second batch failure");
                    }
                    Map<String, AeBridge.StackQueryResult> rows = new HashMap<String, AeBridge.StackQueryResult>();
                    int idx = 0;
                    for (Object key : keys) {
                        idx++;
                        if (omitEveryNthKey > 0 && (idx % omitEveryNthKey == 0)) {
                            // Simulate a partial-missing single batch where only a subset of keys returned
                            continue;
                        }
                        rows.put(key.toString(), explicitZero && callNum == 2
                            ? new AeBridge.StackQueryResult(false, 0L, false, "item", "")
                            : new AeBridge.StackQueryResult(true, stock.get(), false, "item", key.toString()));
                    }
                    return rows;
                default:
                    throw new AssertionError("Unexpected AeBridge method: " + method.getName());
            }
        });

        ae.enableWithBridges(
            context(ae), read, new FallbackAeCraftBridge(), new FallbackAeWorkbenchBridge(),
            new FallbackAeTopologyBridge());
    }

    @After
    public void stop() {
        try {
            ae.onDisable();
        } finally {
            if (scheduler != null) {
                scheduler.stop();
            }
        }
    }

    @Test
    public void plannerWith511Items() {
        checkPlanner(511);
    }

    @Test
    public void plannerWith512Items() {
        checkPlanner(512);
    }

    @Test
    public void plannerWith513Items() {
        checkPlanner(513);
    }

    @Test
    public void plannerWith550Items() {
        checkPlanner(550);
    }

    @Test
    public void secondBatchFailureKeepsFirstBatchAccurateAndMarksSecondBatchUnknown() {
        failSecondBatch = true;
        PlannerService planner = new PlannerService(context(new PlannerExtension()));
        createTargets(planner, 550);

        Map<String, Object> data = planner.listPlans(NET, null, null, "Alice", false, "OWNER", "");
        assertEquals(Boolean.TRUE, data.get("aeAvailable"));

        int availableOk = 0;
        int unknownCount = 0;
        for (Object plan : (List<?>) data.get("plans")) {
            for (Object row : (List<?>) ((Map<?, ?>) plan).get("targets")) {
                Map<?, ?> target = (Map<?, ?>) row;
                if (Boolean.TRUE.equals(target.get("aeAvailable"))) {
                    assertEquals(Long.valueOf(100L), target.get("have"));
                    assertEquals(Long.valueOf(0L), target.get("deficit"));
                    availableOk++;
                } else {
                    assertEquals("unknown", target.get("stockStatus"));
                    unknownCount++;
                }
            }
        }
        assertEquals(512, availableOk);
        assertEquals(38, unknownCount);
    }

    @Test
    public void missingSecondResponseIsUnknown() {
        checkMissingOrZero(true);
    }

    @Test
    public void explicitSecondBatchZeroIsKnown() {
        checkMissingOrZero(false);
    }

    @Test
    public void partialMissingKeysInSingleBatchMarksMissingUnknownAndPreservesKnown() {
        omitEveryNthKey = 5; // 20 out of 100 keys omitted in a single batch -> 80 known (100 stock), 20 unknown
        PlannerService planner = new PlannerService(context(new PlannerExtension()));
        createTargets(planner, 100);

        Map<String, Object> data = planner.listPlans(NET, null, null, "Alice", false, "OWNER", "");
        int known = 0;
        int unknown = 0;
        int zero = 0;
        for (Object plan : (List<?>) data.get("plans")) {
            for (Object row : (List<?>) ((Map<?, ?>) plan).get("targets")) {
                Map<?, ?> target = (Map<?, ?>) row;
                if ("unknown".equals(target.get("stockStatus"))) {
                    assertEquals(Boolean.FALSE, target.get("aeAvailable"));
                    unknown++;
                } else if (Long.valueOf(100L).equals(target.get("have"))) {
                    assertEquals("known", target.get("stockStatus"));
                    assertEquals(Boolean.TRUE, target.get("aeAvailable"));
                    known++;
                } else if (Long.valueOf(0L).equals(target.get("have"))) {
                    zero++;
                }
            }
        }
        assertEquals(80, known);
        assertEquals(20, unknown);
        assertEquals(0, zero);
    }

    private void checkMissingOrZero(boolean missing) {
        emptySecondResponse = missing;
        explicitZero = !missing;
        PlannerService planner = new PlannerService(context(new PlannerExtension()));
        createTargets(planner, 550);
        Map<String, Object> data = planner.listPlans(NET, null, null, "Alice", false, "OWNER", "");
        int known = 0;
        int unknown = 0;
        int zero = 0;
        for (Object plan : (List<?>) data.get("plans")) {
            for (Object row : (List<?>) ((Map<?, ?>) plan).get("targets")) {
                Map<?, ?> target = (Map<?, ?>) row;
                if ("unknown".equals(target.get("stockStatus"))) {
                    unknown++;
                } else if (Long.valueOf(100L).equals(target.get("have"))) {
                    known++;
                } else if (Long.valueOf(0L).equals(target.get("have"))) {
                    zero++;
                }
            }
        }
        assertEquals(512, known);
        assertEquals(missing ? 38 : 0, unknown);
        assertEquals(missing ? 0 : 38, zero);
    }

    @Test
    public void aeBatchProviderRejectsMoreThan512KeysWithoutSilentTruncation() throws Exception {
        List<String> keys = new ArrayList<String>(513);
        for (int i = 0; i < 513; i++) {
            keys.add("item:test:k" + i + "@0");
        }
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("bridgeId", NET);
        req.put("keys", keys);
        req.put("actor", "Alice");
        req.put("op", Boolean.FALSE);
        req.put("role", "OWNER");

        ContractResult res = bus.call("planner", "ae.storage.query_batch.v1", req, 2000L).get(2, TimeUnit.SECONDS);
        assertFalse("Provider must reject >512 keys instead of silently truncating", res.isOk());
        assertEquals("BATCH_LIMIT_EXCEEDED", res.getErrorCode());
    }

    private void checkPlanner(int total) {
        PlannerService planner = new PlannerService(context(new PlannerExtension()));
        createTargets(planner, total);

        Map<String, Object> data = planner.listPlans(NET, null, null, "Alice", false, "OWNER", "");
        assertEquals(Boolean.TRUE, data.get("aeAvailable"));
        int seen = 0;
        int wrong = 0;
        for (Object plan : (List<?>) data.get("plans")) {
            for (Object row : (List<?>) ((Map<?, ?>) plan).get("targets")) {
                Map<?, ?> target = (Map<?, ?>) row;
                seen++;
                if (!Boolean.TRUE.equals(target.get("aeAvailable"))
                    || !Long.valueOf(100L).equals(target.get("have"))
                    || !Long.valueOf(0L).equals(target.get("deficit"))) {
                    wrong++;
                }
            }
        }
        assertEquals(total, seen);
        assertEquals("Every item has stock 100 and target 64", 0, wrong);
        for (Integer sz : querySizes) {
            assertTrue("Each AE batch must be <= 512, got " + sz, sz.intValue() <= 512);
        }
    }

    private static void createTargets(PlannerService planner, int total) {
        for (int i = 0; i < total;) {
            List<PlanTarget> targets = new ArrayList<PlanTarget>();
            while (targets.size() < 50 && i < total) {
                String key = "item:test:component" + i + "@0";
                targets.add(new PlanTarget("target" + i, key, "Part " + i, 64, false));
                i++;
            }
            planner.createPlan("Plan " + i, "Test", "", "normal", targets, "Alice");
        }
    }
}
