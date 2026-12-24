package com.general000.griddeck.core.router;

/**
 * Standardized protocol v1.2 error codes returned by Core and extensions.
 */
public final class ErrorCodes {

    public static final String UNAUTHORIZED = "unauthorized";
    public static final String FORBIDDEN = "forbidden";
    public static final String NOT_FOUND = "not_found";
    public static final String INVALID_PAYLOAD = "invalid_payload";
    public static final String CAPABILITY_DISABLED = "capability_disabled";
    public static final String EXTENSION_UNAVAILABLE = "extension_unavailable";
    public static final String OUT_OF_BOUNDS = "out_of_bounds";
    public static final String RATE_LIMITED = "rate_limited";
    public static final String QUOTA_EXCEEDED = "quota_exceeded";
    public static final String BUSY = "busy";
    public static final String OVERLOADED = "overloaded";
    public static final String TIMEOUT = "timeout";
    public static final String TIMEOUT_UNCERTAIN = "timeout_uncertain";
    public static final String INTERNAL_ERROR = "internal_error";

    private ErrorCodes() {}
}
