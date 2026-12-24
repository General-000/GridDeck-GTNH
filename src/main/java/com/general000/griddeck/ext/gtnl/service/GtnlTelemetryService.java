package com.general000.griddeck.ext.gtnl.service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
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
 * batches overview reads into a single main-thread round-trip with a 3-second TTL cache, enforces strict
 * multiplayer read/write isolation, and debounces {@code alerts.emit.v1} warnings.
 */
public final class GtnlTelemetryService {

    public static final int STEAM_HISTORY_CAPACITY = 60;
    public static final long MISSING_ALERT_COOLDOWN_MS = 300_000L;
    public static final long OVERVIEW_CACHE_TTL_MS = 3_000L;
    private static final int MAX_OVERVIEW_CACHE = 64;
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

    private static final class OverviewBundle {
        final SteamSnapshot steam;
        final WirelessMeSnapshot wirelessMe;
        final EnergyMonitorSnapshot energy;
        final StellarSnapshot stellar;

        OverviewBundle(
            SteamSnapshot steam,
            WirelessMeSnapshot wirelessMe,
            EnergyMonitorSnapshot energy,
            StellarSnapshot stellar) {
            this.steam = steam != null ? steam : new SteamSnapshot();
            this.wirelessMe = wirelessMe != null ? wirelessMe : new WirelessMeSnapshot();
            this.energy = energy != null ? energy : new EnergyMonitorSnapshot();
            this.stellar = stellar != null ? stellar : new StellarSnapshot();
        }
    }

    private static final class CachedOverview {
        final long cachedAtMs;
        final Map<String, Object> response;

        CachedOverview(long cachedAtMs, Map<String, Object> response) {
            this.cachedAtMs = cachedAtMs;
            this.response = response;
        }
    }

    private final GridDeckContext ctx;
    private final GtnlBridge bridge;
    private final LongSupplier clockMs;

    private final ConcurrentHashMap<String, SteamSampleState> steamHistory =
        new ConcurrentHashMap<String, SteamSampleState>();
    private final ConcurrentHashMap<String, CachedOverview> overviewCache =
        new ConcurrentHashMap<String, CachedOverview>();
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
     * Lightweight background sampler invoked on a periodic cadence so steam trend history
     * stays warm and missing Wireless ME cluster alerts are raised proactively.
     */
    public void pollBackgroundIfIdle() {
        if (ctx != null && ctx.isScanningPaused()) {
            return;
        }
        long now = clockMs.getAsLong();
        if (lastSteamSampleAtMs > 0L && (now - lastSteamSampleAtMs) < IDLE_POLL_GAP_MS) {
            return;
        }
        try {
            final boolean doSteam = bridge.isSteamAvailable();
            final boolean doWme = bridge.isWirelessMeAvailable();
            if (!doSteam && !doWme) {
                return;
            }
            Object[] res = runMain(() -> {
                SteamSnapshot s = doSteam ? bridge.readSteamBalances(null) : null;
                WirelessMeSnapshot w = doWme ? bridge.readWirelessMe() : null;
                return new Object[] { s, w };
            });
            if (res != null) {
                if (res[0] instanceof SteamSnapshot) {
                    recordSteamSnapshotSamples((SteamSnapshot) res[0], clockMs.getAsLong());
                }
                if (res[1] instanceof WirelessMeSnapshot) {
                    WirelessMeSnapshot wme = (WirelessMeSnapshot) res[1];
                    if (wme.totalMissing > 0) {
                        maybeEmitMissingClusterAlert(wme, clockMs.getAsLong());
                    }
                }
            }
        } catch (Throwable t) {
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().debug("[ext.gtnl] Background poll skipped: {}", t.getMessage());
            }
        }
    }

    /**
     * Builds the unified {@code ext.gtnl.overview} snapshot in a SINGLE main-thread round-trip
     * with a 3-second TTL cache and strict multiplayer read isolation.
     */
    public Map<String, Object> getOverview(String sessionId, String requestedOwner, String callerUser, boolean op)
        throws Exception {

        long t0 = System.nanoTime();
        long nowMs = clockMs.getAsLong();
        final String effectiveOwner = op
            ? (notBlank(requestedOwner) ? requestedOwner.trim() : null)
            : resolveEffectiveOwner(sessionId, callerUser);
        String cacheKey = (op ? "OP:" : "USER:") + (effectiveOwner != null ? effectiveOwner.toLowerCase() : "*");

        CachedOverview cached = overviewCache.get(cacheKey);
        if (cached != null && (nowMs - cached.cachedAtMs) < OVERVIEW_CACHE_TTL_MS && (nowMs - cached.cachedAtMs) >= 0L) {
            return new LinkedHashMap<String, Object>(cached.response);
        }

        // Batch ALL 4 bridge reads into a SINGLE ctx.runOnMainThread callable
        OverviewBundle bundle = runMain(() -> new OverviewBundle(
            bridge.readSteamBalances(effectiveOwner),
            bridge.readWirelessMe(),
            bridge.readEnergyMonitor(effectiveOwner),
            bridge.readStellar(effectiveOwner)));
        if (bundle == null) {
            bundle = new OverviewBundle(null, null, null, null);
        }

        long sampleNowMs = clockMs.getAsLong();
        recordSteamSnapshotSamples(bundle.steam, sampleNowMs);

        if (bundle.wirelessMe.totalMissing > 0) {
            maybeEmitMissingClusterAlert(bundle.wirelessMe, sampleNowMs);
        }

        SteamSnapshot steam = op ? bundle.steam : filterSteamForOwner(bundle.steam, effectiveOwner);
        WirelessMeSnapshot wirelessMe = op ? bundle.wirelessMe : filterWirelessMeForOwner(bundle.wirelessMe, effectiveOwner);
        EnergyMonitorSnapshot energy = op ? bundle.energy : filterEnergyForOwner(bundle.energy, effectiveOwner);
        StellarSnapshot stellar = op ? bundle.stellar : filterStellarForOwner(bundle.stellar, effectiveOwner);

        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.overview", System.nanoTime() - t0);
            ctx.recordCacheCount("wireless_me_freqs", wirelessMe.frequencies.size());
        }

        String primaryKey = notBlank(steam.primaryTeamId)
            ? steam.primaryTeamId
            : (op ? TOTAL_STEAM_KEY : "");
        List<SteamHistoryPoint> primaryHistory = notBlank(primaryKey)
            ? snapshotHistory(primaryKey, STEAM_HISTORY_CAPACITY)
            : Collections.<SteamHistoryPoint>emptyList();
        double primaryRate = notBlank(primaryKey) ? getLatestRate(primaryKey) : 0.0D;
        String primaryRateStr = notBlank(primaryKey) ? getLatestRateStr(primaryKey) : "0";
        double totalRate = op ? getLatestRate(TOTAL_STEAM_KEY) : sumTeamRates(steam.teams);
        String totalRateStr = op ? getLatestRateStr(TOTAL_STEAM_KEY) : sumTeamRatesStr(steam.teams);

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
        out.put("timestamp", Long.valueOf(sampleNowMs));
        out.put("available", Boolean.valueOf(bridge.isAnyAvailable()));
        out.put("version", bridge.getDetectedVersion());
        out.put("subsystems", subsystems);
        out.put("steam", steamMap);
        out.put("wirelessMe", wmeMap);
        out.put("energyMonitor", energyMap);
        out.put("stellar", stellarMap);

        if (overviewCache.size() >= MAX_OVERVIEW_CACHE) {
            overviewCache.clear();
        }
        overviewCache.put(cacheKey, new CachedOverview(sampleNowMs, out));
        return new LinkedHashMap<String, Object>(out);
    }

    /** Builds {@code ext.gtnl.steam} response with strict owner isolation for non-OP sessions. */
    public Map<String, Object> getSteam(
        String sessionId,
        String requestedOwner,
        String callerUser,
        boolean op,
        String teamId,
        int limit) throws Exception {

        long t0 = System.nanoTime();
        String effectiveOwner = op
            ? (notBlank(requestedOwner) ? requestedOwner.trim() : null)
            : resolveEffectiveOwner(sessionId, callerUser);
        SteamSnapshot rawSnap = sampleSteam(effectiveOwner);
        SteamSnapshot snap = op ? rawSnap : filterSteamForOwner(rawSnap, effectiveOwner);

        int clamped = Math.max(1, Math.min(STEAM_HISTORY_CAPACITY, limit > 0 ? limit : STEAM_HISTORY_CAPACITY));

        // Non-OP cannot request arbitrary teamId belonging to another player
        String historyKey;
        if (op) {
            historyKey = notBlank(teamId)
                ? teamId.trim()
                : (notBlank(snap.primaryTeamId) ? snap.primaryTeamId : TOTAL_STEAM_KEY);
        } else {
            historyKey = notBlank(snap.primaryTeamId) ? snap.primaryTeamId : "";
        }

        Map<String, List<SteamHistoryPoint>> allHistories = new LinkedHashMap<String, List<SteamHistoryPoint>>();
        for (int i = 0; i < snap.teams.size(); i++) {
            SteamTeamBalance t = snap.teams.get(i);
            allHistories.put(t.teamId, snapshotHistory(t.teamId, clamped));
        }
        if (op) {
            allHistories.put(TOTAL_STEAM_KEY, snapshotHistory(TOTAL_STEAM_KEY, clamped));
        }

        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "gtnl.steam", System.nanoTime() - t0);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(snap.available));
        out.put("timestamp", Long.valueOf(clockMs.getAsLong()));
        out.put("capacity", Integer.valueOf(STEAM_HISTORY_CAPACITY));
        out.put("totalSteam", snap.totalSteam);
        out.put("totalRatePerSec", Double.valueOf(op ? getLatestRate(TOTAL_STEAM_KEY) : sumTeamRates(snap.teams)));
        out.put("totalRatePerSecStr", op ? getLatestRateStr(TOTAL_STEAM_KEY) : sumTeamRatesStr(snap.teams));
        out.put("primaryTeamId", snap.primaryTeamId);
        out.put("primaryTeamName", snap.primaryTeamName);
        out.put("primarySteam", snap.primarySteam);
        out.put("primaryRatePerSec", Double.valueOf(notBlank(historyKey) ? getLatestRate(historyKey) : 0.0D));
        out.put("primaryRatePerSecStr", notBlank(historyKey) ? getLatestRateStr(historyKey) : "0");
        out.put("teams", snap.teams);
        out.put("history", notBlank(historyKey)
            ? snapshotHistory(historyKey, clamped)
            : Collections.<SteamHistoryPoint>emptyList());
        out.put("teamHistories", allHistories);
        return out;
    }

    /** Builds {@code ext.gtnl.wireless_me} response with strict owner isolation for non-OP sessions. */
    public Map<String, Object> getWirelessMe(String sessionId, String callerUser, boolean op) throws Exception {
        long t0 = System.nanoTime();
        WirelessMeSnapshot rawSnap = runMain(() -> bridge.readWirelessMe());
        if (rawSnap == null) {
            rawSnap = new WirelessMeSnapshot();
        }
        long nowMs = clockMs.getAsLong();
        if (rawSnap.totalMissing > 0) {
            maybeEmitMissingClusterAlert(rawSnap, nowMs);
        }

        WirelessMeSnapshot snap = op
            ? rawSnap
            : filterWirelessMeForOwner(rawSnap, resolveEffectiveOwner(sessionId, callerUser));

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

    /**
     * Handles {@code ext.gtnl.wireless_me.pause} with strict ownership enforcement and full auditing
     * of successful, failed, and denied attempts.
     */
    public Map<String, Object> setWirelessMePaused(
        String sessionId,
        String frequency,
        boolean paused,
        String username,
        boolean op) throws Exception {

        String actor = notBlank(username) ? username.trim() : "unknown";
        String freqPreview = notBlank(frequency) ? frequency.trim() : "";

        if (isGuestSession(sessionId)) {
            auditPause(actor, freqPreview, paused, false, "denied:guest_session");
            throw new SecurityException("访客只读账号不允许暂停或恢复无线 ME 集群");
        }
        if (!notBlank(username)) {
            auditPause(actor, freqPreview, paused, false, "denied:unauthenticated");
            throw new SecurityException("未认证会话不允许暂停或恢复无线 ME 集群");
        }
        if (!notBlank(frequency)) {
            throw new IllegalArgumentException("wireless_me.pause 必须提供 frequency 参数");
        }
        final String freq = frequency.trim();

        // Single main-thread call: verify ownership for non-OP, then mutate
        final Object[] outcome = runMain(() -> {
            if (!op) {
                WirelessMeSnapshot current = bridge.readWirelessMe();
                if (current != null && current.available) {
                    WirelessMeFrequencyRow target = findFrequencyRow(current, freq);
                    if (target != null && !wirelessMeRowMatchesOwner(target, actor)) {
                        return new Object[] { Boolean.TRUE, null };
                    }
                    if (target == null && !current.frequencies.isEmpty()) {
                        return new Object[] { Boolean.FALSE,
                            PauseActionResult.error("cluster_not_found", freq, paused, "未找到频率为 " + freq + " 的无线 ME 集群") };
                    }
                }
            }
            return new Object[] { Boolean.FALSE, bridge.setWirelessMePaused(freq, paused) };
        });

        if (outcome != null && Boolean.TRUE.equals(outcome[0])) {
            auditPause(actor, freq, paused, false, "denied:owner_mismatch");
            throw new SecurityException("无权暂停或恢复其他玩家或无归属的无线 ME 集群: " + freq);
        }

        PauseActionResult res = (outcome != null && outcome[1] instanceof PauseActionResult)
            ? (PauseActionResult) outcome[1]
            : PauseActionResult.error("internal_error", freq, paused, "无线 ME 暂停操作无返回结果");

        overviewCache.clear();
        auditPause(actor, freq, paused, res.ok, res.code);

        if (ctx != null && ctx.logger() != null) {
            ctx.logger().info("[ext.gtnl] wireless_me.pause actor={} op={} freq={} paused={} ok={} code={}",
                actor, Boolean.valueOf(op), freq, Boolean.valueOf(paused),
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

    /** Builds {@code ext.gtnl.stellar} response with strict owner isolation for non-OP sessions. */
    public Map<String, Object> getStellar(String sessionId, String requestedOwner, String callerUser, boolean op)
        throws Exception {
        long t0 = System.nanoTime();
        String effectiveOwner = op
            ? (notBlank(requestedOwner) ? requestedOwner.trim() : null)
            : resolveEffectiveOwner(sessionId, callerUser);
        StellarSnapshot rawSnap = runMain(() -> bridge.readStellar(effectiveOwner));
        if (rawSnap == null) {
            rawSnap = new StellarSnapshot();
        }
        StellarSnapshot snap = op ? rawSnap : filterStellarForOwner(rawSnap, effectiveOwner);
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
        overviewCache.clear();
        lastSteamSampleAtMs = 0L;
        lastMissingAlertAtMs = 0L;
    }

    // =========================================================================
    // Ownership & Isolation Filtering
    // =========================================================================

    private boolean isGuestSession(String sessionId) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        return sq != null && sessionId != null && sq.isGuest(sessionId);
    }

    private String resolveEffectiveOwner(String sessionId, String callerUser) {
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null && sq.isGuest(sessionId)) {
            String guestOwner = sq.getGuestOwner(sessionId);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return callerUser != null ? callerUser.trim() : "";
    }

    private static boolean ownerMatches(String effectiveOwner, String candidate) {
        return notBlank(effectiveOwner) && notBlank(candidate)
            && effectiveOwner.trim().equalsIgnoreCase(candidate.trim());
    }

    private static boolean wirelessMeRowMatchesOwner(WirelessMeFrequencyRow row, String effectiveOwner) {
        if (row == null || !notBlank(effectiveOwner)) {
            return false;
        }
        if (notBlank(row.owner)) {
            return ownerMatches(effectiveOwner, row.owner);
        }
        return ownerMatches(effectiveOwner, row.groupName);
    }

    private static WirelessMeFrequencyRow findFrequencyRow(WirelessMeSnapshot snap, String freq) {
        if (snap == null || snap.frequencies == null || !notBlank(freq)) {
            return null;
        }
        for (int i = 0; i < snap.frequencies.size(); i++) {
            WirelessMeFrequencyRow r = snap.frequencies.get(i);
            if (r != null && freq.equalsIgnoreCase(r.freq)) {
                return r;
            }
        }
        return null;
    }

    private static SteamSnapshot filterSteamForOwner(SteamSnapshot raw, String effectiveOwner) {
        SteamSnapshot filtered = new SteamSnapshot();
        filtered.available = raw.available;
        if (!notBlank(effectiveOwner)) {
            return filtered;
        }
        BigInteger total = BigInteger.ZERO;
        for (int i = 0; i < raw.teams.size(); i++) {
            SteamTeamBalance t = raw.teams.get(i);
            if (t == null) continue;
            if (ownerMatches(effectiveOwner, t.teamName) || ownerMatches(effectiveOwner, t.teamId)) {
                filtered.teams.add(t);
                total = total.add(parseBigInt(t.steam));
            }
        }
        filtered.totalSteam = total.toString();
        if (!filtered.teams.isEmpty()) {
            SteamTeamBalance first = filtered.teams.get(0);
            filtered.primaryTeamId = first.teamId;
            filtered.primaryTeamName = first.teamName;
            filtered.primarySteam = first.steam;
        }
        return filtered;
    }

    private static WirelessMeSnapshot filterWirelessMeForOwner(WirelessMeSnapshot raw, String effectiveOwner) {
        WirelessMeSnapshot filtered = new WirelessMeSnapshot();
        filtered.available = raw.available;
        filtered.entranceLimit = raw.entranceLimit;
        if (!notBlank(effectiveOwner)) {
            return filtered;
        }
        for (int i = 0; i < raw.frequencies.size(); i++) {
            WirelessMeFrequencyRow r = raw.frequencies.get(i);
            if (wirelessMeRowMatchesOwner(r, effectiveOwner)) {
                filtered.frequencies.add(r);
                filtered.totalEntrances += Math.max(0, r.entrances);
                filtered.totalOnline += Math.max(0, r.online);
                filtered.totalMissing += Math.max(0, r.missing);
                if (r.paused) {
                    filtered.pausedCount++;
                }
            }
        }
        filtered.totalFrequencies = filtered.frequencies.size();
        return filtered;
    }

    private static EnergyMonitorSnapshot filterEnergyForOwner(EnergyMonitorSnapshot raw, String effectiveOwner) {
        if (!notBlank(effectiveOwner)) {
            EnergyMonitorSnapshot empty = new EnergyMonitorSnapshot();
            empty.available = raw.available;
            return empty;
        }
        if (ownerMatches(effectiveOwner, raw.owner) || ownerMatches(effectiveOwner, raw.ownerUuid)) {
            return raw;
        }
        EnergyMonitorSnapshot empty = new EnergyMonitorSnapshot();
        empty.available = raw.available;
        return empty;
    }

    private static StellarSnapshot filterStellarForOwner(StellarSnapshot raw, String effectiveOwner) {
        if (!notBlank(effectiveOwner)) {
            StellarSnapshot empty = new StellarSnapshot();
            empty.available = raw.available;
            return empty;
        }
        if (ownerMatches(effectiveOwner, raw.teamName) || ownerMatches(effectiveOwner, raw.teamId)) {
            return raw;
        }
        StellarSnapshot empty = new StellarSnapshot();
        empty.available = raw.available;
        return empty;
    }

    private double sumTeamRates(List<SteamTeamBalance> teams) {
        double sum = 0.0D;
        for (int i = 0; i < teams.size(); i++) {
            sum += getLatestRate(teams.get(i).teamId);
        }
        return sum;
    }

    private String sumTeamRatesStr(List<SteamTeamBalance> teams) {
        BigInteger sum = BigInteger.ZERO;
        for (int i = 0; i < teams.size(); i++) {
            sum = sum.add(parseBigInt(getLatestRateStr(teams.get(i).teamId)));
        }
        return sum.toString();
    }

    private void auditPause(String actor, String freq, boolean paused, boolean ok, String detail) {
        if (ctx != null) {
            ctx.recordAudit("ext", actor, "gtnl.wireless_me.pause", freq,
                "paused=" + paused + ", ok=" + ok + ", code=" + detail);
        }
    }

    // =========================================================================
    // Internal Steam Sampling & Rate Computation
    // =========================================================================

    private SteamSnapshot sampleSteam(String effectiveOwner) throws Exception {
        SteamSnapshot snap = runMain(() -> bridge.readSteamBalances(effectiveOwner));
        if (snap == null) {
            snap = new SteamSnapshot();
        }
        recordSteamSnapshotSamples(snap, clockMs.getAsLong());
        return snap;
    }

    private void recordSteamSnapshotSamples(SteamSnapshot snap, long nowMs) {
        if (snap == null || !snap.available) {
            return;
        }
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
