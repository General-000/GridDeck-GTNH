package com.general000.griddeck.ext.ae.model;

/**
 * Pure-Java DTO returned by {@code ext.ae.pattern.encode}.
 */
public final class AePatternEncodeResult {
    public boolean encoded;
    public String destination; // "interface" | "storage"
    public String interfaceId;
    public String interfaceName;
    public int slot = -1;
    public long blankPatternsRemaining;
    public String message;
}
