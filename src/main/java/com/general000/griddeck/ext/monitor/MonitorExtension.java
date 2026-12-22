package com.general000.griddeck.ext.monitor;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.monitor.service.MonitorBindingService;
import com.google.gson.JsonElement;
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
        return "2.0.0-alpha.3";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> optional() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(
            Arrays.asList(MonitorBindingService.CONTRACT_AE_STORAGE, MonitorBindingService.CONTRACT_GT_POWER)));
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

        // Background telemetry sampler (only samples when bindings exist)
        ctx.scheduleAsync(SAMPLE_TASK_ID, () -> {
            MonitorBindingService svc = this.bindingService;
            if (svc != null) {
                svc.sampleAllBindings();
            }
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
        ctx.registerHandler("list", (sid, user, op, payload) -> bindingService.listBindings());

        ctx.registerHandler("save", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            String name = str(obj, "name");
            if (name == null) name = str(obj, "label");
            String sourceType = str(obj, "sourceType");
            String bridgeId = str(obj, "bridgeId");
            String targetKey = str(obj, "targetKey");
            String chartType = str(obj, "chartType");
            String unit = str(obj, "unit");
            double targetValue = doubleVal(obj, "targetValue", 0.0D);
            return bindingService.saveBinding(
                id, name, sourceType, bridgeId, targetKey, chartType, unit, targetValue, user, op);
        });

        ctx.registerHandler("delete", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            return bindingService.deleteBinding(id, user, op);
        });

        ctx.registerHandler("preview", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String id = str(obj, "id");
            boolean forceSample = boolVal(obj, "refresh", false);
            return bindingService.previewBinding(id, forceSample);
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

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static double doubleVal(JsonObject obj, String key, double def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsDouble();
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
}
