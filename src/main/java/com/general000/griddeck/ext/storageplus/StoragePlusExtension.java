package com.general000.griddeck.ext.storageplus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.AccessMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.util.JsonParams;
import com.general000.griddeck.ext.storageplus.bridge.FunctionalStorageBridge;
import com.general000.griddeck.ext.storageplus.bridge.InfinityCellBridge;
import com.general000.griddeck.ext.storageplus.bridge.PatternGenBridge;
import com.general000.griddeck.ext.storageplus.bridge.StoragePlusModProbe;
import com.general000.griddeck.ext.storageplus.bridge.WtctAe2ThingBridge;
import com.google.gson.JsonObject;

/**
 * {@code ext.storage_plus} — AE2 &amp; Storage Expansion Combo Extension.
 * <p>
 * Activates with OR semantics ({@link #matchAnyRequiredMod()} {@code == true}) whenever ANY of
 * {@code functionalstorage}, {@code ae2patterngen}, {@code aeinfinitycell}, {@code ae2thing}, or
 * {@code wtct} is loaded. Dynamically exposes panels, capabilities, bridge health entries, and
 * pure-reflection WS RPC endpoints with explicit {@link AccessMode} and strict multiplayer isolation.
 */
public final class StoragePlusExtension implements GridDeckExtension {

    public static final String EXT_ID = "storage_plus";
    public static final String PANEL_DRAWERS = "storage_plus.drawers";

    public static final String CAP_FUNCTIONALSTORAGE = "ext.storage_plus.functionalstorage";
    public static final String CAP_PATTERNGEN = "ext.storage_plus.patterngen";
    public static final String CAP_INFINITYCELL = "ext.storage_plus.infinitycell";
    public static final String CAP_WIRELESS = "ext.storage_plus.wireless";

    public static final String DAT_AUDIT_TASK_ID = "storageplus_infinity_dat_audit";
    private static final long DAT_AUDIT_PERIOD_MS = 30_000L;
    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;

    private final StoragePlusModProbe modProbe;

    private volatile GridDeckContext ctx;
    private volatile FunctionalStorageBridge functionalBridge;
    private volatile PatternGenBridge patternGenBridge;
    private volatile InfinityCellBridge infinityBridge;
    private volatile WtctAe2ThingBridge wtctBridge;

    /** Default no-arg constructor required by {@link java.util.ServiceLoader}. */
    public StoragePlusExtension() {
        this(new StoragePlusModProbe());
    }

    /** Package-private constructor for unit tests injecting deterministic mod presence. */
    StoragePlusExtension(StoragePlusModProbe modProbe) {
        this.modProbe = modProbe != null ? modProbe : new StoragePlusModProbe();
    }

    @Override
    public String id() {
        return EXT_ID;
    }

    @Override
    public String displayName() {
        return "抽屉与 AE2 仓储拓展";
    }

    @Override
    public String version() {
        return "2.6.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> requiredMods() {
        return StoragePlusModProbe.ALL_REQUIRED_MODS;
    }

    @Override
    public boolean matchAnyRequiredMod() {
        return true;
    }

    @Override
    public Set<String> providedPanels() {
        if (modProbe.isModLoaded(StoragePlusModProbe.MOD_FUNCTIONALSTORAGE)) {
            return Collections.singleton(PANEL_DRAWERS);
        }
        return Collections.emptySet();
    }

    @Override
    public Set<String> capabilities() {
        Set<String> caps = new LinkedHashSet<String>();
        boolean fs = modProbe.isModLoaded(StoragePlusModProbe.MOD_FUNCTIONALSTORAGE);
        boolean pg = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2PATTERNGEN);
        boolean inf = modProbe.isModLoaded(StoragePlusModProbe.MOD_AEINFINITYCELL);
        boolean ae2t = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2THING);
        boolean wtct = modProbe.isModLoaded(StoragePlusModProbe.MOD_WTCT);

        if (fs) {
            caps.add(CAP_FUNCTIONALSTORAGE);
        }
        if (pg) {
            caps.add(CAP_PATTERNGEN);
        }
        if (inf || ae2t) {
            caps.add(CAP_INFINITYCELL);
        }
        if (wtct || ae2t) {
            caps.add(CAP_WIRELESS);
        }
        return Collections.unmodifiableSet(caps);
    }

    @Override
    public void onEnable(GridDeckContext context) {
        this.ctx = context;
        this.functionalBridge = new FunctionalStorageBridge(modProbe, context.assets(), context.logger());
        this.patternGenBridge = new PatternGenBridge(modProbe, context.assets(), context.logger());
        this.infinityBridge = new InfinityCellBridge(modProbe, context.logger());
        this.wtctBridge = new WtctAe2ThingBridge(modProbe, context.logger());

        reportSubModHealth(context);

        // Offload InfinityCell .dat GZIP audit completely off the Minecraft main thread
        if (modProbe.isModLoaded(StoragePlusModProbe.MOD_AEINFINITYCELL)) {
            long periodMs = Math.max(DAT_AUDIT_PERIOD_MS, context.scanCadenceMs());
            context.scheduleAsync(DAT_AUDIT_TASK_ID, () -> {
                InfinityCellBridge ib = this.infinityBridge;
                if (ib != null && !context.isScanningPaused()) {
                    ib.refreshDatAuditAsync();
                }
            }, periodMs);
        }

        // 1. ext.storage_plus.drawers
        context.registerHandler("drawers", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            final FunctionalStorageBridge bridge = this.functionalBridge;
            if (bridge == null) {
                throw new IllegalStateException("FunctionalStorage bridge not initialized");
            }
            long t0 = System.nanoTime();
            Map<String, Object> raw = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanDrawers();
                }
            });
            Map<String, Object> res = op
                ? raw
                : filterDrawersForOwner(raw, resolveEffectiveOwner(context, sid, user));
            context.recordStageTiming("snapshot", "storage_plus.drawers", System.nanoTime() - t0);
            return res;
        });

        // 2. ext.storage_plus.drawer.lock (owner or OP write + strict ownership check + audit)
        context.registerHandler("drawer.lock", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (isGuestSession(context, sid)) {
                context.recordAudit("ext", safeActor(user), "storage_plus.drawer.lock.denied", "guest", "guest_session");
                throw new SecurityException("访客只读会话不允许锁定或解锁抽屉");
            }
            if (!op && (user == null || user.trim().isEmpty())) {
                context.recordAudit("ext", "unknown", "storage_plus.drawer.lock.denied", "unauth", "unauthenticated");
                throw new SecurityException("未认证会话不允许锁定或解锁抽屉");
            }
            JsonObject obj = JsonParams.asObj(payload);
            Integer dimObj = JsonParams.optInt(obj, "dim");
            Integer xObj = JsonParams.optInt(obj, "x");
            Integer yObj = JsonParams.optInt(obj, "y");
            Integer zObj = JsonParams.optInt(obj, "z");
            Boolean lockedObj = JsonParams.optBool(obj, "locked");
            if (dimObj == null || xObj == null || yObj == null || zObj == null || lockedObj == null) {
                throw new IllegalArgumentException("缺少必要参数: dim, x, y, z, locked");
            }
            final int dim = dimObj.intValue();
            final int x = xObj.intValue();
            final int y = yObj.intValue();
            final int z = zObj.intValue();
            final boolean locked = lockedObj.booleanValue();
            final String coord = "D" + dim + "(" + x + "," + y + "," + z + ")";
            final FunctionalStorageBridge bridge = this.functionalBridge;

            try {
                Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                    @Override
                    public Map<String, Object> call() {
                        return bridge.setDrawerLocked(dim, x, y, z, locked, user, op);
                    }
                });
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.drawer.lock",
                    coord,
                    "locked=" + locked + ", ok=" + res.get("ok") + ", msg=" + safeStr(res.get("message")));
                return res;
            } catch (Exception e) {
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.drawer.lock",
                    coord,
                    "locked=" + locked + ", ok=false, error=" + safeStr(e.getMessage()));
                throw e;
            }
        });

        // 3. ext.storage_plus.patterngen.status (non-OP forbidden from querying arbitrary playerUuid)
        context.registerHandler("patterngen.status", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            JsonObject obj = JsonParams.asObj(payload);
            final int page = JsonParams.intVal(obj, "page", 1);
            final int pageSize = JsonParams.intVal(obj, "pageSize", PatternGenBridge.DEFAULT_PAGE_SIZE);
            final String requestedUuid = JsonParams.str(obj, "playerUuid");
            final String effectiveUser = op ? user : resolveEffectiveOwner(context, sid, user);
            if (!op && requestedUuid != null && !requestedUuid.trim().isEmpty()) {
                context.recordAudit("ext", safeActor(user), "storage_plus.patterngen.status.denied",
                    requestedUuid.trim(), "non_op_arbitrary_playerUuid");
                throw new SecurityException("非管理员禁止指定其他玩家的 playerUuid");
            }
            final String effectivePlayerUuid = op ? requestedUuid : null;
            final PatternGenBridge bridge = this.patternGenBridge;
            long t0 = System.nanoTime();
            Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.readStatus(effectiveUser, effectivePlayerUuid, page, pageSize);
                }
            });
            context.recordStageTiming("snapshot", "storage_plus.patterngen", System.nanoTime() - t0);
            return res;
        });

        // 4. ext.storage_plus.patterngen.generate (non-guest write + strict token regex + max 64 cap + audit)
        context.registerHandler("patterngen.generate", AccessMode.WRITE_OWNER, (sid, user, op, payload) -> {
            if (isGuestSession(context, sid)) {
                context.recordAudit("ext", safeActor(user), "storage_plus.patterngen.generate.denied", "guest", "guest_session");
                throw new SecurityException("访客只读会话不允许批量生成样板");
            }
            if (!op && (user == null || user.trim().isEmpty())) {
                context.recordAudit("ext", "unknown", "storage_plus.patterngen.generate.denied", "unauth", "unauthenticated");
                throw new SecurityException("未认证会话不允许批量生成样板");
            }
            JsonObject obj = JsonParams.asObj(payload);
            final String cleanRecipeMap = PatternGenBridge.validateStrictToken(
                "recipeMap", JsonParams.str(obj, "recipeMap"), true);
            final String cleanQuery = PatternGenBridge.validateStrictToken(
                "query", JsonParams.str(obj, "query"), false);
            final int requested = JsonParams.intVal(obj, "limit", 16);
            final int clampedLimit = Math.max(1, Math.min(PatternGenBridge.MAX_GENERATE_LIMIT, requested));
            final PatternGenBridge bridge = this.patternGenBridge;

            try {
                Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                    @Override
                    public Map<String, Object> call() {
                        return bridge.generatePatterns(user, cleanRecipeMap, cleanQuery, clampedLimit);
                    }
                });
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.patterngen.generate",
                    cleanRecipeMap,
                    "query=" + cleanQuery + ", limit=" + clampedLimit + ", ok=" + res.get("ok")
                        + ", generated=" + res.get("generated") + ", msg=" + safeStr(res.get("message")));
                return res;
            } catch (Exception e) {
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.patterngen.generate",
                    cleanRecipeMap,
                    "query=" + cleanQuery + ", limit=" + clampedLimit + ", ok=false, error=" + safeStr(e.getMessage()));
                throw e;
            }
        });

        // 5. ext.storage_plus.infinity (strict isolation for non-OP; zero .dat I/O on main thread)
        context.registerHandler("infinity", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            final InfinityCellBridge bridge = this.infinityBridge;
            long t0 = System.nanoTime();
            Map<String, Object> raw = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanInfinityAndDisks();
                }
            });
            Map<String, Object> res = op
                ? raw
                : filterInfinityForOwner(raw, resolveEffectiveOwner(context, sid, user));
            context.recordStageTiming("snapshot", "storage_plus.infinity", System.nanoTime() - t0);
            return res;
        });

        // 6. ext.storage_plus.wireless (strict isolation for non-OP, esp. private overt==false NetHubs)
        context.registerHandler("wireless", AccessMode.READ_ONLY, (sid, user, op, payload) -> {
            final WtctAe2ThingBridge bridge = this.wtctBridge;
            long t0 = System.nanoTime();
            Map<String, Object> raw = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanWirelessAndDebug();
                }
            });
            Map<String, Object> res = op
                ? raw
                : filterWirelessForOwner(raw, resolveEffectiveOwner(context, sid, user));
            context.recordStageTiming("snapshot", "storage_plus.wireless", System.nanoTime() - t0);
            return res;
        });
    }

    @Override
    public void onDisable() {
        GridDeckContext c = this.ctx;
        if (c != null) {
            c.cancelTask(DAT_AUDIT_TASK_ID);
            this.ctx = null;
        }
        this.functionalBridge = null;
        this.patternGenBridge = null;
        this.infinityBridge = null;
        this.wtctBridge = null;
    }

    // ---- Strict Read Isolation Filters (package-private for unit tests) ----

    static Map<String, Object> filterDrawersForOwner(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) return new LinkedHashMap<String, Object>();
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        out.put("controllers", filterMapListByKey(raw.get("controllers"), "owner", effectiveOwner));
        out.put("adaptiveMatrices", filterMapListByKey(raw.get("adaptiveMatrices"), "owner", effectiveOwner));
        out.put("drawers", filterMapListByKey(raw.get("drawers"), "owner", effectiveOwner));
        out.put("enderFrequencies", filterMapListByKey(raw.get("enderFrequencies"), "owner", effectiveOwner));
        return out;
    }

    static Map<String, Object> filterInfinityForOwner(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) return new LinkedHashMap<String, Object>();
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        List<Map<String, Object>> cells = filterMapListByKey(raw.get("infinityCells"), "owner", effectiveOwner);
        List<Map<String, Object>> disks = filterMapListByKey(raw.get("ae2ThingDisks"), "owner", effectiveOwner);
        int mounted = 0;
        int orphan = 0;
        long totalBytes = 0L;
        for (int i = 0; i < cells.size(); i++) {
            Map<String, Object> c = cells.get(i);
            if (StoragePlusModProbe.asBool(c.get("mounted"), false)) mounted++;
            else orphan++;
            totalBytes += StoragePlusModProbe.asLong(c.get("fileBytes"), 0L);
        }
        out.put("infinityCells", cells);
        out.put("mountedCount", Integer.valueOf(mounted));
        out.put("orphanCount", Integer.valueOf(orphan));
        out.put("totalFileBytes", Long.valueOf(totalBytes));
        out.put("ae2ThingDisks", disks);
        out.put("ae2ThingGridCount", Integer.valueOf(0));
        return out;
    }

    static Map<String, Object> filterWirelessForOwner(Map<String, Object> raw, String effectiveOwner) {
        if (raw == null) return new LinkedHashMap<String, Object>();
        Map<String, Object> out = new LinkedHashMap<String, Object>(raw);
        out.put("netHubs", filterMapListByKey(raw.get("netHubs"), "owner", effectiveOwner));
        out.put("wirelessDistributors", filterMapListByKey(raw.get("wirelessDistributors"), "owner", effectiveOwner));
        out.put("debugHistory", filterMapListByKey(raw.get("debugHistory"), "player", effectiveOwner));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filterMapListByKey(Object listObj, String key, String effectiveOwner) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (!(listObj instanceof List) || effectiveOwner == null || effectiveOwner.trim().isEmpty()) {
            return out;
        }
        String target = effectiveOwner.trim();
        List<?> raw = (List<?>) listObj;
        for (int i = 0; i < raw.size(); i++) {
            Object item = raw.get(i);
            if (item instanceof Map) {
                Map<String, Object> row = (Map<String, Object>) item;
                Object val = row.get(key);
                if (val != null && target.equalsIgnoreCase(String.valueOf(val).trim())) {
                    out.add(row);
                }
            }
        }
        return out;
    }

    // ---- Health Reporting ----

    private void reportSubModHealth(GridDeckContext context) {
        context.reportBridgeHealth(
            StoragePlusModProbe.MOD_FUNCTIONALSTORAGE,
            functionalBridge.getHealthStatus(),
            functionalBridge.getDetectedVersion(),
            functionalBridge.getHealthDetail());

        context.reportBridgeHealth(
            StoragePlusModProbe.MOD_AE2PATTERNGEN,
            patternGenBridge.getHealthStatus(),
            patternGenBridge.getDetectedVersion(),
            patternGenBridge.getHealthDetail());

        context.reportBridgeHealth(
            StoragePlusModProbe.MOD_AEINFINITYCELL,
            infinityBridge.getInfinityHealthStatus(),
            infinityBridge.getInfinityDetectedVersion(),
            infinityBridge.getInfinityHealthDetail());

        boolean ae2tLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2THING);
        String ae2tStatus;
        String ae2tDetail;
        if (!ae2tLoaded) {
            ae2tStatus = "SKIPPED";
            ae2tDetail = "ae2thing not loaded";
        } else {
            boolean storageOk = infinityBridge.isAe2ThingStorageAvailable();
            boolean wirelessOk = wtctBridge.isAe2ThingWirelessAvailable();
            if (storageOk || wirelessOk) {
                ae2tStatus = "ACTIVE";
                ae2tDetail = "AE2thing reflection active (storageManager=" + storageOk + ", wirelessDebug=" + wirelessOk + ")";
            } else {
                ae2tStatus = "FALLBACK";
                ae2tDetail = "ae2thing loaded, running fallback tile/storage probe";
            }
        }
        context.reportBridgeHealth(
            StoragePlusModProbe.MOD_AE2THING,
            ae2tStatus,
            modProbe.detectModVersion(StoragePlusModProbe.MOD_AE2THING),
            ae2tDetail);

        context.reportBridgeHealth(
            StoragePlusModProbe.MOD_WTCT,
            wtctBridge.getWtctHealthStatus(),
            wtctBridge.getWtctDetectedVersion(),
            wtctBridge.getWtctHealthDetail());
    }

    // ---- Helpers ----

    private static <T> T runMain(GridDeckContext context, Callable<T> task) throws Exception {
        try {
            return context.runOnMainThread(task).get(MAIN_THREAD_TIMEOUT_SEC, TimeUnit.SECONDS);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw new RuntimeException(cause != null ? cause.getMessage() : ee.getMessage(), cause);
        }
    }

    private static boolean isGuestSession(GridDeckContext context, String sid) {
        SessionQuery sq = context != null ? context.sessions() : null;
        return sq != null && sid != null && sq.isGuest(sid);
    }

    private static String resolveEffectiveOwner(GridDeckContext context, String sid, String user) {
        SessionQuery sq = context != null ? context.sessions() : null;
        if (sq != null && sid != null && sq.isGuest(sid)) {
            String guestOwner = sq.getGuestOwner(sid);
            return guestOwner != null ? guestOwner.trim() : "";
        }
        return user != null ? user.trim() : "";
    }

    private static String safeActor(String user) {
        return (user == null || user.trim().isEmpty()) ? "unknown" : user.trim();
    }

    private static String safeStr(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
