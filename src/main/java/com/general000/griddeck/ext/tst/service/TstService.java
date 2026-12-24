package com.general000.griddeck.ext.tst.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.tst.bridge.TstBridge;
import com.general000.griddeck.ext.tst.model.DysonGalaxyEntry;
import com.general000.griddeck.ext.tst.model.TstBridgeSnapshot;
import com.general000.griddeck.ext.tst.model.TstGalaxyCatalog;
import com.general000.griddeck.ext.tst.model.WirelessComputationEntry;

/**
 * Business service for {@code ext.tst}: aggregates TST Dyson Sphere 7-galaxy data and
 * Wireless Computation networks, enforces strict multiplayer team isolation, formats
 * arbitrary-precision power points, and emits rate-limited overflow alerts via {@code alerts.emit.v1}.
 */
public final class TstService {

    public static final String CONTRACT_ALERTS_EMIT = "alerts.emit.v1";
    public static final long OVERFLOW_COOLDOWN_MS = 5L * 60L * 1000L;
    private static final int MAX_COOLDOWN_ENTRIES = 1024;
    private static final long SNAPSHOT_TIMEOUT_SEC = 4L;
    private static final long ALERT_CALL_TIMEOUT_MS = 3_000L;

    private final GridDeckContext ctx;
    private final TstBridge bridge;
    private final LongSupplier clockMs;
    private final ConcurrentHashMap<String, Long> overflowAlertCooldowns = new ConcurrentHashMap<String, Long>();

    public TstService(GridDeckContext ctx, TstBridge bridge) {
        this(ctx, bridge, System::currentTimeMillis);
    }

    public TstService(GridDeckContext ctx, TstBridge bridge, LongSupplier clockMs) {
        this.ctx = ctx;
        this.bridge = bridge;
        this.clockMs = clockMs != null ? clockMs : System::currentTimeMillis;
    }

    private static final class FetchResult {
        final boolean ok;
        final TstBridgeSnapshot snapshot;
        final String error;

        FetchResult(boolean ok, TstBridgeSnapshot snapshot, String error) {
            this.ok = ok;
            this.snapshot = snapshot != null ? snapshot : new TstBridgeSnapshot();
            this.error = error == null ? "" : error;
        }
    }

    /**
     * Handler backend for {@code ext.tst.overview}.
     */
    public Map<String, Object> getOverview(String sessionId, String callerUser, boolean op, String filterTeam) {
        long t0 = System.nanoTime();
        FetchResult fetch = fetchSnapshot();
        long nowMs = clockMs.getAsLong();

        if (!fetch.ok) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("degraded", Boolean.TRUE);
            out.put("error", fetch.error);
            out.put("available", Boolean.valueOf(fetch.snapshot.dysonAvailable || fetch.snapshot.computationAvailable));
            out.put("dysonAvailable", Boolean.valueOf(fetch.snapshot.dysonAvailable));
            out.put("computationAvailable", Boolean.valueOf(fetch.snapshot.computationAvailable));
            out.put("bridgeStatus", bridge != null ? bridge.getHealthStatus() : "FAILED");
            out.put("detectedVersion", bridge != null ? bridge.getDetectedVersion() : "not_loaded");
            out.put("bridgeDetail", bridge != null ? bridge.getHealthDetail() : "Bridge uninitialized");
            out.put("timestamp", Long.valueOf(nowMs));
            return out;
        }

        String effectiveOwner = op ? null : resolveEffectiveOwner(sessionId, callerUser);
        String effectiveFilter = op ? filterTeam : null;

        DysonAggregate dyson = buildDysonAggregate(fetch.snapshot, effectiveFilter, effectiveOwner, op, false);
        ComputationAggregate comp = buildComputationAggregate(fetch.snapshot, effectiveFilter, effectiveOwner, op);

        recordMetrics("tst.overview", System.nanoTime() - t0, dyson.activeGalaxyCount, comp.networks.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("degraded", Boolean.FALSE);
        out.put("available", Boolean.valueOf(fetch.snapshot.dysonAvailable || fetch.snapshot.computationAvailable));
        out.put("dysonAvailable", Boolean.valueOf(fetch.snapshot.dysonAvailable));
        out.put("computationAvailable", Boolean.valueOf(fetch.snapshot.computationAvailable));
        out.put("bridgeStatus", bridge != null ? bridge.getHealthStatus() : "FAILED");
        out.put("detectedVersion", bridge != null ? bridge.getDetectedVersion() : "not_loaded");
        out.put("bridgeDetail", bridge != null ? bridge.getHealthDetail() : "Bridge uninitialized");
        out.put("timestamp", Long.valueOf(nowMs));
        out.put("dyson", dyson.toSummaryMap(true));
        out.put("computation", comp.toMap());
        return out;
    }

    /**
     * Handler backend for {@code ext.tst.dyson}.
     */
    public Map<String, Object> getDyson(
        String sessionId,
        String callerUser,
        boolean op,
        String filterTeam,
        boolean onlyActive) {

        long t0 = System.nanoTime();
        FetchResult fetch = fetchSnapshot();
        long nowMs = clockMs.getAsLong();

        if (!fetch.ok) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("degraded", Boolean.TRUE);
            out.put("error", fetch.error);
            out.put("available", Boolean.valueOf(fetch.snapshot.dysonAvailable));
            out.put("timestamp", Long.valueOf(nowMs));
            return out;
        }

        String effectiveOwner = op ? null : resolveEffectiveOwner(sessionId, callerUser);
        String effectiveFilter = op ? filterTeam : null;

        DysonAggregate dyson = buildDysonAggregate(fetch.snapshot, effectiveFilter, effectiveOwner, op, onlyActive);
        recordMetrics("tst.dyson", System.nanoTime() - t0, dyson.activeGalaxyCount, -1);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("degraded", Boolean.FALSE);
        out.put("available", Boolean.valueOf(fetch.snapshot.dysonAvailable));
        out.put("timestamp", Long.valueOf(nowMs));
        out.putAll(dyson.toSummaryMap(true));
        return out;
    }

    /**
     * Handler backend for {@code ext.tst.computation}.
     */
    public Map<String, Object> getComputation(String sessionId, String callerUser, boolean op, String filterTeam) {
        long t0 = System.nanoTime();
        FetchResult fetch = fetchSnapshot();
        long nowMs = clockMs.getAsLong();

        if (!fetch.ok) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.FALSE);
            out.put("degraded", Boolean.TRUE);
            out.put("error", fetch.error);
            out.put("available", Boolean.valueOf(fetch.snapshot.computationAvailable));
            out.put("timestamp", Long.valueOf(nowMs));
            return out;
        }

        String effectiveOwner = op ? null : resolveEffectiveOwner(sessionId, callerUser);
        String effectiveFilter = op ? filterTeam : null;

        ComputationAggregate comp = buildComputationAggregate(fetch.snapshot, effectiveFilter, effectiveOwner, op);
        recordMetrics("tst.computation", System.nanoTime() - t0, -1, comp.networks.size());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("degraded", Boolean.FALSE);
        out.put("available", Boolean.valueOf(fetch.snapshot.computationAvailable));
        out.put("timestamp", Long.valueOf(nowMs));
        out.putAll(comp.toMap());
        return out;
    }

    /**
     * Periodic background check that emits best-effort {@code alerts.emit.v1} alerts
     * whenever any team &times; galaxy has {@code solarSailToDelete > 0}, with a 5-minute cooldown
     * per {@code teamId + "|" + galaxy}. Short-circuits when Dyson is unavailable or scanning is paused.
     *
     * @return number of alerts emitted during this pass
     */
    public int checkAndEmitOverflowAlerts() {
        if (bridge == null || !bridge.isDysonAvailable()) {
            return 0;
        }
        if (ctx != null && ctx.isScanningPaused()) {
            return 0;
        }

        FetchResult fetch = fetchSnapshot();
        if (!fetch.ok || !fetch.snapshot.dysonAvailable || fetch.snapshot.dysonGalaxies.isEmpty()) {
            return 0;
        }
        long nowMs = clockMs.getAsLong();
        pruneExpiredCooldowns(nowMs);

        int emitted = 0;
        for (int i = 0; i < fetch.snapshot.dysonGalaxies.size(); i++) {
            DysonGalaxyEntry entry = fetch.snapshot.dysonGalaxies.get(i);
            if (entry == null || entry.solarSailToDelete <= 0L) {
                continue;
            }
            String cooldownKey = entry.teamId + "|" + entry.galaxy;
            Long prevMs = overflowAlertCooldowns.get(cooldownKey);
            if (prevMs != null && (nowMs - prevMs.longValue()) < OVERFLOW_COOLDOWN_MS) {
                continue;
            }
            overflowAlertCooldowns.put(cooldownKey, Long.valueOf(nowMs));
            if (emitOverflowAlertBestEffort(entry, cooldownKey)) {
                emitted++;
            }
        }
        return emitted;
    }

    public int cooldownEntryCount() {
        return overflowAlertCooldowns.size();
    }

    private void pruneExpiredCooldowns(long nowMs) {
        Iterator<Map.Entry<String, Long>> it = overflowAlertCooldowns.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            Long ts = e.getValue();
            if (ts == null || (nowMs - ts.longValue()) >= OVERFLOW_COOLDOWN_MS) {
                it.remove();
            }
        }
        if (overflowAlertCooldowns.size() > MAX_COOLDOWN_ENTRIES) {
            overflowAlertCooldowns.clear();
        }
    }

    private boolean emitOverflowAlertBestEffort(DysonGalaxyEntry entry, String cooldownKey) {
        if (ctx == null) {
            return false;
        }
        ContractRegistry contracts = ctx.contracts();
        if (contracts == null || !contracts.isAvailable(CONTRACT_ALERTS_EMIT)) {
            return false;
        }
        String teamLabel = notBlank(entry.teamName)
            ? entry.teamName
            : (notBlank(entry.ownerName) ? entry.ownerName : entry.teamId);
        TstGalaxyCatalog.GalaxyMeta meta = TstGalaxyCatalog.resolve(entry.galaxy);
        String galaxyLabel = notBlank(entry.galaxyZh) ? entry.galaxyZh : (notBlank(meta.nameZh) ? meta.nameZh : entry.galaxy);

        String title = "TST 戴森球太阳帆超容：" + galaxyLabel + " (" + teamLabel + ")";
        String message = "星系「" + galaxyLabel + "」(" + entry.galaxy + ") 团队 " + teamLabel
            + " 当前太阳帆 " + entry.solarSails
            + " 超出节点上限 " + entry.maxSailCapacity + " (节点数 " + entry.nodes + " × 256)，"
            + "将销毁 " + entry.solarSailToDelete + " 枚太阳帆！请尽快补充戴森节点。";

        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("severity", "error");
        payload.put("title", title);
        payload.put("message", message);
        payload.put("source", "ext.tst");
        payload.put("metric", "tst.dyson.sail_overflow");
        payload.put("value", Double.valueOf((double) entry.solarSailToDelete));
        payload.put("threshold", Double.valueOf(0.0D));
        payload.put("ruleId", "tst:dyson_overflow:" + cooldownKey);
        payload.put("ruleName", "TST 戴森球太阳帆超容告警");

        try {
            contracts.call(CONTRACT_ALERTS_EMIT, payload, ALERT_CALL_TIMEOUT_MS);
            return true;
        } catch (Throwable t) {
            if (ctx.logger() != null) {
                ctx.logger().debug("[ext.tst] Best-effort alerts.emit.v1 call failed: {}", t.getMessage());
            }
            return false;
        }
    }

    private FetchResult fetchSnapshot() {
        if (bridge == null) {
            return new FetchResult(false, new TstBridgeSnapshot(), "TST bridge uninitialized");
        }
        try {
            TstBridgeSnapshot snap;
            if (ctx != null) {
                snap = ctx.runOnMainThread(() -> bridge.readSnapshot()).get(SNAPSHOT_TIMEOUT_SEC, TimeUnit.SECONDS);
            } else {
                snap = bridge.readSnapshot();
            }
            if (snap == null) {
                return new FetchResult(false, new TstBridgeSnapshot(), "Null snapshot returned by TST bridge");
            }
            return new FetchResult(true, snap, "");
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.tst] Snapshot fetch failed: {}", err);
            }
            TstBridgeSnapshot fallback = new TstBridgeSnapshot();
            fallback.dysonAvailable = bridge.isDysonAvailable();
            fallback.computationAvailable = bridge.isComputationAvailable();
            return new FetchResult(false, fallback, "TST snapshot fetch failed: " + err);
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

    private static boolean matchesExactOwner(String effectiveOwner, String teamId, String teamName, String ownerName) {
        if (!notBlank(effectiveOwner)) {
            return false;
        }
        String o = effectiveOwner.trim();
        return o.equalsIgnoreCase(safeStr(ownerName).trim())
            || o.equalsIgnoreCase(safeStr(teamName).trim())
            || o.equalsIgnoreCase(safeStr(teamId).trim());
    }

    private void recordMetrics(String stage, long elapsedNs, int dysonCells, int compNetworks) {
        if (ctx == null) {
            return;
        }
        try {
            ctx.recordStageTiming("snapshot", stage, elapsedNs);
            if (dysonCells >= 0) {
                ctx.recordCacheCount("tst.dyson_active_galaxies", dysonCells);
            }
            if (compNetworks >= 0) {
                ctx.recordCacheCount("tst.computation_networks", compNetworks);
            }
        } catch (Throwable ignored) {}
    }

    // ---- Dyson Sphere Aggregation ----

    private DysonAggregate buildDysonAggregate(
        TstBridgeSnapshot snap,
        String filterTeam,
        String effectiveOwner,
        boolean op,
        boolean onlyActive) {

        Map<String, Map<String, DysonGalaxyEntry>> byTeam = new LinkedHashMap<String, Map<String, DysonGalaxyEntry>>();
        Set<String> teamOrder = new LinkedHashSet<String>();
        for (int i = 0; i < snap.knownDysonTeams.size(); i++) {
            String tid = snap.knownDysonTeams.get(i);
            if (notBlank(tid)) {
                teamOrder.add(tid);
                byTeam.put(tid, new LinkedHashMap<String, DysonGalaxyEntry>());
            }
        }
        for (int i = 0; i < snap.dysonGalaxies.size(); i++) {
            DysonGalaxyEntry raw = snap.dysonGalaxies.get(i);
            if (raw == null || !notBlank(raw.teamId)) {
                continue;
            }
            DysonGalaxyEntry copy = raw.copy();
            TstGalaxyCatalog.GalaxyMeta meta = TstGalaxyCatalog.resolve(copy.galaxy);
            copy.galaxy = meta.id;
            copy.galaxyZh = meta.nameZh;
            copy.galaxyEn = meta.nameEn;
            copy.galaxyOrder = meta.order;
            copy.refreshDerived();

            teamOrder.add(copy.teamId);
            Map<String, DysonGalaxyEntry> galMap = byTeam.get(copy.teamId);
            if (galMap == null) {
                galMap = new LinkedHashMap<String, DysonGalaxyEntry>();
                byTeam.put(copy.teamId, galMap);
            }
            galMap.put(copy.galaxy, copy);
        }

        List<TstGalaxyCatalog.GalaxyMeta> canonical = TstGalaxyCatalog.canonicalGalaxies();
        DysonAggregate agg = new DysonAggregate();

        for (String teamId : teamOrder) {
            Map<String, DysonGalaxyEntry> galMap = byTeam.get(teamId);
            String resolvedTeamName = resolveTeamDisplayName(teamId, galMap, snap);
            String resolvedOwnerName = resolveOwnerDisplayName(teamId, galMap, snap);

            if (!op) {
                if (!matchesExactOwner(effectiveOwner, teamId, resolvedTeamName, resolvedOwnerName)) {
                    continue;
                }
            } else if (notBlank(filterTeam)
                && !matchesTeamFilter(filterTeam, teamId, resolvedTeamName, resolvedOwnerName)) {
                continue;
            }

            List<DysonGalaxyEntry> teamEntries = new ArrayList<DysonGalaxyEntry>(canonical.size());
            Set<String> seenGalaxies = new LinkedHashSet<String>();

            for (int i = 0; i < canonical.size(); i++) {
                TstGalaxyCatalog.GalaxyMeta gm = canonical.get(i);
                DysonGalaxyEntry live = galMap != null ? galMap.get(gm.id) : null;
                seenGalaxies.add(gm.id);
                if (live != null) {
                    if (!notBlank(live.teamName)) {
                        live.teamName = resolvedTeamName;
                    }
                    if (!notBlank(live.ownerName)) {
                        live.ownerName = resolvedOwnerName;
                    }
                    if (!onlyActive || isGalaxyActive(live)) {
                        teamEntries.add(live);
                    }
                } else if (!onlyActive) {
                    teamEntries.add(DysonGalaxyEntry.emptyFor(teamId, resolvedTeamName, resolvedOwnerName, gm));
                }
            }

            if (galMap != null) {
                for (Map.Entry<String, DysonGalaxyEntry> e : galMap.entrySet()) {
                    if (!seenGalaxies.contains(e.getKey()) && e.getValue() != null) {
                        DysonGalaxyEntry extra = e.getValue();
                        if (!onlyActive || isGalaxyActive(extra)) {
                            teamEntries.add(extra);
                        }
                    }
                }
            }

            BigInteger teamSails = BigInteger.ZERO;
            BigInteger teamNodes = BigInteger.ZERO;
            BigInteger teamMaxPwr = BigInteger.ZERO;
            BigInteger teamUsedPwr = BigInteger.ZERO;
            BigInteger teamAvailPwr = BigInteger.ZERO;
            long teamToDelete = 0L;
            int teamOverflowCount = 0;

            List<Map<String, Object>> teamGalaxyMaps = new ArrayList<Map<String, Object>>(teamEntries.size());
            for (int i = 0; i < teamEntries.size(); i++) {
                DysonGalaxyEntry ge = teamEntries.get(i);
                teamGalaxyMaps.add(ge.toMap());
                agg.flatGalaxyMaps.add(ge.toMap());

                if (isGalaxyActive(ge)) {
                    agg.activeGalaxyCount++;
                }
                teamSails = teamSails.add(BigInteger.valueOf(Math.max(0L, ge.solarSails)));
                teamNodes = teamNodes.add(BigInteger.valueOf(Math.max(0L, ge.nodes)));
                teamMaxPwr = teamMaxPwr.add(TstGalaxyCatalog.parseBigInt(ge.maxPowerPoint));
                teamUsedPwr = teamUsedPwr.add(TstGalaxyCatalog.parseBigInt(ge.usedPowerPoint));
                teamAvailPwr = teamAvailPwr.add(TstGalaxyCatalog.parseBigInt(ge.availablePowerPoint));
                if (ge.solarSailToDelete > 0L) {
                    teamOverflowCount++;
                    teamToDelete = saturatingAdd(teamToDelete, ge.solarSailToDelete);
                }
            }

            agg.teamCount++;
            agg.totalSolarSails = agg.totalSolarSails.add(teamSails);
            agg.totalNodes = agg.totalNodes.add(teamNodes);
            agg.totalMaxPowerPoint = agg.totalMaxPowerPoint.add(teamMaxPwr);
            agg.totalUsedPowerPoint = agg.totalUsedPowerPoint.add(teamUsedPwr);
            agg.totalAvailablePowerPoint = agg.totalAvailablePowerPoint.add(teamAvailPwr);
            agg.overflowGalaxyCount += teamOverflowCount;
            agg.totalSolarSailToDelete = saturatingAdd(agg.totalSolarSailToDelete, teamToDelete);

            Map<String, Object> teamMap = new LinkedHashMap<String, Object>();
            teamMap.put("teamId", teamId);
            teamMap.put("teamName", resolvedTeamName);
            teamMap.put("ownerName", resolvedOwnerName);
            teamMap.put("totalSolarSails", Long.valueOf(clampBigToLong(teamSails)));
            teamMap.put("totalSolarSailsStr", teamSails.toString());
            teamMap.put("totalNodes", Long.valueOf(clampBigToLong(teamNodes)));
            teamMap.put("totalNodesStr", teamNodes.toString());
            teamMap.put("totalMaxPowerPoint", teamMaxPwr.toString());
            teamMap.put("totalMaxPowerPointFormatted", TstGalaxyCatalog.formatBigNumber(teamMaxPwr));
            teamMap.put("totalUsedPowerPoint", teamUsedPwr.toString());
            teamMap.put("totalUsedPowerPointFormatted", TstGalaxyCatalog.formatBigNumber(teamUsedPwr));
            teamMap.put("totalAvailablePowerPoint", teamAvailPwr.toString());
            teamMap.put("totalAvailablePowerPointFormatted", TstGalaxyCatalog.formatBigNumber(teamAvailPwr));
            teamMap.put("overflowCount", Integer.valueOf(teamOverflowCount));
            teamMap.put("totalSolarSailToDelete", Long.valueOf(teamToDelete));
            teamMap.put("galaxies", teamGalaxyMaps);
            agg.teamMaps.add(teamMap);
        }

        return agg;
    }

    private static final class DysonAggregate {

        int teamCount = 0;
        int activeGalaxyCount = 0;
        BigInteger totalSolarSails = BigInteger.ZERO;
        BigInteger totalNodes = BigInteger.ZERO;
        BigInteger totalMaxPowerPoint = BigInteger.ZERO;
        BigInteger totalUsedPowerPoint = BigInteger.ZERO;
        BigInteger totalAvailablePowerPoint = BigInteger.ZERO;
        int overflowGalaxyCount = 0;
        long totalSolarSailToDelete = 0L;
        final List<Map<String, Object>> teamMaps = new ArrayList<Map<String, Object>>();
        final List<Map<String, Object>> flatGalaxyMaps = new ArrayList<Map<String, Object>>();

        Map<String, Object> toSummaryMap(boolean includeDetails) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("teamCount", Integer.valueOf(teamCount));
            m.put("activeGalaxyCount", Integer.valueOf(activeGalaxyCount));
            m.put("totalSolarSails", Long.valueOf(clampBigToLong(totalSolarSails)));
            m.put("totalSolarSailsStr", totalSolarSails.toString());
            m.put("totalNodes", Long.valueOf(clampBigToLong(totalNodes)));
            m.put("totalNodesStr", totalNodes.toString());
            m.put("totalMaxPowerPoint", totalMaxPowerPoint.toString());
            m.put("totalMaxPowerPointFormatted", TstGalaxyCatalog.formatBigNumber(totalMaxPowerPoint));
            m.put("totalUsedPowerPoint", totalUsedPowerPoint.toString());
            m.put("totalUsedPowerPointFormatted", TstGalaxyCatalog.formatBigNumber(totalUsedPowerPoint));
            m.put("totalAvailablePowerPoint", totalAvailablePowerPoint.toString());
            m.put("totalAvailablePowerPointFormatted", TstGalaxyCatalog.formatBigNumber(totalAvailablePowerPoint));
            m.put("overflowGalaxyCount", Integer.valueOf(overflowGalaxyCount));
            m.put("totalSolarSailToDelete", Long.valueOf(totalSolarSailToDelete));
            m.put("galaxyCatalog", TstGalaxyCatalog.canonicalCatalogMaps());
            if (includeDetails) {
                m.put("teams", teamMaps);
                m.put("galaxies", flatGalaxyMaps);
            }
            return m;
        }
    }

    // ---- Wireless Computation Aggregation ----

    private ComputationAggregate buildComputationAggregate(
        TstBridgeSnapshot snap,
        String filterTeam,
        String effectiveOwner,
        boolean op) {

        List<WirelessComputationEntry> filtered = new ArrayList<WirelessComputationEntry>();
        for (int i = 0; i < snap.computationNetworks.size(); i++) {
            WirelessComputationEntry e = snap.computationNetworks.get(i);
            if (e == null) {
                continue;
            }
            e.refreshDerived();
            String owner = notBlank(e.ownerName) ? e.ownerName : snap.ownerNames.get(e.teamId);
            if (!op) {
                if (!matchesExactOwner(effectiveOwner, e.teamId, e.teamName, owner)) {
                    continue;
                }
            } else if (notBlank(filterTeam) && !matchesTeamFilter(filterTeam, e.teamId, e.teamName, safeStr(owner))) {
                continue;
            }
            filtered.add(e);
        }

        Collections.sort(filtered, new Comparator<WirelessComputationEntry>() {
            @Override
            public int compare(WirelessComputationEntry a, WirelessComputationEntry b) {
                if (a.wirelessEnabled != b.wirelessEnabled) {
                    return a.wirelessEnabled ? -1 : 1;
                }
                int upCmp = Long.compare(b.upload, a.upload);
                if (upCmp != 0) {
                    return upCmp;
                }
                return safeStr(a.teamName).compareToIgnoreCase(safeStr(b.teamName));
            }
        });

        ComputationAggregate agg = new ComputationAggregate();
        for (int i = 0; i < filtered.size(); i++) {
            WirelessComputationEntry e = filtered.get(i);
            if (e.wirelessEnabled) {
                agg.enabledCount++;
            }
            if (e.astralArrayActive) {
                agg.astralArrayActiveCount++;
            }
            agg.totalUpload = saturatingAdd(agg.totalUpload, e.upload);
            agg.totalDownload = saturatingAdd(agg.totalDownload, e.download);
            agg.networks.add(e.toMap());
        }
        agg.totalNetHeadroom = saturatingSub(agg.totalUpload, agg.totalDownload);
        return agg;
    }

    private static final class ComputationAggregate {

        int enabledCount = 0;
        int astralArrayActiveCount = 0;
        long totalUpload = 0L;
        long totalDownload = 0L;
        long totalNetHeadroom = 0L;
        final List<Map<String, Object>> networks = new ArrayList<Map<String, Object>>();

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("networkCount", Integer.valueOf(networks.size()));
            m.put("enabledCount", Integer.valueOf(enabledCount));
            m.put("astralArrayActiveCount", Integer.valueOf(astralArrayActiveCount));
            m.put("totalUpload", Long.valueOf(totalUpload));
            m.put("totalDownload", Long.valueOf(totalDownload));
            m.put("totalNetHeadroom", Long.valueOf(totalNetHeadroom));
            m.put("networks", networks);
            return m;
        }
    }

    // ---- Helpers ----

    private static boolean isGalaxyActive(DysonGalaxyEntry ge) {
        return ge != null
            && (ge.solarSails > 0L
                || ge.nodes > 0L
                || TstGalaxyCatalog.parseBigInt(ge.maxPowerPoint).signum() > 0);
    }

    private static String resolveTeamDisplayName(String teamId, Map<String, DysonGalaxyEntry> galMap,
        TstBridgeSnapshot snap) {
        String fromMap = snap.teamNames.get(teamId);
        if (notBlank(fromMap)) {
            return fromMap;
        }
        if (galMap != null) {
            for (DysonGalaxyEntry ge : galMap.values()) {
                if (ge != null && notBlank(ge.teamName)) {
                    return ge.teamName;
                }
            }
        }
        String fromOwner = snap.ownerNames.get(teamId);
        return notBlank(fromOwner) ? fromOwner : teamId;
    }

    private static String resolveOwnerDisplayName(String teamId, Map<String, DysonGalaxyEntry> galMap,
        TstBridgeSnapshot snap) {
        if (galMap != null) {
            for (DysonGalaxyEntry ge : galMap.values()) {
                if (ge != null && notBlank(ge.ownerName)) {
                    return ge.ownerName;
                }
            }
        }
        String fromOwner = snap.ownerNames.get(teamId);
        return notBlank(fromOwner) ? fromOwner : teamId;
    }

    private static boolean matchesTeamFilter(String filter, String teamId, String teamName, String ownerName) {
        String q = filter.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) {
            return true;
        }
        return safeStr(teamId).toLowerCase(Locale.ROOT).contains(q)
            || safeStr(teamName).toLowerCase(Locale.ROOT).contains(q)
            || safeStr(ownerName).toLowerCase(Locale.ROOT).contains(q);
    }

    private static long clampBigToLong(BigInteger bi) {
        if (bi == null) {
            return 0L;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            return Long.MAX_VALUE;
        }
        if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0) {
            return Long.MIN_VALUE;
        }
        return bi.longValue();
    }

    private static long saturatingAdd(long a, long b) {
        long r = a + b;
        if (((a ^ r) & (b ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    private static long saturatingSub(long a, long b) {
        long r = a - b;
        if (((a ^ b) & (a ^ r)) < 0L) {
            return a >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
        }
        return r;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }
}
