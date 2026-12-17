package com.general000.griddeck.ext.example;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Reference P0 extension verifying the full Core platform pipeline:
 * - preInit block registration retained when disabled (V6)
 * - Dynamic tier parameters (INT, FLOAT, BOOL, STRING) + active reportScale() (V2)
 * - Text RPC, binary compressed/uncompressed frames, and zero-subscriber hibernation (V1)
 * - Cross-extension contracts: example.echo.v1 (MAIN_THREAD) & example.slow.v1 (ASYNC) (V3)
 */
public final class ExampleExtension implements GridDeckExtension {

    private static final byte OP_TELEMETRY = 0x01;
    private static final byte OP_ECHO_BIN = 0x02;

    private GridDeckContext ctx;
    private final AtomicInteger pushCounter = new AtomicInteger(0);

    @Override
    public String id() {
        return "example";
    }

    @Override
    public String displayName() {
        return "Example Platform Demo";
    }

    @Override
    public String version() {
        return "1.0.0";
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        reg.registerBlock(new BlockExampleBeacon(reg), "example_beacon");
    }

    @Override
    public void onEnable(final GridDeckContext ctx) {
        this.ctx = ctx;

        // 1. Register dynamic tier parameters (INT, FLOAT, BOOL, STRING)
        ctx.tiers().registerParams(Arrays.asList(
            ParamDescriptor.builder("pushMs", "示例推送周期 (ms)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(4000), Integer.valueOf(1500), Integer.valueOf(500))
                .range(500, 10000)
                .build(),
            ParamDescriptor.builder("rateScale", "浮点采样倍率", ParamDescriptor.ParamType.FLOAT)
                .presets(Double.valueOf(0.5D), Double.valueOf(1.0D), Double.valueOf(2.0D))
                .range(0.5D, 5.0D)
                .step(0.5D)
                .build(),
            ParamDescriptor.builder("compressBinary", "二进制帧启用 Deflate 压缩", ParamDescriptor.ParamType.BOOL)
                .presets(Boolean.TRUE, Boolean.TRUE, Boolean.FALSE)
                .build(),
            ParamDescriptor.builder("tagLabel", "自定义标签", ParamDescriptor.ParamType.STRING)
                .presets("eco", "std", "full")
                .maxLength(24)
                .build()));

        // 2. Actively report scale so P0 verifies the full scale.report pipeline (V2)
        Map<String, Object> metrics = new LinkedHashMap<String, Object>();
        metrics.put("sampleItems", Integer.valueOf(2400));
        metrics.put("activeNodes", Integer.valueOf(12));
        ctx.reportScale("demo-hub", ScaleLevel.MEDIUM, TierLevel.L2, metrics);

        // 3. Register cross-extension contracts (V3)
        ctx.contracts().provide("echo", 1, ExecutionMode.MAIN_THREAD, payload -> {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("thread", Thread.currentThread().getName());
            out.put("echo", payload);
            return CompletableFuture.completedFuture(ContractResult.ok(out));
        });

        ctx.contracts().provide("slow", 1, ExecutionMode.ASYNC, payload -> {
            long delayMs = 200L;
            if (payload instanceof Map && ((Map<?, ?>) payload).get("delayMs") instanceof Number) {
                delayMs = ((Number) ((Map<?, ?>) payload).get("delayMs")).longValue();
            }
            long finalDelay = Math.max(0L, Math.min(5000L, delayMs));
            try {
                Thread.sleep(finalDelay);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("delayedMs", Long.valueOf(finalDelay));
            out.put("thread", Thread.currentThread().getName());
            return CompletableFuture.completedFuture(ContractResult.ok(out));
        });

        // 4. Register Text RPC handlers
        ctx.registerHandler("echo", (sessionId, username, op, payload) -> {
            Map<String, Object> res = new LinkedHashMap<String, Object>();
            res.put("by", username);
            res.put("op", Boolean.valueOf(op));
            res.put("effectivePushMs", ctx.tiers().getEffectiveValue(sessionId, "pushMs", Integer.class));
            res.put("effectiveRateScale", ctx.tiers().getEffectiveValue(sessionId, "rateScale", Double.class));
            res.put("echo", payload);
            return res;
        });

        ctx.registerHandler("test_contract", (sessionId, username, op, payload) -> {
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            String mode = obj.has("mode") ? obj.get("mode").getAsString() : "echo";
            long timeoutMs = obj.has("timeoutMs") ? obj.get("timeoutMs").getAsLong() : 500L;
            if ("slow_timeout".equals(mode)) {
                Map<String, Object> p = new LinkedHashMap<String, Object>();
                p.put("delayMs", Integer.valueOf(250));
                ContractResult r = ctx.contracts().call("example.slow.v1", p, timeoutMs).get(2, TimeUnit.SECONDS);
                return contractResultToMap(r);
            }
            if ("main_sync_async_err".equals(mode)) {
                // Deliberately verify deadlock guard on server main thread
                String caught = ctx.runOnMainThread(() -> {
                    try {
                        ctx.contracts().callOnMainSync("example.slow.v1", null);
                        return "UNEXPECTED_SUCCESS";
                    } catch (IllegalStateException ise) {
                        return ise.getMessage();
                    }
                }).get(2, TimeUnit.SECONDS);
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("guardMessage", caught);
                return out;
            }
            ContractResult r = ctx.contracts().call("example.echo.v1", "ping-from-web", timeoutMs).get(2, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // E8 verification caller: invokes ae.storage.query.v1 strictly through Core ContractBus (zero ext.ae import)
        ctx.registerHandler("test_ae_query", (sessionId, username, op, payload) -> {
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            if (obj.has("bridgeId") && !obj.get("bridgeId").isJsonNull()) {
                req.put("bridgeId", obj.get("bridgeId").getAsString());
            }
            if (obj.has("key") && !obj.get("key").isJsonNull()) {
                req.put("key", obj.get("key").getAsString());
            }
            ContractResult r = ctx.contracts().call("ae.storage.query.v1", req, 2000L).get(3, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // C8 verification caller: invokes ae.craft.v1 (ASYNC) strictly through Core ContractBus with 25s fallback timeout
        ctx.registerHandler("test_ae_craft", (sessionId, username, op, payload) -> {
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            req.put("action", obj.has("action") && !obj.get("action").isJsonNull() ? obj.get("action").getAsString() : "request");
            if (obj.has("bridgeId") && !obj.get("bridgeId").isJsonNull()) {
                req.put("bridgeId", obj.get("bridgeId").getAsString());
            }
            if (obj.has("key") && !obj.get("key").isJsonNull()) {
                req.put("key", obj.get("key").getAsString());
            }
            req.put("amount", Long.valueOf(obj.has("amount") && !obj.get("amount").isJsonNull() ? obj.get("amount").getAsLong() : 1L));
            req.put("ignoreMissing", Boolean.valueOf(obj.has("ignoreMissing") && obj.get("ignoreMissing").getAsBoolean()));
            req.put("liteMode", Boolean.valueOf(obj.has("liteMode") && obj.get("liteMode").getAsBoolean()));
            req.put("requester", "example");
            ContractResult r = ctx.contracts().call("ae.craft.v1", req, 25_000L).get(26, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // R8 verification caller (OP-only): invokes rts.anchor.v1 strictly through Core ContractBus (zero ext.rts import)
        ctx.registerHandler("test_rts_anchor", (sessionId, username, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可调用 test_rts_anchor 契约验证接口");
            }
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                JsonElement v = e.getValue();
                if (v == null || v.isJsonNull()) continue;
                if (v.isJsonPrimitive()) {
                    if (v.getAsJsonPrimitive().isBoolean()) req.put(e.getKey(), Boolean.valueOf(v.getAsBoolean()));
                    else if (v.getAsJsonPrimitive().isNumber()) req.put(e.getKey(), v.getAsNumber());
                    else req.put(e.getKey(), v.getAsString());
                }
            }
            ContractResult r = ctx.contracts().call("rts.anchor.v1", req, 2000L).get(3, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // U9 verification caller (OP-only): invokes rts.marker.v1 strictly through Core ContractBus (zero ext.rts import)
        ctx.registerHandler("test_rts_marker", (sessionId, username, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可调用 test_rts_marker 契约验证接口");
            }
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
                JsonElement v = e.getValue();
                if (v == null || v.isJsonNull()) continue;
                if (v.isJsonPrimitive()) {
                    if (v.getAsJsonPrimitive().isBoolean()) req.put(e.getKey(), Boolean.valueOf(v.getAsBoolean()));
                    else if (v.getAsJsonPrimitive().isNumber()) req.put(e.getKey(), v.getAsNumber());
                    else req.put(e.getKey(), v.getAsString());
                }
            }
            ContractResult r = ctx.contracts().call("rts.marker.v1", req, 2000L).get(3, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // V8 verification caller (OP-only): invokes vehicle.fleet.v1 strictly through Core ContractBus (zero ext.vehicle import)
        ctx.registerHandler("test_vehicle_fleet", (sessionId, username, op, payload) -> {
            if (!op) {
                throw new SecurityException("仅服务器 OP 可调用 test_vehicle_fleet 契约验证接口");
            }
            JsonObject obj = (payload != null && payload.isJsonObject()) ? payload.getAsJsonObject() : new JsonObject();
            Map<String, Object> req = new LinkedHashMap<String, Object>();
            req.put("action", obj.has("action") && !obj.get("action").isJsonNull() ? obj.get("action").getAsString() : "list");
            ContractResult r = ctx.contracts().call("vehicle.fleet.v1", req, 2000L).get(3, TimeUnit.SECONDS);
            return contractResultToMap(r);
        });

        // 5. Register inbound binary handler
        ctx.registerBinaryHandler((sessionId, subTopic, op, seq, flags, payload) -> {
            String text = new String(payload, StandardCharsets.UTF_8);
            byte[] reply = ("ACK#" + seq + ":" + text).getBytes(StandardCharsets.UTF_8);
            ctx.publishBinary(subTopic, OP_ECHO_BIN, reply, true, true);
        });

        // 6. Zero-subscriber hibernation: only run binary telemetry push when >= 1 subscriber is watching
        ctx.onTopicActivity("stream:demo", (subTopic, count, active) -> {
            if (active) {
                ctx.scheduleAsync("demo_binary_push", () -> {
                    int n = pushCounter.incrementAndGet();
                    String msg = "GridDeck binary telemetry #" + n + " @ " + System.currentTimeMillis();
                    ctx.publishBinary("stream:demo", OP_TELEMETRY, msg.getBytes(StandardCharsets.UTF_8), true, true);
                }, 1500L);
            } else {
                ctx.cancelTask("demo_binary_push");
            }
        });
    }

    @Override
    public void onDisable() {
        this.ctx = null;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("example.demo");
    }

    @Override
    public Set<String> capabilities() {
        return new LinkedHashSet<String>(Arrays.asList("ext.example.echo", "ext.example.binary", "ext.example.contracts"));
    }

    private static Map<String, Object> contractResultToMap(ContractResult r) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.valueOf(r.isOk()));
        m.put("data", r.getData());
        m.put("errorCode", r.getErrorCode());
        m.put("errorMessage", r.getErrorMessage());
        return m;
    }
}
