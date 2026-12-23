package com.general000.griddeck.ext.vehicle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.GridDeckMod;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.ext.vehicle.bridge.EntityGroundRover;
import com.general000.griddeck.ext.vehicle.bridge.EntityScoutDrone;
import com.general000.griddeck.ext.vehicle.bridge.ItemGroundRover;
import com.general000.griddeck.ext.vehicle.bridge.ItemScoutDrone;
import com.general000.griddeck.ext.vehicle.bridge.Vehicle1_7_WorldBridge;
import com.general000.griddeck.ext.vehicle.bridge.VehicleWorldBridge;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;
import com.general000.griddeck.ext.vehicle.service.VehicleFleetCoordinator;
import com.general000.griddeck.ext.vehicle.service.VehicleRtsAnchorSync;
import com.general000.griddeck.ext.vehicle.service.VehicleSettingsStore;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import cpw.mods.fml.common.registry.EntityRegistry;

/**
 * {@code ext.vehicle} — VEH-1 Flying/Hovering Scout Drone Extension.
 * <p>
 * Completely decoupled from {@code ext.rts} (optional soft dependency on {@code rts.anchor.v1} /
 * {@code rts.marker.v1}, zero cross-extension Java imports). Runs standalone via {@code vehicle.hangar}
 * even if {@code ext.rts} is disabled, and seamlessly projects live mobile vision anchors into RTS
 * when {@code ext.rts} is enabled.
 */
public final class VehicleExtension implements GridDeckExtension {

    private static volatile boolean registered = false;

    private volatile boolean serverOnlyDegraded = false;
    private VehicleSettingsStore settingsStore;
    private VehicleWorldBridge worldBridge;
    private VehicleRtsAnchorSync anchorSync;
    private VehicleFleetCoordinator coordinator;

    @Override
    public String id() {
        return "vehicle";
    }

    @Override
    public String displayName() {
        return "飞行与陆地载具";
    }

    @Override
    public String version() {
        return "1.0.0-alpha.9";
    }

    @Override
    public int minCoreApi() {
        return 2;
    }

    @Override
    public boolean defaultEnabled() {
        return false;
    }

    @Override
    public Set<String> optional() {
        return new LinkedHashSet<String>(Arrays.asList("rts.anchor.v1", "rts.marker.v1"));
    }

    @Override
    public void onRegister(RegistrationContext reg) {
        if (reg != null && reg.isServerOnlyMode()) {
            return;
        }
        if (!registered) {
            registered = true;
            ItemScoutDrone item = new ItemScoutDrone();
            reg.registerItem(item, "scout_drone");
            EntityRegistry.registerModEntity(EntityScoutDrone.class, "scout_drone", 0, GridDeckMod.instance, 96, 2, true);

            ItemGroundRover roverItem = new ItemGroundRover();
            reg.registerItem(roverItem, "ground_rover");
            EntityRegistry.registerModEntity(EntityGroundRover.class, "ground_rover", 1, GridDeckMod.instance, 96, 2, true);
        }
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        if (ctx.isServerOnlyMode()) {
            this.serverOnlyDegraded = true;
            ctx.reportBridgeHealth(
                "vehicle_entities",
                "SKIPPED",
                "serverOnlyMode",
                "Skipped custom vehicle entities/items for vanilla client compatibility");
            if (ctx.logger() != null) {
                ctx.logger().info(
                    "[ext.vehicle] compat.serverOnlyMode=true: custom vehicle entities/items skipped; running in noop mode.");
            }
            registerServerOnlyNoopHandlers(ctx);
            return;
        }
        this.serverOnlyDegraded = false;
        this.settingsStore = new VehicleSettingsStore(ctx.dataDir(), ctx.logger());
        this.worldBridge = new Vehicle1_7_WorldBridge(ctx.logger());
        this.anchorSync = new VehicleRtsAnchorSync(ctx);
        this.coordinator = new VehicleFleetCoordinator(ctx, worldBridge, settingsStore, anchorSync);

        // Register extension tier parameters
        ctx.tiers().registerParams(Arrays.asList(
            ParamDescriptor.builder("telemetryHz", "无人机遥测刷新频率 (Hz)", ParamDescriptor.ParamType.INT)
                .presets(Integer.valueOf(1), Integer.valueOf(3), Integer.valueOf(5))
                .range(1, 10)
                .build(),
            ParamDescriptor.builder("showFlightPath", "沙盘显示无人机航迹线", ParamDescriptor.ParamType.BOOL)
                .presets(Boolean.FALSE, Boolean.TRUE, Boolean.TRUE)
                .build()));

        // Public host-verified cross-extension contract: vehicle.fleet.v1
        ctx.contracts().provideWithContext("fleet", 1, ExecutionMode.MAIN_THREAD,
            (callCtx, payload) -> CompletableFuture.completedFuture(coordinator.handleFleetContract(callCtx, payload)));

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.MAIN_THREAD, payload -> {
            long t0 = System.nanoTime();
            java.util.Map<String, Object> fleet = coordinator.handleFleetList();
            ctx.recordStageTiming("snapshot", "vehicle", System.nanoTime() - t0);
            Object listObj = fleet != null ? fleet.get("vehicles") : null;
            int count = (listObj instanceof java.util.Collection) ? ((java.util.Collection<?>) listObj).size() : 0;
            ctx.recordCacheCount("vehicles", count);
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
            m.put("vehicles", Integer.valueOf(count));
            return CompletableFuture.completedFuture(ContractResult.ok(m));
        });

        // Text RPC Handlers
        ctx.registerHandler("fleet.list", (sid, user, op, payload) -> coordinator.handleFleetList());

        ctx.registerHandler("drone.spawn", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            int dim = intVal(obj, "dim", 0);
            double x = dblVal(obj, "x", 0.0D);
            double y = dblVal(obj, "y", 65.0D);
            double z = dblVal(obj, "z", 0.0D);
            int tier = intVal(obj, "tier", 1);
            String vehicleClass = str(obj, "vehicleClass");
            String name = str(obj, "name");
            return coordinator.handleSpawnDrone(user, op, dim, x, y, z, tier, vehicleClass, name);
        });

        ctx.registerHandler("vehicle.drive", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String droneId = str(obj, "droneId");
            double throttle = dblVal(obj, "throttle", 0.0D);
            double steer = dblVal(obj, "steer", 0.0D);
            Boolean brk = optBool(obj, "brake");
            return coordinator.handleDirectDrive(sid, user, op, droneId, throttle, steer, brk != null && brk.booleanValue());
        });

        ctx.registerHandler("drone.command", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            List<String> ids = parseStringList(obj.get("droneIds"));
            if (ids.isEmpty()) {
                String single = str(obj, "droneId");
                if (single != null && !single.isEmpty()) ids.add(single);
            }
            String action = str(obj, "action");
            Double tx = optDbl(obj, "x");
            Double ty = optDbl(obj, "y");
            Double tz = optDbl(obj, "z");
            List<DroneWaypoint> waypoints = parseWaypoints(obj.get("waypoints"));
            return coordinator.handleCommand(sid, user, op, ids, action, tx, ty, tz, waypoints);
        });

        ctx.registerHandler("drone.rename", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleRename(user, op, str(obj, "droneId"), str(obj, "name"));
        });

        ctx.registerHandler("settings.get", (sid, user, op, payload) -> coordinator.handleSettingsGet());

        ctx.registerHandler("settings.set", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            return coordinator.handleSettingsSet(
                op,
                optInt(obj, "maxDronesPerPlayer"),
                optInt(obj, "maxDronesGlobal"),
                optInt(obj, "maxMobileRadius"),
                optInt(obj, "maxCommandDistance"),
                optBool(obj, "infiniteEnergy"));
        });

        coordinator.start();
        ctx.reportBridgeHealth(
            "vehicle_entities",
            "ACTIVE",
            "mc1.7.10",
            "ScoutDrone & GroundRover entities registered");
    }

    private void registerServerOnlyNoopHandlers(GridDeckContext ctx) {
        ctx.contracts().provideWithContext("fleet", 1, ExecutionMode.MAIN_THREAD, (callCtx, payload) -> {
            String action = "list";
            if (payload instanceof Map) {
                Object a = ((Map<?, ?>) payload).get("action");
                if (a != null) action = String.valueOf(a).trim();
            }
            if ("list".equalsIgnoreCase(action)) {
                return CompletableFuture.completedFuture(ContractResult.ok(emptyServerOnlyFleet()));
            }
            return CompletableFuture.completedFuture(ContractResult.error(
                "server_only_mode",
                "serverOnlyMode 已跳过自定义载具实体注册，无法调度实体载具"));
        });

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.MAIN_THREAD, payload -> {
            ctx.recordCacheCount("vehicles", 0);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("vehicles", Integer.valueOf(0));
            m.put("serverOnlyMode", Boolean.TRUE);
            return CompletableFuture.completedFuture(ContractResult.ok(m));
        });

        ctx.registerHandler("fleet.list", (sid, user, op, payload) -> emptyServerOnlyFleet());
        ctx.registerHandler("drone.spawn", (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("vehicle.drive", (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("drone.command", (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("drone.rename", (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("settings.get", (sid, user, op, payload) -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("serverOnlyMode", Boolean.TRUE);
            m.put("degraded", Boolean.TRUE);
            return m;
        });
        ctx.registerHandler("settings.set", (sid, user, op, payload) -> serverOnlyWriteRejected());
    }

    private static Map<String, Object> emptyServerOnlyFleet() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("drones", Collections.emptyList());
        out.put("vehicles", Collections.emptyList());
        out.put("total", Integer.valueOf(0));
        out.put("airCount", Integer.valueOf(0));
        out.put("groundCount", Integer.valueOf(0));
        out.put("rtsAvailable", Boolean.FALSE);
        out.put("serverOnlyMode", Boolean.TRUE);
        out.put("degraded", Boolean.TRUE);
        out.put("message", "compat.serverOnlyMode=true：已跳过自定义载具实体与物品注册，以兼容原版客户端");
        return out;
    }

    private static Map<String, Object> serverOnlyWriteRejected() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("code", "server_only_mode");
        out.put("message", "compat.serverOnlyMode=true：已跳过自定义载具实体注册，无法生成或控制载具");
        return out;
    }

    @Override
    public void onServerStopping() {
        if (coordinator != null) {
            coordinator.onServerStopping();
        }
    }

    @Override
    public void onDisable() {
        this.serverOnlyDegraded = false;
        if (coordinator != null) {
            coordinator.shutdown();
            coordinator = null;
        }
        anchorSync = null;
        worldBridge = null;
        settingsStore = null;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("vehicle.hangar");
    }

    @Override
    public Set<String> capabilities() {
        if (serverOnlyDegraded) {
            return Collections.emptySet();
        }
        Set<String> caps = new LinkedHashSet<String>();
        caps.add("vehicle.drone.mk1");
        caps.add("vehicle.drone.mk2");
        caps.add("vehicle.rover.mk1");
        caps.add("vehicle.rover.mk2");
        caps.add("vehicle.patrol");
        caps.add("vehicle.direct_drive");
        if (anchorSync != null && anchorSync.isRtsAvailable()) {
            caps.add("vehicle.rts_mobile_anchor");
        }
        return caps;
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
        try { return obj.get(key).getAsInt(); } catch (Exception e) { return def; }
    }

    private static double dblVal(JsonObject obj, String key, double def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try { return obj.get(key).getAsDouble(); } catch (Exception e) { return def; }
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try { return Integer.valueOf(obj.get(key).getAsInt()); } catch (Exception e) { return null; }
    }

    private static Double optDbl(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try { return Double.valueOf(obj.get(key).getAsDouble()); } catch (Exception e) { return null; }
    }

    private static Boolean optBool(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try { return Boolean.valueOf(obj.get(key).getAsBoolean()); } catch (Exception e) { return null; }
    }

    private static List<String> parseStringList(JsonElement el) {
        List<String> out = new ArrayList<String>();
        if (el == null || !el.isJsonArray()) return out;
        JsonArray arr = el.getAsJsonArray();
        for (JsonElement item : arr) {
            if (item != null && item.isJsonPrimitive()) {
                String s = item.getAsString().trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        }
        return out;
    }

    private static List<DroneWaypoint> parseWaypoints(JsonElement el) {
        List<DroneWaypoint> out = new ArrayList<DroneWaypoint>();
        if (el == null || !el.isJsonArray()) return out;
        JsonArray arr = el.getAsJsonArray();
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) continue;
            JsonObject o = item.getAsJsonObject();
            if (!o.has("x") || !o.has("y") || !o.has("z")) continue;
            try {
                out.add(new DroneWaypoint(
                    o.get("x").getAsDouble(),
                    o.get("y").getAsDouble(),
                    o.get("z").getAsDouble(),
                    str(o, "label")));
            } catch (Exception ignored) {}
        }
        return out;
    }
}
