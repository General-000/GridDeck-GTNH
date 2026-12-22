package com.general000.griddeck.ext.gt.model;

/**
 * Single player/owner GT5U Wireless EU network reading from {@code WirelessNetworkManager.getUserEU(UUID)}.
 */
public final class WirelessPowerInfo {

    public String owner;
    public String uuid;
    public String storedEu = "0";

    public WirelessPowerInfo() {}

    public WirelessPowerInfo(String owner, String uuid, String storedEu) {
        this.owner = owner;
        this.uuid = uuid;
        this.storedEu = storedEu != null ? storedEu : "0";
    }
}
