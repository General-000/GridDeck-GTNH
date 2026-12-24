package com.general000.griddeck.ext.dh.service;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.dh.bridge.DhBridge;
import com.general000.griddeck.ext.dh.model.DhBeaconCoord;
import com.general000.griddeck.ext.dh.model.DhCommandResult;
import com.general000.griddeck.ext.dh.model.DhDimensionSqliteStat;
import com.general000.griddeck.ext.dh.model.DhOverviewSnapshot;
import com.general000.griddeck.ext.dh.model.DhPlayerSyncStat;
import com.general000.griddeck.ext.dh.model.DhSqliteSummary;
import com.general000.griddeck.ext.dh.model.DhThreadPoolStat;

/**
 * Pure-Java Distant Horizons server ops, 59-dimension SQLite disk/coverage diagnostics,
 * OP-only remote pregen controller, and strict allowlist config tuning service.
 */
public final class DhOpsService {

    public static final int MIN_PREGEN_CHUNK_RADIUS = 8;
    public static final int MAX_PREGEN_CHUNK_RADIUS = 512;
    public static final int MIN_THREADS = 1;
    public static final int MAX_THREADS = 8;
    public static final double MIN_RUN_TIME_RATIO = 0.1D;
    public static final double MAX_RUN_TIME_RATIO = 1.0D;
    public static final int MIN_PLAYER_BW = 50;
    public static final int MAX_PLAYER_BW = 5000;
    public static final int MIN_GLOBAL_BW = 0;
    public static final int MAX_GLOBAL_BW = 50000;

    public static final long SQLITE_CACHE_TTL_MS = 30_000L;
    public static final long JDBC_BUDGET_MS = 2_000L;
    private static final long FORCE_RESCAN_MIN_GAP_MS = 2_000L;
    private static final int MAX_SCAN_DEPTH = 4;
    private static final int MAX_TOTAL_BEACONS = 200;
    private static final long MAX_TOML_BYTES = 2L * 1024L * 1024L;

    public static final Set<String> ALLOWED_GENERATOR_PLANS = Collections.unmodifiableSet(
        new HashSet<String>(Arrays.asList("DISABLED", "INTERNAL_SERVER", "SURFACE")));

    public static final Set<String> ALLOWED_CONFIG_KEYS = Collections.unmodifiableSet(
        new HashSet<String>(Arrays.asList(
            "numberOfThreads",
            "threadRunTimeRatio",
            "playerBandwidthLimit",
            "globalBandwidthLimit",
            "generatorPlan")));

    private static final Pattern DIM_DIR_PATTERN = Pattern.compile("^DIM(-?\\d+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SAFE_DIM_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_:\\-]{1,64}$");

    private static final Map<Integer, String> GTNH_DIM_NAMES = buildGtnhDimNames();

    private final GridDeckContext ctx;
    private final DhBridge bridge;

    private final AtomicReference<DhSqliteSummary> cachedSqlite = new AtomicReference<DhSqliteSummary>();
    private final AtomicBoolean refreshRequested = new AtomicBoolean(false);
    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private volatile boolean asyncWorkerEnabled = false;
    private volatile long lastClientTouchMs = 0L;

    public DhOpsService(GridDeckContext ctx, DhBridge bridge) {
        this.ctx = ctx;
        this.bridge = bridge;
    }

    /** Enables cooperation with {@code ctx.scheduleAsync("dh_sqlite_refresh", ...)}. */
    public void setAsyncWorkerEnabled(boolean enabled) {
        this.asyncWorkerEnabled = enabled;
    }

    /**
     * Strict OP-only and non-guest guard invoked at the entry of EVERY {@code ext.dh.*} RPC.
     * Uses real {@link SessionQuery#isGuest(String)} instead of username-prefix heuristics.
     */
    public void requireOp(String sessionId, String username, boolean op) {
        String actor = (username == null || username.trim().isEmpty()) ? "unknown" : username.trim();
        SessionQuery sq = ctx != null ? ctx.sessions() : null;
        if (sq != null && sessionId != null && !sessionId.trim().isEmpty()) {
            if (sq.isGuest(sessionId)) {
                if (ctx != null) {
                    ctx.recordAudit("admin", actor, "dh.denied", "session", "guest_session");
                }
                throw new SecurityException("Guest sessions are not permitted to access Distant Horizons ops");
            }
            if (sq.isSessionConnected(sessionId) && !sq.isOp(sessionId)) {
                if (ctx != null) {
                    ctx.recordAudit("admin", actor, "dh.denied", "session", "session_not_op");
                }
                throw new SecurityException("Current session does not hold OP privileges");
            }
        }
        if (!op) {
            if (ctx != null) {
                ctx.recordAudit("admin", actor, "dh.denied", "op", "non_op");
            }
            throw new SecurityException("Distant Horizons ops require OP permission");
        }
        if (username == null || username.trim().isEmpty()) {
            if (ctx != null) {
                ctx.recordAudit("admin", actor, "dh.denied", "auth", "empty_username");
            }
            throw new SecurityException("Unauthenticated sessions are not permitted to access Distant Horizons ops");
        }
    }

    /**
     * Captures live Distant Horizons thread pools, chunk update queue, pregen state,
     * online player LOD sync on the Minecraft server main thread, plus safe fields from
     * {@code config/DistantHorizons.toml}.
     */
    public Map<String, Object> getOverview(String sessionId, String username, boolean op) {
        requireOp(sessionId, username, op);
        long t0 = System.nanoTime();
        DhOverviewSnapshot snap;
        if (bridge == null) {
            snap = new DhOverviewSnapshot();
        } else if (ctx != null) {
            try {
                snap = ctx.runOnMainThread(() -> bridge.captureOverview()).get(4L, TimeUnit.SECONDS);
            } catch (Exception e) {
                String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                if (ctx.logger() != null) {
                    ctx.logger().warn("[ext.dh] Main-thread captureOverview failed: {}", err);
                }
                Map<String, Object> degraded = new LinkedHashMap<String, Object>();
                degraded.put("ok", Boolean.FALSE);
                degraded.put("degraded", Boolean.TRUE);
                degraded.put("error", "Main-thread DH overview capture failed: " + err);
                degraded.put("available", Boolean.valueOf(bridge.isDhAvailable()));
                degraded.put("healthStatus", bridge.getHealthStatus());
                degraded.put("detectedVersion", bridge.getDetectedVersion());
                degraded.put("sampledAt", Long.valueOf(System.currentTimeMillis()));
                return degraded;
            }
        } else {
            snap = bridge.captureOverview();
        }
        if (snap == null) {
            snap = new DhOverviewSnapshot();
        }
        Map<String, Object> cfgMap = parseDhConfigToml(resolveConfigFile());

        int sharedBw = snap.sharedBandwidthLimitKBps;
        if (sharedBw <= 0) {
            int pBw = optIntFromMap(cfgMap, "playerBandwidthLimit", 0);
            int gBw = optIntFromMap(cfgMap, "globalBandwidthLimit", 0);
            if (gBw > 0) {
                int divisor = Math.max(1, snap.connectedPlayerCount);
                int share = gBw / divisor;
                sharedBw = pBw > 0 ? Math.min(pBw, share) : share;
            } else if (pBw > 0) {
                sharedBw = pBw;
            }
        }

        Map<String, Object> worldMap = new LinkedHashMap<String, Object>();
        worldMap.put("serverWorldLoaded", Boolean.valueOf(snap.serverWorldLoaded));
        worldMap.put("loadedLevelCount", Integer.valueOf(Math.max(0, snap.loadedLevelCount)));
        worldMap.put("loadedLevels", new ArrayList<String>(snap.loadedLevels));
        worldMap.put("chunkUpdateQueuedCount", Integer.valueOf(snap.chunkUpdateQueuedCount));

        List<Map<String, Object>> pools = new ArrayList<Map<String, Object>>(snap.threadPools.size());
        for (int i = 0; i < snap.threadPools.size(); i++) {
            DhThreadPoolStat ps = snap.threadPools.get(i);
            if (ps != null) {
                pools.add(ps.toMap());
            }
        }

        List<Map<String, Object>> playerRows = new ArrayList<Map<String, Object>>(snap.players.size());
        for (int i = 0; i < snap.players.size(); i++) {
            DhPlayerSyncStat pl = snap.players.get(i);
            if (pl != null) {
                playerRows.add(pl.toMap());
            }
        }
        Map<String, Object> playersMap = new LinkedHashMap<String, Object>();
        playersMap.put("available", Boolean.valueOf(snap.playersAvailable));
        playersMap.put("connectedCount", Integer.valueOf(Math.max(0, snap.connectedPlayerCount)));
        playersMap.put("readyCount", Integer.valueOf(Math.max(0, snap.readyPlayerCount)));
        playersMap.put("sharedBandwidthLimitKBps", Integer.valueOf(Math.max(0, sharedBw)));
        playersMap.put("entries", playerRows);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.TRUE);
        out.put("available", Boolean.valueOf(snap.available));
        out.put("healthStatus", bridge != null ? bridge.getHealthStatus() : "FAILED");
        out.put("detectedVersion", bridge != null ? bridge.getDetectedVersion() : "unknown");
        out.put("healthDetail", bridge != null ? bridge.getHealthDetail() : "");
        out.put("sampledAt", Long.valueOf(System.currentTimeMillis()));
        out.put("world", worldMap);
        out.put("pregen", snap.pregen.toMap());
        out.put("threadPools", pools);
        out.put("players", playersMap);
        out.put("config", cfgMap);
        out.put("allowlist", buildAllowlistSchema());

        if (ctx != null) {
            ctx.recordStageTiming("snapshot", "dh.overview", System.nanoTime() - t0);
        }
        return out;
    }

    /**
     * Returns 30-second cached multi-dimension SQLite disk &amp; coverage diagnostics IMMEDIATELY
     * without ever blocking the Netty event loop thread. If missing or stale, flags the Core async
     * worker ({@code dh_sqlite_refresh}) and immediately returns the cached/refreshing snapshot.
     */
    public Map<String, Object> getSqliteSummary(String sessionId, String username, boolean op, boolean force)
        throws Exception {
        requireOp(sessionId, username, op);
        long now = System.currentTimeMillis();
        lastClientTouchMs = now;

        DhSqliteSummary cached = cachedSqlite.get();
        if (cached != null) {
            long ageMs = now - cached.scannedAtMs;
            if (!force && ageMs < SQLITE_CACHE_TTL_MS) {
                Map<String, Object> m = cached.toMap(true, SQLITE_CACHE_TTL_MS);
                m.put("refreshing", Boolean.valueOf(refreshInFlight.get()));
                return m;
            }
            if (force && ageMs < FORCE_RESCAN_MIN_GAP_MS) {
                Map<String, Object> m = cached.toMap(true, SQLITE_CACHE_TTL_MS);
                m.put("refreshing", Boolean.valueOf(refreshInFlight.get()));
                return m;
            }
        }

        // Request background refresh on Core's scheduled async worker (never block Netty 2.8s!)
        refreshRequested.set(true);

        if (cached != null) {
            Map<String, Object> m = cached.toMap(true, SQLITE_CACHE_TTL_MS);
            m.put("refreshing", Boolean.TRUE);
            return m;
        }

        DhSqliteSummary empty = new DhSqliteSummary();
        empty.scannedAtMs = 0L;
        empty.jdbcAvailable = bridge != null && bridge.isJdbcDriverAvailable();
        Map<String, Object> resp = empty.toMap(false, SQLITE_CACHE_TTL_MS);
        resp.put("refreshing", Boolean.TRUE);
        return resp;
    }

    /**
     * Invoked periodically on Core's shared async daemon pool via {@code ctx.scheduleAsync}.
     * Zero-work no-op when idle.
     */
    public void runScheduledSqliteRefreshIfNeeded() {
        if (!asyncWorkerEnabled) {
            return;
        }
        long now = System.currentTimeMillis();
        DhSqliteSummary cached = cachedSqlite.get();
        boolean paused = ctx != null && ctx.isScanningPaused();
        boolean staleWhileWatched = !paused
            && cached != null
            && (now - lastClientTouchMs) < 120_000L
            && (now - cached.scannedAtMs) >= SQLITE_CACHE_TTL_MS;
        if (!refreshRequested.get() && !staleWhileWatched) {
            return;
        }
        executeScanAndPublish();
    }

    /** Invalidates the 30-second SQLite diagnostics cache (used by {@code ops.refresh}). */
    public void invalidateSqliteCache() {
        cachedSqlite.set(null);
    }

    /**
     * Executes validated OP-only {@code /dh pregen start <dim> <x> <z> <chunkRadius>} with radius clamped to 8..512.
     */
    public Map<String, Object> startPregen(String sessionId, String username, boolean op,
        String rawDimension, int x, int z, int rawChunkRadius) throws Exception {
        requireOp(sessionId, username, op);
        String dimToken = validateDimensionToken(rawDimension);
        validateCoordinate("x", x);
        validateCoordinate("z", z);
        int clampedRadius = clampChunkRadius(rawChunkRadius);

        final String actor = normalizeActor(username);
        final String command = "dh pregen start " + dimToken + " " + x + " " + z + " " + clampedRadius;
        DhCommandResult cmdRes = runBridgeCommand(actor, command);

        String target = "dim=" + dimToken + " (" + x + "," + z + ") r=" + clampedRadius;
        String details = "cmd=/" + command + " ok=" + cmdRes.ok + " out=" + cmdRes.outputPreview();
        if (ctx != null) {
            ctx.recordAudit("admin", actor, "dh.pregen.start", target, details);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(cmdRes.ok));
        out.put("action", "pregen.start");
        out.put("dimension", dimToken);
        out.put("x", Integer.valueOf(x));
        out.put("z", Integer.valueOf(z));
        out.put("requestedChunkRadius", Integer.valueOf(rawChunkRadius));
        out.put("chunkRadius", Integer.valueOf(clampedRadius));
        out.put("clamped", Boolean.valueOf(clampedRadius != rawChunkRadius));
        out.put("command", "/" + command);
        out.put("resultCount", Integer.valueOf(cmdRes.resultCount));
        out.put("lines", new ArrayList<String>(cmdRes.lines));
        if (!cmdRes.ok && cmdRes.errorMessage != null && !cmdRes.errorMessage.isEmpty()) {
            out.put("error", cmdRes.errorMessage);
        }
        out.put("message", cmdRes.ok
            ? ("已下发远程预生成指令: /" + command)
            : ("预生成指令执行失败: " + cmdRes.outputPreview()));
        return out;
    }

    /**
     * Executes OP-only {@code /dh pregen stop}.
     */
    public Map<String, Object> stopPregen(String sessionId, String username, boolean op) throws Exception {
        requireOp(sessionId, username, op);
        final String actor = normalizeActor(username);
        final String command = "dh pregen stop";
        DhCommandResult cmdRes = runBridgeCommand(actor, command);

        String details = "cmd=/" + command + " ok=" + cmdRes.ok + " out=" + cmdRes.outputPreview();
        if (ctx != null) {
            ctx.recordAudit("admin", actor, "dh.pregen.stop", "pregen", details);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(cmdRes.ok));
        out.put("action", "pregen.stop");
        out.put("command", "/" + command);
        out.put("resultCount", Integer.valueOf(cmdRes.resultCount));
        out.put("lines", new ArrayList<String>(cmdRes.lines));
        if (!cmdRes.ok && cmdRes.errorMessage != null && !cmdRes.errorMessage.isEmpty()) {
            out.put("error", cmdRes.errorMessage);
        }
        out.put("message", cmdRes.ok
            ? "已下发停止预生成指令: /dh pregen stop"
            : ("停止预生成执行失败: " + cmdRes.outputPreview()));
        return out;
    }

    /**
     * Executes OP-only {@code /dh config <allowedKey> <value>} strictly checked against the 5-key safe allowlist.
     */
    public Map<String, Object> setConfig(String sessionId, String username, boolean op,
        String key, String rawValue) throws Exception {
        requireOp(sessionId, username, op);
        ValidatedConfigEntry validated = validateConfigEntry(key, rawValue);

        final String actor = normalizeActor(username);
        final String command = "dh config " + validated.key + " " + validated.value;
        DhCommandResult cmdRes = runBridgeCommand(actor, command);

        String details = "value=" + validated.value + " cmd=/" + command
            + " ok=" + cmdRes.ok + " out=" + cmdRes.outputPreview();
        if (ctx != null) {
            ctx.recordAudit("admin", actor, "dh.config.set", validated.key, details);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.valueOf(cmdRes.ok));
        out.put("action", "config.set");
        out.put("key", validated.key);
        out.put("value", validated.value);
        out.put("command", "/" + command);
        out.put("resultCount", Integer.valueOf(cmdRes.resultCount));
        out.put("lines", new ArrayList<String>(cmdRes.lines));
        if (!cmdRes.ok && cmdRes.errorMessage != null && !cmdRes.errorMessage.isEmpty()) {
            out.put("error", cmdRes.errorMessage);
        }
        out.put("message", cmdRes.ok
            ? ("已应用安全配置: /" + command)
            : ("配置修改失败: " + cmdRes.outputPreview()));
        return out;
    }

    // ---- Pure-Java Validation & Parsing Helpers (Directly Unit-Testable) ----

    public static final class ValidatedConfigEntry {
        public final String key;
        public final String value;

        public ValidatedConfigEntry(String key, String value) {
            this.key = key;
            this.value = value;
        }
    }

    /** Clamps pregen chunk radius strictly into {@code [8, 512]}. */
    public static int clampChunkRadius(int rawRadius) {
        if (rawRadius < MIN_PREGEN_CHUNK_RADIUS) {
            return MIN_PREGEN_CHUNK_RADIUS;
        }
        if (rawRadius > MAX_PREGEN_CHUNK_RADIUS) {
            return MAX_PREGEN_CHUNK_RADIUS;
        }
        return rawRadius;
    }

    /**
     * Validates a Distant Horizons dimension argument to prevent command injection.
     */
    public static String validateDimensionToken(String rawDimension) {
        if (rawDimension == null || rawDimension.trim().isEmpty()) {
            throw new IllegalArgumentException("dimension is required");
        }
        String trimmed = rawDimension.trim();
        if (!SAFE_DIM_TOKEN_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid dimension identifier: " + trimmed);
        }
        // If purely numeric, enforce reasonable bounds
        if (trimmed.matches("^-?\\d+$")) {
            try {
                int dim = Integer.parseInt(trimmed);
                if (dim < -100_000 || dim > 100_000) {
                    throw new IllegalArgumentException("Dimension ID out of bounds: " + dim);
                }
                return Integer.toString(dim);
            } catch (NumberFormatException nfe) {
                throw new IllegalArgumentException("Dimension ID out of bounds: " + trimmed);
            }
        }
        return trimmed;
    }

    public static void validateCoordinate(String axis, int value) {
        if (value < -30_000_000 || value > 30_000_000) {
            throw new IllegalArgumentException("Coordinate " + axis + " out of Minecraft world bounds: " + value);
        }
    }

    /**
     * Validates {@code /dh config <key> <value>} strictly against the 5-key allowlist and range/enum constraints.
     */
    public static ValidatedConfigEntry validateConfigEntry(String rawKey, String rawValue) {
        if (rawKey == null || rawKey.trim().isEmpty()) {
            throw new IllegalArgumentException("Config key is required");
        }
        if (rawValue == null || rawValue.trim().isEmpty()) {
            throw new IllegalArgumentException("Config value is required");
        }
        String key = rawKey.trim();
        String val = rawValue.trim();

        if (!ALLOWED_CONFIG_KEYS.contains(key)) {
            throw new IllegalArgumentException("Config key not in safe allowlist: " + key);
        }

        if ("numberOfThreads".equals(key)) {
            int n = parseStrictInt(key, val);
            if (n < MIN_THREADS || n > MAX_THREADS) {
                throw new IllegalArgumentException(
                    "numberOfThreads must be between " + MIN_THREADS + " and " + MAX_THREADS + " (got " + n + ")");
            }
            return new ValidatedConfigEntry(key, Integer.toString(n));
        }

        if ("threadRunTimeRatio".equals(key)) {
            double d = parseStrictDouble(key, val);
            if (d < MIN_RUN_TIME_RATIO || d > MAX_RUN_TIME_RATIO) {
                throw new IllegalArgumentException(
                    "threadRunTimeRatio must be between 0.1 and 1.0 (got " + val + ")");
            }
            double rounded = Math.round(d * 100.0D) / 100.0D;
            String formatted = String.format(Locale.ROOT, "%.2f", Double.valueOf(rounded));
            if (formatted.endsWith("0") && !formatted.endsWith(".0")) {
                formatted = formatted.substring(0, formatted.length() - 1);
            }
            return new ValidatedConfigEntry(key, formatted);
        }

        if ("playerBandwidthLimit".equals(key)) {
            int n = parseStrictInt(key, val);
            if (n < MIN_PLAYER_BW || n > MAX_PLAYER_BW) {
                throw new IllegalArgumentException(
                    "playerBandwidthLimit must be between " + MIN_PLAYER_BW + " and " + MAX_PLAYER_BW
                        + " (got " + n + ")");
            }
            return new ValidatedConfigEntry(key, Integer.toString(n));
        }

        if ("globalBandwidthLimit".equals(key)) {
            int n = parseStrictInt(key, val);
            if (n < MIN_GLOBAL_BW || n > MAX_GLOBAL_BW) {
                throw new IllegalArgumentException(
                    "globalBandwidthLimit must be between " + MIN_GLOBAL_BW + " and " + MAX_GLOBAL_BW
                        + " (got " + n + ")");
            }
            return new ValidatedConfigEntry(key, Integer.toString(n));
        }

        if ("generatorPlan".equals(key)) {
            String upper = val.toUpperCase(Locale.ROOT);
            if (!ALLOWED_GENERATOR_PLANS.contains(upper)) {
                throw new IllegalArgumentException(
                    "generatorPlan must be one of DISABLED, INTERNAL_SERVER, SURFACE (got " + val + ")");
            }
            return new ValidatedConfigEntry(key, upper);
        }

        throw new IllegalArgumentException("Unsupported config key: " + key);
    }

    /**
     * Parses the 6 safe configuration fields from {@code config/DistantHorizons.toml},
     * tracking {@code [section]} headers so {@code [server.*]} and {@code [common.*]} entries
     * always take precedence over {@code [client.*]} entries.
     */
    public static Map<String, Object> parseDhConfigToml(File tomlFile) {
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        boolean found = tomlFile != null && tomlFile.isFile() && tomlFile.length() <= MAX_TOML_BYTES;
        result.put("found", Boolean.valueOf(found));
        result.put("path", "config/DistantHorizons.toml");
        result.put("numberOfThreads", null);
        result.put("threadRunTimeRatio", null);
        result.put("playerBandwidthLimit", null);
        result.put("globalBandwidthLimit", null);
        result.put("generatorPlan", null);
        result.put("limitIfServerUnhealthy", null);

        if (!found) {
            return result;
        }

        Map<String, String> rawKeys = new HashMap<String, String>();
        Map<String, Integer> keyPriorities = new HashMap<String, Integer>();
        String currentSection = "";
        try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(new FileInputStream(tomlFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String clean = stripTomlComment(line).trim();
                if (clean.isEmpty()) {
                    continue;
                }
                if (clean.startsWith("[")) {
                    int end = clean.lastIndexOf(']');
                    if (end > 1) {
                        currentSection = clean.substring(1, end).trim().toLowerCase(Locale.ROOT);
                    }
                    continue;
                }
                int eq = clean.indexOf('=');
                if (eq <= 0 || eq >= clean.length() - 1) {
                    continue;
                }
                String k = unquote(clean.substring(0, eq).trim());
                String v = unquote(clean.substring(eq + 1).trim());
                if (!k.isEmpty()) {
                    int prio = tomlSectionPriority(currentSection);
                    String lower = k.toLowerCase(Locale.ROOT);
                    Integer existingPrio = keyPriorities.get(lower);
                    if (existingPrio == null || prio >= existingPrio.intValue()) {
                        keyPriorities.put(lower, Integer.valueOf(prio));
                        rawKeys.put(k, v);
                        rawKeys.put(lower, v);
                    }
                }
            }
        } catch (Exception ignored) {
            return result;
        }

        putParsedNumberOrString(result, "numberOfThreads",
            firstPresent(rawKeys, "numberOfThreads", "numberofthreads"));
        putParsedDoubleOrString(result, "threadRunTimeRatio",
            firstPresent(rawKeys, "threadRunTimeRatio", "threadruntimeratio", "runTimeRatio", "runtimeratio"));
        putParsedNumberOrString(result, "playerBandwidthLimit",
            firstPresent(rawKeys, "playerBandwidthLimit", "playerbandwidthlimit"));
        putParsedNumberOrString(result, "globalBandwidthLimit",
            firstPresent(rawKeys, "globalBandwidthLimit", "globalbandwidthlimit"));

        String genPlan = firstPresent(rawKeys, "generatorPlan", "generatorplan",
            "distantGeneratorMode", "distantgeneratormode");
        if (genPlan != null && !genPlan.isEmpty()) {
            result.put("generatorPlan", genPlan);
        }

        String unhealthy = firstPresent(rawKeys, "limitIfServerUnhealthy", "limitifserverunhealthy");
        if (unhealthy != null && !unhealthy.isEmpty()) {
            if ("true".equalsIgnoreCase(unhealthy) || "false".equalsIgnoreCase(unhealthy)) {
                result.put("limitIfServerUnhealthy", Boolean.valueOf(Boolean.parseBoolean(unhealthy)));
            } else {
                result.put("limitIfServerUnhealthy", unhealthy);
            }
        }
        return result;
    }

    public static DhSqliteSummary scanSqliteDisk(File worldDir, DhBridge bridge, long jdbcBudgetMs) {
        return scanSqliteDisk(worldDir, bridge, null, jdbcBudgetMs);
    }

    /**
     * Pure-Java recursive scanner for {@code <worldDir>/** /data/DistantHorizons.sqlite} (and {@code -wal}/{@code -shm})
     * with pre-captured main-thread dimension names and optional read-only JDBC inspection bounded by {@code jdbcBudgetMs}.
     */
    public static DhSqliteSummary scanSqliteDisk(File worldDir, DhBridge bridge,
        Map<Integer, String> preCapturedDimNames, long jdbcBudgetMs) {
        long t0 = System.nanoTime();
        DhSqliteSummary summary = new DhSqliteSummary();
        summary.scannedAtMs = System.currentTimeMillis();
        summary.jdbcAvailable = bridge != null && bridge.isJdbcDriverAvailable();

        if (worldDir == null || !worldDir.isDirectory()) {
            summary.worldDirFound = false;
            summary.scanDurationMs = (System.nanoTime() - t0) / 1_000_000L;
            return summary;
        }
        summary.worldDirFound = true;

        List<DiscoveredDb> discovered = new ArrayList<DiscoveredDb>();
        collectSqliteFiles(worldDir, worldDir, 0, discovered);

        for (int i = 0; i < discovered.size(); i++) {
            DiscoveredDb item = discovered.get(i);
            DhDimensionSqliteStat stat = new DhDimensionSqliteStat();
            stat.dim = item.dim;
            stat.hasDimId = item.hasDimId;
            stat.folder = item.relFolder;
            stat.name = resolveDisplayDimensionName(item, preCapturedDimNames);

            File sqlite = item.sqliteFile;
            File wal = new File(item.dataDir, "DistantHorizons.sqlite-wal");
            File shm = new File(item.dataDir, "DistantHorizons.sqlite-shm");

            stat.sqliteBytes = (sqlite != null && sqlite.isFile()) ? Math.max(0L, sqlite.length()) : 0L;
            stat.walBytes = wal.isFile() ? Math.max(0L, wal.length()) : 0L;
            stat.shmBytes = shm.isFile() ? Math.max(0L, shm.length()) : 0L;
            stat.totalBytes = stat.sqliteBytes + stat.walBytes;
            long modMain = (sqlite != null && sqlite.isFile()) ? sqlite.lastModified() : 0L;
            long modWal = wal.isFile() ? wal.lastModified() : 0L;
            stat.lastModifiedMs = Math.max(modMain, modWal);
            stat.populated = stat.totalBytes > 0L;

            item.stat = stat;
            summary.dimensions.add(stat);
            summary.totalBytes += stat.totalBytes;
        }

        // Rank dimensions largest-first so the most active dimensions are always inspected first within 2s guard
        Collections.sort(discovered, new Comparator<DiscoveredDb>() {
            @Override
            public int compare(DiscoveredDb a, DiscoveredDb b) {
                int cmp = Long.compare(b.stat.totalBytes, a.stat.totalBytes);
                if (cmp != 0) {
                    return cmp;
                }
                if (a.stat.hasDimId != b.stat.hasDimId) {
                    return a.stat.hasDimId ? -1 : 1;
                }
                return Integer.compare(a.stat.dim, b.stat.dim);
            }
        });

        summary.dimensions.clear();
        long deadlineNs = System.nanoTime() + Math.max(100L, jdbcBudgetMs) * 1_000_000L;

        for (int i = 0; i < discovered.size(); i++) {
            DiscoveredDb item = discovered.get(i);
            DhDimensionSqliteStat stat = item.stat;
            if (summary.jdbcAvailable && stat.sqliteBytes > 0L && item.sqliteFile != null && item.sqliteFile.isFile()) {
                if (System.nanoTime() < deadlineNs) {
                    boolean inspected = bridge.inspectSqliteReadOnly(
                        item.sqliteFile, stat.dim, stat.name, stat,
                        summary.beacons, MAX_TOTAL_BEACONS, deadlineNs);
                    if (inspected) {
                        if (stat.fullDataRows >= 0L) {
                            summary.totalFullDataRows += stat.fullDataRows;
                        }
                        if (stat.chunkHashRows >= 0L) {
                            summary.totalChunkHashRows += stat.chunkHashRows;
                        }
                        if (stat.fullDataRows >= 0L || stat.chunkHashRows >= 0L) {
                            stat.populated = stat.fullDataRows > 0L || stat.chunkHashRows > 0L;
                        }
                    }
                } else {
                    summary.jdbcTimeBudgetReached = true;
                }
            }
            if (stat.populated) {
                summary.populatedCount++;
            }
            summary.dimensions.add(stat);
        }

        summary.dimensionCount = summary.dimensions.size();
        summary.scanDurationMs = Math.max(0L, (System.nanoTime() - t0) / 1_000_000L);
        return summary;
    }

    // ---- Internal async scan & command execution helpers ----

    private void executeScanAndPublish() {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            do {
                refreshRequested.set(false);
                // Snapshot worldDir and Forge DimensionManager names on the Minecraft main thread FIRST
                final AtomicReference<File> worldDirHolder = new AtomicReference<File>();
                final AtomicReference<Map<Integer, String>> dimNamesHolder =
                    new AtomicReference<Map<Integer, String>>(Collections.<Integer, String>emptyMap());
                if (bridge != null) {
                    if (ctx != null) {
                        try {
                            ctx.runOnMainThread(() -> {
                                worldDirHolder.set(bridge.resolveWorldDir());
                                Map<Integer, String> names = bridge.snapshotDimensionNames();
                                dimNamesHolder.set(names != null ? names : Collections.<Integer, String>emptyMap());
                                return Boolean.TRUE;
                            }).get(3L, TimeUnit.SECONDS);
                        } catch (Throwable t) {
                            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                            if (ctx.logger() != null) {
                                ctx.logger().warn("[ext.dh] Main-thread dimension snapshot failed: {}", t.getMessage());
                            }
                        }
                    } else {
                        worldDirHolder.set(bridge.resolveWorldDir());
                        Map<Integer, String> names = bridge.snapshotDimensionNames();
                        dimNamesHolder.set(names != null ? names : Collections.<Integer, String>emptyMap());
                    }
                }
                DhSqliteSummary summary = scanSqliteDisk(
                    worldDirHolder.get(), bridge, dimNamesHolder.get(), JDBC_BUDGET_MS);
                cachedSqlite.set(summary);
                if (ctx != null) {
                    ctx.recordStageTiming("snapshot", "dh.sqlite", summary.scanDurationMs * 1_000_000L);
                    ctx.recordCacheCount("sqliteDims", summary.dimensionCount);
                }
            } while (refreshRequested.getAndSet(false));
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (ctx != null && ctx.logger() != null) {
                ctx.logger().warn("[ext.dh] Async SQLite scan failed: {}", t.getMessage());
            }
        } finally {
            refreshInFlight.set(false);
        }
    }

    private DhCommandResult runBridgeCommand(final String actor, final String command) throws Exception {
        if (bridge == null) {
            DhCommandResult err = new DhCommandResult();
            err.ok = false;
            err.command = "/" + command;
            err.errorMessage = "Distant Horizons bridge unavailable";
            return err;
        }
        if (ctx != null) {
            return ctx.runOnMainThread(() -> bridge.executeServerCommand(actor, command)).get(5, TimeUnit.SECONDS);
        }
        return bridge.executeServerCommand(actor, command);
    }

    private File resolveConfigFile() {
        if (bridge != null) {
            File f = bridge.resolveConfigFile();
            if (f != null) {
                return f;
            }
        }
        if (ctx != null && ctx.dataDir() != null) {
            // dataDir is config/griddeck/ext/dh -> walk up 3 levels to config/
            File extDir = ctx.dataDir().getParentFile();
            File gdDir = extDir != null ? extDir.getParentFile() : null;
            File cfgDir = gdDir != null ? gdDir.getParentFile() : null;
            if (cfgDir != null && cfgDir.isDirectory()) {
                return new File(cfgDir, "DistantHorizons.toml");
            }
        }
        return new File("config", "DistantHorizons.toml");
    }

    // ---- Filesystem discovery helpers ----

    private static final class DiscoveredDb {
        final File dataDir;
        final File sqliteFile;
        final String relFolder;
        final boolean hasDimId;
        final int dim;
        final String fallbackLabel;
        DhDimensionSqliteStat stat;

        DiscoveredDb(File dataDir, File sqliteFile, String relFolder,
            boolean hasDimId, int dim, String fallbackLabel) {
            this.dataDir = dataDir;
            this.sqliteFile = sqliteFile;
            this.relFolder = relFolder;
            this.hasDimId = hasDimId;
            this.dim = dim;
            this.fallbackLabel = fallbackLabel;
        }
    }

    private static void collectSqliteFiles(File worldRoot, File dir, int depth, List<DiscoveredDb> out) {
        if (dir == null || !dir.isDirectory() || depth > MAX_SCAN_DEPTH || Files.isSymbolicLink(dir.toPath())) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (int i = 0; i < children.length; i++) {
            File child = children[i];
            if (!child.isDirectory() || Files.isSymbolicLink(child.toPath())) {
                continue;
            }
            String name = child.getName();
            if ("data".equalsIgnoreCase(name)) {
                File sqlite = new File(child, "DistantHorizons.sqlite");
                File wal = new File(child, "DistantHorizons.sqlite-wal");
                boolean validSqlite = sqlite.isFile() && !Files.isSymbolicLink(sqlite.toPath());
                boolean validWal = wal.isFile() && !Files.isSymbolicLink(wal.toPath());
                if (validSqlite || validWal) {
                    out.add(buildDiscoveredDb(worldRoot, child, validSqlite ? sqlite : null));
                }
                continue;
            }
            // Skip known non-dimension Minecraft data directories to keep 59-dim scans ultra-fast
            if ("region".equalsIgnoreCase(name)
                || "playerdata".equalsIgnoreCase(name)
                || "stats".equalsIgnoreCase(name)
                || "advancements".equalsIgnoreCase(name)
                || "entities".equalsIgnoreCase(name)
                || "poi".equalsIgnoreCase(name)) {
                continue;
            }
            collectSqliteFiles(worldRoot, child, depth + 1, out);
        }
    }

    private static DiscoveredDb buildDiscoveredDb(File worldRoot, File dataDir, File sqliteFile) {
        String rel = relativePath(worldRoot, dataDir);
        File parent = dataDir.getParentFile();
        if (parent != null && parent.equals(worldRoot)) {
            return new DiscoveredDb(dataDir, sqliteFile, rel, true, 0, "Overworld");
        }
        // Check ancestor directory names between dataDir and worldRoot for DIM<N>
        File cur = parent;
        while (cur != null && !cur.equals(worldRoot)) {
            Matcher m = DIM_DIR_PATTERN.matcher(cur.getName());
            if (m.matches()) {
                try {
                    int dimId = Integer.parseInt(m.group(1));
                    return new DiscoveredDb(dataDir, sqliteFile, rel, true, dimId, cur.getName());
                } catch (NumberFormatException ignored) {}
            }
            cur = cur.getParentFile();
        }
        String fallback = parent != null ? parent.getName() : rel;
        return new DiscoveredDb(dataDir, sqliteFile, rel, false, 0, fallback);
    }

    private static String resolveDisplayDimensionName(DiscoveredDb item, Map<Integer, String> preCapturedDimNames) {
        if (item.hasDimId) {
            if (preCapturedDimNames != null) {
                String liveName = preCapturedDimNames.get(Integer.valueOf(item.dim));
                if (liveName != null && !liveName.trim().isEmpty()) {
                    return liveName.trim();
                }
            }
            String known = GTNH_DIM_NAMES.get(Integer.valueOf(item.dim));
            if (known != null) {
                return known;
            }
            return "DIM " + item.dim;
        }
        return item.fallbackLabel != null && !item.fallbackLabel.isEmpty() ? item.fallbackLabel : item.relFolder;
    }

    private static int tomlSectionPriority(String sectionLower) {
        if (sectionLower == null || sectionLower.isEmpty()) {
            return 1;
        }
        if (sectionLower.startsWith("server")) {
            return 3;
        }
        if (sectionLower.startsWith("common")) {
            return 2;
        }
        if (sectionLower.startsWith("client")) {
            return 0;
        }
        return 1;
    }

    private static String relativePath(File root, File target) {
        String r = root.getAbsolutePath();
        String t = target.getAbsolutePath();
        if (t.startsWith(r)) {
            String sub = t.substring(r.length());
            while (sub.startsWith(File.separator) || sub.startsWith("/") || sub.startsWith("\\")) {
                sub = sub.substring(1);
            }
            return sub.replace('\\', '/');
        }
        return target.getName();
    }

    // ---- Static TOML & schema utilities ----

    private static String stripTomlComment(String line) {
        boolean inDouble = false;
        boolean inSingle = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"' && !inSingle && (i == 0 || line.charAt(i - 1) != '\\')) {
                inDouble = !inDouble;
            } else if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '#' && !inDouble && !inSingle) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static String unquote(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2) {
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return t.substring(1, t.length() - 1).trim();
            }
        }
        return t;
    }

    private static String firstPresent(Map<String, String> map, String... keys) {
        for (int i = 0; i < keys.length; i++) {
            String v = map.get(keys[i]);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    private static void putParsedNumberOrString(Map<String, Object> target, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        try {
            target.put(key, Integer.valueOf(Integer.parseInt(raw)));
        } catch (NumberFormatException ignored) {
            target.put(key, raw);
        }
    }

    private static void putParsedDoubleOrString(Map<String, Object> target, String key, String raw) {
        if (raw == null || raw.isEmpty()) {
            return;
        }
        try {
            double d = Double.parseDouble(raw);
            if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                target.put(key, Double.valueOf(d));
                return;
            }
        } catch (NumberFormatException ignored) {}
        target.put(key, raw);
    }

    private static int optIntFromMap(Map<String, Object> map, String key, int def) {
        Object v = map.get(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private static int parseStrictInt(String key, String raw) {
        if (!raw.matches("^-?\\d+$")) {
            throw new IllegalArgumentException(key + " requires an integer value (got '" + raw + "')");
        }
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " integer out of range: " + raw);
        }
    }

    private static double parseStrictDouble(String key, String raw) {
        try {
            double d = Double.parseDouble(raw);
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException(key + " must be a finite number");
            }
            return d;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " requires a numeric value (got '" + raw + "')");
        }
    }

    private static String normalizeActor(String username) {
        if (username == null || username.trim().isEmpty()) {
            return "OP";
        }
        return username.trim();
    }

    private static Map<String, Object> buildAllowlistSchema() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("numberOfThreads", rangeMeta("int", Integer.valueOf(MIN_THREADS), Integer.valueOf(MAX_THREADS)));
        m.put("threadRunTimeRatio", rangeMeta("double", Double.valueOf(MIN_RUN_TIME_RATIO), Double.valueOf(MAX_RUN_TIME_RATIO)));
        m.put("playerBandwidthLimit", rangeMeta("int", Integer.valueOf(MIN_PLAYER_BW), Integer.valueOf(MAX_PLAYER_BW)));
        m.put("globalBandwidthLimit", rangeMeta("int", Integer.valueOf(MIN_GLOBAL_BW), Integer.valueOf(MAX_GLOBAL_BW)));
        Map<String, Object> gen = new LinkedHashMap<String, Object>();
        gen.put("type", "enum");
        gen.put("values", Arrays.asList("DISABLED", "INTERNAL_SERVER", "SURFACE"));
        m.put("generatorPlan", gen);
        return m;
    }

    private static Map<String, Object> rangeMeta(String type, Object min, Object max) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("type", type);
        m.put("min", min);
        m.put("max", max);
        return m;
    }

    private static Map<Integer, String> buildGtnhDimNames() {
        Map<Integer, String> m = new HashMap<Integer, String>();
        m.put(Integer.valueOf(0), "Overworld");
        m.put(Integer.valueOf(-1), "Nether");
        m.put(Integer.valueOf(1), "The End");
        m.put(Integer.valueOf(7), "Twilight Forest");
        m.put(Integer.valueOf(25), "Barnarda C");
        m.put(Integer.valueOf(28), "Moon");
        m.put(Integer.valueOf(29), "Mars");
        m.put(Integer.valueOf(30), "Asteroids");
        m.put(Integer.valueOf(31), "Phobos");
        m.put(Integer.valueOf(32), "Deimos");
        m.put(Integer.valueOf(33), "Ceres");
        m.put(Integer.valueOf(35), "Europa");
        m.put(Integer.valueOf(36), "Ganymede");
        m.put(Integer.valueOf(37), "Io");
        m.put(Integer.valueOf(38), "Venus");
        m.put(Integer.valueOf(39), "Mercury");
        m.put(Integer.valueOf(40), "Callisto");
        m.put(Integer.valueOf(41), "Titan");
        m.put(Integer.valueOf(42), "Enceladus");
        m.put(Integer.valueOf(43), "Miranda");
        m.put(Integer.valueOf(44), "Oberon");
        m.put(Integer.valueOf(45), "Proteus");
        m.put(Integer.valueOf(46), "Triton");
        m.put(Integer.valueOf(47), "Pluto");
        m.put(Integer.valueOf(48), "Kuiper Belt");
        m.put(Integer.valueOf(49), "Haumea");
        m.put(Integer.valueOf(50), "Makemake");
        m.put(Integer.valueOf(63), "Ross128b");
        m.put(Integer.valueOf(64), "Ross128ba");
        m.put(Integer.valueOf(81), "Centauri Bb");
        m.put(Integer.valueOf(82), "Vega B");
        m.put(Integer.valueOf(83), "Barnarda E");
        m.put(Integer.valueOf(84), "Barnarda F");
        m.put(Integer.valueOf(85), "T Ceti E");
        m.put(Integer.valueOf(-37), "Spirit World");
        m.put(Integer.valueOf(-38), "Torment");
        m.put(Integer.valueOf(-39), "Mirror");
        m.put(Integer.valueOf(-42), "Outer Lands");
        m.put(Integer.valueOf(-100), "Deep Dark");
        m.put(Integer.valueOf(-112), "Toxic Everglades");
        m.put(Integer.valueOf(180), "Personal Dimension");
        return Collections.unmodifiableMap(m);
    }
}
