package com.general000.griddeck.ext.rts;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
import com.general000.griddeck.ext.rts.model.RtsMarkerInfo;
import com.general000.griddeck.ext.rts.service.RtsAnchorRegistry;
import com.general000.griddeck.ext.rts.service.RtsGeometry;
import com.general000.griddeck.ext.rts.service.RtsMarkerStore;
import com.general000.griddeck.ext.rts.service.RtsSandboxCoordinator;
import com.general000.griddeck.ext.rts.service.RtsSettingsStore;

/**
 * Pure-Java unit tests verifying {@code compat.serverOnlyMode = true} virtual coordinate anchors,
 * coordinate bounds (±29,999,984 &amp; int overflow), {@code fixed:v_spawn} &amp; unowned OP-only
 * protection, unloaded-dimension rejection, non-OP module restrictions, and strict multiplayer isolation
 * on {@code nodes.list} and {@code markers}.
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
        final Set<Integer> loadedDims = new HashSet<Integer>(Collections.singletonList(Integer.valueOf(0)));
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
        public boolean isDimensionLoaded(int dim) {
            return loadedDims.contains(Integer.valueOf(dim));
        }

        @Override
        public List<RtsAnchorInfo> listFixedNodes(int maxRadius) {
            return new ArrayList<RtsAnchorInfo>(virtualAnchors.values());
        }

        @Override
        public RtsAnchorInfo createVirtualAnchor(
            String name, int dim, int x, int y, int z, int tier, String ownerPlayer, boolean isOp, int maxRadius) {
            if (!RtsGeometry.isValidWorldCoord(x, z)) {
                throw new IllegalArgumentException("坐标越界");
            }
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
            if (isOp) {
                a.modules.addAll(Arrays.asList("mallet", "tool", "aelink"));
            } else {
                a.modules.add("aelink");
            }
            virtualAnchors.put(a.anchorId, a);
            return a;
        }

        @Override
        public boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp) {
            RtsAnchorInfo a = virtualAnchors.get(anchorId);
            if (a == null) return false;
            if (!isOp && (RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID.equals(anchorId)
                || a.ownerPlayer == null || a.ownerPlayer.isEmpty()
                || !a.ownerPlayer.equalsIgnoreCase(callerUser))) {
                throw new SecurityException("forbidden");
            }
            a.name = newName;
            return true;
        }

        @Override
        public boolean deleteVirtualAnchor(String anchorId, String callerUser, boolean isOp) {
            RtsAnchorInfo a = virtualAnchors.get(anchorId);
            if (a == null) return false;
            if (!isOp && (RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID.equals(anchorId)
                || a.ownerPlayer == null || a.ownerPlayer.isEmpty()
                || !a.ownerPlayer.equalsIgnoreCase(callerUser))) {
                throw new SecurityException("forbidden");
            }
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
        final Map<String, String> sessionUsers = new HashMap<String, String>();
        final Map<String, Boolean> sessionOps = new HashMap<String, Boolean>();
        final Map<String, String> sessionRoles = new HashMap<String, String>();
        final Map<String, String> sessionGuestOwners = new HashMap<String, String>();

        StubContext(File dir, boolean serverOnly) {
            this.dir = dir;
            this.serverOnly = serverOnly;
        }

        void addSession(String sid, String user, boolean op, String role, String guestOwner) {
            sessionUsers.put(sid, user);
            sessionOps.put(sid, Boolean.valueOf(op));
            sessionRoles.put(sid, role);
            sessionGuestOwners.put(sid, guestOwner != null ? guestOwner : "");
        }

        @Override
        public int coreApiVersion() {
            return 4;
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
            return new SessionQuery() {
                @Override public int activeSessionCount() { return sessionUsers.size(); }
                @Override public boolean isSessionConnected(String sessionId) { return sessionUsers.containsKey(sessionId); }
                @Override public String getUsername(String sessionId) { return sessionUsers.getOrDefault(sessionId, ""); }
                @Override public boolean isOp(String sessionId) { return Boolean.TRUE.equals(sessionOps.get(sessionId)); }
                @Override public boolean isGuest(String sessionId) { return "GUEST".equalsIgnoreCase(sessionRoles.get(sessionId)); }
                @Override public String getRole(String sessionId) { return sessionRoles.getOrDefault(sessionId, "OWNER"); }
                @Override public String getGuestOwner(String sessionId) { return sessionGuestOwners.getOrDefault(sessionId, ""); }
                @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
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

        // Non-OP virtual anchor receives read-only/aelink only — NEVER destructive mallet/tool modules!
        RtsNodeAnchorTable.PersistedNodeRecord custom =
            RtsNodeAnchorTable.createVirtualAnchor("核电基地", 0, 500, 65, -200, 3, "Alice", false);
        assertTrue(custom.virtual);
        assertEquals(3, custom.tier);
        assertTrue(custom.modules.contains("aelink"));
        assertFalse("Non-OP virtual anchor must NOT auto-grant mallet", custom.modules.contains("mallet"));
        assertFalse("Non-OP virtual anchor must NOT auto-grant tool", custom.modules.contains("tool"));

        // OP virtual anchor gets full toolset
        RtsNodeAnchorTable.PersistedNodeRecord opNode =
            RtsNodeAnchorTable.createVirtualAnchor("OP基地", 0, 600, 65, -200, 3, "Admin", true);
        assertTrue(opNode.modules.contains("mallet"));
        assertTrue(opNode.modules.contains("tool"));
        assertTrue(opNode.modules.contains("aelink"));

        assertTrue(RtsNodeAnchorTable.renameVirtualAnchor(custom.anchorId, "主工业区", "Alice", false));
        assertEquals("主工业区", RtsNodeAnchorTable.getRecord(custom.anchorId).customName);
        assertTrue(RtsNodeAnchorTable.deleteVirtualAnchor(custom.anchorId, "Alice", false));
        assertTrue(RtsNodeAnchorTable.deleteVirtualAnchor(opNode.anchorId, "Admin", true));
        assertEquals(1, RtsNodeAnchorTable.listAllRecords().size());
    }

    @Test
    public void testCoordinateBoundsAndFixedVSpawnProtection() throws Exception {
        File dir = tmp.newFolder("rts-bounds");
        StubContext soCtx = new StubContext(dir, true);
        RtsSettingsStore settings = new RtsSettingsStore(dir, soCtx.logger());
        InMemoryVirtualWorldBridge bridge = new InMemoryVirtualWorldBridge();
        RtsAnchorRegistry registry = new RtsAnchorRegistry(bridge, settings);
        RtsSandboxCoordinator coord = new RtsSandboxCoordinator(soCtx, bridge, settings, registry);

        // 1. Coordinate bounds rejection (±30M, Integer.MAX_VALUE, Integer.MIN_VALUE) in table & coordinator
        int[][] invalidCoords = new int[][] {
            { 30_000_000, 0 },
            { -30_000_000, 0 },
            { 0, 30_000_000 },
            { Integer.MAX_VALUE, 0 },
            { Integer.MIN_VALUE, 0 },
            { 0, Integer.MAX_VALUE },
            { 0, Integer.MIN_VALUE }
        };
        for (int[] c : invalidCoords) {
            try {
                RtsNodeAnchorTable.createVirtualAnchor("Bad", 0, c[0], 64, c[1], 2, "Alice", false);
                fail("Expected IllegalArgumentException in RtsNodeAnchorTable for x=" + c[0] + ", z=" + c[1]);
            } catch (IllegalArgumentException expected) {
                // expected
            }
            try {
                coord.handleVirtualNodeCreate("Bad", 0, c[0], 64, c[1], 2, "Alice", false);
                fail("Expected IllegalArgumentException in coordinator for x=" + c[0] + ", z=" + c[1]);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }

        // Exact MC world border (±29,999,984) succeeds
        Map<String, Object> borderOk = coord.handleVirtualNodeCreate(
            "Edge", 0, RtsGeometry.MAX_WORLD_COORD, 64, -RtsGeometry.MAX_WORLD_COORD, 2, "Alice", false);
        assertEquals(Boolean.TRUE, borderOk.get("ok"));

        // 2. Non-OP cannot create virtual anchor in unloaded dimension (e.g. dim 77)
        try {
            coord.handleVirtualNodeCreate("UnloadedDim", 77, 0, 64, 0, 2, "Alice", false);
            fail("Expected IllegalArgumentException for non-OP unloaded dimension");
        } catch (IllegalArgumentException expected) {
            // expected
        }

        // 3. fixed:v_spawn AND unowned virtual anchors strictly OP-only for rename & delete
        RtsNodeAnchorTable.ensureDefaultVirtualAnchor(0, 0, 64, 0);
        try {
            RtsNodeAnchorTable.renameVirtualAnchor(RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID, "Hacked", "Alice", false);
            fail("Expected SecurityException when non-OP renames fixed:v_spawn");
        } catch (SecurityException expected) {
            // expected
        }
        try {
            RtsNodeAnchorTable.deleteVirtualAnchor(RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID, "Alice", false);
            fail("Expected SecurityException when non-OP deletes fixed:v_spawn");
        } catch (SecurityException expected) {
            // expected
        }
        // Unowned OP-created virtual anchor also protected against non-OP
        RtsNodeAnchorTable.PersistedNodeRecord unowned =
            RtsNodeAnchorTable.createVirtualAnchor("SharedSpawn", 0, 10, 64, 10, 2, "", true);
        try {
            RtsNodeAnchorTable.deleteVirtualAnchor(unowned.anchorId, "Alice", false);
            fail("Expected SecurityException when non-OP deletes unowned virtual anchor");
        } catch (SecurityException expected) {
            // expected
        }
        // OP can rename & delete fixed:v_spawn cleanly
        assertTrue(RtsNodeAnchorTable.renameVirtualAnchor(RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID, "OP Spawn", "Admin", true));
        assertTrue(RtsNodeAnchorTable.deleteVirtualAnchor(RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID, "Admin", true));
        coord.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictIsolationOnNodesListViewOpenAndMarkers() throws Exception {
        File dir = tmp.newFolder("rts-iso");
        StubContext ctx = new StubContext(dir, true);
        ctx.addSession("s-alice", "Alice", false, "OWNER", "");
        ctx.addSession("s-bob", "Bob", false, "OWNER", "");
        ctx.addSession("s-guest", "guest_1", false, "GUEST", "Alice");
        ctx.addSession("s-op", "Admin", true, "OP", "");

        RtsSettingsStore settings = new RtsSettingsStore(dir, ctx.logger());
        InMemoryVirtualWorldBridge bridge = new InMemoryVirtualWorldBridge();
        RtsAnchorRegistry registry = new RtsAnchorRegistry(bridge, settings);
        RtsSandboxCoordinator coord = new RtsSandboxCoordinator(ctx, bridge, settings, registry);

        // Seed unowned spawn anchor + Alice's anchor + Bob's anchor
        RtsAnchorInfo spawnAnchor = bridge.createVirtualAnchor("Spawn", 0, 0, 64, 0, 2, "", true, 64);
        spawnAnchor.anchorId = RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID;
        bridge.virtualAnchors.clear();
        bridge.virtualAnchors.put(spawnAnchor.anchorId, spawnAnchor);

        Map<String, Object> aliceCreated = coord.handleVirtualNodeCreate("AliceBase", 0, 100, 64, 100, 2, "Alice", false);
        Map<String, Object> bobCreated = coord.handleVirtualNodeCreate("BobBase", 0, -100, 64, -100, 2, "Bob", false);
        RtsAnchorInfo aliceAnchor = (RtsAnchorInfo) aliceCreated.get("anchor");
        RtsAnchorInfo bobAnchor = (RtsAnchorInfo) bobCreated.get("anchor");

        // Non-OP virtual anchors must not have mallet/tool
        assertFalse(aliceAnchor.modules.contains("mallet"));
        assertFalse(aliceAnchor.modules.contains("tool"));
        assertTrue(aliceAnchor.modules.contains("aelink"));

        // Alice sees ONLY Alice's anchor (NOT Bob's and NOT unowned fixed:v_spawn)
        List<RtsAnchorInfo> aliceList = (List<RtsAnchorInfo>) coord.handleNodesList("s-alice", "Alice", false, 1, 50).get("anchors");
        assertEquals(1, aliceList.size());
        assertEquals(aliceAnchor.anchorId, aliceList.get(0).anchorId);

        // Bob sees ONLY Bob's anchor
        List<RtsAnchorInfo> bobList = (List<RtsAnchorInfo>) coord.handleNodesList("s-bob", "Bob", false, 1, 50).get("anchors");
        assertEquals(1, bobList.size());
        assertEquals(bobAnchor.anchorId, bobList.get(0).anchorId);

        // GUEST of Alice sees ONLY Alice's anchor
        List<RtsAnchorInfo> guestList = (List<RtsAnchorInfo>) coord.handleNodesList("s-guest", "guest_1", false, 1, 50).get("anchors");
        assertEquals(1, guestList.size());
        assertEquals(aliceAnchor.anchorId, guestList.get(0).anchorId);

        // OP sees ALL 3 anchors (including unowned fixed:v_spawn)
        List<RtsAnchorInfo> opList = (List<RtsAnchorInfo>) coord.handleNodesList("s-op", "Admin", true, 1, 50).get("anchors");
        assertEquals(3, opList.size());

        // Bob CANNOT open view on Alice's anchor or unowned spawn anchor
        assertEquals("forbidden", coord.handleViewOpen("s-bob", "Bob", false, aliceAnchor.anchorId).get("code"));
        assertEquals("forbidden", coord.handleViewOpen("s-bob", "Bob", false, RtsNodeAnchorTable.DEFAULT_VIRTUAL_SPAWN_ID).get("code"));
        // Alice's GUEST CAN open read-only view on Alice's anchor, NOT Bob's
        assertEquals(Boolean.TRUE, coord.handleViewOpen("s-guest", "guest_1", false, aliceAnchor.anchorId).get("ok"));
        assertEquals("forbidden", coord.handleViewOpen("s-guest", "guest_1", false, bobAnchor.anchorId).get("code"));

        // Strict marker isolation (fixing dead extMatches bypass for web "rts" callers!)
        File markerDir = tmp.newFolder("world-data-iso");
        RtsMarkerStore markerStore = new RtsMarkerStore(markerDir, null);
        RtsMarkerInfo req = new RtsMarkerInfo();
        req.kind = "rally";
        req.name = "Alice Rally";
        req.dim = 0; req.x = 100; req.y = 64; req.z = 100;
        RtsMarkerInfo saved = markerStore.upsert(req, "Alice", "rts", false);

        // Bob (same callerExt="rts"!) MUST NOT be able to overwrite or delete Alice's marker
        RtsMarkerInfo overwrite = new RtsMarkerInfo();
        overwrite.id = saved.id;
        overwrite.kind = "rally";
        overwrite.name = "Hijacked";
        overwrite.dim = 0; overwrite.x = 100; overwrite.y = 64; overwrite.z = 100;
        try {
            markerStore.upsert(overwrite, "Bob", "rts", false);
            fail("Expected SecurityException when Bob tries to overwrite Alice's web marker");
        } catch (SecurityException expected) {
            // expected
        }
        try {
            markerStore.delete(saved.id, "Bob", "rts", false);
            fail("Expected SecurityException when Bob tries to delete Alice's web marker");
        } catch (SecurityException expected) {
            // expected
        }

        // Strict markers.list isolation
        assertEquals(1, markerStore.listForActor(Integer.valueOf(0), null, "Alice", false, "OWNER", "").size());
        assertEquals(0, markerStore.listForActor(Integer.valueOf(0), null, "Bob", false, "OWNER", "").size());
        assertEquals(1, markerStore.listForActor(Integer.valueOf(0), null, "guest_1", false, "GUEST", "Alice").size());
        assertEquals(1, markerStore.listForActor(Integer.valueOf(0), null, "Admin", true, "OP", "").size());

        coord.shutdown();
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
