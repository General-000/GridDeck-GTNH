package com.general000.griddeck.ext.social.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Snapshot of a currently online Minecraft player exposed by {@code ext.social}.
 * Coordinates are omitted from serialized output unless the viewer is an OP or the player themselves.
 */
public final class OnlinePlayerInfo {

    public String name = "";
    public String uuid = "";
    public int dim = 0;
    public int ping = 0;
    public boolean op = false;
    public String gameMode = "survival";
    public int x = 0;
    public int y = 0;
    public int z = 0;
    public boolean hasCoords = false;

    public OnlinePlayerInfo() {}

    public OnlinePlayerInfo(String name, String uuid, int dim, int ping, boolean op, String gameMode,
        int x, int y, int z, boolean hasCoords) {
        this.name = name != null ? name : "";
        this.uuid = uuid != null ? uuid : "";
        this.dim = dim;
        this.ping = ping;
        this.op = op;
        this.gameMode = gameMode != null ? gameMode : "survival";
        this.x = x;
        this.y = y;
        this.z = z;
        this.hasCoords = hasCoords;
    }

    public OnlinePlayerInfo copy() {
        return new OnlinePlayerInfo(
            this.name,
            this.uuid,
            this.dim,
            this.ping,
            this.op,
            this.gameMode,
            this.x,
            this.y,
            this.z,
            this.hasCoords);
    }

    public Map<String, Object> toMap(boolean includeCoords) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name != null ? name : "");
        m.put("uuid", uuid != null ? uuid : "");
        m.put("dim", Integer.valueOf(dim));
        m.put("ping", Integer.valueOf(ping));
        m.put("op", Boolean.valueOf(op));
        m.put("gameMode", gameMode != null ? gameMode : "survival");
        boolean exposeCoords = includeCoords && hasCoords;
        m.put("hasCoords", Boolean.valueOf(exposeCoords));
        if (exposeCoords) {
            m.put("x", Integer.valueOf(x));
            m.put("y", Integer.valueOf(y));
            m.put("z", Integer.valueOf(z));
        }
        return m;
    }
}
