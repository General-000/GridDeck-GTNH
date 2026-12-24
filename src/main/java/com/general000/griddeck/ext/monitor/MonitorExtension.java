package com.general000.griddeck.ext.monitor;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.monitor.service.MonitorBindingService;
import com.google.gson.JsonObject;

/**
 * {@code ext.monitor} — Pure Vanilla GTNH 2.9.0 Web Telemetry Monitor Slot Binding &amp; Read-Only Chart Preview.
 * <p>
 * Zero in-world blocks/TESRs (zero client crash risk), zero external mod dependencies, and zero cross-extension
 * Java imports. Queries {@code ae.storage.query.v1} and {@code gt.power.query.v1} strictly via {@code ctx.contracts()}.
 */
public final class MonitorExtension implements GridDeckExtension {

    public static final String SAMPLE_TASK_ID = "monitor_sample";
    public static final long SAMPLE_PERIOD_MS = 10_000L;

    private GridDeckContext ctx;
    private MonitorBindingService bindingService;

    @Override
    public String id() {
        return "monitor";
    }

    @Override
    public String displayName() {
        return "Telemetry Monitor";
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
        return Collections.unmodifiableSet(new LinkedHashSet<String>(
            Arrays.asList(
                MonitorBindingService.CONTRACT_AE_STORAGE,
                MonitorBindingService.CONTRACT_AE_STORAGE_BATCH,
                MonitorBindingService.CONTRACT_GT_POWER)));
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("monitor.bindings");
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("ext.monitor.read");
        caps.add("ext.monitor.write");
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.ctx = ctx;
        this.bindingService = new MonitorBindingService(ctx);

        // Background telemetry sampler (pauses on zero sessions or scanningPaused)
        ctx.scheduleAsync(SAMPLE_TASK_ID, () -> {
            MonitorBindingService svc = this.bindingService;
            if (svc == null) {
                return;
            }
            if (ctx.isScanningPaused()) {
                return;
            }
            if (ctx.sessions() != null && ctx.sessions().activeSessionCount() == 0) {
                return;
            }
            svc.sampleAllBindings();
        }, SAMPLE_PERIOD_MS);

        // ---- Cross-Extension Contract: monitor.ops.refresh.v1 ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                return CompletableFuture.completedFuture(ContractResult.ok(bindingService.refreshOps()));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        // ---- WebSocket RPC Handlers (ext.monitor.*) ----
        ctx.registerHandler("list", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return bindingService.listBindings(user, op, role, guestOwner);
        });

        ctx.registerHandler("save", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许创建或修改监控绑定");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            String name = JsonParams.str(obj, "name");
            if (name == null) name = JsonParams.str(obj, "label");
            String sourceType = JsonParams.str(obj, "sourceType");
            String bridgeId = JsonParams.str(obj, "bridgeId");
            if (bridgeId != null && !bridgeId.trim().isEmpty() && !ctx.canAccessNetwork(sid, bridgeId.trim(), false)) {
                throw new SecurityException("无权访问指定的 AE 网络: " + bridgeId);
            }
            String targetKey = JsonParams.str(obj, "targetKey");
            String chartType = JsonParams.str(obj, "chartType");
            String unit = JsonParams.str(obj, "unit");
            double targetValue = JsonParams.doubleVal(obj, "targetValue", 0.0D);
            return bindingService.saveBinding(
                id, name, sourceType, bridgeId, targetKey, chartType, unit, targetValue, user, op);
        });

        ctx.registerHandler("delete", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (ctx.sessions() != null && sid != null && ctx.sessions().isGuest(sid)) {
                throw new SecurityException("访客会话不允许删除监控绑定");
            }
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            return bindingService.deleteBinding(id, user, op);
        });

        ctx.registerHandler("preview", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String id = JsonParams.str(obj, "id");
            boolean forceSample = JsonParams.boolVal(obj, "refresh", false);
            String role = resolveRole(ctx, sid, op);
            String guestOwner = resolveGuestOwner(ctx, sid);
            return bindingService.previewBinding(id, forceSample, user, op, role, guestOwner);
        });
    }

    @Override
    public void onServerStopping() {
        if (bindingService != null) {
            bindingService.flush();
        }
    }

    @Override
    public void onDisable() {
        if (ctx != null) {
            ctx.cancelTask(SAMPLE_TASK_ID);
            ctx = null;
        }
        if (bindingService != null) {
            bindingService.shutdown();
            bindingService = null;
        }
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
