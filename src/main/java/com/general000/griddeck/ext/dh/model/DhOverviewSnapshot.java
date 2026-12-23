package com.general000.griddeck.ext.dh.model;

import java.util.ArrayList;
import java.util.List;

/**
 * Live runtime telemetry snapshot returned by {@code DhBridge#captureOverview()}.
 */
public final class DhOverviewSnapshot {

    public boolean available;
    public boolean serverWorldLoaded;
    public int loadedLevelCount;
    public final List<String> loadedLevels = new ArrayList<String>();
    public int chunkUpdateQueuedCount = -1;
    public final DhPregenStatus pregen = new DhPregenStatus();
    public final List<DhThreadPoolStat> threadPools = new ArrayList<DhThreadPoolStat>();

    public boolean playersAvailable;
    public int connectedPlayerCount;
    public int readyPlayerCount;
    public int sharedBandwidthLimitKBps;
    public final List<DhPlayerSyncStat> players = new ArrayList<DhPlayerSyncStat>();
}
