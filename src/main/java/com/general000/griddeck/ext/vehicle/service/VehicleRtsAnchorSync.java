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
 * Automatically handles:
 * <ul>
 *   <li>Registration of every online loaded drone as {@code mobile:vehicle:<droneId>} (small radius, never force-loads chunks).</li>
 *   <li>Monotonic {@code updateSeq} coordinate updates &amp; 10s lease heartbeats (30s TTL).</li>
 *   <li>Graceful degradation when {@code ext.rts} is absent or disabled, and automatic re-registration when {@code ext.rts} returns.</li>
 *   <li>Clean {@code unregister} on recall, chunk unload, server stop, or extension disable.</li>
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
        public long lastRenewNanos;

        LeaseHandle(String droneId, String anchorId, String leaseToken, long generation) {
            this.droneId = droneId;
            this.anchorId = anchorId;
            this.leaseToken = leaseToken;
            this.generation = generation;
        }
    }

    private final GridDeckContext ctx;
    private final LongSupplier nanoClock;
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

    public synchronized int activeLeaseCount() {
        return leases.size();
    }

    public synchronized String getLinkedAnchorId(String droneId) {
        LeaseHandle h = leases.get(droneId);
        return h != null ? h.anchorId : "";
    }

    public synchronized void syncDrones(List<DroneInfo> drones, int maxMobileRadius) {
        if (!isRtsAvailable()) {
            // ext.rts is absent or disabled -> clear local lease handles so we re-register cleanly if it returns
            leases.clear();
            return;
        }

        long now = nanoClock.getAsLong();
        Set<String> onlineIds = new HashSet<String>();
        if (drones != null) {
            for (DroneInfo d : drones) {
                if (d == null || d.droneId == null || !d.loaded) continue;
                onlineIds.add(d.droneId);
                syncOneLocked(d, maxMobileRadius, now);
            }
        }

        // Unregister leases whose drone went offline, unloaded, or was recalled
        List<String> stale = new ArrayList<String>();
        for (String id : leases.keySet()) {
            if (!onlineIds.contains(id)) {
                stale.add(id);
            }
        }
        for (String id : stale) {
            LeaseHandle h = leases.remove(id);
            if (h != null) {
                unregisterHandle(h);
            }
        }
    }

    public synchronized void unregisterOne(String droneId) {
        LeaseHandle h = leases.remove(droneId);
        if (h != null && isRtsAvailable()) {
            unregisterHandle(h);
        }
    }

    public synchronized void unregisterAll() {
        List<LeaseHandle> all = new ArrayList<LeaseHandle>(leases.values());
        leases.clear();
        if (!isRtsAvailable()) return;
        for (LeaseHandle h : all) {
            unregisterHandle(h);
        }
    }

    private void syncOneLocked(DroneInfo d, int maxMobileRadius, long nowNanos) {
        int bx = (int) Math.floor(d.x);
        int by = Math.max(0, Math.min(255, (int) Math.floor(d.y)));
        int bz = (int) Math.floor(d.z);
        int rad = Math.max(4, Math.min(d.radius > 0 ? d.radius : 12, maxMobileRadius));
        String nm = (d.name != null && !d.name.isEmpty()) ? d.name : d.droneId;

        LeaseHandle h = leases.get(d.droneId);
        if (h == null) {
            registerLocked(d.droneId, d.dim, bx, by, bz, rad, nm, nowNanos);
            return;
        }

        boolean moved = (bx != h.lastX || by != h.lastY || bz != h.lastZ || d.dim != h.lastDim);
        boolean metaChanged = (rad != h.lastRadius || !nm.equals(h.lastName));
        boolean needsHeartbeat = (nowNanos - h.lastRenewNanos) >= RENEW_INTERVAL_NANOS;
        if (!moved && !metaChanged && !needsHeartbeat) {
            return;
        }

        long nextSeq = h.updateSeq + 1L;
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "update");
        req.put("anchorId", h.anchorId);
        req.put("leaseToken", h.leaseToken);
        req.put("generation", Long.valueOf(h.generation));
        req.put("updateSeq", Long.valueOf(nextSeq));
        req.put("dim", Integer.valueOf(d.dim));
        req.put("x", Integer.valueOf(bx));
        req.put("y", Integer.valueOf(by));
        req.put("z", Integer.valueOf(bz));
        req.put("radius", Integer.valueOf(rad));
        req.put("name", nm);
        req.put("ttlMs", Long.valueOf(LEASE_TTL_MS));

        ContractResult res = callAnchorContract(req);
        if (res != null && res.isOk()) {
            h.updateSeq = nextSeq;
            h.lastDim = d.dim;
            h.lastX = bx;
            h.lastY = by;
            h.lastZ = bz;
            h.lastRadius = rad;
            h.lastName = nm;
            h.lastRenewNanos = nowNanos;
        } else if (res != null && ("not_found".equals(res.getErrorCode()) || "stale_generation".equals(res.getErrorCode()) || "unauthorized".equals(res.getErrorCode()))) {
            // Lease expired or RTS reloaded -> transparently re-register
            leases.remove(d.droneId);
            registerLocked(d.droneId, d.dim, bx, by, bz, rad, nm, nowNanos);
        }
    }

    private void registerLocked(String droneId, int dim, int x, int y, int z, int radius, String name, long nowNanos) {
        Map<String, Object> req = new LinkedHashMap<String, Object>();
        req.put("action", "register");
        req.put("id", droneId);
        req.put("dim", Integer.valueOf(dim));
        req.put("x", Integer.valueOf(x));
        req.put("y", Integer.valueOf(y));
        req.put("z", Integer.valueOf(z));
        req.put("radius", Integer.valueOf(radius));
        req.put("name", name);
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
        LeaseHandle h = new LeaseHandle(droneId, anchorId, token, gen);
        h.lastDim = dim;
        h.lastX = x;
        h.lastY = y;
        h.lastZ = z;
        h.lastRadius = radius;
        h.lastName = name;
        h.lastRenewNanos = nowNanos;
        leases.put(droneId, h);
    }

    private void unregisterHandle(LeaseHandle h) {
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
        } catch (Exception e) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.vehicle] rts.anchor.v1 call skipped: {}", e.getMessage());
            }
            return null;
        }
    }
}
