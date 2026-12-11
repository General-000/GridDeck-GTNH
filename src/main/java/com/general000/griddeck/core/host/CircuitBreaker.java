package com.general000.griddeck.core.host;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Per-extension sliding-window circuit breaker:
 * - Trips after {@code threshold} exceptions within {@code windowMs} (default: 10 in 60s)
 * - Allows automatic retry after {@code cooldownMs} (default: 5min) up to {@code maxAutoRetries} (default: 3)
 * - Manual reset clears counters and allows immediate re-enable
 */
public final class CircuitBreaker {

    public static final long DEFAULT_WINDOW_MS = 60_000L;
    public static final int DEFAULT_THRESHOLD = 10;
    public static final long DEFAULT_COOLDOWN_MS = 5 * 60_000L;
    public static final int DEFAULT_MAX_AUTO_RETRIES = 3;

    private final long windowMs;
    private final int threshold;
    private final long cooldownMs;
    private final int maxAutoRetries;

    private final Deque<Long> failureTimestamps = new ArrayDeque<Long>();
    private boolean tripped;
    private long trippedAtMs;
    private int autoRetryCount;

    public CircuitBreaker() {
        this(DEFAULT_WINDOW_MS, DEFAULT_THRESHOLD, DEFAULT_COOLDOWN_MS, DEFAULT_MAX_AUTO_RETRIES);
    }

    public CircuitBreaker(long windowMs, int threshold, long cooldownMs, int maxAutoRetries) {
        this.windowMs = windowMs;
        this.threshold = Math.max(1, threshold);
        this.cooldownMs = cooldownMs;
        this.maxAutoRetries = Math.max(0, maxAutoRetries);
    }

    /**
     * Records an exception. Returns {@code true} if this failure caused the breaker to trip just now.
     */
    public synchronized boolean recordFailure(long nowMs) {
        prune(nowMs);
        failureTimestamps.addLast(Long.valueOf(nowMs));
        if (!tripped && failureTimestamps.size() >= threshold) {
            tripped = true;
            trippedAtMs = nowMs;
            return true;
        }
        return false;
    }

    public synchronized boolean isTripped() {
        return tripped;
    }

    public synchronized boolean isReadyForAutoRetry(long nowMs) {
        return tripped && autoRetryCount < maxAutoRetries && (nowMs - trippedAtMs) >= cooldownMs;
    }

    public synchronized boolean hasExhaustedAutoRetries() {
        return tripped && autoRetryCount >= maxAutoRetries;
    }

    public synchronized void consumeAutoRetry(long nowMs) {
        autoRetryCount++;
        tripped = false;
        failureTimestamps.clear();
        trippedAtMs = nowMs;
    }

    public synchronized void markHealthy() {
        autoRetryCount = 0;
    }

    public synchronized void reset() {
        tripped = false;
        trippedAtMs = 0L;
        autoRetryCount = 0;
        failureTimestamps.clear();
    }

    public synchronized int recentFailureCount(long nowMs) {
        prune(nowMs);
        return failureTimestamps.size();
    }

    public synchronized int getAutoRetryCount() {
        return autoRetryCount;
    }

    private void prune(long nowMs) {
        while (!failureTimestamps.isEmpty() && (nowMs - failureTimestamps.peekFirst().longValue()) > windowMs) {
            failureTimestamps.pollFirst();
        }
    }
}
