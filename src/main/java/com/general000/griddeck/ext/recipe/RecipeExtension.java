package com.general000.griddeck.ext.recipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.GridDeckExtension;
import com.general000.griddeck.ext.recipe.bridge.RecipeCollectorBridge;
import com.general000.griddeck.ext.recipe.bridge.VanillaGtRecipeBridge;
import com.general000.griddeck.ext.recipe.service.RecipeIndexService;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * {@code ext.recipe} — Vanilla GTNH 2.9.0 Server-Side Chunked Recipe Library Extension.
 * <p>
 * Bridges vanilla Crafting/Smelting and GT5-Unofficial {@code RecipeMap.ALL_RECIPE_MAPS} via pure
 * reflection under {@code ext/recipe/bridge/}, persists 400-recipe JSON chunks to disk for browser
 * IndexedDB synchronization, and provides bounded-memory server fallback search for Web/AI/Planner.
 */
public final class RecipeExtension implements GridDeckExtension {

    private final RecipeCollectorBridge customBridge;

    private RecipeCollectorBridge bridge;
    private RecipeIndexService indexService;

    /** Required public no-arg constructor for {@link java.util.ServiceLoader}. */
    public RecipeExtension() {
        this(null);
    }

    RecipeExtension(RecipeCollectorBridge customBridge) {
        this.customBridge = customBridge;
    }

    @Override
    public String id() {
        return "recipe";
    }

    @Override
    public String displayName() {
        return "Recipe Library";
    }

    @Override
    public String version() {
        return "2.1.0";
    }

    @Override
    public int minCoreApi() {
        return 3;
    }

    @Override
    public Set<String> providedPanels() {
        return Collections.singleton("recipe.library");
    }

    @Override
    public Set<String> capabilities() {
        return Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(
            "ext.recipe.read",
            "ext.recipe.search",
            "ext.recipe.lookup",
            "ext.recipe.rebuild")));
    }

    @Override
    public void onEnable(GridDeckContext ctx) {
        this.bridge = this.customBridge != null
            ? this.customBridge
            : VanillaGtRecipeBridge.create(ctx.assets(), ctx.logger());
        this.indexService = new RecipeIndexService(ctx, this.bridge);
        reportRecipeBridgeHealth(ctx, this.indexService.getMeta());

        // ---- Cross-Extension Contracts ----
        ctx.contracts().provide("ops.refresh", 1, ExecutionMode.ASYNC, payload -> {
            try {
                boolean force = true;
                int maxRecipes = 0;
                if (payload instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) payload;
                    Object f = m.get("force");
                    if (f instanceof Boolean) {
                        force = ((Boolean) f).booleanValue();
                    }
                    Object mr = m.get("maxRecipes");
                    if (mr instanceof Number) {
                        maxRecipes = ((Number) mr).intValue();
                    }
                }
                Map<String, Object> meta = indexService.getMeta();
                if (force || !"ready".equals(meta.get("status"))) {
                    meta = indexService.rebuildIndex(maxRecipes, false);
                }
                Map<String, Object> summary = new LinkedHashMap<String, Object>();
                summary.put("available", meta.get("available"));
                summary.put("gtAvailable", meta.get("gtAvailable"));
                summary.put("status", meta.get("status"));
                summary.put("revision", meta.get("revision"));
                summary.put("totalRecipes", meta.get("totalRecipes"));
                summary.put("chunkCount", meta.get("chunkCount"));
                summary.put("diskBytes", meta.get("diskBytes"));
                summary.put("builtAt", meta.get("builtAt"));
                return CompletableFuture.completedFuture(ContractResult.ok(summary));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("REFRESH_FAILED", e.getMessage()));
            }
        });

        ctx.contracts().provide("search", 1, ExecutionMode.ASYNC, payload -> {
            try {
                String query = null;
                String category = null;
                String mode = "all";
                int limit = RecipeIndexService.DEFAULT_SEARCH_LIMIT;
                if (payload instanceof String) {
                    query = (String) payload;
                } else if (payload instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) payload;
                    Object q = m.get("query");
                    if (q == null) q = m.get("q");
                    if (q != null) query = String.valueOf(q);

                    Object cat = m.get("category");
                    if (cat == null) cat = m.get("cat");
                    if (cat != null) category = String.valueOf(cat);

                    Object md = m.get("mode");
                    if (md == null) md = m.get("matchMode");
                    if (md != null) mode = String.valueOf(md);

                    Object lim = m.get("limit");
                    if (lim instanceof Number) {
                        limit = ((Number) lim).intValue();
                    }
                }
                Map<String, Object> res = indexService.searchServerFallback(query, category, limit, mode);
                return CompletableFuture.completedFuture(ContractResult.ok(res));
            } catch (Exception e) {
                return CompletableFuture.completedFuture(ContractResult.error("SEARCH_FAILED", e.getMessage()));
            }
        });

        // ---- JSON RPC Handlers (ext.recipe.*) ----
        ctx.registerHandler("meta", (sid, user, op, payload) -> indexService.getMeta());

        ctx.registerHandler("rebuild", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            int maxRecipes = intVal(obj, "maxRecipes", 0);
            boolean force = boolVal(obj, "force", true);
            boolean async = boolVal(obj, "async", false);
            if (!force) {
                Map<String, Object> existing = indexService.getMeta();
                if ("ready".equals(existing.get("status"))) {
                    return existing;
                }
            }
            return indexService.rebuildIndex(maxRecipes, async);
        });

        ctx.registerHandler("clear", (sid, user, op, payload) -> {
            if (!op) {
                throw new SecurityException("需要 OP 权限以清空服务端配方缓存");
            }
            return indexService.clearCache();
        });

        ctx.registerHandler("chunk", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            Integer idx = optInt(obj, "index");
            if (idx == null) idx = optInt(obj, "chunk");
            if (idx == null) idx = optInt(obj, "chunkIndex");
            if (idx == null) {
                throw new IllegalArgumentException("ext.recipe.chunk 必须提供 index 参数");
            }
            return indexService.getChunk(idx.intValue());
        });

        ctx.registerHandler("search", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String query = str(obj, "query");
            if (query == null) query = str(obj, "q");
            List<String> categories = strList(obj, "categories");
            String singleCat = str(obj, "category");
            if (singleCat == null) singleCat = str(obj, "cat");
            if (categories.isEmpty() && singleCat != null && !singleCat.trim().isEmpty()) {
                categories = Collections.singletonList(singleCat.trim());
            }
            String mode = str(obj, "mode");
            if (mode == null) mode = str(obj, "matchMode");
            int limit = intVal(obj, "limit", RecipeIndexService.DEFAULT_SEARCH_LIMIT);
            int offset = intVal(obj, "offset", 0);
            return indexService.searchServerFallback(query, categories, limit, offset, mode);
        });

        ctx.registerHandler("lookup", (sid, user, op, payload) -> {
            JsonObject obj = asObj(payload);
            String itemKey = str(obj, "itemKey");
            if (itemKey == null) itemKey = str(obj, "key");
            String query = str(obj, "query");
            if (query == null) query = str(obj, "q");
            String mode = str(obj, "mode");
            if (mode == null) mode = str(obj, "matchMode");
            String category = str(obj, "category");
            if (category == null) category = str(obj, "cat");
            int limit = intVal(obj, "limit", RecipeIndexService.DEFAULT_SEARCH_LIMIT);
            int offset = intVal(obj, "offset", 0);
            return indexService.lookupByItem(itemKey, query, mode, category, limit, offset);
        });
    }

    @Override
    public void onDisable() {
        if (indexService != null) {
            indexService.shutdown();
            indexService = null;
        }
        bridge = null;
    }

    private void reportRecipeBridgeHealth(GridDeckContext ctx, Map<String, Object> meta) {
        boolean avail = bridge != null && bridge.isAvailable();
        boolean gtAvail = bridge != null && bridge.isGtAvailable();
        String status = (avail && gtAvail) ? "ACTIVE" : (avail ? "FALLBACK" : "FAILED");
        String version = bridge != null ? bridge.getDetectedVersion() : "unavailable";
        int indexed = 0;
        String indexStatus = "idle";
        if (meta != null) {
            Object totalObj = meta.get("totalRecipes");
            if (totalObj instanceof Number) {
                indexed = ((Number) totalObj).intValue();
            }
            Object stObj = meta.get("status");
            if (stObj != null) {
                indexStatus = String.valueOf(stObj);
            }
        }
        String detail = "indexed=" + indexed
            + ", gtRecipeMap=" + gtAvail
            + ", vanilla=" + avail
            + ", status=" + indexStatus;
        ctx.reportBridgeHealth("gt_recipes", status, version, detail);
    }

    // ---- JSON helpers ----

    private static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    private static String str(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return obj.get(key).getAsString();
    }

    private static List<String> strList(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) return Collections.emptyList();
        JsonArray arr = obj.getAsJsonArray(key);
        List<String> out = new ArrayList<String>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            JsonElement el = arr.get(i);
            if (el != null && !el.isJsonNull()) {
                String s = el.getAsString();
                if (s != null && !s.trim().isEmpty()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private static int intVal(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsInt();
        } catch (Exception e) {
            return def;
        }
    }

    private static boolean boolVal(JsonObject obj, String key, boolean def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        try {
            return obj.get(key).getAsBoolean();
        } catch (Exception e) {
            return def;
        }
    }

    private static Integer optInt(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        try {
            return Integer.valueOf(obj.get(key).getAsInt());
        } catch (Exception e) {
            return null;
        }
    }
}
