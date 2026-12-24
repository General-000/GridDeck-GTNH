package com.general000.griddeck.ext.ae.bridge.block;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Type;
import java.util.ArrayList;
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
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.ForgeDirection;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.AtomicJsonStore;
import com.general000.griddeck.core.util.ExtReflectUtil;
import com.general000.griddeck.core.util.LoadedChunkTeScanner;
import com.general000.griddeck.ext.ae.service.AeGuard;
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
 *       (primary, O(grids)) with fallback scan of already-loaded chunks via {@link LoadedChunkTeScanner} ONLY when
 *       {@code TickHandler.getGridList()} reflection is unavailable (with >= 30s empty-world backoff).</li>
 *   <li>Atomic immutable map swap guarantees zero transient empty-map window during refresh.</li>
 *   <li>Prefers stable AE2 {@code IGridStorage.getID()} ({@code "auto_g_<id>"}) with controller resolution via
 *       {@code grid.getMachines(TileController.class)} and automatic coordinate alias resolution.</li>
 * </ul>
 */
public final class BridgeAnchorRegistry {

    public static final int MAX_SCAN_TES = 25_000;
    public static final int MAX_VIRTUAL_NETWORKS = 64;
    private static final int MAX_NODES_PER_GRID_PICK = 512;
    private static final long DISCOVERY_COOLDOWN_MS = 2_000L;
    private static final long FORCE_DISCOVERY_COOLDOWN_MS = 2_000L;
    private static final long EMPTY_CHUNK_SCAN_BACKOFF_MS = 30_000L;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type NAMES_MAP_TYPE = new TypeToken<Map<String, String>>() {}.getType();
    private static final Object NAMES_LOCK = new Object();
    private static final Object REFRESH_LOCK = new Object();

    private static final Map<String, TileAeBridge> ANCHORS = new ConcurrentHashMap<String, TileAeBridge>();
    private static volatile Map<String, AeNetworkAnchor> virtualAnchors = Collections.emptyMap();
    private static volatile Map<String, String> virtualAliases = Collections.emptyMap();
    private static final Map<String, String> VIRTUAL_NAMES = new ConcurrentHashMap<String, String>();

    private static volatile boolean serverOnlyDiscoveryEnabled = false;
    private static volatile File virtualNamesFile = null;
    private static volatile Logger logger = null;
    private static volatile long lastDiscoveryMs = 0L;
    private static volatile long lastForceDiscoveryMs = 0L;
    private static volatile long lastEmptyChunkScanMs = 0L;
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
        synchronized (REFRESH_LOCK) {
            serverOnlyDiscoveryEnabled = enabled;
            logger = log;
            lastDiscoveryMs = 0L;
            lastForceDiscoveryMs = 0L;
            lastEmptyChunkScanMs = 0L;
            virtualAnchors = Collections.emptyMap();
            virtualAliases = Collections.emptyMap();
        }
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
        synchronized (REFRESH_LOCK) {
            testVirtualScanner = scanner;
            lastDiscoveryMs = 0L;
            lastForceDiscoveryMs = 0L;
            lastEmptyChunkScanMs = 0L;
            virtualAnchors = Collections.emptyMap();
            virtualAliases = Collections.emptyMap();
        }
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
            AeNetworkAnchor virt = lookupVirtual(bridgeId);
            if (virt != null && virt.getActiveGrid() != null) {
                return virt;
            }
            refreshVirtualAnchorsIfNeeded(true);
            virt = lookupVirtual(bridgeId);
            if (virt != null && virt.getActiveGrid() != null) {
                return virt;
            }
        }
        return null;
    }

    private static AeNetworkAnchor lookupVirtual(String bridgeId) {
        Map<String, AeNetworkAnchor> snap = virtualAnchors;
        AeNetworkAnchor direct = snap.get(bridgeId);
        if (direct != null) {
            return direct;
        }
        String aliasTarget = virtualAliases.get(bridgeId);
        return aliasTarget != null ? snap.get(aliasTarget) : null;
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
            Map<String, AeNetworkAnchor> snap = virtualAnchors;
            List<AeNetworkAnchor> vList = new ArrayList<AeNetworkAnchor>(snap.values());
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
        return virtualAnchors.size();
    }

    public static void clear() {
        ANCHORS.clear();
        synchronized (REFRESH_LOCK) {
            virtualAnchors = Collections.emptyMap();
            virtualAliases = Collections.emptyMap();
            serverOnlyDiscoveryEnabled = false;
            testVirtualScanner = null;
            lastDiscoveryMs = 0L;
            lastForceDiscoveryMs = 0L;
            lastEmptyChunkScanMs = 0L;
        }
        VIRTUAL_NAMES.clear();
        virtualNamesFile = null;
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

    public static String formatStableVirtualBridgeId(long storageId) {
        return "auto_g_" + storageId;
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
        IGrid grid;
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
        synchronized (REFRESH_LOCK) {
            long now = System.currentTimeMillis();
            if (force) {
                if (lastForceDiscoveryMs > 0L && (now - lastForceDiscoveryMs) < FORCE_DISCOVERY_COOLDOWN_MS) {
                    return;
                }
                lastForceDiscoveryMs = now;
            } else {
                if (lastDiscoveryMs > 0L && (now - lastDiscoveryMs) < DISCOVERY_COOLDOWN_MS) {
                    return;
                }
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
                virtualAnchors = Collections.unmodifiableMap(next);
                virtualAliases = Collections.emptyMap();
                return;
            }

            IdentityHashMap<IGrid, GridCandidate> byGrid = new IdentityHashMap<IGrid, GridCandidate>();

            // 1. Primary O(grids) discovery via AE2 TickHandler.INSTANCE.getGridList()
            boolean tickHandlerOk = discoverViaAe2TickHandler(byGrid);

            // 2. Fallback scan of already-loaded chunks ONLY if TickHandler handle is unavailable
            //    (with >= 30s empty-world backoff to prevent repeating 25k TE scans on AE-empty worlds).
            if (!tickHandlerOk) {
                if (lastEmptyChunkScanMs == 0L || (now - lastEmptyChunkScanMs) >= EMPTY_CHUNK_SCAN_BACKOFF_MS) {
                    discoverViaLoadedChunks(byGrid);
                    if (byGrid.isEmpty()) {
                        lastEmptyChunkScanMs = now;
                    } else {
                        lastEmptyChunkScanMs = 0L;
                    }
                }
            }

            Map<String, AeNetworkAnchor> next = new LinkedHashMap<String, AeNetworkAnchor>();
            Map<String, String> nextAliases = new LinkedHashMap<String, String>();
            for (GridCandidate cand : byGrid.values()) {
                String coordId = formatVirtualBridgeId(cand.dim, cand.x, cand.y, cand.z);
                long storageId = resolveGridStorageId(cand.grid);
                String id = storageId > 0L ? formatStableVirtualBridgeId(storageId) : coordId;
                if (next.containsKey(id)) {
                    id = coordId;
                }
                if (!id.equals(coordId)) {
                    nextAliases.put(coordId, id);
                }
                next.put(id, new ServerOnlyAeAnchor(
                    id, coordId, cand.node, cand.te, cand.host, cand.side, cand.world,
                    cand.dim, cand.x, cand.y, cand.z, cand.label));
            }
            // Atomic immutable swap: zero transient empty-map window for concurrent readers!
            virtualAnchors = Collections.unmodifiableMap(next);
            virtualAliases = Collections.unmodifiableMap(nextAliases);
        }
    }

    private static long resolveGridStorageId(IGrid grid) {
        if (grid == null) {
            return -1L;
        }
        try {
            Method mStorage = ExtReflectUtil.findMethod(grid.getClass(), "getMyStorage");
            if (mStorage == null) {
                return -1L;
            }
            Object storage = mStorage.invoke(grid);
            if (storage == null) {
                return -1L;
            }
            Method mId = ExtReflectUtil.findMethod(storage.getClass(), "getID");
            if (mId == null) {
                return -1L;
            }
            Object idObj = mId.invoke(storage);
            if (idObj instanceof Number) {
                return ((Number) idObj).longValue();
            }
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.gridStorageId", "IGrid.getMyStorage().getID() failed", t);
        }
        return -1L;
    }

    private static void probeAe2TickHandler() {
        if (tickHandlerProbed) return;
        tickHandlerProbed = true;
        try {
            Class<?> cls = ExtReflectUtil.loadClass("appeng.hooks.TickHandler");
            if (cls == null) {
                return;
            }
            Field fInst = ExtReflectUtil.findField(cls, "INSTANCE");
            Object inst = fInst != null ? fInst.get(null) : null;
            Method mList = ExtReflectUtil.findMethod(cls, "getGridList");
            if (inst != null && mList != null) {
                tickHandlerInstance = inst;
                tickHandlerGetGridList = mList;
            }
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.tickHandlerProbe", "TickHandler.INSTANCE.getGridList() probe failed", t);
        }
    }

    /**
     * @return {@code true} if {@code TickHandler.INSTANCE.getGridList()} succeeded (even when 0 grids exist);
     *         {@code false} only when the reflection handle is unavailable or failed.
     */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static boolean discoverViaAe2TickHandler(IdentityHashMap<IGrid, GridCandidate> byGrid) {
        probeAe2TickHandler();
        if (tickHandlerInstance == null || tickHandlerGetGridList == null) {
            return false;
        }
        Object rawIterable;
        try {
            rawIterable = tickHandlerGetGridList.invoke(tickHandlerInstance);
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.tickHandlerInvoke", "TickHandler.getGridList() invoke failed", t);
            return false;
        }
        if (!(rawIterable instanceof Iterable)) {
            return false;
        }
        List<IGrid> gridSnapshot = new ArrayList<IGrid>();
        try {
            for (Object g : (Iterable<?>) rawIterable) {
                if (g instanceof IGrid) {
                    gridSnapshot.add((IGrid) g);
                }
            }
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.tickHandlerIter", "TickHandler.getGridList() iteration failed", t);
            return false;
        }

        Class<?> controllerCls = ExtReflectUtil.loadClass("appeng.tile.networking.TileController");
        for (int gi = 0; gi < gridSnapshot.size() && byGrid.size() < MAX_VIRTUAL_NETWORKS; gi++) {
            IGrid grid = gridSnapshot.get(gi);
            if (grid == null || byGrid.containsKey(grid)) continue;

            GridCandidate best = null;

            // Prefer direct controller lookup via grid.getMachines(TileController.class) so large (>512 node)
            // networks always discover their canonical ME Controller deterministically!
            if (controllerCls != null && IGridHost.class.isAssignableFrom(controllerCls)) {
                try {
                    Object rawControllers = grid.getMachines((Class) controllerCls);
                    if (rawControllers instanceof Iterable) {
                        for (Object obj : (Iterable<?>) rawControllers) {
                            if (obj instanceof IGridNode) {
                                best = considerGridNode(grid, (IGridNode) obj, best);
                            }
                        }
                    }
                } catch (Throwable t) {
                    AeGuard.warnOnce(logger, "anchor.getMachines", "IGrid.getMachines(TileController) failed", t);
                }
            }

            if (best == null) {
                IReadOnlyCollection<IGridNode> nodes;
                try {
                    nodes = grid.getNodes();
                } catch (Throwable t) {
                    AeGuard.warnOnce(logger, "anchor.getNodes", "IGrid.getNodes() failed", t);
                    continue;
                }
                if (nodes == null || nodes.isEmpty()) continue;

                int inspected = 0;
                for (IGridNode node : nodes) {
                    if (inspected >= MAX_NODES_PER_GRID_PICK) break;
                    if (node == null) continue;
                    inspected++;
                    best = considerGridNode(grid, node, best);
                }
            }

            if (best != null) {
                byGrid.put(grid, best);
            }
        }
        return true;
    }

    private static GridCandidate considerGridNode(IGrid grid, IGridNode node, GridCandidate best) {
        if (node == null) {
            return best;
        }
        IGridHost host;
        IGridBlock gb;
        try {
            host = node.getMachine();
            gb = node.getGridBlock();
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.nodeMachine", "IGridNode.getMachine()/getGridBlock() failed", t);
            return best;
        }
        if (host == null || gb == null) return best;

        DimensionalCoord loc;
        try {
            loc = gb.getLocation();
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.nodeLocation", "IGridBlock.getLocation() failed", t);
            return best;
        }
        World world = loc != null ? loc.getWorld() : node.getWorld();
        if (world == null || world.isRemote || world.provider == null) return best;
        TileEntity te = (host instanceof TileEntity) ? (TileEntity) host : null;
        if (te != null && (te.isInvalid() || te.getWorldObj() == null)) return best;

        int dim = world.provider.dimensionId;
        int x = loc != null ? loc.x : (te != null ? te.xCoord : 0);
        int y = loc != null ? loc.y : (te != null ? te.yCoord : 0);
        int z = loc != null ? loc.z : (te != null ? te.zCoord : 0);
        int score = scoreHostClassName(host.getClass().getSimpleName());

        if (best == null || isBetterCandidate(
            score, dim, x, y, z,
            best.score, best.dim, best.x, best.y, best.z)) {
            GridCandidate cand = new GridCandidate();
            cand.grid = grid;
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
            return cand;
        }
        return best;
    }

    private static void discoverViaLoadedChunks(IdentityHashMap<IGrid, GridCandidate> byGrid) {
        WorldServer[] worlds;
        try {
            worlds = DimensionManager.getWorlds();
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.dimWorlds", "DimensionManager.getWorlds() failed", t);
            return;
        }
        if (worlds == null || worlds.length == 0) {
            return;
        }

        LoadedChunkTeScanner.ScanResult scan = LoadedChunkTeScanner.scanWorlds(
            worlds, MAX_SCAN_TES, te -> te instanceof IGridHost);

        for (TileEntity te : scan.tiles) {
            if (te == null || te.isInvalid() || te.getWorldObj() == null || te.getWorldObj().provider == null) {
                continue;
            }
            int dim = te.getWorldObj().provider.dimensionId;
            IGridHost host = (IGridHost) te;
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
            } catch (Throwable t) {
                AeGuard.warnOnce(logger, "anchor.hostGridNode", "IGridHost.getGridNode() failed", t);
                continue;
            }
            if (node == null) continue;

            IGrid grid;
            try {
                grid = node.getGrid();
            } catch (Throwable t) {
                AeGuard.warnOnce(logger, "anchor.nodeGrid", "IGridNode.getGrid() failed", t);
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
                cand.grid = grid;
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

    private static void loadVirtualNames() {
        File f = virtualNamesFile;
        if (f == null) return;
        synchronized (NAMES_LOCK) {
            try {
                Map<String, String> loaded = AtomicJsonStore.readJsonWithFallback(f, NAMES_MAP_TYPE, GSON);
                if (loaded != null) {
                    VIRTUAL_NAMES.clear();
                    for (Map.Entry<String, String> e : loaded.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null && !e.getValue().trim().isEmpty()) {
                            VIRTUAL_NAMES.put(e.getKey(), e.getValue().trim());
                        }
                    }
                }
            } catch (Throwable t) {
                AeGuard.warnOnce(logger, "anchor.loadNames", "Failed loading ae-virtual-names.json", t);
            }
        }
    }

    private static void saveVirtualNames() {
        File f = virtualNamesFile;
        if (f == null) return;
        try {
            AtomicJsonStore.writeJsonAtomic(f, new LinkedHashMap<String, String>(VIRTUAL_NAMES), GSON, true);
        } catch (Throwable t) {
            AeGuard.warnOnce(logger, "anchor.saveNames", "Failed saving ae-virtual-names.json", t);
        }
    }
}
