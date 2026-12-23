package com.general000.griddeck.ext.tst.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Combined raw snapshot returned by {@code TstBridge} from in-memory TST WorldSavedData maps.
 */
public final class TstBridgeSnapshot {

    public boolean dysonAvailable = false;
    public boolean computationAvailable = false;

    public final List<String> knownDysonTeams = new ArrayList<String>();
    public final Map<String, String> teamNames = new LinkedHashMap<String, String>();
    public final Map<String, String> ownerNames = new LinkedHashMap<String, String>();
    public final List<DysonGalaxyEntry> dysonGalaxies = new ArrayList<DysonGalaxyEntry>();
    public final List<WirelessComputationEntry> computationNetworks = new ArrayList<WirelessComputationEntry>();
}
