package com.general000.griddeck.ext.vehicle.bridge;

import java.util.List;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Unified server-side entity contract implemented by both flying {@link EntityScoutDrone}
 * ({@code vehicleClass="air"}) and tracked {@link EntityGroundRover} ({@code vehicleClass="ground"}).
 */
public interface GridDeckVehicleEntity {

    String getDroneId();

    String getVehicleClass();

    int getTier();

    boolean isAliveAndLoaded();

    DroneInfo toDroneInfo(int maxMobileRadius);

    void issueMove(double tx, double ty, double tz);

    void issueHover();

    void issueReturnHome();

    void issueSetPatrol(List<DroneWaypoint> waypoints);

    void issueClearPatrol();

    /**
     * Direct manual drive pulse (used by ground rovers; returns false if unsupported).
     */
    boolean issueDirectControl(double throttle, double steer, boolean brake);

    void setDroneName(String newName);

    void recallAndRemove();
}
