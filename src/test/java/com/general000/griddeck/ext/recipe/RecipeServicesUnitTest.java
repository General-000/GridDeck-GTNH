package com.general000.griddeck.ext.recipe;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExecutionMode;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.recipe.bridge.FallbackRecipeBridge;
import com.general000.griddeck.ext.recipe.bridge.RecipeCollectorBridge;
import com.general000.griddeck.ext.recipe.model.RecipeCategoryL10n;
import com.general000.griddeck.ext.recipe.model.RecipeIndexMeta;
import com.general000.griddeck.ext.recipe.model.RecipeRecord;
import com.general000.griddeck.ext.recipe.model.RecipeStackRef;
import com.general000.griddeck.ext.recipe.service.RecipeIndexService;
import com.google.gson.JsonObject;

/**
 * Pure-Java unit tests for {@code ext.recipe}:
 * <ul>
 *   <li>Chunked disk storage (400/chunk), revision increment, stale chunk pruning, and metrics reporting.</li>
 *   <li>Strict 8-entry LRU heap cap on chunk reads.</li>
 *   <li>Server fallback search by query tokens, category, mode, and result limit.</li>
 *   <li>Cold disk reload after restart and cache clearing.</li>
 *   <li>{@link RecipeExtension} SPI metadata, OP-only clear enforcement, RPC handlers, and contracts.</li>
 * </ul>
 */
public final class RecipeServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testChunkWritingReadingRevisionIncrementAndStalePruning() throws Exception {
        File dir = tmp.newFolder("recipe-chunks");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // Populate 850 recipes -> should produce 3 chunks (400, 400, 50)
        for (int i = 0; i < 300; i++) {
            bridge.recipes.add(makeItemRecipe("minecraft.crafting:" + i, "minecraft.crafting", "Crafting Table",
                0L, 0, 0, "minecraft:planks", 0, "Oak Wood Planks", 4,
                "minecraft:chest", i % 4, "Crafted Chest " + i, 1));
        }
        for (int i = 0; i < 100; i++) {
            bridge.recipes.add(makeItemRecipe("minecraft.smelting:" + i, "minecraft.smelting", "Furnace",
                0L, 200, 0, "minecraft:iron_ore", 0, "Iron Ore", 1,
                "minecraft:iron_ingot", 0, "Iron Ingot " + i, 1));
        }
        for (int i = 0; i < 450; i++) {
            RecipeRecord gt = makeItemRecipe("gt.recipe.assembler:" + i, "gt.recipe.assembler", "Assembling Machine",
                120L, 240, 0, "gregtech:gt.metaitem.01", 17032, "Iron Plate", 4,
                "gregtech:gt.blockmachines", 100 + i, "Machine Casing " + i, 1);
            // Include non-consumed programmed circuit (amount == 0) and fluid input
            gt.inputs.add(new RecipeStackRef("item:gregtech:gt.integrated_circuit@1",
                "item:gregtech:gt.integrated_circuit@1", "Programmed Circuit", "gregtech:gt.integrated_circuit", 1, 0, false));
            gt.inputs.add(new RecipeStackRef("fluid:molten.solderingalloy",
                "fluid:molten.solderingalloy", "Molten Soldering Alloy", "molten.solderingalloy", 0, 144, true));
            bridge.recipes.add(gt);
        }

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge);

        // Initial meta before any build
        Map<String, Object> initMeta = svc.getMeta();
        Assert.assertEquals(Boolean.TRUE, initMeta.get("available"));
        Assert.assertEquals("empty", initMeta.get("status"));
        Assert.assertEquals(Long.valueOf(0L), initMeta.get("revision"));
        Assert.assertEquals(Integer.valueOf(0), initMeta.get("totalRecipes"));
        Assert.assertEquals(Integer.valueOf(0), initMeta.get("chunkCount"));
        Assert.assertEquals(Integer.valueOf(400), initMeta.get("chunkSize"));

        // First rebuild -> revision 1, 3 chunks
        Map<String, Object> meta1 = svc.rebuildIndex();
        Assert.assertEquals("ready", meta1.get("status"));
        Assert.assertEquals(Long.valueOf(1L), meta1.get("revision"));
        Assert.assertEquals(Integer.valueOf(850), meta1.get("totalRecipes"));
        Assert.assertEquals(Integer.valueOf(3), meta1.get("chunkCount"));
        Assert.assertEquals(Integer.valueOf(400), meta1.get("chunkSize"));
        Assert.assertTrue(((Number) meta1.get("diskBytes")).longValue() > 0L);
        Assert.assertTrue(((Number) meta1.get("builtAt")).longValue() > 0L);

        // Verify diagnostics metrics recorded
        Assert.assertTrue(ctx.stageTimings.containsKey("snapshot:recipe.index"));
        Assert.assertEquals(Integer.valueOf(850), ctx.cacheCounts.get("recipes"));

        // Verify category summaries ordering, zh_CN labels, core flag & counts
        List<RecipeIndexMeta.CategorySummary> cats = (List<RecipeIndexMeta.CategorySummary>) meta1.get("categories");
        Assert.assertEquals(3, cats.size());
        Assert.assertEquals("minecraft.crafting", cats.get(0).id);
        Assert.assertEquals("工作台", cats.get(0).label);
        Assert.assertEquals("Crafting Table", cats.get(0).enLabel);
        Assert.assertTrue(cats.get(0).core);
        Assert.assertEquals(300, cats.get(0).count);
        Assert.assertEquals("minecraft.smelting", cats.get(1).id);
        Assert.assertEquals("熔炉", cats.get(1).label);
        Assert.assertTrue(cats.get(1).core);
        Assert.assertEquals(100, cats.get(1).count);
        Assert.assertEquals("gt.recipe.assembler", cats.get(2).id);
        Assert.assertEquals("组装机", cats.get(2).label);
        Assert.assertEquals("Assembling Machine", cats.get(2).enLabel);
        Assert.assertTrue(cats.get(2).core);
        Assert.assertEquals(450, cats.get(2).count);

        // Verify files physically written on disk
        File chunksDir = new File(dir, "chunks");
        Assert.assertTrue(new File(chunksDir, "meta.json").isFile());
        Assert.assertTrue(new File(chunksDir, "chunk_0.json").isFile());
        Assert.assertTrue(new File(chunksDir, "chunk_1.json").isFile());
        Assert.assertTrue(new File(chunksDir, "chunk_2.json").isFile());

        // Read chunks 0, 1, 2
        Map<String, Object> c0 = svc.getChunk(0);
        Assert.assertEquals(Integer.valueOf(0), c0.get("index"));
        Assert.assertEquals(Integer.valueOf(3), c0.get("chunkCount"));
        Assert.assertEquals(Long.valueOf(1L), c0.get("revision"));
        Assert.assertEquals(400, ((List<RecipeRecord>) c0.get("recipes")).size());

        Map<String, Object> c1 = svc.getChunk(1);
        List<RecipeRecord> c1List = (List<RecipeRecord>) c1.get("recipes");
        Assert.assertEquals(400, c1List.size());
        // First recipe in chunk 1 is GT assembler recipe #0
        RecipeRecord firstGt = c1List.get(0);
        Assert.assertEquals("gt.recipe.assembler", firstGt.cat);
        Assert.assertEquals("gt.recipe.assembler", firstGt.category);
        Assert.assertEquals("组装机", firstGt.catLabel);
        Assert.assertEquals("组装机", firstGt.categoryName);
        Assert.assertEquals("Assembling Machine", firstGt.catEnLabel);
        Assert.assertEquals(120L, firstGt.eut);
        Assert.assertEquals(1, firstGt.amps);
        Assert.assertEquals(240, firstGt.durationTicks);
        Assert.assertEquals(3, firstGt.inputs.size());
        Assert.assertEquals(0, firstGt.inputs.get(1).amount); // non-consumed circuit preserved
        Assert.assertTrue(firstGt.inputs.get(1).catalyst);
        Assert.assertEquals("item", firstGt.inputs.get(1).stackType);
        Assert.assertTrue(firstGt.inputs.get(2).fluid);
        Assert.assertEquals("fluid", firstGt.inputs.get(2).stackType);
        Assert.assertEquals(144, firstGt.inputs.get(2).amount);

        Map<String, Object> c2 = svc.getChunk(2);
        Assert.assertEquals(50, ((List<RecipeRecord>) c2.get("recipes")).size());

        // Out-of-bounds chunk index throws IllegalArgumentException
        boolean outOfBounds = false;
        try {
            svc.getChunk(3);
        } catch (IllegalArgumentException expected) {
            outOfBounds = true;
        }
        Assert.assertTrue("Out-of-bounds chunk index should throw IllegalArgumentException", outOfBounds);

        // Second rebuild with smaller set (120 recipes -> 1 chunk): revision increments to 2 & stale chunks pruned
        bridge.recipes.subList(120, bridge.recipes.size()).clear();
        Map<String, Object> meta2 = svc.rebuildIndex();
        Assert.assertEquals(Long.valueOf(2L), meta2.get("revision"));
        Assert.assertEquals(Integer.valueOf(120), meta2.get("totalRecipes"));
        Assert.assertEquals(Integer.valueOf(1), meta2.get("chunkCount"));
        Assert.assertTrue(new File(chunksDir, "chunk_0.json").isFile());
        Assert.assertFalse("Stale chunk_1.json must be pruned", new File(chunksDir, "chunk_1.json").exists());
        Assert.assertFalse("Stale chunk_2.json must be pruned", new File(chunksDir, "chunk_2.json").exists());

        // Verify LRU cache was invalidated so chunk 0 returns new revision 2
        Map<String, Object> c0Rev2 = svc.getChunk(0);
        Assert.assertEquals(Long.valueOf(2L), c0Rev2.get("revision"));
        Assert.assertEquals(120, ((List<RecipeRecord>) c0Rev2.get("recipes")).size());
    }

    @Test
    public void testLruCacheStrictlyBoundedToEightChunks() throws Exception {
        File dir = tmp.newFolder("recipe-lru");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // 120 recipes with chunkSize=10 -> 12 chunks
        for (int i = 0; i < 120; i++) {
            bridge.recipes.add(makeItemRecipe("gt.recipe.wiremill:" + i, "gt.recipe.wiremill", "Wiremill",
                30L, 40, 0, "gregtech:gt.metaitem.01", 11035, "Copper Ingot", 1,
                "gregtech:gt.blockmachines", 1200 + i, "1x Copper Wire " + i, 2));
        }

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge, 10, 1000);
        Map<String, Object> meta = svc.rebuildIndex();
        Assert.assertEquals(Integer.valueOf(12), meta.get("chunkCount"));
        Assert.assertEquals(0, svc.getLruCacheSize());

        // Read all 12 chunks -> LRU size must never exceed 8
        for (int i = 0; i < 12; i++) {
            svc.getChunk(i);
            Assert.assertTrue("LRU cache size must stay <= 8", svc.getLruCacheSize() <= RecipeIndexService.LRU_CAPACITY);
        }
        Assert.assertEquals(RecipeIndexService.LRU_CAPACITY, svc.getLruCacheSize());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testServerFallbackSearchFilteringModesAndLimit() throws Exception {
        File dir = tmp.newFolder("recipe-search");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // EBF Titanium recipe with Oxygen fluid input and special heat 1700K
        RecipeRecord ebf = makeItemRecipe("gt.recipe.blastfurnace:0", "gt.recipe.blastfurnace", "Electric Blast Furnace",
            480L, 900, 1700, "gregtech:gt.metaitem.01", 2028, "Titanium Dust", 1,
            "gregtech:gt.metaitem.01", 11028, "Hot Titanium Ingot", 1);
        ebf.inputs.add(new RecipeStackRef("fluid:oxygen", "fluid:oxygen", "Oxygen Gas", "oxygen", 0, 1000, true));
        bridge.recipes.add(ebf);

        // Vacuum Freezer cooling Hot Titanium Ingot -> Titanium Ingot
        RecipeRecord freezer = makeItemRecipe("gt.recipe.vacuumfreezer:0", "gt.recipe.vacuumfreezer", "Vacuum Freezer",
            120L, 450, 0, "gregtech:gt.metaitem.01", 11028, "Hot Titanium Ingot", 1,
            "gregtech:gt.metaitem.01", 11029, "Titanium Ingot", 1);
        bridge.recipes.add(freezer);

        // Add 80 filler crafting recipes containing "Steel Plate"
        for (int i = 0; i < 80; i++) {
            bridge.recipes.add(makeItemRecipe("minecraft.crafting:" + i, "minecraft.crafting", "Crafting Table",
                0L, 0, 0, "gregtech:gt.metaitem.01", 17305, "Steel Plate", 2,
                "minecraft:iron_door", i, "Steel Door " + i, 1));
        }

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge, 25, 1000);
        svc.rebuildIndex();

        // 1. Multi-token query matching fluid input
        Map<String, Object> oxyRes = svc.searchServerFallback("oxygen titanium", null, 60);
        Assert.assertEquals(Integer.valueOf(1), oxyRes.get("count"));
        List<RecipeRecord> oxyList = (List<RecipeRecord>) oxyRes.get("recipes");
        Assert.assertEquals("gt.recipe.blastfurnace:0", oxyList.get(0).id);
        Assert.assertEquals(1700, oxyList.get(0).special);

        // 2. Output-only vs Input-only mode for "Hot Titanium Ingot"
        Map<String, Object> outMode = svc.searchServerFallback("hot titanium", null, 60, "output");
        Assert.assertEquals(Integer.valueOf(1), outMode.get("count"));
        Assert.assertEquals("gt.recipe.blastfurnace:0", ((List<RecipeRecord>) outMode.get("recipes")).get(0).id);

        Map<String, Object> inMode = svc.searchServerFallback("hot titanium", null, 60, "input");
        Assert.assertEquals(Integer.valueOf(1), inMode.get("count"));
        Assert.assertEquals("gt.recipe.vacuumfreezer:0", ((List<RecipeRecord>) inMode.get("recipes")).get(0).id);

        // 3. Category filter + non-existent category short-circuit (0 chunks scanned)
        Map<String, Object> catRes = svc.searchServerFallback("titanium", "gt.recipe.vacuumfreezer", 60);
        Assert.assertEquals(Integer.valueOf(1), catRes.get("count"));

        Map<String, Object> missingCat = svc.searchServerFallback("titanium", "gt.recipe.nonexistent", 60);
        Assert.assertEquals(Integer.valueOf(0), missingCat.get("count"));
        Assert.assertEquals(Integer.valueOf(0), missingCat.get("scannedChunks"));

        // 4. Default limit (60) and truncation flag on 80 matching Steel recipes
        Map<String, Object> limited = svc.searchServerFallback("steel", "minecraft.crafting", 0);
        Assert.assertEquals(Integer.valueOf(60), limited.get("count"));
        Assert.assertEquals(Boolean.TRUE, limited.get("truncated"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testDiskReloadAndCacheClear() throws Exception {
        File dir = tmp.newFolder("recipe-reload");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        for (int i = 0; i < 500; i++) {
            bridge.recipes.add(makeItemRecipe("gt.recipe.macerator:" + i, "gt.recipe.macerator", "Macerator",
                16L, 200, 0, "minecraft:cobblestone", 0, "Cobblestone " + i, 1,
                "minecraft:sand", 0, "Sand " + i, 1));
        }

        RecipeIndexService svc1 = new RecipeIndexService(ctx, bridge);
        svc1.rebuildIndex();
        svc1.shutdown();
        Assert.assertEquals(0, svc1.getLruCacheSize());

        // Cold restart: new service instance loads existing chunks/meta.json without re-collecting
        MockContext ctx2 = new MockContext(dir);
        RecipeIndexService svc2 = new RecipeIndexService(ctx2, bridge);
        Map<String, Object> reloadedMeta = svc2.getMeta();
        Assert.assertEquals("ready", reloadedMeta.get("status"));
        Assert.assertEquals(Long.valueOf(1L), reloadedMeta.get("revision"));
        Assert.assertEquals(Integer.valueOf(500), reloadedMeta.get("totalRecipes"));
        Assert.assertEquals(Integer.valueOf(2), reloadedMeta.get("chunkCount"));
        Assert.assertEquals(Integer.valueOf(500), ctx2.cacheCounts.get("recipes"));

        Map<String, Object> chunk1 = svc2.getChunk(1);
        Assert.assertEquals(100, ((List<RecipeRecord>) chunk1.get("recipes")).size());

        Map<String, Object> searchHit = svc2.searchServerFallback("Sand 499", "gt.recipe.macerator", 10);
        Assert.assertEquals(Integer.valueOf(1), searchHit.get("count"));

        // Clear cache -> removes chunk_*.json and meta.json, resets meta to empty
        Map<String, Object> cleared = svc2.clearCache();
        Assert.assertEquals("empty", cleared.get("status"));
        Assert.assertEquals(Long.valueOf(0L), cleared.get("revision"));
        Assert.assertEquals(Integer.valueOf(0), cleared.get("totalRecipes"));
        Assert.assertEquals(Integer.valueOf(0), cleared.get("chunkCount"));
        Assert.assertTrue(((Number) cleared.get("deletedFiles")).intValue() >= 3);
        Assert.assertEquals(Integer.valueOf(0), ctx2.cacheCounts.get("recipes"));
        Assert.assertFalse(new File(svc2.getChunksDir(), "meta.json").exists());
        Assert.assertFalse(new File(svc2.getChunksDir(), "chunk_0.json").exists());

        // Subsequent cold reload sees empty index
        RecipeIndexService svc3 = new RecipeIndexService(ctx2, bridge);
        Assert.assertEquals("empty", svc3.getMeta().get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testExtensionSpiHandlersContractsAndOpGuard() throws Exception {
        File dir = tmp.newFolder("recipe-ext");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();
        bridge.recipes.add(makeItemRecipe("gt.recipe.lathe:0", "gt.recipe.lathe", "Lathe",
            16L, 100, 0, "gregtech:gt.metaitem.01", 11032, "Iron Ingot", 1,
            "gregtech:gt.metaitem.01", 23032, "Iron Rod", 2));

        RecipeExtension ext = new RecipeExtension(bridge);
        Assert.assertEquals("recipe", ext.id());
        Assert.assertEquals("Recipe Library", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("recipe.library"), ext.providedPanels());
        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.recipe.read"));
        Assert.assertTrue(caps.contains("ext.recipe.search"));
        Assert.assertTrue(caps.contains("ext.recipe.lookup"));
        Assert.assertTrue(caps.contains("ext.recipe.rebuild"));

        ext.onEnable(ctx);

        // Verify handlers & contracts registered
        Assert.assertTrue(ctx.handlers.containsKey("meta"));
        Assert.assertTrue(ctx.handlers.containsKey("rebuild"));
        Assert.assertTrue(ctx.handlers.containsKey("clear"));
        Assert.assertTrue(ctx.handlers.containsKey("chunk"));
        Assert.assertTrue(ctx.handlers.containsKey("search"));
        Assert.assertTrue(ctx.handlers.containsKey("lookup"));
        Assert.assertTrue(ctx.contracts.containsKey("recipe.ops.refresh.v1"));
        Assert.assertTrue(ctx.contracts.containsKey("recipe.search.v1"));

        // Non-OP rebuild MUST throw SecurityException
        boolean nonOpRebuildBlocked = false;
        try {
            ctx.handlers.get("rebuild").handle("s1", "Steve", false, new JsonObject());
        } catch (SecurityException se) {
            nonOpRebuildBlocked = true;
        }
        Assert.assertTrue("Non-OP rebuild must be rejected", nonOpRebuildBlocked);

        // OP rebuild with explicit async=false completes synchronously
        JsonObject syncRebuild = new JsonObject();
        syncRebuild.addProperty("async", false);
        Map<String, Object> rebuildRes = (Map<String, Object>) ctx.handlers.get("rebuild")
            .handle("s1", "Admin", true, syncRebuild);
        Assert.assertEquals("ready", rebuildRes.get("status"));
        Assert.assertEquals(Long.valueOf(1L), rebuildRes.get("revision"));

        // Fetch chunk 0 via handler
        JsonObject chunkReq = new JsonObject();
        chunkReq.addProperty("index", 0);
        Map<String, Object> chunkRes = (Map<String, Object>) ctx.handlers.get("chunk")
            .handle("s1", "Steve", false, chunkReq);
        Assert.assertEquals(1, ((List<RecipeRecord>) chunkRes.get("recipes")).size());

        // Search via contract recipe.search.v1
        Map<String, Object> searchArgs = new LinkedHashMap<String, Object>();
        searchArgs.put("query", "iron rod");
        searchArgs.put("limit", Integer.valueOf(10));
        ContractResult searchCr = ctx.contracts.get("recipe.search.v1").handle(searchArgs).get(5, TimeUnit.SECONDS);
        Assert.assertTrue(searchCr.isOk());
        Map<String, Object> searchData = (Map<String, Object>) searchCr.getData();
        Assert.assertEquals(Integer.valueOf(1), searchData.get("count"));

        // NEI R lookup via handler ext.recipe.lookup
        JsonObject lookupReq = new JsonObject();
        lookupReq.addProperty("itemKey", "item:gregtech:gt.metaitem.01@23032");
        lookupReq.addProperty("mode", "output");
        Map<String, Object> lookupRes = (Map<String, Object>) ctx.handlers.get("lookup")
            .handle("s1", "Steve", false, lookupReq);
        Assert.assertEquals(Boolean.TRUE, lookupRes.get("ok"));
        Assert.assertEquals(Integer.valueOf(1), lookupRes.get("count"));
        List<RecipeIndexMeta.CategorySummary> lookupCats =
            (List<RecipeIndexMeta.CategorySummary>) lookupRes.get("categoryCounts");
        Assert.assertEquals(1, lookupCats.size());
        Assert.assertEquals("gt.recipe.lathe", lookupCats.get(0).id);
        Assert.assertEquals("车床", lookupCats.get(0).label);

        // Refresh via contract recipe.ops.refresh.v1 -> increments revision to 2
        ContractResult refreshCr = ctx.contracts.get("recipe.ops.refresh.v1")
            .handle(Collections.<String, Object>singletonMap("force", Boolean.TRUE))
            .get(5, TimeUnit.SECONDS);
        Assert.assertTrue(refreshCr.isOk());
        Map<String, Object> refreshData = (Map<String, Object>) refreshCr.getData();
        Assert.assertEquals(Long.valueOf(2L), refreshData.get("revision"));

        // Non-OP clear MUST throw SecurityException
        boolean nonOpBlocked = false;
        try {
            ctx.handlers.get("clear").handle("s1", "Steve", false, new JsonObject());
        } catch (SecurityException se) {
            nonOpBlocked = true;
        }
        Assert.assertTrue("Non-OP clear must be rejected", nonOpBlocked);

        // OP clear succeeds
        Map<String, Object> clearRes = (Map<String, Object>) ctx.handlers.get("clear")
            .handle("s1", "Admin", true, new JsonObject());
        Assert.assertEquals("empty", clearRes.get("status"));

        ext.onDisable();
    }

    @Test
    public void testFallbackBridgeIsSafeNoOp() {
        FallbackRecipeBridge fb = new FallbackRecipeBridge();
        Assert.assertFalse(fb.isAvailable());
        Assert.assertFalse(fb.isGtAvailable());
        RecipeCollectorBridge.CollectionResult res = fb.collect(1000);
        Assert.assertNotNull(res);
        Assert.assertTrue(res.recipes.isEmpty());
        Assert.assertFalse(res.truncated);
    }

    @Test
    public void testCategoryL10nChineseResolutionAndPriority() {
        // Built-in Chinese GTNH 2.9.0 dictionary resolution (case-insensitive)
        Assert.assertEquals("工业高炉", RecipeCategoryL10n.resolveLabel("gt.recipe.blastfurnace", "Electric Blast Furnace", null));
        Assert.assertEquals("工作台", RecipeCategoryL10n.resolveLabel("minecraft.crafting", "Crafting Table", null));
        Assert.assertEquals("熔炉", RecipeCategoryL10n.resolveLabel("minecraft.smelting", "Furnace", null));
        Assert.assertEquals("装配线", RecipeCategoryL10n.resolveLabel("gt.recipe.fakeAssemblylineProcess", "Assembly Line", null));
        Assert.assertEquals("合金炉", RecipeCategoryL10n.resolveLabel("gt.recipe.alloysmelter", "Alloy Smelter", null));
        Assert.assertEquals("大型化学反应釜", RecipeCategoryL10n.resolveLabel("gt.recipe.multiblockchemicalreactor", "LCR", null));
        Assert.assertEquals("电路板工厂", RecipeCategoryL10n.resolveLabel("gt.recipe.pcb_factory", "PCB Factory", null));

        // Custom AssetRegistry.translate(...) override wins over built-in dictionary
        MockAssetRegistry assets = new MockAssetRegistry();
        assets.translations.put("gt.recipe.blastfurnace", "电力高炉");
        assets.translations.put("custom.mod.press", "自定义压机");
        Assert.assertEquals("电力高炉", RecipeCategoryL10n.resolveLabel("gt.recipe.blastfurnace", "Electric Blast Furnace", assets));
        Assert.assertEquals("自定义压机", RecipeCategoryL10n.resolveLabel("custom.mod.press", "Custom Press", assets));

        // Unknown category falls back to fallbackEn or catId
        Assert.assertEquals("Unknown Machine", RecipeCategoryL10n.resolveLabel("mod.unknown.map", "Unknown Machine", assets));
        Assert.assertEquals("mod.unknown.map", RecipeCategoryL10n.resolveLabel("mod.unknown.map", null, assets));

        // Core classification & NEI priority ordering
        Assert.assertTrue(RecipeCategoryL10n.isCoreCategory("minecraft.crafting"));
        Assert.assertTrue(RecipeCategoryL10n.isCoreCategory("minecraft.smelting"));
        Assert.assertTrue(RecipeCategoryL10n.isCoreCategory("gt.recipe.blastfurnace"));
        Assert.assertTrue(RecipeCategoryL10n.isCoreCategory("gt.recipe.assembler"));
        Assert.assertFalse(RecipeCategoryL10n.isCoreCategory("mod.unknown.map"));

        Assert.assertEquals(0, RecipeCategoryL10n.priorityRank("minecraft.crafting"));
        Assert.assertEquals(1, RecipeCategoryL10n.priorityRank("minecraft.smelting"));
        Assert.assertTrue(RecipeCategoryL10n.priorityRank("gt.recipe.blastfurnace")
            < RecipeCategoryL10n.priorityRank("mod.unknown.map"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testDynamicZhCnOverlayWithoutRebuildAndBilingualSearch() throws Exception {
        File dir = tmp.newFolder("recipe-dynamic-l10n");
        MockAssetRegistry assets = new MockAssetRegistry();
        MockContext ctx = new MockContext(dir, assets);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // Build index BEFORE any zh_CN translations arrive from client
        RecipeRecord ebf = makeItemRecipe("gt.recipe.blastfurnace:0", "gt.recipe.blastfurnace", "Electric Blast Furnace",
            480L, 900, 1700, "gregtech:gt.metaitem.01", 2028, "Titanium Dust", 1,
            "gregtech:gt.metaitem.01", 11305, "Steel Ingot", 1);
        ebf.inputs.get(0).unlocName = "gt.metaitem.01.2028";
        ebf.outputs.get(0).unlocName = "gt.metaitem.01.11305";
        bridge.recipes.add(ebf);

        RecipeRecord chem = makeItemRecipe("gt.recipe.chemicalreactor:0", "gt.recipe.chemicalreactor", "Chemical Reactor",
            30L, 120, 0, "gregtech:gt.metaitem.01", 2517, "Phosphorus Dust", 1,
            "gregtech:gt.metaitem.01", 2001, "Ash Dust", 1);
        RecipeStackRef acidOut = new RecipeStackRef("fluid:phosphoricacid", "fluid:phosphoricacid",
            "Phosphoric Acid", "phosphoricacid", 0, 1000, true);
        acidOut.enName = "Phosphoric Acid";
        acidOut.unlocName = "fluid.phosphoricacid";
        chem.outputs.add(acidOut);
        bridge.recipes.add(chem);

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge);
        svc.rebuildIndex();

        // Pre-sync: built-in dictionary already gives Chinese category labels
        List<RecipeIndexMeta.CategorySummary> preCats =
            (List<RecipeIndexMeta.CategorySummary>) svc.getMeta().get("categories");
        Assert.assertEquals("工业高炉", preCats.get(0).label);
        Assert.assertEquals("化学反应釜", preCats.get(1).label);

        // Warm LRU cache by reading chunk 0 before zh_CN arrives
        List<RecipeRecord> preChunk = (List<RecipeRecord>) svc.getChunk(0).get("recipes");
        Assert.assertEquals("Steel Ingot", preChunk.get(0).outputs.get(0).name);
        Assert.assertEquals("Phosphoric Acid", preChunk.get(1).outputs.get(1).name);

        // Now simulate zh_CN sync arriving in Core AssetRegistry (ZERO rebuild!)
        assets.translations.put("gt.recipe.blastfurnace", "电力高炉");
        assets.translations.put("gt.metaitem.01.11305.name", "钢锭");
        assets.translations.put("fluid.phosphoricacid", "磷酸");
        assets.localizedNames.put("item:gregtech:gt.metaitem.01@2028", "钛粉");

        // 1. getMeta() dynamically overlays without rebuild
        List<RecipeIndexMeta.CategorySummary> postCats =
            (List<RecipeIndexMeta.CategorySummary>) svc.getMeta().get("categories");
        Assert.assertEquals("电力高炉", postCats.get(0).label);
        Assert.assertEquals("Electric Blast Furnace", postCats.get(0).enLabel);
        Assert.assertTrue(postCats.get(0).core);

        // 2. getChunk(0) dynamically overlays without rebuild (even with warm LRU!)
        List<RecipeRecord> postChunk = (List<RecipeRecord>) svc.getChunk(0).get("recipes");
        RecipeRecord ebfPost = postChunk.get(0);
        Assert.assertEquals("电力高炉", ebfPost.catLabel);
        Assert.assertEquals("电力高炉", ebfPost.categoryName);
        Assert.assertEquals("Electric Blast Furnace", ebfPost.catEnLabel);
        Assert.assertEquals("钛粉", ebfPost.inputs.get(0).name);
        Assert.assertEquals("Titanium Dust", ebfPost.inputs.get(0).enName);
        Assert.assertEquals("钢锭", ebfPost.outputs.get(0).name);
        Assert.assertEquals("Steel Ingot", ebfPost.outputs.get(0).enName);
        Assert.assertEquals("磷酸", postChunk.get(1).outputs.get(1).name);

        // 3. Search matches dynamically overlaid Chinese names AND English names (bilingual)
        Map<String, Object> zhAcid = svc.searchServerFallback("磷酸", null, 20);
        Assert.assertEquals(Integer.valueOf(1), zhAcid.get("count"));
        Assert.assertEquals("gt.recipe.chemicalreactor:0", ((List<RecipeRecord>) zhAcid.get("recipes")).get(0).id);

        Map<String, Object> zhSteel = svc.searchServerFallback("钢锭", null, 20, "output");
        Assert.assertEquals(Integer.valueOf(1), zhSteel.get("count"));
        Assert.assertEquals("gt.recipe.blastfurnace:0", ((List<RecipeRecord>) zhSteel.get("recipes")).get(0).id);

        Map<String, Object> enSteel = svc.searchServerFallback("Steel Ingot", null, 20, "output");
        Assert.assertEquals(Integer.valueOf(1), enSteel.get("count"));

        Map<String, Object> zhCat = svc.searchServerFallback("电力高炉", null, 20);
        Assert.assertEquals(Integer.valueOf(1), zhCat.get("count"));

        // 4. Verify searchServerFallback registered icon descriptors and requested missing client names
        Assert.assertTrue(assets.registeredIcons.contains("item:gregtech:gt.metaitem.01@11305"));
        Assert.assertTrue(assets.requestedNames.contains("item:gregtech:gt.metaitem.01@11305"));
        // Already-cached localizedName must NOT be re-requested
        Assert.assertFalse(assets.requestedNames.contains("item:gregtech:gt.metaitem.01@2028"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testNeiLookupRecipesAndUsagesWithCategoryCounts() throws Exception {
        File dir = tmp.newFolder("recipe-nei-lookup");
        MockAssetRegistry assets = new MockAssetRegistry();
        MockContext ctx = new MockContext(dir, assets);
        MockRecipeBridge bridge = new MockRecipeBridge();

        String steelReg = "gregtech:gt.metaitem.01";
        int steelMeta = 11305;
        String steelKey = "item:" + steelReg + "@" + steelMeta;

        // 4 recipes PRODUCING Steel Ingot across 3 categories (smelting x1, blastfurnace x2, alloysmelter x1)
        bridge.recipes.add(makeItemRecipe("gt.recipe.alloysmelter:0", "gt.recipe.alloysmelter", "Alloy Smelter",
            16L, 200, 0, "minecraft:iron_ingot", 0, "Iron Ingot", 1, steelReg, steelMeta, "Steel Ingot", 1));
        bridge.recipes.add(makeItemRecipe("gt.recipe.blastfurnace:0", "gt.recipe.blastfurnace", "Electric Blast Furnace",
            120L, 500, 1000, "minecraft:iron_ingot", 0, "Iron Ingot", 1, steelReg, steelMeta, "Steel Ingot", 1));
        bridge.recipes.add(makeItemRecipe("gt.recipe.blastfurnace:1", "gt.recipe.blastfurnace", "Electric Blast Furnace",
            120L, 400, 1000, "gregtech:gt.metaitem.01", 2032, "Wrought Iron", 1, steelReg, steelMeta, "Steel Ingot", 1));
        bridge.recipes.add(makeItemRecipe("minecraft.smelting:0", "minecraft.smelting", "Furnace",
            0L, 200, 0, "gregtech:gt.metaitem.01", 2305, "Steel Dust", 1, steelReg, steelMeta, "Steel Ingot", 1));

        // 3 recipes CONSUMING Steel Ingot across 2 categories (crafting x1, metalbender x2)
        bridge.recipes.add(makeItemRecipe("gt.recipe.metalbender:0", "gt.recipe.metalbender", "Plate Bending Machine",
            24L, 56, 0, steelReg, steelMeta, "Steel Ingot", 1, steelReg, 17305, "Steel Plate", 1));
        bridge.recipes.add(makeItemRecipe("gt.recipe.metalbender:1", "gt.recipe.metalbender", "Plate Bending Machine",
            24L, 112, 0, steelReg, steelMeta, "Steel Ingot", 2, steelReg, 18305, "Double Steel Plate", 1));
        bridge.recipes.add(makeItemRecipe("minecraft.crafting:0", "minecraft.crafting", "Crafting Table",
            0L, 0, 0, steelReg, steelMeta, "Steel Ingot", 9, "gregtech:gt.blockmetal6", 5, "Steel Block", 1));

        // Unrelated Birch Planks recipe for wildcard meta testing (@32767 and @-1)
        bridge.recipes.add(makeItemRecipe("minecraft.crafting:1", "minecraft.crafting", "Crafting Table",
            0L, 0, 0, "minecraft:planks", 2, "Birch Wood Planks", 4, "minecraft:crafting_table", 0, "Crafting Table", 1));

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge, 3, 1000);
        svc.rebuildIndex();

        // 1. NEI R (mode="output") without category filter
        Map<String, Object> rAll = svc.lookupByItem(steelKey, null, "output", null, 60, 0);
        Assert.assertEquals(Boolean.TRUE, rAll.get("ok"));
        Assert.assertEquals("output", rAll.get("mode"));
        Assert.assertEquals(Integer.valueOf(4), rAll.get("totalMatched"));
        Assert.assertEquals(Integer.valueOf(4), rAll.get("count"));
        List<RecipeIndexMeta.CategorySummary> rCats = (List<RecipeIndexMeta.CategorySummary>) rAll.get("categoryCounts");
        Assert.assertEquals(3, rCats.size());
        // Sorted by RecipeCategoryL10n.priorityRank: smelting (1) < blastfurnace (2) < alloysmelter (8)
        Assert.assertEquals("minecraft.smelting", rCats.get(0).id);
        Assert.assertEquals("熔炉", rCats.get(0).label);
        Assert.assertEquals(1, rCats.get(0).count);
        Assert.assertEquals("gt.recipe.blastfurnace", rCats.get(1).id);
        Assert.assertEquals("工业高炉", rCats.get(1).label);
        Assert.assertEquals(2, rCats.get(1).count);
        Assert.assertEquals("gt.recipe.alloysmelter", rCats.get(2).id);
        Assert.assertEquals("合金炉", rCats.get(2).label);
        Assert.assertEquals(1, rCats.get(2).count);

        // 2. NEI R filtered to single machine tab: recipes filtered, categoryCounts keeps all 3 tabs!
        Map<String, Object> rEbf = svc.lookupByItem(steelKey, null, "output", "gt.recipe.blastfurnace", 60, 0);
        Assert.assertEquals(Integer.valueOf(2), rEbf.get("count"));
        Assert.assertEquals(Integer.valueOf(2), rEbf.get("total"));
        Assert.assertEquals(Integer.valueOf(4), rEbf.get("totalMatched"));
        Assert.assertEquals(3, ((List<?>) rEbf.get("categoryCounts")).size());

        // 3. NEI U (mode="input")
        Map<String, Object> uAll = svc.lookupByItem(steelKey, null, "input", null, 60, 0);
        Assert.assertEquals(Integer.valueOf(3), uAll.get("totalMatched"));
        Assert.assertEquals(Integer.valueOf(3), uAll.get("count"));
        List<RecipeIndexMeta.CategorySummary> uCats = (List<RecipeIndexMeta.CategorySummary>) uAll.get("categoryCounts");
        Assert.assertEquals(2, uCats.size());
        Assert.assertEquals("minecraft.crafting", uCats.get(0).id);
        Assert.assertEquals("工作台", uCats.get(0).label);
        Assert.assertEquals(1, uCats.get(0).count);
        Assert.assertEquals("gt.recipe.metalbender", uCats.get(1).id);
        Assert.assertEquals("卷板机", uCats.get(1).label);
        Assert.assertEquals(2, uCats.get(1).count);

        // 4. Wildcard meta matching (@32767 and @-1)
        Map<String, Object> wild1 = svc.lookupByItem("item:minecraft:planks@32767", null, "input", null, 60, 0);
        Assert.assertEquals(Integer.valueOf(1), wild1.get("count"));
        Map<String, Object> wild2 = svc.lookupByItem("item:minecraft:planks@-1", null, "input", null, 60, 0);
        Assert.assertEquals(Integer.valueOf(1), wild2.get("count"));
        Map<String, Object> exactMiss = svc.lookupByItem("item:minecraft:planks@0", null, "input", null, 60, 0);
        Assert.assertEquals(Integer.valueOf(0), exactMiss.get("count"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testCraftingGridSlotsAndGtChancesPersistAcrossDiskReload() throws Exception {
        File dir = tmp.newFolder("recipe-grid-chances");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // 3x3 Furnace crafting recipe with 8 un-merged Cobblestone slots (ring around center slot 4)
        RecipeRecord furnace = new RecipeRecord();
        furnace.id = "minecraft.crafting:0";
        furnace.cat = "minecraft.crafting";
        furnace.catEnLabel = "Crafting Table";
        furnace.catLabel = "工作台";
        furnace.gridWidth = 3;
        furnace.gridHeight = 3;
        furnace.shapeless = false;
        int[] ringSlots = new int[] { 0, 1, 2, 3, 5, 6, 7, 8 };
        for (int i = 0; i < ringSlots.length; i++) {
            RecipeStackRef cobble = new RecipeStackRef("item:minecraft:cobblestone@0", "item:minecraft:cobblestone@0",
                "Cobblestone", "minecraft:cobblestone", 0, 1, false);
            cobble.enName = "Cobblestone";
            cobble.unlocName = "tile.stonebrick";
            cobble.slot = ringSlots[i];
            furnace.inputs.add(cobble);
        }
        RecipeStackRef furnaceOut = new RecipeStackRef("item:minecraft:furnace@0", "item:minecraft:furnace@0",
            "Furnace", "minecraft:furnace", 0, 1, false);
        furnaceOut.enName = "Furnace";
        furnaceOut.unlocName = "tile.furnace";
        furnace.outputs.add(furnaceOut);
        bridge.recipes.add(furnace);

        // GT5U Sifter recipe with 3 probabilistic outputs (100%, 50%, 2.5%), catalyst circuit, and amps = 2
        RecipeRecord sifter = new RecipeRecord();
        sifter.id = "gt.recipe.sifter:0";
        sifter.cat = "gt.recipe.sifter";
        sifter.catEnLabel = "Sifting Machine";
        sifter.catLabel = "筛选机";
        sifter.eut = 16L;
        sifter.amps = 2;
        sifter.durationTicks = 600;
        RecipeStackRef purifiedOre = new RecipeStackRef("item:gregtech:gt.metaitem.01@5500", "item:gregtech:gt.metaitem.01@5500",
            "Purified Diamond Ore", "gregtech:gt.metaitem.01", 5500, 1, false);
        RecipeStackRef circuit = new RecipeStackRef("item:gregtech:gt.integrated_circuit@1", "item:gregtech:gt.integrated_circuit@1",
            "Programmed Circuit", "gregtech:gt.integrated_circuit", 1, 0, false);
        circuit.catalyst = true;
        sifter.inputs.add(purifiedOre);
        sifter.inputs.add(circuit);

        RecipeStackRef out1 = new RecipeStackRef("item:minecraft:diamond@0", "item:minecraft:diamond@0",
            "Diamond", "minecraft:diamond", 0, 1, false);
        out1.chance = 10000;
        RecipeStackRef out2 = new RecipeStackRef("item:gregtech:gt.metaitem.01@8500", "item:gregtech:gt.metaitem.01@8500",
            "Flawed Diamond", "gregtech:gt.metaitem.01", 8500, 1, false);
        out2.chance = 5000;
        RecipeStackRef out3 = new RecipeStackRef("item:gregtech:gt.metaitem.01@2500", "item:gregtech:gt.metaitem.01@2500",
            "Exquisite Diamond", "gregtech:gt.metaitem.01", 2500, 1, false);
        out3.chance = 250;
        sifter.outputs.add(out1);
        sifter.outputs.add(out2);
        sifter.outputs.add(out3);
        bridge.recipes.add(sifter);

        RecipeIndexService svc1 = new RecipeIndexService(ctx, bridge);
        svc1.rebuildIndex();
        svc1.shutdown();

        // Cold restart from persisted chunk_0.json
        RecipeIndexService svc2 = new RecipeIndexService(new MockContext(dir), bridge);
        List<RecipeRecord> loaded = (List<RecipeRecord>) svc2.getChunk(0).get("recipes");
        Assert.assertEquals(2, loaded.size());

        RecipeRecord loadedFurnace = loaded.get(0);
        Assert.assertEquals(3, loadedFurnace.gridWidth);
        Assert.assertEquals(3, loadedFurnace.gridHeight);
        Assert.assertFalse(loadedFurnace.shapeless);
        Assert.assertEquals(8, loadedFurnace.inputs.size());
        for (int i = 0; i < ringSlots.length; i++) {
            Assert.assertEquals(ringSlots[i], loadedFurnace.inputs.get(i).slot);
            Assert.assertEquals("tile.stonebrick", loadedFurnace.inputs.get(i).unlocName);
            Assert.assertEquals("Cobblestone", loadedFurnace.inputs.get(i).enName);
        }

        RecipeRecord loadedSifter = loaded.get(1);
        Assert.assertEquals("筛选机", loadedSifter.catLabel);
        Assert.assertEquals(2, loadedSifter.amps);
        Assert.assertEquals(-1, loadedSifter.inputs.get(0).slot);
        Assert.assertTrue(loadedSifter.inputs.get(1).catalyst);
        Assert.assertEquals(3, loadedSifter.outputs.size());
        Assert.assertEquals(10000, loadedSifter.outputs.get(0).chance);
        Assert.assertEquals(5000, loadedSifter.outputs.get(1).chance);
        Assert.assertEquals(250, loadedSifter.outputs.get(2).chance);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testInvertedIndexPruningWildcardMatchAndMiddleChunkValidation() throws Exception {
        File dir = tmp.newFolder("recipe-inv-idx");
        MockContext ctx = new MockContext(dir);
        MockRecipeBridge bridge = new MockRecipeBridge();

        // 100 recipes across 10 chunks (chunkSize = 10)
        for (int i = 0; i < 100; i++) {
            if (i == 73) {
                // Wildcard planks input in chunk 7 (meta = 32767, iconKey uses @0)
                RecipeRecord wild = new RecipeRecord();
                wild.id = "minecraft.crafting:wild73";
                wild.cat = "minecraft.crafting";
                wild.catLabel = "Crafting Table";
                wild.inputs.add(new RecipeStackRef(
                    "item:minecraft:planks@32767", "item:minecraft:planks@0",
                    "Oak Wood Planks", "minecraft:planks", 32767, 4, false));
                wild.outputs.add(new RecipeStackRef(
                    "item:minecraft:rare_quantum_box@0", "item:minecraft:rare_quantum_box@0",
                    "Quantum Box", "minecraft:rare_quantum_box", 0, 1, false));
                bridge.recipes.add(wild);
            } else {
                bridge.recipes.add(makeItemRecipe("gt.recipe.filler:" + i, "gt.recipe.filler", "Filler",
                    16L, 20, 0, "minecraft:stone", i % 5, "Stone " + i, 1,
                    "minecraft:cobblestone", 0, "Cobblestone " + i, 1));
            }
        }

        RecipeIndexService svc = new RecipeIndexService(ctx, bridge, 10, 1000);
        Map<String, Object> meta = svc.rebuildIndex();
        Assert.assertEquals(Integer.valueOf(10), meta.get("chunkCount"));

        // Exact lookup for rare_quantum_box@0 scans ONLY 1 chunk (chunk 7) instead of all 10!
        Map<String, Object> exactLookup = svc.lookupByItem("item:minecraft:rare_quantum_box@0", null, "output", null, 20, 0);
        Assert.assertEquals(Integer.valueOf(1), exactLookup.get("count"));
        Assert.assertEquals(Integer.valueOf(1), exactLookup.get("scannedChunks"));

        // Wildcard recipe (meta=32767) matches non-zero-meta variant item:minecraft:planks@2 scanning ONLY 1 chunk!
        Map<String, Object> wildLookup = svc.lookupByItem("item:minecraft:planks@2", null, "input", null, 20, 0);
        Assert.assertEquals(Integer.valueOf(1), wildLookup.get("count"));
        Assert.assertEquals(Integer.valueOf(1), wildLookup.get("scannedChunks"));

        // Text search for "quantum" also prunes via inverted index to 1 chunk!
        Map<String, Object> textSearch = svc.searchServerFallback("quantum", null, 20);
        Assert.assertEquals(Integer.valueOf(1), textSearch.get("count"));
        Assert.assertEquals(Integer.valueOf(1), textSearch.get("scannedChunks"));

        // Deleting a middle chunk (chunk_4.json) MUST cause cold reload to invalidate index cleanly
        File middleChunk = new File(svc.getChunksDir(), "chunk_4.json");
        Assert.assertTrue(middleChunk.delete());
        RecipeIndexService reloaded = new RecipeIndexService(new MockContext(dir), bridge, 10, 1000);
        Assert.assertEquals("Missing middle chunk must reset status to empty", "empty", reloaded.getMeta().get("status"));
    }

    private static RecipeRecord makeItemRecipe(String id, String cat, String catLabel,
        long eut, int durationTicks, int special,
        String inReg, int inMeta, String inName, int inAmt,
        String outReg, int outMeta, String outName, int outAmt) {
        RecipeRecord r = new RecipeRecord();
        r.id = id;
        r.cat = cat;
        r.catLabel = catLabel;
        r.eut = eut;
        r.durationTicks = durationTicks;
        r.special = special;
        String inKey = "item:" + inReg + "@" + inMeta;
        String outKey = "item:" + outReg + "@" + outMeta;
        r.inputs.add(new RecipeStackRef(inKey, inKey, inName, inReg, inMeta, inAmt, false));
        r.outputs.add(new RecipeStackRef(outKey, outKey, outName, outReg, outMeta, outAmt, false));
        return r;
    }

    private static final class MockRecipeBridge implements RecipeCollectorBridge {
        final List<RecipeRecord> recipes = new ArrayList<RecipeRecord>();
        boolean available = true;
        boolean gtAvailable = true;

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public boolean isGtAvailable() {
            return gtAvailable;
        }

        @Override
        public CollectionResult collect(int maxRecipes) {
            int cap = maxRecipes > 0 ? maxRecipes : DEFAULT_MAX_RECIPES;
            boolean truncated = recipes.size() > cap;
            List<RecipeRecord> copy = new ArrayList<RecipeRecord>(Math.min(recipes.size(), cap));
            for (int i = 0; i < recipes.size() && i < cap; i++) {
                copy.add(recipes.get(i));
            }
            return new CollectionResult(copy, gtAvailable, truncated, 0);
        }
    }

    private static final class MockAssetRegistry implements AssetRegistry {
        final Map<String, String> localizedNames = new LinkedHashMap<String, String>();
        final Map<String, String> translations = new LinkedHashMap<String, String>();
        final List<String> registeredIcons = new ArrayList<String>();
        final List<String> requestedNames = new ArrayList<String>();

        @Override
        public void registerIconDescriptor(String key, String kind, String regName, int meta) {
            if (!registeredIcons.contains(key)) {
                registeredIcons.add(key);
            }
        }

        @Override
        public boolean hasCachedIcon(String key) {
            return false;
        }

        @Override
        public String getLocalizedName(String key) {
            return localizedNames.get(key);
        }

        @Override
        public void requestLocalizedName(String key, String kind, String regName, int meta) {
            if (!requestedNames.contains(key)) {
                requestedNames.add(key);
            }
        }

        @Override
        public String translate(String langKey) {
            return translations.get(langKey);
        }

        @Override
        public int translationCount() {
            return translations.size();
        }
    }

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final AssetRegistry assets;
        final Logger log = LogManager.getLogger("RecipeTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, ContractHandler> contracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, Long> stageTimings = new LinkedHashMap<String, Long>();
        final Map<String, Integer> cacheCounts = new LinkedHashMap<String, Integer>();

        MockContext(File dir) {
            this(dir, null);
        }

        MockContext(File dir, AssetRegistry assets) {
            this.dir = dir;
            this.assets = assets;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "recipe"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override
                public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {
                    contracts.put("recipe." + name + ".v" + version, handler);
                }

                @Override
                public boolean isAvailable(String contractKey) {
                    return contracts.containsKey(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    ContractHandler h = contracts.get(contractKey);
                    if (h == null) {
                        return CompletableFuture.completedFuture(ContractResult.error("extension_unavailable", "missing"));
                    }
                    try {
                        return h.handle(payload);
                    } catch (Exception e) {
                        return CompletableFuture.completedFuture(ContractResult.error("internal_error", e.getMessage()));
                    }
                }

                @Override
                public ContractResult callOnMainSync(String contractKey, Object payload) {
                    return ContractResult.error("unsupported", "unsupported");
                }
            };
        }

        @Override
        public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) { return null; }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }

        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            try {
                return CompletableFuture.completedFuture(task.call());
            } catch (Exception e) {
                CompletableFuture<T> cf = new CompletableFuture<T>();
                cf.completeExceptionally(e);
                return cf;
            }
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}
        @Override public SessionQuery sessions() { return null; }
        @Override public AssetRegistry assets() { return assets; }

        @Override
        public void recordStageTiming(String category, String stage, long elapsedNs) {
            stageTimings.put(category + ":" + stage, Long.valueOf(elapsedNs));
        }

        @Override
        public void recordCacheCount(String cacheKey, int entries) {
            cacheCounts.put(cacheKey, Integer.valueOf(entries));
        }
    }
}
