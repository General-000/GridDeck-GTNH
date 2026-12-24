package com.general000.griddeck.ext.gt.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtMachineEntry;
import com.general000.griddeck.ext.gt.model.GtMachineScanResult;

/**
 * Pure-Java GregTech machine monitoring &amp; remote enable/disable service.
 * Filters loaded singleblock and multiblock machines by query, status, dimension, and multiblock flag.
 */
public final class GtMachineMonitorService {

    public static final long DEFAULT_SCAN_CACHE_TTL_MS = 3_000L;

    private static final Comparator<GtMachineEntry> MACHINE_SORT = new Comparator<GtMachineEntry>() {
        @Override
        public int compare(GtMachineEntry a, GtMachineEntry b) {
            int sa = statusPriority(a.status);
            int sb = statusPriority(b.status);
            if (sa != sb) return Integer.compare(sa, sb);
            if (a.multiblock != b.multiblock) return a.multiblock ? -1 : 1;
            String na = a.name != null ? a.name : "";
            String nb = b.name != null ? b.name : "";
            int nc = na.compareToIgnoreCase(nb);
            if (nc != 0) return nc;
            if (a.dim != b.dim) return Integer.compare(a.dim, b.dim);
            if (a.x != b.x) return Integer.compare(a.x, b.x);
            if (a.y != b.y) return Integer.compare(a.y, b.y);
            return Integer.compare(a.z, b.z);
        }
    };

    private final GridDeckContext ctx;
    private final GtWorldBridge bridge;
    private final LongSupplier clockMs;
    private final long scanCacheTtlMs;

    private final Object scanCacheLock = new Object();
    private GtMachineScanResult cachedScan;
    private long cachedScanAtMs = 0L;

    public GtMachineMonitorService(GridDeckContext ctx, GtWorldBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis, DEFAULT_SCAN_CACHE_TTL_MS);
    }

    public GtMachineMonitorService(GridDeckContext ctx, GtWorldBridge bridge, LongSupplier clockMs, long scanCacheTtlMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
        this.scanCacheTtlMs = Math.max(0L, scanCacheTtlMs);
    }

    public Map<String, Object> listMachines(String query, String status, Integer dim, boolean onlyMulti) throws Exception {
        return listMachines(query, status, dim, onlyMulti, null, true, "OP", "");
    }

    public Map<String, Object> listMachines(String query, String status, Integer dim, boolean onlyMulti,
        String actor, boolean isOp, String role, String guestOwner) throws Exception {
        long t0 = System.nanoTime();
        GtMachineScanResult scan = getOrScanMachines();
        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "gt.machines", elapsedNs);

        String effectiveOwner = resolveEffectiveOwner(actor, isOp, role, guestOwner);
        String normalizedStatus = normalizeStatus(status);
        String q = (query != null && !query.trim().isEmpty()) ? query.trim().toLowerCase(Locale.ROOT) : null;

        int visibleTotal = 0;
        int activeCount = 0;
        int idleCount = 0;
        int issueCount = 0;
        int disabledCount = 0;
        int multiCount = 0;
        Set<Integer> dims = new TreeSet<Integer>();
        List<GtMachineEntry> filtered = new ArrayList<GtMachineEntry>();

        for (int i = 0; i < scan.machines.size(); i++) {
            GtMachineEntry m = scan.machines.get(i);
            if (m == null) continue;
            if (!canAccessOwner(m.owner, effectiveOwner, isOp)) continue;
            visibleTotal++;
            dims.add(Integer.valueOf(m.dim));
            if (m.multiblock) multiCount++;
            String st = normalizeMachineStatus(m.status);
            if ("active".equals(st)) activeCount++;
            else if ("issue".equals(st)) issueCount++;
            else if ("disabled".equals(st)) disabledCount++;
            else idleCount++;

            if (onlyMulti && !m.multiblock) continue;
            if (dim != null && m.dim != dim.intValue()) continue;
            if (!"all".equals(normalizedStatus) && !normalizedStatus.equals(st)) continue;
            if (q != null && !matchesQuery(m, q)) continue;

            filtered.add(m);
        }

        ctx.recordCacheCount("machines", visibleTotal);
        Collections.sort(filtered, MACHINE_SORT);

        Map<String, Object> counts = new LinkedHashMap<String, Object>();
        counts.put("all", Integer.valueOf(visibleTotal));
        counts.put("active", Integer.valueOf(activeCount));
        counts.put("idle", Integer.valueOf(idleCount));
        counts.put("issue", Integer.valueOf(issueCount));
        counts.put("disabled", Integer.valueOf(disabledCount));
        counts.put("multiblock", Integer.valueOf(multiCount));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("gtAvailable", Boolean.valueOf(scan.gtAvailable));
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("total", Integer.valueOf(visibleTotal));
        out.put("filtered", Integer.valueOf(filtered.size()));
        out.put("scannedTileEntities", Integer.valueOf(scan.scannedTileEntities));
        out.put("truncated", Boolean.valueOf(scan.truncated));
        out.put("counts", counts);
        out.put("dimensions", new ArrayList<Integer>(dims));
        out.put("machines", filtered);
        return out;
    }

    /**
     * Summary contract backing {@code gt.machines.summary.v1} (3s TTL cached, filtered by owner when non-OP).
     */
    public Map<String, Object> getMachinesSummary(String actor, boolean isOp, String role, String guestOwner)
        throws Exception {
        GtMachineScanResult scan = getOrScanMachines();
        String effectiveOwner = resolveEffectiveOwner(actor, isOp, role, guestOwner);

        int total = 0;
        int running = 0;
        int idle = 0;
        int disabled = 0;
        int issues = 0;

        for (int i = 0; i < scan.machines.size(); i++) {
            GtMachineEntry m = scan.machines.get(i);
            if (m == null) continue;
            if (!canAccessOwner(m.owner, effectiveOwner, isOp)) continue;
            total++;
            String st = normalizeMachineStatus(m.status);
            if ("active".equals(st)) running++;
            else if ("issue".equals(st)) issues++;
            else if ("disabled".equals(st)) disabled++;
            else idle++;
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("gtAvailable", Boolean.valueOf(scan.gtAvailable));
        out.put("total", Integer.valueOf(total));
        out.put("running", Integer.valueOf(running));
        out.put("idle", Integer.valueOf(idle));
        out.put("disabled", Integer.valueOf(disabled));
        out.put("abnormalMachines", Integer.valueOf(issues));
        out.put("machineIssues", Integer.valueOf(issues));
        out.put("issues", Integer.valueOf(issues));
        return out;
    }

    public Map<String, Object> toggleMachine(int dim, int x, int y, int z, boolean enabled,
        String actor, boolean isOp) throws Exception {
        if (y < 0 || y > 255) {
            throw new IllegalArgumentException("Y 坐标必须在 0..255 范围内");
        }
        GtActionResult res = ctx.runOnMainThread(
            () -> bridge.toggleMachine(dim, x, y, z, enabled, actor, isOp)).get(4, TimeUnit.SECONDS);
        if (res == null) {
            res = GtActionResult.error("internal_error", "机器启停无返回结果");
        }
        if (res.ok) {
            invalidateScanCache();
        }
        if (ctx.logger() != null) {
            ctx.logger().info("[ext.gt] machines.toggle actor={} op={} target=D{}({},{},{}) enabled={} ok={} code={}",
                actor, Boolean.valueOf(isOp), Integer.valueOf(dim), Integer.valueOf(x),
                Integer.valueOf(y), Integer.valueOf(z), Boolean.valueOf(enabled),
                Boolean.valueOf(res.ok), res.code);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code != null ? res.code : (res.ok ? "ok" : "error"));
        out.put("message", res.message != null ? res.message : "");
        out.put("dim", Integer.valueOf(dim));
        out.put("x", Integer.valueOf(x));
        out.put("y", Integer.valueOf(y));
        out.put("z", Integer.valueOf(z));
        out.put("enabled", Boolean.valueOf(res.ok ? res.enabled : enabled));
        out.put("status", res.status != null ? res.status : "");
        return out;
    }

    public void invalidateScanCache() {
        synchronized (scanCacheLock) {
            cachedScan = null;
            cachedScanAtMs = 0L;
        }
    }

    private GtMachineScanResult getOrScanMachines() throws Exception {
        long nowMs = clockMs.getAsLong();
        if (scanCacheTtlMs > 0L) {
            synchronized (scanCacheLock) {
                if (cachedScan != null && (nowMs - cachedScanAtMs) >= 0L && (nowMs - cachedScanAtMs) < scanCacheTtlMs) {
                    return cachedScan;
                }
            }
        }
        GtMachineScanResult scan = ctx.runOnMainThread(() -> bridge.scanMachines()).get(4, TimeUnit.SECONDS);
        if (scan == null) {
            scan = new GtMachineScanResult();
        }
        if (scanCacheTtlMs > 0L) {
            synchronized (scanCacheLock) {
                cachedScan = scan;
                cachedScanAtMs = clockMs.getAsLong();
            }
        }
        return scan;
    }

    private static String resolveEffectiveOwner(String actor, boolean isOp, String role, String guestOwner) {
        if (isOp) {
            return "";
        }
        if ("GUEST".equalsIgnoreCase(role != null ? role.trim() : "")) {
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return actor != null ? actor.trim() : "";
    }

    private static boolean canAccessOwner(String resourceOwner, String effectiveOwner, boolean isOp) {
        if (isOp) {
            return true;
        }
        return resourceOwner != null && !resourceOwner.trim().isEmpty()
            && effectiveOwner != null && !effectiveOwner.trim().isEmpty()
            && resourceOwner.trim().equalsIgnoreCase(effectiveOwner.trim());
    }

    private static boolean matchesQuery(GtMachineEntry m, String q) {
        if (contains(m.name, q)) return true;
        if (contains(m.enName, q)) return true;
        if (contains(m.owner, q)) return true;
        if (contains(m.shutDownReason, q)) return true;
        if (contains(m.recipeMessage, q)) return true;
        if (contains(m.id, q)) return true;
        if (String.valueOf(m.metaTileId).contains(q)) return true;
        String coords = m.x + "," + m.y + "," + m.z;
        return coords.contains(q);
    }

    private static boolean contains(String s, String q) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(q);
    }

    private static String normalizeStatus(String status) {
        if (status == null || status.trim().isEmpty()) return "all";
        String s = status.trim().toLowerCase(Locale.ROOT);
        if ("active".equals(s) || "running".equals(s)) return "active";
        if ("idle".equals(s)) return "idle";
        if ("issue".equals(s) || "error".equals(s) || "warning".equals(s)) return "issue";
        if ("disabled".equals(s) || "paused".equals(s)) return "disabled";
        return "all";
    }

    private static String normalizeMachineStatus(String status) {
        if ("active".equals(status) || "idle".equals(status) || "issue".equals(status) || "disabled".equals(status)) {
            return status;
        }
        return "idle";
    }

    private static int statusPriority(String status) {
        if ("issue".equals(status)) return 0;
        if ("active".equals(status)) return 1;
        if ("idle".equals(status)) return 2;
        if ("disabled".equals(status)) return 3;
        return 4;
    }
}
