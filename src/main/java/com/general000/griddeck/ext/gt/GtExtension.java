package com.general000.griddeck.ext.gt;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.gt.bridge.Gt5uApiProbe;
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.bridge.ItemLinkScanner;
import com.general000.griddeck.ext.gt.service.GtMachineMonitorService;
import com.general000.griddeck.ext.gt.service.GtPowerService;
import com.general000.griddeck.ext.gt.service.GtScannerStore;
import com.google.gson.JsonObject;

/**
 * {@code ext.gt} — Vanilla GTNH 2.9.0 GregTech Power, Machines &amp; Link Scanner Extension.
 * <p>
 * Pure reflection bridge under {@code ext/gt/bridge/}; zero compile-time {@code gregtech.*} or
 * {@code appeng.*} dependencies; zero cross-extension Java imports (soft-integrates with
 * {@code ext.ae} strictly via {@code ae.power.query.v1}).
 */
public final class GtExtension implements GridDeckExtension {

    private static final String POWER_POLL_TASK_ID = "gt_power_poll";
    private static final String SCANNER_FLUSH_TASK_ID = "gt_scanner_flush";
    private static volatile boolean registered = false;

    private GridDeckContext ctx;
    private GtWorldBridge worldBridge;
    private GtPowerService powerService;
    private GtMachineMonitorService machineService;
    private GtScannerStore scannerStore;

    @Override
    public String id() {
        return "gt";
    }

    @Override
    public String displayName() {
        return "GregTech Power & Machines";
    }

    @Override
    public String version() {
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.singleton("ae.power.query.v1");
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.unmodifiableSet(
            new LinkedHashSet<String>(Arrays.asList("gt.power", "gt.machines", "gt.scanner")));
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.gt.power.read");
        caps.add("ext.gt.machines.read");
        caps.add("ext.gt.machines.control");
        caps.add("ext.gt.scanner.read");
        caps.add("ext.gt.scanner.write");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        if (reg != null && reg.isServerOnlyMode()) {
            return;
        }
        if (!registered) {
            registered = true;
            reg.registerItem(new ItemLinkScanner(), "link_scanner");
        }
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.worldBridge = Gt5uApiProbe.createBridge(ctx.assets(), ctx.logger());
        ctx.reportBridgeHealth(
            "gt5u",
            worldBridge.getHealthStatus(),
            worldBridge.getDetectedVersion(),
            worldBridge.getHealthDetail());
        this.powerService = new GtPowerService(ctx, worldBridge);
        this.machineService = new GtMachineMonitorService(ctx, worldBridge);
        this.scannerStore = new GtScannerStore(ctx, worldBridge);

        // Attach in-game ItemLinkScanner listener (skip when custom item was suppressed by serverOnlyMode)
        if (!ctx.isServerOnlyMode()) {
            final GtScannerStore storeRef = this.scannerStore;
            ItemLinkScanner.setListener(new ItemLinkScanner.ScanListener() {
                @Override
                public ItemLinkScanner.ScanOutcome onBlockScanned(String playerName, int dim, int x, int y, int z) {
                    GtScannerStore.InGameScanResult res = storeRef.recordInGameScan(playerName, dim, x, y, z);
                    if (res == null || !res.ok || res.bookmark == null) {
                        return new ItemLinkScanner.ScanOutcome(
                            false, false, "", "other", res != null ? res.message : "扫描失败");
                    }
                    return new ItemLinkScanner.ScanOutcome(
                        true, res.updated, res.bookmark.label, res.bookmark.category, res.message);
                }

                @Override
                public int getBookmarkCountForPlayer(String playerName) {
                    return storeRef.countForOwner(playerName);
                }

                @Override
                public int getTotalBookmarkCount() {
                    return storeRef.totalCount();
                }
            });
        }

        // Periodic background sampler so power history warms up automatically (hibernates at 0 sessions or when paused)
        ctx.scheduleAsync(POWER_POLL_TASK_ID, () -> {
            GtPowerService ps = this.powerService;
            if (ps == null) {
                return;
            }
            if (ctx.isScanningPaused()) {
                return;
            }
            if (ctx.sessions() != null && ctx.sessions().activeSessionCount() == 0) {
                return;
            }
            ps.pollSampleIfIdle();
        }, 10_000L);

        // Async dirty-flag flush for in-game Link Scanner bookmarks (never blocks server main thread)
        ctx.scheduleAsync(SCANNER_FLUSH_TASK_ID, () -> {
            GtScannerStore store = this.scannerStore;
            if (store != null) {
                store.flushIfDirty();
            }
        }, 5_000L);

        // ---- Public Cross-Extension Contracts ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                Map<String, Object> power = powerService.getSnapshot(null, null, null, true, "OP", "");
                Map<String, Object> machines = machineService.listMachines(null, "all", null, false, null, true, "OP", "");
                Map<String, Object> summary = new LinkedHashMap<String, Object>();
                summary.put("gtAvailable", Boolean.valueOf(worldBridge.isGtAvailable()));
                Object lscObj = power.get("lsc");
                if (lscObj instanceof Map) {
                    summary.put("lscs", ((Map<?, ?>) lscObj).get("count"));
                }
                Object batObj = power.get("batteryBuffers");
                if (batObj instanceof Map) {
                    summary.put("batteryBuffers", ((Map<?, ?>) batObj).get("count"));
                }
                summary.put("machines", machines.get("total"));
                summary.put("bookmarks", Integer.valueOf(scannerStore.totalCount()));
                return CompletableFuture.completedFuture(ContractResult.ok(summary));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("power.query", 1, ExecutionMode.ASYNC, payload -> {
            try {
                String owner = null;
                String bridgeId = null;
                String actor = null;
                String role = null;
                String guestOwner = null;
                boolean isOp = false;
                boolean includeHistory = false;
                if (payload instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) payload;
                    Object o = m.get("owner");
                    if (o != null) owner = String.valueOf(o);
                    Object b = m.get("bridgeId");
                    if (b != null) bridgeId = String.valueOf(b);
                    Object a = m.get("actor");
                    if (a != null) actor = String.valueOf(a);
                    Object r = m.get("role");
                    if (r != null) role = String.valueOf(r);
                    Object go = m.get("guestOwner");
                    if (go != null) guestOwner = String.valueOf(go);
                    Object opObj = m.get("op");
                    if (opObj instanceof Boolean) isOp = ((Boolean) opObj).booleanValue();
                    Object ih = m.get("includeHistory");
                    if (ih instanceof Boolean) includeHistory = ((Boolean) ih).booleanValue();
                } else if (payload instanceof String) {
                    owner = (String) payload;
                    actor = owner;
                }
                if (actor == null && owner != null) {
                    actor = owner;
                }
                Map<String, Object> snap = powerService.getSnapshot(
                    owner, actor, bridgeId, isOp, role != null ? role : (isOp ? "OP" : "OWNER"), guestOwner);
                if (includeHistory) {
                    snap.put("history", powerService.snapshotHistoryPoints(GtPowerService.HISTORY_CAPACITY));
                }
                return CompletableFuture.completedFuture(ContractResult.ok(snap));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("POWER_QUERY_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("machines.summary", 1, ExecutionMode.ASYNC, payload -> {
            try {
                String actor = null;
                String role = null;
                String guestOwner = null;
                boolean isOp = false;
                if (payload instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) payload;
                    Object a = m.get("actor");
                    if (a == null) a = m.get("owner");
                    if (a != null) actor = String.valueOf(a);
                    Object r = m.get("role");
                    if (r != null) role = String.valueOf(r);
                    Object go = m.get("guestOwner");
                    if (go != null) guestOwner = String.valueOf(go);
                    Object opObj = m.get("op");
                    if (opObj instanceof Boolean) isOp = ((Boolean) opObj).booleanValue();
                }
                Map<String, Object> summary = machineService.getMachinesSummary(
                    actor, isOp, role != null ? role : (isOp ? "OP" : "OWNER"), guestOwner);
                return CompletableFuture.completedFuture(ContractResult.ok(summary));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(
                    ContractResult.error("MACHINES_SUMMARY_FAILED", e.getMessage()));
            }
        });

        // ---- Power RPC Handlers ----
        ctx.registerHandler("power.snapshot", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String requestedOwner = op ? JsonParams.str(obj, "owner") : null;
            String bridgeId = JsonParams.str(obj, "bridgeId");
            if (bridgeId != null && !bridgeId.trim().isEmpty() && !ctx.canAccessNetwork(sid, bridgeId.trim(), false)) {
                throw new SecurityException("无权访问指定的 AE 网络: " + bridgeId);
            }
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return powerService.getSnapshot(requestedOwner, user, bridgeId, op, role, guestOwner);
        });

        ctx.registerHandler("power.history", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            int limit = JsonParams.intVal(obj, "limit", GtPowerService.HISTORY_CAPACITY);
            return powerService.getHistory(limit);
        });

        // ---- Machines RPC Handlers ----
        ctx.registerHandler("machines.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String query = JsonParams.str(obj, "query");
            String status = JsonParams.str(obj, "status");
            Integer dim = JsonParams.optInt(obj, "dim");
            boolean onlyMulti = JsonParams.boolVal(obj, "onlyMulti", false);
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return machineService.listMachines(query, status, dim, onlyMulti, user, op, role, guestOwner);
        });

        ctx.registerHandler("machines.toggle", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许控制 GT 机器启停");
            }
            JsonObject obj = JsonParams.asObj(payload);
            Integer dim = JsonParams.optInt(obj, "dim");
            Integer x = JsonParams.optInt(obj, "x");
            Integer y = JsonParams.optInt(obj, "y");
            Integer z = JsonParams.optInt(obj, "z");
            Boolean enabled = JsonParams.optBool(obj, "enabled");
            if (dim == null || x == null || y == null || z == null || enabled == null) {
                throw new IllegalArgumentException("machines.toggle 必须提供 dim、x、y、z 和 enabled");
            }
            return machineService.toggleMachine(
                dim.intValue(), x.intValue(), y.intValue(), z.intValue(),
                enabled.booleanValue(), user, op);
        });

        // ---- Link Scanner RPC Handlers ----
        ctx.registerHandler("scanner.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String category = JsonParams.str(obj, "category");
            String query = JsonParams.str(obj, "query");
            Integer dim = JsonParams.optInt(obj, "dim");
            boolean includeLive = JsonParams.boolVal(obj, "includeLive", true);
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return scannerStore.listBookmarks(category, query, dim, includeLive, user, op, role, guestOwner);
        });

        ctx.registerHandler("scanner.add", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许添加或修改扫描书签");
            }
            JsonObject obj = JsonParams.asObj(payload);
            Integer dim = JsonParams.optInt(obj, "dim");
            Integer x = JsonParams.optInt(obj, "x");
            Integer y = JsonParams.optInt(obj, "y");
            Integer z = JsonParams.optInt(obj, "z");
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("scanner.add 必须提供 dim、x、y、z 坐标");
            }
            String label = JsonParams.str(obj, "label");
            if (label == null) label = JsonParams.str(obj, "name");
            String category = JsonParams.str(obj, "category");
            return scannerStore.addBookmark(dim.intValue(), x.intValue(), y.intValue(), z.intValue(),
                label, category, user, op);
        });

        ctx.registerHandler("scanner.rename", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许重命名扫描书签");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            String label = JsonParams.str(obj, "label");
            if (label == null) label = JsonParams.str(obj, "name");
            return scannerStore.renameBookmark(id, label, user, op);
        });

        ctx.registerHandler("scanner.delete", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许删除扫描书签");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            return scannerStore.deleteBookmark(id, user, op);
        });

        ctx.registerHandler("scanner.teleport", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅 OP 管理员允许使用扫描书签传送功能");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            Integer dim = JsonParams.optInt(obj, "dim");
            Integer x = JsonParams.optInt(obj, "x");
            Integer y = JsonParams.optInt(obj, "y");
            Integer z = JsonParams.optInt(obj, "z");
            return scannerStore.teleportToBookmark(id, dim, x, y, z, user, op);
        });
    }

    @Override
    public void onServerStopping() {
        if (scannerStore != null) {
            scannerStore.flush();
        }
    }

    @Override
    public void onDisable() {
        ItemLinkScanner.setListener(null);
        if (ctx != null) {
            ctx.cancelTask(POWER_POLL_TASK_ID);
            ctx.cancelTask(SCANNER_FLUSH_TASK_ID);
            ctx = null;
        }
        if (powerService != null) {
            powerService.shutdown();
            powerService = null;
        }
        if (scannerStore != null) {
            scannerStore.flush();
            scannerStore = null;
        }
        machineService = null;
        worldBridge = null;
    }

    // ---- Session helpers ----

    private static String resolveRole(GridDeckContext ctx, String sid, boolean op) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            if (ctx.sessions().isGuest(sid)) return "GUEST";
            String r = ctx.sessions().getRole(sid);
            if (r != null && !r.trim().isEmpty()) return r.trim();
        }
        return op ? "OP" : "OWNER";
    }

    private static String resolveGuestOwner(GridDeckContext ctx, String sid) {
        if (ctx != null && ctx.sessions() != null && sid != null) {
            String go = ctx.sessions().getGuestOwner(sid);
            if (go != null) return go.trim();
        }
        return "";
    }
}
