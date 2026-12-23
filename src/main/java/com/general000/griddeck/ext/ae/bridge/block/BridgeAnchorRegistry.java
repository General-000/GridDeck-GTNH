package com.general000.griddeck.ext.ae.bridge.block;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.ForgeDirection;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import appeng.api.networking.IGrid;
import appeng.api.networking.IGridBlock;
import appeng.api.networking.IGridHost;
import appeng.api.networking.IGridNode;
import appeng.api.util.DimensionalCoord;
import appeng.api.util.IReadOnlyCollection;

/**
 * Thread-safe registry of loaded AE2 network anchors:
 * <ul>
 *   <li>Dual-side mode: physical {@link TileAeBridge} blocks placed in the world.</li>
 *   <li>{@code compat.serverOnlyMode = true}: anchorless discovery via AE2 {@code TickHandler.INSTANCE.getGridList()}
 *       (primary, O(grids)) with fallback scan of already-loaded chunk {@code chunkTileEntityMap} (which includes
 *       non-ticking {@code AEBaseTile} blocks excluded from {@code World.loadedTileEntityList}), deduplicated by
 *       {@link IGrid} instance ({@link ServerOnlyAeAnchor}), with persisted custom aliases in
 *       {@code <dataDir>/ae-virtual-names.json}.</li>
 * </ul>
 */
public final class BridgeAnchorRegistry {

    public static final int MAX_SCAN_TES = 25_000;
    public static final int MAX_VIRTUAL_NETWORKS = 64;
    private static final int MAX_NODES_PER_GRID_PICK = 512;
    private static final long DISCOVERY_COOLDOWN_MS = 2_000L;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Object NAMES_LOCK = new Object();

    private static final Map<String, TileAeBridge> ANCHORS = new ConcurrentHashMap<String, TileAeBridge>();
    private static final Map<String, AeNetworkAnchor> VIRTUAL_ANCHORS = new ConcurrentHashMap<String, AeNetworkAnchor>();
    private static final Map<String, String> VIRTUAL_NAMES = new ConcurrentHashMap<String, String>();

    private static volatile boolean serverOnlyDiscoveryEnabled = false;
    private static volatile File virtualNamesFile = null;
    private static volatile Logger logger = null;
    private static volatile long lastDiscoveryMs = 0L;
    private static volatile Supplier<List<AeNetworkAnchor>> testVirtualScanner = null;

    // Cached reflection handles for appeng.hooks.TickHandler.INSTANCE.getGridList()
    private static volatile boolean tickHandlerProbed = false;
    private static volatile Object tickHandlerInstance = null;
    private static volatile Method tickHandlerGetGridList = null;

    private BridgeAnchorRegistry() {}

    /**
     * Enables or disables anchorless world-scan AE2 discovery (invoked from {@code AeExtension.onEnable}).
     */
    public static void configureServerOnlyMode(boolean enabled, File dataDir, Logger log) {
        serverOnlyDiscoveryEnabled = enabled;
        logger = log;
        lastDiscoveryMs = 0L;
        VIRTUAL_ANCHORS.clear();
        VIRTUAL_NAMES.clear();
        virtualNamesFile = (enabled && dataDir != null) ? new File(dataDir, "ae-virtual-names.json") : null;
        if (enabled && virtualNamesFile != null) {
            loadVirtualNames();
        }
    }

    public static boolean isServerOnlyDiscoveryEnabled() {
        return serverOnlyDiscoveryEnabled;
    }

    /** Test-only hook allowing pure-Java JUnit verification of serverOnly discovery without MinecraftServer. */
    public static void setVirtualScannerForTest(Supplier<List<AeNetworkAnchor>> scanner) {
        testVirtualScanner = scanner;
        lastDiscoveryMs = 0L;
        VIRTUAL_ANCHORS.clear();
    }

    public static void register(TileAeBridge tile) {
        if (tile == null) return;
        ANCHORS.put(tile.getBridgeId(), tile);
    }

    public static void unregister(TileAeBridge tile) {
        if (tile == null) return;
        ANCHORS.remove(tile.getBridgeId(), tile);
    }

    public static AeNetworkAnchor get(String bridgeId) {
        if (bridgeId == null) return null;
        TileAeBridge te = ANCHORS.get(bridgeId);
        if (te != null) {
            if (te.isInvalid() || te.getWorldObj() == null) {
                ANCHORS.remove(bridgeId, te);
            } else {
                return te;
            }
        }
        if (serverOnlyDiscoveryEnabled) {
            AeNetworkAnchor virt = VIRTUAL_ANCHORS.get(bridgeId);
            if (virt != null && virt.getActiveGrid() != null) {
                return virt;
            }
            refreshVirtualAnchorsIfNeeded(true);
            virt = VIRTUAL_ANCHORS.get(bridgeId);
            if (virt != null && virt.getActiveGrid() != null) {
                return virt;
            }
        }
        return null;
    }

    public static List<AeNetworkAnchor> listAll() {
        List<AeNetworkAnchor> out = new ArrayList<AeNetworkAnchor>();
        IdentityHashMap<IGrid, Boolean> coveredGrids = new IdentityHashMap<IGrid, Boolean>();
        for (TileAeBridge te : ANCHORS.values()) {
            if (te == null || te.isInvalid() || te.getWorldObj() == null) {
                if (te != null) ANCHORS.remove(te.getBridgeId(), te);
                continue;
            }
            out.add(te);
            IGrid g = te.getActiveGrid();
            if (g != null) {
                coveredGrids.put(g, Boolean.TRUE);
            }
        }
        if (serverOnlyDiscoveryEnabled) {
            refreshVirtualAnchorsIfNeeded(false);
            List<AeNetworkAnchor> vList = new ArrayList<AeNetworkAnchor>(VIRTUAL_ANCHORS.values());
            Collections.sort(vList, new Comparator<AeNetworkAnchor>() {
                @Override
                public int compare(AeNetworkAnchor a, AeNetworkAnchor b) {
                    return a.getBridgeId().compareTo(b.getBridgeId());
                }
            });
            for (AeNetworkAnchor v : vList) {
                if (v == null) continue;
                IGrid g = v.getActiveGrid();
                if (g == null) {
                    VIRTUAL_ANCHORS.remove(v.getBridgeId(), v);
                    continue;
                }
                if (coveredGrids.containsKey(g)) {
                    continue;
                }
                coveredGrids.put(g, Boolean.TRUE);
                out.add(v);
            }
        }
        return Collections.unmodifiableList(out);
    }

    public static int getVirtualAnchorCount() {
        return VIRTUAL_ANCHORS.size();
    }

    public static void clear() {
        ANCHORS.clear();
        VIRTUAL_ANCHORS.clear();
        VIRTUAL_NAMES.clear();
        serverOnlyDiscoveryEnabled = false;
        virtualNamesFile = null;
        testVirtualScanner = null;
        lastDiscoveryMs = 0L;
    }

    public static String getVirtualCustomName(String bridgeId) {
        return bridgeId != null ? VIRTUAL_NAMES.get(bridgeId) : null;
    }

    public static void setVirtualCustomName(String bridgeId, String name) {
        if (bridgeId == null || bridgeId.trim().isEmpty()) return;
        String clean = name != null ? name.trim() : "";
        synchronized (NAMES_LOCK) {
            if (clean.isEmpty()) {
                VIRTUAL_NAMES.remove(bridgeId);
            } else {
                VIRTUAL_NAMES.put(bridgeId, clean);
            }
            saveVirtualNames();
        }
    }

    /**
     * Scores a candidate {@link IGridHost} tile class for canonical representative selection.
     * Controllers always beat generic drives/interfaces, which beat cables/buses.
     */
    public static int scoreHostClassName(String simpleOrFullClassName) {
        if (simpleOrFullClassName == null) return 1;
        String lower = simpleOrFullClassName.toLowerCase(Locale.ROOT);
        if (lower.contains("controller")) return 4;
        if (lower.contains("quantum")) return 3;
        if (lower.contains("drive") || lower.contains("chest") || lower.contains("interface")) return 2;
        return 1;
    }

    /**
     * Deterministic tie-break order: higher priority score wins; on ties, smaller (dim, x, y, z) wins.
     */
    public static boolean isBetterCandidate(
        int scoreA, int dimA, int xA, int yA, int zA,
        int scoreB, int dimB, int xB, int yB, int zB) {
        if (scoreA != scoreB) return scoreA > scoreB;
        if (dimA != dimB) return dimA < dimB;
        if (xA != xB) return xA < xB;
        if (yA != yB) return yA < yB;
        return zA < zB;
    }

    public static String formatVirtualBridgeId(int dim, int x, int y, int z) {
        return "auto_" + dim + "_" + x + "_" + y + "_" + z;
    }

    /**
     * Pure-Java canonical representative descriptor used both by world-scan discovery and offline JUnit tests.
     */
    public static final class DiscoveredHostSpec {
        public final Object gridIdentity;
        public final String className;
        public final int dim;
        public final int x;
        public final int y;
        public final int z;

        public DiscoveredHostSpec(Object gridIdentity, String className, int dim, int x, int y, int z) {
            this.gridIdentity = gridIdentity;
            this.className = className;
            this.dim = dim;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    /**
     * Deduplicates loaded AE2 host candidates by {@code gridIdentity} reference equality and selects
     * the single highest-priority canonical host per distinct ME network (Controller > Quantum > Drive/Interface > Cable,
     * deterministic {@code (dim, x, y, z)} tie-break).
     */
    public static List<DiscoveredHostSpec> selectCanonicalHosts(List<DiscoveredHostSpec> hosts, int maxNetworks) {
        if (hosts == null || hosts.isEmpty() || maxNetworks <= 0) {
            return Collections.emptyList();
        }
        IdentityHashMap<Object, DiscoveredHostSpec> bestByGrid = new IdentityHashMap<Object, DiscoveredHostSpec>();
        for (DiscoveredHostSpec cand : hosts) {
            if (cand == null || cand.gridIdentity == null) continue;
            int score = scoreHostClassName(cand.className);
            DiscoveredHostSpec existing = bestByGrid.get(cand.gridIdentity);
            if (existing == null) {
                if (bestByGrid.size() >= maxNetworks) continue;
                bestByGrid.put(cand.gridIdentity, cand);
            } else {
                int existingScore = scoreHostClassName(existing.className);
                if (isBetterCandidate(score, cand.dim, cand.x, cand.y, cand.z,
                    existingScore, existing.dim, existing.x, existing.y, existing.z)) {
                    bestByGrid.put(cand.gridIdentity, cand);
                }
            }
        }
        List<DiscoveredHostSpec> out = new ArrayList<DiscoveredHostSpec>(bestByGrid.values());
        Collections.sort(out, new Comparator<DiscoveredHostSpec>() {
            @Override
            public int compare(DiscoveredHostSpec a, DiscoveredHostSpec b) {
                return formatVirtualBridgeId(a.dim, a.x, a.y, a.z)
                    .compareTo(formatVirtualBridgeId(b.dim, b.x, b.y, b.z));
            }
        });
        return out;
    }

    private static final class GridCandidate {
        IGridNode node;
        TileEntity te;
        IGridHost host;
        ForgeDirection side;
        World world;
        int score;
        int dim;
        int x;
        int y;
        int z;
        String label;
    }

    private static void refreshVirtualAnchorsIfNeeded(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && lastDiscoveryMs > 0L && (now - lastDiscoveryMs) < DISCOVERY_COOLDOWN_MS) {
            return;
        }
        lastDiscoveryMs = now;

        Supplier<List<AeNetworkAnchor>> injected = testVirtualScanner;
        if (injected != null) {
            List<AeNetworkAnchor> discovered = injected.get();
            Map<String, AeNetworkAnchor> next = new LinkedHashMap<String, AeNetworkAnchor>();
            if (discovered != null) {
                for (AeNetworkAnchor a : discovered) {
                    if (a != null && a.getBridgeId() != null) {
                        next.put(a.getBridgeId(), a);
                    }
                }
            }
            VIRTUAL_ANCHORS.clear();
            VIRTUAL_ANCHORS.putAll(next);
            return;
        }

        IdentityHashMap<IGrid, GridCandidate> byGrid = new IdentityHashMap<IGrid, GridCandidate>();

        // 1. Primary O(grids) discovery via AE2 TickHandler.INSTANCE.getGridList()
        discoverViaAe2TickHandler(byGrid);

        // 2. Fallback scan of already-loaded chunk TileEntity maps (catches non-ticking AEBaseTile!)
        if (byGrid.isEmpty()) {
            discoverViaLoadedChunks(byGrid);
        }

        Map<String, AeNetworkAnchor> next = new LinkedHashMap<String, AeNetworkAnchor>();
        for (GridCandidate cand : byGrid.values()) {
            String id = formatVirtualBridgeId(cand.dim, cand.x, cand.y, cand.z);
            next.put(id, new ServerOnlyAeAnchor(
                id, cand.node, cand.te, cand.host, cand.side, cand.world,
                cand.dim, cand.x, cand.y, cand.z, cand.label));
        }
        VIRTUAL_ANCHORS.clear();
        VIRTUAL_ANCHORS.putAll(next);
    }

    private static void probeAe2TickHandler() {
        if (tickHandlerProbed) return;
        tickHandlerProbed = true;
        try {
            Class<?> cls = Class.forName("appeng.hooks.TickHandler");
            Field fInst = cls.getField("INSTANCE");
            Object inst = fInst.get(null);
            Method mList = cls.getMethod("getGridList");
            if (inst != null && mList != null) {
                tickHandlerInstance = inst;
                tickHandlerGetGridList = mList;
            }
        } catch (Throwable t) {
            if (logger != null) {
                logger.debug("[ext.ae] TickHandler.INSTANCE.getGridList() unavailable, using chunk scan fallback: {}",
                    t.getMessage());
            }
        }
    }

    private static void discoverViaAe2TickHandler(IdentityHashMap<IGrid, GridCandidate> byGrid) {
        probeAe2TickHandler();
        if (tickHandlerInstance == null || tickHandlerGetGridList == null) {
            return;
        }
        Object rawIterable;
        try {
            rawIterable = tickHandlerGetGridList.invoke(tickHandlerInstance);
        } catch (Throwable t) {
            return;
        }
        if (!(rawIterable instanceof Iterable)) {
            return;
        }
        List<Object> gridSnapshot = new ArrayList<Object>();
        try {
            for (Object g : (Iterable<?>) rawIterable) {
                if (g instanceof IGrid) {
                    gridSnapshot.add(g);
                }
            }
        } catch (Throwable ignored) {}

        for (int gi = 0; gi < gridSnapshot.size() && byGrid.size() < MAX_VIRTUAL_NETWORKS; gi++) {
            IGrid grid = (IGrid) gridSnapshot.get(gi);
            if (grid == null || byGrid.containsKey(grid)) continue;
            IReadOnlyCollection<IGridNode> nodes;
            try {
                nodes = grid.getNodes();
            } catch (Throwable ignored) {
                continue;
            }
            if (nodes == null || nodes.isEmpty()) continue;

            GridCandidate best = null;
            int inspected = 0;
            for (IGridNode node : nodes) {
                if (inspected >= MAX_NODES_PER_GRID_PICK) break;
                if (node == null) continue;
                inspected++;

                IGridHost host;
                IGridBlock gb;
                try {
                    host = node.getMachine();
                    gb = node.getGridBlock();
                } catch (Throwable ignored) {
                    continue;
                }
                if (host == null || gb == null) continue;

                DimensionalCoord loc;
                try {
                    loc = gb.getLocation();
                } catch (Throwable ignored) {
                    continue;
                }
                World world = loc != null ? loc.getWorld() : node.getWorld();
                if (world == null || world.isRemote || world.provider == null) continue;
                TileEntity te = (host instanceof TileEntity) ? (TileEntity) host : null;
                if (te != null && (te.isInvalid() || te.getWorldObj() == null)) continue;

                int dim = world.provider.dimensionId;
                int x = loc != null ? loc.x : (te != null ? te.xCoord : 0);
                int y = loc != null ? loc.y : (te != null ? te.yCoord : 0);
                int z = loc != null ? loc.z : (te != null ? te.zCoord : 0);
                int score = scoreHostClassName(host.getClass().getSimpleName());

                if (best == null || isBetterCandidate(
                    score, dim, x, y, z,
                    best.score, best.dim, best.x, best.y, best.z)) {
                    GridCandidate cand = new GridCandidate();
                    cand.node = node;
                    cand.te = te;
                    cand.host = host;
                    cand.side = ForgeDirection.UNKNOWN;
                    cand.world = world;
                    cand.score = score;
                    cand.dim = dim;
                    cand.x = x;
                    cand.y = y;
                    cand.z = z;
                    cand.label = score >= 4 ? "ME 控制器网络" : "AE2 自动发现网络";
                    best = cand;
                }
            }
            if (best != null) {
                byGrid.put(grid, best);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void discoverViaLoadedChunks(IdentityHashMap<IGrid, GridCandidate> byGrid) {
        WorldServer[] worlds;
        try {
            worlds = DimensionManager.getWorlds();
        } catch (Throwable t) {
            return;
        }
        if (worlds == null || worlds.length == 0) {
            return;
        }

        int scanned = 0;
        for (int wi = 0; wi < worlds.length && scanned < MAX_SCAN_TES; wi++) {
            WorldServer ws = worlds[wi];
            if (ws == null || ws.provider == null || ws.theChunkProviderServer == null) continue;
            int dim = ws.provider.dimensionId;
            List<Object> loadedChunks;
            try {
                Collection<?> rawChunks = ws.theChunkProviderServer.loadedChunks;
                if (rawChunks == null || rawChunks.isEmpty()) continue;
                loadedChunks = new ArrayList<Object>(rawChunks);
            } catch (Throwable ignored) {
                continue;
            }
            for (int ci = 0; ci < loadedChunks.size() && scanned < MAX_SCAN_TES; ci++) {
                Object rawChunk = loadedChunks.get(ci);
                if (!(rawChunk instanceof Chunk)) continue;
                Chunk chunk = (Chunk) rawChunk;
                if (chunk.chunkTileEntityMap == null || chunk.chunkTileEntityMap.isEmpty()) continue;
                Collection<Object> chunkTes;
                try {
                    chunkTes = new ArrayList<Object>(chunk.chunkTileEntityMap.values());
                } catch (Throwable ignored) {
                    continue;
                }
                for (Object raw : chunkTes) {
                    if (scanned >= MAX_SCAN_TES) break;
                    scanned++;
                    if (!(raw instanceof TileEntity) || !(raw instanceof IGridHost)) continue;
                    TileEntity te = (TileEntity) raw;
                    if (te.isInvalid() || te.getWorldObj() == null) continue;

                    IGridHost host = (IGridHost) raw;
                    ForgeDirection foundSide = ForgeDirection.UNKNOWN;
                    IGridNode node = null;
                    try {
                        node = host.getGridNode(ForgeDirection.UNKNOWN);
                        if (node == null) {
                            for (ForgeDirection dir : ForgeDirection.VALID_DIRECTIONS) {
                                node = host.getGridNode(dir);
                                if (node != null) {
                                    foundSide = dir;
                                    break;
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (node == null) continue;

                    IGrid grid;
                    try {
                        grid = node.getGrid();
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (grid == null) continue;

                    int score = scoreHostClassName(te.getClass().getSimpleName());
                    GridCandidate existing = byGrid.get(grid);
                    if (existing == null || isBetterCandidate(
                        score, dim, te.xCoord, te.yCoord, te.zCoord,
                        existing.score, existing.dim, existing.x, existing.y, existing.z)) {
                        if (existing == null && byGrid.size() >= MAX_VIRTUAL_NETWORKS) {
                            continue;
                        }
                        GridCandidate cand = new GridCandidate();
                        cand.node = node;
                        cand.te = te;
                        cand.host = host;
                        cand.side = foundSide;
                        cand.world = te.getWorldObj();
                        cand.score = score;
                        cand.dim = dim;
                        cand.x = te.xCoord;
                        cand.y = te.yCoord;
                        cand.z = te.zCoord;
                        cand.label = score >= 4 ? "ME 控制器网络" : "AE2 自动发现网络";
                        byGrid.put(grid, cand);
                    }
                }
            }
        }
    }

    private static void loadVirtualNames() {
        File f = virtualNamesFile;
        if (f == null || !f.isFile()) return;
        synchronized (NAMES_LOCK) {
            try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
                Type mapType = new TypeToken<Map<String, String>>() {}.getType();
                Map<String, String> loaded = GSON.fromJson(r, mapType);
                if (loaded != null) {
                    VIRTUAL_NAMES.clear();
                    for (Map.Entry<String, String> e : loaded.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && !e.getValue().trim().isEmpty()) {
                            VIRTUAL_NAMES.put(e.getKey(), e.getValue().trim());
                        }
                    }
                }
            } catch (Throwable t) {
                if (logger != null) {
                    logger.warn("[ext.ae] Failed loading ae-virtual-names.json: {}", t.getMessage());
                }
            }
        }
    }

    private static void saveVirtualNames() {
        File f = virtualNamesFile;
        if (f == null) return;
        try {
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
                GSON.toJson(new LinkedHashMap<String, String>(VIRTUAL_NAMES), w);
            }
        } catch (Throwable t) {
            if (logger != null) {
                logger.warn("[ext.ae] Failed saving ae-virtual-names.json: {}", t.getMessage());
            }
        }
    }
}
