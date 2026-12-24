package com.general000.griddeck.ext.vehicle.bridge;

import java.io.File;
import java.util.List;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Isolated world/entity bridge interface for {@code ext.vehicle}.
 * Pure-Java services interact exclusively with this interface so unit tests run headless.
 */
public interface VehicleWorldBridge {

    final class ActionOutcome {
        public final boolean ok;
        public final String code;
        public final String message;
        public final DroneInfo drone;

        public ActionOutcome(boolean ok, String code, String message, DroneInfo drone) {
            this.ok = ok;
            this.code = code != null ? code : (ok ? "ok" : "error");
            this.message = message != null ? message : "";
            this.drone = drone;
        }

        public static ActionOutcome success(String message, DroneInfo drone) {
            return new ActionOutcome(true, "ok", message, drone);
        }

        public static ActionOutcome failure(String code, String message) {
            return new ActionOutcome(false, code, message, null);
        }
    }

    List<DroneInfo> listAllDrones(int maxMobileRadius);

    DroneInfo findDrone(String droneId, int maxMobileRadius);

    ActionOutcome spawnDrone(int dim, double x, double y, double z, int tier, String vehicleClass, String owner, String name, int maxMobileRadius);

    ActionOutcome commandMove(String droneId, double tx, double ty, double tz, int maxMobileRadius);

    ActionOutcome commandHover(String droneId, int maxMobileRadius);

    ActionOutcome commandReturnHome(String droneId, int maxMobileRadius);

    ActionOutcome commandSetPatrol(String droneId, List<DroneWaypoint> waypoints, int maxMobileRadius);

    ActionOutcome commandClearPatrol(String droneId, int maxMobileRadius);

    ActionOutcome commandDirectDrive(String droneId, double throttle, double steer, boolean brake, int maxMobileRadius);

    ActionOutcome commandRecall(String droneId);

    ActionOutcome renameDrone(String droneId, String newName, int maxMobileRadius);

    void setInfiniteEnergy(boolean infinite);

    default void setQuotaLimits(int maxPerPlayer, int maxGlobal) {}

    void reloadForCurrentWorld();

    void onServerStopping();

    File getWorldSaveDataDir();
}
