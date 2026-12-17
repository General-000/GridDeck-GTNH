package com.general000.griddeck.ext.rts.bridge.block;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.World;
import net.minecraftforge.common.DimensionManager;

import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Tracks all loaded {@link TileRtsNode} instances AND maintains the per-save persistent fixed-node index
 * ({@code <worldSaveDir>/data/griddeck_rts_nodes.json}) strictly per D5-B.
 * <p>
 * Multi-save safe: cleared and reloaded from the active save directory on every world session start/stop so
 * switching singleplayer saves or dedicated world folders never leaks node records across saves.
 */
public final class RtsNodeAnchorTable {

    public static final class PersistedNodeRecord {
        public String anchorId;       // "fixed:<uuid12>"
        public int dim;
        public int x;
        public int y;
        public int z;
        public String customName;
        public String ownerPlayer;
        public int tier;
        public boolean hasChunkLoader;
        public List<String> modules = new ArrayList<String>();
        public long updatedAt;

        public String displayName() {
            if (customName != null && !customName.trim().isEmpty()) {
                return customName.trim();
            }
            return "RTS 节点 (" + x + ", " + y + ", " + z + " | D" + dim + ")";
        }

        public boolean samePosition(int otherDim, int ox, int oy, int oz) {
            return dim == otherDim && x == ox && y == oy && z == oz;
        }
    }

    private static final class IndexFilePayload {
        int schemaVersion = 1;
        List<PersistedNodeRecord> nodes = new ArrayList<PersistedNodeRecord>();
    }

    public interface LifecycleListener {
        void onFixedNodeUpdated(PersistedNodeRecord record, boolean loaded);

        void onFixedNodeDestroyed(String anchorId, int dim, int x, int y, int z);
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Object SAVE_LOCK = new Object();

    private static final ConcurrentHashMap<String, TileRtsNode> LOADED = new ConcurrentHashMap<String, TileRtsNode>();
    private static final ConcurrentHashMap<String, PersistedNodeRecord> INDEX = new ConcurrentHashMap<String, PersistedNodeRecord>();

    private static volatile File indexFile;
    private static volatile Logger logger;
    private static volatile LifecycleListener listener;
    private static volatile boolean sessionActive = false;

    private RtsNodeAnchorTable() {}

    public static void setListener(LifecycleListener l) {
        listener = l;
    }

    /**
     * Called in {@code RtsExtension.onEnable()} after the world save directory is available.
     * Loads the current save's {@code griddeck_rts_nodes.json} and reconciles any spawn-chunk nodes
     * that already passed {@code TileRtsNode.validate()} prior to {@code FMLServerStartingEvent}.
     */
    public static synchronized void onWorldSessionStart(Logger log) {
        logger = log;
        INDEX.clear();
        indexFile = resolveSaveIndexFile();
        sessionActive = true;
        loadFromDisk();

        // Reconcile any TileRtsNodes already loaded in spawn chunks before onEnable()
        List<TileRtsNode> existing = new ArrayList<TileRtsNode>(LOADED.values());
        boolean dirty = false;
        for (TileRtsNode te : existing) {
            if (te == null || te.isInvalid() || te.getWorldObj() == null || te.getWorldObj().isRemote) {
                if (te != null) LOADED.remove(te.getAnchorId(), te);
                continue;
            }
            ensureUniqueId(te);
            PersistedNodeRecord rec = toRecord(te);
            INDEX.put(rec.anchorId, rec);
            LOADED.put(rec.anchorId, te);
            dirty = true;
        }
        if (dirty) {
            saveToDisk();
        }
    }

    /** Called in {@code RtsExtension.onDisable()} to flush the save index and isolate subsequent saves. */
    public static synchronized void onWorldSessionStop() {
        if (sessionActive) {
            saveToDisk();
        }
        sessionActive = false;
        listener = null;
        LOADED.clear();
        INDEX.clear();
        indexFile = null;
    }

    public static void onTileLoadedOrUpdated(TileRtsNode te) {
        if (te == null || te.getWorldObj() == null || te.getWorldObj().isRemote) {
            return;
        }
        synchronized (SAVE_LOCK) {
            // Remove any stale map key pointing to this same TE instance (e.g. if ID changed)
            for (Map.Entry<String, TileRtsNode> e : LOADED.entrySet()) {
                if (e.getValue() == te && !e.getKey().equals(te.getAnchorId())) {
                    LOADED.remove(e.getKey(), te);
                }
            }
            ensureUniqueId(te);
            String anchorId = te.getAnchorId();
            LOADED.put(anchorId, te);

            PersistedNodeRecord rec = toRecord(te);
            INDEX.put(anchorId, rec);
            if (sessionActive) {
                saveToDisk();
            }
            LifecycleListener l = listener;
            if (l != null) {
                l.onFixedNodeUpdated(rec, true);
            }
        }
    }

    /**
     * Called from {@code TileRtsNode.onChunkUnload()} / {@code invalidate()}.
     * Removes from active {@code LOADED} map while KEEPING the persisted index record so the node remains
     * visible (with {@code loaded = false}) in the Web UI per D5-B.
     */
    public static void onTileUnloaded(TileRtsNode te) {
        if (te == null) return;
        String anchorId = te.getAnchorId();
        LOADED.remove(anchorId, te);
        PersistedNodeRecord rec = INDEX.get(anchorId);
        LifecycleListener l = listener;
        if (l != null && rec != null) {
            l.onFixedNodeUpdated(rec, false);
        }
    }

    /**
     * Called strictly from {@link BlockRtsNode#breakBlock} when the physical block is broken/replaced.
     * Removes from BOTH active map and per-save persistent index.
     */
    public static void onTileDestroyed(TileRtsNode te) {
        if (te == null) return;
        int dim = te.getDimensionId();
        int x = te.xCoord;
        int y = te.yCoord;
        int z = te.zCoord;
        String anchorId = te.getAnchorId();
        synchronized (SAVE_LOCK) {
            LOADED.remove(anchorId);
            INDEX.remove(anchorId);
            if (sessionActive) {
                saveToDisk();
            }
        }
        LifecycleListener l = listener;
        if (l != null) {
            l.onFixedNodeDestroyed(anchorId, dim, x, y, z);
        }
    }

    /**
     * Removes a stale persisted entry after restoring its center chunk and verifying no {@link TileRtsNode}
     * exists at {@code (dim, x, y, z)} (e.g. removed via WorldEdit or while {@code ext.rts} was disabled).
     */
    public static void removeStaleIndexEntry(String anchorId) {
        if (anchorId == null) return;
        PersistedNodeRecord removed;
        synchronized (SAVE_LOCK) {
            LOADED.remove(anchorId);
            removed = INDEX.remove(anchorId);
            if (removed != null && sessionActive) {
                saveToDisk();
            }
        }
        if (removed != null) {
            LifecycleListener l = listener;
            if (l != null) {
                l.onFixedNodeDestroyed(anchorId, removed.dim, removed.x, removed.y, removed.z);
            }
        }
    }

    public static TileRtsNode getLoaded(String anchorId) {
        if (anchorId == null) return null;
        TileRtsNode te = LOADED.get(anchorId);
        if (te != null && (te.isInvalid() || te.getWorldObj() == null)) {
            LOADED.remove(anchorId, te);
            return null;
        }
        return te;
    }

    public static PersistedNodeRecord getRecord(String anchorId) {
        return anchorId != null ? INDEX.get(anchorId) : null;
    }

    public static boolean isLoaded(String anchorId) {
        return getLoaded(anchorId) != null;
    }

    public static List<PersistedNodeRecord> listAllRecords() {
        List<PersistedNodeRecord> out = new ArrayList<PersistedNodeRecord>(INDEX.values());
        return Collections.unmodifiableList(out);
    }

    public static Map<String, TileRtsNode> snapshotLoaded() {
        Map<String, TileRtsNode> out = new LinkedHashMap<String, TileRtsNode>();
        for (Map.Entry<String, TileRtsNode> e : LOADED.entrySet()) {
            TileRtsNode te = e.getValue();
            if (te != null && !te.isInvalid() && te.getWorldObj() != null) {
                out.put(e.getKey(), te);
            }
        }
        return out;
    }

    private static void ensureUniqueId(TileRtsNode te) {
        int dim = te.getDimensionId();
        int x = te.xCoord;
        int y = te.yCoord;
        int z = te.zCoord;
        for (int attempt = 0; attempt < 8; attempt++) {
            String id = te.getAnchorId();
            TileRtsNode existingLoaded = LOADED.get(id);
            if (existingLoaded != null && existingLoaded != te && !existingLoaded.isInvalid()) {
                if (existingLoaded.getDimensionId() != dim
                    || existingLoaded.xCoord != x
                    || existingLoaded.yCoord != y
                    || existingLoaded.zCoord != z) {
                    te.regenerateNodeId();
                    continue;
                }
            }
            PersistedNodeRecord existingRec = INDEX.get(id);
            if (existingRec != null && !existingRec.samePosition(dim, x, y, z)) {
                te.regenerateNodeId();
                continue;
            }
            return;
        }
    }

    private static PersistedNodeRecord toRecord(TileRtsNode te) {
        PersistedNodeRecord rec = new PersistedNodeRecord();
        rec.anchorId = te.getAnchorId();
        rec.dim = te.getDimensionId();
        rec.x = te.xCoord;
        rec.y = te.yCoord;
        rec.z = te.zCoord;
        rec.customName = te.getCustomName();
        rec.ownerPlayer = te.getOwnerPlayer();
        rec.tier = te.getTier();
        rec.hasChunkLoader = te.hasChunkLoader();
        rec.modules = new ArrayList<String>(te.getModulesSnapshot());
        rec.updatedAt = System.currentTimeMillis();
        return rec;
    }

    private static File resolveSaveIndexFile() {
        try {
            File root = DimensionManager.getCurrentSaveRootDirectory();
            if (root == null) {
                MinecraftServer srv = MinecraftServer.getServer();
                if (srv != null) {
                    World w = srv.getEntityWorld();
                    if (w != null && w.getSaveHandler() != null) {
                        root = w.getSaveHandler().getWorldDirectory();
                    }
                }
            }
            if (root != null) {
                File dataDir = new File(root, "data");
                if (!dataDir.exists()) dataDir.mkdirs();
                return new File(dataDir, "griddeck_rts_nodes.json");
            }
        } catch (Throwable t) {
            if (logger != null) {
                logger.warn("[ext.rts] Failed to resolve world save directory for node index: {}", t.getMessage());
            }
        }
        return null;
    }

    private static void loadFromDisk() {
        File f = indexFile;
        if (f == null || !f.isFile()) return;
        try (Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8)) {
            IndexFilePayload payload = GSON.fromJson(r, IndexFilePayload.class);
            if (payload != null && payload.nodes != null) {
                for (PersistedNodeRecord rec : payload.nodes) {
                    if (rec == null || rec.anchorId == null || !rec.anchorId.startsWith(TileRtsNode.FIXED_PREFIX)) {
                        continue;
                    }
                    rec.tier = Math.max(1, Math.min(3, rec.tier));
                    if (rec.modules == null) rec.modules = new ArrayList<String>();
                    INDEX.put(rec.anchorId, rec);
                }
            }
        } catch (Exception e) {
            if (logger != null) {
                logger.warn("[ext.rts] Failed to load per-save node index {}: {}", f.getPath(), e.getMessage());
            }
        }
    }

    private static void saveToDisk() {
        File f = indexFile;
        if (f == null) {
            f = resolveSaveIndexFile();
            indexFile = f;
        }
        if (f == null) return;
        synchronized (SAVE_LOCK) {
            IndexFilePayload payload = new IndexFilePayload();
            payload.nodes = new ArrayList<PersistedNodeRecord>(INDEX.values());
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(parent, f.getName() + ".tmp");
            try (Writer w = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8)) {
                GSON.toJson(payload, w);
            } catch (Exception e) {
                if (logger != null) logger.warn("[ext.rts] Failed to write node index tmp: {}", e.getMessage());
                return;
            }
            if (f.exists() && !f.delete()) {
                writeDirect(f, payload);
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(f)) {
                writeDirect(f, payload);
                tmp.delete();
            }
        }
    }

    private static void writeDirect(File f, IndexFilePayload payload) {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(f), StandardCharsets.UTF_8)) {
            GSON.toJson(payload, w);
        } catch (Exception e) {
            if (logger != null) logger.warn("[ext.rts] Failed to write node index {}: {}", f.getPath(), e.getMessage());
        }
    }
}
