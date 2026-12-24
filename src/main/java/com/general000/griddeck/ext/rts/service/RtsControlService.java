package com.general000.griddeck.ext.rts.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsControlResult;

/**
 * Pure-Java batch GT5U factory scheduling &amp; tool-module governance service (RTS-2).
 * <p>
 * Enforces:
 * <ul>
 *   <li>Node plug-in module card gating ({@code mallet} / {@code tool}) unless OP disables {@code requireNodeToolModules}.</li>
 *   <li>Strict per-target horizontal cylinder containment ({@code dx^2 + dz^2 <= r^2}) with business error responses (zero breaker faults).</li>
 *   <li>Per-batch target cap ({@code maxBatchControlCount}, default 64) and per-session sliding-window rate limit (10 reqs / 10s).</li>
 *   <li>Policy gate for {@code fix_maintenance} ({@code allowRemoteMaintenanceFix}, default false).</li>
 *   <li>Structured audit logging for every control batch.</li>
 * </ul>
 */
public final class RtsControlService {

    public static final String MOD_MALLET = "mallet";
    public static final String MOD_TOOL = "tool";

    private static final int MAX_REQS_PER_WINDOW = 10;
    private static final long RATE_WINDOW_NANOS = 10_000_000_000L;

    public static final class TargetCoord {
        public final int x;
        public final int y;
        public final int z;

        public TargetCoord(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private final GridDeckContext ctx;
    private final RtsWorldBridge worldBridge;
    private final RtsSettingsStore settingsStore;
    private final RtsAnchorRegistry anchorRegistry;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<String, Deque<Long>> rateWindows = new ConcurrentHashMap<String, Deque<Long>>();

    public RtsControlService(GridDeckContext ctx, RtsWorldBridge worldBridge,
        RtsSettingsStore settingsStore, RtsAnchorRegistry anchorRegistry) {
        this(ctx, worldBridge, settingsStore, anchorRegistry, System::nanoTime);
    }

    public RtsControlService(GridDeckContext ctx, RtsWorldBridge worldBridge,
        RtsSettingsStore settingsStore, RtsAnchorRegistry anchorRegistry, LongSupplier nanoClock) {
        this.ctx = ctx;
        this.worldBridge = worldBridge;
        this.settingsStore = settingsStore;
        this.anchorRegistry = anchorRegistry;
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
    }

    public static String requiredModuleForAction(String action) {
        if ("enable".equals(action) || "disable".equals(action) || "toggle".equals(action)) {
            return MOD_MALLET;
        }
        if ("muffle_on".equals(action) || "muffle_off".equals(action)
            || "batch_on".equals(action) || "batch_off".equals(action)
            || "next_mode".equals(action) || "check_structure".equals(action)
            || "fix_maintenance".equals(action)) {
            return MOD_TOOL;
        }
        return null;
    }

    public Map<String, Object> executeBatch(String sessionId, String username, boolean isOp,
        String anchorId, String action, List<TargetCoord> targets) {

        if (anchorId == null || anchorId.trim().isEmpty()) {
            return errorEnvelope("bad_request", "缺少 anchorId");
        }
        String reqMod = requiredModuleForAction(action);
        if (reqMod == null) {
            return errorEnvelope("bad_action", "不支持的控制动作: " + action);
        }
        if (targets == null || targets.isEmpty()) {
            return errorEnvelope("bad_request", "未选择任何目标机器");
        }

        RtsSettingsStore.Data cfg = settingsStore.snapshot();
        if (targets.size() > cfg.maxBatchControlCount) {
            return errorEnvelope("batch_limit_exceeded",
                "单次批量控制数量超过上限 (" + targets.size() + " > " + cfg.maxBatchControlCount + ")");
        }

        if (!checkAndRecordRateLimit(sessionId)) {
            return errorEnvelope("rate_limited", "操作过于频繁，请稍候重试（10 秒内最多 10 次批量控制）");
        }

        RtsAnchorInfo anchor = anchorRegistry.findAnchor(anchorId.trim());
        if (anchor == null) {
            return errorEnvelope("not_found", "未找到指定 RTS 节点或锚点");
        }

        // Permanent strict multiplayer isolation: non-OP OWNER may only control their own anchors; GUEST never writes
        String role = RtsAnchorRegistry.resolveRole(ctx, sessionId, isOp);
        String guestOwner = RtsAnchorRegistry.resolveGuestOwner(ctx, sessionId);
        if (!RtsAnchorRegistry.canAccessAnchor(anchor, username, isOp, role, guestOwner, true)) {
            return errorEnvelope("forbidden", "无权控制该 RTS 节点（仅节点所有者或 OP 可执行批量控制）");
        }

        // Enforce node plug-in module card gating unless OP disabled requireNodeToolModules
        if (cfg.requireNodeToolModules) {
            boolean hasMod = anchor.modules != null && anchor.modules.contains(reqMod);
            if (!hasMod) {
                String cardLabel = MOD_MALLET.equals(reqMod) ? "RTS 软锤控制模块卡" : "RTS 维护与调校模块卡";
                return errorEnvelope("missing_module",
                    "当前节点未安装「" + cardLabel + "」（请在游戏中手持模块卡右键节点安装，或由 OP 关闭模块门禁）");
            }
        }

        if ("fix_maintenance".equals(action) && !cfg.allowRemoteMaintenanceFix) {
            return errorEnvelope("forbidden_by_policy",
                "服主未开启远程免耗修机策略（可在 OP 配额设置中启用 allowRemoteMaintenanceFix）");
        }

        // Compute session effective radius strictly matching viewing bounds
        Integer tierR = ctx.tiers().getEffectiveValue(sessionId, "maxVisibleRadius", Integer.class);
        int sessionMaxR = tierR != null ? tierR.intValue() : 32;
        int effRadius = Math.max(1, Math.min(anchor.radius, Math.min(sessionMaxR, cfg.maxRadius)));

        final RtsAnchorInfo finalAnchor = anchor;
        final int finalEffR = effRadius;
        final boolean allowFix = cfg.allowRemoteMaintenanceFix;

        List<RtsControlResult> results;
        try {
            results = ctx.runOnMainThread(() -> {
                List<RtsControlResult> list = new ArrayList<RtsControlResult>(targets.size());
                for (TargetCoord t : targets) {
                    if (!RtsGeometry.isBlockInsideCylinder(
                        finalAnchor.dim, finalAnchor.x, finalAnchor.z, finalEffR,
                        finalAnchor.dim, t.x, t.y, t.z)) {
                        list.add(RtsControlResult.error(t.x, t.y, t.z, "out_of_bounds",
                            "目标坐标超出当前 RTS 节点视野范围 (r=" + finalEffR + ")"));
                        continue;
                    }
                    list.add(worldBridge.executeMachineAction(
                        finalAnchor.dim, t.x, t.y, t.z, action, username, isOp, allowFix));
                }
                return list;
            }).get(4, TimeUnit.SECONDS);
        } catch (Exception e) {
            return errorEnvelope("exec_timeout", "主线程批量控制超时或中断: " + e.getMessage());
        }

        int succeeded = 0;
        int failed = 0;
        for (RtsControlResult r : results) {
            if (r.ok) succeeded++;
            else failed++;
        }

        if (ctx.logger() != null) {
            ctx.logger().info("[ext.rts][AUDIT] user={} op={} anchor={} action={} total={} ok={} failed={}",
                username, Boolean.valueOf(isOp), anchor.anchorId, action,
                Integer.valueOf(results.size()), Integer.valueOf(succeeded), Integer.valueOf(failed));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("action", action);
        out.put("succeeded", Integer.valueOf(succeeded));
        out.put("failed", Integer.valueOf(failed));
        out.put("results", results);
        return out;
    }

    private boolean checkAndRecordRateLimit(String sessionId) {
        String key = sessionId != null ? sessionId : "_anon";
        long now = nanoClock.getAsLong();
        if (rateWindows.size() > 64) {
            pruneDisconnectedSessions(now);
        }
        Deque<Long> q = rateWindows.computeIfAbsent(key, k -> new ArrayDeque<Long>());
        synchronized (q) {
            while (!q.isEmpty() && (now - q.peekFirst().longValue()) >= RATE_WINDOW_NANOS) {
                q.pollFirst();
            }
            if (q.size() >= MAX_REQS_PER_WINDOW) {
                return false;
            }
            q.addLast(Long.valueOf(now));
            return true;
        }
    }

    /** Removes rate-limit windows belonging to disconnected sessions or expired windows. */
    public void pruneDisconnectedSessions() {
        pruneDisconnectedSessions(nanoClock.getAsLong());
    }

    private void pruneDisconnectedSessions(long now) {
        Iterator<Map.Entry<String, Deque<Long>>> it = rateWindows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<Long>> entry = it.next();
            String sid = entry.getKey();
            Deque<Long> q = entry.getValue();
            boolean disconnected = ctx != null && ctx.sessions() != null
                && !"_anon".equals(sid) && !ctx.sessions().isSessionConnected(sid);
            boolean empty;
            synchronized (q) {
                while (!q.isEmpty() && (now - q.peekFirst().longValue()) >= RATE_WINDOW_NANOS) {
                    q.pollFirst();
                }
                empty = q.isEmpty();
            }
            if (disconnected || empty) {
                it.remove();
            }
        }
    }

    private static Map<String, Object> errorEnvelope(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("code", code);
        out.put("message", message);
        return out;
    }
}
