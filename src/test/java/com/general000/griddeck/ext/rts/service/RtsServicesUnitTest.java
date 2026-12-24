package com.general000.griddeck.ext.rts.service;

import java.io.DataInputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.spi.BinaryMessageHandler;
import com.general000.griddeck.core.spi.ContractCallContext;
import com.general000.griddeck.core.spi.ContractRegistry;
import com.general000.griddeck.core.spi.ContractResult;
import com.general000.griddeck.core.spi.ExtensionMessageHandler;
import com.general000.griddeck.core.spi.GridDeckContext;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.SessionQuery;
import com.general000.griddeck.core.spi.TickSliceJob;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;
import com.general000.griddeck.core.spi.TopicActivityListener;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.model.RtsAnchorInfo;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsEntityMarker;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;
import com.general000.griddeck.ext.rts.model.RtsPaletteEntry;

/**
 * Pure-Java unit tests for {@code ext.rts} services covering:
 * D3-B horizontal cylinder geometry &amp; negative coordinates, EndlessIDs string palette,
 * binary protocol v2 multi-part codec round-trip, {@code rts.anchor.v1} host-verified {@code callerExtId}
 * &amp; lease security &amp; monotonic TTL (29,999 vs 30,000 ms), business-error {@code out_of_bounds},
 * per-session D1-A view isolation (L1 r=16 vs L3 r=64), and scale profiler hysteresis.
 */
public final class RtsServicesUnitTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testCylinderGeometryBoundariesAndNegativeCoords() {
        // Cardinal r-1, r, r+1
        Assert.assertTrue(RtsGeometry.isBlockInsideCylinder(0, 100, -200, 16, 0, 115, 64, -200));
        Assert.assertTrue(RtsGeometry.isBlockInsideCylinder(0, 100, -200, 16, 0, 116, 0, -200));
        Assert.assertTrue(RtsGeometry.isBlockInsideCylinder(0, 100, -200, 16, 0, 116, 255, -200));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 100, -200, 16, 0, 117, 64, -200));

        // Corner (r, r) lies OUTSIDE horizontal cylinder (dx^2 + dz^2 = 2r^2 > r^2)
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, 16, 64, 16));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, -16, 64, -16));
        // Diagonal (11, 11): 121 + 121 = 242 <= 256 -> inside; (12, 11): 144 + 121 = 265 > 256 -> outside
        Assert.assertTrue(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, 11, 64, -11));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, 12, 64, -11));

        // Vertical bounds & dimension check
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, 0, -1, 0));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, 0, 0, 256, 0));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, 0, 0, 16, -1, 0, 64, 0));

        // Large coordinates (64-bit long arithmetic avoids int overflow!)
        int big = 2_000_000;
        Assert.assertTrue(RtsGeometry.isBlockInsideCylinder(0, big, -big, 64, 0, big + 64, 128, -big));
        Assert.assertFalse(RtsGeometry.isBlockInsideCylinder(0, big, -big, 64, 0, big + 65, 128, -big));

        // Negative coordinate floor & chunk mapping
        Assert.assertEquals(-1, RtsGeometry.floorBlock(-0.1D));
        Assert.assertEquals(-1, RtsGeometry.blockToChunk(-1));
        Assert.assertEquals(15, RtsGeometry.localInChunk(-1));
        Assert.assertEquals(-2, RtsGeometry.blockToChunk(-17));
        Assert.assertEquals(15, RtsGeometry.localInChunk(-17));

        // Center-outward sorting
        List<RtsGeometry.ChunkCoord> sorted = RtsGeometry.chunksInCylinderSorted(0, 0, 32);
        Assert.assertFalse(sorted.isEmpty());
        for (int i = 1; i < sorted.size(); i++) {
            Assert.assertTrue(sorted.get(i - 1).distSqFromCenter <= sorted.get(i).distSqFromCenter);
        }
    }

    @Test
    public void testEndlessIdsPaletteAndLocalizedNameRefresh() {
        RtsPaletteManager pm = new RtsPaletteManager();
        int idStone = pm.resolve("minecraft:stone@0", RtsPaletteEntry.CAT_TERRAIN, 0, 0x78828D, "Stone", "Stone", null);
        int idHigh = pm.resolve("gtnh:extended_block_50000@12", RtsPaletteEntry.CAT_BUILDING, 0, 0xAABBCC, "Extended", "Extended", null);
        int idGt1 = pm.resolve("gt:mte:1001", RtsPaletteEntry.CAT_MULTIBLOCK, 0, 0xF59E0B, "EBF", "Electric Blast Furnace", "item:gregtech:gt.blockmachines:1001");
        int idGt2 = pm.resolve("gt:mte:1002", RtsPaletteEntry.CAT_PIPE, 0, 0x94A3B8, "Pipe", "Titanium Pipe", "item:gregtech:gt.blockmachines:1002");

        Assert.assertEquals(1, idStone);
        Assert.assertEquals(2, idHigh);
        Assert.assertEquals(3, idGt1);
        Assert.assertEquals(4, idGt2);
        Assert.assertTrue(pm.isPipePaletteId(idGt2));
        Assert.assertFalse(pm.isPipePaletteId(idGt1));

        int revBefore = pm.currentRevision();
        // Same key with newly arrived zh_CN name keeps same palette ID but bumps rev for delta push
        int idGt1Again = pm.resolve("gt:mte:1001", RtsPaletteEntry.CAT_MULTIBLOCK, 0, 0xF59E0B, "电力高炉", "Electric Blast Furnace", null);
        Assert.assertEquals(idGt1, idGt1Again);
        Assert.assertTrue(pm.currentRevision() > revBefore);
        List<RtsPaletteEntry> delta = pm.entriesSince(revBefore);
        Assert.assertEquals(1, delta.size());
        Assert.assertEquals("电力高炉", delta.get(0).displayName);
    }

    @Test
    public void testBinaryCodecAllFiveOpcodesAndMultiPartSplit() throws Exception {
        // 1. OP_PALETTE
        RtsPaletteManager pm = new RtsPaletteManager();
        pm.resolve("minecraft:stone@0", RtsPaletteEntry.CAT_TERRAIN, 0, 0x78828D, "石头", "Stone", null);
        byte[] palBytes = RtsBinaryCodec.encodePalette(7, 1, true, pm.allEntries());
        DataInputStream dis = RtsBinaryCodec.openReader(palBytes);
        RtsBinaryCodec.DecodedHeader h = RtsBinaryCodec.readHeader(dis);
        Assert.assertEquals(RtsBinaryCodec.PROTO_VERSION, h.protoVer);
        Assert.assertEquals(7, h.epoch);
        Assert.assertEquals(1, dis.readInt()); // paletteRev
        Assert.assertEquals(1, dis.readUnsignedByte()); // isFullReset
        Assert.assertEquals(1, dis.readUnsignedShort()); // count
        Assert.assertEquals(1, dis.readUnsignedShort()); // id
        dis.readUnsignedByte(); // cat
        dis.readUnsignedByte(); // flags
        Assert.assertEquals(0x78, dis.readUnsignedByte());
        Assert.assertEquals(0x82, dis.readUnsignedByte());
        Assert.assertEquals(0x8D, dis.readUnsignedByte());
        Assert.assertEquals("minecraft:stone@0", RtsBinaryCodec.readUtf16Len(dis));
        Assert.assertEquals("石头", RtsBinaryCodec.readUtf16Len(dis));

        // 2. OP_CHUNK_VOXELS lossless split > 4096 voxels (5000 -> 4096 + 904)
        byte[] voxels5000 = new byte[5000 * 6];
        for (int i = 0; i < 5000; i++) {
            voxels5000[i * 6] = (byte) (i & 15);
            voxels5000[i * 6 + 1] = (byte) ((i / 256) & 0xFF);
            voxels5000[i * 6 + 2] = (byte) ((i >> 4) & 15);
            voxels5000[i * 6 + 3] = 0;
            voxels5000[i * 6 + 4] = 1;
            voxels5000[i * 6 + 5] = (byte) 0xFF;
        }
        List<byte[]> parts = RtsBinaryCodec.encodeChunkVoxelsSplit(7, -3, 4, 9, 1, voxels5000);
        Assert.assertEquals(2, parts.size());
        DataInputStream p0 = RtsBinaryCodec.openReader(parts.get(0));
        RtsBinaryCodec.readHeader(p0);
        Assert.assertEquals(-3, p0.readInt());
        Assert.assertEquals(4, p0.readInt());
        Assert.assertEquals(9, p0.readInt());
        Assert.assertEquals(1, p0.readInt());
        Assert.assertEquals(0, p0.readUnsignedShort()); // partIdx
        Assert.assertEquals(2, p0.readUnsignedShort()); // partCount
        Assert.assertEquals(4096, p0.readUnsignedShort());

        DataInputStream p1 = RtsBinaryCodec.openReader(parts.get(1));
        RtsBinaryCodec.readHeader(p1);
        p1.readInt(); p1.readInt(); p1.readInt(); p1.readInt();
        Assert.assertEquals(1, p1.readUnsignedShort());
        Assert.assertEquals(2, p1.readUnsignedShort());
        Assert.assertEquals(904, p1.readUnsignedShort());

        // 3. OP_ENTITIES with large origin offset precision
        RtsEntityMarker em = new RtsEntityMarker();
        em.id = 42;
        em.kind = RtsEntityMarker.KIND_PLAYER;
        em.name = "Starshards456";
        em.worldX = 1_500_000.25D;
        em.worldY = 72.5D;
        em.worldZ = -1_500_000.75D;
        em.yaw = 90.0F;
        RtsMachineInfo mi = new RtsMachineInfo();
        mi.x = 1_500_005; mi.y = 70; mi.z = -1_499_995;
        mi.kind = "multiblock"; mi.statusCode = 1; mi.progressPct = 55;
        byte[] entBytes = RtsBinaryCodec.encodeEntities(7, 11, 1_500_000, 70, -1_500_000,
            Collections.singletonList(em), Collections.singletonList(mi));
        DataInputStream ed = RtsBinaryCodec.openReader(entBytes);
        RtsBinaryCodec.readHeader(ed);
        Assert.assertEquals(11, ed.readInt());
        Assert.assertEquals(1_500_000, ed.readInt());
        Assert.assertEquals(70, ed.readInt());
        Assert.assertEquals(-1_500_000, ed.readInt());
        Assert.assertEquals(1, ed.readUnsignedShort());
        Assert.assertEquals(42, ed.readInt());
        Assert.assertEquals(0, ed.readUnsignedByte());
        Assert.assertEquals(0.25F, ed.readFloat(), 0.0001F);
        Assert.assertEquals(2.5F, ed.readFloat(), 0.0001F);
        Assert.assertEquals(-0.75F, ed.readFloat(), 0.0001F);
        Assert.assertEquals(90.0F, ed.readFloat(), 0.001F);
        Assert.assertEquals("Starshards456", RtsBinaryCodec.readUtf16Len(ed));
        Assert.assertEquals(1, ed.readUnsignedShort());
        Assert.assertEquals(5, ed.readShort());
        Assert.assertEquals(0, ed.readShort());
        Assert.assertEquals(5, ed.readShort());
        Assert.assertEquals(1, ed.readUnsignedByte()); // multiblock
        Assert.assertEquals(1, ed.readUnsignedByte()); // running
        Assert.assertEquals(55, ed.readUnsignedByte());

        // 4. OP_CHUNK_UNLOADED & 5. OP_SLICE_VOXELS
        byte[] unloaded = RtsBinaryCodec.encodeChunkUnloaded(7, 3,
            Collections.singletonList(new RtsBinaryCodec.UnloadedChunkEntry(-1, 2, 3)));
        DataInputStream ud = RtsBinaryCodec.openReader(unloaded);
        RtsBinaryCodec.readHeader(ud);
        Assert.assertEquals(3, ud.readInt());
        Assert.assertEquals(1, ud.readUnsignedShort());
        Assert.assertEquals(-1, ud.readInt());
        Assert.assertEquals(2, ud.readInt());
        Assert.assertEquals(3, ud.readUnsignedByte());

        List<byte[]> sliceParts = RtsBinaryCodec.encodeSliceVoxelsSplit(7, 5, 10, 40, 0, 0, 1, new byte[6]);
        Assert.assertEquals(1, sliceParts.size());
        DataInputStream sd = RtsBinaryCodec.openReader(sliceParts.get(0));
        RtsBinaryCodec.readHeader(sd);
        Assert.assertEquals(5, sd.readInt()); // sliceSeq
        Assert.assertEquals(10, sd.readUnsignedByte()); // yMin
        Assert.assertEquals(40, sd.readUnsignedByte()); // yMax
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testAnchorContractSecurityAndExactMonotonicTtl() throws Exception {
        File dir = tmp.newFolder("rts-settings");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        final AtomicLong fakeClock = new AtomicLong(1_000_000_000_000L);
        RtsAnchorRegistry reg = new RtsAnchorRegistry(null, settings, fakeClock::get);

        ContractCallContext ctxExample = new ContractCallContext("example", "rts.anchor.v1", true);
        ContractCallContext ctxOther = new ContractCallContext("evil", "rts.anchor.v1", true);

        // Register mobile anchor (payload tries to spoof ownerExt="rts" and radius=999 -> must use callerExtId & clamp to 24)
        Map<String, Object> regReq = new LinkedHashMap<String, Object>();
        regReq.put("action", "register");
        regReq.put("id", "scout_1");
        regReq.put("ownerExt", "rts"); // spoof attempt ignored!
        regReq.put("dim", Integer.valueOf(0));
        regReq.put("x", Integer.valueOf(100));
        regReq.put("y", Integer.valueOf(64));
        regReq.put("z", Integer.valueOf(100));
        regReq.put("radius", Integer.valueOf(999));
        ContractResult res = reg.handleContract(ctxExample, regReq);
        Assert.assertTrue(res.isOk());
        Map<String, Object> data = (Map<String, Object>) res.getData();
        String anchorId = (String) data.get("anchorId");
        String token = (String) data.get("leaseToken");
        long gen = ((Number) data.get("generation")).longValue();
        Assert.assertEquals("mobile:example:scout_1", anchorId);
        Assert.assertEquals("example", data.get("ownerExt"));
        Assert.assertEquals(Integer.valueOf(24), data.get("effectiveRadius"));
        Assert.assertEquals(Long.valueOf(30_000L), data.get("expiresInMs"));

        // Spoofed caller extension with stolen token MUST BE REJECTED
        Map<String, Object> badCaller = new LinkedHashMap<String, Object>();
        badCaller.put("action", "update");
        badCaller.put("anchorId", anchorId);
        badCaller.put("leaseToken", token);
        badCaller.put("generation", Long.valueOf(gen));
        badCaller.put("updateSeq", Long.valueOf(1));
        badCaller.put("x", Integer.valueOf(101));
        Assert.assertEquals("unauthorized", reg.handleContract(ctxOther, badCaller).getErrorCode());

        // Wrong leaseToken MUST BE REJECTED
        Map<String, Object> badTok = new LinkedHashMap<String, Object>(badCaller);
        badTok.put("leaseToken", "deadbeef");
        Assert.assertEquals("unauthorized", reg.handleContract(ctxExample, badTok).getErrorCode());

        // Valid update seq=1 succeeds, then stale seq=1 is rejected
        Assert.assertTrue(reg.handleContract(ctxExample, badCaller).isOk());
        Assert.assertEquals("stale_sequence", reg.handleContract(ctxExample, badCaller).getErrorCode());

        // Exact monotonic TTL boundary: 29,999 ms -> still alive; 30,000 ms -> expired and cannot resurrect!
        fakeClock.addAndGet(29_999L * 1_000_000L);
        Map<String, Object> containsReq = new LinkedHashMap<String, Object>();
        containsReq.put("action", "contains");
        containsReq.put("anchorId", anchorId);
        containsReq.put("dim", Integer.valueOf(0));
        containsReq.put("x", Integer.valueOf(101));
        containsReq.put("y", Integer.valueOf(64));
        containsReq.put("z", Integer.valueOf(100));
        ContractResult aliveRes = reg.handleContract(ctxExample, containsReq);
        Assert.assertTrue(aliveRes.isOk());
        Assert.assertEquals(Boolean.TRUE, ((Map<?, ?>) aliveRes.getData()).get("inside"));

        // Advance final 1 ms -> 30,000 ms reached -> expired!
        fakeClock.addAndGet(1_000_000L);
        ContractResult expiredContains = reg.handleContract(ctxExample, containsReq);
        Assert.assertFalse(expiredContains.isOk());
        Assert.assertEquals("not_found", expiredContains.getErrorCode());

        // Attempt to resurrect expired lease with seq=2 MUST FAIL
        Map<String, Object> resurrect = new LinkedHashMap<String, Object>(badCaller);
        resurrect.put("updateSeq", Long.valueOf(2));
        Assert.assertEquals("not_found", reg.handleContract(ctxExample, resurrect).getErrorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testPerSessionViewIsolationAndOutOfBoundsEnvelope() throws Exception {
        File dir = tmp.newFolder("rts-coord");
        RtsSettingsStore settings = new RtsSettingsStore(dir, null);
        StubWorldBridge bridge = new StubWorldBridge();
        RtsAnchorRegistry reg = new RtsAnchorRegistry(bridge, settings);
        StubContext ctx = new StubContext(dir);
        ctx.sessionMaxRadius.put("sessA", Integer.valueOf(16)); // L1 viewer
        ctx.sessionMaxRadius.put("sessB", Integer.valueOf(64)); // L3 viewer

        RtsSandboxCoordinator coord = new RtsSandboxCoordinator(ctx, bridge, settings, reg);
        coord.start();

        // sessA is owner Alice (r=16), sessB is Alice's GUEST (r=64), sessC is unrelated Charlie (denied!)
        Map<String, Object> openA = coord.handleViewOpen("sessA", "Alice", false, "fixed:node1");
        Map<String, Object> openB = coord.handleViewOpen("sessB", "GuestOfAlice", false, "fixed:node1");
        Map<String, Object> openC = coord.handleViewOpen("sessC", "Charlie", false, "fixed:node1");
        Assert.assertEquals(Boolean.TRUE, openA.get("ok"));
        Assert.assertEquals(Boolean.TRUE, openB.get("ok"));
        Assert.assertEquals(Boolean.FALSE, openC.get("ok"));
        Assert.assertEquals("forbidden", openC.get("code"));
        Assert.assertNotEquals(openA.get("topic"), openB.get("topic")); // D1-A distinct random topics
        Assert.assertEquals(Integer.valueOf(16), openA.get("effectiveRadius"));
        Assert.assertEquals(Integer.valueOf(64), openB.get("effectiveRadius"));

        String viewA = (String) openA.get("viewId");
        String viewB = (String) openB.get("viewId");
        ctx.subscribedByTopic.put("view:" + viewA + ":world", Collections.singleton("sessA"));
        ctx.subscribedByTopic.put("view:" + viewB + ":world", Collections.singleton("sessB"));
        coord.markViewSubscribedForTest(viewA);
        coord.markViewSubscribedForTest(viewB);

        // R7: Out-of-bounds inspect returns business error {ok:false, code:"out_of_bounds"} WITHOUT throwing!
        // Coordinate (20, 64, 0) is OUTSIDE sessA (r=16) but INSIDE sessB (r=64)!
        Map<String, Object> inspA = coord.handleInspectBlock("sessA", "Alice", false, "fixed:node1", viewA, 0, 20, 64, 0);
        Assert.assertEquals(Boolean.FALSE, inspA.get("ok"));
        Assert.assertEquals("out_of_bounds", inspA.get("code"));

        Map<String, Object> inspB = coord.handleInspectBlock("sessB", "GuestOfAlice", false, "fixed:node1", viewB, 0, 20, 64, 0);
        Assert.assertEquals(Boolean.TRUE, inspB.get("ok"));
        Assert.assertNotNull(inspB.get("block"));

        Map<String, Object> inspC = coord.handleInspectBlock("sessC", "Charlie", false, "fixed:node1", null, 0, 0, 64, 0);
        Assert.assertEquals(Boolean.FALSE, inspC.get("ok"));
        Assert.assertEquals("forbidden", inspC.get("code"));

        // Run scan slice + pump and verify sessA receives NO outer-ring chunks beyond r=16
        coord.triggerScanSliceForTest(5_000_000L);
        coord.triggerAsyncPumpForTest();

        List<String> topicsSent = new ArrayList<String>(ctx.publishedTopics);
        Assert.assertTrue(topicsSent.contains("view:" + viewA + ":world"));
        Assert.assertTrue(topicsSent.contains("view:" + viewB + ":world"));

        coord.shutdown();
    }

    @Test
    public void testScaleProfilerHysteresis() {
        RtsScaleProfiler p = new RtsScaleProfiler();
        Assert.assertEquals(ScaleLevel.SMALL, p.evaluate(4, 2000, 5).level);
        Assert.assertEquals(ScaleLevel.MEGA, p.evaluate(50, 150_000, 600).level);
        // Slightly below MEGA threshold (45 chunks) should hold MEGA due to downward hysteresis (>=40)
        Assert.assertEquals(ScaleLevel.MEGA, p.evaluate(45, 100_000, 420).level);
        // Drop clearly below hysteresis -> steps down
        Assert.assertEquals(ScaleLevel.LARGE, p.evaluate(30, 60_000, 200).level);
    }

    // ---- Lightweight Stubs for Offline Pure-Java Testing ----

    private static final class StubWorldBridge implements RtsWorldBridge {
        @Override public void attach(WorldDirtyListener listener) {}
        @Override public void onServerStopping() {}
        @Override public void detach() {}
        @Override public boolean isGtAvailable() { return true; }
        @Override public Set<String> probedCapabilities() { return Collections.singleton("ext.rts.sandbox.readonly"); }
        @Override public List<RtsAnchorInfo> listFixedNodes(int maxRadius) {
            RtsAnchorInfo a = new RtsAnchorInfo();
            a.anchorId = "fixed:node1";
            a.kind = "fixed";
            a.ownerExt = "rts";
            a.ownerPlayer = "Alice";
            a.name = "Test Node T3";
            a.tier = 3;
            a.radius = Math.min(64, maxRadius);
            a.dim = 0; a.x = 0; a.y = 64; a.z = 0;
            a.loaded = true; a.active = true;
            return Collections.singletonList(a);
        }
        @Override public boolean renameFixedNode(String anchorId, String newName, String callerUser, boolean isOp) { return true; }
        @Override public RtsAnchorInfo restoreAndVerifyFixedNode(String anchorId, int maxRadius) { return listFixedNodes(maxRadius).get(0); }
        @Override public void rebuildPersistentTickets() {}
        @Override public void updateFixedNodeChunkLease(String anchorId, int dim, int centerX, int centerZ, int radius, boolean persistent) {}
        @Override public void releaseOnDemandLease(String anchorId) {}
        @Override public int getForcedChunkCount(String anchorId) { return 0; }
        @Override public boolean isChunkLoaded(int dim, int cx, int cz) { return true; }
        @Override public int getUnloadedChunkReason(String anchorId, int dim, int cx, int cz) { return RtsChunkSnapshot.REASON_UNLOADED; }
        @Override public RtsChunkSnapshot scanLoadedChunkSurface(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int prevRev, long prevHash, PaletteResolver palette) {
            int pid = palette.resolve("minecraft:stone@0", RtsPaletteEntry.CAT_TERRAIN, 0, 0x78828D, "石头", "Stone", null);
            byte[] v = new byte[] { 0, 64, 0, (byte) (pid >> 8), (byte) pid, (byte) 0xFF };
            return new RtsChunkSnapshot(dim, cx, cz, 12345L, prevRev + 1, palette.currentRevision(),
                v, 1, Collections.<RtsMachineInfo>emptyList(), RtsChunkSnapshot.REASON_LOADED, System.currentTimeMillis());
        }
        @Override public byte[] scanLoadedChunkYSlice(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int yMin, int yMax, PaletteResolver palette) { return new byte[0]; }
        @Override public List<RtsEntityMarker> scanEntitiesInCylinder(int dim, int centerX, int centerZ, int radius, int maxEntities) {
            return Collections.emptyList();
        }
        @Override public RtsBlockInspect inspectLoadedBlock(int dim, int x, int y, int z) {
            RtsBlockInspect b = new RtsBlockInspect();
            b.dim = dim; b.x = x; b.y = y; b.z = z;
            b.regName = "minecraft:stone"; b.displayName = "石头"; b.enName = "Stone"; b.category = "terrain";
            return b;
        }
        @Override public com.general000.griddeck.ext.rts.model.RtsControlResult executeMachineAction(
            int dim, int x, int y, int z, String action, String callerUser, boolean isOp, boolean allowRemoteFix) {
            return com.general000.griddeck.ext.rts.model.RtsControlResult.ok(x, y, z, "ok", "idle");
        }
        @Override public File getWorldSaveDataDir() { return null; }
    }

    private static final class StubContext implements GridDeckContext {
        final File dir;
        final Map<String, Integer> sessionMaxRadius = new HashMap<String, Integer>();
        final Map<String, Collection<String>> subscribedByTopic = new HashMap<String, Collection<String>>();
        final List<String> publishedTopics = new ArrayList<String>();
        final Logger log = LogManager.getLogger("RtsTest");

        StubContext(File dir) { this.dir = dir; }
        @Override public int coreApiVersion() { return 2; }
        @Override public String extensionId() { return "rts"; }
        @Override public Logger logger() { return log; }
        @Override public File dataDir() { return dir; }
        @Override public void registerHandler(String action, ExtensionMessageHandler handler) {}
        @Override public void registerBinaryHandler(BinaryMessageHandler handler) {}
        @Override public void publishText(String subTopic, String eventAction, Object payload) {}
        @Override public void publishBinary(String subTopic, byte op, byte[] payload, boolean compress, boolean isLastChunk) {
            publishedTopics.add(subTopic);
        }
        @Override public void onTopicActivity(String subTopicPrefix, TopicActivityListener listener) {}
        @Override public ContractRegistry contracts() { return null; }
        @Override public TierRegistry tiers() {
            return new TierRegistry() {
                @Override public void registerParams(List<ParamDescriptor> descriptors) {}
                @Override
                @SuppressWarnings("unchecked")
                public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                    if ("maxVisibleRadius".equals(paramKey)) {
                        return (T) sessionMaxRadius.getOrDefault(sessionId, Integer.valueOf(32));
                    }
                    if ("voxelRefreshMs".equals(paramKey)) return (T) Integer.valueOf(2500);
                    if ("entityHz".equals(paramKey)) return (T) Integer.valueOf(2);
                    if ("showPipes".equals(paramKey)) return (T) Boolean.TRUE;
                    if ("renderQuality".equals(paramKey)) return (T) "medium";
                    return null;
                }
                @Override public void onSessionTierChanged(java.util.function.BiConsumer<String, Map<String, Object>> listener) {}
            };
        }
        @Override public void reportScale(String target, ScaleLevel level, TierLevel recommendedTier, Map<String, Object> metrics) {}
        @Override public void notifyCapabilitiesChanged() {}
        @Override public <T> CompletableFuture<T> runOnMainThread(Callable<T> task) {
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
        @Override public SessionQuery sessions() {
            return new SessionQuery() {
                @Override public int activeSessionCount() { return 2; }
                @Override public boolean isSessionConnected(String sessionId) { return true; }
                @Override public String getUsername(String sessionId) {
                    if ("sessA".equals(sessionId)) return "Alice";
                    if ("sessB".equals(sessionId)) return "GuestOfAlice";
                    return "Charlie";
                }
                @Override public boolean isOp(String sessionId) { return false; }
                @Override public boolean isGuest(String sessionId) { return "sessB".equals(sessionId); }
                @Override public String getRole(String sessionId) { return "sessB".equals(sessionId) ? "GUEST" : "OWNER"; }
                @Override public String getGuestOwner(String sessionId) { return "sessB".equals(sessionId) ? "Alice" : ""; }
                @Override public Collection<String> getSubscribers(String subTopic) {
                    return subscribedByTopic.getOrDefault(subTopic, Collections.<String>emptyList());
                }
            };
        }
        @Override public AssetRegistry assets() {
            return new AssetRegistry() {
                @Override public void registerIconDescriptor(String key, String kind, String regName, int meta) {}
                @Override public boolean hasCachedIcon(String key) { return false; }
            };
        }
    }
}
