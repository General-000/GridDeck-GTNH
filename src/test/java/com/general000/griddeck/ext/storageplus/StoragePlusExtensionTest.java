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
import java.util.Collection;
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

import com.general000.griddeck.core.spi.AccessMode;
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
import com.general000.griddeck.ext.storageplus.bridge.FunctionalStorageBridge;
import com.general000.griddeck.ext.storageplus.bridge.InfinityCellBridge;
import com.general000.griddeck.ext.storageplus.bridge.PatternGenBridge;
import com.general000.griddeck.ext.storageplus.bridge.StoragePlusModProbe;
import com.google.gson.JsonObject;

/**
 * Unit tests for {@link StoragePlusExtension}.
 */
public class StoragePlusExtensionTest {

    @Rule
    public TemporaryFolder tmpFolder = new TemporaryFolder();

    private static StoragePlusModProbe probeWith(final Map<String, String> loadedVersions) {
        return new StoragePlusModProbe(new StoragePlusModProbe.ModPresence() {
            @Override public boolean isModLoaded(String modId) { return loadedVersions.containsKey(modId); }
            @Override public String getModVersion(String modId) {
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

    private static final class MockSessionQuery implements SessionQuery {
        private final Map<String, String> guestOwners = new HashMap<String, String>();
        void addGuest(String sid, String owner) { guestOwners.put(sid, owner); }
        @Override public int activeSessionCount() { return 1; }
        @Override public boolean isSessionConnected(String sessionId) { return true; }
        @Override public String getUsername(String sessionId) { return ""; }
        @Override public boolean isOp(String sessionId) { return false; }
        @Override public boolean isGuest(String sessionId) { return guestOwners.containsKey(sessionId); }
        @Override public String getRole(String sessionId) { return isGuest(sessionId) ? "GUEST" : "OWNER"; }
        @Override public String getGuestOwner(String sessionId) {
            String v = guestOwners.get(sessionId);
            return v != null ? v : "";
        }
        @Override public Collection<String> getSubscribers(String subTopic) { return Collections.emptyList(); }
    }

    private static final class RecordingContext implements GridDeckContext {

        final Logger logger = LogManager.getLogger("StoragePlusTest");
        final Map<String, ExtensionMessageHandler> handlers = new LinkedHashMap<String, ExtensionMessageHandler>();
        final Map<String, AccessMode> handlerModes = new LinkedHashMap<String, AccessMode>();
        final Map<String, String[]> bridgeHealth = new LinkedHashMap<String, String[]>();
        final List<String[]> audits = new ArrayList<String[]>();
        final List<String> scheduledTasks = new ArrayList<String>();
        final List<String> cancelledTasks = new ArrayList<String>();
        final MockSessionQuery sessionQuery = new MockSessionQuery();

        @Override public int coreApiVersion() { return 4; }
        @Override public String extensionId() { return StoragePlusExtension.EXT_ID; }
        @Override public Logger logger() { return logger; }
        @Override public File dataDir() { return new File("."); }

        @Override
        public void registerHandler(String action, ExtensionMessageHandler handler) {
            registerHandler(action, AccessMode.WRITE_OWNER, handler);
        }

        @Override
        public void registerHandler(String action, AccessMode mode, ExtensionMessageHandler handler) {
            handlers.put(action, handler);
            handlerModes.put(action, mode);
        }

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
        @Override public void scheduleAsync(String taskId, Runnable task, long periodMs) { scheduledTasks.add(taskId); }
        @Override public void cancelTask(String taskId) { cancelledTasks.add(taskId); }
        @Override public SessionQuery sessions() { return sessionQuery; }
        @Override public AssetRegistry assets() { return null; }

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
        assertEquals("2.6.0", ext.version());
        assertEquals(3, ext.minCoreApi());
        assertTrue("Combo extension must use OR semantics", ext.matchAnyRequiredMod());

        Set<String> expectedMods = new HashSet<String>(
            Arrays.asList("functionalstorage", "ae2patterngen", "aeinfinitycell", "ae2thing", "wtct"));
        assertEquals(expectedMods, ext.requiredMods());
    }

    @Test
    public void patternGenStrictTokenValidationRejectsSpaceAndMetaInjection() {
        assertEquals("gt.recipe.assembler", PatternGenBridge.validateStrictToken("recipeMap", "gt.recipe.assembler", true));
        assertEquals("item:circuit-1_a", PatternGenBridge.validateStrictToken("query", "item:circuit-1_a", false));
        assertEquals("", PatternGenBridge.validateStrictToken("query", "", false));

        String[] malicious = new String[] {
            "gt.recipe.assembler 9999",
            "circuit extra_arg",
            "assembler;op Bob",
            "assembler|sh",
            "$(whoami)",
            "a/b",
            "a\\b",
            "\"quoted\""
        };
        for (int i = 0; i < malicious.length; i++) {
            try {
                PatternGenBridge.validateStrictToken("recipeMap", malicious[i], true);
                fail("Expected IllegalArgumentException for: " + malicious[i]);
            } catch (IllegalArgumentException expected) {}
        }
    }

    @Test
    public void drawerOwnershipAndStrictReadIsolationFilters() {
        // Drawer write ownership: unowned -> OP-only; owned -> exact owner or OP
        assertFalse(FunctionalStorageBridge.isAuthorizedOwner("", "Steve", false));
        assertFalse(FunctionalStorageBridge.isAuthorizedOwner("Steve", "Bob", false));
        assertTrue(FunctionalStorageBridge.isAuthorizedOwner("Steve", "Steve", false));
        assertTrue(FunctionalStorageBridge.isAuthorizedOwner("", "AdminOP", true));
        assertTrue(FunctionalStorageBridge.isAuthorizedOwner("Steve", "AdminOP", true));

        // Wireless filter strips Bob's private (overt=false) NetHub AND Bob's distributor from Steve
        Map<String, Object> rawWireless = new LinkedHashMap<String, Object>();
        Map<String, Object> steveHub = new LinkedHashMap<String, Object>();
        steveHub.put("name", "SteveHub");
        steveHub.put("owner", "Steve");
        steveHub.put("overt", Boolean.FALSE);
        Map<String, Object> bobPrivateHub = new LinkedHashMap<String, Object>();
        bobPrivateHub.put("name", "BobSecret");
        bobPrivateHub.put("owner", "Bob");
        bobPrivateHub.put("overt", Boolean.FALSE);
        rawWireless.put("netHubs", Arrays.asList(steveHub, bobPrivateHub));
        rawWireless.put("wirelessDistributors", Arrays.asList(
            Collections.singletonMap("owner", "Steve"),
            Collections.singletonMap("owner", "Bob")));
        rawWireless.put("debugHistory", Arrays.asList(
            Collections.singletonMap("player", "Steve"),
            Collections.singletonMap("player", "Bob")));

        Map<String, Object> filteredWireless = StoragePlusExtension.filterWirelessForOwner(rawWireless, "Steve");
        assertEquals(1, ((List<?>) filteredWireless.get("netHubs")).size());
        assertEquals("SteveHub", ((Map<?, ?>) ((List<?>) filteredWireless.get("netHubs")).get(0)).get("name"));
        assertEquals(1, ((List<?>) filteredWireless.get("wirelessDistributors")).size());
        assertEquals(1, ((List<?>) filteredWireless.get("debugHistory")).size());

        // Drawers filter excludes Bob's & unowned drawers
        Map<String, Object> rawDrawers = new LinkedHashMap<String, Object>();
        rawDrawers.put("drawers", Arrays.asList(
            Collections.singletonMap("owner", "Steve"),
            Collections.singletonMap("owner", "Bob"),
            Collections.singletonMap("owner", "")));
        Map<String, Object> filteredDrawers = StoragePlusExtension.filterDrawersForOwner(rawDrawers, "Steve");
        assertEquals(1, ((List<?>) filteredDrawers.get("drawers")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void writeHandlersEnforceRealSessionQueryGuestAndArbitraryPlayerUuidBlock() throws Exception {
        StoragePlusExtension ext = new StoragePlusExtension(probeWith(modMap(
            "functionalstorage", "1.3.5",
            "ae2patterngen", "1.2.0",
            "aeinfinitycell", "2.0.1")));
        RecordingContext ctx = new RecordingContext();
        ctx.sessionQuery.addGuest("s-guest", "Steve");
        ext.onEnable(ctx);

        // Explicit AccessMode check
        assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("drawers"));
        assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("drawer.lock"));
        assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("patterngen.status"));
        assertEquals(AccessMode.WRITE_OWNER, ctx.handlerModes.get("patterngen.generate"));
        assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("infinity"));
        assertEquals(AccessMode.READ_ONLY, ctx.handlerModes.get("wireless"));
        assertTrue(ctx.scheduledTasks.contains(StoragePlusExtension.DAT_AUDIT_TASK_ID));

        // 1. Real SessionQuery.isGuest(sid) blocks guest even when username is NOT "guest"
        JsonObject lockPayload = new JsonObject();
        lockPayload.addProperty("dim", 0);
        lockPayload.addProperty("x", 10);
        lockPayload.addProperty("y", 64);
        lockPayload.addProperty("z", -20);
        lockPayload.addProperty("locked", true);
        try {
            ctx.handlers.get("drawer.lock").handle("s-guest", "NormalLookingName", false, lockPayload);
            fail("Guest session must be blocked on drawer.lock");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("访客"));
        }

        // 2. Non-OP forbidden from passing arbitrary playerUuid to patterngen.status
        JsonObject spyStatus = new JsonObject();
        spyStatus.addProperty("playerUuid", "00000000-0000-0000-0000-000000000099");
        try {
            ctx.handlers.get("patterngen.status").handle("s-owner", "Steve", false, spyStatus);
            fail("Non-OP must be blocked from passing arbitrary playerUuid");
        } catch (SecurityException expected) {
            assertNotNull(expected.getMessage());
        }

        // 3. Space injection in patterngen.generate rejected with IllegalArgumentException
        JsonObject injectPayload = new JsonObject();
        injectPayload.addProperty("recipeMap", "gt.recipe.assembler 9999");
        injectPayload.addProperty("limit", 16);
        try {
            ctx.handlers.get("patterngen.generate").handle("s-owner", "Steve", false, injectPayload);
            fail("Space injection must throw IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertNotNull(expected.getMessage());
        }

        // 4. Valid patterngen.generate clamps limit to 64 and records audit
        JsonObject genPayload = new JsonObject();
        genPayload.addProperty("recipeMap", "gt.recipe.assembler");
        genPayload.addProperty("query", "circuit");
        genPayload.addProperty("limit", 999);
        Map<String, Object> genRes = (Map<String, Object>) ctx.handlers.get("patterngen.generate")
            .handle("s-owner", "Steve", false, genPayload);
        assertEquals(Integer.valueOf(64), genRes.get("limit"));

        ext.onDisable();
        assertTrue(ctx.cancelledTasks.contains(StoragePlusExtension.DAT_AUDIT_TASK_ID));
    }

    @Test
    public void infinityCellDatDirectoryAuditRunsOffMainThreadAndCachesResults() throws Exception {
        File dir = tmpFolder.newFolder("AEInfinityCell");

        File orphanFile = new File(dir, "11111111-2222-3333-4444-555555555555.dat");
        NBTTagCompound root = new NBTTagCompound();
        NBTTagList items = new NBTTagList();
        NBTTagCompound i1 = new NBTTagCompound();
        i1.setLong("Cnt", 5000000000L);
        items.appendTag(i1);
        root.setTag("items", items);
        root.setLong("eu", 123456789012L);
        FileOutputStream fos = new FileOutputStream(orphanFile);
        try {
            CompressedStreamTools.writeCompressed(root, fos);
        } finally {
            fos.close();
        }

        InfinityCellBridge bridge = new InfinityCellBridge(
            probeWith(modMap("aeinfinitycell", "2.0.0")),
            LogManager.getLogger("InfinityTest"));

        // Before async refresh, scanInfinityAndDisks does zero disk I/O
        Map<String, Object> before = bridge.scanInfinityAndDisks();
        assertEquals(Integer.valueOf(0), before.get("orphanCount"));

        // After async background refresh, cached .dat results are merged seamlessly
        bridge.refreshDatAuditAsync(dir);
        Map<String, Object> after = bridge.scanInfinityAndDisks();
        assertEquals(Integer.valueOf(1), after.get("orphanCount"));
        List<?> cells = (List<?>) after.get("infinityCells");
        assertEquals(1, cells.size());
        Map<?, ?> rec = (Map<?, ?>) cells.get(0);
        assertEquals(Long.valueOf(5000000000L), rec.get("itemUnits"));
        assertEquals(Long.valueOf(123456789012L), rec.get("euUnits"));
    }
}
