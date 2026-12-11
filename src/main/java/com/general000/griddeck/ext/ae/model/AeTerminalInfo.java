package com.general000.griddeck.ext.ae.model;

/**
 * Summary of an attached AE2 terminal category on a network.
 */
public final class AeTerminalInfo {
    public String type; // crafting | item | fluid | pattern | interface | essentia | wireless | monitor
    public String label;
    public int total;
    public int online;
    public String iconKey;

    public AeTerminalInfo() {}

    public AeTerminalInfo(String type, String label, int total, int online, String iconKey) {
        this.type = type;
        this.label = label;
        this.total = total;
        this.online = online;
        this.iconKey = iconKey;
    }
}
