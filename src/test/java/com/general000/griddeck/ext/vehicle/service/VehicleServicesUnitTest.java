package com.general000.griddeck.ext.vehicle.service;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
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
import com.general000.griddeck.ext.vehicle.bridge.VehicleWorldBridge;
import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Pure-Java unit tests for VEH-1 {@code ext.vehicle} settings clamping, {@code rts.anchor.v1}
 * mobile lease sync/reconnect/unregister, ownership &amp; distance/quota/rate governance,
 * formation spacing, and {@code vehicle.fleet.v1} host-verified contract.
 */
public final class VehicleServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSettingsClampingAndReload() throws Exception {
        File dir = tmp.newFolder("veh-settings");
        VehicleSettingsStore store = new VehicleSettingsStore(dir, null);
        store.update(Integer.valueOf(99), Integer.valueOf(0), Integer.valueOf(100), Integer.valueOf(9999), Boolean.TRUE);

        VehicleSettingsStore reloaded = new VehicleSettingsStore(dir, null);
        VehicleSettingsStore.Data d = reloaded.snapshot();
        Assert.assertEquals(16, d.maxDronesPerPlayer);
        Assert.assertEquals(1, d.maxDronesGlobal);
        Assert.assertEquals(32, d.maxMobileRadius);
        Assert.assertEquals(1024, d.maxCommandDistance);
        Assert.assertTrue(d.infiniteEnergy);
    }

    @Test
    public void testRtsAnchorSyncRegisterUpdateReconnectAndUnregister() throws Exception {
        File dir = tmp.newFolder("veh-sync");
        AtomicLong clock = new AtomicLong(1_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.rtsAvailable = false;

        VehicleRtsAnchorSync sync = new VehicleRtsAnchorSync(ctx, clock::get);
        DroneInfo d1 = makeDrone("drn_01", "Alice", 2, 0, 10, 70, 20, true);

        // 1. When ext.rts is unavailable, sync degrades gracefully with zero calls
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(0, sync.activeLeaseCount());
        Assert.assertEquals(0, ctx.contractCalls.size());

        // 2. When ext.rts becomes available -> registers mobile anchor
        ctx.rtsAvailable = true;
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(1, sync.activeLeaseCount());
        Assert.assertEquals("mobile:vehicle:drn_01", sync.getLinkedAnchorId("drn_01"));
        Assert.assertEquals("register", ctx.contractCalls.get(0).get("action"));

        // 3. No move & within 10s -> no redundant update call
        clock.addAndGet(3_000_000_000L);
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(1, ctx.contractCalls.size());

        // 4. Move 2 blocks -> sends update with updateSeq=1
        d1.x = 12;
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(2, ctx.contractCalls.size());
        Assert.assertEquals("update", ctx.contractCalls.get(1).get("action"));
        Assert.assertEquals(Long.valueOf(1L), ctx.contractCalls.get(1).get("updateSeq"));

        // 5. Heartbeat after 11s -> sends update with updateSeq=2
        clock.addAndGet(11_000_000_000L);
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(3, ctx.contractCalls.size());
        Assert.assertEquals(Long.valueOf(2L), ctx.contractCalls.get(2).get("updateSeq"));

        // 6. Simulate RTS reload returning not_found -> transparently re-registers
        ctx.nextUpdateError = "not_found";
        d1.z = 25;
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(5, ctx.contractCalls.size()); // failed update + fresh register
        Assert.assertEquals("register", ctx.contractCalls.get(4).get("action"));
        Assert.assertEquals(1, sync.activeLeaseCount());

        // 7. Drone unloads -> immediately unregisters lease
        d1.loaded = false;
        sync.syncDrones(Collections.singletonList(d1), 16);
        Assert.assertEquals(0, sync.activeLeaseCount());
        Assert.assertEquals("unregister", ctx.contractCalls.get(5).get("action"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testOwnershipDistanceQuotaFormationAndContract() throws Exception {
        File dir = tmp.newFolder("veh-coord");
        VehicleSettingsStore settings = new VehicleSettingsStore(dir, null);
        settings.update(Integer.valueOf(2), Integer.valueOf(4), Integer.valueOf(16), Integer.valueOf(100), Boolean.FALSE);

        MockContext ctx = new MockContext(dir);
        ctx.rtsAvailable = true;
        MockWorldBridge bridge = new MockWorldBridge();
        VehicleRtsAnchorSync sync = new VehicleRtsAnchorSync(ctx);
        VehicleFleetCoordinator coord = new VehicleFleetCoordinator(ctx, bridge, settings, sync);

        // Non-OP spawn rejected
        boolean threw = false;
        try {
            coord.handleSpawnDrone("Alice", false, 0, 0, 65, 0, 2, "D1");
        } catch (SecurityException se) {
            threw = true;
        }
        Assert.assertTrue(threw);

        // OP spawns 2 drones up to per-player cap (2); 3rd hits quota_exceeded
        Map<String, Object> s1 = coord.handleSpawnDrone("Admin", true, 0, 0, 65, 0, 2, "Scout-1");
        Map<String, Object> s2 = coord.handleSpawnDrone("Admin", true, 0, 2, 65, 0, 2, "Scout-2");
        Map<String, Object> s3 = coord.handleSpawnDrone("Admin", true, 0, 4, 65, 0, 2, "Scout-3");
        Assert.assertEquals(Boolean.TRUE, s1.get("ok"));
        Assert.assertEquals(Boolean.TRUE, s2.get("ok"));
        Assert.assertEquals("quota_exceeded", s3.get("code"));

        String id1 = ((DroneInfo) s1.get("drone")).droneId;
        String id2 = ((DroneInfo) s2.get("drone")).droneId;

        // Non-owner non-OP cannot command Admin's drone
        Map<String, Object> denied = coord.handleCommand("sess-bob", "Bob", false, Collections.singletonList(id1), "hover", null, null, null, null);
        Assert.assertEquals(Integer.valueOf(1), denied.get("failed"));
        List<Map<String, Object>> deniedRes = (List<Map<String, Object>>) denied.get("results");
        Assert.assertEquals("forbidden", deniedRes.get(0).get("code"));

        // Distance > maxCommandDistance (100) rejected
        Map<String, Object> tooFar = coord.handleCommand("sess-adm", "Admin", true, Collections.singletonList(id1), "move", 500.0D, 65.0D, 0.0D, null);
        Assert.assertEquals(Integer.valueOf(1), tooFar.get("failed"));
        Assert.assertEquals("distance_exceeded", ((List<Map<String, Object>>) tooFar.get("results")).get(0).get("code"));

        // Multi-drone formation move succeeds & separates targets
        Map<String, Object> moved = coord.handleCommand("sess-adm", "Admin", true, Arrays.asList(id1, id2), "move", 20.0D, 70.0D, 30.0D, null);
        Assert.assertEquals(Integer.valueOf(2), moved.get("succeeded"));
        DroneInfo after1 = bridge.drones.get(id1);
        DroneInfo after2 = bridge.drones.get(id2);
        double sep = Math.hypot(after1.targetX - after2.targetX, after1.targetZ - after2.targetZ);
        Assert.assertTrue("Formation targets must be spaced apart", sep >= 2.0D);

        // Public host-verified vehicle.fleet.v1 contract
        ContractCallContext exCtx = new ContractCallContext("example", "vehicle.fleet.v1", true);
        ContractResult cr = coord.handleFleetContract(exCtx, Collections.singletonMap("action", "list"));
        Assert.assertTrue(cr.isOk());
        Map<String, Object> crData = (Map<String, Object>) cr.getData();
        Assert.assertEquals("example", crData.get("callerExt"));
        Assert.assertEquals(2, ((List<?>) crData.get("drones")).size());
        Assert.assertEquals(Integer.valueOf(2), crData.get("airCount"));
        Assert.assertEquals(Integer.valueOf(0), crData.get("groundCount"));
    }

    @Test
    public void testGroundRoverDirectDriveOwnershipAndAirRejection() throws Exception {
        File dir = tmp.newFolder("veh-rover");
        VehicleSettingsStore settings = new VehicleSettingsStore(dir, null);
        MockContext ctx = new MockContext(dir);
        ctx.rtsAvailable = true;
        MockWorldBridge bridge = new MockWorldBridge();
        VehicleRtsAnchorSync sync = new VehicleRtsAnchorSync(ctx);
        VehicleFleetCoordinator coord = new VehicleFleetCoordinator(ctx, bridge, settings, sync);

        Map<String, Object> airSpawn = coord.handleSpawnDrone("Alice", true, 0, 0, 70, 0, 2, "air", "Sky-1");
        Map<String, Object> gndSpawn = coord.handleSpawnDrone("Alice", true, 0, 4, 64, 0, 2, "ground", "Crawler-1");
        Assert.assertEquals(Boolean.TRUE, airSpawn.get("ok"));
        Assert.assertEquals(Boolean.TRUE, gndSpawn.get("ok"));
        String airId = ((DroneInfo) airSpawn.get("drone")).droneId;
        String gndId = ((DroneInfo) gndSpawn.get("drone")).droneId;
        Assert.assertEquals("ground", ((DroneInfo) gndSpawn.get("drone")).vehicleClass);

        // Mixed fleet counts reported cleanly
        Map<String, Object> fleet = coord.handleFleetList();
        Assert.assertEquals(Integer.valueOf(1), fleet.get("airCount"));
        Assert.assertEquals(Integer.valueOf(1), fleet.get("groundCount"));

        // Direct drive on air drone rejected cleanly with ground_only
        Map<String, Object> airDrive = coord.handleDirectDrive("s-alice", "Alice", true, airId, 1.0D, 0.0D, false);
        Assert.assertEquals(Boolean.FALSE, airDrive.get("ok"));
        Assert.assertEquals("ground_only", airDrive.get("code"));

        // Direct drive by non-owner non-OP rejected cleanly with forbidden
        Map<String, Object> deniedDrive = coord.handleDirectDrive("s-bob", "Bob", false, gndId, 1.0D, 0.0D, false);
        Assert.assertEquals(Boolean.FALSE, deniedDrive.get("ok"));
        Assert.assertEquals("forbidden", deniedDrive.get("code"));

        // Direct drive by owner succeeds & brake succeeds
        Map<String, Object> okDrive = coord.handleDirectDrive("s-alice", "Alice", false, gndId, 1.0D, -0.5D, false);
        Assert.assertEquals(Boolean.TRUE, okDrive.get("ok"));
        Assert.assertEquals("direct_drive", ((DroneInfo) okDrive.get("drone")).mode);

        Map<String, Object> okBrake = coord.handleDirectDrive("s-alice", "Alice", false, gndId, 0.0D, 0.0D, true);
        Assert.assertEquals(Boolean.TRUE, okBrake.get("ok"));
        Assert.assertEquals("idle_hover", ((DroneInfo) okBrake.get("drone")).mode);
    }

    private static DroneInfo makeDrone(String id, String owner, int tier, int dim, double x, double y, double z, boolean loaded) {
        DroneInfo d = new DroneInfo();
        d.droneId = id;
        d.name = "Drone-" + id;
        d.owner = owner;
        d.tier = tier;
        d.dim = dim;
        d.x = x; d.y = y; d.z = z;
        d.homeDim = dim; d.homeX = x; d.homeY = y; d.homeZ = z;
        d.radius = tier >= 2 ? 16 : 12;
        d.loaded = loaded;
        d.mode = "idle_hover";
        d.energy = 100000; d.maxEnergy = 100000; d.energyPct = 100;
        return d;
    }

    private static final class MockWorldBridge implements VehicleWorldBridge {
        final Map<String, DroneInfo> drones = new LinkedHashMap<String, DroneInfo>();
        final AtomicInteger seq = new AtomicInteger(0);

        @Override public List<DroneInfo> listAllDrones(int maxMobileRadius) {
            List<DroneInfo> out = new ArrayList<DroneInfo>();
            for (DroneInfo d : drones.values()) out.add(d.copy());
            return out;
        }
        @Override public DroneInfo findDrone(String droneId, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            return d != null ? d.copy() : null;
        }
        @Override public ActionOutcome spawnDrone(int dim, double x, double y, double z, int tier, String vehicleClass, String owner, String name, int maxMobileRadius) {
            boolean isGnd = "ground".equalsIgnoreCase(vehicleClass);
            String id = (isGnd ? "rov_t" : "drn_t") + seq.incrementAndGet();
            DroneInfo d = makeDrone(id, owner, tier, dim, x, y, z, true);
            d.vehicleClass = isGnd ? "ground" : "air";
            d.radius = isGnd ? (tier >= 2 ? 18 : 14) : (tier >= 2 ? 16 : 12);
            if (name != null && !name.isEmpty()) d.name = name;
            drones.put(id, d);
            return ActionOutcome.success("spawned", d.copy());
        }
        @Override public ActionOutcome commandMove(String droneId, double tx, double ty, double tz, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.targetX = tx; d.targetY = ty; d.targetZ = tz; d.mode = "moving";
            return ActionOutcome.success("moving", d.copy());
        }
        @Override public ActionOutcome commandHover(String droneId, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.mode = "idle_hover";
            return ActionOutcome.success("hover", d.copy());
        }
        @Override public ActionOutcome commandReturnHome(String droneId, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.mode = "returning";
            return ActionOutcome.success("rth", d.copy());
        }
        @Override public ActionOutcome commandSetPatrol(String droneId, List<DroneWaypoint> waypoints, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.waypoints = new ArrayList<DroneWaypoint>(waypoints);
            d.mode = "patrol";
            return ActionOutcome.success("patrol", d.copy());
        }
        @Override public ActionOutcome commandClearPatrol(String droneId, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.waypoints.clear(); d.mode = "idle_hover";
            return ActionOutcome.success("cleared", d.copy());
        }
        @Override public ActionOutcome commandDirectDrive(String droneId, double throttle, double steer, boolean brake, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            if (!"ground".equalsIgnoreCase(d.vehicleClass)) return ActionOutcome.failure("ground_only", "ground only");
            d.mode = brake ? "idle_hover" : "direct_drive";
            return ActionOutcome.success(brake ? "braked" : "driving", d.copy());
        }
        @Override public ActionOutcome commandRecall(String droneId) {
            drones.remove(droneId);
            return ActionOutcome.success("recalled", null);
        }
        @Override public ActionOutcome renameDrone(String droneId, String newName, int maxMobileRadius) {
            DroneInfo d = drones.get(droneId);
            if (d == null) return ActionOutcome.failure("not_found", "missing");
            d.name = newName;
            return ActionOutcome.success("renamed", d.copy());
        }
        @Override public void setInfiniteEnergy(boolean infinite) {}
        @Override public void reloadForCurrentWorld() {}
        @Override public void onServerStopping() {}
        @Override public File getWorldSaveDataDir() { return null; }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final Logger log = LogManager.getLogger("VehicleTest");
        final List<Map<String, Object>> contractCalls = new ArrayList<Map<String, Object>>();
        final AtomicLong genSeq = new AtomicLong(0);
        boolean rtsAvailable = false;
        String nextUpdateError = null;

        MockContext(File dir) { this.dir = dir; }
        @Override public int coreApiVersion() { return 2; }
        @Override public String extensionId() { return "vehicle"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}
                @Override public boolean isAvailable(String contractKey) {
                    return rtsAvailable && "rts.anchor.v1".equals(contractKey);
                }
                @Override
                @SuppressWarnings("unchecked")
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    Map<String, Object> req = new LinkedHashMap<String, Object>((Map<String, Object>) payload);
                    contractCalls.add(req);
                    String action = String.valueOf(req.get("action"));
                    if ("register".equals(action)) {
                        Map<String, Object> out = new LinkedHashMap<String, Object>();
                        out.put("anchorId", "mobile:vehicle:" + req.get("id"));
                        out.put("leaseToken", "tok-" + req.get("id"));
                        out.put("generation", Long.valueOf(genSeq.incrementAndGet()));
                        return CompletableFuture.completedFuture(ContractResult.ok(out));
                    }
                    if ("update".equals(action) && nextUpdateError != null) {
                        String code = nextUpdateError;
                        nextUpdateError = null;
                        return CompletableFuture.completedFuture(ContractResult.error(code, "simulated"));
                    }
                    return CompletableFuture.completedFuture(ContractResult.ok(Collections.singletonMap("ok", Boolean.TRUE)));
                }
                @Override public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.ok(null);
                }
            };
        }
        @Override public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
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
