package com.general000.griddeck.ext.vehicle.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.vehicle.bridge.VehicleWorldBridge;
import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Pure-Java fleet governance, permanent multiplayer isolation, command validation, rate-limiting,
 * audit logging, Core-scheduled telemetry broadcaster, and {@code vehicle.fleet.v1} contract provider.
 */
public final class VehicleFleetCoordinator {

    public static final String TOPIC_FLEET_LIVE = "fleet:live";
    public static final String TASK_VEHICLE_TICKER = "vehicle_ticker";
    public static final int MAX_BATCH_DRONES = 16;
    private static final int RATE_LIMIT_WINDOW_MS = 10_000;
    private static final int RATE_LIMIT_MAX = 15;
    private static final int DRIVE_RATE_LIMIT_MAX = 40;
    private static final long RATE_PRUNE_INTERVAL_MS = 30_000L;

    private final GridDeckContext ctx;
    private final VehicleWorldBridge worldBridge;
    private final VehicleSettingsStore settingsStore;
    private final VehicleRtsAnchorSync anchorSync;
    private final ConcurrentHashMap<String, Deque<Long>> rateBuckets = new ConcurrentHashMap<String, Deque<Long>>();
    private final ConcurrentHashMap<String, Deque<Long>> driveRateBuckets = new ConcurrentHashMap<String, Deque<Long>>();

    private volatile long lastTelemetryPushMs = 0L;
    private volatile long lastAnchorSyncMs = 0L;
    private volatile long lastRatePruneMs = 0L;
    private volatile boolean started = false;

    public VehicleFleetCoordinator(GridDeckContext ctx, VehicleWorldBridge worldBridge,
        VehicleSettingsStore settingsStore, VehicleRtsAnchorSync anchorSync) {
        this.ctx = ctx;
        this.worldBridge = worldBridge;
        this.settingsStore = settingsStore;
        this.anchorSync = anchorSync;
    }

    public synchronized void start() {
        if (started) return;
        started = true;
        worldBridge.reloadForCurrentWorld();
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        worldBridge.setInfiniteEnergy(cfg.infiniteEnergy);
        worldBridge.setQuotaLimits(cfg.maxDronesPerPlayer, cfg.maxDronesGlobal);
        ctx.scheduleAsync(TASK_VEHICLE_TICKER, this::tickLoop, 200L);
    }

    public synchronized void onServerStopping() {
        started = false;
        ctx.cancelTask(TASK_VEHICLE_TICKER);
        anchorSync.unregisterAll();
        worldBridge.onServerStopping();
    }

    public synchronized void shutdown() {
        started = false;
        ctx.cancelTask(TASK_VEHICLE_TICKER);
        anchorSync.unregisterAll();
        rateBuckets.clear();
        driveRateBuckets.clear();
    }

    private void tickLoop() {
        if (!started) return;
        try {
            long now = System.currentTimeMillis();
            if ((now - lastRatePruneMs) >= RATE_PRUNE_INTERVAL_MS) {
                lastRatePruneMs = now;
                pruneRateBuckets(now);
            }

            VehicleSettingsStore.Data cfg = settingsStore.snapshot();

            // 1. Sync rts.anchor.v1 leases at ~1 Hz whenever RTS is available (lock-free contract calls!)
            boolean needAnchorSync = (now - lastAnchorSyncMs) >= 1_000L;
            Collection<String> subs = ctx.sessions() != null
                ? ctx.sessions().getSubscribers(TOPIC_FLEET_LIVE)
                : java.util.Collections.<String>emptyList();

            // Zero-subscriber hibernation: skip telemetry entirely when no WS client subscribes
            boolean needTelemetry = false;
            if (subs != null && !subs.isEmpty()) {
                int maxHz = 1;
                for (String sid : subs) {
                    Integer hz = ctx.tiers() != null
                        ? ctx.tiers().getEffectiveValue(sid, "telemetryHz", Integer.class)
                        : Integer.valueOf(3);
                    if (hz != null && hz.intValue() > maxHz) maxHz = hz.intValue();
                }
                long intervalMs = Math.max(100L, 1000L / Math.max(1, maxHz));
                if ((now - lastTelemetryPushMs) >= intervalMs) {
                    needTelemetry = true;
                }
            }

            if (!needAnchorSync && !needTelemetry) {
                return;
            }

            List<DroneInfo> drones = worldBridge.listAllDrones(cfg.maxMobileRadius);
            if (needAnchorSync) {
                lastAnchorSyncMs = now;
                anchorSync.syncDrones(drones, cfg.maxMobileRadius);
            }
            if (needTelemetry && subs != null && !subs.isEmpty()) {
                lastTelemetryPushMs = now;
                publishIsolatedTelemetry(subs, drones, now);
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.vehicle] tickLoop error: {}", t.getMessage());
            }
        }
    }

    /**
     * Broadcasts live telemetry on {@code fleet:live} without EVER leaking one player's vehicles to another.
     * <ul>
     *   <li>All subscribers are OP -> broadcast all drones.</li>
     *   <li>All subscribers resolve to the same effective owner (e.g. player + their GUEST) -> broadcast only that owner's drones.</li>
     *   <li>Multiple distinct non-OP owners subscribed concurrently -> omit {@code drones} array on shared topic so
     *       each client stays strictly isolated via owner-scoped {@code fleet.list} refreshes.</li>
     * </ul>
     */
    private void publishIsolatedTelemetry(Collection<String> subs, List<DroneInfo> allDrones, long now) {
        SessionQuery sq = ctx.sessions();
        boolean allOp = true;
        String sharedOwner = null;
        boolean mixedOwners = false;

        if (sq != null) {
            for (String sid : subs) {
                boolean guest = sq.isGuest(sid);
                boolean op = !guest && sq.isOp(sid);
                if (!op) {
                    allOp = false;
                    String effOwner = guest ? safeTrim(sq.getGuestOwner(sid)) : safeTrim(sq.getUsername(sid));
                    if (effOwner.isEmpty()) {
                        mixedOwners = true;
                        break;
                    }
                    if (sharedOwner == null) {
                        sharedOwner = effOwner;
                    } else if (!sharedOwner.equalsIgnoreCase(effOwner)) {
                        mixedOwners = true;
                        break;
                    }
                }
            }
        } else {
            allOp = false;
            mixedOwners = true;
        }

        // If OP + non-OP are both on the shared topic, only push if all non-OP share a single owner
        if (!allOp && mixedOwners) {
            Map<String, Object> msg = new LinkedHashMap<String, Object>();
            msg.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
            msg.put("serverTimeMs", Long.valueOf(now));
            ctx.publishText(TOPIC_FLEET_LIVE, "fleet.telemetry", msg);
            return;
        }

        List<DroneInfo> payloadDrones;
        if (allOp) {
            payloadDrones = allDrones;
        } else {
            payloadDrones = new ArrayList<DroneInfo>();
            for (DroneInfo d : allDrones) {
                if (d != null && d.owner != null && !d.owner.trim().isEmpty()
                    && d.owner.trim().equalsIgnoreCase(sharedOwner)) {
                    payloadDrones.add(d);
                }
            }
        }
        enrichAnchorIds(payloadDrones);
        Map<String, Object> msg = new LinkedHashMap<String, Object>();
        msg.put("drones", payloadDrones);
        msg.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
        msg.put("serverTimeMs", Long.valueOf(now));
        ctx.publishText(TOPIC_FLEET_LIVE, "fleet.telemetry", msg);
    }

    // ---- Permanent Strict Multiplayer Isolation Helper ----

    public static boolean canAccessVehicle(DroneInfo d, String username, boolean isOp,
        String role, String guestOwner, boolean writeAccess) {
        if (d == null) {
            return false;
        }
        boolean isGuest = "GUEST".equalsIgnoreCase(role);
        if (isGuest) {
            if (writeAccess) {
                return false;
            }
            String owner = safeTrim(d.owner);
            String gOwner = safeTrim(guestOwner);
            return !owner.isEmpty() && !gOwner.isEmpty() && owner.equalsIgnoreCase(gOwner);
        }
        if (isOp) {
            return true;
        }
        String owner = safeTrim(d.owner);
        String actor = safeTrim(username);
        return !owner.isEmpty() && !actor.isEmpty() && owner.equalsIgnoreCase(actor);
    }

    private String resolveRole(String sessionId, boolean isOp) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null) {
            if (sq.isGuest(sessionId)) {
                return "GUEST";
            }
            String r = sq.getRole(sessionId);
            if (r != null && !r.trim().isEmpty()) {
                return r.trim();
            }
        }
        return isOp ? "OP" : "OWNER";
    }

    private String resolveGuestOwner(String sessionId) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null) {
            return safeTrim(sq.getGuestOwner(sessionId));
        }
        return "";
    }

    /** Fast non-blocking count for async {@code vehicle.ops.refresh.v1} (never calls {@code syncDrones}). */
    public int countAllVehiclesSnapshot() {
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        return worldBridge.listAllDrones(cfg.maxMobileRadius).size();
    }

    // ---- RPC Handlers ----

    public Map<String, Object> handleFleetList(String sessionId, String username, boolean isOp) {
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        String role = resolveRole(sessionId, isOp);
        String guestOwner = resolveGuestOwner(sessionId);

        // NEVER synchronously invoke anchorSync.syncDrones() inside handleFleetList() (prevents AB-BA deadlock!)
        List<DroneInfo> all = worldBridge.listAllDrones(cfg.maxMobileRadius);
        List<DroneInfo> visible = new ArrayList<DroneInfo>(all.size());
        for (DroneInfo d : all) {
            if (canAccessVehicle(d, username, isOp, role, guestOwner, false)) {
                visible.add(d);
            }
        }
        enrichAnchorIds(visible);

        int airCount = 0;
        int groundCount = 0;
        for (DroneInfo d : visible) {
            if ("ground".equalsIgnoreCase(d.vehicleClass)) groundCount++;
            else airCount++;
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("drones", visible);
        out.put("total", Integer.valueOf(visible.size()));
        out.put("airCount", Integer.valueOf(airCount));
        out.put("groundCount", Integer.valueOf(groundCount));
        out.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
        out.put("settings", settingsStore.toMap());
        return out;
    }

    public Map<String, Object> handleSpawnDrone(String username, boolean isOp, int dim, double x, double y, double z,
        int tier, String name) {
        return handleSpawnDrone(username, isOp, dim, x, y, z, tier, "air", name);
    }

    public Map<String, Object> handleSpawnDrone(String username, boolean isOp, int dim, double x, double y, double z,
        int tier, String vehicleClass, String name) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可通过网页远程投放载具");
        }
        String vClass = "ground".equalsIgnoreCase(vehicleClass) ? "ground" : "air";
        if (!isFinite(x) || !isFinite(y) || !isFinite(z) || y < 1.0D || y > 254.0D) {
            return err("bad_request", "投放坐标必须为有限数且 Y 在 1..254 范围内");
        }
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        List<DroneInfo> existing = worldBridge.listAllDrones(cfg.maxMobileRadius);
        if (existing.size() >= cfg.maxDronesGlobal) {
            return err("quota_exceeded", "全局载具数量已达上限 (" + cfg.maxDronesGlobal + ")");
        }
        int ownCount = 0;
        for (DroneInfo d : existing) {
            if (d.owner != null && d.owner.equalsIgnoreCase(username)) ownCount++;
        }
        if (ownCount >= cfg.maxDronesPerPlayer) {
            return err("quota_exceeded", "个人载具数量已达上限 (" + cfg.maxDronesPerPlayer + ")");
        }

        VehicleWorldBridge.ActionOutcome outcome;
        try {
            outcome = ctx.runOnMainThread(() ->
                worldBridge.spawnDrone(dim, x, y, z, tier >= 2 ? 2 : 1, vClass, username, name, cfg.maxMobileRadius)
            ).get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return err("exec_timeout", "主线程投放载具超时: " + e.getMessage());
        }
        if (!outcome.ok) {
            return err(outcome.code, outcome.message);
        }

        // Immediately sync rts.anchor.v1 lease outside any lock so RTS sees the new vehicle right away
        List<DroneInfo> after = worldBridge.listAllDrones(cfg.maxMobileRadius);
        anchorSync.syncDrones(after, cfg.maxMobileRadius);
        if (outcome.drone != null) {
            outcome.drone.anchorId = anchorSync.getLinkedAnchorId(outcome.drone.droneId);
        }
        if (ctx.logger() != null) {
            ctx.logger().info("[ext.vehicle][AUDIT] spawn user={} class={} tier={} pos=D{}({},{},{}) id={}",
                username, vClass, Integer.valueOf(tier >= 2 ? 2 : 1), Integer.valueOf(dim),
                Double.valueOf(x), Double.valueOf(y), Double.valueOf(z),
                outcome.drone != null ? outcome.drone.droneId : "");
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("message", outcome.message);
        out.put("drone", outcome.drone);
        return out;
    }

    /** Low-latency Web direct manual driving handler for ground rovers (separate rate bucket). */
    public Map<String, Object> handleDirectDrive(String sessionId, String username, boolean isOp,
        String droneId, double throttle, double steer, boolean brake) {
        if (droneId == null || droneId.trim().isEmpty()) {
            return err("bad_request", "缺少 droneId");
        }
        if (!isFinite(throttle) || !isFinite(steer)) {
            return err("bad_request", "throttle 与 steer 必须为有限数");
        }
        if (!checkAndRecordRateLimit(driveRateBuckets, sessionId != null ? sessionId : username, DRIVE_RATE_LIMIT_MAX)) {
            return err("rate_limited", "直控频率超限，请稍候");
        }
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        DroneInfo cur = worldBridge.findDrone(droneId.trim(), cfg.maxMobileRadius);
        if (cur == null) {
            return err("not_found", "未找到指定载具");
        }
        String role = resolveRole(sessionId, isOp);
        String guestOwner = resolveGuestOwner(sessionId);
        if (!canAccessVehicle(cur, username, isOp, role, guestOwner, true)) {
            return err("forbidden", "仅载具所有者 (" + cur.owner + ") 或 OP 可直控驾驶");
        }
        if (!"ground".equalsIgnoreCase(cur.vehicleClass)) {
            return err("ground_only", "仅陆地履带载具支持网页 WASD 方向直控");
        }

        double clT = Math.max(-1.0D, Math.min(1.0D, throttle));
        double clS = Math.max(-1.0D, Math.min(1.0D, steer));
        VehicleWorldBridge.ActionOutcome outcome;
        try {
            outcome = ctx.runOnMainThread(() ->
                worldBridge.commandDirectDrive(droneId.trim(), clT, clS, brake, cfg.maxMobileRadius)
            ).get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            return err("exec_timeout", "直控驾驶执行超时: " + e.getMessage());
        }
        if (!outcome.ok) {
            return err(outcome.code, outcome.message);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("message", outcome.message);
        out.put("drone", outcome.drone);
        return out;
    }

    public Map<String, Object> handleCommand(String sessionId, String username, boolean isOp,
        List<String> droneIds, String action, Double tx, Double ty, Double tz, List<DroneWaypoint> waypoints) {

        if (droneIds == null || droneIds.isEmpty()) {
            return err("bad_request", "请先选择至少 1 台无人机");
        }
        if (droneIds.size() > MAX_BATCH_DRONES) {
            return err("batch_limit_exceeded", "单次编队指令最多控制 " + MAX_BATCH_DRONES + " 台无人机");
        }
        if (action == null || action.trim().isEmpty()) {
            return err("bad_request", "缺少指令 action");
        }
        String act = action.trim().toLowerCase();
        if (!("move".equals(act) || "hover".equals(act) || "rth".equals(act)
            || "patrol_set".equals(act) || "patrol_clear".equals(act) || "recall".equals(act))) {
            return err("unsupported_action", "不支持的载具指令: " + act);
        }
        if (!checkAndRecordRateLimit(sessionId != null ? sessionId : username)) {
            return err("rate_limited", "操作过于频繁，请稍候重试（10 秒内最多 15 次载具指令）");
        }

        String role = resolveRole(sessionId, isOp);
        String guestOwner = resolveGuestOwner(sessionId);
        if ("GUEST".equalsIgnoreCase(role)) {
            return err("forbidden", "访客会话禁止执行载具操控指令");
        }

        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        if ("move".equals(act)) {
            if (tx == null || ty == null || tz == null || !isFinite(tx) || !isFinite(ty) || !isFinite(tz)) {
                return err("bad_request", "move 指令必须提供有限目标坐标 x/y/z");
            }
            if (ty.doubleValue() < 1.0D || ty.doubleValue() > 254.0D) {
                return err("bad_request", "目标高度 Y 必须在 1..254 范围内");
            }
        }
        if ("patrol_set".equals(act)) {
            if (waypoints == null || waypoints.size() < 2) {
                return err("bad_request", "patrol_set 至少需要 2 个巡航航点");
            }
            for (DroneWaypoint wp : waypoints) {
                if (wp == null || !isFinite(wp.x) || !isFinite(wp.y) || !isFinite(wp.z) || wp.y < 1.0D || wp.y > 254.0D) {
                    return err("bad_request", "存在非法巡航航点坐标（Y 必须在 1..254 内）");
                }
            }
        }

        List<Map<String, Object>> results;
        try {
            results = ctx.runOnMainThread(() -> executeBatchOnMain(
                username, isOp, role, guestOwner, droneIds, act, tx, ty, tz, waypoints, cfg
            )).get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return err("exec_timeout", "主线程执行载具指令超时: " + e.getMessage());
        }

        int succeeded = 0;
        int failed = 0;
        for (Map<String, Object> r : results) {
            if (Boolean.TRUE.equals(r.get("ok"))) succeeded++;
            else failed++;
        }

        if ("recall".equals(act)) {
            for (Map<String, Object> r : results) {
                if (Boolean.TRUE.equals(r.get("ok")) && r.get("droneId") != null) {
                    anchorSync.unregisterOne(String.valueOf(r.get("droneId")));
                }
            }
        } else {
            anchorSync.syncDrones(worldBridge.listAllDrones(cfg.maxMobileRadius), cfg.maxMobileRadius);
        }

        if (ctx.logger() != null) {
            ctx.logger().info("[ext.vehicle][AUDIT] user={} op={} action={} total={} ok={} failed={}",
                username, Boolean.valueOf(isOp), act, Integer.valueOf(results.size()),
                Integer.valueOf(succeeded), Integer.valueOf(failed));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("action", act);
        out.put("succeeded", Integer.valueOf(succeeded));
        out.put("failed", Integer.valueOf(failed));
        out.put("results", results);
        return out;
    }

    private List<Map<String, Object>> executeBatchOnMain(String username, boolean isOp, String role, String guestOwner,
        List<String> droneIds, String act, Double tx, Double ty, Double tz, List<DroneWaypoint> waypoints,
        VehicleSettingsStore.Data cfg) {

        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>(droneIds.size());
        int total = droneIds.size();

        for (int i = 0; i < total; i++) {
            String id = droneIds.get(i);
            DroneInfo cur = worldBridge.findDrone(id, cfg.maxMobileRadius);
            if (cur == null) {
                results.add(itemResult(id, false, "not_found", "未找到指定无人机", null));
                continue;
            }
            if (!canAccessVehicle(cur, username, isOp, role, guestOwner, true)) {
                results.add(itemResult(id, false, "forbidden", "仅无人机所有者 (" + cur.owner + ") 或 OP 可操控", null));
                continue;
            }

            VehicleWorldBridge.ActionOutcome outcome;
            if ("move".equals(act)) {
                double[] offset = computeFormationOffset(i, total);
                double fx = tx.doubleValue() + offset[0];
                double fy = ty.doubleValue();
                double fz = tz.doubleValue() + offset[1];
                double dist = Math.sqrt(sq(fx - cur.x) + sq(fy - cur.y) + sq(fz - cur.z));
                if (dist > cfg.maxCommandDistance) {
                    results.add(itemResult(id, false, "distance_exceeded",
                        String.format("目标距离 %.0f 格超过单次最大航程限制 (%d 格)", Double.valueOf(dist), Integer.valueOf(cfg.maxCommandDistance)),
                        null));
                    continue;
                }
                outcome = worldBridge.commandMove(id, fx, fy, fz, cfg.maxMobileRadius);
            } else if ("hover".equals(act)) {
                outcome = worldBridge.commandHover(id, cfg.maxMobileRadius);
            } else if ("rth".equals(act)) {
                outcome = worldBridge.commandReturnHome(id, cfg.maxMobileRadius);
            } else if ("patrol_set".equals(act)) {
                boolean tooFar = false;
                for (DroneWaypoint wp : waypoints) {
                    double d = Math.sqrt(sq(wp.x - cur.x) + sq(wp.y - cur.y) + sq(wp.z - cur.z));
                    if (d > cfg.maxCommandDistance) {
                        tooFar = true;
                        break;
                    }
                }
                if (tooFar) {
                    results.add(itemResult(id, false, "distance_exceeded",
                        "巡航航点距离超出最大航程限制 (" + cfg.maxCommandDistance + " 格)", null));
                    continue;
                }
                outcome = worldBridge.commandSetPatrol(id, waypoints, cfg.maxMobileRadius);
            } else if ("patrol_clear".equals(act)) {
                outcome = worldBridge.commandClearPatrol(id, cfg.maxMobileRadius);
            } else {
                outcome = worldBridge.commandRecall(id);
            }
            results.add(itemResult(id, outcome.ok, outcome.code, outcome.message, outcome.drone));
        }
        return results;
    }

    public Map<String, Object> handleRename(String username, boolean isOp, String droneId, String newName) {
        return handleRename(null, username, isOp, droneId, newName);
    }

    public Map<String, Object> handleRename(String sessionId, String username, boolean isOp, String droneId, String newName) {
        if (droneId == null || droneId.trim().isEmpty() || newName == null || newName.trim().isEmpty()) {
            return err("bad_request", "droneId 与 name 不能为空");
        }
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        DroneInfo cur = worldBridge.findDrone(droneId.trim(), cfg.maxMobileRadius);
        if (cur == null) {
            return err("not_found", "未找到指定无人机");
        }
        String role = resolveRole(sessionId, isOp);
        String guestOwner = resolveGuestOwner(sessionId);
        if (!canAccessVehicle(cur, username, isOp, role, guestOwner, true)) {
            return err("forbidden", "仅无人机所有者或 OP 可改名");
        }

        VehicleWorldBridge.ActionOutcome outcome;
        try {
            outcome = ctx.runOnMainThread(() ->
                worldBridge.renameDrone(droneId.trim(), newName.trim(), cfg.maxMobileRadius)
            ).get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return err("exec_timeout", "重命名超时: " + e.getMessage());
        }
        if (!outcome.ok) {
            return err(outcome.code, outcome.message);
        }
        anchorSync.syncDrones(worldBridge.listAllDrones(cfg.maxMobileRadius), cfg.maxMobileRadius);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("message", outcome.message);
        out.put("drone", outcome.drone);
        return out;
    }

    public Map<String, Object> handleSettingsGet() {
        return settingsStore.toMap();
    }

    public Map<String, Object> handleSettingsSet(boolean isOp, Integer maxPerPlayer, Integer maxGlobal,
        Integer maxMobileR, Integer maxCmdDist, Boolean infiniteEnergy) {
        if (!isOp) {
            throw new SecurityException("仅服务器 OP 可修改 ext.vehicle 全局载具配置");
        }
        VehicleSettingsStore.Data updated = settingsStore.update(maxPerPlayer, maxGlobal, maxMobileR, maxCmdDist, infiniteEnergy);
        worldBridge.setInfiniteEnergy(updated.infiniteEnergy);
        worldBridge.setQuotaLimits(updated.maxDronesPerPlayer, updated.maxDronesGlobal);
        anchorSync.syncDrones(worldBridge.listAllDrones(updated.maxMobileRadius), updated.maxMobileRadius);
        return settingsStore.toMap();
    }

    /**
     * Public host-verified cross-extension contract handler for {@code vehicle.fleet.v1}.
     * <p>
     * Supports strict actor-scoped {@code list}, {@code hover_all}, {@code move}, and {@code rth}
     * accepting {@code actor} (or legacy {@code owner}/{@code username}), {@code op}, {@code role},
     * and {@code guestOwner}.
     */
    public ContractResult handleFleetContract(ContractCallContext callCtx, Object payloadObj) {
        String callerExt = callCtx != null ? callCtx.callerExtId() : null;
        if (callerExt == null || callerExt.trim().isEmpty()) {
            return ContractResult.error("unauthorized", "缺少宿主可信 callerExtId");
        }
        if (!(payloadObj instanceof Map)) {
            return ContractResult.error("bad_request", "请求负载必须为 Map");
        }
        Map<?, ?> p = (Map<?, ?>) payloadObj;
        String action = mapStr(p, "action");
        if (action.isEmpty()) {
            action = "list";
        }
        action = action.toLowerCase();

        String actor = mapStr(p, "actor");
        if (actor.isEmpty()) actor = mapStr(p, "owner");
        if (actor.isEmpty()) actor = mapStr(p, "username");
        boolean isOp = mapBool(p, "op", false);
        String role = mapStr(p, "role");
        if (role.isEmpty()) role = isOp ? "OP" : "OWNER";
        String guestOwner = mapStr(p, "guestOwner");

        VehicleSettingsStore.Data cfg = settingsStore.snapshot();

        if ("list".equals(action)) {
            List<DroneInfo> raw = worldBridge.listAllDrones(cfg.maxMobileRadius);
            List<DroneInfo> visible = new ArrayList<DroneInfo>(raw.size());
            for (DroneInfo d : raw) {
                if (canAccessVehicle(d, actor, isOp, role, guestOwner, false)) {
                    visible.add(d);
                }
            }
            enrichAnchorIds(visible);
            int air = 0;
            int ground = 0;
            for (DroneInfo d : visible) {
                if ("ground".equalsIgnoreCase(d.vehicleClass)) ground++;
                else air++;
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("drones", visible);
            out.put("vehicles", visible);
            out.put("airCount", Integer.valueOf(air));
            out.put("groundCount", Integer.valueOf(ground));
            out.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
            return ContractResult.ok(out);
        }

        if ("hover_all".equals(action)) {
            if ("GUEST".equalsIgnoreCase(role)) {
                return ContractResult.error("forbidden", "访客无权执行载具悬停指令");
            }
            if (!isOp && actor.isEmpty()) {
                return ContractResult.error("forbidden", "缺少操作者身份 actor，拒绝跨玩家悬停指令");
            }
            List<DroneInfo> list = worldBridge.listAllDrones(cfg.maxMobileRadius);
            int count = 0;
            for (DroneInfo d : list) {
                if (!d.loaded) continue;
                if (!canAccessVehicle(d, actor, isOp, role, guestOwner, true)) {
                    continue;
                }
                VehicleWorldBridge.ActionOutcome o = worldBridge.commandHover(d.droneId, cfg.maxMobileRadius);
                if (o.ok) count++;
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("hovered", Integer.valueOf(count));
            return ContractResult.ok(out);
        }

        if ("move".equals(action)) {
            if ("GUEST".equalsIgnoreCase(role)) {
                return ContractResult.error("forbidden", "访客无权调度载具");
            }
            String droneId = resolveContractDroneId(p);
            if (droneId.isEmpty()) {
                return ContractResult.error("bad_request", "move 指令必须提供 droneId");
            }
            Double tx = mapDouble(p, "x");
            Double ty = mapDouble(p, "y");
            Double tz = mapDouble(p, "z");
            if (tx == null || ty == null || tz == null) {
                return ContractResult.error("bad_request", "move 指令必须提供有限坐标 x, y, z");
            }
            if (ty.doubleValue() < 1.0D || ty.doubleValue() > 254.0D) {
                return ContractResult.error("bad_request", "目标高度 Y 必须在 1..254 范围内");
            }
            DroneInfo cur = worldBridge.findDrone(droneId, cfg.maxMobileRadius);
            if (cur == null) {
                return ContractResult.error("not_found", "未找到指定载具: " + droneId);
            }
            if (!canAccessVehicle(cur, actor, isOp, role, guestOwner, true)) {
                return ContractResult.error("forbidden", "仅载具所有者或 OP 可调度该载具");
            }
            double dist = Math.sqrt(
                sq(tx.doubleValue() - cur.x) + sq(ty.doubleValue() - cur.y) + sq(tz.doubleValue() - cur.z));
            if (dist > cfg.maxCommandDistance) {
                return ContractResult.error("distance_exceeded",
                    String.format("目标距离 %.0f 格超过单次最大航程限制 (%d 格)",
                        Double.valueOf(dist), Integer.valueOf(cfg.maxCommandDistance)));
            }
            VehicleWorldBridge.ActionOutcome o = worldBridge.commandMove(
                droneId, tx.doubleValue(), ty.doubleValue(), tz.doubleValue(), cfg.maxMobileRadius);
            if (!o.ok) {
                return ContractResult.error(o.code, o.message);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("action", "move");
            out.put("droneId", droneId);
            out.put("message", o.message);
            out.put("drone", o.drone);
            return ContractResult.ok(out);
        }

        if ("rth".equals(action)) {
            if ("GUEST".equalsIgnoreCase(role)) {
                return ContractResult.error("forbidden", "访客无权指令载具返航");
            }
            String droneId = resolveContractDroneId(p);
            if (droneId.isEmpty()) {
                return ContractResult.error("bad_request", "rth 指令必须提供 droneId");
            }
            DroneInfo cur = worldBridge.findDrone(droneId, cfg.maxMobileRadius);
            if (cur == null) {
                return ContractResult.error("not_found", "未找到指定载具: " + droneId);
            }
            if (!canAccessVehicle(cur, actor, isOp, role, guestOwner, true)) {
                return ContractResult.error("forbidden", "仅载具所有者或 OP 可指令该载具返航");
            }
            VehicleWorldBridge.ActionOutcome o = worldBridge.commandReturnHome(droneId, cfg.maxMobileRadius);
            if (!o.ok) {
                return ContractResult.error(o.code, o.message);
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("action", "rth");
            out.put("droneId", droneId);
            out.put("message", o.message);
            out.put("drone", o.drone);
            return ContractResult.ok(out);
        }

        return ContractResult.error("bad_request", "未知 action: " + action);
    }

    // ---- Helpers ----

    /** Computes clean horizontal formation offsets so multi-drone move targets never overlap. */
    public static double[] computeFormationOffset(int index, int total) {
        if (total <= 1 || index <= 0) {
            return new double[] { 0.0D, 0.0D };
        }
        int ring = (index - 1) / 6 + 1;
        int posInRing = (index - 1) % 6;
        int ringCap = Math.min(6, total - 1 - (ring - 1) * 6);
        double angle = (Math.PI * 2.0D * posInRing) / Math.max(1, ringCap);
        double dist = ring * 2.5D;
        return new double[] { Math.cos(angle) * dist, Math.sin(angle) * dist };
    }

    private void enrichAnchorIds(List<DroneInfo> drones) {
        boolean rtsUp = anchorSync.isRtsAvailable();
        for (DroneInfo d : drones) {
            if (!rtsUp || !d.loaded) {
                d.anchorId = "";
            } else {
                String linked = anchorSync.getLinkedAnchorId(d.droneId);
                d.anchorId = (linked != null && !linked.isEmpty()) ? linked : ("mobile:vehicle:" + d.droneId);
            }
        }
    }

    private boolean checkAndRecordRateLimit(String key) {
        return checkAndRecordRateLimit(rateBuckets, key, RATE_LIMIT_MAX);
    }

    private boolean checkAndRecordRateLimit(ConcurrentHashMap<String, Deque<Long>> buckets, String key, int maxInWindow) {
        String k = key != null ? key : "_anon";
        long now = System.currentTimeMillis();
        if (buckets.size() > 64) {
            pruneBucketMap(buckets, now);
        }
        Deque<Long> q = buckets.computeIfAbsent(k, ignored -> new ArrayDeque<Long>());
        synchronized (q) {
            while (!q.isEmpty() && (now - q.peekFirst().longValue()) > RATE_LIMIT_WINDOW_MS) {
                q.pollFirst();
            }
            if (q.size() >= maxInWindow) {
                return false;
            }
            q.addLast(Long.valueOf(now));
            return true;
        }
    }

    /** Prunes expired and disconnected session rate-limit buckets to prevent unbounded memory growth. */
    public void pruneRateBuckets(long nowMs) {
        pruneBucketMap(rateBuckets, nowMs);
        pruneBucketMap(driveRateBuckets, nowMs);
    }

    private void pruneBucketMap(ConcurrentHashMap<String, Deque<Long>> buckets, long nowMs) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        Iterator<Map.Entry<String, Deque<Long>>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<Long>> entry = it.next();
            String k = entry.getKey();
            Deque<Long> q = entry.getValue();
            boolean empty;
            synchronized (q) {
                while (!q.isEmpty() && (nowMs - q.peekFirst().longValue()) > RATE_LIMIT_WINDOW_MS) {
                    q.pollFirst();
                }
                empty = q.isEmpty();
            }
            boolean disconnected = sq != null && !"_anon".equals(k) && !sq.isSessionConnected(k);
            if (empty || disconnected) {
                it.remove();
            }
        }
    }

    private static String resolveContractDroneId(Map<?, ?> p) {
        String id = mapStr(p, "droneId");
        if (!id.isEmpty()) return id;
        Object listObj = p.get("droneIds");
        if (listObj instanceof Collection) {
            for (Object item : (Collection<?>) listObj) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) return s;
                }
            }
        }
        return "";
    }

    private static String mapStr(Map<?, ?> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static boolean mapBool(Map<?, ?> m, String key, boolean def) {
        Object v = m.get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return def;
    }

    private static Double mapDouble(Map<?, ?> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return isFinite(d) ? Double.valueOf(d) : null;
        }
        if (v instanceof String) {
            try {
                double d = Double.parseDouble(((String) v).trim());
                return isFinite(d) ? Double.valueOf(d) : null;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static Map<String, Object> itemResult(String id, boolean ok, String code, String message, DroneInfo drone) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("droneId", id);
        m.put("ok", Boolean.valueOf(ok));
        m.put("code", code);
        m.put("message", message);
        if (drone != null) m.put("drone", drone);
        return m;
    }

    private static Map<String, Object> err(String code, String message) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("ok", Boolean.FALSE);
        m.put("code", code);
        m.put("message", message);
        return m;
    }

    private static boolean isFinite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double sq(double v) {
        return v * v;
    }
}
