package com.general000.griddeck.ext.ae.service;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 20-second sliding-window flow rate tracker (items/s or mB/s) per AE network and stack key.
 */
public final class AeFlowRateTracker {

    private static final long WINDOW_MS = 20_000L;

    private static final class Sample {
        final long ts;
        final Map<String, Long> counts;

        Sample(long ts, Map<String, Long> counts) {
            this.ts = ts;
            this.counts = counts;
        }
    }

    private final Map<String, Deque<Sample>> windows = new ConcurrentHashMap<String, Deque<Sample>>();

    public synchronized Map<String, Double> recordAndCompute(String bridgeId, Map<String, Long> currentCounts, long nowMs) {
        Deque<Sample> q = windows.computeIfAbsent(bridgeId, k -> new ArrayDeque<Sample>());
        q.addLast(new Sample(nowMs, new HashMap<String, Long>(currentCounts)));
        while (q.size() > 2 && (nowMs - q.peekFirst().ts) > WINDOW_MS) {
            q.pollFirst();
        }
        Sample oldest = q.peekFirst();
        Map<String, Double> rates = new HashMap<String, Double>();
        if (oldest == null || nowMs <= oldest.ts) {
            return rates;
        }
        double elapsedSec = (nowMs - oldest.ts) / 1000.0D;
        if (elapsedSec < 0.25D) {
            return rates;
        }
        for (Map.Entry<String, Long> e : currentCounts.entrySet()) {
            long nowCount = e.getValue().longValue();
            Long prevObj = oldest.counts.get(e.getKey());
            long prevCount = prevObj == null ? nowCount : prevObj.longValue();
            long diff = nowCount - prevCount;
            if (diff != 0L) {
                double rate = Math.round((diff / elapsedSec) * 10.0D) / 10.0D;
                if (rate != 0.0D) {
                    rates.put(e.getKey(), Double.valueOf(rate));
                }
            }
        }
        return rates;
    }

    public synchronized void clear(String bridgeId) {
        windows.remove(bridgeId);
    }

    public synchronized void clearAll() {
        windows.clear();
    }
}
