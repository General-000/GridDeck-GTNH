package com.general000.griddeck.ext.vehicle.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.vehicle.bridge.VehicleWorldBridge;
import com.general000.griddeck.ext.vehicle.model.DroneInfo;
import com.general000.griddeck.ext.vehicle.model.DroneWaypoint;

/**
 * Pure-Java fleet governance, command validation, rate-limiting, audit logging,
 * zero-subscriber-hibernating telemetry broadcaster, and {@code vehicle.fleet.v1} contract provider.
 */
public final class VehicleFleetCoordinator {

    public static final String TOPIC_FLEET_LIVE = "fleet:live";
    public static final int MAX_BATCH_DRONES = 16;
    private static final int RATE_LIMIT_WINDOW_MS = 10_000;
    private static final int RATE_LIMIT_MAX = 15;
    private static final int DRIVE_RATE_LIMIT_MAX = 40;

    private final GridDeckContext ctx;
    private final VehicleWorldBridge worldBridge;
    private final VehicleSettingsStore settingsStore;
    private final VehicleRtsAnchorSync anchorSync;
    private final ConcurrentHashMap<String, Deque<Long>> rateBuckets = new ConcurrentHashMap<String, Deque<Long>>();
    private final ConcurrentHashMap<String, Deque<Long>> driveRateBuckets = new ConcurrentHashMap<String, Deque<Long>>();

    private ScheduledExecutorService scheduler;
    private volatile long lastTelemetryPushMs = 0L;
    private volatile long lastAnchorSyncMs = 0L;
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
        worldBridge.setInfiniteEnergy(settingsStore.snapshot().infiniteEnergy);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "GridDeck-Vehicle-Ticker");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleAtFixedRate(this::tickLoop, 300L, 200L, TimeUnit.MILLISECONDS);
    }

    public synchronized void onServerStopping() {
        started = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        anchorSync.unregisterAll();
        worldBridge.onServerStopping();
    }

    public synchronized void shutdown() {
        started = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        anchorSync.unregisterAll();
        rateBuckets.clear();
        driveRateBuckets.clear();
    }

    private void tickLoop() {
        if (!started) return;
        try {
            long now = System.currentTimeMillis();
            VehicleSettingsStore.Data cfg = settingsStore.snapshot();

            // 1. Sync rts.anchor.v1 leases at ~1 Hz whenever RTS is available
            boolean needAnchorSync = (now - lastAnchorSyncMs) >= 1_000L;
            Collection<String> subs = ctx.sessions() != null
                ? ctx.sessions().getSubscribers(TOPIC_FLEET_LIVE)
                : java.util.Collections.<String>emptyList();

            // Zero-subscriber hibernation: skip telemetry entirely when no WS client subscribes
            boolean needTelemetry = false;
            if (!subs.isEmpty()) {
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
            if (needTelemetry) {
                lastTelemetryPushMs = now;
                enrichAnchorIds(drones);
                Map<String, Object> msg = new LinkedHashMap<String, Object>();
                msg.put("drones", drones);
                msg.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
                msg.put("serverTimeMs", Long.valueOf(now));
                ctx.publishText(TOPIC_FLEET_LIVE, "fleet.telemetry", msg);
            }
        } catch (Throwable t) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.vehicle] tickLoop error: {}", t.getMessage());
            }
        }
    }

    // ---- RPC Handlers ----

    public Map<String, Object> handleFleetList() {
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        List<DroneInfo> drones = worldBridge.listAllDrones(cfg.maxMobileRadius);
        anchorSync.syncDrones(drones, cfg.maxMobileRadius);
        enrichAnchorIds(drones);

        int airCount = 0;
        int groundCount = 0;
        for (DroneInfo d : drones) {
            if ("ground".equalsIgnoreCase(d.vehicleClass)) groundCount++;
            else airCount++;
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("drones", drones);
        out.put("total", Integer.valueOf(drones.size()));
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

        // Immediately sync rts.anchor.v1 lease so RTS sees the new vehicle right away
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
        boolean ownerMatch = cur.owner != null && !cur.owner.isEmpty() && cur.owner.equalsIgnoreCase(username);
        if (!isOp && !ownerMatch) {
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
                username, isOp, droneIds, act, tx, ty, tz, waypoints, cfg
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
            for (String id : droneIds) {
                anchorSync.unregisterOne(id);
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

    private List<Map<String, Object>> executeBatchOnMain(String username, boolean isOp, List<String> droneIds,
        String act, Double tx, Double ty, Double tz, List<DroneWaypoint> waypoints, VehicleSettingsStore.Data cfg) {

        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>(droneIds.size());
        int total = droneIds.size();

        for (int i = 0; i < total; i++) {
            String id = droneIds.get(i);
            DroneInfo cur = worldBridge.findDrone(id, cfg.maxMobileRadius);
            if (cur == null) {
                results.add(itemResult(id, false, "not_found", "未找到指定无人机", null));
                continue;
            }
            boolean ownerMatch = cur.owner != null && !cur.owner.isEmpty() && cur.owner.equalsIgnoreCase(username);
            if (!isOp && !ownerMatch) {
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
        if (droneId == null || droneId.trim().isEmpty() || newName == null || newName.trim().isEmpty()) {
            return err("bad_request", "droneId 与 name 不能为空");
        }
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();
        DroneInfo cur = worldBridge.findDrone(droneId.trim(), cfg.maxMobileRadius);
        if (cur == null) {
            return err("not_found", "未找到指定无人机");
        }
        boolean ownerMatch = cur.owner != null && cur.owner.equalsIgnoreCase(username);
        if (!isOp && !ownerMatch) {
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
        anchorSync.syncDrones(worldBridge.listAllDrones(updated.maxMobileRadius), updated.maxMobileRadius);
        return settingsStore.toMap();
    }

    /** Public host-verified cross-extension contract handler for {@code vehicle.fleet.v1}. */
    public ContractResult handleFleetContract(ContractCallContext callCtx, Object payloadObj) {
        String callerExt = callCtx != null ? callCtx.callerExtId() : null;
        if (callerExt == null || callerExt.trim().isEmpty()) {
            return ContractResult.error("unauthorized", "缺少宿主可信 callerExtId");
        }
        if (!(payloadObj instanceof Map)) {
            return ContractResult.error("bad_request", "请求负载必须为 Map");
        }
        Map<?, ?> p = (Map<?, ?>) payloadObj;
        String action = p.get("action") != null ? String.valueOf(p.get("action")).trim() : "list";
        VehicleSettingsStore.Data cfg = settingsStore.snapshot();

        if ("list".equals(action)) {
            List<DroneInfo> list = worldBridge.listAllDrones(cfg.maxMobileRadius);
            enrichAnchorIds(list);
            int air = 0;
            int ground = 0;
            for (DroneInfo d : list) {
                if ("ground".equalsIgnoreCase(d.vehicleClass)) ground++;
                else air++;
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("drones", list);
            out.put("airCount", Integer.valueOf(air));
            out.put("groundCount", Integer.valueOf(ground));
            out.put("rtsAvailable", Boolean.valueOf(anchorSync.isRtsAvailable()));
            return ContractResult.ok(out);
        }
        if ("hover_all".equals(action)) {
            List<DroneInfo> list = worldBridge.listAllDrones(cfg.maxMobileRadius);
            int count = 0;
            for (DroneInfo d : list) {
                if (d.loaded) {
                    VehicleWorldBridge.ActionOutcome o = worldBridge.commandHover(d.droneId, cfg.maxMobileRadius);
                    if (o.ok) count++;
                }
            }
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("callerExt", callerExt);
            out.put("hovered", Integer.valueOf(count));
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
