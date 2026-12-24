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
import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.RegistrationContext;
import com.general000.griddeck.core.util.JsonParams;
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
 * {@code ext.vehicle} — VEH-1/2 Flying Scout Drone &amp; Tracked Ground Rover Extension.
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
        return "2.6.0";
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

        // ASYNC ops.refresh reading thread-safe snapshots only (kills main-thread AB-BA deadlock!)
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            long t0 = System.nanoTime();
            int count = coordinator.countAllVehiclesSnapshot();
            ctx.recordStageTiming("snapshot", "vehicle", System.nanoTime() - t0);
            ctx.recordCacheCount("vehicles", count);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("vehicles", Integer.valueOf(count));
            return CompletableFuture.completedFuture(ContractResult.ok(m));
        });

        // Text RPC Handlers with explicit declarative AccessMode
        ctx.registerHandler("fleet.list", AccessMode.READ_ONLY,
            (sid, user, op, payload) -> coordinator.handleFleetList(sid, user, op));

        ctx.registerHandler("drone.spawn", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            int dim = JsonParams.intVal(obj, "dim", 0);
            double x = JsonParams.doubleVal(obj, "x", 0.0D);
            double y = JsonParams.doubleVal(obj, "y", 65.0D);
            double z = JsonParams.doubleVal(obj, "z", 0.0D);
            int tier = JsonParams.intVal(obj, "tier", 1);
            String vehicleClass = JsonParams.str(obj, "vehicleClass");
            String name = JsonParams.str(obj, "name");
            return coordinator.handleSpawnDrone(user, op, dim, x, y, z, tier, vehicleClass, name);
        });

        ctx.registerHandler("vehicle.drive", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            String droneId = JsonParams.str(obj, "droneId");
            double throttle = JsonParams.doubleVal(obj, "throttle", 0.0D);
            double steer = JsonParams.doubleVal(obj, "steer", 0.0D);
            boolean brk = JsonParams.boolVal(obj, "brake", false);
            return coordinator.handleDirectDrive(sid, user, op, droneId, throttle, steer, brk);
        });

        ctx.registerHandler("drone.command", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            List<String> ids = parseStringList(obj.get("droneIds"));
            if (ids.isEmpty()) {
                String single = JsonParams.str(obj, "droneId");
                if (single != null && !single.trim().isEmpty()) ids.add(single.trim());
            }
            String action = JsonParams.str(obj, "action");
            Double tx = JsonParams.optDouble(obj, "x");
            Double ty = JsonParams.optDouble(obj, "y");
            Double tz = JsonParams.optDouble(obj, "z");
            List<DroneWaypoint> waypoints = parseWaypoints(obj.get("waypoints"));
            return coordinator.handleCommand(sid, user, op, ids, action, tx, ty, tz, waypoints);
        });

        ctx.registerHandler("drone.rename", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleRename(sid, user, op, JsonParams.str(obj, "droneId"), JsonParams.str(obj, "name"));
        });

        ctx.registerHandler("settings.get", AccessMode.READ_ONLY, (sid, user, op, payload) -> coordinator.handleSettingsGet());

        ctx.registerHandler("settings.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            return coordinator.handleSettingsSet(
                op,
                JsonParams.optInt(obj, "maxDronesPerPlayer"),
                JsonParams.optInt(obj, "maxDronesGlobal"),
                JsonParams.optInt(obj, "maxMobileRadius"),
                JsonParams.optInt(obj, "maxCommandDistance"),
                JsonParams.optBool(obj, "infiniteEnergy"));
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

        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            ctx.recordCacheCount("vehicles", 0);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("vehicles", Integer.valueOf(0));
            m.put("serverOnlyMode", Boolean.TRUE);
            return CompletableFuture.completedFuture(ContractResult.ok(m));
        });

        ctx.registerHandler("fleet.list", AccessMode.READ_ONLY, (sid, user, op, payload) -> emptyServerOnlyFleet());
        ctx.registerHandler("drone.spawn", AccessMode.ADMIN_OP, (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("vehicle.drive", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("drone.command", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("drone.rename", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> serverOnlyWriteRejected());
        ctx.registerHandler("settings.get", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("serverOnlyMode", Boolean.TRUE);
            m.put("degraded", Boolean.TRUE);
            return m;
        });
        ctx.registerHandler("settings.set", AccessMode.ADMIN_OP, (sid, user, op, payload) -> serverOnlyWriteRejected());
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
            Double x = JsonParams.optDouble(o, "x");
            Double y = JsonParams.optDouble(o, "y");
            Double z = JsonParams.optDouble(o, "z");
            if (x == null || y == null || z == null) continue;
            out.add(new DroneWaypoint(x.doubleValue(), y.doubleValue(), z.doubleValue(), JsonParams.str(o, "label")));
        }
        return out;
    }
}
