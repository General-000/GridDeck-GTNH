package com.general000.griddeck.ext.vehicle.service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.vehicle.model.DroneInfo;

/**
 * Zero-coupling cross-extension synchronizer managing {@code rts.anchor.v1} mobile anchor leases
 * strictly through Core {@code ContractBus} (ZERO {@code ext.rts} Java imports).
 * <p>
 * Deadlock-free concurrency design (P0-9):
 * <ul>
 *   <li>NEVER holds {@link #lock} across {@code ContractBus.call("rts.anchor.v1", ...).get(...)}.</li>
 *   <li>Computes desired register/update/unregister operations under a short {@link #lock} critical section,
 *       executes all contract invocations OUTSIDE the lock, then reconciles lease handles back under {@link #lock}.</li>
 *   <li>Propagates {@code ownerPlayer} to {@code rts.anchor.v1} so RTS enforces strict multiplayer isolation on mobile anchors.</li>
 * </ul>
 */
public final class VehicleRtsAnchorSync {

    public static final String CONTRACT_RTS_ANCHOR = "rts.anchor.v1";
    private static final long LEASE_TTL_MS = 30_000L;
    private static final long RENEW_INTERVAL_NANOS = 10_000_000_000L;

    public static final class LeaseHandle {
        public final String droneId;
        public final String anchorId;
        public final String leaseToken;
        public final long generation;
        public long updateSeq;
        public int lastDim;
        public int lastX;
        public int lastY;
        public int lastZ;
        public int lastRadius;
        public String lastName;
        public String lastOwner;
        public long lastRenewNanos;

        LeaseHandle(String droneId, String anchorId, String leaseToken, long generation) {
            this.droneId = droneId;
            this.anchorId = anchorId;
            this.leaseToken = leaseToken;
            this.generation = generation;
        }
    }

    private static final class RegisterPlan {
        final String droneId;
        final int dim;
        final int x;
        final int y;
        final int z;
        final int radius;
        final String name;
        final String owner;

        RegisterPlan(String droneId, int dim, int x, int y, int z, int radius, String name, String owner) {
            this.droneId = droneId;
            this.dim = dim;
            this.x = x;
            this.y = y;
            this.z = z;
            this.radius = radius;
            this.name = name;
            this.owner = owner;
        }
    }

    private static final class UpdatePlan {
        final LeaseHandle snapshotHandle;
        final long nextSeq;
        final RegisterPlan target;

        UpdatePlan(LeaseHandle snapshotHandle, long nextSeq, RegisterPlan target) {
            this.snapshotHandle = snapshotHandle;
            this.nextSeq = nextSeq;
            this.target = target;
        }
    }

    private final GridDeckContext ctx;
    private final LongSupplier nanoClock;
    private final Object lock = new Object();
    private final Map<String, LeaseHandle> leases = new HashMap<String, LeaseHandle>();

    public VehicleRtsAnchorSync(GridDeckContext ctx) {
        this(ctx, System::nanoTime);
    }

    public VehicleRtsAnchorSync(GridDeckContext ctx, LongSupplier nanoClock) {
        this.ctx = ctx;
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
    }

    public boolean isRtsAvailable() {
        return ctx != null && ctx.contracts() != null && ctx.contracts().isAvailable(CONTRACT_RTS_ANCHOR);
    }

    public int activeLeaseCount() {
        synchronized (lock) {
            return leases.size();
        }
    }

    public String getLinkedAnchorId(String droneId) {
        synchronized (lock) {
            LeaseHandle h = leases.get(droneId);
            return h != null ? h.anchorId : "";
        }
    }

    /**
     * Synchronizes online vehicles with {@code rts.anchor.v1} without holding {@link #lock} during
     * any blocking {@code ContractBus.call(...)} invocation.
     */
    public void syncDrones(List<DroneInfo> drones, int maxMobileRadius) {
        if (!isRtsAvailable()) {
            synchronized (lock) {
                leases.clear();
            }
            return;
        }

        long now = nanoClock.getAsLong();
        List<RegisterPlan> toRegister = new ArrayList<RegisterPlan>();
        List<UpdatePlan> toUpdate = new ArrayList<UpdatePlan>();
        List<LeaseHandle> toUnregister = new ArrayList<LeaseHandle>();

        // Phase 1: compute desired actions under brief in-memory lock (ZERO blocking calls!)
        synchronized (lock) {
            Set<String> onlineIds = new HashSet<String>();
            if (drones != null) {
                for (DroneInfo d : drones) {
                    if (d == null || d.droneId == null || !d.loaded) continue;
                    onlineIds.add(d.droneId);

                    int bx = (int) Math.floor(d.x);
                    int by = Math.max(0, Math.min(255, (int) Math.floor(d.y)));
                    int bz = (int) Math.floor(d.z);
                    int rad = Math.max(4, Math.min(d.radius > 0 ? d.radius : 12, maxMobileRadius));
                    String nm = (d.name != null && !d.name.isEmpty()) ? d.name : d.droneId;
                    String owner = d.owner != null ? d.owner.trim() : "";
                    RegisterPlan target = new RegisterPlan(d.droneId, d.dim, bx, by, bz, rad, nm, owner);

                    LeaseHandle h = leases.get(d.droneId);
                    if (h == null) {
                        toRegister.add(target);
                        continue;
                    }
                    boolean moved = (bx != h.lastX || by != h.lastY || bz != h.lastZ || d.dim != h.lastDim);
                    boolean metaChanged = (rad != h.lastRadius
                        || !nm.equals(h.lastName)
                        || !owner.equals(h.lastOwner != null ? h.lastOwner : ""));
                    boolean needsHeartbeat = (now - h.lastRenewNanos) >= RENEW_INTERVAL_NANOS;
                    if (moved || metaChanged || needsHeartbeat) {
                        toUpdate.add(new UpdatePlan(h, h.updateSeq + 1L, target));
                    }
                }
            }

            List<String> staleIds = new ArrayList<String>();
            for (String id : leases.keySet()) {
                if (!onlineIds.contains(id)) {
                    staleIds.add(id);
                }
            }
            for (String id : staleIds) {
                LeaseHandle removed = leases.remove(id);
                if (removed != null) {
                    toUnregister.add(removed);
                }
            }
        }

        // Phase 2: execute ALL ContractBus calls strictly OUTSIDE lock!
        for (RegisterPlan plan : toRegister) {
            executeRegisterOutsideLock(plan, now);
        }

        for (UpdatePlan plan : toUpdate) {
            executeUpdateOutsideLock(plan, now);
        }

        for (LeaseHandle h : toUnregister) {
            unregisterHandleOutsideLock(h);
        }
    }

    public void unregisterOne(String droneId) {
        LeaseHandle h;
        synchronized (lock) {
            h = leases.remove(droneId);
        }
        if (h != null && isRtsAvailable()) {
            unregisterHandleOutsideLock(h);
        }
    }

    public void unregisterAll() {
        List<LeaseHandle> all;
        synchronized (lock) {
            all = new ArrayList<LeaseHandle>(leases.values());
            leases.clear();
        }
        if (!isRtsAvailable()) return;
        for (LeaseHandle h : all) {
            unregisterHandleOutsideLock(h);
        }
    }

    private void executeUpdateOutsideLock(UpdatePlan plan, long nowNanos) {
        LeaseHandle h = plan.snapshotHandle;
        RegisterPlan t = plan.target;
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "update");
        req.put("anchorId", h.anchorId);
        req.put("leaseToken", h.leaseToken);
        req.put("generation", Long.valueOf(h.generation));
        req.put("updateSeq", Long.valueOf(plan.nextSeq));
        req.put("dim", Integer.valueOf(t.dim));
        req.put("x", Integer.valueOf(t.x));
        req.put("y", Integer.valueOf(t.y));
        req.put("z", Integer.valueOf(t.z));
        req.put("radius", Integer.valueOf(t.radius));
        req.put("name", t.name);
        req.put("ownerPlayer", t.owner);
        req.put("ttlMs", Long.valueOf(LEASE_TTL_MS));

        ContractResult res = callAnchorContract(req);
        if (res != null && res.isOk()) {
            synchronized (lock) {
                LeaseHandle current = leases.get(t.droneId);
                if (current == h) {
                    if (plan.nextSeq > current.updateSeq) {
                        current.updateSeq = plan.nextSeq;
                    }
                    current.lastDim = t.dim;
                    current.lastX = t.x;
                    current.lastY = t.y;
                    current.lastZ = t.z;
                    current.lastRadius = t.radius;
                    current.lastName = t.name;
                    current.lastOwner = t.owner;
                    current.lastRenewNanos = nowNanos;
                }
            }
        } else if (res != null
            && ("not_found".equals(res.getErrorCode())
                || "stale_generation".equals(res.getErrorCode())
                || "unauthorized".equals(res.getErrorCode()))) {
            // Lease expired or RTS reloaded -> drop stale handle under lock, then re-register outside lock
            synchronized (lock) {
                LeaseHandle current = leases.get(t.droneId);
                if (current == h) {
                    leases.remove(t.droneId);
                }
            }
            executeRegisterOutsideLock(t, nowNanos);
        }
    }

    private void executeRegisterOutsideLock(RegisterPlan plan, long nowNanos) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "register");
        req.put("id", plan.droneId);
        req.put("dim", Integer.valueOf(plan.dim));
        req.put("x", Integer.valueOf(plan.x));
        req.put("y", Integer.valueOf(plan.y));
        req.put("z", Integer.valueOf(plan.z));
        req.put("radius", Integer.valueOf(plan.radius));
        req.put("name", plan.name);
        req.put("ownerPlayer", plan.owner);
        req.put("ttlMs", Long.valueOf(LEASE_TTL_MS));

        ContractResult res = callAnchorContract(req);
        if (res == null || !res.isOk() || !(res.getData() instanceof Map)) {
            return;
        }
        Map<?, ?> data = (Map<?, ?>) res.getData();
        String anchorId = data.get("anchorId") != null ? String.valueOf(data.get("anchorId")) : "";
        String token = data.get("leaseToken") != null ? String.valueOf(data.get("leaseToken")) : "";
        long gen = data.get("generation") instanceof Number ? ((Number) data.get("generation")).longValue() : 0L;
        if (anchorId.isEmpty() || token.isEmpty() || gen <= 0L) {
            return;
        }
        LeaseHandle created = new LeaseHandle(plan.droneId, anchorId, token, gen);
        created.lastDim = plan.dim;
        created.lastX = plan.x;
        created.lastY = plan.y;
        created.lastZ = plan.z;
        created.lastRadius = plan.radius;
        created.lastName = plan.name;
        created.lastOwner = plan.owner;
        created.lastRenewNanos = nowNanos;
        synchronized (lock) {
            LeaseHandle existing = leases.get(plan.droneId);
            if (existing == null || created.generation >= existing.generation) {
                leases.put(plan.droneId, created);
            }
        }
    }

    private void unregisterHandleOutsideLock(LeaseHandle h) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "unregister");
        req.put("anchorId", h.anchorId);
        req.put("leaseToken", h.leaseToken);
        req.put("generation", Long.valueOf(h.generation));
        callAnchorContract(req);
    }

    private ContractResult callAnchorContract(Map<String, Object> req) {
        try {
            return ctx.contracts().call(CONTRACT_RTS_ANCHOR, req, 2_000L).get(2_500L, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.vehicle] rts.anchor.v1 call skipped: {}", t.getMessage());
            }
            return null;
        }
    }
}
