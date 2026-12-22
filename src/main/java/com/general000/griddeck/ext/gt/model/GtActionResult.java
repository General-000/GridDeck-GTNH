package com.general000.griddeck.ext.gt.model;

/**
 * Structured outcome returned by world control / teleport bridge operations.
 */
public final class GtActionResult {

    public boolean ok;
    public String code;
    public String message;
    public boolean enabled;
    public String status;

    public static GtActionResult ok(String message) {
        GtActionResult r = new GtActionResult();
        r.ok = true;
        r.code = "ok";
        r.message = message;
        return r;
    }

    public static GtActionResult okToggle(String message, boolean enabled, String status) {
        GtActionResult r = new GtActionResult();
        r.ok = true;
        r.code = "ok";
        r.message = message;
        r.enabled = enabled;
        r.status = status;
        return r;
    }

    public static GtActionResult error(String code, String message) {
        GtActionResult r = new GtActionResult();
        r.ok = false;
        r.code = code;
        r.message = message;
        return r;
    }
}
