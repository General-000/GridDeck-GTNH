package com.general000.griddeck.core;

import static org.junit.Assert.*;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.contract.ContractBus;
import com.general000.griddeck.core.router.ErrorCodes;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;

public class ContractBusTest {

    private CoreScheduler scheduler;
    private ContractBus bus;

    @Before
    public void setUp() {
        CoreConfig cfg = new CoreConfig();
        scheduler = new CoreScheduler(LogManager.getLogger("Test"), cfg);
        scheduler.start();
        scheduler.setMainThreadForTesting(Thread.currentThread());
        bus = new ContractBus(LogManager.getLogger("Test"), cfg, scheduler);
    }

    @After
    public void tearDown() {
        scheduler.stop();
    }

    @Test
    public void asyncContractEnforcesTimeoutWithoutBlockingMain() throws Exception {
        bus.provide("example", "slow", 1, ExecutionMode.ASYNC, payload -> {
            Thread.sleep(250L);
            return CompletableFuture.completedFuture(ContractResult.ok("late"));
        });

        ContractResult res = bus.call("caller", "example.slow.v1", null, 80L).get(2, TimeUnit.SECONDS);
        assertFalse(res.isOk());
        assertEquals(ErrorCodes.TIMEOUT, res.getErrorCode());
    }

    @Test
    public void callOnMainSyncBlocksAsyncAndNestedCalls() {
        bus.provide("example", "slow", 1, ExecutionMode.ASYNC,
            payload -> CompletableFuture.completedFuture(ContractResult.ok("async")));
        bus.provide("example", "inner", 1, ExecutionMode.MAIN_THREAD,
            payload -> CompletableFuture.completedFuture(ContractResult.ok("inner")));
        bus.provide("example", "outer", 1, ExecutionMode.MAIN_THREAD, payload -> {
            // Deliberate nested callOnMainSync must throw IllegalStateException
            bus.callOnMainSync("example.inner.v1", null);
            return CompletableFuture.completedFuture(ContractResult.ok("outer"));
        });

        // 1. Reject ASYNC contract
        try {
            bus.callOnMainSync("example.slow.v1", null);
            fail("Expected IllegalStateException for ASYNC contract");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("ASYNC"));
        }

        // 2. Reject nested MAIN_THREAD callOnMainSync
        try {
            bus.callOnMainSync("example.outer.v1", null);
            fail("Expected IllegalStateException for nested callOnMainSync");
        } catch (IllegalStateException expected) {
            assertEquals("nested callOnMainSync is not allowed", expected.getMessage());
        }

        // 3. Valid direct MAIN_THREAD sync call succeeds
        ContractResult ok = bus.callOnMainSync("example.inner.v1", null);
        assertTrue(ok.isOk());
        assertEquals("inner", ok.getData());
    }
}
