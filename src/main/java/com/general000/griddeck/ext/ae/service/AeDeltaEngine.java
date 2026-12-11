package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.general000.griddeck.ext.ae.model.AeStackEntry;

/**
 * Content-hash diff engine computing minimal {@code {upserts, removals}} incremental deltas per AE network.
 */
public final class AeDeltaEngine {

    public static final class Delta {
        public final long rev;
        public final List<AeStackEntry> upserts;
        public final List<String> removals;

        public Delta(long rev, List<AeStackEntry> upserts, List<String> removals) {
            this.rev = rev;
            this.upserts = upserts;
            this.removals = removals;
        }

        public boolean isEmpty() {
            return upserts.isEmpty() && removals.isEmpty();
        }
    }

    private long rev = 0L;
    private Map<String, Integer> lastHashes = new HashMap<String, Integer>();

    public synchronized long currentRev() {
        return rev;
    }

    public synchronized Delta computeDelta(List<AeStackEntry> nextItems) {
        Map<String, Integer> nextHashes = new HashMap<String, Integer>(nextItems.size());
        List<AeStackEntry> upserts = new ArrayList<AeStackEntry>();
        for (AeStackEntry item : nextItems) {
            int h = item.contentHash();
            nextHashes.put(item.key, Integer.valueOf(h));
            Integer prev = lastHashes.get(item.key);
            if (prev == null || prev.intValue() != h) {
                upserts.add(item);
            }
        }
        List<String> removals = new ArrayList<String>();
        for (String oldKey : lastHashes.keySet()) {
            if (!nextHashes.containsKey(oldKey)) {
                removals.add(oldKey);
            }
        }
        lastHashes = nextHashes;
        if (!upserts.isEmpty() || !removals.isEmpty() || rev == 0L) {
            rev++;
        }
        return new Delta(rev, upserts, removals);
    }

    public synchronized void reset() {
        rev = 0L;
        lastHashes.clear();
    }
}
