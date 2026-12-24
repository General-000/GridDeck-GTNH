package com.general000.griddeck.ext.gtsr.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.gtsr.bridge.GtsrWorldBridge;
import com.general000.griddeck.ext.gtsr.model.GtsrModels;

/**
 * Pure-Java service layer for {@code ext.gtsr}: orchestrates main-thread world scans,
 * strict multiplayer read/write ownership isolation, safe non-destructive mutations,
 * audit recording, and debounced cluster alert emission.
 */
public final class GtsrTerminalService {

    public static final int MIN_TCDS_FLOW = 1;
    public static final int MAX_TCDS_FLOW = 1_000_000;
    public static final int MAX_NODE_NAME_LEN = 64;
    public static final long ALERT_COOLDOWN_MS = 300_000L;
    public static final String CONTRACT_ALERTS_EMIT = "alerts.emit.v1";

    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;
    private static final long CONTRACT_TIMEOUT_MS = 3_000L;

    private final GridDeckContext ctx;
    private final GtsrWorldBridge bridge;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<String, Long> lastClusterAlertMs = new ConcurrentHashMap<String, Long>();

    public GtsrTerminalService(GridDeckContext ctx, GtsrWorldBridge bridge) {
        this(ctx, bridge, new LongSupplier() {
            @Override
            public long getAsLong() {
                return System.currentTimeMillis();
            }
        });
    }

    public GtsrTerminalService(GridDeckContext ctx, GtsrWorldBridge bridge, LongSupplier clockMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : new LongSupplier() {
            @Override
            public long getAsLong() {
                return System.currentTimeMillis();
            }
        };
    }

    public Map<String, Object> getOverview(String sessionId, String callerUser, boolean op) throws Exception {
        long t0 = System.nanoTime();
        GtsrModels.GtsrOverviewSnapshot rawSnap = ctx.runOnMainThread(() -> bridge.scanAll())
            .get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        if (rawSnap == null) {
            rawSnap = new GtsrModels.GtsrOverviewSnapshot();
        }
        long elapsedNs = System.nanoTime() - t0;
        ctx.recordStageTiming("snapshot", "gtsr.overview", elapsedNs);

        // Emit cluster alerts on live scan (server-level monitoring)
        for (int i = 0; i < rawSnap.clusters.size(); i++) {
            GtsrModels.LogisticsClusterEntry c = rawSnap.clusters.get(i);
            if (c != null && (c.steamShortage || c.lubeShortage || c.boostersFailed > 0)) {
                maybeEmitClusterAlert(c);
            }
        }

        List<GtsrModels.HubArrayEntry> hubs;
        List<GtsrModels.DrillingHubEntry> drills;
        List<GtsrModels.LogisticsClusterEntry> clusters;
        List<GtsrModels.TcdsEntry> tcds;

        if (op) {
            hubs = rawSnap.hubs;
            drills = rawSnap.drills;
            clusters = rawSnap.clusters;
            tcds = rawSnap.tcds;
        } else {
            String effectiveOwner = resolveEffectiveOwner(sessionId, callerUser);
            hubs = new ArrayList<GtsrModels.HubArrayEntry>();
            for (int i = 0; i < rawSnap.hubs.size(); i++) {
                GtsrModels.HubArrayEntry h = rawSnap.hubs.get(i);
                if (h != null && ownerMatches(effectiveOwner, h.owner)) hubs.add(h);
            }
            drills = new ArrayList<GtsrModels.DrillingHubEntry>();
            for (int i = 0; i < rawSnap.drills.size(); i++) {
                GtsrModels.DrillingHubEntry d = rawSnap.drills.get(i);
                if (d != null && ownerMatches(effectiveOwner, d.owner)) drills.add(d);
            }
            clusters = new ArrayList<GtsrModels.LogisticsClusterEntry>();
            for (int i = 0; i < rawSnap.clusters.size(); i++) {
                GtsrModels.LogisticsClusterEntry c = rawSnap.clusters.get(i);
                if (c != null && ownerMatches(effectiveOwner, c.owner)) clusters.add(c);
            }
            tcds = new ArrayList<GtsrModels.TcdsEntry>();
            for (int i = 0; i < rawSnap.tcds.size(); i++) {
                GtsrModels.TcdsEntry t = rawSnap.tcds.get(i);
                if (t != null && ownerMatches(effectiveOwner, t.owner)) tcds.add(t);
            }
        }

        int steamHubs = 0;
        int waterHubs = 0;
        int boundNodes = 0;
        int warnings = 0;

        for (int i = 0; i < hubs.size(); i++) {
            GtsrModels.HubArrayEntry h = hubs.get(i);
            if (h == null) continue;
            if ("water".equalsIgnoreCase(h.kind)) {
                waterHubs++;
            } else {
                steamHubs++;
            }
            if (h.boundNodes != null) {
                boundNodes += h.boundNodes.size();
            }
        }
        for (int i = 0; i < drills.size(); i++) {
            GtsrModels.DrillingHubEntry d = drills.get(i);
            if (d == null) continue;
            if (d.boundNodes != null) {
                boundNodes += d.boundNodes.size();
            }
            if (d.steamInsufficient) {
                warnings++;
            }
        }
        for (int i = 0; i < clusters.size(); i++) {
            GtsrModels.LogisticsClusterEntry c = clusters.get(i);
            if (c == null) continue;
            if (c.steamShortage || c.lubeShortage || c.boostersFailed > 0) {
                warnings++;
            }
        }

        int totalControllers = hubs.size() + drills.size() + clusters.size() + tcds.size();
        ctx.recordCacheCount("gtsr_controllers", totalControllers);

        Map<String, Object> summary = new LinkedHashMap<String, Object>();
        summary.put("total", Integer.valueOf(totalControllers));
        summary.put("hubs", Integer.valueOf(hubs.size()));
        summary.put("steamHubs", Integer.valueOf(steamHubs));
        summary.put("waterHubs", Integer.valueOf(waterHubs));
        summary.put("drills", Integer.valueOf(drills.size()));
        summary.put("clusters", Integer.valueOf(clusters.size()));
        summary.put("tcds", Integer.valueOf(tcds.size()));
        summary.put("totalBoundNodes", Integer.valueOf(boundNodes));
        summary.put("warnings", Integer.valueOf(warnings));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("gtsrAvailable", Boolean.valueOf(rawSnap.gtsrAvailable));
        out.put("version", rawSnap.detectedVersion != null ? rawSnap.detectedVersion : "not_loaded");
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("scannedTileEntities", Integer.valueOf(rawSnap.scannedTileEntities));
        out.put("truncated", Boolean.valueOf(rawSnap.truncated));
        out.put("summary", summary);
        out.put("hubs", hubs);
        out.put("drills", drills);
        out.put("clusters", clusters);
        out.put("tcds", tcds);
        return out;
    }

    public Map<String, Object> performHubAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, String name, Boolean outputMode, Long rate, Long capacity, Boolean auto,
        String user, boolean isOp) throws Exception {
        validateY(hubY, "枢纽控制器");
        validateY(nodeY, "绑定节点");
        String normOp = normalizeOp(op);
        if ("teleport".equals(normOp) || "recycle".equals(normOp)) {
            throw new IllegalArgumentException("出于安全策略，Web 终端禁止执行 " + normOp + " 操作");
        }
        String cleanName = null;
        Long cleanRate = rate;
        Long cleanCap = capacity;
        String detail;

        if ("rename".equals(normOp)) {
            cleanName = sanitizeName(name);
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " name=" + cleanName;
        } else if ("set_mode".equals(normOp)) {
            if (outputMode == null) {
                throw new IllegalArgumentException("set_mode 必须提供 mode 或 out 参数");
            }
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ)
                + " mode=" + (outputMode.booleanValue() ? "output" : "input");
        } else if ("set_rate".equals(normOp)) {
            if (cleanRate == null || cleanRate.longValue() < 0L) {
                throw new IllegalArgumentException("set_rate 必须提供非负整数 rate");
            }
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " rate=" + cleanRate.longValue();
        } else if ("set_capacity".equals(normOp)) {
            if (cleanCap == null || cleanCap.longValue() < 0L) {
                throw new IllegalArgumentException("set_capacity 必须提供非负整数 capacity");
            }
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " capacity=" + cleanCap.longValue();
        } else if ("set_auto".equals(normOp)) {
            if (auto == null) {
                throw new IllegalArgumentException("set_auto 必须提供布尔值 auto");
            }
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " auto=" + auto.booleanValue();
        } else {
            throw new IllegalArgumentException("不支持的枢纽节点操作: " + op);
        }

        final String finalOp = normOp;
        final String finalName = cleanName;
        final Long finalRate = cleanRate;
        final Long finalCap = cleanCap;
        String coord = coordKey(hubDim, hubX, hubY, hubZ);

        GtsrModels.GtsrActionResult res;
        try {
            res = unwrapMain(() -> bridge.performHubAction(
                hubDim, hubX, hubY, hubZ, nodeDim, nodeX, nodeY, nodeZ,
                finalOp, finalName, outputMode, finalRate, finalCap, auto, user, isOp));
        } catch (SecurityException se) {
            ctx.recordAudit("ext", safeActor(user), "gtsr.hub." + finalOp + ".denied", coord, detail + " [denied]");
            throw se;
        }
        if (res == null) {
            res = GtsrModels.GtsrActionResult.error("internal_error", "枢纽操作无返回结果");
        }

        String auditDetail = res.ok ? detail : (detail + " [failed:" + res.code + "]");
        ctx.recordAudit("ext", safeActor(user), "gtsr.hub." + finalOp, coord, auditDetail);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code);
        out.put("message", res.message);
        out.put("op", finalOp);
        out.put("hubCoord", coord);
        out.put("nodeCoord", coordKey(nodeDim, nodeX, nodeY, nodeZ));
        out.put("detail", res.detail.isEmpty() ? detail : res.detail);
        return out;
    }

    public Map<String, Object> performDrillAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, Boolean active, String name, String user, boolean isOp) throws Exception {
        validateY(hubY, "钻井枢纽控制器");
        validateY(nodeY, "钻井节点");
        String normOp = normalizeOp(op);
        if ("recycle".equals(normOp) || "teleport".equals(normOp) || "upgrade".equals(normOp)) {
            throw new IllegalArgumentException("出于安全策略，Web 终端禁止执行 " + normOp + " 操作");
        }
        String cleanName = null;
        String detail;

        if ("toggle".equals(normOp)) {
            if (active == null) {
                throw new IllegalArgumentException("toggle 必须提供布尔值 active 或 enabled");
            }
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " active=" + active.booleanValue();
        } else if ("rename".equals(normOp)) {
            cleanName = sanitizeName(name);
            detail = "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " name=" + cleanName;
        } else {
            throw new IllegalArgumentException("不支持的钻井节点操作: " + op);
        }

        final String finalOp = normOp;
        final String finalName = cleanName;
        String coord = coordKey(hubDim, hubX, hubY, hubZ);

        GtsrModels.GtsrActionResult res;
        try {
            res = unwrapMain(() -> bridge.performDrillAction(
                hubDim, hubX, hubY, hubZ, nodeDim, nodeX, nodeY, nodeZ,
                finalOp, active, finalName, user, isOp));
        } catch (SecurityException se) {
            ctx.recordAudit("ext", safeActor(user), "gtsr.drill." + finalOp + ".denied", coord, detail + " [denied]");
            throw se;
        }
        if (res == null) {
            res = GtsrModels.GtsrActionResult.error("internal_error", "钻井枢纽操作无返回结果");
        }

        String auditDetail = res.ok ? detail : (detail + " [failed:" + res.code + "]");
        ctx.recordAudit("ext", safeActor(user), "gtsr.drill." + finalOp, coord, auditDetail);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code);
        out.put("message", res.message);
        out.put("op", finalOp);
        out.put("hubCoord", coord);
        out.put("nodeCoord", coordKey(nodeDim, nodeX, nodeY, nodeZ));
        out.put("detail", res.detail.isEmpty() ? detail : res.detail);
        return out;
    }

    public Map<String, Object> setTcdsFlow(int dim, int x, int y, int z, int rawFlow, String user, boolean isOp)
        throws Exception {
        validateY(y, "TCDS 控制器");
        final int clampedFlow = clampFlow(rawFlow);
        String coord = coordKey(dim, x, y, z);
        String detail = "flow=" + clampedFlow;

        GtsrModels.GtsrActionResult res;
        try {
            res = unwrapMain(() -> bridge.setTcdsFlow(dim, x, y, z, clampedFlow, user, isOp));
        } catch (SecurityException se) {
            ctx.recordAudit("ext", safeActor(user), "gtsr.tcds.flow.denied", coord, detail + " [denied]");
            throw se;
        }
        if (res == null) {
            res = GtsrModels.GtsrActionResult.error("internal_error", "TCDS 流量设置无返回结果");
        }

        ctx.recordAudit("ext", safeActor(user), "gtsr.tcds.flow", coord,
            res.ok ? detail : (detail + " [failed:" + res.code + "]"));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code);
        out.put("message", res.message);
        out.put("dim", Integer.valueOf(dim));
        out.put("x", Integer.valueOf(x));
        out.put("y", Integer.valueOf(y));
        out.put("z", Integer.valueOf(z));
        out.put("flow", Integer.valueOf(clampedFlow));
        out.put("detail", res.detail.isEmpty() ? detail : res.detail);
        return out;
    }

    public void shutdown() {
        lastClusterAlertMs.clear();
    }

    public static int clampFlow(int rawFlow) {
        if (rawFlow < MIN_TCDS_FLOW) {
            return MIN_TCDS_FLOW;
        }
        if (rawFlow > MAX_TCDS_FLOW) {
            return MAX_TCDS_FLOW;
        }
        return rawFlow;
    }

    private <T> T unwrapMain(java.util.concurrent.Callable<T> task) throws Exception {
        try {
            return ctx.runOnMainThread(task).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof SecurityException) {
                throw (SecurityException) cause;
            }
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause != null ? cause.getMessage() : ee.getMessage(), cause);
        }
    }

    private String resolveEffectiveOwner(String sessionId, String callerUser) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null && sq.isGuest(sessionId)) {
            String guestOwner = sq.getGuestOwner(sessionId);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return callerUser != null ? callerUser.trim() : "";
    }

    private static boolean ownerMatches(String effectiveOwner, String resourceOwner) {
        return effectiveOwner != null && !effectiveOwner.isEmpty()
            && resourceOwner != null && !resourceOwner.trim().isEmpty()
            && effectiveOwner.equalsIgnoreCase(resourceOwner.trim());
    }

    private void maybeEmitClusterAlert(GtsrModels.LogisticsClusterEntry c) {
        ContractRegistry contracts = ctx.contracts();
        if (contracts == null || !contracts.isAvailable(CONTRACT_ALERTS_EMIT)) {
            return;
        }
        String key = coordKey(c.dim, c.x, c.y, c.z);
        long now = clockMs.getAsLong();
        Long prev = lastClusterAlertMs.get(key);
        if (prev != null && (now - prev.longValue()) < ALERT_COOLDOWN_MS) {
            return;
        }
        lastClusterAlertMs.put(key, Long.valueOf(now));

        List<String> reasons = new ArrayList<String>();
        if (c.steamShortage) {
            reasons.add("蒸汽不足");
        }
        if (c.lubeShortage) {
            reasons.add("润滑不足");
        }
        if (c.boostersFailed > 0) {
            reasons.add("增压器故障(" + c.boostersFailed + ")");
        }
        if (c.firstFailingLink != null && !c.firstFailingLink.isEmpty()) {
            reasons.add("首个故障环节:" + c.firstFailingLink);
        }

        String severity = (c.steamShortage && c.lubeShortage) ? "critical" : "warning";
        String clusterName = (c.name != null && !c.name.isEmpty()) ? c.name : "蒸汽矿物物流集群";
        StringBuilder msg = new StringBuilder();
        msg.append(clusterName).append(" @ ").append(key).append(": ");
        for (int i = 0; i < reasons.size(); i++) {
            if (i > 0) msg.append(" / ");
            msg.append(reasons.get(i));
        }

        Map<String, Object> alertPayload = new LinkedHashMap<String, Object>();
        alertPayload.put("severity", severity);
        alertPayload.put("title", "GTSR 矿物物流集群异常");
        alertPayload.put("message", msg.toString());
        alertPayload.put("source", "ext.gtsr");
        alertPayload.put("metric", "gtsr_cluster_shortage");
        alertPayload.put("value", Double.valueOf(reasons.size()));
        alertPayload.put("threshold", Double.valueOf(0.0D));
        alertPayload.put("ruleId", "gtsr_cluster_" + c.dim + "_" + c.x + "_" + c.y + "_" + c.z);
        alertPayload.put("ruleName", "GTSR 矿物物流集群缺料/故障告警");

        try {
            contracts.call(CONTRACT_ALERTS_EMIT, alertPayload, CONTRACT_TIMEOUT_MS);
        } catch (Throwable ignored) {}
    }

    private static void validateY(int y, String label) {
        if (y < 0 || y > 255) {
            throw new IllegalArgumentException(label + " Y 坐标必须在 0..255 范围内");
        }
    }

    private static String normalizeOp(String op) {
        if (op == null || op.trim().isEmpty()) {
            throw new IllegalArgumentException("必须提供操作类型 op");
        }
        return op.trim().toLowerCase(Locale.ROOT);
    }

    private static String sanitizeName(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String trimmed = raw.trim();
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_NODE_NAME_LEN; i++) {
            char ch = trimmed.charAt(i);
            if (ch >= 0x20 && ch != 0x7F) {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
    }

    private static String safeActor(String user) {
        return (user != null && !user.trim().isEmpty()) ? user.trim() : "unknown";
    }

    private static String coordKey(int dim, int x, int y, int z) {
        return "D" + dim + "(" + x + "," + y + "," + z + ")";
    }
}
