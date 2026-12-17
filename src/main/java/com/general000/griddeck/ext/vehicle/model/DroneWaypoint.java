package com.general000.griddeck.ext.vehicle.model;

/**
 * 3D waypoint for single move or multi-point drone patrol loops.
 */
public final class DroneWaypoint {

    public double x;
    public double y;
    public double z;
    public String label;

    public DroneWaypoint() {}

    public DroneWaypoint(double x, double y, double z, String label) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.label = label != null ? label : "";
    }

    public DroneWaypoint copy() {
        return new DroneWaypoint(x, y, z, label);
    }
}
