package com.general000.griddeck.ae;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * In-memory ring buffer storing time-series metrics per AE network bridge (last 30 minutes at 10s resolution).
 */
public final class MetricsHistoryStore {

    private static final int MAX_POINTS = 180;
    private static final long SAMPLE_INTERVAL_MS = 10_000L;

    public static final class SamplePoint {
        public long ts;
        public double powerUsage;
        public double powerInjection;
        public double storedPower;
        public long itemBytesUsed;
        public long fluidBytesUsed;
        public int cpuBusy;
        public int itemEntries;
        public int fluidEntries;
    }

    private static final Map<String, Deque<SamplePoint>> SERIES = new ConcurrentHashMap<String, Deque<SamplePoint>>();

    private MetricsHistoryStore() {}

    public static void record(NetworkSnapshot.BridgeSummary s) {
        if (s == null || s.id == null || !s.active) {
            return;
        }
        Deque<SamplePoint> deque = SERIES.get(s.id);
        if (deque == null) {
            Deque<SamplePoint> created = new ArrayDeque<SamplePoint>(MAX_POINTS + 2);
            Deque<SamplePoint> existing = SERIES.putIfAbsent(s.id, created);
            deque = existing != null ? existing : created;
        }
        long now = System.currentTimeMillis();
        synchronized (deque) {
            SamplePoint last = deque.peekLast();
            if (last != null && (now - last.ts) < SAMPLE_INTERVAL_MS) {
                return;
            }
            SamplePoint pt = new SamplePoint();
            pt.ts = now;
            pt.powerUsage = round1(s.powerUsage);
            pt.powerInjection = round1(s.powerInjection);
            pt.storedPower = Math.round(s.storedPower);
            pt.itemBytesUsed = s.itemBytesUsed;
            pt.fluidBytesUsed = s.fluidBytesUsed;
            pt.cpuBusy = s.cpuBusy;
            pt.itemEntries = s.itemEntriesCount;
            pt.fluidEntries = s.fluidEntriesCount;

            deque.addLast(pt);
            while (deque.size() > MAX_POINTS) {
                deque.removeFirst();
            }
        }
    }

    public static List<SamplePoint> getSeries(String bridgeId) {
        if (bridgeId == null) {
            return new ArrayList<SamplePoint>();
        }
        Deque<SamplePoint> deque = SERIES.get(bridgeId);
        if (deque == null) {
            return new ArrayList<SamplePoint>();
        }
        synchronized (deque) {
            return new ArrayList<SamplePoint>(deque);
        }
    }

    public static void clearAll() {
        SERIES.clear();
    }

    private static double round1(double v) {
        return Math.round(v * 10.0D) / 10.0D;
    }
}
