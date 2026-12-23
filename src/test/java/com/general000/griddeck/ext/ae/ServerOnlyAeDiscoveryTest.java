package com.general000.griddeck.ext.ae;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.Arrays;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.ext.ae.bridge.block.BridgeAnchorRegistry;

/**
 * Pure-Java unit tests verifying {@code compat.serverOnlyMode = true} anchorless AE2 network discovery,
 * deterministic host ranking, IGrid identity deduplication, and persistent virtual custom naming.
 */
public class ServerOnlyAeDiscoveryTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @After
    public void tearDown() {
        BridgeAnchorRegistry.clear();
    }

    @Test
    public void testHostClassScoringAndDeterministicTieBreak() {
        assertTrue(
            BridgeAnchorRegistry.scoreHostClassName("TileController")
                > BridgeAnchorRegistry.scoreHostClassName("TileQuantumBridge"));
        assertTrue(
            BridgeAnchorRegistry.scoreHostClassName("TileQuantumBridge")
                > BridgeAnchorRegistry.scoreHostClassName("TileDrive"));
        assertTrue(
            BridgeAnchorRegistry.scoreHostClassName("TileDrive")
                > BridgeAnchorRegistry.scoreHostClassName("TileCableBus"));

        assertTrue(BridgeAnchorRegistry.isBetterCandidate(4, 0, 10, 64, 10, 2, 0, 0, 64, 0));
        assertTrue(BridgeAnchorRegistry.isBetterCandidate(4, 0, 10, 64, 10, 4, 0, 12, 64, 10));
        assertFalse(BridgeAnchorRegistry.isBetterCandidate(4, 0, 12, 64, 10, 4, 0, 10, 64, 10));
        assertEquals("auto_0_100_64_-50", BridgeAnchorRegistry.formatVirtualBridgeId(0, 100, 64, -50));
    }

    @Test
    public void testCanonicalHostDeduplicationPrefersControllerAndLowestCoord() {
        Object gridA = new Object();
        Object gridB = new Object();

        List<BridgeAnchorRegistry.DiscoveredHostSpec> candidates = Arrays.asList(
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridA, "TileCableBus", 0, 0, 64, 0),
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridA, "TileController", 0, 20, 65, 10),
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridA, "TileController", 0, 18, 65, 10),
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridA, "TileDrive", 0, 5, 64, 5),
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridB, "TileDrive", -1, 100, 70, 50),
            new BridgeAnchorRegistry.DiscoveredHostSpec(gridB, "TileCableBus", -1, 10, 70, 10));

        List<BridgeAnchorRegistry.DiscoveredHostSpec> selected =
            BridgeAnchorRegistry.selectCanonicalHosts(candidates, BridgeAnchorRegistry.MAX_VIRTUAL_NETWORKS);

        assertEquals(2, selected.size());
        // gridB (-1, 100, 70, 50) -> TileDrive wins over TileCableBus; sorts before dim 0 by bridgeId string
        assertEquals("auto_-1_100_70_50",
            BridgeAnchorRegistry.formatVirtualBridgeId(selected.get(0).dim, selected.get(0).x, selected.get(0).y, selected.get(0).z));
        // gridA -> TileController at x=18 wins over TileController at x=20 and TileDrive/TileCableBus
        assertEquals("auto_0_18_65_10",
            BridgeAnchorRegistry.formatVirtualBridgeId(selected.get(1).dim, selected.get(1).x, selected.get(1).y, selected.get(1).z));
    }

    @Test
    public void testServerOnlyVirtualCustomNamesPersistAcrossReconfiguration() throws Exception {
        File dataDir = tmp.newFolder("ae-serveronly");
        String id = BridgeAnchorRegistry.formatVirtualBridgeId(0, 18, 65, 10);

        BridgeAnchorRegistry.configureServerOnlyMode(true, dataDir, LogManager.getLogger("test"));
        assertTrue(BridgeAnchorRegistry.isServerOnlyDiscoveryEnabled());
        BridgeAnchorRegistry.setVirtualCustomName(id, "星港主网（纯服务端）");
        assertEquals("星港主网（纯服务端）", BridgeAnchorRegistry.getVirtualCustomName(id));

        // Simulate server restart: reload from disk in serverOnlyMode
        BridgeAnchorRegistry.configureServerOnlyMode(true, dataDir, LogManager.getLogger("test"));
        assertEquals("星港主网（纯服务端）", BridgeAnchorRegistry.getVirtualCustomName(id));

        // Dual-side mode disables virtual discovery cleanly
        BridgeAnchorRegistry.configureServerOnlyMode(false, dataDir, LogManager.getLogger("test"));
        assertFalse(BridgeAnchorRegistry.isServerOnlyDiscoveryEnabled());
        assertNull(BridgeAnchorRegistry.getVirtualCustomName(id));
    }
}
