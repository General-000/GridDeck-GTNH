package com.general000.griddeck.ext.rts.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.model.RtsPaletteEntry;

/**
 * Epoch-scoped, append-only uint16 palette manager (IDs {@code 1..65535}; {@code 0} reserved).
 * Fully EndlessIDs-safe: keys are canonical strings ({@code regName@meta} or {@code gt:mte:<id>}), never
 * truncated 12-bit numeric block IDs. When client-synced localized Chinese names arrive later, updates
 * {@code displayName} in place and bumps {@code paletteRev} so active sessions receive the refined label.
 */
public final class RtsPaletteManager implements RtsWorldBridge.PaletteResolver {

    public static final int MAX_PALETTE_ID = 65535;

    private final Map<String, RtsPaletteEntry> byKey = new HashMap<String, RtsPaletteEntry>();
    private final Map<Integer, RtsPaletteEntry> byId = new HashMap<Integer, RtsPaletteEntry>();
    private final Map<Integer, Integer> entryUpdatedRev = new HashMap<Integer, Integer>();

    private int nextId = 1;
    private int paletteRev = 0;
    private int overflowResets = 0;

    @Override
    public synchronized int resolve(String key, int category, int flags, int rgb,
        String displayName, String enName, String iconKey) {
        String normKey = (key == null || key.isEmpty()) ? "unknown:block@0" : key;
        RtsPaletteEntry existing = byKey.get(normKey);
        if (existing != null) {
            boolean changed = false;
            if (displayName != null && !displayName.isEmpty() && !displayName.equals(existing.displayName)) {
                existing.displayName = displayName;
                changed = true;
            }
            if (iconKey != null && !iconKey.isEmpty() && (existing.iconKey == null || existing.iconKey.isEmpty())) {
                existing.iconKey = iconKey;
                changed = true;
            }
            if (changed) {
                paletteRev++;
                entryUpdatedRev.put(Integer.valueOf(existing.id), Integer.valueOf(paletteRev));
            }
            return existing.id;
        }

        if (nextId > MAX_PALETTE_ID) {
            // Palette saturated -> rotate cleanly
            byKey.clear();
            byId.clear();
            entryUpdatedRev.clear();
            nextId = 1;
            overflowResets++;
        }

        int id = nextId++;
        RtsPaletteEntry entry = new RtsPaletteEntry();
        entry.id = id;
        entry.key = normKey;
        entry.category = category;
        entry.flags = flags;
        entry.rgb = rgb & 0xFFFFFF;
        entry.displayName = (displayName != null && !displayName.isEmpty()) ? displayName : normKey;
        entry.enName = (enName != null && !enName.isEmpty()) ? enName : entry.displayName;
        entry.iconKey = iconKey;

        paletteRev++;
        byKey.put(normKey, entry);
        byId.put(Integer.valueOf(id), entry);
        entryUpdatedRev.put(Integer.valueOf(id), Integer.valueOf(paletteRev));
        return id;
    }

    @Override
    public synchronized int currentRevision() {
        return paletteRev;
    }

    public synchronized int overflowResetCount() {
        return overflowResets;
    }

    public synchronized int size() {
        return byId.size();
    }

    public synchronized RtsPaletteEntry getById(int id) {
        return byId.get(Integer.valueOf(id));
    }

    public synchronized boolean isPipePaletteId(int id) {
        RtsPaletteEntry e = byId.get(Integer.valueOf(id));
        return e != null && e.category == RtsPaletteEntry.CAT_PIPE;
    }

    public synchronized List<RtsPaletteEntry> allEntries() {
        if (byId.isEmpty()) return Collections.emptyList();
        List<RtsPaletteEntry> out = new ArrayList<RtsPaletteEntry>(byId.size());
        for (int id = 1; id < nextId; id++) {
            RtsPaletteEntry e = byId.get(Integer.valueOf(id));
            if (e != null) out.add(e);
        }
        return out;
    }

    /** Returns entries added or updated strictly after {@code knownRev}. */
    public synchronized List<RtsPaletteEntry> entriesSince(int knownRev) {
        if (knownRev <= 0) {
            return allEntries();
        }
        if (knownRev >= paletteRev) {
            return Collections.emptyList();
        }
        List<RtsPaletteEntry> out = new ArrayList<RtsPaletteEntry>();
        for (int id = 1; id < nextId; id++) {
            Integer rev = entryUpdatedRev.get(Integer.valueOf(id));
            if (rev != null && rev.intValue() > knownRev) {
                RtsPaletteEntry e = byId.get(Integer.valueOf(id));
                if (e != null) out.add(e);
            }
        }
        return out;
    }

    public synchronized void clear() {
        byKey.clear();
        byId.clear();
        entryUpdatedRev.clear();
        nextId = 1;
        paletteRev++;
    }
}
