package com.general000.griddeck.ext.rts.bridge.world;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.block.Block;
import net.minecraft.block.material.MapColor;
import net.minecraft.block.material.Material;
import net.minecraft.init.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.ChunkPosition;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraft.world.gen.ChunkProviderServer;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.bridge.RtsWorldBridge;
import com.general000.griddeck.ext.rts.bridge.block.BlockRtsNode;
import com.general000.griddeck.ext.rts.bridge.block.TileRtsNode;
import com.general000.griddeck.ext.rts.bridge.gt.GtMachineAdapter;
import com.general000.griddeck.ext.rts.model.RtsBlockInspect;
import com.general000.griddeck.ext.rts.model.RtsChunkSnapshot;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;
import com.general000.griddeck.ext.rts.model.RtsPaletteEntry;
import com.general000.griddeck.ext.rts.service.RtsGeometry;

import cpw.mods.fml.common.registry.GameData;

/**
 * Strictly read-only, zero-implicit-load surface & Y-slice scanner (H04, H05, D3-B, D4-A).
 * <ul>
 *   <li>NEVER calls {@code World.getBlock()}, {@code World.getTileEntity()}, or {@code Chunk.func_150806_e()}.</li>
 *   <li>Reads ONLY already-loaded chunks via {@code ChunkProviderServer.loadedChunkHashMap} and reads
 *       ONLY existing, non-invalid TileEntities from {@code chunk.chunkTileEntityMap}.</li>
 *   <li>Fully compatible with EndlessIDs (&gt; 4096 block IDs): uses {@code ExtendedBlockStorage.getBlockByExtId}
 *       and string palette keys ({@code regName@meta} / {@code gt:mte:<id>}).</li>
 *   <li>Clips strictly to horizontal cylinder {@code dx^2 + dz^2 <= r^2}, preserves ALL GT machines/multiblocks
 *       independently of solid surrounding walls, and supports on-demand Y-band slicing (D4-A).</li>
 * </ul>
 */
public final class RtsSurfaceScanner {

    /** Standard 16 Minecraft / GregTech dye RGB colors for GT machine colorization. */
    private static final int[] GT_COLOR_RGB = new int[] {
        0x1E1E24, // 0 Black
        0xC0392B, // 1 Red
        0x27AE60, // 2 Green
        0x795548, // 3 Brown
        0x2980B9, // 4 Blue
        0x8E44AD, // 5 Purple
        0x00ACC1, // 6 Cyan
        0xB0BEC5, // 7 Light Gray
        0x546E7A, // 8 Gray
        0xEC407A, // 9 Pink
        0x8BC34A, // 10 Lime
        0xFBC02D, // 11 Yellow
        0x4FC3F7, // 12 Light Blue
        0xAB47BC, // 13 Magenta
        0xFB8C00, // 14 Orange
        0xECEFF1  // 15 White
    };

    private static final class CachedBlockMeta {
        final String key;
        final int category;
        final int flags;
        final int rgb;
        final String enName;
        final String iconKey;

        CachedBlockMeta(String key, int category, int flags, int rgb, String enName, String iconKey) {
            this.key = key;
            this.category = category;
            this.flags = flags;
            this.rgb = rgb;
            this.enName = enName;
            this.iconKey = iconKey;
        }
    }

    private final GtMachineAdapter gtAdapter;
    private final AssetRegistry assets;
    private final ConcurrentHashMap<Block, String> blockNameCache = new ConcurrentHashMap<Block, String>();
    private final ConcurrentHashMap<String, CachedBlockMeta> blockMetaCache = new ConcurrentHashMap<String, CachedBlockMeta>();

    public RtsSurfaceScanner(GtMachineAdapter gtAdapter, AssetRegistry assets) {
        this.gtAdapter = gtAdapter;
        this.assets = assets;
    }

    /**
     * Pure read-only lookup of an already-loaded {@link Chunk}.
     * Guaranteed ZERO disk I/O, ZERO chunk generation, ZERO chunk loading.
     */
    public static Chunk getLoadedChunkOnly(World world, int cx, int cz) {
        if (world == null) return null;
        IChunkProvider cp = world.getChunkProvider();
        if (cp == null) return null;
        if (cp instanceof ChunkProviderServer) {
            ChunkProviderServer cps = (ChunkProviderServer) cp;
            long key = ChunkCoordIntPair.chunkXZ2Int(cx, cz);
            Object raw = cps.loadedChunkHashMap.getValueByKey(key);
            if (raw instanceof Chunk) {
                Chunk c = (Chunk) raw;
                return c.isEmpty() ? null : c;
            }
            return null;
        }
        if (!cp.chunkExists(cx, cz)) {
            return null;
        }
        Chunk c = cp.provideChunk(cx, cz);
        return (c != null && !c.isEmpty()) ? c : null;
    }

    /**
     * Resumable section-by-section chunk surface scan state preventing mid-chunk main-thread budget overruns.
     */
    public static final class PartialChunkScan {
        public final int dim;
        public final int cx;
        public final int cz;
        public final int centerX;
        public final int centerZ;
        public final int radius;
        public final int prevRev;
        public final long prevHash;

        int nextSection = 0;
        long hash = 0xcbf29ce484222325L; // FNV-1a 64-bit offset basis
        final ByteArrayOutputStream voxelOut = new ByteArrayOutputStream(2048);
        int voxelCount = 0;
        final List<RtsMachineInfo> machines = new ArrayList<RtsMachineInfo>();

        public PartialChunkScan(int dim, int cx, int cz, int centerX, int centerZ, int radius,
            int prevRev, long prevHash) {
            this.dim = dim;
            this.cx = cx;
            this.cz = cz;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.radius = radius;
            this.prevRev = prevRev;
            this.prevHash = prevHash;
        }

        public boolean matches(int dim, int cx, int cz, int centerX, int centerZ, int radius) {
            return this.dim == dim && this.cx == cx && this.cz == cz
                && this.centerX == centerX && this.centerZ == centerZ && this.radius == radius;
        }
    }

    public RtsChunkSnapshot scanChunkSurface(WorldServer world, int dim, int cx, int cz,
        int centerX, int centerZ, int radius, int prevRev, long prevHash,
        RtsWorldBridge.PaletteResolver palette) {
        PartialChunkScan state = new PartialChunkScan(dim, cx, cz, centerX, centerZ, radius, prevRev, prevHash);
        RtsWorldBridge.SurfaceScanStep step = scanChunkSurfaceSliced(world, state, palette, 0L);
        return step.snapshot;
    }

    /**
     * Cooperative time-budgeted surface scanner: processes vertical 16-block {@link ExtendedBlockStorage}
     * sections incrementally and yields cleanly between sections once {@code System.nanoTime() >= deadlineNs}.
     * Must run strictly on the server main thread.
     */
    public RtsWorldBridge.SurfaceScanStep scanChunkSurfaceSliced(WorldServer world, PartialChunkScan state,
        RtsWorldBridge.PaletteResolver palette, long deadlineNs) {
        if (world == null || state == null) {
            return RtsWorldBridge.SurfaceScanStep.done(null);
        }
        Chunk chunk = getLoadedChunkOnly(world, state.cx, state.cz);
        if (chunk == null) {
            return RtsWorldBridge.SurfaceScanStep.done(null);
        }

        // Pre-fetch 4 loaded cardinal neighbors (null = unloaded/unknown inside cylinder)
        Chunk northChunk = getLoadedChunkOnly(world, state.cx, state.cz - 1);
        Chunk southChunk = getLoadedChunkOnly(world, state.cx, state.cz + 1);
        Chunk westChunk = getLoadedChunkOnly(world, state.cx - 1, state.cz);
        Chunk eastChunk = getLoadedChunkOnly(world, state.cx + 1, state.cz);

        Map<Integer, TileEntity> teByPos = indexLoadedTileEntities(chunk);
        ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();

        int baseX = state.cx << 4;
        int baseZ = state.cz << 4;

        for (int sec = state.nextSection; sec < storage.length; sec++) {
            ExtendedBlockStorage ebs = storage[sec];
            if (ebs != null && !ebs.isEmpty()) {
                int baseY = sec << 4;
                for (int ly = 0; ly < 16; ly++) {
                    int y = baseY + ly;
                    for (int lz = 0; lz < 16; lz++) {
                        int wz = baseZ + lz;
                        for (int lx = 0; lx < 16; lx++) {
                            int wx = baseX + lx;
                            if (!RtsGeometry.isBlockInsideCylinder(
                                state.dim, state.centerX, state.centerZ, state.radius, state.dim, wx, y, wz)) {
                                continue;
                            }
                            Block block = ebs.getBlockByExtId(lx, ly, lz);
                            if (isAirBlock(block)) {
                                continue;
                            }
                            int meta = ebs.getExtBlockMetadata(lx, ly, lz);
                            TileEntity te = teByPos.isEmpty()
                                ? null
                                : teByPos.get(Integer.valueOf((y << 8) | (lz << 4) | lx));

                            RtsMachineInfo machine = inspectMachineIfAny(te, block, wx, y, wz);
                            boolean forceExpose = false;
                            if (machine != null) {
                                state.machines.add(machine);
                                // D4-A: Preserve non-pipe GT/AE machines even when enclosed inside solid walls
                                forceExpose = !"pipe".equals(machine.kind);
                                state.hash = mixHash(state.hash, machine.metaTileId);
                                state.hash = mixHash(state.hash, machine.statusCode);
                                state.hash = mixHash(state.hash, machine.color + 2);
                            } else if (block instanceof BlockRtsNode || te instanceof TileRtsNode) {
                                forceExpose = true;
                            }

                            if (!forceExpose && !isExposedSurface(
                                state.dim, state.centerX, state.centerZ, state.radius,
                                chunk, northChunk, southChunk, westChunk, eastChunk,
                                lx, y, lz, wx, wz)) {
                                continue;
                            }

                            int paletteId = resolveBlockPalette(block, meta, machine, palette);
                            int tint = (machine != null && machine.color >= 0 && machine.color <= 15) ? machine.color : 0xFF;

                            state.voxelOut.write(lx & 0xFF);
                            state.voxelOut.write(y & 0xFF);
                            state.voxelOut.write(lz & 0xFF);
                            state.voxelOut.write((paletteId >>> 8) & 0xFF);
                            state.voxelOut.write(paletteId & 0xFF);
                            state.voxelOut.write(tint & 0xFF);
                            state.voxelCount++;

                            state.hash = mixHash(state.hash, (y << 8) | (lz << 4) | lx);
                            state.hash = mixHash(state.hash, (paletteId << 8) | (tint & 0xFF));
                        }
                    }
                }
            }
            state.nextSection = sec + 1;
            if (deadlineNs > 0L && state.nextSection < storage.length && System.nanoTime() >= deadlineNs) {
                return RtsWorldBridge.SurfaceScanStep.inProgress();
            }
        }

        int rev = (state.prevRev > 0 && state.prevHash == state.hash) ? state.prevRev : (state.prevRev + 1);
        return RtsWorldBridge.SurfaceScanStep.done(new RtsChunkSnapshot(
            state.dim, state.cx, state.cz,
            state.hash,
            rev,
            palette.currentRevision(),
            state.voxelOut.toByteArray(),
            state.voxelCount,
            state.machines,
            RtsChunkSnapshot.REASON_LOADED,
            System.currentTimeMillis()));
    }

    /**
     * D4-A on-demand Y-band slice scan: reveals the newly cut ceiling at {@code y == yMax} AND interior surfaces
     * strictly within {@code [yMin, yMax]} so enclosed underground machine rooms render accurately on slider release.
     */
    public byte[] scanChunkYSlice(WorldServer world, int dim, int cx, int cz,
        int centerX, int centerZ, int radius, int yMin, int yMax,
        RtsWorldBridge.PaletteResolver palette) {

        Chunk chunk = getLoadedChunkOnly(world, cx, cz);
        if (chunk == null) {
            return new byte[0];
        }
        int clampedMin = Math.max(RtsGeometry.MIN_Y, Math.min(RtsGeometry.MAX_Y, yMin));
        int clampedMax = Math.max(clampedMin, Math.min(RtsGeometry.MAX_Y, yMax));

        Chunk northChunk = getLoadedChunkOnly(world, cx, cz - 1);
        Chunk southChunk = getLoadedChunkOnly(world, cx, cz + 1);
        Chunk westChunk = getLoadedChunkOnly(world, cx - 1, cz);
        Chunk eastChunk = getLoadedChunkOnly(world, cx + 1, cz);

        Map<Integer, TileEntity> teByPos = indexLoadedTileEntities(chunk);
        ExtendedBlockStorage[] storage = chunk.getBlockStorageArray();
        ByteArrayOutputStream voxelOut = new ByteArrayOutputStream(1024);

        int baseX = cx << 4;
        int baseZ = cz << 4;
        int minSec = clampedMin >> 4;
        int maxSec = clampedMax >> 4;

        for (int sec = minSec; sec <= maxSec && sec < storage.length; sec++) {
            ExtendedBlockStorage ebs = storage[sec];
            if (ebs == null || ebs.isEmpty()) continue;
            int baseY = sec << 4;
            int lyStart = Math.max(0, clampedMin - baseY);
            int lyEnd = Math.min(15, clampedMax - baseY);

            for (int ly = lyStart; ly <= lyEnd; ly++) {
                int y = baseY + ly;
                boolean isTopCutPlane = (y == clampedMax);
                for (int lz = 0; lz < 16; lz++) {
                    int wz = baseZ + lz;
                    for (int lx = 0; lx < 16; lx++) {
                        int wx = baseX + lx;
                        if (!RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, radius, dim, wx, y, wz)) {
                            continue;
                        }
                        Block block = ebs.getBlockByExtId(lx, ly, lz);
                        if (isAirBlock(block)) continue;
                        int meta = ebs.getExtBlockMetadata(lx, ly, lz);
                        TileEntity te = teByPos.isEmpty() ? null : teByPos.get(Integer.valueOf((y << 8) | (lz << 4) | lx));
                        RtsMachineInfo machine = inspectMachineIfAny(te, block, wx, y, wz);

                        // Include block if it sits on the cut plane (y == yMax) OR is a machine/node OR has an open neighbor
                        boolean expose = isTopCutPlane
                            || machine != null
                            || block instanceof BlockRtsNode
                            || isExposedSurface(
                                dim, centerX, centerZ, radius,
                                chunk, northChunk, southChunk, westChunk, eastChunk,
                                lx, y, lz, wx, wz);
                        if (!expose) {
                            continue;
                        }

                        int paletteId = resolveBlockPalette(block, meta, machine, palette);
                        int tint = (machine != null && machine.color >= 0 && machine.color <= 15) ? machine.color : 0xFF;

                        voxelOut.write(lx & 0xFF);
                        voxelOut.write(y & 0xFF);
                        voxelOut.write(lz & 0xFF);
                        voxelOut.write((paletteId >>> 8) & 0xFF);
                        voxelOut.write(paletteId & 0xFF);
                        voxelOut.write(tint & 0xFF);
                    }
                }
            }
        }
        return voxelOut.toByteArray();
    }

    /**
     * Strictly read-only single-block inspection (zero chunk loading, zero TE creation).
     */
    public RtsBlockInspect inspectLoadedBlock(WorldServer world, int dim, int x, int y, int z) {
        if (y < RtsGeometry.MIN_Y || y > RtsGeometry.MAX_Y) {
            return null;
        }
        int cx = RtsGeometry.blockToChunk(x);
        int cz = RtsGeometry.blockToChunk(z);
        Chunk chunk = getLoadedChunkOnly(world, cx, cz);
        if (chunk == null) {
            return null;
        }
        int lx = RtsGeometry.localInChunk(x);
        int lz = RtsGeometry.localInChunk(z);
        ExtendedBlockStorage[] arr = chunk.getBlockStorageArray();
        int sec = y >> 4;
        ExtendedBlockStorage ebs = (sec >= 0 && sec < arr.length) ? arr[sec] : null;
        Block block = (ebs != null && !ebs.isEmpty()) ? ebs.getBlockByExtId(lx, y & 15, lz) : Blocks.air;
        int meta = (ebs != null && !ebs.isEmpty()) ? ebs.getExtBlockMetadata(lx, y & 15, lz) : 0;

        RtsBlockInspect out = new RtsBlockInspect();
        out.dim = dim;
        out.x = x;
        out.y = y;
        out.z = z;
        if (isAirBlock(block)) {
            out.air = true;
            out.regName = "minecraft:air";
            out.meta = 0;
            out.displayName = "空气";
            out.enName = "Air";
            out.category = "terrain";
            out.rgb = 0x000000;
            return out;
        }

        out.air = false;
        out.regName = getBlockRegName(block);
        out.meta = meta;

        TileEntity te = lookupLoadedTileEntity(chunk, lx, y, lz);
        RtsMachineInfo machine = inspectMachineIfAny(te, block, x, y, z);
        out.machine = machine;

        if (machine != null) {
            out.displayName = machine.displayName;
            out.enName = machine.enName;
            out.iconKey = machine.iconKey;
            out.category = machine.kind;
            out.rgb = computeColorRgb(block, meta, machine);
        } else {
            String enName = resolveBlockEnglishName(block, meta, out.regName);
            String iconKey = registerBlockIconAndName(block, out.regName, meta);
            String localized = (assets != null && iconKey != null) ? assets.getLocalizedName(iconKey) : null;
            out.displayName = notBlank(localized) ? localized : enName;
            out.enName = enName;
            out.iconKey = iconKey;
            out.category = categoryName(classifyCategory(block, out.regName, null));
            out.rgb = computeColorRgb(block, meta, null);
        }
        return out;
    }

    private RtsMachineInfo inspectMachineIfAny(TileEntity te, Block block, int x, int y, int z) {
        if (te == null || te.isInvalid()) return null;
        if (gtAdapter != null && gtAdapter.isAvailable()) {
            RtsMachineInfo gt = gtAdapter.inspect(te, x, y, z, assets);
            if (gt != null) {
                return gt;
            }
        }
        String clsName = te.getClass().getName();
        if (clsName.startsWith("appeng.")) {
            RtsMachineInfo ae = new RtsMachineInfo();
            ae.x = x;
            ae.y = y;
            ae.z = z;
            ae.kind = "ae";
            ae.metaTileId = -1;
            String regName = getBlockRegName(block);
            String en = resolveBlockEnglishName(block, te.getBlockMetadata(), regName);
            String iconKey = registerBlockIconAndName(block, regName, te.getBlockMetadata());
            String loc = (assets != null && iconKey != null) ? assets.getLocalizedName(iconKey) : null;
            ae.enName = en;
            ae.displayName = notBlank(loc) ? loc : en;
            ae.iconKey = iconKey;
            ae.facing = "UNKNOWN";
            ae.status = "running";
            ae.statusCode = 1;
            ae.structureValid = true;
            return ae;
        }
        return null;
    }

    private int resolveBlockPalette(Block block, int meta, RtsMachineInfo machine, RtsWorldBridge.PaletteResolver palette) {
        if (machine != null && machine.metaTileId >= 0) {
            String key = "gt:mte:" + machine.metaTileId;
            int cat = classifyGtCategory(machine.kind);
            int rgb = computeColorRgb(block, meta, machine);
            return palette.resolve(key, cat, 0, rgb, machine.displayName, machine.enName, machine.iconKey);
        }
        String regName = getBlockRegName(block);
        String key = regName + "@" + meta;
        CachedBlockMeta cached = blockMetaCache.get(key);
        if (cached == null) {
            int cat = classifyCategory(block, regName, machine);
            int flags = isTranslucent(block) ? 1 : 0;
            int rgb = computeColorRgb(block, meta, machine);
            String enName = resolveBlockEnglishName(block, meta, regName);
            String iconKey = (cat == RtsPaletteEntry.CAT_AE || cat == RtsPaletteEntry.CAT_NODE)
                ? registerBlockIconAndName(block, regName, meta)
                : null;
            if (assets != null && regName != null && !regName.isEmpty()) {
                // RTS-2: register 48x16 3-face strip descriptor for real block texture atlas mode
                assets.registerIconDescriptor("bface:" + regName + "@" + meta, "block_face", regName, meta);
            }
            cached = new CachedBlockMeta(key, cat, flags, rgb, enName, iconKey);
            blockMetaCache.putIfAbsent(key, cached);
        }
        String loc = (assets != null && cached.iconKey != null) ? assets.getLocalizedName(cached.iconKey) : null;
        String display = notBlank(loc) ? loc : cached.enName;
        return palette.resolve(cached.key, cached.category, cached.flags, cached.rgb, display, cached.enName, cached.iconKey);
    }

    private boolean isExposedSurface(int dim, int centerX, int centerZ, int radius,
        Chunk cur, Chunk north, Chunk south, Chunk west, Chunk east,
        int lx, int y, int lz, int wx, int wz) {

        // +Y / -Y within same chunk
        if (y >= RtsGeometry.MAX_Y || isNeighborOpen(cur, lx, y + 1, lz)) return true;
        if (y <= RtsGeometry.MIN_Y || isNeighborOpen(cur, lx, y - 1, lz)) return true;

        // -X
        if (RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, radius, dim, wx - 1, y, wz)) {
            if (lx > 0) {
                if (isNeighborOpen(cur, lx - 1, y, lz)) return true;
            } else {
                if (west == null || isNeighborOpen(west, 15, y, lz)) return true;
            }
        }
        // +X
        if (RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, radius, dim, wx + 1, y, wz)) {
            if (lx < 15) {
                if (isNeighborOpen(cur, lx + 1, y, lz)) return true;
            } else {
                if (east == null || isNeighborOpen(east, 0, y, lz)) return true;
            }
        }
        // -Z
        if (RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, radius, dim, wx, y, wz - 1)) {
            if (lz > 0) {
                if (isNeighborOpen(cur, lx, y, lz - 1)) return true;
            } else {
                if (north == null || isNeighborOpen(north, lx, y, 15)) return true;
            }
        }
        // +Z
        if (RtsGeometry.isBlockInsideCylinder(dim, centerX, centerZ, radius, dim, wx, y, wz + 1)) {
            if (lz < 15) {
                if (isNeighborOpen(cur, lx, y, lz + 1)) return true;
            } else {
                if (south == null || isNeighborOpen(south, lx, y, 0)) return true;
            }
        }
        return false;
    }

    private static boolean isNeighborOpen(Chunk c, int lx, int y, int lz) {
        if (y < RtsGeometry.MIN_Y || y > RtsGeometry.MAX_Y) return true;
        ExtendedBlockStorage[] arr = c.getBlockStorageArray();
        int sec = y >> 4;
        if (sec < 0 || sec >= arr.length) return true;
        ExtendedBlockStorage ebs = arr[sec];
        if (ebs == null || ebs.isEmpty()) return true;
        Block b = ebs.getBlockByExtId(lx, y & 15, lz);
        if (isAirBlock(b)) return true;
        return !b.isOpaqueCube();
    }

    private static boolean isAirBlock(Block b) {
        return b == null || b == Blocks.air || b.getMaterial() == Material.air;
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, TileEntity> indexLoadedTileEntities(Chunk chunk) {
        Map<Integer, TileEntity> map = new HashMap<Integer, TileEntity>();
        if (chunk == null || chunk.chunkTileEntityMap == null || chunk.chunkTileEntityMap.isEmpty()) {
            return map;
        }
        for (Object entryObj : chunk.chunkTileEntityMap.entrySet()) {
            Map.Entry<?, ?> e = (Map.Entry<?, ?>) entryObj;
            Object k = e.getKey();
            Object v = e.getValue();
            if (!(k instanceof ChunkPosition) || !(v instanceof TileEntity)) continue;
            TileEntity te = (TileEntity) v;
            if (te.isInvalid()) continue;
            ChunkPosition pos = (ChunkPosition) k;
            int packed = ((pos.chunkPosY & 0xFF) << 8) | ((pos.chunkPosZ & 15) << 4) | (pos.chunkPosX & 15);
            map.put(Integer.valueOf(packed), te);
        }
        return map;
    }

    private static TileEntity lookupLoadedTileEntity(Chunk chunk, int lx, int y, int lz) {
        if (chunk == null || chunk.chunkTileEntityMap == null || chunk.chunkTileEntityMap.isEmpty()) {
            return null;
        }
        Object v = chunk.chunkTileEntityMap.get(new ChunkPosition(lx, y, lz));
        if (v instanceof TileEntity && !((TileEntity) v).isInvalid()) {
            return (TileEntity) v;
        }
        return null;
    }

    private String getBlockRegName(Block block) {
        String cached = blockNameCache.get(block);
        if (cached != null) return cached;
        String rn = GameData.getBlockRegistry().getNameForObject(block);
        if (!notBlank(rn)) rn = block.getUnlocalizedName();
        if (!notBlank(rn)) rn = "unknown:block";
        blockNameCache.putIfAbsent(block, rn);
        return rn;
    }

    private String registerBlockIconAndName(Block block, String regName, int meta) {
        if (assets == null || block == null) return null;
        Item item = Item.getItemFromBlock(block);
        if (item == null) return null;
        String itemReg = GameData.getItemRegistry().getNameForObject(item);
        if (!notBlank(itemReg)) itemReg = regName;
        String iconKey = "item:" + itemReg + ":" + meta;
        assets.registerIconDescriptor(iconKey, "item", itemReg, meta);
        assets.requestLocalizedName(iconKey, "item", itemReg, meta);
        return iconKey;
    }

    private static String resolveBlockEnglishName(Block block, int meta, String regName) {
        try {
            Item it = Item.getItemFromBlock(block);
            if (it != null) {
                String dn = new ItemStack(it, 1, meta).getDisplayName();
                if (notBlank(dn)) return dn;
            }
            String loc = block.getLocalizedName();
            if (notBlank(loc)) return loc;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return regName;
    }

    private static int classifyGtCategory(String kind) {
        if ("multiblock".equals(kind)) return RtsPaletteEntry.CAT_MULTIBLOCK;
        if ("pipe".equals(kind)) return RtsPaletteEntry.CAT_PIPE;
        return RtsPaletteEntry.CAT_MACHINE;
    }

    private static int classifyCategory(Block block, String regName, RtsMachineInfo machine) {
        if (block instanceof BlockRtsNode) return RtsPaletteEntry.CAT_NODE;
        if (machine != null) {
            if ("ae".equals(machine.kind)) return RtsPaletteEntry.CAT_AE;
            return classifyGtCategory(machine.kind);
        }
        if (regName.startsWith("appliedenergistics2:")) return RtsPaletteEntry.CAT_AE;
        Material mat = block.getMaterial();
        if (mat != null && mat.isLiquid()) return RtsPaletteEntry.CAT_FLUID;
        if (mat == Material.rock || mat == Material.ground || mat == Material.grass || mat == Material.sand
            || mat == Material.clay || mat == Material.snow || mat == Material.ice || mat == Material.leaves) {
            return RtsPaletteEntry.CAT_TERRAIN;
        }
        return RtsPaletteEntry.CAT_BUILDING;
    }

    private static String categoryName(int cat) {
        switch (cat) {
            case RtsPaletteEntry.CAT_TERRAIN: return "terrain";
            case RtsPaletteEntry.CAT_BUILDING: return "building";
            case RtsPaletteEntry.CAT_MACHINE: return "machine";
            case RtsPaletteEntry.CAT_MULTIBLOCK: return "multiblock";
            case RtsPaletteEntry.CAT_PIPE: return "pipe";
            case RtsPaletteEntry.CAT_AE: return "ae";
            case RtsPaletteEntry.CAT_FLUID: return "fluid";
            case RtsPaletteEntry.CAT_NODE: return "node";
            default: return "building";
        }
    }

    private static boolean isTranslucent(Block block) {
        Material m = block.getMaterial();
        return m == Material.water || m == Material.glass || m == Material.ice || m == Material.leaves || !block.isOpaqueCube();
    }

    private static int computeColorRgb(Block block, int meta, RtsMachineInfo machine) {
        if (block instanceof BlockRtsNode) return 0x00E5FF;
        if (machine != null) {
            if (machine.color >= 0 && machine.color < GT_COLOR_RGB.length) {
                return GT_COLOR_RGB[machine.color];
            }
            if ("multiblock".equals(machine.kind)) return 0xF59E0B;
            if ("hatch".equals(machine.kind)) return 0x64748B;
            if ("pipe".equals(machine.kind)) return 0x94A3B8;
            if ("ae".equals(machine.kind)) return 0x7C3AED;
            return 0x38BDF8;
        }
        Material m = block.getMaterial();
        if (m == Material.water) return 0x2563EB;
        if (m == Material.lava) return 0xEA580C;
        if (m == Material.glass) return 0x93C5FD;
        if (m == Material.leaves) return 0x4D7C0F;
        if (block == Blocks.grass) return 0x4CAF50;
        if (block == Blocks.dirt) return 0x8D6E63;
        if (block == Blocks.stone || block == Blocks.cobblestone) return 0x78828D;
        if (block == Blocks.bedrock) return 0x272A30;
        try {
            MapColor mc = block.getMapColor(meta);
            if (mc != null && mc.colorValue != 0) {
                return mc.colorValue & 0xFFFFFF;
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        return 0x8B949E;
    }

    private static long mixHash(long h, long v) {
        h ^= v;
        return h * 0x100000001b3L;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
