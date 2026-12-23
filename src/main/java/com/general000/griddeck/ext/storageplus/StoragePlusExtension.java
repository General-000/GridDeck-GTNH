package com.general000.griddeck.ext.storageplus;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.ext.storageplus.bridge.FunctionalStorageBridge;
import com.general000.griddeck.ext.storageplus.bridge.InfinityCellBridge;
import com.general000.griddeck.ext.storageplus.bridge.PatternGenBridge;
import com.general000.griddeck.ext.storageplus.bridge.StoragePlusModProbe;
import com.general000.griddeck.ext.storageplus.bridge.WtctAe2ThingBridge;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.storage_plus} — AE2 &amp; Storage Expansion Combo Extension.
 * <p>
 * Activates with OR semantics ({@link #matchAnyRequiredMod()} {@code == true}) whenever ANY of
 * {@code functionalstorage}, {@code ae2patterngen}, {@code aeinfinitycell}, {@code ae2thing}, or
 * {@code wtct} is loaded. Dynamically exposes panels, capabilities, bridge health entries, and
 * pure-reflection WS RPC endpoints strictly for the sub-mods present at runtime.
 */
public final class StoragePlusExtension implements GridDeckExtension {

    public static final String EXT_ID = "storage_plus";
    public static final String PANEL_DRAWERS = "storage_plus.drawers";

    public static final String CAP_FUNCTIONALSTORAGE = "ext.storage_plus.functionalstorage";
    public static final String CAP_PATTERNGEN = "ext.storage_plus.patterngen";
    public static final String CAP_INFINITYCELL = "ext.storage_plus.infinitycell";
    public static final String CAP_WIRELESS = "ext.storage_plus.wireless";

    private static final long MAIN_THREAD_TIMEOUT_SEC = 4L;

    private final StoragePlusModProbe modProbe;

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
        return "1.0.0";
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
        this.functionalBridge = new FunctionalStorageBridge(modProbe, context.assets(), context.logger());
        this.patternGenBridge = new PatternGenBridge(modProbe, context.assets(), context.logger());
        this.infinityBridge = new InfinityCellBridge(modProbe, context.logger());
        this.wtctBridge = new WtctAe2ThingBridge(modProbe, context.logger());

        reportSubModHealth(context);

        // 1. ext.storage_plus.drawers
        context.registerHandler("drawers", (sid, user, op, payload) -> {
            final FunctionalStorageBridge bridge = this.functionalBridge;
            if (bridge == null) {
                throw new IllegalStateException("FunctionalStorage bridge not initialized");
            }
            long t0 = System.nanoTime();
            Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanDrawers();
                }
            });
            context.recordStageTiming("snapshot", "storage_plus.drawers", System.nanoTime() - t0);
            return res;
        });

        // 2. ext.storage_plus.drawer.lock (non-guest write + audit)
        context.registerHandler("drawer.lock", (sid, user, op, payload) -> {
            if (isGuestSession(context, sid, user, op)) {
                throw new SecurityException("访客只读会话不允许锁定或解锁抽屉");
            }
            JsonObject obj = asObj(payload);
            if (!hasField(obj, "dim") || !hasField(obj, "x") || !hasField(obj, "y")
                || !hasField(obj, "z") || !hasField(obj, "locked")) {
                throw new IllegalArgumentException("缺少必要参数: dim, x, y, z, locked");
            }
            final int dim = intVal(obj, "dim", 0);
            final int x = intVal(obj, "x", 0);
            final int y = intVal(obj, "y", 0);
            final int z = intVal(obj, "z", 0);
            final boolean locked = boolVal(obj, "locked", true);
            final String coord = "D" + dim + "(" + x + "," + y + "," + z + ")";
            final FunctionalStorageBridge bridge = this.functionalBridge;

            try {
                Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                    @Override
                    public Map<String, Object> call() {
                        return bridge.setDrawerLocked(dim, x, y, z, locked);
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

        // 3. ext.storage_plus.patterngen.status
        context.registerHandler("patterngen.status", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            final int page = intVal(obj, "page", 1);
            final int pageSize = intVal(obj, "pageSize", PatternGenBridge.DEFAULT_PAGE_SIZE);
            final String playerUuid = str(obj, "playerUuid");
            final PatternGenBridge bridge = this.patternGenBridge;
            long t0 = System.nanoTime();
            Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.readStatus(user, playerUuid, page, pageSize);
                }
            });
            context.recordStageTiming("snapshot", "storage_plus.patterngen", System.nanoTime() - t0);
            return res;
        });

        // 4. ext.storage_plus.patterngen.generate (non-guest write + max 64 safety cap + audit)
        context.registerHandler("patterngen.generate", (sid, user, op, payload) -> {
            if (isGuestSession(context, sid, user, op)) {
                throw new SecurityException("访客只读会话不允许批量生成样板");
            }
            JsonObject obj = asObj(payload);
            final String recipeMap = str(obj, "recipeMap");
            if (recipeMap == null || recipeMap.trim().isEmpty()) {
                throw new IllegalArgumentException("缺少必要参数: recipeMap");
            }
            final String cleanRecipeMap = recipeMap.trim();
            final String query = str(obj, "query") != null ? str(obj, "query").trim() : "";
            final int requested = intVal(obj, "limit", 16);
            final int clampedLimit = Math.max(1, Math.min(PatternGenBridge.MAX_GENERATE_LIMIT, requested));
            final PatternGenBridge bridge = this.patternGenBridge;

            try {
                Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                    @Override
                    public Map<String, Object> call() {
                        return bridge.generatePatterns(user, cleanRecipeMap, query, clampedLimit);
                    }
                });
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.patterngen.generate",
                    cleanRecipeMap,
                    "query=" + query + ", limit=" + clampedLimit + ", ok=" + res.get("ok")
                        + ", generated=" + res.get("generated") + ", msg=" + safeStr(res.get("message")));
                return res;
            } catch (Exception e) {
                context.recordAudit(
                    "ext",
                    safeActor(user),
                    "storage_plus.patterngen.generate",
                    cleanRecipeMap,
                    "query=" + query + ", limit=" + clampedLimit + ", ok=false, error=" + safeStr(e.getMessage()));
                throw e;
            }
        });

        // 5. ext.storage_plus.infinity
        context.registerHandler("infinity", (sid, user, op, payload) -> {
            final InfinityCellBridge bridge = this.infinityBridge;
            long t0 = System.nanoTime();
            Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanInfinityAndDisks();
                }
            });
            context.recordStageTiming("snapshot", "storage_plus.infinity", System.nanoTime() - t0);
            return res;
        });

        // 6. ext.storage_plus.wireless
        context.registerHandler("wireless", (sid, user, op, payload) -> {
            final WtctAe2ThingBridge bridge = this.wtctBridge;
            long t0 = System.nanoTime();
            Map<String, Object> res = runMain(context, new Callable<Map<String, Object>>() {
                @Override
                public Map<String, Object> call() {
                    return bridge.scanWirelessAndDebug();
                }
            });
            context.recordStageTiming("snapshot", "storage_plus.wireless", System.nanoTime() - t0);
            return res;
        });
    }

    @Override
    public void onDisable() {
        this.functionalBridge = null;
        this.patternGenBridge = null;
        this.infinityBridge = null;
        this.wtctBridge = null;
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

        // Combined AE2thing health across StorageManager + WirelessDistributor/CraftingDebugHelper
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

    private static boolean isGuestSession(GridDeckContext context, String sid, String user, boolean op) {
        if (op) {
            return false;
        }
        if (context != null && context.sessions() != null && sid != null) {
            SessionQuery sq = context.sessions();
            try {
                Method m = sq.getClass().getMethod("isGuest", String.class);
                Object r = m.invoke(sq, sid);
                if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        if (user == null || user.trim().isEmpty()) {
            return true;
        }
        String lower = user.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("guest@") || "guest".equals(lower);
    }

    private static String safeActor(String user) {
        return (user == null || user.trim().isEmpty()) ? "unknown" : user.trim();
    }

    private static String safeStr(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static boolean hasField(JsonObject obj, String key) {
        return obj != null && obj.has(key) && !obj.get(key).isJsonNull();
    }

    private static String str(JsonObject obj, String key) {
        return hasField(obj, key) ? obj.get(key).getAsString() : null;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (!hasField(obj, key)) {
            return def;
        }
        try {
            return obj.get(key).getAsInt();
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!hasField(obj, key)) {
            return def;
        }
        try {
            return obj.get(key).getAsBoolean();
        } catch (Throwable ignored) {
            return def;
        }
    }
}
