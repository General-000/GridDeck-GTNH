package com.general000.griddeck.ext.gt;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.ext.gt.bridge.Gt5uApiProbe;
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.bridge.ItemLinkScanner;
import com.general000.griddeck.ext.gt.service.GtMachineMonitorService;
import com.general000.griddeck.ext.gt.service.GtPowerService;
import com.general000.griddeck.ext.gt.service.GtScannerStore;
import com.google.gson.JsonElement;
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
        return "2.0.0-alpha.2";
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

        // Periodic background sampler so power history warms up automatically (skips when panel actively polls)
        ctx.scheduleAsync(POWER_POLL_TASK_ID, () -> {
            GtPowerService ps = this.powerService;
            if (ps != null) {
                ps.pollSampleIfIdle();
            }
        }, 10_000L);

        // ---- Public Cross-Extension Contracts ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                Map<String, Object> power = powerService.getSnapshot(null, null, null);
                Map<String, Object> machines = machineService.listMachines(null, "all", null, false);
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
                boolean includeHistory = false;
                if (payload instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) payload;
                    Object o = m.get("owner");
                    if (o != null) owner = String.valueOf(o);
                    Object b = m.get("bridgeId");
                    if (b != null) bridgeId = String.valueOf(b);
                    Object ih = m.get("includeHistory");
                    if (ih instanceof Boolean) includeHistory = ((Boolean) ih).booleanValue();
                } else if (payload instanceof String) {
                    owner = (String) payload;
                }
                Map<String, Object> snap = powerService.getSnapshot(owner, null, bridgeId);
                if (includeHistory) {
                    snap.put("history", powerService.snapshotHistoryPoints(GtPowerService.HISTORY_CAPACITY));
                }
                return CompletableFuture.completedFuture(ContractResult.ok(snap));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("POWER_QUERY_FAILED", e.getMessage()));
            }
        });

        // ---- Power RPC Handlers ----
        ctx.registerHandler("power.snapshot", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String owner = str(obj, "owner");
            String bridgeId = str(obj, "bridgeId");
            return powerService.getSnapshot(owner, user, bridgeId);
        });

        ctx.registerHandler("power.history", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            int limit = intVal(obj, "limit", GtPowerService.HISTORY_CAPACITY);
            return powerService.getHistory(limit);
        });

        // ---- Machines RPC Handlers ----
        ctx.registerHandler("machines.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String query = str(obj, "query");
            String status = str(obj, "status");
            Integer dim = optInt(obj, "dim");
            boolean onlyMulti = boolVal(obj, "onlyMulti", false);
            return machineService.listMachines(query, status, dim, onlyMulti);
        });

        ctx.registerHandler("machines.toggle", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Integer dim = optInt(obj, "dim");
            Integer x = optInt(obj, "x");
            Integer y = optInt(obj, "y");
            Integer z = optInt(obj, "z");
            Boolean enabled = optBool(obj, "enabled");
            if (dim == null || x == null || y == null || z == null || enabled == null) {
                throw new IllegalArgumentException("machines.toggle 必须提供 dim、x、y、z 和 enabled");
            }
            return machineService.toggleMachine(
                dim.intValue(), x.intValue(), y.intValue(), z.intValue(),
                enabled.booleanValue(), user, op);
        });

        // ---- Link Scanner RPC Handlers ----
        ctx.registerHandler("scanner.list", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String category = str(obj, "category");
            String query = str(obj, "query");
            Integer dim = optInt(obj, "dim");
            boolean includeLive = boolVal(obj, "includeLive", true);
            return scannerStore.listBookmarks(category, query, dim, includeLive);
        });

        ctx.registerHandler("scanner.add", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Integer dim = optInt(obj, "dim");
            Integer x = optInt(obj, "x");
            Integer y = optInt(obj, "y");
            Integer z = optInt(obj, "z");
            if (dim == null || x == null || y == null || z == null) {
                throw new IllegalArgumentException("scanner.add 必须提供 dim、x、y、z 坐标");
            }
            String label = str(obj, "label");
            if (label == null) label = str(obj, "name");
            String category = str(obj, "category");
            return scannerStore.addBookmark(dim.intValue(), x.intValue(), y.intValue(), z.intValue(),
                label, category, user);
        });

        ctx.registerHandler("scanner.rename", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            String label = str(obj, "label");
            if (label == null) label = str(obj, "name");
            return scannerStore.renameBookmark(id, label, user, op);
        });

        ctx.registerHandler("scanner.delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            return scannerStore.deleteBookmark(id, user, op);
        });

        ctx.registerHandler("scanner.teleport", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            Integer dim = optInt(obj, "dim");
            Integer x = optInt(obj, "x");
            Integer y = optInt(obj, "y");
            Integer z = optInt(obj, "z");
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

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            return null;
        }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Boolean.valueOf(obj.get(key).getAsBoolean());
        } catch (Exception e) {
            return null;
        }
    }
}
