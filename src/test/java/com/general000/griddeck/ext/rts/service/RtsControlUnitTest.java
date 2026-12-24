package com.general000.griddeck.ext.rts.service;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractCallContext;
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
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsControlResult;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.model.RtsMarkerInfo;

/**
 * Pure-Java unit tests for RTS-2 control gating, tool module cards, cylinder bounds, rate limiting,
 * AE contract restock fallback, and per-save tactical markers ({@code rts.marker.v1}).
 */
public final class RtsControlUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testModuleGatingOpOverrideCylinderBoundsAndRateLimit() throws Exception {
        File dir = tmp.newFolder("rts-ctrl");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        MockWorldBridge bridge = new MockWorldBridge();
        RtsAnchorRegistry reg = new RtsAnchorRegistry(bridge, settings);
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        MockContext ctx = new MockContext(dir, false);
        RtsControlService ctrl = new RtsControlService(ctx, bridge, settings, reg, clock::get);

        List<RtsControlService.TargetCoord> singleIn = Collections.singletonList(new RtsControlService.TargetCoord(2, 64, 0));

        // 1. Non-owner Bob cannot control Alice's anchor (strict isolation!)
        Map<String, Object> forbiddenCtrl = ctrl.executeBatch("sBob", "Bob", false, "fixed:n1", "disable", singleIn);
        Assert.assertEquals(Boolean.FALSE, forbiddenCtrl.get("ok"));
        Assert.assertEquals("forbidden", forbiddenCtrl.get("code"));

        // 2. Missing mallet module rejected when requireNodeToolModules=true
        Map<String, Object> r1 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "disable", singleIn);
        Assert.assertEquals(Boolean.FALSE, r1.get("ok"));
        Assert.assertEquals("missing_module", r1.get("code"));

        // 2. Install mallet module -> inside succeeds, outside returns out_of_bounds per target (no exception!)
        bridge.modules.add("mallet");
        List<RtsControlService.TargetCoord> mixed = Arrays.asList(
            new RtsControlService.TargetCoord(2, 64, 0),
            new RtsControlService.TargetCoord(50, 64, 0)); // outside r=32!
        Map<String, Object> r2 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "disable", mixed);
        Assert.assertEquals(Boolean.TRUE, r2.get("ok"));
        Assert.assertEquals(Integer.valueOf(1), r2.get("succeeded"));
        Assert.assertEquals(Integer.valueOf(1), r2.get("failed"));
        List<RtsControlResult> results = (List<RtsControlResult>) r2.get("results");
        Assert.assertTrue(results.get(0).ok);
        Assert.assertEquals("out_of_bounds", results.get(1).code);

        // 3. Tool module action still blocked without "tool" card, unlocked when OP disables requireNodeToolModules
        Map<String, Object> r3 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "muffle_on", singleIn);
        Assert.assertEquals("missing_module", r3.get("code"));

        settings.update(null, null, null, null, null, Boolean.FALSE, Boolean.FALSE, Integer.valueOf(64));
        Map<String, Object> r4 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "muffle_on", singleIn);
        Assert.assertEquals(Boolean.TRUE, r4.get("ok"));

        // 4. fix_maintenance blocked when allowRemoteMaintenanceFix=false even with module override off
        Map<String, Object> r5 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "fix_maintenance", singleIn);
        Assert.assertEquals("forbidden_by_policy", r5.get("code"));

        // 5. Batch > 64 targets rejected cleanly
        List<RtsControlService.TargetCoord> tooMany = new ArrayList<RtsControlService.TargetCoord>();
        for (int i = 0; i < 65; i++) tooMany.add(new RtsControlService.TargetCoord(0, 64, 0));
        Map<String, Object> r6 = ctrl.executeBatch("s1", "Alice", false, "fixed:n1", "toggle", tooMany);
        Assert.assertEquals("batch_limit_exceeded", r6.get("code"));

        // 6. Rate limiting (10 reqs / 10s -> 11th rejected; advancing clock 10s resets window)
        for (int i = 0; i < 10; i++) {
            ctrl.executeBatch("sRate", "Alice", false, "fixed:n1", "toggle", singleIn);
        }
        Map<String, Object> limited = ctrl.executeBatch("sRate", "Alice", false, "fixed:n1", "toggle", singleIn);
        Assert.assertEquals("rate_limited", limited.get("code"));
        clock.addAndGet(10_000_000_001L);
        Map<String, Object> afterWindow = ctrl.executeBatch("sRate", "Alice", false, "fixed:n1", "toggle", singleIn);
        Assert.assertEquals(Boolean.TRUE, afterWindow.get("ok"));
    }

    @Test
    public void testAeBridgeGracefulDegradationAndModuleGate() throws Exception {
        File dir = tmp.newFolder("rts-ae");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        MockWorldBridge bridge = new MockWorldBridge();
        RtsAnchorRegistry reg = new RtsAnchorRegistry(bridge, settings);

        // When ext.ae is absent -> aeAvailable=false, order returns ae_unavailable
        RtsAeBridgeService absentSvc = new RtsAeBridgeService(new MockContext(dir, false), settings, reg);
        Assert.assertEquals(Boolean.FALSE, absentSvc.getStatus("fixed:n1").get("aeAvailable"));
        Assert.assertEquals("ae_unavailable", absentSvc.orderRestock("fixed:n1", "", "minecraft:iron_ingot:0", 16, false, false, "Alice", "EBF").get("code"));

        // When ext.ae is available but aelink card missing -> missing_module
        MockContext presentCtx = new MockContext(dir, true);
        RtsAeBridgeService presentSvc = new RtsAeBridgeService(presentCtx, settings, reg);
        Assert.assertEquals(Boolean.TRUE, presentSvc.getStatus("s1", "Alice", false, "fixed:n1").get("aeAvailable"));
        Assert.assertEquals(Boolean.FALSE, presentSvc.getStatus("s1", "Alice", false, "fixed:n1").get("unlocked"));
        Assert.assertEquals("missing_module", presentSvc.orderRestock("s1", "Alice", false, "fixed:n1", "", "minecraft:iron_ingot:0", 16, false, false, "EBF").get("code"));

        // Non-owner Bob denied from ordering via Alice's anchor
        Assert.assertEquals("forbidden", presentSvc.orderRestock("sBob", "Bob", false, "fixed:n1", "", "minecraft:iron_ingot:0", 16, false, false, "EBF").get("code"));

        // Install aelink card -> order succeeds cleanly via ContractBus & passes actor/op/role/guestOwner!
        bridge.modules.add("aelink");
        Assert.assertEquals(Boolean.TRUE, presentSvc.getStatus("s1", "Alice", false, "fixed:n1").get("unlocked"));
        Map<String, Object> ord = presentSvc.orderRestock("s1", "Alice", false, "fixed:n1", "b1", "minecraft:iron_ingot:0", 16, false, false, "EBF");
        Assert.assertEquals(Boolean.TRUE, ord.get("ok"));
        Assert.assertEquals("Alice", presentCtx.lastContractPayload.get("actor"));
        Assert.assertEquals(Boolean.FALSE, presentCtx.lastContractPayload.get("op"));
        Assert.assertEquals("OWNER", presentCtx.lastContractPayload.get("role"));
    }

    @Test
    public void testMarkerPersistenceAndHostVerifiedContract() throws Exception {
        File saveData = tmp.newFolder("world-data");
        RtsMarkerStore store = new RtsMarkerStore(saveData, null);

        ContractCallContext ctxVeh = new ContractCallContext("vehicle", "rts.marker.v1", true);
        ContractCallContext ctxOther = new ContractCallContext("other", "rts.marker.v1", true);

        Map<String, Object> up = new LinkedHashMap<String, Object>();
        up.put("action", "upsert");
        up.put("kind", "rally");
        up.put("name", "无人机集结点 A");
        up.put("dim", Integer.valueOf(0));
        up.put("x", Integer.valueOf(-100));
        up.put("y", Integer.valueOf(64));
        up.put("z", Integer.valueOf(200));
        ContractResult res = store.handleContract(ctxVeh, up);
        Assert.assertTrue(res.isOk());
        RtsMarkerInfo saved = (RtsMarkerInfo) res.getData();
        Assert.assertEquals("vehicle", saved.ownerExt);

        // Other extension cannot delete vehicle's marker
        Map<String, Object> del = new LinkedHashMap<String, Object>();
        del.put("action", "remove");
        del.put("id", saved.id);
        Assert.assertEquals("forbidden", store.handleContract(ctxOther, del).getErrorCode());

        // Reload from disk -> persisted intact!
        RtsMarkerStore reloaded = new RtsMarkerStore(saveData, null);
        List<RtsMarkerInfo> list = reloaded.list(Integer.valueOf(0), null);
        Assert.assertEquals(1, list.size());
        Assert.assertEquals("无人机集结点 A", list.get(0).name);

        // Owner extension can remove cleanly
        Assert.assertTrue(reloaded.handleContract(ctxVeh, del).isOk());
        Assert.assertTrue(reloaded.list(Integer.valueOf(0), null).isEmpty());
    }

    private static final class MockWorldBridge implements RtsWorldBridge {
        final List<String> modules = new ArrayList<String>();
        @Override public void attach(WorldDirtyListener listener) {}
        @Override public void onServerStopping() {}
        @Override public void detach() {}
        @Override public boolean isGtAvailable() { return true; }
        @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.rts.sandbox.control"); }
        @Override public List<RtsAnchorInfo> listFixedNodes(int maxRadius) {
            RtsAnchorInfo a = new RtsAnchorInfo();
            a.anchorId = "fixed:n1"; a.kind = "fixed"; a.ownerExt = "rts"; a.ownerPlayer = "Alice"; a.name = "Base";
            a.tier = 2; a.radius = Math.min(32, maxRadius);
            a.dim = 0; a.x = 0; a.y = 64; a.z = 0;
            a.loaded = true; a.active = true;
            a.modules = new ArrayList<String>(modules);
            return Collections.singletonList(a);
        }
        @Override public boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp) { return true; }
        @Override public RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius) { return listFixedNodes(maxRadius).get(0); }
        @Override public void rebuildPersistentTickets() {}
        @Override public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent) {}
        @Override public void releaseOnDemandLease(String anchorId) {}
        @Override public int getForcedChunkCount(String anchorId) { return 0; }
        @Override public boolean isChunkLoaded(int dim, int cx, int cz) { return true; }
        @Override public int getUnloadedChunkReason(String anchorId, int dim, int cx, int cz) { return 1; }
        @Override public RtsChunkSnapshot scanLoadedChunkSurface(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int prevRev, long prevHash, PaletteResolver palette) { return null; }
        @Override public byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int yMin, int yMax, PaletteResolver palette) { return new byte[0]; }
        @Override public List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities) { return Collections.emptyList(); }
        @Override public RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z) { return null; }
        @Override public RtsControlResult executeMachineAction(int dim, int x, int y, int z, String action,
            String callerUser, boolean isOp, boolean allowRemoteFix) {
            return RtsControlResult.ok(x, y, z, "ok:" + action, "disabled");
        }
        @Override public File getWorldSaveDataDir() { return null; }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final boolean aeAvailable;
        final Logger log = LogManager.getLogger("RtsCtrlTest");
        Map<?, ?> lastContractPayload;
        MockContext(File dir, boolean aeAvailable) { this.dir = dir; this.aeAvailable = aeAvailable; }
        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return "rts"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public boolean canAccessNetworkByActor(String username, boolean isOp, String role, String guestOwner,
            String networkId, boolean writeAccess) {
            return true;
        }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}
                @Override public boolean isAvailable(String contractKey) {
                    return aeAvailable && ("ae.storage.query.v1".equals(contractKey) || "ae.craft.v1".equals(contractKey));
                }
                @Override public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (payload instanceof Map) {
                        lastContractPayload = (Map<?, ?>) payload;
                    }
                    return CompletableFuture.completedFuture(ContractResult.ok(Collections.singletonMap("submitted", Boolean.TRUE)));
                }
                @Override public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.ok(null);
                }
            };
        }
        @Override public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override
                @SuppressWarnings("unchecked")
                public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                    if ("maxVisibleRadius".equals(paramKey)) return (T) Integer.valueOf(32);
                    return null;
                }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }
        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}
        @Override public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try { return CompletableFuture.completedFuture(task.call()); }
            catch (Exception e) { CompletableFuture<T> cf = new CompletableFuture<T>(); cf.completeExceptionally(e); return cf; }
        }
        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}
        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return null; }
    }
}
