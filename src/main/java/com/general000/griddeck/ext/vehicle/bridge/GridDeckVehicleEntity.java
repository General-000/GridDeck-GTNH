package com.general000.griddeck.ext.vehicle.bridge;

import java.util.List;

import net.minecraft.item.ItemStack;

import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Unified server-side entity contract implemented by both flying {@link EntityScoutDrone}
 * ({@code vehicleClass="air"}) and tracked {@link EntityGroundRover} ({@code vehicleClass="ground"}).
 */
public interface GridDeckVehicleEntity {

    String getDroneId();

    void setDroneId(String newId);

    String getVehicleClass();

    String getOwnerName();

    int getDimensionId();

    int getTier();

    boolean isAliveAndLoaded();

    boolean isPermanentlyRecalled();

    DroneInfo toDroneInfo(int maxMobileRadius);

    ItemStack createRecallItemStack();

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
