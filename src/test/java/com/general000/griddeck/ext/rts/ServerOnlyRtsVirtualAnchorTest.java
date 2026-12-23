package com.general000.griddeck.ext.rts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.bridge.block.RtsNodeAnchorTable;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.service.RtsAnchorRegistry;
import com.general000.griddeck.ext.rts.service.RtsGeometry;
import com.general000.griddeck.ext.rts.service.RtsSandboxCoordinator;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;

/**
 * Pure-Java unit tests verifying {@code compat.serverOnlyMode = true} virtual coordinate anchors for
 * 3D RTS Sandbox: default spawn creation, create/rename/delete lifecycle, view.open success, audit logging,
 * and dual-side non-OP gating.
 */
public class ServerOnlyRtsVirtualAnchorTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void tearDown() {
        RtsNodeAnchorTable.onWorldSessionStop();
    }

    private static final class InMemoryVirtualWorldBridge implements RtsWorldBridge {

        final Map<String, RtsAnchorInfo> virtualAnchors = new LinkedHashMap<String, RtsAnchorInfo>();
        int nextId = 1;

        @Override
        public void attach(WorldDirtyListener listener) {}

        @Override
        public void onServerStopping() {}

        @Override
        public void detach() {}

        @Override
        public boolean isGtAvailable() {
            return true;
        }

        @Override
        public Set<String> probedCapabilities() {
            return Collections.singleton("ext.rts.virtual_anchors");
        }

        @Override
        public List<RtsAnchorInfo> listFixedNodes(int maxRadius) {
            return new ArrayList<RtsAnchorInfo>(virtualAnchors.values());
        }

        @Override
        public RtsAnchorInfo createVirtualAnchor(
            String name, int dim, int x, int y, int z, int tier, String ownerPlayer, int maxRadius) {
            RtsAnchorInfo a = new RtsAnchorInfo();
            a.anchorId = "fixed:v_" + (nextId++);
            a.kind = "fixed";
            a.ownerExt = "rts";
            a.ownerPlayer = ownerPlayer != null ? ownerPlayer : "";
            a.name = (name != null && !name.isEmpty()) ? name : ("虚拟坐标节点 (" + x + "," + y + "," + z + ")");
            a.tier = Math.max(1, Math.min(3, tier));
            a.radius = Math.min(RtsGeometry.radiusForTier(a.tier), maxRadius);
            a.dim = dim;
            a.x = x;
            a.y = y;
            a.z = z;
            a.virtual = true;
            a.loaded = true;
            a.active = true;
            a.modules.add("mallet");
            a.modules.add("tool");
            a.modules.add("aelink");
            virtualAnchors.put(a.anchorId, a);
            return a;
        }

        @Override
        public boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp) {
            RtsAnchorInfo a = virtualAnchors.get(anchorId);
            if (a == null) return false;
            a.name = newName;
            return true;
        }

        @Override
        public boolean deleteVirtualAnchor(String anchorId, String callerUser, boolean isOp) {
            return virtualAnchors.remove(anchorId) != null;
        }

        @Override
        public RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius) {
            return virtualAnchors.get(anchorId);
        }

        @Override
        public void rebuildPersistentTickets() {}

        @Override
        public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent) {}

        @Override
        public void releaseOnDemandLease(String anchorId) {}

        @Override
        public int getForcedChunkCount(String anchorId) {
            return 1;
        }

        @Override
        public boolean isChunkLoaded(int dim, int cx, int cz) {
            return true;
        }

        @Override
        public int getUnloadedChunkReason(String anchorId, int dim, int cx, int cz) {
            return 0;
        }

        @Override
        public RtsChunkSnapshot scanLoadedChunkSurface(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int prevRev, long prevHash, PaletteResolver palette) {
            return null;
        }

        @Override
        public byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int yMin, int yMax, PaletteResolver palette) {
            return new byte[0];
        }

        @Override
        public List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities) {
            return Collections.emptyList();
        }

        @Override
        public RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z) {
            return null;
        }

        @Override
        public RtsControlResult executeMachineAction(int dim, int x, int y, int z, String action,
            String callerUser, boolean isOp, boolean allowRemoteFix) {
            return RtsControlResult.error(x, y, z, "noop", "mock");
        }

        @Override
        public File getWorldSaveDataDir() {
            return null;
        }
    }

    private static final class StubContext implements GridDeckContext {

        final File dir;
        final boolean serverOnly;
        final List<String> audits = new ArrayList<String>();

        StubContext(File dir, boolean serverOnly) {
            this.dir = dir;
            this.serverOnly = serverOnly;
        }

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return "rts";
        }

        @Override
        public Logger logger() {
            return LogManager.getLogger("test-rts-so");
        }

        @Override
        public File dataDir() {
            return dir;
        }

        @Override
        public boolean isServerOnlyMode() {
            return serverOnly;
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            audits.add(category + ":" + actor + ":" + action + ":" + target);
        }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {}

        @Override
        public void registerBinaryHandler(BinaryMessageHandler handler) {}

        @Override
        public void publishText(String subTopic, String eventAction, Object payload) {}

        @Override
        public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}

        @Override
        public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return false;
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    return CompletableFuture.completedFuture(ContractResult.error("unavailable", "mock"));
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unavailable", "mock");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override
                public void registerParams(List<ParamDescriptor> descriptors) {}

                @Override
                public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                    return null;
                }

                @Override
                public void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> f = new CompletableFuture<T>();
                f.completeExceptionally(e);
                return f;
            }
        }

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {}

        @Override
        public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return null;
        }

        @Override
        public AssetRegistry assets() {
            return null;
        }
    }

    @Test
    public void testAnchorTableDefaultAndCrudVirtualAnchors() {
        RtsNodeAnchorTable.PersistedNodeRecord def = RtsNodeAnchorTable.ensureDefaultVirtualAnchor(0, 128, 70, -64);
        assertNotNull(def);
        assertTrue(def.virtual);
        assertEquals(RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID, def.anchorId);
        assertFalse(def.hasChunkLoader);
        assertTrue(def.modules.contains("mallet"));
        assertTrue(def.modules.contains("aelink"));

        // Calling ensureDefaultVirtualAnchor again is idempotent
        assertEquals(def.anchorId, RtsNodeAnchorTable.ensureDefaultVirtualAnchor(0, 0, 64, 0).anchorId);

        RtsNodeAnchorTable.PersistedNodeRecord custom =
            RtsNodeAnchorTable.createVirtualAnchor("核电基地", 0, 500, 65, -200, 3, "Alice");
        assertTrue(custom.virtual);
        assertEquals(3, custom.tier);
        assertTrue(RtsNodeAnchorTable.renameVirtualAnchor(custom.anchorId, "主工业区", "Alice", false));
        assertEquals("主工业区", RtsNodeAnchorTable.getRecord(custom.anchorId).customName);
        assertTrue(RtsNodeAnchorTable.deleteVirtualAnchor(custom.anchorId, "Alice", false));
        assertEquals(1, RtsNodeAnchorTable.listAllRecords().size());
    }

    @Test
    public void testServerOnlyModeViewOpenAndDualSidePermissionGuard() throws Exception {
        File dir = tmp.newFolder("rts-so");
        StubContext soCtx = new StubContext(dir, true);
        RtsSettingsStore settings = new RtsSettingsStore(dir, soCtx.logger());
        InMemoryVirtualWorldBridge bridge = new InMemoryVirtualWorldBridge();
        RtsAnchorRegistry registry = new RtsAnchorRegistry(bridge, settings);
        RtsSandboxCoordinator coord = new RtsSandboxCoordinator(soCtx, bridge, settings, registry);

        // In serverOnlyMode, non-OP OWNER can create a virtual coordinate anchor and open 3D view cleanly
        Map<String, Object> createdRes = coord.handleVirtualNodeCreate("主基地", 0, 120, 68, -40, 2, "PlayerA", false);
        assertEquals(Boolean.TRUE, createdRes.get("ok"));
        RtsAnchorInfo anchor = (RtsAnchorInfo) createdRes.get("anchor");
        assertNotNull(anchor);
        assertTrue(anchor.virtual);

        Map<String, Object> openRes = coord.handleViewOpen("sess-1", "PlayerA", false, anchor.anchorId);
        assertEquals(Boolean.TRUE, openRes.get("ok"));
        assertNotNull(openRes.get("viewId"));
        assertFalse(soCtx.audits.isEmpty());

        Map<String, Object> delRes = coord.handleVirtualNodeDelete(anchor.anchorId, "PlayerA", false);
        assertEquals(Boolean.TRUE, delRes.get("deleted"));
        coord.shutdown();

        // In dual-side mode (serverOnly=false), non-OP cannot create virtual coordinate anchors
        StubContext dualCtx = new StubContext(dir, false);
        RtsSandboxCoordinator dualCoord = new RtsSandboxCoordinator(dualCtx, bridge, settings, registry);
        try {
            dualCoord.handleVirtualNodeCreate("非法创建", 0, 0, 64, 0, 2, "PlayerA", false);
            fail("Expected SecurityException for non-OP virtual anchor creation in dual-side mode");
        } catch (SecurityException expected) {
            // expected
        }
        dualCoord.shutdown();
    }
}
