package com.general000.griddeck.ext.dh;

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
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.dh.bridge.DhBridge;
import com.general000.griddeck.ext.dh.bridge.DhReflectBridge;
import com.general000.griddeck.ext.dh.service.DhOpsService;
import com.google.gson.JsonObject;

/**
 * {@code ext.dh} — Distant Horizons Server Ops &amp; 59-Dim SQLite Diagnostics Extension.
 * <p>
 * Auto-activates only when Forge mod {@code distanthorizons} is present (otherwise sleeps in
 * {@code WAITING_DEP} with zero tick cost). All RPCs are strictly {@link AccessMode#ADMIN_OP}.
 */
public final class DhExtension implements GridDeckExtension {

    public static final String SQLITE_REFRESH_TASK_ID = "dh_sqlite_refresh";

    private final DhBridge injectedBridge;
    private GridDeckContext ctx;
    private DhBridge bridge;
    private DhOpsService opsService;

    /** Standard no-arg constructor used by {@code ServiceLoader}. */
    public DhExtension() {
        this(null);
    }

    /** Constructor allowing unit tests to inject a mock {@link DhBridge}. */
    public DhExtension(DhBridge injectedBridge) {
        this.injectedBridge = injectedBridge;
    }

    @Override
    public String id() {
        return "dh";
    }

    @Override
    public String displayName() {
        return "Distant Horizons 远景运维";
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
    public Set<String> requiredMods() {
        return Collections.singleton("distanthorizons");
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.dh.ops");
        caps.add("ext.dh.pregen");
        caps.add("ext.dh.sqlite");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bridge = this.injectedBridge != null ? this.injectedBridge : new DhReflectBridge(ctx.logger());
        ctx.reportBridgeHealth(
            "distanthorizons",
            this.bridge.getHealthStatus(),
            this.bridge.getDetectedVersion(),
            this.bridge.getHealthDetail());

        final DhOpsService svc = new DhOpsService(ctx, this.bridge);
        // Enable Core async worker synchronously in onEnable() so requests never leak onto ForkJoinPool.commonPool()
        svc.setAsyncWorkerEnabled(true);
        this.opsService = svc;

        // Cooperative async worker on Core's shared daemon pool (zero raw threads, zero tick cost)
        ctx.scheduleAsync(SQLITE_REFRESH_TASK_ID, new Runnable() {
            @Override
            public void run() {
                svc.runScheduledSqliteRefreshIfNeeded();
            }
        }, 500L);

        // Ops Refresh contract for Admin Console "Refresh All Extensions"
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                svc.invalidateSqliteCache();
                Map<String, Object> summary = new LinkedHashMap<String, Object>();
                summary.put("dhAvailable", Boolean.valueOf(bridge.isDhAvailable()));
                summary.put("healthStatus", bridge.getHealthStatus());
                summary.put("version", bridge.getDetectedVersion());
                summary.put("sqliteCacheInvalidated", Boolean.TRUE);
                return CompletableFuture.completedFuture(ContractResult.ok(summary));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("DH_REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- OP-Only WS RPC Handlers ----

        ctx.registerHandler("overview", AccessMode.ADMIN_OP, (sid, user, op, payload) ->
            svc.getOverview(sid, user, op));

        ctx.registerHandler("sqlite", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            boolean force = JsonParams.boolVal(obj, "force", false);
            return svc.getSqliteSummary(sid, user, op, force);
        });

        ctx.registerHandler("pregen.start", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String dimension = JsonParams.str(obj, "dimension");
            if (dimension == null) {
                dimension = JsonParams.str(obj, "dim");
            }
            if (dimension == null) {
                throw new IllegalArgumentException("pregen.start requires dimension, x, z, and chunkRadius");
            }
            Integer x = JsonParams.optInt(obj, "x");
            Integer z = JsonParams.optInt(obj, "z");
            Integer chunkRadius = JsonParams.optInt(obj, "chunkRadius");
            if (chunkRadius == null) {
                chunkRadius = JsonParams.optInt(obj, "radius");
            }
            if (x == null || z == null || chunkRadius == null) {
                throw new IllegalArgumentException("pregen.start requires integer x, z, and chunkRadius");
            }
            return svc.startPregen(sid, user, op, dimension, x.intValue(), z.intValue(), chunkRadius.intValue());
        });

        ctx.registerHandler("pregen.stop", AccessMode.ADMIN_OP, (sid, user, op, payload) ->
            svc.stopPregen(sid, user, op));

        ctx.registerHandler("config.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String key = JsonParams.str(obj, "key");
            String value = JsonParams.str(obj, "value");
            if (key == null || value == null) {
                throw new IllegalArgumentException("config.set requires key and value");
            }
            return svc.setConfig(sid, user, op, key, value);
        });
    }

    @Override
    public void onDisable() {
        if (this.ctx != null) {
            this.ctx.cancelTask(SQLITE_REFRESH_TASK_ID);
            this.ctx = null;
        }
        if (this.opsService != null) {
            this.opsService.setAsyncWorkerEnabled(false);
            this.opsService.invalidateSqliteCache();
            this.opsService = null;
        }
        this.bridge = null;
    }
}
