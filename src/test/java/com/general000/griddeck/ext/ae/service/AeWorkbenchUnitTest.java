package com.general000.griddeck.ext.ae.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.ae.bridge.AeWorkbenchBridge;
import com.general000.griddeck.ext.ae.model.AeCatalogEntry;
import com.general000.griddeck.ext.ae.model.AePatternEncodeResult;
import com.general000.griddeck.ext.ae.model.AeRecipeSummary;
import com.general000.griddeck.ext.ae.model.AeTerminalAccess;
import com.general000.griddeck.ext.ae.model.AeWorkbenchCraftResult;
import com.general000.griddeck.ext.ae.model.AeWorkbenchPreview;

/**
 * Pure-Java unit tests for AE-3 (W3):
 * 1. Multi-slot same-ingredient merge prevents partial-stock mis-crafting
 * 2. Full-storage SIMULATE guard prevents item loss
 * 3. Mid-MODULATE extract failure triggers complete rollback of already-deducted ingredients (item conservation!)
 * 4. Container (bucket -> empty_bucket) vs GT tool (hammer@dmg -> hammer@(dmg+1) / broken -> null) return semantics
 * 5. Physical terminal gating enforcement & OP settings override persistence
 * 6. Batch hard cap (1..64) & OP-only catalog reload
 */
public class AeWorkbenchUnitTest {

    private File tempDir;
    private Logger log;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("griddeck-ae3-test").toFile();
        log = LogManager.getLogger("AeWorkbenchUnitTest");
    }

    @After
    public void tearDown() {
        deleteRecursive(tempDir);
    }

    @Test
    public void testMidModulateExtractFailureRollsBackDeductedIngredients() {
        final Map<String, Long> storage = new HashMap<String, Long>();
        storage.put("iron", Long.valueOf(10L));
        storage.put("redstone", Long.valueOf(10L));

        // Simulate concurrent race: SIMULATE sees 10 redstone, but MODULATE fails to extract redstone!
        AeWorkbenchTransaction.StorageOps<String> racyOps = new AeWorkbenchTransaction.StorageOps<String>() {
            @Override
            public long simulateExtract(String template, long amount) {
                return Math.min(amount, storage.getOrDefault(template, Long.valueOf(0L)).longValue());
            }

            @Override
            public AeWorkbenchTransaction.Extracted<String> extractModulate(String template, long amount) {
                if ("redstone".equals(template)) {
                    // Concurrent operation stole the redstone!
                    return new AeWorkbenchTransaction.Extracted<String>(null, 0L);
                }
                long cur = storage.getOrDefault(template, Long.valueOf(0L)).longValue();
                long take = Math.min(cur, amount);
                storage.put(template, Long.valueOf(cur - take));
                return new AeWorkbenchTransaction.Extracted<String>(template, take);
            }

            @Override
            public long simulateInject(String stack, long amount) {
                return 0L;
            }

            @Override
            public long injectModulate(String stack, long amount) {
                storage.put(stack, Long.valueOf(storage.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
                return 0L;
            }

            @Override
            public String getContainerItemAfterCraft(String singleConsumed) {
                return null;
            }
        };

        List<AeWorkbenchTransaction.IngredientReq<String>> reqs = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>("iron", "iron", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>("iron", "iron", 1L), // merged to 2 iron
            new AeWorkbenchTransaction.IngredientReq<String>("redstone", "redstone", 1L));

        AeWorkbenchTransaction.Outcome<String> outcome = AeWorkbenchTransaction.execute(
            reqs, "compass", 1L, 1, racyOps, log);

        assertFalse("Craft must fail when second MODULATE extract fails", outcome.ok);
        assertEquals("Iron must be 100% rolled back to original 10!", 10L, storage.get("iron").longValue());
        assertEquals(10L, storage.get("redstone").longValue());
        assertFalse("Output must NOT be inserted on failure", storage.containsKey("compass"));
    }

    @Test
    public void testMultiSlotMergeAndFullStoragePreCheck() {
        final Map<String, Long> storage = new HashMap<String, Long>();
        storage.put("iron", Long.valueOf(1L)); // only 1 iron, recipe needs 2 across 2 slots!
        final boolean[] fullStorage = new boolean[] { false };

        AeWorkbenchTransaction.StorageOps<String> ops = new MapStorageOps(storage, fullStorage);
        List<AeWorkbenchTransaction.IngredientReq<String>> twoIronSlots = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>("iron", "iron", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>("iron", "iron", 1L));

        AeWorkbenchTransaction.Outcome<String> shortRes = AeWorkbenchTransaction.execute(
            twoIronSlots, "plate", 1L, 1, ops, log);
        assertFalse("Must reject when merged requirement (2) > stock (1)", shortRes.ok);
        assertEquals(1L, storage.get("iron").longValue());

        // Now add enough iron, but mark ME storage as full
        storage.put("iron", Long.valueOf(4L));
        fullStorage[0] = true;
        AeWorkbenchTransaction.Outcome<String> fullRes = AeWorkbenchTransaction.execute(
            twoIronSlots, "plate", 1L, 1, ops, log);
        assertFalse("Must reject when ME storage cannot fit output", fullRes.ok);
        assertEquals("No iron may be deducted when ME is full", 4L, storage.get("iron").longValue());
    }

    @Test
    public void testContainerAndGtToolReturnSemantics() {
        final Map<String, Long> storage = new HashMap<String, Long>();
        storage.put("water_bucket", Long.valueOf(2L));
        storage.put("gt_hammer", Long.valueOf(1L));
        storage.put("gt_consumable_tool", Long.valueOf(1L));
        storage.put("ingot", Long.valueOf(4L));

        AeWorkbenchTransaction.StorageOps<String> ops = new MapStorageOps(storage, new boolean[] { false }) {
            @Override
            public String getContainerItemAfterCraft(String singleConsumed) {
                if ("water_bucket".equals(singleConsumed)) return "empty_bucket"; // Container class
                if ("gt_hammer".equals(singleConsumed)) return "gt_hammer_damaged"; // GT tool with durability left
                if ("gt_consumable_tool".equals(singleConsumed)) return null; // GT tool broken / consumed
                return null;
            }
        };

        List<AeWorkbenchTransaction.IngredientReq<String>> reqs = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>("water_bucket", "water_bucket", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>("gt_hammer", "gt_hammer", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>("gt_consumable_tool", "gt_consumable_tool", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>("ingot", "ingot", 2L));

        AeWorkbenchTransaction.Outcome<String> out = AeWorkbenchTransaction.execute(reqs, "gt_plate", 1L, 1, ops, log);
        assertTrue(out.ok);
        assertEquals(1L, storage.get("gt_plate").longValue());
        assertEquals("Empty bucket must return to ME", 1L, storage.get("empty_bucket").longValue());
        assertEquals("Damaged GT hammer must return to ME", 1L, storage.get("gt_hammer_damaged").longValue());
        assertEquals("Broken GT consumable tool must be consumed (0 left)", 0L, storage.get("gt_consumable_tool").longValue());
    }

    @Test
    public void testPhysicalTerminalGatingAndOpOverrideAndBatchCap() throws Exception {
        AeSettingsStore store = new AeSettingsStore(tempDir, log);
        assertTrue("Default requirePhysicalTerminal must be true", store.isRequirePhysicalTerminal());

        StubWorkbenchBridge bridge = new StubWorkbenchBridge();
        AeTerminalWorkbenchService svc = new AeTerminalWorkbenchService(new InlineContext(tempDir, log), bridge, store);

        // 1. Strict gating rejects crafting when craftingOnline == 0
        try {
            svc.craftWorkbench("b1", Collections.singletonList(new AeWorkbenchBridge.SlotInput(0, "item:wood@0", 1L)), 1);
            fail("Expected SecurityException when crafting terminal not online");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("ME 合成终端"));
        }

        // 2. Non-OP cannot override settings or reload catalog
        try {
            svc.setSettings(false, false);
            fail("Expected SecurityException for non-OP settings.set");
        } catch (SecurityException expected) {}
        try {
            svc.reloadCatalog(false);
            fail("Expected SecurityException for non-OP catalog.reload");
        } catch (SecurityException expected) {}

        // 3. OP overrides requirePhysicalTerminal=false and persists across reload
        svc.setSettings(true, false);
        AeSettingsStore reloaded = new AeSettingsStore(tempDir, log);
        assertFalse(reloaded.isRequirePhysicalTerminal());

        // Now crafting succeeds, while times=65 is still rejected by hard cap 1..64
        AeWorkbenchCraftResult ok = svc.craftWorkbench(
            "b1", Collections.singletonList(new AeWorkbenchBridge.SlotInput(0, "item:wood@0", 1L)), 4);
        assertTrue(ok.ok);
        try {
            svc.craftWorkbench("b1", Collections.singletonList(new AeWorkbenchBridge.SlotInput(0, "item:wood@0", 1L)), 65);
            fail("Expected IllegalArgumentException for times > 64");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("64"));
        }

        // 4. OP reloadCatalog clears cache cleanly
        Map<String, Object> rel = svc.reloadCatalog(true);
        assertEquals(Boolean.TRUE, rel.get("reloaded"));
        assertTrue(bridge.cacheInvalidated);
    }

    @Test
    public void testPartialOutputLeftoverExtractsBackAndRollsBackIngredients() {
        final Map<String, Long> storage = new HashMap<String, Long>();
        storage.put("wood", Long.valueOf(10L));

        // Storage simulates full capacity, but on MODULATE only 2 of 4 planks fit (outLeftover = 2)!
        AeWorkbenchTransaction.StorageOps<String> partialOutOps = new AeWorkbenchTransaction.StorageOps<String>() {
            @Override
            public long simulateExtract(String template, long amount) {
                return Math.min(amount, storage.getOrDefault(template, Long.valueOf(0L)).longValue());
            }

            @Override
            public AeWorkbenchTransaction.Extracted<String> extractModulate(String template, long amount) {
                long cur = storage.getOrDefault(template, Long.valueOf(0L)).longValue();
                long take = Math.min(cur, amount);
                storage.put(template, Long.valueOf(cur - take));
                return new AeWorkbenchTransaction.Extracted<String>(template, take);
            }

            @Override
            public long simulateInject(String stack, long amount) {
                return 0L; // Simulates OK before concurrent fill
            }

            @Override
            public long injectModulate(String stack, long amount) {
                if ("planks".equals(stack)) {
                    // Only 2 out of 4 fit; 2 leftover!
                    long accepted = Math.min(2L, amount);
                    storage.put(stack, Long.valueOf(storage.getOrDefault(stack, Long.valueOf(0L)).longValue() + accepted));
                    return amount - accepted;
                }
                storage.put(stack, Long.valueOf(storage.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
                return 0L;
            }

            @Override
            public String getContainerItemAfterCraft(String singleConsumed) {
                return null;
            }
        };

        List<AeWorkbenchTransaction.IngredientReq<String>> reqs = Collections.singletonList(
            new AeWorkbenchTransaction.IngredientReq<String>(0, "wood", "wood", 1L));

        AeWorkbenchTransaction.Outcome<String> outcome = AeWorkbenchTransaction.execute(
            reqs, "planks", 4L, 1, partialOutOps, log);

        assertFalse("Partial output leftover must abort craft and roll back", outcome.ok);
        assertEquals(0, outcome.batchesCrafted);
        assertEquals(0L, outcome.totalProduced);
        assertEquals("Partially inserted planks (2) MUST be extracted back to 0!", 0L,
            storage.getOrDefault("planks", Long.valueOf(0L)).longValue());
        assertEquals("Wood must be 100% rolled back to 10!", 10L, storage.get("wood").longValue());
    }

    @Test
    public void testContainerPreCheckAndNonVoidingOverflowDrop() {
        // Case A: Full cell types block damaged GT Hammer on SIMULATE -> rejected BEFORE deducting ingredients!
        final Map<String, Long> storageA = new HashMap<String, Long>();
        storageA.put("gt_hammer", Long.valueOf(1L));
        storageA.put("ingot", Long.valueOf(4L));

        AeWorkbenchTransaction.StorageOps<String> fullToolTypeOps = new AeWorkbenchTransaction.StorageOps<String>() {
            @Override
            public long simulateExtract(String template, long amount) {
                return Math.min(amount, storageA.getOrDefault(template, Long.valueOf(0L)).longValue());
            }

            @Override
            public AeWorkbenchTransaction.Extracted<String> extractModulate(String template, long amount) {
                long cur = storageA.getOrDefault(template, Long.valueOf(0L)).longValue();
                long take = Math.min(cur, amount);
                storageA.put(template, Long.valueOf(cur - take));
                return new AeWorkbenchTransaction.Extracted<String>(template, take);
            }

            @Override
            public long simulateInject(String stack, long amount) {
                // Output fits, but damaged GT Hammer requires a new cell type and CANNOT fit!
                return "gt_hammer_damaged".equals(stack) ? amount : 0L;
            }

            @Override
            public long injectModulate(String stack, long amount) {
                storageA.put(stack, Long.valueOf(storageA.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
                return 0L;
            }

            @Override
            public String getContainerItemAfterCraft(String singleConsumed) {
                return "gt_hammer".equals(singleConsumed) ? "gt_hammer_damaged" : null;
            }
        };

        List<AeWorkbenchTransaction.IngredientReq<String>> reqsA = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>(0, "gt_hammer", "gt_hammer", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>(1, "ingot", "ingot", 2L));

        AeWorkbenchTransaction.Outcome<String> blocked = AeWorkbenchTransaction.execute(
            reqsA, "plate", 1L, 1, fullToolTypeOps, log);
        assertFalse("Must refuse craft when returned GT tool cannot fit in ME", blocked.ok);
        assertEquals("GT Hammer must remain untouched in ME", 1L, storageA.get("gt_hammer").longValue());
        assertEquals("Ingots must remain untouched in ME", 4L, storageA.get("ingot").longValue());

        // Case B: Mid-tick container overflow drops safely via dropLeftoverInWorld, uses actual stackSize, and halts further batches!
        final Map<String, Long> storageB = new HashMap<String, Long>();
        storageB.put("multi_capsule", Long.valueOf(4L));
        storageB.put("ingot", Long.valueOf(4L));
        final Map<String, Long> droppedInWorld = new HashMap<String, Long>();

        AeWorkbenchTransaction.StorageOps<String> midTickOverflowOps = new AeWorkbenchTransaction.StorageOps<String>() {
            @Override
            public long simulateExtract(String template, long amount) {
                return Math.min(amount, storageB.getOrDefault(template, Long.valueOf(0L)).longValue());
            }

            @Override
            public AeWorkbenchTransaction.Extracted<String> extractModulate(String template, long amount) {
                long cur = storageB.getOrDefault(template, Long.valueOf(0L)).longValue();
                long take = Math.min(cur, amount);
                storageB.put(template, Long.valueOf(cur - take));
                return new AeWorkbenchTransaction.Extracted<String>(template, take);
            }

            @Override
            public long simulateInject(String stack, long amount) {
                return 0L;
            }

            @Override
            public long injectModulate(String stack, long amount) {
                if ("empty_capsule".equals(stack)) {
                    // Only 1 fits; remaining (amount - 1) overflows mid-tick!
                    long accepted = Math.min(1L, amount);
                    storageB.put(stack, Long.valueOf(storageB.getOrDefault(stack, Long.valueOf(0L)).longValue() + accepted));
                    return amount - accepted;
                }
                storageB.put(stack, Long.valueOf(storageB.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
                return 0L;
            }

            @Override
            public String getContainerItemAfterCraft(String singleConsumed) {
                return "multi_capsule".equals(singleConsumed) ? "empty_capsule" : null;
            }

            @Override
            public long getStackSize(String stack) {
                return "empty_capsule".equals(stack) ? 2L : 1L;
            }

            @Override
            public void dropLeftoverInWorld(String stack, long amount) {
                droppedInWorld.put(stack, Long.valueOf(droppedInWorld.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
            }
        };

        List<AeWorkbenchTransaction.IngredientReq<String>> reqsB = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>(0, "multi_capsule", "multi_capsule", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>(1, "ingot", "ingot", 1L));

        AeWorkbenchTransaction.Outcome<String> overflowRes = AeWorkbenchTransaction.execute(
            reqsB, "plate", 1L, 3, midTickOverflowOps, log);
        assertTrue(overflowRes.ok);
        assertEquals("Must stop immediately after container overflow on batch 1 (refuse batches 2 & 3)", 1,
            overflowRes.batchesCrafted);
        assertEquals("1 empty_capsule entered ME", 1L, storageB.get("empty_capsule").longValue());
        assertEquals("Remaining 1 empty_capsule (from stackSize=2) MUST be dropped in world, never voided!", 1L,
            droppedInWorld.get("empty_capsule").longValue());
    }

    @Test
    public void testDuplicateSlotIndicesAreDeduplicatedBeforeDeduction() {
        final Map<String, Long> storage = new HashMap<String, Long>();
        storage.put("iron", Long.valueOf(10L));
        storage.put("stick", Long.valueOf(10L));

        AeWorkbenchTransaction.StorageOps<String> ops = new MapStorageOps(storage, new boolean[] { false });

        // Adversarial client sends duplicate entries for slot=0 (two "iron" entries claiming slot 0) + slot=1 ("stick")
        List<AeWorkbenchTransaction.IngredientReq<String>> dupSlots = Arrays.asList(
            new AeWorkbenchTransaction.IngredientReq<String>(0, "iron", "iron", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>(0, "iron", "iron", 1L),
            new AeWorkbenchTransaction.IngredientReq<String>(1, "stick", "stick", 1L));

        List<AeWorkbenchTransaction.IngredientReq<String>> merged = AeWorkbenchTransaction.mergeSlotIngredients(dupSlots);
        assertEquals(2, merged.size());
        assertEquals("Duplicate slot 0 must deduplicate to 1 iron, NOT 2!", 1L, merged.get(0).perBatch);

        AeWorkbenchTransaction.Outcome<String> out = AeWorkbenchTransaction.execute(dupSlots, "sword", 1L, 1, ops, log);
        assertTrue(out.ok);
        assertEquals("Only 1 iron should be deducted for deduplicated slot 0", 9L, storage.get("iron").longValue());
        assertEquals(9L, storage.get("stick").longValue());
    }

    // ---- Test Doubles ----

    private static class MapStorageOps implements AeWorkbenchTransaction.StorageOps<String> {
        private final Map<String, Long> storage;
        private final boolean[] full;

        MapStorageOps(Map<String, Long> storage, boolean[] full) {
            this.storage = storage;
            this.full = full;
        }

        @Override
        public long simulateExtract(String template, long amount) {
            return Math.min(amount, storage.getOrDefault(template, Long.valueOf(0L)).longValue());
        }

        @Override
        public AeWorkbenchTransaction.Extracted<String> extractModulate(String template, long amount) {
            long cur = storage.getOrDefault(template, Long.valueOf(0L)).longValue();
            long take = Math.min(cur, amount);
            storage.put(template, Long.valueOf(cur - take));
            return new AeWorkbenchTransaction.Extracted<String>(template, take);
        }

        @Override
        public long simulateInject(String stack, long amount) {
            return full[0] ? amount : 0L;
        }

        @Override
        public long injectModulate(String stack, long amount) {
            if (full[0]) return amount;
            storage.put(stack, Long.valueOf(storage.getOrDefault(stack, Long.valueOf(0L)).longValue() + amount));
            return 0L;
        }

        @Override
        public String getContainerItemAfterCraft(String singleConsumed) {
            return null;
        }
    }

    private static final class StubWorkbenchBridge implements AeWorkbenchBridge {
        boolean cacheInvalidated = false;

        @Override public boolean isAvailable() { return true; }
        @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.ae.workbench.craft"); }

        @Override
        public AeTerminalAccess inspectTerminalAccessOnMainThread(String bridgeId, boolean requirePhysicalTerminal) {
            return AeTerminalAccess.evaluate(requirePhysicalTerminal, 0, 0, 0, 0, 16L);
        }

        @Override
        public AeWorkbenchPreview previewWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, AssetRegistry assets) {
            AeWorkbenchPreview p = new AeWorkbenchPreview();
            p.valid = true;
            p.maxCraftable = 16L;
            return p;
        }

        @Override
        public AeWorkbenchCraftResult craftWorkbenchOnMainThread(String bridgeId, List<SlotInput> slots, int times, AssetRegistry assets) {
            AeWorkbenchCraftResult r = new AeWorkbenchCraftResult();
            r.ok = true;
            r.craftedBatches = times;
            r.totalProduced = times * 4L;
            return r;
        }

        @Override public List<AeRecipeSummary> searchRecipesOnMainThread(String bridgeId, String query, int limit, AssetRegistry assets) { return Collections.emptyList(); }
        @Override public List<AeCatalogEntry> searchCatalogOnMainThread(String bridgeId, String query, String stackType, int limit, AssetRegistry assets) { return Collections.emptyList(); }
        @Override public void invalidateCatalogCache() { cacheInvalidated = true; }

        @Override
        public AePatternEncodeResult encodePatternOnMainThread(String bridgeId, String mode, List<SlotInput> inputs,
            List<SlotInput> outputs, boolean substitute, boolean beSubstitute, String destination, String interfaceId,
            String author, AssetRegistry assets) {
            AePatternEncodeResult r = new AePatternEncodeResult();
            r.encoded = true;
            return r;
        }

        @Override
        public RemovePatternOutcome removeInterfacePatternOnMainThread(String bridgeId, String interfaceId, int slot, boolean clearToBlank) {
            return new RemovePatternOutcome(true, true, "ok");
        }
    }

    private static final class InlineContext implements GridDeckContext {
        private final File dataDir;
        private final Logger log;

        InlineContext(File dataDir, Logger log) {
            this.dataDir = dataDir;
            this.log = log;
        }

        @Override public int coreApiVersion() { return 1; }
        @Override public String extensionId() { return "ae"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dataDir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public ContractRegistry contracts() { return null; }
        @Override public TierRegistry tiers() { return null; }
        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}

        @Override
        public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
            CompletableFuture<T> f = new CompletableFuture<T>();
            try {
                f.complete(task.call());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
            return f;
        }

        @Override public void scheduleTickSliced(String jobId, TickSliceJob job) {}
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) {}
        @Override public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 0; }
                @Override public boolean isSessionConnected(String sessionId) { return false; }
                @Override public String getUsername(String sessionId) { return "test"; }
                @Override public boolean isOp(String sessionId) { return true; }
                @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
            };
        }

        @Override
        public AssetRegistry assets() {
            return new AssetRegistry() {
                @Override public void registerIconDescriptor(String key, String kind, String regName, int meta) {}
                @Override public boolean hasCachedIcon(String key) { return false; }
            };
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] cs = f.listFiles();
            if (cs != null) {
                for (File c : cs) deleteRecursive(c);
            }
        }
        f.delete();
    }
}
