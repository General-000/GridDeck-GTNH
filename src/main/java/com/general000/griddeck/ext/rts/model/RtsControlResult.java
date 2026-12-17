package com.general000.griddeck.ext.rts.model;

/**
 * Per-machine execution receipt returned inside {@code ext.rts.control.batch} results.
 */
public final class RtsControlResult {
    public int x;
    public int y;
    public int z;
    public boolean ok;
    public String code;      // "ok" | "out_of_bounds" | "unloaded" | "forbidden" | "unsupported" | "missing_module" | ...
    public String message;
    public String newStatus; // optional refreshed status ("running"|"idle"|"disabled"|"warning"|"error")

    public static RtsControlResult ok(int x, int y, int z, String message, String newStatus) {
        RtsControlResult r = new RtsControlResult();
        r.x = x;
        r.y = y;
        r.z = z;
        r.ok = true;
        r.code = "ok";
        r.message = message;
        r.newStatus = newStatus;
        return r;
    }

    public static RtsControlResult error(int x, int y, int z, String code, String message) {
        RtsControlResult r = new RtsControlResult();
        r.x = x;
        r.y = y;
        r.z = z;
        r.ok = false;
        r.code = code;
        r.message = message;
        return r;
    }
}
