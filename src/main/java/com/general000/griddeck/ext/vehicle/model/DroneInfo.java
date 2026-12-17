package com.general000.griddeck.ext.vehicle.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure-Java DTO representing a deployed GridDeck scout drone's state and telemetry.
 */
public final class DroneInfo {

    public String droneId;
    public String vehicleClass = "air"; // "air" (scout drone) or "ground" (tracked rover)
    public String name;
    public String owner;
    public int tier; // 1 = Mk.I (r=12), 2 = Mk.II (r=16, patrol)
    public int dim;
    public double x;
    public double y;
    public double z;
    public double targetX;
    public double targetY;
    public double targetZ;
    public int homeDim;
    public double homeX;
    public double homeY;
    public double homeZ;
    public float yaw;
    public String mode; // DroneMode.id
    public String statusNote;
    public int energy;
    public int maxEnergy;
    public int energyPct;
    public int radius;
    public double speed;
    public boolean loaded;
    public boolean charging;
    public String anchorId; // "mobile:vehicle:<droneId>" when linked with ext.rts, else ""
    public int waypointIndex;
    public List<DroneWaypoint> waypoints = new ArrayList<DroneWaypoint>();
    public long lastSeenMs;

    public DroneInfo copy() {
        DroneInfo c = new DroneInfo();
        c.droneId = droneId;
        c.vehicleClass = (vehicleClass != null && !vehicleClass.isEmpty()) ? vehicleClass : "air";
        c.name = name;
        c.owner = owner;
        c.tier = tier;
        c.dim = dim;
        c.x = x;
        c.y = y;
        c.z = z;
        c.targetX = targetX;
        c.targetY = targetY;
        c.targetZ = targetZ;
        c.homeDim = homeDim;
        c.homeX = homeX;
        c.homeY = homeY;
        c.homeZ = homeZ;
        c.yaw = yaw;
        c.mode = mode;
        c.statusNote = statusNote;
        c.energy = energy;
        c.maxEnergy = maxEnergy;
        c.energyPct = energyPct;
        c.radius = radius;
        c.speed = speed;
        c.loaded = loaded;
        c.charging = charging;
        c.anchorId = anchorId;
        c.waypointIndex = waypointIndex;
        if (waypoints != null) {
            for (DroneWaypoint wp : waypoints) {
                if (wp != null) c.waypoints.add(wp.copy());
            }
        }
        c.lastSeenMs = lastSeenMs;
        return c;
    }
}
