package com.general000.griddeck.ext.gt.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Bounded main-thread scan result of loaded GT machines across loaded worlds.
 */
public final class GtMachineScanResult {

    public boolean gtAvailable;
    public List<GtMachineEntry> machines = new ArrayList<GtMachineEntry>();
    public int scannedTileEntities;
    public boolean truncated;
}
