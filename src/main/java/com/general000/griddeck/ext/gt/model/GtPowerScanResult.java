package com.general000.griddeck.ext.gt.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Aggregated main-thread scan result for GT power infrastructure (Wireless EU, LSCs, Battery Buffers).
 */
public final class GtPowerScanResult {

    public boolean gtAvailable;
    public boolean wirelessAvailable;
    public String primaryWirelessOwner = "";
    public String primaryWirelessUuid = "";
    public String primaryWirelessStoredEu = "0";
    public List<WirelessPowerInfo> wirelessOwners = new ArrayList<WirelessPowerInfo>();
    public List<LscInfo> lscs = new ArrayList<LscInfo>();
    public List<BatteryBufferInfo> batteryBuffers = new ArrayList<BatteryBufferInfo>();
    public int scannedTileEntities;
    public boolean truncated;
}
