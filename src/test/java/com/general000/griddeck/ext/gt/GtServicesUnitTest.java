package com.general000.griddeck.ext.gt;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
import com.general000.griddeck.ext.gt.bridge.GtWorldBridge;
import com.general000.griddeck.ext.gt.model.BatteryBufferInfo;
import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtBlockInspectResult;
import com.general000.griddeck.ext.gt.model.GtMachineEntry;
import com.general000.griddeck.ext.gt.model.GtMachineScanResult;
import com.general000.griddeck.ext.gt.model.GtPowerScanResult;
import com.general000.griddeck.ext.gt.model.LscInfo;
import com.general000.griddeck.ext.gt.model.PowerHistoryPoint;
import com.general000.griddeck.ext.gt.model.WirelessPowerInfo;
import com.general000.griddeck.ext.gt.service.GtMachineMonitorService;
import com.general000.griddeck.ext.gt.service.GtPowerService;
import com.general000.griddeck.ext.gt.service.GtScannerStore;

/**
 * Pure-Java unit tests for {@code ext.gt}:
 * <ul>
 *   <li>{@link GtPowerService}: LSC BigInteger totals, wireless EU/t delta, optional {@code ae.power.query.v1}, 180-point ring.</li>
 *   <li>{@link GtMachineMonitorService}: filtering by status/multiblock/dim/query, severity sort, toggle governance.</li>
 *   <li>{@link GtScannerStore}: add/in-game scan/rename/delete, disk persistence &amp; reload, OP-only teleport enforcement.</li>
 *   <li>{@link GtExtension}: SPI metadata, panels, capabilities, optional contract declarations.</li>
 * </ul>
 */
public final class GtServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    @SuppressWarnings("unchecked")
    public void testPowerServiceLscTotalsWirelessDeltaAeContractAndHistoryRing() throws Exception {
        File dir = tmp.newFolder("gt-power");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        ctx.aePowerAvailable = true;
        ctx.aeUsage = 512.5D;

        MockWorldBridge bridge = new MockWorldBridge(null);
        // Two endgame LSCs with BigInteger values exceeding Long.MAX_VALUE
        LscInfo lsc1 = new LscInfo();
        lsc1.id = "lsc:0:10:64:20";
        lsc1.dim = 0;
        lsc1.x = 10;
        lsc1.y = 64;
        lsc1.z = 20;
        lsc1.name = "Main LSC";
        lsc1.owner = "Steve";
        lsc1.active = true;
        lsc1.structureValid = true;
        lsc1.storedEu = "30000000000000000000";
        lsc1.capacityEu = "100000000000000000000";
        lsc1.fillPct = 30.0D;
        lsc1.inputEuPerTick = 120_000L;
        lsc1.outputEuPerTick = 40_000L;
        lsc1.netEuPerTick = 80_000L;

        LscInfo lsc2 = new LscInfo();
        lsc2.id = "lsc:0:50:64:60";
        lsc2.dim = 0;
        lsc2.x = 50;
        lsc2.y = 64;
        lsc2.z = 60;
        lsc2.name = "Aux LSC";
        lsc2.owner = "Steve";
        lsc2.active = true;
        lsc2.structureValid = true;
        lsc2.storedEu = "70000000000000000000";
        lsc2.capacityEu = "100000000000000000000";
        lsc2.fillPct = 70.0D;
        lsc2.inputEuPerTick = 30_000L;
        lsc2.outputEuPerTick = 10_000L;
        lsc2.netEuPerTick = 20_000L;

        BatteryBufferInfo bat = new BatteryBufferInfo();
        bat.id = "bat:0:5:64:5";
        bat.name = "16x IV Battery Buffer";
        bat.storedEu = 8_000_000L;
        bat.capacityEu = 16_000_000L;
        bat.fillPct = 50.0D;

        bridge.powerScan.gtAvailable = true;
        bridge.powerScan.wirelessAvailable = true;
        bridge.powerScan.primaryWirelessOwner = "Steve";
        bridge.powerScan.primaryWirelessUuid = "00000000-0000-0000-0000-000000000001";
        bridge.powerScan.primaryWirelessStoredEu = "1000000000000";
        bridge.powerScan.wirelessOwners.add(
            new WirelessPowerInfo("Steve", bridge.powerScan.primaryWirelessUuid, "1000000000000"));
        bridge.powerScan.lscs.add(lsc1);
        bridge.powerScan.lscs.add(lsc2);
        bridge.powerScan.batteryBuffers.add(bat);

        GtPowerService svc = new GtPowerService(ctx, bridge, clockMs::get, 0L);

        // First sample -> baseline wireless delta = 0
        Map<String, Object> snap1 = svc.getSnapshot("Steve", "Steve", null);
        Assert.assertEquals(Boolean.TRUE, snap1.get("ok"));
        Map<String, Object> lscMap = (Map<String, Object>) snap1.get("lsc");
        Assert.assertEquals(Integer.valueOf(2), lscMap.get("count"));
        List<?> lscItems = (List<?>) lscMap.get("items");
        Assert.assertEquals(2, lscItems.size());
        Assert.assertTrue("LSC items must be Map<String, Object> for MonitorBindingService",
            lscItems.get(0) instanceof Map);
        Assert.assertEquals("Main LSC", ((Map<?, ?>) lscItems.get(0)).get("name"));
        Assert.assertEquals("100000000000000000000", lscMap.get("totalStoredEu"));
        Assert.assertEquals("200000000000000000000", lscMap.get("totalCapacityEu"));
        Assert.assertEquals(50.0D, ((Number) lscMap.get("fillPct")).doubleValue(), 0.01D);
        Assert.assertEquals(Long.valueOf(150_000L), lscMap.get("totalInputEuPerTick"));
        Assert.assertEquals(Long.valueOf(50_000L), lscMap.get("totalOutputEuPerTick"));
        Assert.assertEquals(Long.valueOf(100_000L), lscMap.get("netEuPerTick"));

        Map<String, Object> batMap = (Map<String, Object>) snap1.get("batteryBuffers");
        Assert.assertEquals(Integer.valueOf(1), batMap.get("count"));
        Assert.assertEquals("8000000", batMap.get("totalStoredEu"));
        Assert.assertEquals("16000000", batMap.get("totalCapacityEu"));

        Map<String, Object> wireless1 = (Map<String, Object>) snap1.get("wireless");
        Assert.assertEquals(Long.valueOf(0L), wireless1.get("deltaEuPerTick"));

        Map<String, Object> ae1 = (Map<String, Object>) snap1.get("ae");
        Assert.assertEquals(Boolean.TRUE, ae1.get("available"));
        Assert.assertEquals(512.5D, ((Number) ae1.get("avgUsageAePerTick")).doubleValue(), 0.01D);

        // Second sample +1000ms (20 ticks) with +200,000 EU -> exact +10,000 EU/t
        clockMs.addAndGet(1_000L);
        bridge.powerScan.primaryWirelessStoredEu = "1000000200000";
        Map<String, Object> snap2 = svc.getSnapshot("Steve", "Steve", null);
        Map<String, Object> wireless2 = (Map<String, Object>) snap2.get("wireless");
        Assert.assertEquals(Long.valueOf(10_000L), wireless2.get("deltaEuPerTick"));
        Assert.assertEquals("10000", wireless2.get("deltaEuPerTickStr"));

        // Third sample +2000ms (40 ticks) with -200,000 EU drain -> exact -5,000 EU/t & AE unavailable graceful degradation
        clockMs.addAndGet(2_000L);
        ctx.aePowerAvailable = false;
        bridge.powerScan.primaryWirelessStoredEu = "1000000000000";
        Map<String, Object> snap3 = svc.getSnapshot("Steve", "Steve", null);
        Map<String, Object> wireless3 = (Map<String, Object>) snap3.get("wireless");
        Assert.assertEquals(Long.valueOf(-5_000L), wireless3.get("deltaEuPerTick"));
        Map<String, Object> ae3 = (Map<String, Object>) snap3.get("ae");
        Assert.assertEquals(Boolean.FALSE, ae3.get("available"));
        Assert.assertEquals(0.0D, ((Number) ae3.get("avgUsageAePerTick")).doubleValue(), 0.01D);

        // Stage timing and cache counts recorded
        Assert.assertTrue(ctx.stageTimings.containsKey("snapshot:gt.power"));
        Assert.assertEquals(Integer.valueOf(2), ctx.cacheCounts.get("lsc"));

        // Push 200 more samples to verify 180-point rolling history ring eviction
        for (int i = 0; i < 200; i++) {
            clockMs.addAndGet(1_000L);
            svc.getSnapshot("Steve", "Steve", null);
        }
        Map<String, Object> histAll = svc.getHistory(180);
        Assert.assertEquals(Integer.valueOf(180), histAll.get("capacity"));
        Assert.assertEquals(Integer.valueOf(180), histAll.get("count"));
        List<PowerHistoryPoint> pts = (List<PowerHistoryPoint>) histAll.get("points");
        Assert.assertEquals(180, pts.size());
        Assert.assertEquals(clockMs.get(), pts.get(pts.size() - 1).ts);
        Assert.assertTrue("Oldest timestamps should be evicted", pts.get(0).ts > 1_700_000_003_000L);

        // Limit query returns newest N points
        Map<String, Object> hist10 = svc.getHistory(10);
        Assert.assertEquals(Integer.valueOf(10), hist10.get("count"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testMachineMonitorFilteringSortingAndToggle() throws Exception {
        File dir = tmp.newFolder("gt-machines");
        MockContext ctx = new MockContext(dir);
        MockWorldBridge bridge = new MockWorldBridge(null);

        GtMachineEntry mActive = makeMachine("gt:0:10:64:10", 0, 10, 64, 10, "Electric Blast Furnace", "Alice", true, "active");
        GtMachineEntry mIdle = makeMachine("gt:0:20:64:10", 0, 20, 64, 10, "Wiremill", "Alice", false, "idle");
        GtMachineEntry mIssue = makeMachine("gt:-1:30:70:10", -1, 30, 70, 10, "Vacuum Freezer", "Bob", true, "issue");
        mIssue.shutDownReason = "Power loss";
        mIssue.missingMaintenance.add("wrench");
        GtMachineEntry mDisabled = makeMachine("gt:0:40:64:10", 0, 40, 64, 10, "Centrifuge", "Alice", false, "disabled");

        bridge.machineScan.gtAvailable = true;
        bridge.machineScan.machines.add(mIdle);
        bridge.machineScan.machines.add(mDisabled);
        bridge.machineScan.machines.add(mActive);
        bridge.machineScan.machines.add(mIssue);

        GtMachineMonitorService svc = new GtMachineMonitorService(ctx, bridge);

        // All machines sorted by severity: issue -> active -> idle -> disabled
        Map<String, Object> allRes = svc.listMachines(null, "all", null, false);
        Assert.assertEquals(Integer.valueOf(4), allRes.get("total"));
        Assert.assertEquals(Integer.valueOf(4), allRes.get("filtered"));
        List<GtMachineEntry> allList = (List<GtMachineEntry>) allRes.get("machines");
        Assert.assertEquals("issue", allList.get(0).status);
        Assert.assertEquals("active", allList.get(1).status);
        Assert.assertEquals("idle", allList.get(2).status);
        Assert.assertEquals("disabled", allList.get(3).status);

        // Filter by onlyMulti
        Map<String, Object> multiRes = svc.listMachines(null, "all", null, true);
        Assert.assertEquals(Integer.valueOf(2), multiRes.get("filtered"));

        // Filter by status=issue
        Map<String, Object> issueRes = svc.listMachines(null, "issue", null, false);
        Assert.assertEquals(Integer.valueOf(1), issueRes.get("filtered"));
        Assert.assertEquals("Vacuum Freezer", ((List<GtMachineEntry>) issueRes.get("machines")).get(0).name);

        // Filter by dim=-1
        Map<String, Object> dimRes = svc.listMachines(null, "all", Integer.valueOf(-1), false);
        Assert.assertEquals(Integer.valueOf(1), dimRes.get("filtered"));

        // Filter by query matching shutdown reason
        Map<String, Object> queryRes = svc.listMachines("power loss", "all", null, false);
        Assert.assertEquals(Integer.valueOf(1), queryRes.get("filtered"));

        // Filter by query matching machine name
        Map<String, Object> blastRes = svc.listMachines("blast", "active", Integer.valueOf(0), true);
        Assert.assertEquals(Integer.valueOf(1), blastRes.get("filtered"));

        // Stage timing and cache counts recorded
        Assert.assertTrue(ctx.stageTimings.containsKey("snapshot:gt.machines"));
        Assert.assertEquals(Integer.valueOf(4), ctx.cacheCounts.get("machines"));

        // Toggle success for owner
        Map<String, Object> toggleOk = svc.toggleMachine(0, 10, 64, 10, false, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, toggleOk.get("ok"));
        Assert.assertEquals(Boolean.FALSE, toggleOk.get("enabled"));
        Assert.assertEquals("disabled", toggleOk.get("status"));

        // Toggle forbidden for non-owner non-OP
        Map<String, Object> toggleDenied = svc.toggleMachine(0, 10, 64, 10, true, "Bob", false);
        Assert.assertEquals(Boolean.FALSE, toggleDenied.get("ok"));
        Assert.assertEquals("forbidden", toggleDenied.get("code"));

        // Toggle allowed for OP on someone else's machine
        Map<String, Object> toggleOp = svc.toggleMachine(0, 10, 64, 10, true, "Admin", true);
        Assert.assertEquals(Boolean.TRUE, toggleOp.get("ok"));
        Assert.assertEquals(Boolean.TRUE, toggleOp.get("enabled"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testScannerStoreCrudDiskReloadAndOpOnlyTeleport() throws Exception {
        File worldDataDir = tmp.newFolder("world-data");
        File fallbackDataDir = tmp.newFolder("ext-data");
        MockContext ctx = new MockContext(fallbackDataDir);
        MockWorldBridge bridge = new MockWorldBridge(worldDataDir);

        GtBlockInspectResult lscInspect = new GtBlockInspectResult();
        lscInspect.loaded = true;
        lscInspect.dim = 0;
        lscInspect.x = 100;
        lscInspect.y = 64;
        lscInspect.z = 200;
        lscInspect.displayName = "Lapotronic Supercapacitor";
        lscInspect.category = "lsc";
        lscInspect.active = true;
        lscInspect.iconKey = "item:gregtech:gt.blockmachines:13106";
        bridge.inspections.put("0:100:64:200", lscInspect);

        GtBlockInspectResult aeInspect = new GtBlockInspectResult();
        aeInspect.loaded = true;
        aeInspect.dim = 0;
        aeInspect.x = 12;
        aeInspect.y = 65;
        aeInspect.z = 34;
        aeInspect.displayName = "ME Controller";
        aeInspect.category = "ae_node";
        aeInspect.active = true;
        bridge.inspections.put("0:12:65:34", aeInspect);

        GtScannerStore store = new GtScannerStore(ctx, bridge);

        // 1. In-game scan auto-classifies LSC & marks dirty for async flush (no synchronous main-thread write!)
        GtScannerStore.InGameScanResult scan1 = store.recordInGameScan("Alice", 0, 100, 64, 200);
        Assert.assertTrue(scan1.ok);
        Assert.assertFalse(scan1.updated);
        Assert.assertEquals("lsc", scan1.bookmark.category);
        Assert.assertEquals("Lapotronic Supercapacitor", scan1.bookmark.label);
        String lscId = scan1.bookmark.id;
        Assert.assertTrue("In-game scan must mark dirty for async flush", store.isDirty());
        Assert.assertFalse("In-game scan must not write synchronously on main thread",
            new File(worldDataDir, GtScannerStore.FILE_NAME).exists());
        store.flushIfDirty();
        Assert.assertFalse(store.isDirty());
        Assert.assertTrue(new File(worldDataDir, GtScannerStore.FILE_NAME).isFile());

        // Bob cannot overwrite Alice's bookmark via addBookmark at same coordinate
        boolean overwriteBlocked = false;
        try {
            store.addBookmark(0, 100, 64, 200, "Stolen LSC", "lsc", "Bob", false);
        } catch (SecurityException se) {
            overwriteBlocked = true;
        }
        Assert.assertTrue("Non-owner addBookmark on existing coordinate must throw SecurityException", overwriteBlocked);

        // 2. Rename bookmark
        Map<String, Object> renamed = store.renameBookmark(lscId, "主基地超容", "Alice", false);
        Assert.assertEquals(Boolean.TRUE, renamed.get("ok"));
        Map<String, Object> renamedBm = (Map<String, Object>) renamed.get("bookmark");
        Assert.assertEquals("主基地超容", renamedBm.get("label"));

        // Non-owner non-OP cannot rename Alice's bookmark
        boolean renameForbidden = false;
        try {
            store.renameBookmark(lscId, "Hijack", "Bob", false);
        } catch (SecurityException se) {
            renameForbidden = true;
        }
        Assert.assertTrue("Non-owner non-OP rename must throw SecurityException", renameForbidden);

        // 3. Re-scanning same coordinate updates metadata while preserving custom alias
        GtScannerStore.InGameScanResult rescan = store.recordInGameScan("Alice", 0, 100, 64, 200);
        Assert.assertTrue(rescan.ok);
        Assert.assertTrue(rescan.updated);
        Assert.assertEquals("主基地超容", rescan.bookmark.label);
        store.flushIfDirty();

        // 4. Add second bookmark via Web RPC
        Map<String, Object> added = store.addBookmark(0, 12, 65, 34, "主网控制器", null, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, added.get("ok"));
        Map<String, Object> addedBm = (Map<String, Object>) added.get("bookmark");
        Assert.assertEquals("ae_node", addedBm.get("category"));
        String aeId = String.valueOf(addedBm.get("id"));

        // 5. Disk reload into brand new GtScannerStore instance
        GtScannerStore reloaded = new GtScannerStore(ctx, bridge);
        Assert.assertEquals(2, reloaded.totalCount());
        Assert.assertEquals(2, reloaded.countForOwner("Alice"));

        Map<String, Object> listedAll = reloaded.listBookmarks("all", null, null, true);
        Assert.assertEquals(Integer.valueOf(2), listedAll.get("total"));
        Map<String, Object> counts = (Map<String, Object>) listedAll.get("counts");
        Assert.assertEquals(Integer.valueOf(1), counts.get("lsc"));
        Assert.assertEquals(Integer.valueOf(1), counts.get("ae_node"));

        Map<String, Object> listedLsc = reloaded.listBookmarks("lsc", "超容", Integer.valueOf(0), true);
        List<Map<String, Object>> lscRows = (List<Map<String, Object>>) listedLsc.get("bookmarks");
        Assert.assertEquals(1, lscRows.size());
        Assert.assertEquals(Boolean.TRUE, lscRows.get(0).get("loaded"));
        Assert.assertEquals(Boolean.TRUE, lscRows.get(0).get("active"));

        // 6. Strict OP-only teleport enforcement
        boolean nonOpBlocked = false;
        try {
            reloaded.teleportToBookmark(lscId, null, null, null, null, "Alice", false);
        } catch (SecurityException se) {
            nonOpBlocked = true;
        }
        Assert.assertTrue("Non-OP teleport must throw SecurityException", nonOpBlocked);
        Assert.assertEquals(0, bridge.teleportCount.get());

        // OP teleport succeeds
        Map<String, Object> tpOk = reloaded.teleportToBookmark(lscId, null, null, null, null, "Admin", true);
        Assert.assertEquals(Boolean.TRUE, tpOk.get("ok"));
        Assert.assertEquals(1, bridge.teleportCount.get());
        Assert.assertEquals("Admin", bridge.lastTeleportPlayer);
        Assert.assertEquals(100, bridge.lastTeleportX);
        Assert.assertEquals(64, bridge.lastTeleportY);
        Assert.assertEquals(200, bridge.lastTeleportZ);

        // 7. Delete bookmark & verify persisted deletion on reload
        Map<String, Object> deleted = reloaded.deleteBookmark(aeId, "Alice", false);
        Assert.assertEquals(Boolean.TRUE, deleted.get("deleted"));

        GtScannerStore reloadedAfterDelete = new GtScannerStore(ctx, bridge);
        Assert.assertEquals(1, reloadedAfterDelete.totalCount());
    }

    @Test
    public void testExtensionSpiMetadata() {
        GtExtension ext = new GtExtension();
        Assert.assertEquals("gt", ext.id());
        Assert.assertEquals("GregTech Power & Machines", ext.displayName());
        Assert.assertEquals("2.6.0", ext.version());
        Assert.assertEquals(3, ext.minCoreApi());

        Set<String> panels = ext.providedPanels();
        Assert.assertTrue(panels.contains("gt.power"));
        Assert.assertTrue(panels.contains("gt.machines"));
        Assert.assertTrue(panels.contains("gt.scanner"));

        Set<String> caps = ext.capabilities();
        Assert.assertTrue(caps.contains("ext.gt.power.read"));
        Assert.assertTrue(caps.contains("ext.gt.machines.read"));
        Assert.assertTrue(caps.contains("ext.gt.machines.control"));
        Assert.assertTrue(caps.contains("ext.gt.scanner.read"));
        Assert.assertTrue(caps.contains("ext.gt.scanner.write"));

        Assert.assertTrue(ext.optional().contains("ae.power.query.v1"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testStrictIsolationCachingAndMachinesSummaryContract() throws Exception {
        File dir = tmp.newFolder("gt-isolation");
        AtomicLong clockMs = new AtomicLong(1_700_000_000_000L);
        MockContext ctx = new MockContext(dir);
        MockWorldBridge bridge = new MockWorldBridge(null);

        LscInfo aliceLsc = new LscInfo();
        aliceLsc.id = "lsc:0:1:64:1";
        aliceLsc.name = "Alice LSC";
        aliceLsc.owner = "Alice";
        aliceLsc.storedEu = "5000";
        aliceLsc.capacityEu = "10000";
        aliceLsc.fillPct = 50.0D;

        LscInfo bobLsc = new LscInfo();
        bobLsc.id = "lsc:0:2:64:2";
        bobLsc.name = "Bob LSC";
        bobLsc.owner = "Bob";
        bobLsc.storedEu = "9000";
        bobLsc.capacityEu = "10000";
        bobLsc.fillPct = 90.0D;

        bridge.powerScan.gtAvailable = true;
        bridge.powerScan.wirelessAvailable = true;
        bridge.powerScan.lscs.add(aliceLsc);
        bridge.powerScan.lscs.add(bobLsc);
        bridge.powerScan.wirelessOwners.add(new WirelessPowerInfo("Alice", "u-a", "1000"));
        bridge.powerScan.wirelessOwners.add(new WirelessPowerInfo("Bob", "u-b", "999999"));
        bridge.powerScan.primaryWirelessOwner = "Bob";
        bridge.powerScan.primaryWirelessStoredEu = "999999";

        // 3s cache + strict isolation in GtPowerService
        GtPowerService ps = new GtPowerService(ctx, bridge, clockMs::get);
        Map<String, Object> aliceSnap1 = ps.getSnapshot("Bob", "Alice", null, false, "OWNER", "");
        Map<String, Object> aliceLscMap = (Map<String, Object>) aliceSnap1.get("lsc");
        Assert.assertEquals("Non-OP Alice must see ONLY her own LSC", Integer.valueOf(1), aliceLscMap.get("count"));
        Map<String, Object> aliceWireless = (Map<String, Object>) aliceSnap1.get("wireless");
        Assert.assertEquals("Non-OP Alice must NOT read Bob's wireless EU even if requestedOwner=Bob",
            "1000", aliceWireless.get("storedEu"));
        Assert.assertEquals(1, bridge.powerScanCalls.get());

        // Within 3s TTL -> served from cache without another main-thread scan
        clockMs.addAndGet(1_000L);
        ps.getSnapshot("Bob", "Alice", null, false, "OWNER", "");
        Assert.assertEquals(1, bridge.powerScanCalls.get());

        // After 3s TTL -> triggers fresh scan
        clockMs.addAndGet(2_500L);
        ps.getSnapshot("Bob", "Alice", null, false, "OWNER", "");
        Assert.assertEquals(2, bridge.powerScanCalls.get());

        // Machines summary contract + 3s TTL + owner filtering
        bridge.machineScan.gtAvailable = true;
        bridge.machineScan.machines.add(makeMachine("gt:0:1:64:1", 0, 1, 64, 1, "Alice EBF", "Alice", true, "active"));
        bridge.machineScan.machines.add(makeMachine("gt:0:2:64:2", 0, 2, 64, 2, "Alice Broken", "Alice", true, "issue"));
        bridge.machineScan.machines.add(makeMachine("gt:0:3:64:3", 0, 3, 64, 3, "Bob Broken", "Bob", true, "issue"));

        GtMachineMonitorService ms = new GtMachineMonitorService(ctx, bridge, clockMs::get, 3_000L);
        Map<String, Object> aliceSum = ms.getMachinesSummary("Alice", false, "OWNER", "");
        Assert.assertEquals(Integer.valueOf(2), aliceSum.get("total"));
        Assert.assertEquals(Integer.valueOf(1), aliceSum.get("running"));
        Assert.assertEquals(Integer.valueOf(1), aliceSum.get("abnormalMachines"));
        Assert.assertEquals(Integer.valueOf(1), aliceSum.get("machineIssues"));
        Assert.assertEquals(1, bridge.machineScanCalls.get());

        // OP summary hits 3s cache and sees all 3 machines (2 abnormal)
        Map<String, Object> opSum = ms.getMachinesSummary("Admin", true, "OP", "");
        Assert.assertEquals(Integer.valueOf(3), opSum.get("total"));
        Assert.assertEquals(Integer.valueOf(2), opSum.get("abnormalMachines"));
        Assert.assertEquals(1, bridge.machineScanCalls.get());
    }

    private static GtMachineEntry makeMachine(String id, int dim, int x, int y, int z,
        String name, String owner, boolean multi, String status) {
        GtMachineEntry m = new GtMachineEntry();
        m.id = id;
        m.dim = dim;
        m.x = x;
        m.y = y;
        m.z = z;
        m.metaTileId = 1000;
        m.name = name;
        m.enName = name;
        m.owner = owner;
        m.multiblock = multi;
        m.status = status;
        m.active = "active".equals(status);
        m.allowedToWork = !"disabled".equals(status);
        m.hasIssue = "issue".equals(status);
        return m;
    }

    private static final class MockWorldBridge implements GtWorldBridge {

        final File worldSaveDir;
        final GtPowerScanResult powerScan = new GtPowerScanResult();
        final GtMachineScanResult machineScan = new GtMachineScanResult();
        final Map<String, GtBlockInspectResult> inspections = new LinkedHashMap<String, GtBlockInspectResult>();
        final AtomicInteger teleportCount = new AtomicInteger(0);
        final AtomicInteger powerScanCalls = new AtomicInteger(0);
        final AtomicInteger machineScanCalls = new AtomicInteger(0);
        String lastTeleportPlayer;
        int lastTeleportX;
        int lastTeleportY;
        int lastTeleportZ;

        MockWorldBridge(File worldSaveDir) {
            this.worldSaveDir = worldSaveDir;
        }

        @Override
        public boolean isGtAvailable() {
            return true;
        }

        @Override
        public GtPowerScanResult scanPower(String requestedOwner, String callerUser) {
            powerScanCalls.incrementAndGet();
            return powerScan;
        }

        @Override
        public GtMachineScanResult scanMachines() {
            machineScanCalls.incrementAndGet();
            return machineScan;
        }

        @Override
        public GtActionResult toggleMachine(int dim, int x, int y, int z, boolean enabled, String actor, boolean isOp) {
            for (GtMachineEntry m : machineScan.machines) {
                if (m.dim == dim && m.x == x && m.y == y && m.z == z) {
                    if (!isOp && m.owner != null && !m.owner.isEmpty() && !m.owner.equalsIgnoreCase(actor)) {
                        return GtActionResult.error("forbidden", "not owner");
                    }
                    m.allowedToWork = enabled;
                    m.status = enabled ? "idle" : "disabled";
                    return GtActionResult.okToggle("toggled", enabled, m.status);
                }
            }
            return GtActionResult.error("chunk_unloaded", "missing");
        }

        @Override
        public GtBlockInspectResult inspectBlock(int dim, int x, int y, int z) {
            GtBlockInspectResult found = inspections.get(dim + ":" + x + ":" + y + ":" + z);
            return found != null ? found : GtBlockInspectResult.unloaded(dim, x, y, z);
        }

        @Override
        public GtActionResult teleportPlayer(String playerName, int dim, int x, int y, int z) {
            teleportCount.incrementAndGet();
            lastTeleportPlayer = playerName;
            lastTeleportX = x;
            lastTeleportY = y;
            lastTeleportZ = z;
            return GtActionResult.ok("teleported");
        }

        @Override
        public File getWorldSaveDataDir() {
            return worldSaveDir;
        }
    }

    private static final class MockContext implements GridDeckContext {

        final File dir;
        final Logger log = LogManager.getLogger("GtTest");
        final Map<String, Long> stageTimings = new LinkedHashMap<String, Long>();
        final Map<String, Integer> cacheCounts = new LinkedHashMap<String, Integer>();
        boolean aePowerAvailable = false;
        double aeUsage = 0.0D;

        MockContext(File dir) {
            this.dir = dir;
        }

        @Override public int coreApiVersion() { return 3; }
        @Override public String extensionId() { return "gt"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {}
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}

        @Override
        public ContractRegistry contracts() {
            return new ContractRegistry() {
                @Override public void provide(String name, int version, ExecutionMode mode, ContractHandler handler) {}

                @Override
                public boolean isAvailable(String contractKey) {
                    return aePowerAvailable && "ae.power.query.v1".equals(contractKey);
                }

                @Override
                public CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs) {
                    if (aePowerAvailable && "ae.power.query.v1".equals(contractKey)) {
                        Map<String, Object> m = new LinkedHashMap<String, Object>();
                        m.put("available", Boolean.TRUE);
                        m.put("storedAe", Double.valueOf(100_000.0D));
                        m.put("capacityAe", Double.valueOf(200_000.0D));
                        m.put("avgUsageAePerTick", Double.valueOf(aeUsage));
                        m.put("networks", new ArrayList<Object>());
                        return CompletableFuture.completedFuture(ContractResult.ok(m));
                    }
                    return CompletableFuture.completedFuture(ContractResult.error("extension_unavailable", "unavailable"));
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
