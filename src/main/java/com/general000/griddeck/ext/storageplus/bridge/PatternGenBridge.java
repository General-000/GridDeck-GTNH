package com.general000.griddeck.ext.storageplus.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import net.minecraft.command.ICommand;
import net.minecraft.command.ICommandManager;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.ExtCommandUtil;

/**
 * Pure-reflection bridge for AE2PatternGen ({@code com.github.ae2patterngen.*}).
 * <p>
 * Reads {@code RecipeCacheService} cache state / statistics / cached recipe maps, queries per-player
 * virtual pattern HDD via {@code PatternStorage}, and safely executes bounded batch generation
 * (hard-capped at {@value #MAX_GENERATE_LIMIT} patterns per request).
 */
public final class PatternGenBridge {

    public static final int MAX_GENERATE_LIMIT = 64;
    public static final int DEFAULT_PAGE_SIZE = 36;
    public static final int MAX_PAGE_SIZE = 100;
    private static final Pattern STRICT_TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\-]{1,96}$");

    private final StoragePlusModProbe modProbe;
    private final AssetRegistry assets;
    private final Logger log;

    private final boolean modLoaded;
    private final Class<?> clsRecipeCacheService;
    private final Class<?> clsPatternStorage;
    private final Class<?> clsGeneratorService;

    public PatternGenBridge(StoragePlusModProbe modProbe, AssetRegistry assets, Logger log) {
        this.modProbe = modProbe;
        this.assets = assets;
        this.log = log;
        this.modLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_AE2PATTERNGEN);

        if (this.modLoaded) {
            this.clsRecipeCacheService = StoragePlusModProbe.findClass(
                "com.github.ae2patterngen.storage.RecipeCacheService",
                "com.github.ae2patterngen.recipe.RecipeCacheService",
                "com.github.ae2patterngen.service.RecipeCacheService",
                "com.github.ae2patterngen.cache.RecipeCacheService",
                "com.github.ae2patterngen.common.recipe.RecipeCacheService",
                "com.github.ae2patterngen.RecipeCacheService");
            this.clsPatternStorage = StoragePlusModProbe.findClass(
                "com.github.ae2patterngen.storage.PatternStorage",
                "com.github.ae2patterngen.common.storage.PatternStorage",
                "com.github.ae2patterngen.pattern.PatternStorage",
                "com.github.ae2patterngen.PatternStorage");
            this.clsGeneratorService = StoragePlusModProbe.findClass(
                "com.github.ae2patterngen.encoder.PatternEncoder",
                "com.github.ae2patterngen.service.PatternGeneratorService",
                "com.github.ae2patterngen.generator.PatternGeneratorService",
                "com.github.ae2patterngen.generator.PatternGenerator",
                "com.github.ae2patterngen.recipe.PatternGeneratorService",
                "com.github.ae2patterngen.pattern.PatternGenerator");
        } else {
            this.clsRecipeCacheService = null;
            this.clsPatternStorage = null;
            this.clsGeneratorService = null;
        }
    }

    public boolean isModLoaded() {
        return modLoaded;
    }

    public boolean isAvailable() {
        return modLoaded && (clsRecipeCacheService != null || clsPatternStorage != null);
    }

    public String getHealthStatus() {
        if (!modLoaded) {
            return "SKIPPED";
        }
        return isAvailable() ? "ACTIVE" : "FALLBACK";
    }

    public String getDetectedVersion() {
        return modProbe.detectModVersion(StoragePlusModProbe.MOD_AE2PATTERNGEN);
    }

    public String getHealthDetail() {
        if (!modLoaded) {
            return "ae2patterngen not loaded";
        }
        if (isAvailable()) {
            return "AE2PatternGen reflection active (recipeCache=" + (clsRecipeCacheService != null)
                + ", patternStorage=" + (clsPatternStorage != null)
                + ", generator=" + (clsGeneratorService != null) + ")";
        }
        return "ae2patterngen loaded, running fallback status probe";
    }

    /**
     * Reads RecipeCacheService status + per-player virtual pattern HDD summary and page.
     * Must be invoked on the server main thread.
     */
    public Map<String, Object> readStatus(String username, String explicitPlayerUuid, int page, int pageSize) {
        int safePage = Math.max(1, page);
        int safePageSize = Math.max(1, Math.min(MAX_PAGE_SIZE, pageSize > 0 ? pageSize : DEFAULT_PAGE_SIZE));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.valueOf(modLoaded));
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));
        out.put("maxGenerateLimit", Integer.valueOf(MAX_GENERATE_LIMIT));

        if (!modLoaded) {
            out.put("caching", Boolean.FALSE);
            out.put("statistics", Collections.emptyMap());
            out.put("recipeMaps", Collections.emptyList());
            out.put("playerUuid", "");
            out.put("storageSummary", Collections.emptyMap());
            out.put("page", Integer.valueOf(safePage));
            out.put("pageSize", Integer.valueOf(safePageSize));
            out.put("patterns", Collections.emptyList());
            return out;
        }

        // 1. RecipeCacheService
        boolean caching = false;
        Map<String, Object> statistics = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> recipeMaps = new ArrayList<Map<String, Object>>();

        Object cacheTarget = resolveTarget(clsRecipeCacheService);
        if (cacheTarget != null) {
            caching = StoragePlusModProbe.asBool(
                StoragePlusModProbe.invokeNoArg(cacheTarget, "isCaching", "isBuilding", "isRunning"),
                false);
            Object statsObj = StoragePlusModProbe.invokeNoArg(cacheTarget, "getStatistics", "getStats");
            if (statsObj != null) {
                extractSafeStatsMap(statsObj, statistics);
            }
            Object mapsObj = StoragePlusModProbe.invokeNoArg(cacheTarget, "getCachedRecipeMaps", "getRecipeMaps");
            if (mapsObj != null) {
                extractRecipeMaps(mapsObj, recipeMaps);
            }
        }

        out.put("caching", Boolean.valueOf(caching));
        out.put("statistics", statistics);
        out.put("recipeMaps", recipeMaps);

        // 2. PatternStorage (per-player virtual pattern HDD)
        UUID playerUuid = null;
        if (explicitPlayerUuid != null && !explicitPlayerUuid.trim().isEmpty()) {
            playerUuid = StoragePlusModProbe.resolvePlayerUuid(explicitPlayerUuid);
        }
        if (playerUuid == null && username != null && !username.trim().isEmpty()) {
            playerUuid = StoragePlusModProbe.resolvePlayerUuid(username);
        }
        out.put("playerUuid", playerUuid != null ? playerUuid.toString() : "");

        Map<String, Object> storageSummary = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> patterns = new ArrayList<Map<String, Object>>();

        Object storageTarget = resolveTarget(clsPatternStorage);
        if (storageTarget != null && playerUuid != null) {
            Object summaryObj = invokeWithUuid(storageTarget, "getSummary", playerUuid);
            if (summaryObj != null) {
                extractSafeStatsMap(summaryObj, storageSummary);
            }
            Object pageObj = invokeGetPage(storageTarget, playerUuid, safePage - 1, safePageSize);
            if (pageObj == null && safePage == 1) {
                pageObj = invokeGetPage(storageTarget, playerUuid, 1, safePageSize);
            }
            if (pageObj != null) {
                extractPatternsPage(pageObj, patterns, (safePage - 1) * safePageSize);
            }
        }

        out.put("storageSummary", storageSummary);
        out.put("page", Integer.valueOf(safePage));
        out.put("pageSize", Integer.valueOf(safePageSize));
        out.put("patterns", patterns);
        return out;
    }

    /**
     * Safely triggers bounded batch pattern generation (hard-capped at {@value #MAX_GENERATE_LIMIT} patterns).
     * Must be invoked on the server main thread.
     */
    public Map<String, Object> generatePatterns(String username, String recipeMap, String query, int requestedLimit) {
        int clampedLimit = Math.max(1, Math.min(MAX_GENERATE_LIMIT, requestedLimit > 0 ? requestedLimit : 16));
        String cleanMap = validateStrictToken("recipeMap", recipeMap, true);
        String cleanQuery = validateStrictToken("query", query, false);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("recipeMap", cleanMap);
        out.put("query", cleanQuery);
        out.put("limit", Integer.valueOf(clampedLimit));

        if (!modLoaded) {
            out.put("ok", Boolean.FALSE);
            out.put("generated", Integer.valueOf(0));
            out.put("message", "AE2PatternGen 未加载");
            return out;
        }

        UUID playerUuid = StoragePlusModProbe.resolvePlayerUuid(username);

        // Strategy 1: Direct programmatic generator service invocation
        Object genTarget = resolveTarget(clsGeneratorService);
        if (genTarget == null) {
            genTarget = resolveTarget(clsPatternStorage);
        }
        if (genTarget != null && playerUuid != null) {
            Integer generated = tryInvokeGenerator(genTarget, playerUuid, cleanMap, cleanQuery, clampedLimit);
            if (generated != null) {
                int cnt = Math.max(0, Math.min(clampedLimit, generated.intValue()));
                out.put("ok", Boolean.TRUE);
                out.put("generated", Integer.valueOf(cnt));
                out.put("mode", "service");
                out.put("message", "已触发批量生成（上限 " + clampedLimit + " 张），生成 " + cnt + " 张样板");
                return out;
            }
        }

        // Strategy 2: Safe in-game command dispatch for online player via ExtCommandUtil
        MinecraftServer server = StoragePlusModProbe.getServerSafe();
        EntityPlayerMP player = StoragePlusModProbe.findOnlinePlayer(username);
        if (server != null && player != null) {
            ICommandManager cmdMgr = server.getCommandManager();
            if (cmdMgr != null) {
                String cmdName = findPatternGenCommandName(cmdMgr);
                if (cmdName != null) {
                    StringBuilder cmdLine = new StringBuilder();
                    cmdLine.append(cmdName).append(" generate ").append(cleanMap);
                    if (!cleanQuery.isEmpty()) {
                        cmdLine.append(' ').append(cleanQuery);
                    }
                    cmdLine.append(' ').append(clampedLimit);
                    ExtCommandUtil.CommandExecResult exec = ExtCommandUtil.execute(server, player, cmdLine.toString());
                    out.put("ok", Boolean.valueOf(exec.ok));
                    out.put("generated", Integer.valueOf(exec.ok ? Math.max(0, Math.min(clampedLimit, exec.resultCount)) : 0));
                    out.put("mode", "command");
                    out.put("command", "/" + cmdLine.toString());
                    out.put("message", exec.ok
                        ? "已通过服务端命令执行样板生成（单次安全上限 " + clampedLimit + " 张）"
                        : ("命令执行失败: " + (exec.errorReason.isEmpty() ? "unknown error" : exec.errorReason)));
                    return out;
                }
            }
        }

        out.put("ok", Boolean.FALSE);
        out.put("generated", Integer.valueOf(0));
        out.put("message", player == null
            ? "未探测到可无头调用的生成服务，且玩家当前不在线，请上线后重试或在游戏内使用 /patterngen"
            : "当前 AE2PatternGen 版本未暴露可用的批量生成服务或命令入口");
        return out;
    }

    // ---- Internal Helpers ----

    private static Object resolveTarget(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        Object inst = StoragePlusModProbe.resolveSingleton(cls);
        return inst != null ? inst : cls;
    }

    private static Object invokeWithUuid(Object target, String methodName, UUID uuid) {
        if (target == null || uuid == null) {
            return null;
        }
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;

        Method m = StoragePlusModProbe.findMethod(cls, methodName, UUID.class);
        if (m != null) {
            try {
                return m.invoke(receiver, uuid);
            } catch (Throwable ignored) {}
        }
        Method ms = StoragePlusModProbe.findMethod(cls, methodName, String.class);
        if (ms != null) {
            try {
                return ms.invoke(receiver, uuid.toString());
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object invokeGetPage(Object target, UUID uuid, int page, int pageSize) {
        if (target == null || uuid == null) {
            return null;
        }
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;

        Method m = StoragePlusModProbe.findMethod(cls, "getPage", UUID.class, int.class, int.class);
        if (m != null) {
            try {
                return m.invoke(receiver, uuid, Integer.valueOf(page), Integer.valueOf(pageSize));
            } catch (Throwable ignored) {}
        }
        Method m2 = StoragePlusModProbe.findMethod(cls, "getPatterns", UUID.class, int.class, int.class);
        if (m2 != null) {
            try {
                return m2.invoke(receiver, uuid, Integer.valueOf(page), Integer.valueOf(pageSize));
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Integer tryInvokeGenerator(Object target, UUID uuid, String recipeMap, String query, int limit) {
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;
        String[] candidates = new String[] { "generatePatterns", "batchGenerate", "generate" };

        for (int i = 0; i < candidates.length; i++) {
            String name = candidates[i];
            Method m4 = StoragePlusModProbe.findMethod(cls, name, UUID.class, String.class, String.class, int.class);
            if (m4 != null) {
                try {
                    Object r = m4.invoke(receiver, uuid, recipeMap, query, Integer.valueOf(limit));
                    return Integer.valueOf(extractGeneratedCount(r, limit));
                } catch (Throwable ignored) {}
            }
            Method m3 = StoragePlusModProbe.findMethod(cls, name, UUID.class, String.class, int.class);
            if (m3 != null) {
                try {
                    Object r = m3.invoke(receiver, uuid, recipeMap, Integer.valueOf(limit));
                    return Integer.valueOf(extractGeneratedCount(r, limit));
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static int extractGeneratedCount(Object res, int fallbackMax) {
        if (res == null) {
            return 0;
        }
        if (res instanceof Number) {
            return Math.max(0, Math.min(fallbackMax, ((Number) res).intValue()));
        }
        if (res instanceof Collection) {
            return Math.min(fallbackMax, ((Collection<?>) res).size());
        }
        Object cnt = StoragePlusModProbe.readProp(
            res,
            new String[] { "getGeneratedCount", "getCount", "size" },
            new String[] { "generatedCount", "generated", "count" });
        if (cnt instanceof Number) {
            return Math.max(0, Math.min(fallbackMax, ((Number) cnt).intValue()));
        }
        return 0;
    }

    private static String findPatternGenCommandName(ICommandManager cmdMgr) {
        try {
            Map<?, ?> commands = cmdMgr.getCommands();
            if (commands == null) {
                return null;
            }
            String[] names = new String[] { "patterngen", "ae2patterngen", "pg" };
            for (int i = 0; i < names.length; i++) {
                if (commands.containsKey(names[i])) {
                    return names[i];
                }
            }
            for (Map.Entry<?, ?> e : commands.entrySet()) {
                if (e.getValue() instanceof ICommand) {
                    String clsName = e.getValue().getClass().getName();
                    if (clsName.startsWith("com.github.ae2patterngen.")) {
                        return String.valueOf(e.getKey());
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void extractSafeStatsMap(Object obj, Map<String, Object> out) {
        if (obj == null) {
            return;
        }
        if (obj instanceof Map) {
            int n = 0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) obj).entrySet()) {
                if (n++ >= 64) break;
                if (e.getKey() == null) continue;
                out.put(String.valueOf(e.getKey()), toSafePrimitive(e.getValue()));
            }
            return;
        }
        if (obj instanceof CharSequence) {
            out.put("text", obj.toString());
            return;
        }
        // Inspect public zero-arg getters and primitive/String fields
        Class<?> cls = obj.getClass();
        try {
            Method[] methods = cls.getMethods();
            int added = 0;
            for (int i = 0; i < methods.length && added < 32; i++) {
                Method m = methods[i];
                if (m.getDeclaringClass() == Object.class || m.getParameterTypes().length != 0) {
                    continue;
                }
                String name = m.getName();
                String key = null;
                if (name.startsWith("get") && name.length() > 3) {
                    key = Character.toLowerCase(name.charAt(3)) + name.substring(4);
                } else if (name.startsWith("is") && name.length() > 2) {
                    key = Character.toLowerCase(name.charAt(2)) + name.substring(3);
                }
                if (key == null || "class".equals(key)) {
                    continue;
                }
                Class<?> rt = m.getReturnType();
                if (rt.isPrimitive() || Number.class.isAssignableFrom(rt) || rt == Boolean.class
                    || CharSequence.class.isAssignableFrom(rt)) {
                    try {
                        Object val = m.invoke(obj);
                        if (val != null) {
                            out.put(key, toSafePrimitive(val));
                            added++;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}

        if (out.isEmpty()) {
            try {
                Field[] fields = cls.getDeclaredFields();
                int added = 0;
                for (int i = 0; i < fields.length && added < 32; i++) {
                    Field f = fields[i];
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || Number.class.isAssignableFrom(ft) || ft == Boolean.class
                        || CharSequence.class.isAssignableFrom(ft)) {
                        try {
                            f.setAccessible(true);
                            Object val = f.get(obj);
                            if (val != null) {
                                out.put(f.getName(), toSafePrimitive(val));
                                added++;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (out.isEmpty()) {
            out.put("summary", StoragePlusModProbe.asString(obj, ""));
        }
    }

    private static void extractRecipeMaps(Object obj, List<Map<String, Object>> out) {
        if (obj instanceof Map) {
            int n = 0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) obj).entrySet()) {
                if (n++ >= 300) break;
                if (e.getKey() == null) continue;
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                row.put("name", String.valueOf(e.getKey()));
                row.put("recipeCount", Integer.valueOf(StoragePlusModProbe.sizeOf(e.getValue())));
                out.add(row);
            }
            return;
        }
        if (obj instanceof Collection) {
            int n = 0;
            for (Object item : (Collection<?>) obj) {
                if (n++ >= 300) break;
                if (item == null) continue;
                Map<String, Object> row = new LinkedHashMap<String, Object>();
                if (item instanceof CharSequence) {
                    row.put("name", item.toString());
                    row.put("recipeCount", Integer.valueOf(-1));
                } else {
                    String name = StoragePlusModProbe.asString(
                        StoragePlusModProbe.readProp(
                            item,
                            new String[] { "getName", "getId", "getUnlocalizedName", "getLocalizedName" },
                            new String[] { "name", "id", "unlocalizedName" }),
                        String.valueOf(item));
                    int count = StoragePlusModProbe.asInt(
                        StoragePlusModProbe.readProp(
                            item,
                            new String[] { "getRecipeCount", "getCount", "size" },
                            new String[] { "recipeCount", "count", "size" }),
                        -1);
                    row.put("name", name);
                    row.put("recipeCount", Integer.valueOf(count));
                }
                out.add(row);
            }
        }
    }

    private void extractPatternsPage(Object pageObj, List<Map<String, Object>> out, int baseIndex) {
        Collection<?> items = null;
        if (pageObj instanceof Collection) {
            items = (Collection<?>) pageObj;
        } else if (pageObj.getClass().isArray()) {
            int len = Math.min(MAX_PAGE_SIZE, Array.getLength(pageObj));
            List<Object> tmp = new ArrayList<Object>(len);
            for (int i = 0; i < len; i++) {
                tmp.add(Array.get(pageObj, i));
            }
            items = tmp;
        } else {
            Object inner = StoragePlusModProbe.readProp(
                pageObj,
                new String[] { "getItems", "getPatterns", "getEntries", "getContent", "getList" },
                new String[] { "items", "patterns", "entries", "content", "list" });
            if (inner instanceof Collection) {
                items = (Collection<?>) inner;
            }
        }
        if (items == null) {
            return;
        }
        int idx = 0;
        for (Object item : items) {
            if (idx >= MAX_PAGE_SIZE) break;
            Map<String, Object> row = new LinkedHashMap<String, Object>();
            row.put("index", Integer.valueOf(baseIndex + idx));
            if (item instanceof ItemStack) {
                row.put("name", StoragePlusModProbe.describeItemStack(item, assets));
                row.put("recipeMap", "");
                row.put("outputCount", Integer.valueOf(((ItemStack) item).stackSize));
            } else if (item != null) {
                Object stack = StoragePlusModProbe.readProp(
                    item,
                    new String[] { "getPatternStack", "getOutput", "getPrimaryOutput", "getStack" },
                    new String[] { "patternStack", "output", "stack" });
                String name = stack != null
                    ? StoragePlusModProbe.describeItemStack(stack, assets)
                    : StoragePlusModProbe.asString(
                        StoragePlusModProbe.readProp(
                            item,
                            new String[] { "getDisplayName", "getName", "getOutputName" },
                            new String[] { "displayName", "name", "outputName" }),
                        String.valueOf(item));
                String rMap = StoragePlusModProbe.asString(
                    StoragePlusModProbe.readProp(
                        item,
                        new String[] { "getRecipeMap", "getCategory", "getMachine" },
                        new String[] { "recipeMap", "category", "machine" }),
                    "");
                int outCnt = StoragePlusModProbe.asInt(
                    StoragePlusModProbe.readProp(
                        item,
                        new String[] { "getOutputCount", "getCount" },
                        new String[] { "outputCount", "count" }),
                    1);
                row.put("name", name);
                row.put("recipeMap", rMap);
                row.put("outputCount", Integer.valueOf(Math.max(1, outCnt)));
            }
            out.add(row);
            idx++;
        }
    }

    private static Object toSafePrimitive(Object val) {
        if (val == null) {
            return "";
        }
        if (val instanceof Number || val instanceof Boolean) {
            return val;
        }
        return StoragePlusModProbe.stripColor(String.valueOf(val));
    }

    /**
     * Strictly validates command argument tokens against {@code ^[A-Za-z0-9._:\-]{1,96}$},
     * rejecting whitespace and shell/command metacharacters instead of stripping them.
     */
    public static String validateStrictToken(String fieldName, String raw, boolean required) {
        if (raw == null || raw.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("缺少必要参数: " + fieldName);
            }
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("缺少必要参数: " + fieldName);
            }
            return "";
        }
        if (!STRICT_TOKEN_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                "参数 " + fieldName + " 包含非法字符（仅允许字母、数字及 . _ : -，最长 96 字符且禁止空格）");
        }
        return trimmed;
    }
}
