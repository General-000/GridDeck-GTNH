package com.general000.griddeck.ext.dh.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Beacon beam coordinate read strictly read-only from Distant Horizons {@code BeaconBeam} SQLite table.
 */
public final class DhBeaconCoord {

    public int dim;
    public String dimName;
    public int x;
    public int y;
    public int z;
    public int colorR;
    public int colorG;
    public int colorB;

    public DhBeaconCoord() {}

    public DhBeaconCoord(int dim, String dimName, int x, int y, int z, int colorR, int colorG, int colorB) {
        this.dim = dim;
        this.dimName = dimName;
        this.x = x;
        this.y = y;
        this.z = z;
        this.colorR = clampColor(colorR);
        this.colorG = clampColor(colorG);
        this.colorB = clampColor(colorB);
    }

    public String colorHex() {
        return String.format("#%02x%02x%02x",
            Integer.valueOf(clampColor(colorR)),
            Integer.valueOf(clampColor(colorG)),
            Integer.valueOf(clampColor(colorB)));
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("dim", Integer.valueOf(dim));
        m.put("dimName", dimName == null ? "" : dimName);
        m.put("x", Integer.valueOf(x));
        m.put("y", Integer.valueOf(y));
        m.put("z", Integer.valueOf(z));
        m.put("colorR", Integer.valueOf(clampColor(colorR)));
        m.put("colorG", Integer.valueOf(clampColor(colorG)));
        m.put("colorB", Integer.valueOf(clampColor(colorB)));
        m.put("colorHex", colorHex());
        return m;
    }

    private static int clampColor(int c) {
        if (c < 0) return 0;
        if (c > 255) return 255;
        return c;
    }
}
