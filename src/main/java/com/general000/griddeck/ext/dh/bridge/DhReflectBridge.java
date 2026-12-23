package com.general000.griddeck.ext.dh.bridge;

import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.command.ICommandSender;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.dh.model.DhBeaconCoord;
import com.general000.griddeck.ext.dh.model.DhCommandResult;
import com.general000.griddeck.ext.dh.model.DhDimensionSqliteStat;
import com.general000.griddeck.ext.dh.model.DhOverviewSnapshot;
import com.general000.griddeck.ext.dh.model.DhPlayerSyncStat;
import com.general000.griddeck.ext.dh.model.DhThreadPoolStat;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * 100% pure-Java reflection bridge for Distant Horizons ({@code distanthorizons},
 * targeting {@code DistantHorizons-upstream-preview8.jar}) and read-only {@code dh_sqlite.JDBC} diagnostics.
 * <p>
 * Invariants:
 * <ul>
 *   <li>Zero compile-time {@code com.seibel.*} or {@code dh_sqlite.*} imports.</li>
 *   <li>All Minecraft/Forge/DH reflection is strictly isolated inside {@code ext/dh/bridge/}.</li>
 *   <li>SQLite connections strictly use read-only mode ({@code open_mode=1} and {@code PRAGMA query_only=ON}).</li>
 * </ul>
 */
public final class DhReflectBridge implements DhBridge {

    private static final String MOD_ID = "distanthorizons";
    private static final int MAX_CMD_OUTPUT_LINES = 40;
    private static final int PER_DIM_BEACON_LIMIT = 50;

    private static final String[][] THREAD_POOL_SPECS = new String[][] {
        { "fileHandler", "File Handler", "getFileHandlerExecutor" },
        { "updatePropagator", "Update Propagator", "getUpdatePropagatorExecutor" },
        { "worldGen", "World Generator", "getWorldGenExecutor" },
        { "networkCompression", "Network Compression", "getNetworkCompressionExecutor" },
        { "chunkToLodBuilder", "Chunk-to-LOD Builder", "getChunkToLodBuilderExecutor" },
        { "cleanup", "Cleanup", "getCleanupExecutor" }
    };

    private final Logger log;

    // Probed DH classes
    private final Class<?> clsSharedApi;
    private final Method mTryGetDhServerWorld;
    private final Method mGetAbstractDhWorld;

    private final Class<?> clsThreadPoolUtil;
    private final Method[] mThreadPoolGetters;

    private final Class<?> clsChunkUpdateManager;
    private final Field fChunkUpdateInstance;
    private final Method mChunkUpdateGetInstance;
    private final Method mChunkUpdateTotalQueued;

    private final Class<?> clsServerPlayerStateManager;
    private final Field fPlayerStateInstance;
    private final Method mPlayerStateGetInstance;

    // Probed SQLite driver (dh_sqlite.JDBC)
    private final Class<?> clsJdbcDriver;
    private volatile Driver jdbcDriverInstance;

    private final boolean modLoaded;
    private final String detectedVersion;
    private final String healthStatus;
    private final String healthDetail;

    public DhReflectBridge(Logger log) {
        this.log = log;
        this.modLoaded = detectModLoaded();
        this.detectedVersion = detectDhModVersion();

        this.clsSharedApi = loadFirstClass(
            "com.seibel.distanthorizons.core.api.internal.SharedApi");
        this.mTryGetDhServerWorld = findMethod(this.clsSharedApi, "tryGetDhServerWorld");
        this.mGetAbstractDhWorld = findMethod(this.clsSharedApi, "getAbstractDhWorld");

        this.clsThreadPoolUtil = loadFirstClass(
            "com.seibel.distanthorizons.core.util.threading.ThreadPoolUtil",
            "com.seibel.distanthorizons.core.util.ThreadUtil");
        this.mThreadPoolGetters = new Method[THREAD_POOL_SPECS.length];
        for (int i = 0; i < THREAD_POOL_SPECS.length; i++) {
            this.mThreadPoolGetters[i] = findMethod(this.clsThreadPoolUtil, THREAD_POOL_SPECS[i][2]);
        }

        this.clsChunkUpdateManager = loadFirstClass(
            "com.seibel.distanthorizons.core.api.internal.chunkUpdating.WorldChunkUpdateManager",
            "com.seibel.distanthorizons.core.api.internal.WorldChunkUpdateManager",
            "com.seibel.distanthorizons.core.world.WorldChunkUpdateManager");
        this.fChunkUpdateInstance = findField(this.clsChunkUpdateManager, "INSTANCE");
        this.mChunkUpdateGetInstance = findMethod(this.clsChunkUpdateManager, "getInstance");
        this.mChunkUpdateTotalQueued = findFirstMethod(this.clsChunkUpdateManager,
            "getTotalQueuedCount", "getQueuedCount", "size");

        this.clsServerPlayerStateManager = loadFirstClass(
            "com.seibel.distanthorizons.core.multiplayer.server.ServerPlayerStateManager",
            "com.seibel.distanthorizons.core.network.session.ServerPlayerStateManager");
        this.fPlayerStateInstance = findField(this.clsServerPlayerStateManager, "INSTANCE");
        this.mPlayerStateGetInstance = findMethod(this.clsServerPlayerStateManager, "getInstance");

        this.clsJdbcDriver = loadFirstClass("dh_sqlite.JDBC");

        int poolGettersFound = 0;
        for (int i = 0; i < this.mThreadPoolGetters.length; i++) {
            if (this.mThreadPoolGetters[i] != null) {
                poolGettersFound++;
            }
        }
        boolean hasShared = this.clsSharedApi != null && (this.mTryGetDhServerWorld != null || this.mGetAbstractDhWorld != null);
        boolean hasPools = this.clsThreadPoolUtil != null && poolGettersFound > 0;
        boolean hasChunkMgr = this.clsChunkUpdateManager != null && this.mChunkUpdateTotalQueued != null;
        boolean hasPlayerMgr = this.clsServerPlayerStateManager != null;
        boolean hasJdbc = this.clsJdbcDriver != null;

        if (hasShared && hasPools) {
            this.healthStatus = "ACTIVE";
        } else if (hasShared || hasPools || hasChunkMgr || hasPlayerMgr || this.modLoaded) {
            this.healthStatus = "FALLBACK";
        } else {
            this.healthStatus = "FAILED";
        }

        this.healthDetail = "SharedApi=" + hasShared
            + ", ThreadPoolUtil=" + hasPools + "(" + poolGettersFound + "/" + THREAD_POOL_SPECS.length + ")"
            + ", WorldChunkUpdateManager=" + hasChunkMgr
            + ", ServerPlayerStateManager=" + hasPlayerMgr
            + ", dh_sqlite.JDBC=" + hasJdbc;

        if (this.log != null) {
            this.log.info("[ext.dh] Distant Horizons reflection probe: status={}, version={}, {}",
                this.healthStatus, this.detectedVersion, this.healthDetail);
        }
    }

    @Override
    public boolean isDhAvailable() {
        return "ACTIVE".equals(this.healthStatus) || "FALLBACK".equals(this.healthStatus);
    }

    @Override
    public String getHealthStatus() {
        return this.healthStatus;
    }

    @Override
    public String getDetectedVersion() {
        return this.detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        return this.healthDetail;
    }

    @Override
    public DhOverviewSnapshot captureOverview() {
        DhOverviewSnapshot snap = new DhOverviewSnapshot();
        snap.available = isDhAvailable();

        // 1. Thread pools via ThreadPoolUtil
        captureThreadPools(snap);

        // 2. WorldChunkUpdateManager.INSTANCE.getTotalQueuedCount()
        snap.chunkUpdateQueuedCount = readChunkUpdateQueuedCount();

        // 3. SharedApi.tryGetDhServerWorld() -> loaded levels, pregen, player state manager
        Object serverWorld = tryGetDhServerWorld();
        if (serverWorld != null) {
            snap.serverWorldLoaded = true;
            readLoadedLevels(serverWorld, snap);
            readPregenStatus(serverWorld, snap);
        }

        // 4. ServerPlayerStateManager -> connected/ready players, bandwidth share, transfer queues
        Object playerMgr = resolvePlayerStateManager(serverWorld);
        if (playerMgr != null) {
            snap.playersAvailable = true;
            readPlayerSyncStats(playerMgr, snap);
        }

        return snap;
    }

    @Override
    public File resolveWorldDir() {
        try {
            File dir = DimensionManager.getCurrentSaveRootDirectory();
            if (dir != null && dir.isDirectory()) {
                return dir;
            }
        } catch (Throwable ignored) {}

        try {
            MinecraftServer server = MinecraftServer.getServer();
            if (server != null) {
                if (server.worldServers != null && server.worldServers.length > 0 && server.worldServers[0] != null) {
                    WorldServer overworld = server.worldServers[0];
                    if (overworld.getSaveHandler() != null) {
                        File d = overworld.getSaveHandler().getWorldDirectory();
                        if (d != null && d.isDirectory()) {
                            return d;
                        }
                    }
                }
                String folderName = server.getFolderName();
                if (folderName != null && !folderName.trim().isEmpty()) {
                    File f = server.getFile(folderName);
                    if (f != null && f.isDirectory()) {
                        return f;
                    }
                }
            }
        } catch (Throwable ignored) {}

        return null;
    }

    @Override
    public File resolveConfigFile() {
        try {
            Loader loader = Loader.instance();
            if (loader != null && loader.getConfigDir() != null) {
                return new File(loader.getConfigDir(), "DistantHorizons.toml");
            }
        } catch (Throwable ignored) {}
        return new File("config", "DistantHorizons.toml");
    }

    @Override
    public String resolveDimensionName(int dim) {
        try {
            WorldServer ws = DimensionManager.getWorld(dim);
            if (ws != null && ws.provider != null) {
                String n = ws.provider.getDimensionName();
                if (n != null && !n.trim().isEmpty()) {
                    return n.trim();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @Override
    public boolean isJdbcDriverAvailable() {
        return this.clsJdbcDriver != null;
    }

    @Override
    public boolean inspectSqliteReadOnly(File sqliteFile, int dim, String dimName, DhDimensionSqliteStat stat,
        List<DhBeaconCoord> beaconOut, int maxBeacons, long deadlineNs) {
        if (sqliteFile == null || !sqliteFile.isFile() || sqliteFile.length() <= 0L) {
            return false;
        }
        if (System.nanoTime() >= deadlineNs) {
            return false;
        }
        Driver driver = getOrCreateJdbcDriver();
        if (driver == null) {
            return false;
        }

        Connection conn = null;
        try {
            Properties props = new Properties();
            // SQLITE_OPEN_READONLY = 1
            props.setProperty("open_mode", "1");
            props.setProperty("busy_timeout", "1000");

            String url = "jdbc:sqlite:" + sqliteFile.getAbsolutePath();
            conn = driver.connect(url, props);
            if (conn == null) {
                return false;
            }

            // Defense-in-depth read-only guard inside SQLite session
            execPragmaQuietly(conn, "PRAGMA query_only = ON");
            execPragmaQuietly(conn, "PRAGMA busy_timeout = 1000");

            if (System.nanoTime() < deadlineNs) {
                long fullData = queryCountQuietly(conn, "SELECT COUNT(*) FROM FullData");
                if (fullData >= 0L) {
                    stat.fullDataRows = fullData;
                }
            }

            if (System.nanoTime() < deadlineNs) {
                long chunkHash = queryCountQuietly(conn, "SELECT COUNT(*) FROM ChunkHash");
                if (chunkHash >= 0L) {
                    stat.chunkHashRows = chunkHash;
                }
            }

            if (System.nanoTime() < deadlineNs && beaconOut != null && beaconOut.size() < maxBeacons) {
                int remaining = Math.min(PER_DIM_BEACON_LIMIT, maxBeacons - beaconOut.size());
                int found = queryBeaconsQuietly(conn, dim, dimName, beaconOut, remaining);
                stat.beaconCount = found;
            }

            stat.jdbcInspected = true;
            return true;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.dh] Read-only SQLite inspect skipped for {}: {}",
                    sqliteFile.getName(), t.getMessage());
            }
            return false;
        } finally {
            closeQuietly(conn);
        }
    }

    @Override
    public DhCommandResult executeServerCommand(final String operator, final String commandWithoutSlash) {
        final DhCommandResult result = new DhCommandResult();
        final String clean = commandWithoutSlash == null ? "" : commandWithoutSlash.trim();
        result.command = "/" + clean;

        MinecraftServer server = getServerSafe();
        if (server == null || server.getCommandManager() == null) {
            result.ok = false;
            result.errorMessage = "MinecraftServer is not running";
            return result;
        }

        final World fallbackWorld = (server.worldServers != null && server.worldServers.length > 0)
            ? server.worldServers[0] : null;

        ICommandSender virtualSender = new ICommandSender() {
            @Override
            public String getCommandSenderName() {
                return "GridDeck:DH:" + (operator != null && !operator.trim().isEmpty() ? operator.trim() : "OP");
            }

            @Override
            public IChatComponent func_145748_c_() {
                return new ChatComponentText(getCommandSenderName());
            }

            @Override
            public void addChatMessage(IChatComponent component) {
                if (component != null && result.lines.size() < MAX_CMD_OUTPUT_LINES) {
                    String text = component.getUnformattedText();
                    if (text != null) {
                        result.lines.add(text);
                    }
                }
            }

            @Override
            public boolean canCommandSenderUseCommand(int permLevel, String commandName) {
                return true;
            }

            @Override
            public ChunkCoordinates getPlayerCoordinates() {
                return new ChunkCoordinates(0, 64, 0);
            }

            @Override
            public World getEntityWorld() {
                return fallbackWorld;
            }
        };

        try {
            int count = server.getCommandManager().executeCommand(virtualSender, clean);
            result.ok = true;
            result.resultCount = count;
        } catch (Throwable t) {
            result.ok = false;
            result.errorMessage = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        }
        return result;
    }

    // ---- Internal reflection telemetry helpers ----

    private void captureThreadPools(DhOverviewSnapshot snap) {
        for (int i = 0; i < THREAD_POOL_SPECS.length; i++) {
            DhThreadPoolStat stat = new DhThreadPoolStat(THREAD_POOL_SPECS[i][0], THREAD_POOL_SPECS[i][1]);
            Method getter = this.mThreadPoolGetters[i];
            if (getter != null) {
                try {
                    Object exec = getter.invoke(null);
                    if (exec != null) {
                        stat.available = true;
                        populateExecutorStats(exec, stat);
                    }
                } catch (Throwable ignored) {
                    stat.available = false;
                }
            }
            snap.threadPools.add(stat);
        }
    }

    private void populateExecutorStats(Object exec, DhThreadPoolStat stat) {
        if (exec instanceof ThreadPoolExecutor) {
            ThreadPoolExecutor tpe = (ThreadPoolExecutor) exec;
            stat.activeThreads = tpe.getActiveCount();
            stat.poolSize = tpe.getPoolSize();
            stat.maxPoolSize = tpe.getMaximumPoolSize();
            stat.queueSize = tpe.getQueue() != null ? tpe.getQueue().size() : 0;
            stat.completedTasks = tpe.getCompletedTaskCount();
            stat.shutdown = tpe.isShutdown() || tpe.isTerminated();
            double avg = readAverageRunTimeMs(exec);
            if (avg >= 0.0D) {
                stat.avgRunTimeMs = avg;
            }
            return;
        }

        // DH PriorityTaskPicker.Executor or custom wrapper executor
        int active = readIntProp(exec,
            new String[] { "getRunningTaskCount", "getActiveCount", "getOccupiedThreadCount",
                "getActiveThreadCount", "runningTaskCount" },
            new String[] { "runningTaskCount", "runningTasks", "activeThreads", "occupiedThreads" },
            -1);
        int pool = readIntProp(exec,
            new String[] { "getPoolSize", "getThreadCount", "getCorePoolSize", "getMaxThreadCount" },
            new String[] { "poolSize", "threadCount", "maxThreadCount" },
            -1);
        int maxPool = readIntProp(exec,
            new String[] { "getMaximumPoolSize", "getMaxThreadCount", "getPoolSize", "getThreadCount" },
            new String[] { "maxThreadCount", "maximumPoolSize", "poolSize" },
            -1);
        int queue = readIntProp(exec,
            new String[] { "getQueueSize", "queueSize", "getQueuedTaskCount", "getRemainingTaskCount",
                "getTaskCount" },
            new String[] { "queueSize", "queuedTaskCount" },
            -1);
        if (queue < 0) {
            queue = readCollectionSizeProp(exec,
                new String[] { "getQueue", "getTaskQueue" },
                new String[] { "taskQueue", "queue", "tasks", "runnableQueue" });
        }

        long completed = readLongProp(exec,
            new String[] { "getCompletedTaskCount", "completedTaskCount" },
            new String[] { "completedTaskCount", "completedTasks" },
            0L);

        Object shutObj = invokeFirstNoArg(exec, "isShutdown", "isTerminated");
        stat.shutdown = Boolean.TRUE.equals(shutObj);

        // If executor wraps an inner ThreadPoolExecutor / PriorityTaskPicker, enrich missing metrics
        Object innerPool = readObjectFieldOrMethod(exec,
            new String[] { "getThreadPool", "getExecutor", "getPicker" },
            new String[] { "threadPool", "executor", "parent", "taskPicker", "this$0" });
        if (innerPool instanceof ThreadPoolExecutor) {
            ThreadPoolExecutor tpe = (ThreadPoolExecutor) innerPool;
            if (active < 0) active = tpe.getActiveCount();
            if (pool < 0) pool = tpe.getPoolSize();
            if (maxPool < 0) maxPool = tpe.getMaximumPoolSize();
            if (queue < 0 && tpe.getQueue() != null) queue = tpe.getQueue().size();
            if (completed <= 0L) completed = tpe.getCompletedTaskCount();
        } else if (innerPool != null && innerPool != exec) {
            if (pool < 0) {
                pool = readIntProp(innerPool,
                    new String[] { "getThreadCount", "getPoolSize", "getMaxThreadCount" },
                    new String[] { "threadCount", "maxThreadCount" },
                    -1);
            }
            if (maxPool < 0) {
                maxPool = readIntProp(innerPool,
                    new String[] { "getMaxThreadCount", "getMaximumPoolSize", "getThreadCount" },
                    new String[] { "maxThreadCount", "threadCount" },
                    -1);
            }
        }

        stat.activeThreads = Math.max(0, active);
        stat.poolSize = Math.max(0, pool);
        stat.maxPoolSize = Math.max(stat.poolSize, Math.max(0, maxPool));
        stat.queueSize = Math.max(0, queue);
        stat.completedTasks = Math.max(0L, completed);
        stat.avgRunTimeMs = readAverageRunTimeMs(exec);
    }

    private double readAverageRunTimeMs(Object exec) {
        double direct = readDoubleProp(exec,
            new String[] { "getAverageRunTimeInMs", "getAverageRunTimeMs", "getRollingAverageRunTimeInMs",
                "getAverageExecutionTimeInMs", "getRunTimeInMs", "getAvgRunTimeMs" },
            new String[] { "averageRunTimeInMs", "avgRunTimeMs" },
            -1.0D);
        if (direct >= 0.0D) {
            return direct;
        }
        // Check nested RollingAverage / Timer objects common in DH
        Object timer = readObjectFieldOrMethod(exec,
            new String[] { "getRunTimeTimer", "getAverageTimer", "getExecutionTimer" },
            new String[] { "runTimeTimer", "runTimeAverage", "executionTimer", "rollingAverage", "avgTimer" });
        if (timer != null) {
            double avg = readDoubleProp(timer,
                new String[] { "getAverage", "getAverageInMs", "getAverageTimeInMs", "getAverageTimeMs", "average" },
                new String[] { "average" },
                -1.0D);
            if (avg >= 0.0D) {
                return avg;
            }
        }
        return -1.0D;
    }

    private int readChunkUpdateQueuedCount() {
        if (this.clsChunkUpdateManager == null || this.mChunkUpdateTotalQueued == null) {
            return -1;
        }
        try {
            Object instance = null;
            if (this.fChunkUpdateInstance != null) {
                instance = this.fChunkUpdateInstance.get(null);
            }
            if (instance == null && this.mChunkUpdateGetInstance != null) {
                instance = this.mChunkUpdateGetInstance.invoke(null);
            }
            if (instance != null) {
                Object val = this.mChunkUpdateTotalQueued.invoke(instance);
                if (val instanceof Number) {
                    return ((Number) val).intValue();
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private Object tryGetDhServerWorld() {
        if (this.mTryGetDhServerWorld != null) {
            try {
                Object world = this.mTryGetDhServerWorld.invoke(null);
                if (world != null) {
                    return world;
                }
            } catch (Throwable ignored) {}
        }
        if (this.mGetAbstractDhWorld != null) {
            try {
                Object world = this.mGetAbstractDhWorld.invoke(null);
                if (world != null) {
                    return world;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void readLoadedLevels(Object serverWorld, DhOverviewSnapshot snap) {
        int count = readIntProp(serverWorld,
            new String[] { "getLoadedLevelCount", "loadedLevelCount" },
            new String[] { "loadedLevelCount" },
            -1);
        Object levelsObj = invokeFirstNoArg(serverWorld,
            "getAllLoadedLevels", "getLoadedLevels", "getAllLoadedServerLevels");
        if (levelsObj instanceof Iterable) {
            int iterCount = 0;
            for (Object lvl : (Iterable<?>) levelsObj) {
                iterCount++;
                if (lvl != null && snap.loadedLevels.size() < 128) {
                    String lvlName = extractLevelLabel(lvl);
                    if (lvlName != null && !lvlName.isEmpty()) {
                        snap.loadedLevels.add(lvlName);
                    }
                }
            }
            if (count < 0) {
                count = iterCount;
            }
        } else if (levelsObj instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) levelsObj;
            if (count < 0) {
                count = map.size();
            }
            for (Object val : map.values()) {
                if (val != null && snap.loadedLevels.size() < 128) {
                    String lvlName = extractLevelLabel(val);
                    if (lvlName != null && !lvlName.isEmpty()) {
                        snap.loadedLevels.add(lvlName);
                    }
                }
            }
        }
        snap.loadedLevelCount = Math.max(0, count);
    }

    private String extractLevelLabel(Object level) {
        Object wrapper = invokeFirstNoArg(level, "getLevelWrapper", "getServerLevelWrapper");
        Object target = wrapper != null ? wrapper : level;
        Object name = invokeFirstNoArg(target,
            "getDhIdentifier", "getKeyedIdentifier", "getDimensionName", "getName");
        if (name != null) {
            String s = String.valueOf(name).trim();
            if (!s.isEmpty()) {
                return s;
            }
        }
        return level.getClass().getSimpleName();
    }

    private void readPregenStatus(Object serverWorld, DhOverviewSnapshot snap) {
        Object pregenMgr = readObjectFieldOrMethod(serverWorld,
            new String[] { "getPregenManager" },
            new String[] { "pregenManager", "worldGenManager" });
        if (pregenMgr == null) {
            return;
        }
        Object statusObj = invokeFirstNoArg(pregenMgr, "getStatusString", "getStatus");
        if (statusObj != null) {
            String s = String.valueOf(statusObj).trim();
            if (!s.isEmpty()) {
                snap.pregen.statusString = s;
            }
        }
        Object runningPregen = invokeFirstNoArg(pregenMgr, "getRunningPregen");
        if (runningPregen != null) {
            snap.pregen.running = true;
            Object detail = invokeFirstNoArg(runningPregen, "getStatusString", "toString");
            snap.pregen.runningDetail = detail != null ? String.valueOf(detail).trim() : "Running";
        } else {
            Object isRunning = invokeFirstNoArg(pregenMgr, "isRunning", "isPregenRunning");
            snap.pregen.running = Boolean.TRUE.equals(isRunning);
        }
    }

    private Object resolvePlayerStateManager(Object serverWorld) {
        if (serverWorld != null) {
            Object mgr = readObjectFieldOrMethod(serverWorld,
                new String[] { "getServerPlayerStateManager", "getPlayerStateManager" },
                new String[] { "serverPlayerStateManager", "playerStateManager" });
            if (mgr != null) {
                return mgr;
            }
            if (this.clsServerPlayerStateManager != null) {
                Object byType = findFieldValueByType(serverWorld, this.clsServerPlayerStateManager);
                if (byType != null) {
                    return byType;
                }
            }
        }
        if (this.fPlayerStateInstance != null) {
            try {
                Object inst = this.fPlayerStateInstance.get(null);
                if (inst != null) {
                    return inst;
                }
            } catch (Throwable ignored) {}
        }
        if (this.mPlayerStateGetInstance != null) {
            try {
                Object inst = this.mPlayerStateGetInstance.invoke(null);
                if (inst != null) {
                    return inst;
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void readPlayerSyncStats(Object playerMgr, DhOverviewSnapshot snap) {
        int connectedCount = readIntProp(playerMgr,
            new String[] { "getConnectedPlayerCount", "connectedPlayerCount" },
            new String[] { "connectedPlayerCount" },
            -1);
        int readyCount = readIntProp(playerMgr,
            new String[] { "getReadyPlayerCount", "readyPlayerCount" },
            new String[] { "readyPlayerCount" },
            -1);
        int sharedBw = readIntProp(playerMgr,
            new String[] { "getSharedBandwidthLimit", "getBandwidthShare", "getPerPlayerBandwidthLimit",
                "getGlobalBandwidthShare" },
            new String[] { "sharedBandwidthLimit", "bandwidthShare" },
            0);

        Collection<?> connectedList = extractPlayerCollection(playerMgr,
            new String[] { "getConnectedPlayers", "getConnectedPlayerStates", "getPlayerStates" },
            new String[] { "connectedPlayers", "playerStates", "connectedPlayerStates" });
        Collection<?> readyList = extractPlayerCollection(playerMgr,
            new String[] { "getReadyPlayers", "getReadyPlayerStates" },
            new String[] { "readyPlayers", "readyPlayerStates" });

        if (connectedList == null && readyList != null) {
            connectedList = readyList;
        }

        int derivedReady = 0;
        if (connectedList != null) {
            for (Object ps : connectedList) {
                if (ps == null) {
                    continue;
                }
                DhPlayerSyncStat row = extractSinglePlayerSync(ps, readyList);
                if (row.ready) {
                    derivedReady++;
                }
                snap.players.add(row);
            }
            if (connectedCount < 0) {
                connectedCount = snap.players.size();
            }
        }
        if (readyCount < 0) {
            readyCount = readyList != null ? readyList.size() : derivedReady;
        }

        snap.connectedPlayerCount = Math.max(0, connectedCount);
        snap.readyPlayerCount = Math.max(0, readyCount);
        snap.sharedBandwidthLimitKBps = Math.max(0, sharedBw);
    }

    private DhPlayerSyncStat extractSinglePlayerSync(Object ps, Collection<?> readyList) {
        DhPlayerSyncStat row = new DhPlayerSyncStat();

        Object serverPlayer = readObjectFieldOrMethod(ps,
            new String[] { "getServerPlayer", "getPlayer" },
            new String[] { "serverPlayer", "player" });
        Object nameObj = serverPlayer != null
            ? invokeFirstNoArg(serverPlayer, "getName", "getUsername", "getCommandSenderName")
            : invokeFirstNoArg(ps, "getName", "getPlayerName", "getUsername");
        row.name = nameObj != null ? String.valueOf(nameObj).trim() : "Player";

        if (serverPlayer != null) {
            Object lvl = invokeFirstNoArg(serverPlayer, "getLevel", "getWorld");
            if (lvl != null) {
                row.dimension = extractLevelLabel(lvl);
            }
        }
        if (row.dimension == null || row.dimension.isEmpty()) {
            Object dimObj = invokeFirstNoArg(ps, "getDimensionName", "getLevelName");
            row.dimension = dimObj != null ? String.valueOf(dimObj).trim() : "—";
        }

        Object readyObj = invokeFirstNoArg(ps, "isReady", "isSessionReady");
        if (readyObj instanceof Boolean) {
            row.ready = ((Boolean) readyObj).booleanValue();
        } else if (readyList != null) {
            row.ready = readyList.contains(ps);
        } else {
            Object sessionCfg = readObjectFieldOrMethod(ps,
                new String[] { "getSessionConfig" },
                new String[] { "sessionConfig" });
            row.ready = sessionCfg != null;
        }

        // Per-player transfer queue size
        int qSize = readIntProp(ps,
            new String[] { "getTransferQueueSize", "getQueueSize", "getPendingTransferCount",
                "getQueuedPayloadCount" },
            new String[] { "transferQueueSize", "queueSize" },
            -1);
        if (qSize < 0) {
            Object sender = readObjectFieldOrMethod(ps,
                new String[] { "getFullDataPayloadSender", "getPayloadSender", "getNetworkSession" },
                new String[] { "fullDataPayloadSender", "payloadSender", "networkSession", "session" });
            if (sender != null) {
                qSize = readIntProp(sender,
                    new String[] { "getQueueSize", "getQueuedCount", "getPendingCount",
                        "getTransferQueueSize", "size" },
                    new String[] { "queueSize", "pendingCount" },
                    -1);
                if (qSize < 0) {
                    qSize = readCollectionSizeProp(sender,
                        new String[] { "getQueue", "getPendingTransfers", "getPendingPackets" },
                        new String[] { "payloadQueue", "queue", "pendingTransfers", "pendingPackets",
                            "outboundQueue", "transferQueue" });
                }
            }
        }
        row.transferQueueSize = Math.max(0, qSize);

        // Session config bandwidth & render distance if accessible
        Object sessionCfg = readObjectFieldOrMethod(ps,
            new String[] { "getSessionConfig" },
            new String[] { "sessionConfig" });
        if (sessionCfg != null) {
            int bw = readIntProp(sessionCfg,
                new String[] { "getBandwidthLimit", "getPlayerBandwidthLimit" },
                new String[] { "bandwidthLimit", "playerBandwidthLimit" },
                0);
            int rd = readIntProp(sessionCfg,
                new String[] { "getRenderDistanceRadius", "getMaxGenerationRequestDistance", "getRenderDistance" },
                new String[] { "renderDistanceRadius", "maxGenerationRequestDistance", "renderDistance" },
                0);
            row.bandwidthLimitKBps = Math.max(0, bw);
            row.renderDistance = Math.max(0, rd);
        }

        return row;
    }

    private Collection<?> extractPlayerCollection(Object target, String[] methods, String[] fields) {
        Object raw = readObjectFieldOrMethod(target, methods, fields);
        if (raw instanceof Collection) {
            return (Collection<?>) raw;
        }
        if (raw instanceof Map) {
            return ((Map<?, ?>) raw).values();
        }
        if (raw instanceof Iterable) {
            List<Object> list = new ArrayList<Object>();
            for (Object item : (Iterable<?>) raw) {
                list.add(item);
            }
            return list;
        }
        if (raw != null && raw.getClass().isArray()) {
            int len = Array.getLength(raw);
            List<Object> list = new ArrayList<Object>(len);
            for (int i = 0; i < len; i++) {
                list.add(Array.get(raw, i));
            }
            return list;
        }
        return null;
    }

    // ---- JDBC read-only helpers ----

    private Driver getOrCreateJdbcDriver() {
        Driver cached = this.jdbcDriverInstance;
        if (cached != null) {
            return cached;
        }
        if (this.clsJdbcDriver == null) {
            return null;
        }
        synchronized (this) {
            if (this.jdbcDriverInstance != null) {
                return this.jdbcDriverInstance;
            }
            try {
                Constructor<?> ctor = this.clsJdbcDriver.getDeclaredConstructor();
                ctor.setAccessible(true);
                Object inst = ctor.newInstance();
                if (inst instanceof Driver) {
                    this.jdbcDriverInstance = (Driver) inst;
                    return this.jdbcDriverInstance;
                }
            } catch (Throwable t) {
                if (log != null) {
                    log.debug("[ext.dh] Unable to instantiate dh_sqlite.JDBC: {}", t.getMessage());
                }
            }
            return null;
        }
    }

    private static void execPragmaQuietly(Connection conn, String sql) {
        Statement st = null;
        try {
            st = conn.createStatement();
            st.setQueryTimeout(2);
            st.execute(sql);
        } catch (Throwable ignored) {
            // open_mode=1 already guarantees read-only access
        } finally {
            closeQuietly(st);
        }
    }

    private static long queryCountQuietly(Connection conn, String sql) {
        Statement st = null;
        ResultSet rs = null;
        try {
            st = conn.createStatement();
            st.setQueryTimeout(2);
            rs = st.executeQuery(sql);
            if (rs != null && rs.next()) {
                return rs.getLong(1);
            }
        } catch (Throwable ignored) {
            // Table may not exist in an empty or older DH schema
        } finally {
            closeQuietly(rs);
            closeQuietly(st);
        }
        return -1L;
    }

    private static int queryBeaconsQuietly(Connection conn, int dim, String dimName,
        List<DhBeaconCoord> out, int limit) {
        if (limit <= 0) {
            return 0;
        }
        Statement st = null;
        ResultSet rs = null;
        int added = 0;
        try {
            st = conn.createStatement();
            st.setQueryTimeout(2);
            rs = st.executeQuery(
                "SELECT BlockPosX, BlockPosY, BlockPosZ, ColorR, ColorG, ColorB FROM BeaconBeam LIMIT "
                    + Math.min(PER_DIM_BEACON_LIMIT, limit));
            while (rs != null && rs.next() && added < limit) {
                int x = rs.getInt(1);
                int y = rs.getInt(2);
                int z = rs.getInt(3);
                int r = normalizeColorChannel(rs.getObject(4));
                int g = normalizeColorChannel(rs.getObject(5));
                int b = normalizeColorChannel(rs.getObject(6));
                out.add(new DhBeaconCoord(dim, dimName, x, y, z, r, g, b));
                added++;
            }
        } catch (Throwable ignored) {
            // BeaconBeam table absent on older schemas or dimensions without beacons
        } finally {
            closeQuietly(rs);
            closeQuietly(st);
        }
        return added;
    }

    private static int normalizeColorChannel(Object raw) {
        if (raw == null) {
            return 255;
        }
        if (raw instanceof Float || raw instanceof Double) {
            double d = ((Number) raw).doubleValue();
            if (d > 0.0D && d <= 1.0D) {
                return Math.max(0, Math.min(255, (int) Math.round(d * 255.0D)));
            }
            return Math.max(0, Math.min(255, (int) Math.round(d)));
        }
        if (raw instanceof Number) {
            return Math.max(0, Math.min(255, ((Number) raw).intValue()));
        }
        try {
            return Math.max(0, Math.min(255, Integer.parseInt(String.valueOf(raw).trim())));
        } catch (Exception ignored) {
            return 255;
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {}
        }
    }

    // ---- Mod & Minecraft server helpers ----

    private static boolean detectModLoaded() {
        try {
            return Loader.isModLoaded(MOD_ID);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String detectDhModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get(MOD_ID);
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            return Loader.isModLoaded(MOD_ID) ? "unknown" : "not_loaded";
        } catch (Throwable ignored) {
            return "not_loaded";
        }
    }

    private static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ---- Pure reflection primitives ----

    private static Class<?> loadFirstClass(String... names) {
        if (names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            try {
                return Class.forName(names[i]);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null || name == null) {
            return null;
        }
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Method findFirstMethod(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            Method m = findMethod(cls, names[i]);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null || name == null) {
            return null;
        }
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object findFieldValueByType(Object target, Class<?> expectedType) {
        if (target == null || expectedType == null) {
            return null;
        }
        Class<?> cur = target.getClass();
        while (cur != null && cur != Object.class) {
            Field[] fields = cur.getDeclaredFields();
            for (int i = 0; i < fields.length; i++) {
                Field f = fields[i];
                if (expectedType.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(target);
                        if (v != null) {
                            return v;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Object invokeFirstNoArg(Object target, String... methodNames) {
        if (target == null || methodNames == null) {
            return null;
        }
        Class<?> cls = target.getClass();
        for (int i = 0; i < methodNames.length; i++) {
            Method m = findMethod(cls, methodNames[i]);
            if (m != null) {
                try {
                    return m.invoke(target);
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Object readObjectFieldOrMethod(Object target, String[] methods, String[] fields) {
        if (target == null) {
            return null;
        }
        if (methods != null) {
            Object v = invokeFirstNoArg(target, methods);
            if (v != null) {
                return v;
            }
        }
        if (fields != null) {
            Class<?> cls = target.getClass();
            for (int i = 0; i < fields.length; i++) {
                Field f = findField(cls, fields[i]);
                if (f != null) {
                    try {
                        Object v = f.get(target);
                        if (v != null) {
                            return v;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static int readIntProp(Object target, String[] methods, String[] fields, int def) {
        Object val = readObjectFieldOrMethod(target, methods, fields);
        if (val instanceof AtomicInteger) {
            return ((AtomicInteger) val).get();
        }
        if (val instanceof AtomicLong) {
            return (int) ((AtomicLong) val).get();
        }
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        return def;
    }

    private static long readLongProp(Object target, String[] methods, String[] fields, long def) {
        Object val = readObjectFieldOrMethod(target, methods, fields);
        if (val instanceof AtomicLong) {
            return ((AtomicLong) val).get();
        }
        if (val instanceof AtomicInteger) {
            return ((AtomicInteger) val).get();
        }
        if (val instanceof Number) {
            return ((Number) val).longValue();
        }
        return def;
    }

    private static double readDoubleProp(Object target, String[] methods, String[] fields, double def) {
        Object val = readObjectFieldOrMethod(target, methods, fields);
        if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                return d;
            }
        }
        return def;
    }

    private static int readCollectionSizeProp(Object target, String[] methods, String[] fields) {
        Object val = readObjectFieldOrMethod(target, methods, fields);
        if (val instanceof Collection) {
            return ((Collection<?>) val).size();
        }
        if (val instanceof Map) {
            return ((Map<?, ?>) val).size();
        }
        if (val != null) {
            Object sz = invokeFirstNoArg(val, "size", "getSize", "length");
            if (sz instanceof Number) {
                return ((Number) sz).intValue();
            }
        }
        return -1;
    }
}
