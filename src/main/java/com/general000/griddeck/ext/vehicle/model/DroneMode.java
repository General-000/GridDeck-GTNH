package com.general000.griddeck.ext.vehicle.model;

/**
 * Flight & power state machine for GridDeck flying/hovering scout drones.
 */
public enum DroneMode {
    IDLE_HOVER(0, "idle_hover", "悬停待命"),
    MOVING(1, "moving", "飞往目标"),
    PATROL(2, "patrol", "多点巡航"),
    RETURNING(3, "returning", "返航中"),
    EDGE_HOLD(4, "edge_hold", "区块边缘待命"),
    LOW_BATTERY(5, "low_battery", "低电保护悬停"),
    DIRECT_DRIVE(6, "direct_drive", "网页直控驾驶"),
    OBSTACLE_HOLD(7, "obstacle_hold", "障碍/危险制动");

    public final int code;
    public final String id;
    public final String zhLabel;

    DroneMode(int code, String id, String zhLabel) {
        this.code = code;
        this.id = id;
        this.zhLabel = zhLabel;
    }

    public static DroneMode fromCode(int code) {
        for (DroneMode m : values()) {
            if (m.code == code) return m;
        }
        return IDLE_HOVER;
    }

    public static DroneMode fromId(String id) {
        if (id == null) return IDLE_HOVER;
        for (DroneMode m : values()) {
            if (m.id.equalsIgnoreCase(id.trim())) return m;
        }
        return IDLE_HOVER;
    }
}
