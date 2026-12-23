package com.general000.griddeck.ext.dh;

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
import com.general000.griddeck.ext.dh.bridge.DhBridge;
import com.general000.griddeck.ext.dh.bridge.DhReflectBridge;
import com.general000.griddeck.ext.dh.service.DhOpsService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.dh} — Distant Horizons Server Ops &amp; 59-Dim SQLite Diagnostics Extension.
 * <p>
 * Auto-activates only when Forge mod {@code distanthorizons} is present (otherwise sleeps in
 * {@code WAITING_DEP} with zero tick cost). All RPCs are strictly OP-only and non-guest.
 */
public final class DhExtension implements GridDeckExtension {

    private static final String SQLITE_REFRESH_TASK_ID = "dh_sqlite_refresh";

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
        return "1.0.0";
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
        this.opsService = svc;

        // Cooperative async worker on Core's shared daemon pool (zero raw threads, zero tick cost)
        ctx.scheduleAsync(SQLITE_REFRESH_TASK_ID, new Runnable() {
            @Override
            public void run() {
                svc.setAsyncWorkerEnabled(true);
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

        ctx.registerHandler("overview", (sid, user, op, payload) ->
            svc.getOverview(sid, user, op));

        ctx.registerHandler("sqlite", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            boolean force = boolVal(obj, "force", false);
            return svc.getSqliteSummary(sid, user, op, force);
        });

        ctx.registerHandler("pregen.start", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String dimension = str(obj, "dimension");
            if (dimension == null) {
                dimension = str(obj, "dim");
            }
            if (dimension == null) {
                throw new IllegalArgumentException("pregen.start requires dimension, x, z, and chunkRadius");
            }
            Integer x = optInt(obj, "x");
            Integer z = optInt(obj, "z");
            Integer chunkRadius = optInt(obj, "chunkRadius");
            if (chunkRadius == null) {
                chunkRadius = optInt(obj, "radius");
            }
            if (x == null || z == null || chunkRadius == null) {
                throw new IllegalArgumentException("pregen.start requires integer x, z, and chunkRadius");
            }
            return svc.startPregen(sid, user, op, dimension, x.intValue(), z.intValue(), chunkRadius.intValue());
        });

        ctx.registerHandler("pregen.stop", (sid, user, op, payload) ->
            svc.stopPregen(sid, user, op));

        ctx.registerHandler("config.set", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String key = str(obj, "key");
            String value = str(obj, "value");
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

    // ---- JSON payload helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return obj.get(key).getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return def;
        }
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            return null;
        }
    }
}
