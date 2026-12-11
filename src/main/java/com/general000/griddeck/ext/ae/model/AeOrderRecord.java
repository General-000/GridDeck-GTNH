package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO persisted to {@code config/griddeck/ext/ae/order-history.json}.
 */
public final class AeOrderRecord {
    public String id;
    public long ts;
    public String player;
    public String requester;
    public String bridgeId;
    public String key;
    public String displayName;
    public String enName;
    public String iconKey;
    public String stackType;
    public String unit;
    public long amount;
    public long byteTotal;
    public String cpuName;
    public boolean ignoreMissing;
    public boolean liteMode;
    public String status; // "submitted" | "failed"
    public String message;
}
