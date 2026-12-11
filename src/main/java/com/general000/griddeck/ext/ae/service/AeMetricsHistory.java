package com.general000.griddeck.ext.ae.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.general000.griddeck.ext.ae.model.AeMetricsPoint;

/**
 * 30-minute rolling history (180 points at >=10s interval) per AE network.
 */
public final class AeMetricsHistory {

    private static final int MAX_POINTS = 180;
    private static final long MIN_INTERVAL_MS = 10_000L;

    private final Map<String, Deque<AeMetricsPoint>> series = new ConcurrentHashMap<String, Deque<AeMetricsPoint>>();

    public synchronized void record(String bridgeId, double avgPowerUsage, double storedPower, int entryCount, long nowMs) {
        Deque<AeMetricsPoint> q = series.computeIfAbsent(bridgeId, k -> new ArrayDeque<AeMetricsPoint>());
        AeMetricsPoint last = q.peekLast();
        if (last != null && (nowMs - last.ts) < MIN_INTERVAL_MS) {
            return;
        }
        if (q.size() >= MAX_POINTS) {
            q.pollFirst();
        }
        q.addLast(new AeMetricsPoint(nowMs, avgPowerUsage, storedPower, entryCount));
    }

    public synchronized List<AeMetricsPoint> getSeries(String bridgeId) {
        Deque<AeMetricsPoint> q = series.get(bridgeId);
        if (q == null) {
            return Collections.emptyList();
        }
        return new ArrayList<AeMetricsPoint>(q);
    }

    public synchronized void clearAll() {
        series.clear();
    }
}
