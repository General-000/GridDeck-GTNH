package com.general000.griddeck.ext.storageplus;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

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
import com.general000.griddeck.ext.storageplus.bridge.InfinityCellBridge;
import com.general000.griddeck.ext.storageplus.bridge.StoragePlusModProbe;
import com.google.gson.JsonObject;

/**
 * Unit tests for {@link StoragePlusExtension} (OR-semantics combo extension, dynamic panels &amp;
 * capabilities, sub-mod bridge health reporting, clean fallback when mods are absent, write guard &amp;
 * audit logging, and InfinityCell {@code .dat} audit).
 */
public class StoragePlusExtensionTest {

    @Rule
    public TemporaryFolder tmpFolder = new TemporaryFolder();

    private static StoragePlusModProbe probeWith(final Map<String, String> loadedVersions) {
        return new StoragePlusModProbe(new StoragePlusModProbe.ModPresence() {
            @Override
            public boolean isModLoaded(String modId) {
                return loadedVersions.containsKey(modId);
            }

            @Override
            public String getModVersion(String modId) {
                String v = loadedVersions.get(modId);
                return v != null ? v : "not_loaded";
            }
        });
    }

    private static Map<String, String> modMap(String... pairs) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            m.put(pairs[i], pairs[i + 1]);
        }
        return m;
    }

    private static final class RecordingContext implements GridDeckContext {

        final Logger logger = LogManager.getLogger("StoragePlusTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, String[]> bridgeHealth = new LinkedHashMap<String, String[]>();
        final List<String[]> audits = new ArrayList<String[]>();

        @Override
        public int coreApiVersion() {
            return 3;
        }

        @Override
        public String extensionId() {
            return StoragePlusExtension.EXT_ID;
        }

        @Override
        public Logger logger() {
            return logger;
        }

        @Override
        public File dataDir() {
            return new File(".");
        }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
        }

        @Override
        public void registerBinaryHandler(BinaryMessageHandler handler) {}

        @Override
        public void publishText(String subTopic, String eventAction, Object payload) {}

        @Override
        public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}

        @Override
        public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return null;
        }

        @Override
        public TierRegistry tiers() {
            return null;
        }

        @Override
        public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}

        @Override
        public void notifyCapabilitiesChanged() {}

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

        @Override
        public void scheduleTickSliced(String jobId, TickSliceJob job) {}

        @Override
        public void scheduleAsync(String taskId, Runnable task, long periodMs) {}

        @Override
        public void cancelTask(String taskId) {}

        @Override
        public SessionQuery sessions() {
            return null;
        }

        @Override
        public AssetRegistry assets() {
            return null;
        }

        @Override
        public void reportBridgeHealth(String bridgeName, String status, String detectedVersion, String detail) {
            bridgeHealth.put(bridgeName, new String[] { status, detectedVersion, detail });
        }

        @Override
        public void recordAudit(String category, String actor, String action, String target, String details) {
            audits.add(new String[] { category, actor, action, target, details });
        }
    }

    @Test
    public void metadataAndOrRequiredModsMatchSpec() {
        StoragePlusExtension ext = new StoragePlusExtension();
        assertEquals("storage_plus", ext.id());
        assertEquals("抽屉与 AE2 仓储拓展", ext.displayName());
        assertEquals("1.0.0", ext.version());
        assertEquals(3, ext.minCoreApi());
        assertTrue("Combo extension must use OR semantics", ext.matchAnyRequiredMod());

        Set<String> expectedMods = new HashSet<String>(
            Arrays.asList("functionalstorage", "ae2patterngen", "aeinfinitycell", "ae2thing", "wtct"));
        assertEquals(expectedMods, ext.requiredMods());
        assertEquals(5, ext.requiredMods().size());
    }

    @Test
    public void providedPanelsAndCapabilitiesReflectLoadedSubMods() {
        // 1. None loaded
        StoragePlusExtension none = new StoragePlusExtension(probeWith(Collections.<String, String>emptyMap()));
        assertTrue(none.providedPanels().isEmpty());
        assertTrue(none.capabilities().isEmpty());

        // 2. Only functionalstorage -> exposes drawers panel + functionalstorage cap only
        StoragePlusExtension onlyFs = new StoragePlusExtension(probeWith(modMap("functionalstorage", "1.3.0")));
        assertEquals(Collections.singleton("storage_plus.drawers"), onlyFs.providedPanels());
        assertEquals(Collections.singleton("ext.storage_plus.functionalstorage"), onlyFs.capabilities());

        // 3. Only ae2patterngen -> no drawers panel, only patterngen cap
        StoragePlusExtension onlyPg = new StoragePlusExtension(probeWith(modMap("ae2patterngen", "1.1.2")));
        assertTrue(onlyPg.providedPanels().isEmpty());
        assertEquals(Collections.singleton("ext.storage_plus.patterngen"), onlyPg.capabilities());

        // 4. Only aeinfinitycell -> infinitycell cap only
        StoragePlusExtension onlyInf = new StoragePlusExtension(probeWith(modMap("aeinfinitycell", "2.0.1")));
        assertTrue(onlyInf.providedPanels().isEmpty());
        assertEquals(Collections.singleton("ext.storage_plus.infinitycell"), onlyInf.capabilities());

        // 5. Only wtct -> wireless cap only
        StoragePlusExtension onlyWtct = new StoragePlusExtension(probeWith(modMap("wtct", "1.0.4")));
        assertTrue(onlyWtct.providedPanels().isEmpty());
        assertEquals(Collections.singleton("ext.storage_plus.wireless"), onlyWtct.capabilities());

        // 6. Only ae2thing -> both infinitycell and wireless caps (no drawers panel)
        StoragePlusExtension onlyAe2t = new StoragePlusExtension(probeWith(modMap("ae2thing", "1.4.0")));
        assertTrue(onlyAe2t.providedPanels().isEmpty());
        assertEquals(
            new HashSet<String>(Arrays.asList("ext.storage_plus.infinitycell", "ext.storage_plus.wireless")),
            onlyAe2t.capabilities());

        // 7. All 5 loaded -> drawers panel + all 4 capabilities
        StoragePlusExtension all = new StoragePlusExtension(probeWith(modMap(
            "functionalstorage", "1.3.0",
            "ae2patterngen", "1.1.2",
            "aeinfinitycell", "2.0.1",
            "ae2thing", "1.4.0",
            "wtct", "1.0.4")));
        assertEquals(Collections.singleton("storage_plus.drawers"), all.providedPanels());
        assertEquals(
            new HashSet<String>(Arrays.asList(
                "ext.storage_plus.functionalstorage",
                "ext.storage_plus.patterngen",
                "ext.storage_plus.infinitycell",
                "ext.storage_plus.wireless")),
            all.capabilities());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void cleanFallbackWhenModsAreAbsentAndBridgeHealthReported() throws Exception {
        StoragePlusExtension ext = new StoragePlusExtension(probeWith(Collections.<String, String>emptyMap()));
        RecordingContext ctx = new RecordingContext();
        ext.onEnable(ctx);

        // All 5 sub-mods reported as SKIPPED with not_loaded version
        assertEquals(5, ctx.bridgeHealth.size());
        for (String modId : Arrays.asList("functionalstorage", "ae2patterngen", "aeinfinitycell", "ae2thing", "wtct")) {
            assertTrue("Missing health report for " + modId, ctx.bridgeHealth.containsKey(modId));
            assertEquals("SKIPPED", ctx.bridgeHealth.get(modId)[0]);
            assertEquals("not_loaded", ctx.bridgeHealth.get(modId)[1]);
        }

        // All 6 RPC handlers registered
        assertTrue(ctx.handlers.containsKey("drawers"));
        assertTrue(ctx.handlers.containsKey("drawer.lock"));
        assertTrue(ctx.handlers.containsKey("patterngen.status"));
        assertTrue(ctx.handlers.containsKey("patterngen.generate"));
        assertTrue(ctx.handlers.containsKey("infinity"));
        assertTrue(ctx.handlers.containsKey("wireless"));

        // Read endpoints degrade cleanly with empty collections & available=false
        Map<String, Object> drawers = (Map<String, Object>) ctx.handlers.get("drawers").handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, drawers.get("available"));
        assertTrue(((List<?>) drawers.get("controllers")).isEmpty());
        assertTrue(((List<?>) drawers.get("adaptiveMatrices")).isEmpty());
        assertTrue(((List<?>) drawers.get("drawers")).isEmpty());
        assertTrue(((List<?>) drawers.get("enderFrequencies")).isEmpty());

        Map<String, Object> pg = (Map<String, Object>) ctx.handlers.get("patterngen.status").handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, pg.get("available"));
        assertEquals(Boolean.FALSE, pg.get("caching"));
        assertEquals(Integer.valueOf(64), pg.get("maxGenerateLimit"));

        Map<String, Object> inf = (Map<String, Object>) ctx.handlers.get("infinity").handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, inf.get("infinityAvailable"));
        assertEquals(Boolean.FALSE, inf.get("ae2ThingAvailable"));
        assertTrue(((List<?>) inf.get("infinityCells")).isEmpty());
        assertTrue(((List<?>) inf.get("ae2ThingDisks")).isEmpty());

        Map<String, Object> wl = (Map<String, Object>) ctx.handlers.get("wireless").handle("s1", "Steve", false, null);
        assertEquals(Boolean.FALSE, wl.get("wtctAvailable"));
        assertEquals(Boolean.FALSE, wl.get("ae2ThingAvailable"));
        assertTrue(((List<?>) wl.get("netHubs")).isEmpty());
        assertTrue(((List<?>) wl.get("patternMappings")).isEmpty());
        assertTrue(((List<?>) wl.get("wirelessDistributors")).isEmpty());
        assertTrue(((List<?>) wl.get("debugHistory")).isEmpty());

        ext.onDisable();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void writeHandlersEnforceGuestRestrictionClampLimitAndAudit() throws Exception {
        StoragePlusExtension ext = new StoragePlusExtension(probeWith(modMap(
            "functionalstorage", "1.3.5",
            "ae2patterngen", "1.2.0")));
        RecordingContext ctx = new RecordingContext();
        ext.onEnable(ctx);

        // Simulated loaded mods without jar classes on classpath report FALLBACK with detected version
        assertEquals("FALLBACK", ctx.bridgeHealth.get("functionalstorage")[0]);
        assertEquals("1.3.5", ctx.bridgeHealth.get("functionalstorage")[1]);
        assertEquals("FALLBACK", ctx.bridgeHealth.get("ae2patterngen")[0]);
        assertEquals("1.2.0", ctx.bridgeHealth.get("ae2patterngen")[1]);
        assertEquals("SKIPPED", ctx.bridgeHealth.get("wtct")[0]);

        // 1. Guest blocked on drawer.lock
        JsonObject lockPayload = new JsonObject();
        lockPayload.addProperty("dim", 0);
        lockPayload.addProperty("x", 10);
        lockPayload.addProperty("y", 64);
        lockPayload.addProperty("z", -20);
        lockPayload.addProperty("locked", true);
        try {
            ctx.handlers.get("drawer.lock").handle("s-guest", "guest@Steve", false, lockPayload);
            fail("Guest must be blocked from drawer.lock");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        // 2. Non-guest executes drawer.lock -> clean fallback + audit entry
        Map<String, Object> lockRes = (Map<String, Object>) ctx.handlers.get("drawer.lock")
            .handle("s-owner", "Steve", false, lockPayload);
        assertEquals(Boolean.FALSE, lockRes.get("ok")); // no MinecraftServer in unit test
        assertEquals(1, ctx.audits.size());
        assertEquals("ext", ctx.audits.get(0)[0]);
        assertEquals("Steve", ctx.audits.get(0)[1]);
        assertEquals("storage_plus.drawer.lock", ctx.audits.get(0)[2]);
        assertEquals("D0(10,64,-20)", ctx.audits.get(0)[3]);

        // 3. Guest blocked on patterngen.generate
        JsonObject genPayload = new JsonObject();
        genPayload.addProperty("recipeMap", "gt.recipe.assembler");
        genPayload.addProperty("query", "circuit");
        genPayload.addProperty("limit", 999);
        try {
            ctx.handlers.get("patterngen.generate").handle("s-guest", "guest@Steve", false, genPayload);
            fail("Guest must be blocked from patterngen.generate");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        // 4. Non-guest executes patterngen.generate -> limit clamped to 64 + audit entry
        Map<String, Object> genRes = (Map<String, Object>) ctx.handlers.get("patterngen.generate")
            .handle("s-owner", "Steve", false, genPayload);
        assertEquals(Integer.valueOf(64), genRes.get("limit"));
        assertEquals("gt.recipe.assembler", genRes.get("recipeMap"));
        assertEquals(2, ctx.audits.size());
        assertEquals("storage_plus.patterngen.generate", ctx.audits.get(1)[2]);
        assertEquals("gt.recipe.assembler", ctx.audits.get(1)[3]);
        assertTrue(ctx.audits.get(1)[4].contains("limit=64"));

        // 5. Missing required args throw IllegalArgumentException
        try {
            ctx.handlers.get("drawer.lock").handle("s-owner", "Steve", false, new JsonObject());
            fail("Expected IllegalArgumentException for missing drawer coordinates");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }
        try {
            ctx.handlers.get("patterngen.generate").handle("s-owner", "Steve", false, new JsonObject());
            fail("Expected IllegalArgumentException for missing recipeMap");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }

        ext.onDisable();
    }

    @Test
    public void infinityCellDatDirectoryAuditDetectsMountedAndOrphanCells() throws Exception {
        File dir = tmpFolder.newFolder("AEInfinityCell");

        // Write a real compressed NBT .dat for an unmounted/orphan cell
        File orphanFile = new File(dir, "11111111-2222-3333-4444-555555555555.dat");
        NBTTagCompound root = new NBTTagCompound();
        NBTTagList items = new NBTTagList();
        NBTTagCompound i1 = new NBTTagCompound();
        i1.setLong("Cnt", 5000000000L);
        items.appendTag(i1);
        NBTTagCompound i2 = new NBTTagCompound();
        i2.setLong("Cnt", 2500L);
        items.appendTag(i2);
        root.setTag("items", items);

        NBTTagList fluids = new NBTTagList();
        NBTTagCompound f1 = new NBTTagCompound();
        f1.setLong("amount", 8000000000L);
        fluids.appendTag(f1);
        root.setTag("fluids", fluids);

        root.setLong("eu", 123456789012L);
        FileOutputStream fos = new FileOutputStream(orphanFile);
        try {
            CompressedStreamTools.writeCompressed(root, fos);
        } finally {
            fos.close();
        }

        // Write a second .dat matching an already-mounted UUID
        String mountedUuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee";
        File mountedFile = new File(dir, mountedUuid + ".dat");
        FileOutputStream fos2 = new FileOutputStream(mountedFile);
        try {
            CompressedStreamTools.writeCompressed(new NBTTagCompound(), fos2);
        } finally {
            fos2.close();
        }

        Map<String, Map<String, Object>> map = new LinkedHashMap<String, Map<String, Object>>();
        Map<String, Object> existingMounted = new LinkedHashMap<String, Object>();
        existingMounted.put("uuid", mountedUuid);
        existingMounted.put("mounted", Boolean.TRUE);
        existingMounted.put("fileBytes", Long.valueOf(0L));
        map.put(mountedUuid, existingMounted);

        InfinityCellBridge bridge = new InfinityCellBridge(probeWith(modMap("aeinfinitycell", "2.0.0")),
            LogManager.getLogger("InfinityTest"));
        bridge.scanDatDirectory(dir, map);

        assertEquals(2, map.size());
        assertTrue(((Long) map.get(mountedUuid).get("fileBytes")).longValue() > 0L);
        assertEquals(Boolean.TRUE, map.get(mountedUuid).get("mounted"));

        Map<String, Object> orphan = map.get("11111111-2222-3333-4444-555555555555");
        assertNotNull(orphan);
        assertEquals(Boolean.FALSE, orphan.get("mounted"));
        assertTrue(((Long) orphan.get("fileBytes")).longValue() > 0L);
        assertEquals(Long.valueOf(2L), orphan.get("itemTypes"));
        assertEquals(Long.valueOf(5000002500L), orphan.get("itemUnits"));
        assertEquals(Long.valueOf(1L), orphan.get("fluidTypes"));
        assertEquals(Long.valueOf(8000000000L), orphan.get("fluidUnits"));
        assertEquals(Long.valueOf(1L), orphan.get("euTypes"));
        assertEquals(Long.valueOf(123456789012L), orphan.get("euUnits"));
    }
}
