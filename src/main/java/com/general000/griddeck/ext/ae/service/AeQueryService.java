package com.general000.griddeck.ext.ae.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

import com.general000.griddeck.ext.ae.model.AeStackEntry;

/**
 * Pure server-side filtering, sorting, and pagination service for L1 / MEGA paged storage mode.
 */
public final class AeQueryService {

    public static final class PageSlice {
        public final List<AeStackEntry> items;
        public final int total;
        public final int page;
        public final int pageSize;

        public PageSlice(List<AeStackEntry> items, int total, int page, int pageSize) {
            this.items = items;
            this.total = total;
            this.page = page;
            this.pageSize = pageSize;
        }
    }

    private AeQueryService() {}

    public static PageSlice query(List<AeStackEntry> source, String query, String stackType,
        boolean craftableOnly, String sortBy, String sortDir, int page, int pageSize) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String[] tokens = q.isEmpty() ? new String[0] : q.split("\\s+");
        String typeFilter = (stackType == null || stackType.isEmpty() || "all".equalsIgnoreCase(stackType))
            ? null : stackType.trim().toLowerCase(Locale.ROOT);

        List<AeStackEntry> filtered = new ArrayList<AeStackEntry>();
        for (AeStackEntry e : source) {
            if (typeFilter != null && !typeFilter.equalsIgnoreCase(e.stackType)) {
                continue;
            }
            if (craftableOnly && !e.craftable) {
                continue;
            }
            if (tokens.length > 0 && !matchesTokens(e, tokens)) {
                continue;
            }
            filtered.add(e);
        }

        final boolean asc = "asc".equalsIgnoreCase(sortDir);
        final String sortKey = sortBy == null ? "count" : sortBy.toLowerCase(Locale.ROOT);
        Collections.sort(filtered, new Comparator<AeStackEntry>() {
            @Override
            public int compare(AeStackEntry a, AeStackEntry b) {
                int cmp;
                if ("name".equals(sortKey)) {
                    cmp = safe(a.displayName).compareToIgnoreCase(safe(b.displayName));
                } else if ("flow".equals(sortKey)) {
                    cmp = Double.compare(Math.abs(a.flowPerSec), Math.abs(b.flowPerSec));
                } else {
                    cmp = Long.compare(a.count, b.count);
                }
                if (cmp == 0) {
                    cmp = safe(a.displayName).compareToIgnoreCase(safe(b.displayName));
                }
                return asc ? cmp : -cmp;
            }
        });

        int safeSize = Math.max(10, Math.min(1000, pageSize));
        int safePage = Math.max(1, page);
        int total = filtered.size();
        int from = Math.min(total, (safePage - 1) * safeSize);
        int to = Math.min(total, from + safeSize);
        return new PageSlice(new ArrayList<AeStackEntry>(filtered.subList(from, to)), total, safePage, safeSize);
    }

    private static boolean matchesTokens(AeStackEntry e, String[] tokens) {
        String hay = (safe(e.displayName) + " " + safe(e.enName) + " " + safe(e.modId) + " " + safe(e.regName) + " " + safe(e.key))
            .toLowerCase(Locale.ROOT);
        for (String t : tokens) {
            if (!t.isEmpty() && !hay.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
