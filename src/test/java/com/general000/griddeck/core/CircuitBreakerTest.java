package com.general000.griddeck.core;

import static org.junit.Assert.*;

import org.junit.Test;

import com.general000.griddeck.core.host.CircuitBreaker;

public class CircuitBreakerTest {

    @Test
    public void tripsAtTenAndSupportsCooldownRetries() {
        CircuitBreaker cb = new CircuitBreaker(60_000L, 10, 5_000L, 3);
        long t = 1_000_000L;
        for (int i = 0; i < 9; i++) {
            assertFalse(cb.recordFailure(t + i * 100));
            assertFalse(cb.isTripped());
        }
        assertTrue(cb.recordFailure(t + 1000));
        assertTrue(cb.isTripped());
        assertFalse(cb.isReadyForAutoRetry(t + 3000));
        assertTrue(cb.isReadyForAutoRetry(t + 7000));

        cb.consumeAutoRetry(t + 7000);
        assertFalse(cb.isTripped());
        assertEquals(1, cb.getAutoRetryCount());

        cb.reset();
        assertEquals(0, cb.getAutoRetryCount());
        assertEquals(0, cb.recentFailureCount(t + 8000));
    }
}
