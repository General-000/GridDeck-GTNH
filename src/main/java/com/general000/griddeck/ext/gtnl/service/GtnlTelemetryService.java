package com.general000.griddeck.ext.gtnl.service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.ext.gtnl.bridge.GtnlBridge;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.EnergyMonitorSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.PauseActionResult;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamHistoryPoint;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.SteamTeamBalance;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.StellarSnapshot;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeFrequencyRow;
import com.general000.griddeck.ext.gtnl.model.GtnlModels.WirelessMeSnapshot;

/**
 * Pure-Java telemetry, rolling-rate calculation, alert emission, and control service for {@code ext.gtnl}.
 * <p>
 * Maintains per-team 60-sample rolling history rings for GTNL global wireless steam to compute live L/s rates,
 * and debounces {@code alerts.emit.v1} warnings when Wireless ME clusters report missing nodes.
 */
public final class GtnlTelemetryService {

    public static final int STEAM_HISTORY_CAPACITY = 60;
    public static final long MISSING_ALERT_COOLDOWN_MS = 300_000L;
    private static final long MAX_RATE_WINDOW_MS = 600_000L;
    private static final long IDLE_POLL_GAP_MS = 3_500L;
    private static final String TOTAL_STEAM_KEY = "__total__";
    private static final String CONTRACT_ALERTS_EMIT = "alerts.emit.v1";

    private static final class SteamSampleState {
        final BigInteger lastSteam;
        final long lastTsMs;
        final double lastRatePerSec;
        final BigInteger lastRatePerSecBi;
        final ArrayDeque<SteamHistoryPoint> ring = new ArrayDeque<SteamHistoryPoint>(STEAM_HISTORY_CAPACITY);

        SteamSampleState(BigInteger lastSteam, long lastTsMs, double lastRatePerSec, BigInteger lastRatePerSecBi) {
            this.lastSteam = lastSteam;
            this.lastTsMs = lastTsMs;
            this.lastRatePerSec = lastRatePerSec;
            this.lastRatePerSecBi = lastRatePerSecBi;
        }
    }

    private final GridDeckContext ctx;
    private final GtnlBridge bridge;
    private final LongSupplier clockMs;

    private final ConcurrentHashMap<String, SteamSampleState> steamHistory = new ConcurrentHashMap<String, SteamSampleState>();
    private volatile long lastSteamSampleAtMs = 0L;
    private volatile long lastMissingAlertAtMs = 0L;

    public GtnlTelemetryService(GridDeckContext ctx, GtnlBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis);
    }

    public GtnlTelemetryService(GridDeckContext ctx, GtnlBridge bridge, LongSupplier clockMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    /**
     * Lightweight background sampler invoked on a 5-second cadence so steam trend history
     * stays warm and missing Wireless ME cluster alerts are raised proactively.
     */
    public void pollBackgroundIfIdle() {
        long now = clockMs.getAsLong();
        if (lastSteamSampleAtMs > 0L && (now - lastSteamSampleAtMs) < IDLE_POLL_GAP_MS) {
            return;
        }
        try {
            if (bridge.isSteamAvailable()) {
                sampleSteam(null);
            }
            if (bridge.isWirelessMeAvailable()) {
                WirelessMeSnapshot wme = runMain(() -> bridge.readWirelessMe());
                if (wme != null && wme.totalMissing > 0) {
                    maybeEmitMissingClusterAlert(wme, clockMs.getAsLong());
                }
            }
        } catch (Throwable t) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.gtnl] Background poll skipped: {}", t.getMessage());
            }
        }
    }

    /** Builds the unified {@code ext.gtnl.overview} snapshot for Power / Dashboard widgets. */
    public Map<String, Object> getOverview(String requestedOwner, String callerUser) throws Exception {
        long t0 = System.nanoTime();
        String effectiveOwner = resolveOwnerArg(requestedOwner, callerUser);

        SteamSnapshot steam = sampleSteam(effectiveOwner);
        WirelessMeSnapshot wirelessMe = runMain(() -> bridge.readWirelessMe());
        if (wirelessMe == null) {
            wirelessMe = new WirelessMeSnapshot();
        }
        EnergyMonitorSnapshot energy = runMain(() -> bridge.readEnergyMonitor(effectiveOwner));
        if (energy == null) {
            energy = new EnergyMonitorSnapshot();
        }
        StellarSnapshot stellar = runMain(() -> bridge.readStellar(effectiveOwner));
        if (stellar == null) {
            stellar = new StellarSnapshot();
        }

        long nowMs = clockMs.getAsLong();
        if (wirelessMe.totalMissing > 0) {
            maybeEmitMissingClusterAlert(wirelessMe, nowMs);
        }

        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.overview", System.nanoTime() - t0);
            ctx.recordCacheCount("wireless_me_freqs", wirelessMe.frequencies.size());
        }

        String primaryKey = notBlank(steam.primaryTeamId) ? steam.primaryTeamId : TOTAL_STEAM_KEY;
        List<SteamHistoryPoint> primaryHistory = snapshotHistory(primaryKey, STEAM_HISTORY_CAPACITY);
        double primaryRate = getLatestRate(primaryKey);
        String primaryRateStr = getLatestRateStr(primaryKey);
        double totalRate = getLatestRate(TOTAL_STEAM_KEY);
        String totalRateStr = getLatestRateStr(TOTAL_STEAM_KEY);

        Map<String, Object> subsystems = new LinkedHashMap<String, Object>();
        subsystems.put("steam", Boolean.valueOf(bridge.isSteamAvailable()));
        subsystems.put("wirelessMe", Boolean.valueOf(bridge.isWirelessMeAvailable()));
        subsystems.put("energyMonitor", Boolean.valueOf(bridge.isEnergyMonitorAvailable()));
        subsystems.put("stellar", Boolean.valueOf(bridge.isStellarAvailable()));

        Map<String, Object> steamMap = new LinkedHashMap<String, Object>();
        steamMap.put("available", Boolean.valueOf(steam.available));
        steamMap.put("teamId", steam.primaryTeamId);
        steamMap.put("teamName", steam.primaryTeamName);
        steamMap.put("balance", steam.primarySteam);
        steamMap.put("totalSteam", steam.totalSteam);
        steamMap.put("ratePerSec", Double.valueOf(primaryRate));
        steamMap.put("ratePerSecStr", primaryRateStr);
        steamMap.put("totalRatePerSec", Double.valueOf(totalRate));
        steamMap.put("totalRatePerSecStr", totalRateStr);
        steamMap.put("teamCount", Integer.valueOf(steam.teams.size()));
        steamMap.put("teams", steam.teams);
        steamMap.put("history", primaryHistory);

        Map<String, Object> wmeMap = new LinkedHashMap<String, Object>();
        wmeMap.put("available", Boolean.valueOf(wirelessMe.available));
        wmeMap.put("entranceLimit", Integer.valueOf(wirelessMe.entranceLimit));
        wmeMap.put("totalEntrances", Integer.valueOf(wirelessMe.totalEntrances));
        wmeMap.put("totalFrequencies", Integer.valueOf(wirelessMe.totalFrequencies));
        wmeMap.put("totalOnline", Integer.valueOf(wirelessMe.totalOnline));
        wmeMap.put("totalMissing", Integer.valueOf(wirelessMe.totalMissing));
        wmeMap.put("pausedCount", Integer.valueOf(wirelessMe.pausedCount));

        Map<String, Object> energyMap = new LinkedHashMap<String, Object>();
        energyMap.put("available", Boolean.valueOf(energy.available));
        energyMap.put("owner", energy.owner);
        energyMap.put("ownerUuid", energy.ownerUuid);
        energyMap.put("wiredStored", energy.wiredStored);
        energyMap.put("wiredCapacity", energy.wiredCapacity);
        energyMap.put("wirelessStored", energy.wirelessStored);
        energyMap.put("totalWirelessEut", Long.valueOf(energy.totalWirelessEut));
        energyMap.put("totalWirelessEutStr", energy.totalWirelessEutStr);
        energyMap.put("totalWiredEut", Long.valueOf(energy.totalWiredEut));
        energyMap.put("totalWiredEutStr", energy.totalWiredEutStr);
        energyMap.put("rowCount", Integer.valueOf(energy.rows.size()));
        energyMap.put("rows", energy.rows);

        Map<String, Object> stellarMap = buildStellarMap(stellar);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("timestamp", Long.valueOf(nowMs));
        out.put("available", Boolean.valueOf(bridge.isAnyAvailable()));
        out.put("version", bridge.getDetectedVersion());
        out.put("subsystems", subsystems);
        out.put("steam", steamMap);
        out.put("wirelessMe", wmeMap);
        out.put("energyMonitor", energyMap);
        out.put("stellar", stellarMap);
        return out;
    }

    /** Builds {@code ext.gtnl.steam} response with all team balances and 60-sample trend history. */
    public Map<String, Object> getSteam(String requestedOwner, String callerUser, String teamId, int limit)
        throws Exception {
        long t0 = System.nanoTime();
        String effectiveOwner = resolveOwnerArg(requestedOwner, callerUser);
        SteamSnapshot snap = sampleSteam(effectiveOwner);
        int clamped = Math.max(1, Math.min(STEAM_HISTORY_CAPACITY, limit > 0 ? limit : STEAM_HISTORY_CAPACITY));

        String historyKey = notBlank(teamId)
            ? teamId.trim()
            : (notBlank(snap.primaryTeamId) ? snap.primaryTeamId : TOTAL_STEAM_KEY);

        Map<String, List<SteamHistoryPoint>> allHistories = new LinkedHashMap<String, List<SteamHistoryPoint>>();
        for (int i = 0; i < snap.teams.size(); i++) {
            SteamTeamBalance t = snap.teams.get(i);
            allHistories.put(t.teamId, snapshotHistory(t.teamId, clamped));
        }
        allHistories.put(TOTAL_STEAM_KEY, snapshotHistory(TOTAL_STEAM_KEY, clamped));

        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.steam", System.nanoTime() - t0);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(snap.available));
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("capacity", Integer.valueOf(STEAM_HISTORY_CAPACITY));
        out.put("totalSteam", snap.totalSteam);
        out.put("totalRatePerSec", Double.valueOf(getLatestRate(TOTAL_STEAM_KEY)));
        out.put("totalRatePerSecStr", getLatestRateStr(TOTAL_STEAM_KEY));
        out.put("primaryTeamId", snap.primaryTeamId);
        out.put("primaryTeamName", snap.primaryTeamName);
        out.put("primarySteam", snap.primarySteam);
        out.put("primaryRatePerSec", Double.valueOf(getLatestRate(historyKey)));
        out.put("primaryRatePerSecStr", getLatestRateStr(historyKey));
        out.put("teams", snap.teams);
        out.put("history", snapshotHistory(historyKey, clamped));
        out.put("teamHistories", allHistories);
        return out;
    }

    /** Builds {@code ext.gtnl.wireless_me} response with all frequency and cluster health rows. */
    public Map<String, Object> getWirelessMe() throws Exception {
        long t0 = System.nanoTime();
        WirelessMeSnapshot snap = runMain(() -> bridge.readWirelessMe());
        if (snap == null) {
            snap = new WirelessMeSnapshot();
        }
        long nowMs = clockMs.getAsLong();
        if (snap.totalMissing > 0) {
            maybeEmitMissingClusterAlert(snap, nowMs);
        }
        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.wireless_me", System.nanoTime() - t0);
            ctx.recordCacheCount("wireless_me_freqs", snap.frequencies.size());
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(snap.available));
        out.put("timestamp", Long.valueOf(nowMs));
        out.put("entranceLimit", Integer.valueOf(snap.entranceLimit));
        out.put("totalEntrances", Integer.valueOf(snap.totalEntrances));
        out.put("totalFrequencies", Integer.valueOf(snap.totalFrequencies));
        out.put("totalOnline", Integer.valueOf(snap.totalOnline));
        out.put("totalMissing", Integer.valueOf(snap.totalMissing));
        out.put("pausedCount", Integer.valueOf(snap.pausedCount));
        out.put("frequencies", snap.frequencies);
        return out;
    }

    /** Handles {@code ext.gtnl.wireless_me.pause} (non-guest only, audited). */
    public Map<String, Object> setWirelessMePaused(String frequency, boolean paused, String username, boolean op)
        throws Exception {
        if (!op && isGuestActor(username)) {
            throw new SecurityException("访客只读账号不允许暂停或恢复无线 ME 集群");
        }
        if (!notBlank(frequency)) {
            throw new IllegalArgumentException("wireless_me.pause 必须提供 frequency 参数");
        }
        final String freq = frequency.trim();
        PauseActionResult res = runMain(() -> bridge.setWirelessMePaused(freq, paused));
        if (res == null) {
            res = PauseActionResult.error("internal_error", freq, paused, "无线 ME 暂停操作无返回结果");
        }

        if (res.ok && ctx != null) {
            ctx.recordAudit("ext", username, "gtnl.wireless_me.pause", freq, "paused=" + paused);
        }
        if (ctx != null && ctx.logger() != null) {
            ctx.logger().info("[ext.gtnl] wireless_me.pause actor={} op={} freq={} paused={} ok={} code={}",
                username, Boolean.valueOf(op), freq, Boolean.valueOf(paused),
                Boolean.valueOf(res.ok), res.code);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(res.ok));
        out.put("code", res.code);
        out.put("message", res.message);
        out.put("frequency", res.frequency);
        out.put("paused", Boolean.valueOf(res.paused));
        return out;
    }

    /** Builds {@code ext.gtnl.stellar} response with the 5-branch Stellar Iris upgrade tree. */
    public Map<String, Object> getStellar(String requestedOwner, String callerUser) throws Exception {
        long t0 = System.nanoTime();
        String effectiveOwner = resolveOwnerArg(requestedOwner, callerUser);
        StellarSnapshot snap = runMain(() -> bridge.readStellar(effectiveOwner));
        if (snap == null) {
            snap = new StellarSnapshot();
        }
        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.stellar", System.nanoTime() - t0);
        }
        Map<String, Object> out = buildStellarMap(snap);
        out.put("ok", Boolean.TRUE);
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        return out;
    }

    public void shutdown() {
        steamHistory.clear();
        lastSteamSampleAtMs = 0L;
        lastMissingAlertAtMs = 0L;
    }

    // =========================================================================
    // Internal Steam Sampling & Rate Computation
    // =========================================================================

    private SteamSnapshot sampleSteam(String effectiveOwner) throws Exception {
        SteamSnapshot snap = runMain(() -> bridge.readSteamBalances(effectiveOwner));
        if (snap == null) {
            snap = new SteamSnapshot();
        }
        long nowMs = clockMs.getAsLong();

        if (snap.available) {
            BigInteger totalBi = parseBigInt(snap.totalSteam);
            recordSteamSample(TOTAL_STEAM_KEY, totalBi, nowMs);

            for (int i = 0; i < snap.teams.size(); i++) {
                SteamTeamBalance team = snap.teams.get(i);
                if (team == null || !notBlank(team.teamId)) {
                    continue;
                }
                BigInteger bal = parseBigInt(team.steam);
                SteamSampleState updated = recordSteamSample(team.teamId, bal, nowMs);
                team.ratePerSec = updated.lastRatePerSec;
                team.ratePerSecStr = updated.lastRatePerSecBi.toString();
            }
            lastSteamSampleAtMs = nowMs;
        }
        return snap;
    }

    private SteamSampleState recordSteamSample(String key, BigInteger currentSteam, long nowMs) {
        synchronized (steamHistory) {
            SteamSampleState prev = steamHistory.get(key);
            double ratePerSec = 0.0D;
            BigInteger ratePerSecBi = BigInteger.ZERO;

            if (prev != null) {
                long elapsedMs = nowMs - prev.lastTsMs;
                if (elapsedMs > 0L && elapsedMs <= MAX_RATE_WINDOW_MS) {
                    BigInteger delta = currentSteam.subtract(prev.lastSteam);
                    BigDecimal rateDec = new BigDecimal(delta)
                        .multiply(BigDecimal.valueOf(1000L))
                        .divide(BigDecimal.valueOf(elapsedMs), 2, RoundingMode.HALF_UP);
                    ratePerSec = rateDec.doubleValue();
                    ratePerSecBi = rateDec.setScale(0, RoundingMode.HALF_UP).toBigInteger();
                } else if (elapsedMs == 0L) {
                    ratePerSec = prev.lastRatePerSec;
                    ratePerSecBi = prev.lastRatePerSecBi;
                }
            }

            SteamSampleState next = new SteamSampleState(currentSteam, nowMs, ratePerSec, ratePerSecBi);
            if (prev != null) {
                next.ring.addAll(prev.ring);
            }
            // Avoid duplicate point at exact same millisecond timestamp
            if (next.ring.isEmpty() || next.ring.peekLast().ts < nowMs) {
                if (next.ring.size() >= STEAM_HISTORY_CAPACITY) {
                    next.ring.removeFirst();
                }
                next.ring.addLast(new SteamHistoryPoint(nowMs, currentSteam.toString(), ratePerSec));
            }
            steamHistory.put(key, next);
            return next;
        }
    }

    public List<SteamHistoryPoint> snapshotHistory(String key, int limit) {
        int clamped = Math.max(1, Math.min(STEAM_HISTORY_CAPACITY, limit > 0 ? limit : STEAM_HISTORY_CAPACITY));
        synchronized (steamHistory) {
            SteamSampleState st = steamHistory.get(key);
            if (st == null || st.ring.isEmpty()) {
                return Collections.emptyList();
            }
            int size = st.ring.size();
            int skip = Math.max(0, size - clamped);
            List<SteamHistoryPoint> out = new ArrayList<SteamHistoryPoint>(Math.min(size, clamped));
            int idx = 0;
            for (SteamHistoryPoint pt : st.ring) {
                if (idx >= skip) {
                    out.add(pt);
                }
                idx++;
            }
            return out;
        }
    }

    private double getLatestRate(String key) {
        SteamSampleState st = steamHistory.get(key);
        return st != null ? st.lastRatePerSec : 0.0D;
    }

    private String getLatestRateStr(String key) {
        SteamSampleState st = steamHistory.get(key);
        return st != null && st.lastRatePerSecBi != null ? st.lastRatePerSecBi.toString() : "0";
    }

    // =========================================================================
    // Debounced Alert Emission (best-effort via alerts.emit.v1)
    // =========================================================================

    private void maybeEmitMissingClusterAlert(WirelessMeSnapshot snap, long nowMs) {
        if (ctx == null || ctx.contracts() == null || !ctx.contracts().isAvailable(CONTRACT_ALERTS_EMIT)) {
            return;
        }
        synchronized (this) {
            if (lastMissingAlertAtMs > 0L && (nowMs - lastMissingAlertAtMs) < MISSING_ALERT_COOLDOWN_MS) {
                return;
            }
            lastMissingAlertAtMs = nowMs;
        }

        StringBuilder affected = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < snap.frequencies.size(); i++) {
            WirelessMeFrequencyRow r = snap.frequencies.get(i);
            if (r.missing > 0) {
                if (shown > 0) {
                    affected.append(", ");
                }
                if (shown < 4) {
                    String label = notBlank(r.clusterTitle) ? r.clusterTitle : r.freq;
                    affected.append(label).append("(").append(r.missing).append(")");
                }
                shown++;
            }
        }
        if (shown > 4) {
            affected.append(" 等 ").append(shown).append(" 个频率");
        }

        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("severity", "warn");
        payload.put("title", "GTNL 无线 ME 节点缺失");
        payload.put("message", "检测到 " + snap.totalMissing + " 个无线 ME 节点离线/缺失：" + affected.toString());
        payload.put("source", "ext.gtnl");
        payload.put("metric", "gtnl_wireless_me_missing");
        payload.put("value", Double.valueOf(snap.totalMissing));
        payload.put("threshold", Double.valueOf(0.0D));
        payload.put("ruleId", "gtnl_wireless_me_missing");
        payload.put("ruleName", "GTNL 无线 ME 节点缺失监控");

        try {
            ctx.contracts().call(CONTRACT_ALERTS_EMIT, payload, 1500L);
        } catch (Throwable t) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.gtnl] alerts.emit.v1 call degraded: {}", t.getMessage());
            }
        }
    }

    private static Map<String, Object> buildStellarMap(StellarSnapshot snap) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("available", Boolean.valueOf(snap.available));
        m.put("teamId", snap.teamId);
        m.put("teamName", snap.teamName);
        m.put("spendablePoints", Long.valueOf(snap.spendablePoints));
        m.put("lifetimePoints", Long.valueOf(snap.lifetimePoints));
        m.put("tier", Integer.valueOf(snap.tier));
        m.put("unlockedCount", Integer.valueOf(snap.unlockedCount));
        m.put("totalUpgrades", Integer.valueOf(snap.totalUpgrades));
        m.put("branches", snap.branches);
        m.put("upgrades", snap.upgrades);
        return m;
    }

    private <T> T runMain(Callable<T> task) throws Exception {
        if (ctx == null) {
            return task.call();
        }
        return ctx.runOnMainThread(task).get(4, TimeUnit.SECONDS);
    }

    private static String resolveOwnerArg(String requestedOwner, String callerUser) {
        if (notBlank(requestedOwner)) {
            return requestedOwner.trim();
        }
        if (notBlank(callerUser) && !isGuestActor(callerUser)) {
            return callerUser.trim();
        }
        return null;
    }

    private static boolean isGuestActor(String username) {
        if (!notBlank(username)) {
            return true;
        }
        String u = username.trim();
        return "guest".equalsIgnoreCase(u) || u.toLowerCase(Locale.ROOT).startsWith("guest@");
    }

    private static BigInteger parseBigInt(String s) {
        if (!notBlank(s)) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(s.trim());
        } catch (NumberFormatException ignored) {
            return BigInteger.ZERO;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
