package com.general000.griddeck.ext.rts.bridge;

import java.io.File;
import java.util.List;
import java.util.Set;

import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;

/**
 * Pure-DTO world & chunk-ticket facade isolating {@code ext/rts/service/} from all Minecraft / Forge / GT5U types.
 * Enables 100% offline JUnit testing of all RTS coordinator, protocol, and contract logic.
 */
public interface RtsWorldBridge {

    /** Callback used during scanning to resolve or allocate an epoch-scoped uint16 palette entry. */
    interface PaletteResolver {
        int resolve(String key, int category, int flags, int rgb, String displayName, String enName, String iconKey);

        int currentRevision();
    }

    /** Listener notified when fixed nodes change or when loaded chunks/blocks change in active dimensions. */
    interface WorldDirtyListener {
        void onFixedNodesChanged();

        void onChunkDirty(int dim, int cx, int cz);
    }

    void attach(WorldDirtyListener listener);

    void onServerStopping();

    void detach();

    boolean isGtAvailable();

    Set<String> probedCapabilities();

    /** Lists all persisted + loaded fixed nodes in the active world save (D5-B). */
    List<RtsAnchorInfo> listFixedNodes(int maxRadius);

    /** Renames a fixed node if the caller is its owner or OP. Must run on main thread. */
    boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp);

    /**
     * Creates a persisted virtual coordinate anchor (used in {@code compat.serverOnlyMode = true} or by OP).
     * Main thread.
     */
    default RtsAnchorInfo createVirtualAnchor(
        String name, int dim, int x, int y, int z, int tier, String ownerPlayer, int maxRadius) {
        throw new UnsupportedOperationException("当前桥接实现不支持创建虚拟坐标节点");
    }

    /** Deletes a persisted virtual coordinate anchor. Main thread. */
    default boolean deleteVirtualAnchor(String anchorId, String callerUser, boolean isOp) {
        return false;
    }

    /**
     * Restores (if unloaded & under quota) and verifies a fixed node's center {@code TileRtsNode}.
     * Returns updated {@link RtsAnchorInfo} or {@code null} if destroyed / not found / quota denied.
     * Must run on main thread.
     */
    RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius);

    /** Rebuilds persistent chunk-loading tickets for verified chunk-loader nodes on startup. Main thread. */
    void rebuildPersistentTickets();

    /** Updates chunk-loading lease for a fixed node. Never used for mobile anchors. Main thread. */
    void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent);

    /** Releases on-demand chunk-loading lease for a fixed node (respecting persistent card). Main thread. */
    void releaseOnDemandLease(String anchorId);

    /** Returns number of forced chunks held by an anchor. */
    int getForcedChunkCount(String anchorId);

    /** Returns true if chunk is currently loaded in memory (ZERO implicit disk load!). Main thread. */
    boolean isChunkLoaded(int dim, int cx, int cz);

    /** Returns the unloaded reason code (1=unloaded, 2=loading, 3=quota_denied) for a non-loaded chunk. */
    int getUnloadedChunkReason(String anchorId, int dim, int cx, int cz);

    /**
     * Scans a single already-loaded chunk column within horizontal cylinder {@code (centerX, centerZ, radius)}.
     * Performs ZERO implicit chunk loading and ZERO TileEntity creation (H04). Main thread.
     */
    RtsChunkSnapshot scanLoadedChunkSurface(int dim, int cx, int cz, int centerX, int centerZ, int radius,
        int prevRev, long prevHash, PaletteResolver palette);

    /**
     * Scans an on-demand horizontal Y-band slice {@code [yMin, yMax]} of a loaded chunk (D4-A) so enclosed
     * underground rooms become visible when the user releases the Y-axis slider. Main thread.
     */
    byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
        int yMin, int yMax, PaletteResolver palette);

    /** Scans live entities inside the horizontal cylinder (zero chunk loading). Main thread. */
    List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities);

    /**
     * Inspects a single integer coordinate inside an already-loaded chunk.
     * Returns {@code null} if the chunk is not loaded (never triggers chunk load). Main thread.
     */
    RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z);

    /**
     * Executes a single safe GT5U tool/control action on an already-loaded block on the server main thread.
     * Never triggers implicit chunk loads; marks chunk dirty on success.
     */
    RtsControlResult executeMachineAction(int dim, int x, int y, int z, String action,
        String callerUser, boolean isOp, boolean allowRemoteFix);

    /** Returns the active save's {@code <worldDir>/data} directory for per-save marker isolation (or null). */
    File getWorldSaveDataDir();
}
