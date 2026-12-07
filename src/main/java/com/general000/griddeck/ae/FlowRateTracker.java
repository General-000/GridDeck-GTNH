package com.general000.griddeck.ae;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks per-resource storage counts over a 20-second sliding window to compute live net flow rates (items/sec or mB/sec).
 */
public final class FlowRateTracker {

    private static final long WINDOW_MS = 20_000L;
    private static final long MIN_DELTA_MS = 1_500L;

    private static final class SnapshotFrame {
        final long ts;
        final Map<String, Long> counts;

        SnapshotFrame(long ts, Map<String, Long> counts) {
            this.ts = ts;
            this.counts = counts;
        }
    }

    private static final Map<String, Deque<SnapshotFrame>> FRAMES = new ConcurrentHashMap<String, Deque<SnapshotFrame>>();

    private FlowRateTracker() {}

    public static void updateAndAnnotate(String bridgeId, List<NetworkSnapshot.StackEntry> items,
        List<NetworkSnapshot.StackEntry> fluids) {
        if (bridgeId == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Map<String, Long> current = new HashMap<String, Long>(items.size() + fluids.size() + 8);
        for (NetworkSnapshot.StackEntry e : items) {
            current.put(e.key, Long.valueOf(e.count));
        }
        for (NetworkSnapshot.StackEntry e : fluids) {
            current.put(e.key, Long.valueOf(e.count));
        }

        Deque<SnapshotFrame> deque = FRAMES.get(bridgeId);
        if (deque == null) {
            Deque<SnapshotFrame> created = new ArrayDeque<SnapshotFrame>(24);
            Deque<SnapshotFrame> existing = FRAMES.putIfAbsent(bridgeId, created);
            deque = existing != null ? existing : created;
        }

        SnapshotFrame baseline;
        synchronized (deque) {
            while (!deque.isEmpty() && (now - deque.peekFirst().ts) > WINDOW_MS) {
                deque.removeFirst();
            }
            baseline = deque.peekFirst();
            SnapshotFrame last = deque.peekLast();
            if (last == null || (now - last.ts) >= 2_000L) {
                deque.addLast(new SnapshotFrame(now, current));
            }
        }

        if (baseline == null || (now - baseline.ts) < MIN_DELTA_MS) {
            return;
        }
        double elapsedSec = (now - baseline.ts) / 1000.0D;
        applyRates(items, baseline.counts, elapsedSec);
        applyRates(fluids, baseline.counts, elapsedSec);
    }

    private static void applyRates(List<NetworkSnapshot.StackEntry> list, Map<String, Long> oldCounts,
        double elapsedSec) {
        for (NetworkSnapshot.StackEntry e : list) {
            Long prev = oldCounts.get(e.key);
            if (prev == null) {
                continue;
            }
            long diff = e.count - prev.longValue();
            if (diff != 0L) {
                double rate = diff / elapsedSec;
                e.flowPerSec = Math.round(rate * 10.0D) / 10.0D;
            }
        }
    }

    public static void clearAll() {
        FRAMES.clear();
    }
}
