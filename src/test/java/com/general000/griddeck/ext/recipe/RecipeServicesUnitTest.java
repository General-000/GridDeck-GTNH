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

        // Verify category summaries ordering & counts
        List<RecipeIndexMeta.CategorySummary> cats = (List<RecipeIndexMeta.CategorySummary>) meta1.get("categories");
        Assert.assertEquals(3, cats.size());
        Assert.assertEquals("minecraft.crafting", cats.get(0).id);
        Assert.assertEquals(300, cats.get(0).count);
        Assert.assertEquals("minecraft.smelting", cats.get(1).id);
        Assert.assertEquals(100, cats.get(1).count);
        Assert.assertEquals("gt.recipe.assembler", cats.get(2).id);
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
        Assert.assertEquals("Assembling Machine", firstGt.categoryName);
        Assert.assertEquals(120L, firstGt.eut);
        Assert.assertEquals(240, firstGt.durationTicks);
        Assert.assertEquals(3, firstGt.inputs.size());
        Assert.assertEquals(0, firstGt.inputs.get(1).amount); // non-consumed circuit preserved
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
        Assert.assertEquals("2.0.0-alpha.3", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());
        Assert.assertEquals(Collections.singleton("recipe.library"), ext.providedPanels());
        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.recipe.read"));
        Assert.assertTrue(caps.contains("ext.recipe.search"));
        Assert.assertTrue(caps.contains("ext.recipe.rebuild"));

        ext.onEnable(ctx);

        // Verify handlers & contracts registered
        Assert.assertTrue(ctx.handlers.containsKey("meta"));
        Assert.assertTrue(ctx.handlers.containsKey("rebuild"));
        Assert.assertTrue(ctx.handlers.containsKey("clear"));
        Assert.assertTrue(ctx.handlers.containsKey("chunk"));
        Assert.assertTrue(ctx.handlers.containsKey("search"));
        Assert.assertTrue(ctx.contracts.containsKey("recipe.ops.refresh.v1"));
        Assert.assertTrue(ctx.contracts.containsKey("recipe.search.v1"));

        // Rebuild via handler
        Map<String, Object> rebuildRes = (Map<String, Object>) ctx.handlers.get("rebuild")
            .handle("s1", "Steve", false, new JsonObject());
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

    private static final class MockContext implements GridDeckContext {
        final File dir;
        final Logger log = LogManager.getLogger("RecipeTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, ContractHandler> contracts = new LinkedHashMap<String, ContractHandler>();
        final Map<String, Long> stageTimings = new LinkedHashMap<String, Long>();
        final Map<String, Integer> cacheCounts = new LinkedHashMap<String, Integer>();

        MockContext(File dir) {
            this.dir = dir;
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
        @Override public AssetRegistry assets() { return null; }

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
