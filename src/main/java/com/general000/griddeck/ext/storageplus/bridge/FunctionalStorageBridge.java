package com.general000.griddeck.ext.storageplus.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fluids.FluidStack;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.LoadedChunkTeScanner;

/**
 * Pure-reflection bridge for FunctionalStorage ({@code com.hfstudio.functionalstorage.*}).
 * <p>
 * Scans loaded worlds (bounded at {@value #MAX_SCAN_TES} TEs, max {@value #MAX_DRAWERS} drawers)
 * without ever implicitly loading chunks, captures 64-bit {@code long} {@code IBigFluidHandler}
 * amounts, reads {@code EnderSavedData.dataFor(World)} global frequencies, and supports safe
 * lock/unlock toggling on loaded {@code ControllableDrawerTile} instances.
 */
public final class FunctionalStorageBridge {

    public static final int MAX_SCAN_TES = 20000;
    public static final int MAX_DRAWERS = 300;
    public static final int MAX_CONTROLLERS = 256;
    public static final int MAX_MATRICES = 128;
    public static final int MAX_ENDER_FREQS = 256;

    private static final String PKG_PREFIX = "com.hfstudio.functionalstorage.";

    private final StoragePlusModProbe modProbe;
    private final AssetRegistry assets;
    private final Logger log;

    private final boolean modLoaded;
    private final Class<?> clsController;
    private final Class<?> clsAdaptiveMatrix;
    private final Class<?> clsControllableDrawer;
    private final Class<?> clsBigFluidHandler;
    private final Class<?> clsEnderSavedData;
    private final Method mEnderDataFor;

    public FunctionalStorageBridge(StoragePlusModProbe modProbe, AssetRegistry assets, Logger log) {
        this.modProbe = modProbe;
        this.assets = assets;
        this.log = log;
        this.modLoaded = modProbe.isModLoaded(StoragePlusModProbe.MOD_FUNCTIONALSTORAGE);

        if (this.modLoaded) {
            this.clsController = StoragePlusModProbe.findClass(
                "com.hfstudio.functionalstorage.common.tile.controller.DrawerControllerTile",
                "com.hfstudio.functionalstorage.block.tile.DrawerControllerTile",
                "com.hfstudio.functionalstorage.tile.DrawerControllerTile",
                "com.hfstudio.functionalstorage.common.tile.DrawerControllerTile",
                "com.hfstudio.functionalstorage.block.tile.StorageControllerTile");
            this.clsAdaptiveMatrix = StoragePlusModProbe.findClass(
                "com.hfstudio.functionalstorage.common.tile.controller.AdaptiveMatrixTile",
                "com.hfstudio.functionalstorage.block.tile.AdaptiveMatrixTile",
                "com.hfstudio.functionalstorage.tile.AdaptiveMatrixTile",
                "com.hfstudio.functionalstorage.common.tile.AdaptiveMatrixTile");
            this.clsControllableDrawer = StoragePlusModProbe.findClass(
                "com.hfstudio.functionalstorage.common.tile.base.ControllableDrawerTile",
                "com.hfstudio.functionalstorage.block.tile.ControllableDrawerTile",
                "com.hfstudio.functionalstorage.tile.ControllableDrawerTile",
                "com.hfstudio.functionalstorage.common.tile.ControllableDrawerTile");
            this.clsBigFluidHandler = StoragePlusModProbe.findClass(
                "com.hfstudio.functionalstorage.api.storage.IBigFluidHandler",
                "com.hfstudio.functionalstorage.fluid.IBigFluidHandler",
                "com.hfstudio.functionalstorage.inventory.IBigFluidHandler",
                "com.hfstudio.functionalstorage.api.IBigFluidHandler",
                "com.hfstudio.functionalstorage.util.IBigFluidHandler");
            this.clsEnderSavedData = StoragePlusModProbe.findClass(
                "com.hfstudio.functionalstorage.common.world.EnderSavedData",
                "com.hfstudio.functionalstorage.world.EnderSavedData",
                "com.hfstudio.functionalstorage.inventory.EnderSavedData",
                "com.hfstudio.functionalstorage.data.EnderSavedData",
                "com.hfstudio.functionalstorage.common.EnderSavedData",
                "com.hfstudio.functionalstorage.EnderSavedData");
            Method dataFor = StoragePlusModProbe.findMethod(this.clsEnderSavedData, "dataFor", World.class);
            if (dataFor == null) {
                dataFor = StoragePlusModProbe.findMethod(this.clsEnderSavedData, "get", World.class);
            }
            if (dataFor == null) {
                dataFor = StoragePlusModProbe.findMethodByNameAndArity(this.clsEnderSavedData, "dataFor", 1);
            }
            this.mEnderDataFor = dataFor;
        } else {
            this.clsController = null;
            this.clsAdaptiveMatrix = null;
            this.clsControllableDrawer = null;
            this.clsBigFluidHandler = null;
            this.clsEnderSavedData = null;
            this.mEnderDataFor = null;
        }
    }

    public boolean isModLoaded() {
        return modLoaded;
    }

    public boolean isAvailable() {
        return modLoaded && (clsControllableDrawer != null || clsController != null || clsAdaptiveMatrix != null);
    }

    public String getHealthStatus() {
        if (!modLoaded) {
            return "SKIPPED";
        }
        return isAvailable() ? "ACTIVE" : "FALLBACK";
    }

    public String getDetectedVersion() {
        return modProbe.detectModVersion(StoragePlusModProbe.MOD_FUNCTIONALSTORAGE);
    }

    public String getHealthDetail() {
        if (!modLoaded) {
            return "functionalstorage not loaded";
        }
        if (isAvailable()) {
            return "FunctionalStorage reflection active (controller=" + (clsController != null)
                + ", matrix=" + (clsAdaptiveMatrix != null)
                + ", drawer=" + (clsControllableDrawer != null)
                + ", bigFluid=" + (clsBigFluidHandler != null)
                + ", enderData=" + (mEnderDataFor != null) + ")";
        }
        return "functionalstorage loaded, running name-based tile fallback probe";
    }

    /**
     * Scans loaded worlds for Drawer Controllers, Adaptive Matrices, Controllable Drawers (cap 300),
     * and global Ender Drawer frequencies. Must be invoked on the server main thread.
     */
    public Map<String, Object> scanDrawers() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.valueOf(modLoaded));
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        List<Map<String, Object>> controllers = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> adaptiveMatrices = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> drawers = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> enderFrequencies = new ArrayList<Map<String, Object>>();

        int scannedTes = 0;
        boolean truncated = false;
        boolean drawersTruncated = false;

        if (!modLoaded) {
            out.put("controllers", controllers);
            out.put("adaptiveMatrices", adaptiveMatrices);
            out.put("drawers", drawers);
            out.put("enderFrequencies", enderFrequencies);
            out.put("scannedTileEntities", Integer.valueOf(0));
            out.put("truncated", Boolean.FALSE);
            out.put("drawersTruncated", Boolean.FALSE);
            return out;
        }

        MinecraftServer server = StoragePlusModProbe.getServerSafe();
        if (server != null) {
            LoadedChunkTeScanner.ScanResult scan = LoadedChunkTeScanner.scan(
                server,
                MAX_SCAN_TES,
                te -> te.getClass().getName().startsWith(PKG_PREFIX));
            scannedTes = scan.scannedCount;
            truncated = scan.truncated;

            for (int i = 0; i < scan.tiles.size(); i++) {
                TileEntity te = scan.tiles.get(i);
                int dim = (te.getWorldObj() != null && te.getWorldObj().provider != null)
                    ? te.getWorldObj().provider.dimensionId
                    : 0;

                if (isController(te)) {
                    if (controllers.size() < MAX_CONTROLLERS) {
                        Map<String, Object> entry = readController(dim, te);
                        if (entry != null) {
                            controllers.add(entry);
                        }
                    }
                } else if (isAdaptiveMatrix(te)) {
                    if (adaptiveMatrices.size() < MAX_MATRICES) {
                        Map<String, Object> entry = readAdaptiveMatrix(dim, te);
                        if (entry != null) {
                            adaptiveMatrices.add(entry);
                        }
                    }
                } else if (isControllableDrawer(te)) {
                    if (drawers.size() < MAX_DRAWERS) {
                        Map<String, Object> entry = readDrawer(dim, te);
                        if (entry != null) {
                            drawers.add(entry);
                        }
                    } else {
                        drawersTruncated = true;
                    }
                }
            }
        }

        readEnderFrequencies(enderFrequencies);

        out.put("controllers", controllers);
        out.put("adaptiveMatrices", adaptiveMatrices);
        out.put("drawers", drawers);
        out.put("enderFrequencies", enderFrequencies);
        out.put("scannedTileEntities", Integer.valueOf(scannedTes));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("drawersTruncated", Boolean.valueOf(drawersTruncated));
        return out;
    }

    /**
     * Safely toggles lock state on a loaded {@code ControllableDrawerTile} without loading chunks,
     * strictly verifying ownership for non-OP callers (unowned drawers are OP-only).
     * Must be invoked on the server main thread.
     */
    public Map<String, Object> setDrawerLocked(
        int dim, int x, int y, int z, boolean locked, String callerUser, boolean op) {

        Map<String, Object> res = new LinkedHashMap<String, Object>();
        res.put("dim", Integer.valueOf(dim));
        res.put("x", Integer.valueOf(x));
        res.put("y", Integer.valueOf(y));
        res.put("z", Integer.valueOf(z));

        if (!modLoaded) {
            res.put("ok", Boolean.FALSE);
            res.put("message", "FunctionalStorage 未加载");
            return res;
        }
        WorldServer ws = StoragePlusModProbe.getLoadedWorld(dim);
        if (ws == null) {
            res.put("ok", Boolean.FALSE);
            res.put("message", "维度 D" + dim + " 未加载");
            return res;
        }
        if (!ws.blockExists(x, y, z)) {
            res.put("ok", Boolean.FALSE);
            res.put("message", "目标区块未加载，拒绝隐式加载区块");
            return res;
        }
        TileEntity te = ws.getTileEntity(x, y, z);
        if (te == null || te.isInvalid() || !isControllableDrawer(te)) {
            res.put("ok", Boolean.FALSE);
            res.put("message", "目标位置不是有效的 FunctionalStorage 抽屉");
            return res;
        }

        String owner = StoragePlusModProbe.extractTileOwner(te);
        if (!isAuthorizedOwner(owner, callerUser, op)) {
            throw new SecurityException("无权锁定或解锁其他玩家或无归属的抽屉");
        }

        try {
            Method mSetLocked = StoragePlusModProbe.findMethod(te.getClass(), "setLocked", boolean.class);
            if (mSetLocked != null) {
                mSetLocked.invoke(te, Boolean.valueOf(locked));
            } else {
                boolean current = readDrawerLocked(te);
                if (current != locked) {
                    Method mToggle = StoragePlusModProbe.findNoArgMethod(te.getClass(), "toggleLocking", "toggleLock");
                    if (mToggle != null) {
                        mToggle.invoke(te);
                    } else {
                        res.put("ok", Boolean.FALSE);
                        res.put("message", "当前抽屉不支持远程锁定切换");
                        return res;
                    }
                }
            }
            te.markDirty();
            try {
                ws.markBlockForUpdate(x, y, z);
            } catch (Throwable ignored) {}

            boolean actual = readDrawerLocked(te);
            res.put("ok", Boolean.TRUE);
            res.put("locked", Boolean.valueOf(actual));
            res.put("message", actual ? "已锁定抽屉" : "已解锁抽屉");
            return res;
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[ext.storage_plus] setDrawerLocked failed at D{} ({},{},{}): {}",
                    Integer.valueOf(dim), Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z), t.getMessage());
            }
            res.put("ok", Boolean.FALSE);
            res.put("message", "锁定操作失败: " + t.getMessage());
            return res;
        }
    }

    public static boolean isAuthorizedOwner(String resourceOwner, String callerUser, boolean op) {
        if (op) {
            return true;
        }
        if (resourceOwner == null || resourceOwner.trim().isEmpty()) {
            return false;
        }
        return callerUser != null && !callerUser.trim().isEmpty()
            && resourceOwner.trim().equalsIgnoreCase(callerUser.trim());
    }

    // ---- Type Matchers ----

    private boolean isController(TileEntity te) {
        if (clsController != null && clsController.isInstance(te)) {
            return true;
        }
        return StoragePlusModProbe.isClassOrSuperName(te.getClass(), PKG_PREFIX, "DrawerControllerTile")
            || StoragePlusModProbe.isClassOrSuperName(te.getClass(), PKG_PREFIX, "StorageControllerTile");
    }

    private boolean isAdaptiveMatrix(TileEntity te) {
        if (clsAdaptiveMatrix != null && clsAdaptiveMatrix.isInstance(te)) {
            return true;
        }
        return StoragePlusModProbe.isClassOrSuperName(te.getClass(), PKG_PREFIX, "AdaptiveMatrixTile");
    }

    private boolean isControllableDrawer(TileEntity te) {
        if (clsControllableDrawer != null && clsControllableDrawer.isInstance(te)) {
            return true;
        }
        return StoragePlusModProbe.isClassOrSuperName(te.getClass(), PKG_PREFIX, "ControllableDrawerTile");
    }

    // ---- Tile Readers ----

    private Map<String, Object> readController(int dim, TileEntity te) {
        try {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("dim", Integer.valueOf(dim));
            m.put("x", Integer.valueOf(te.xCoord));
            m.put("y", Integer.valueOf(te.yCoord));
            m.put("z", Integer.valueOf(te.zCoord));

            int drawerCount = 0;
            Object connObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getDrawerCount", "getConnectedDrawerCount", "getConnectedDrawers", "getLinkedDrawers" },
                new String[] { "connectedDrawers", "drawers", "linkedDrawers", "drawerPositions" });
            if (connObj instanceof Number) {
                drawerCount = ((Number) connObj).intValue();
            } else if (connObj != null) {
                Object inner = StoragePlusModProbe.readProp(
                    connObj,
                    new String[] { "getConnectedDrawers", "getDrawers", "getPositions", "size" },
                    new String[] { "connectedDrawers", "drawers", "positions", "list" });
                drawerCount = inner != null ? StoragePlusModProbe.sizeOf(inner) : StoragePlusModProbe.sizeOf(connObj);
            }

            Object rangeObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getLinkingRange", "getRange", "getRadius", "getControllerRange" },
                new String[] { "linkingRange", "range", "radius" });
            int linkingRange = StoragePlusModProbe.asInt(rangeObj, 8);

            m.put("drawerCount", Integer.valueOf(Math.max(0, drawerCount)));
            m.put("linkingRange", Integer.valueOf(Math.max(0, linkingRange)));
            m.put("owner", StoragePlusModProbe.extractTileOwner(te));
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Map<String, Object> readAdaptiveMatrix(int dim, TileEntity te) {
        try {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("dim", Integer.valueOf(dim));
            m.put("x", Integer.valueOf(te.xCoord));
            m.put("y", Integer.valueOf(te.yCoord));
            m.put("z", Integer.valueOf(te.zCoord));

            Object energyStoredObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getEnergyStored", "getStoredEnergy", "getStoredEU", "getStoredPower", "getEnergy" },
                new String[] { "energyStored", "storedEnergy", "energy", "euStored" });
            Object maxEnergyObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getMaxEnergyStored", "getMaxEnergy", "getEnergyCapacity", "getMaxStoredEU", "getMaxPower" },
                new String[] { "maxEnergy", "maxEnergyStored", "energyCapacity", "capacity" });
            if (energyStoredObj == null || maxEnergyObj == null) {
                Object storage = StoragePlusModProbe.readProp(
                    te,
                    new String[] { "getEnergyStorage", "getPowerStorage" },
                    new String[] { "energyStorage", "powerStorage" });
                if (storage != null) {
                    if (energyStoredObj == null) {
                        energyStoredObj = StoragePlusModProbe.invokeNoArg(storage, "getEnergyStored", "getStored", "getEnergy");
                    }
                    if (maxEnergyObj == null) {
                        maxEnergyObj = StoragePlusModProbe.invokeNoArg(storage, "getMaxEnergyStored", "getMaxEnergy", "getCapacity");
                    }
                }
            }

            long energyStored = StoragePlusModProbe.asLong(energyStoredObj, 0L);
            long maxEnergy = StoragePlusModProbe.asLong(maxEnergyObj, 0L);

            Object costObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getCostPerTick", "getEnergyCostPerTick", "getPowerDrain", "getDrainPerTick", "getEuPerTick" },
                new String[] { "costPerTick", "energyCostPerTick", "energyCost", "drainPerTick" });
            long costPerTick = StoragePlusModProbe.asLong(costObj, 0L);

            Object poweredObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "isPowered", "hasPower", "isActive", "isOnline" },
                new String[] { "powered", "isPowered", "active" });
            boolean powered = poweredObj != null
                ? StoragePlusModProbe.asBool(poweredObj, false)
                : (energyStored > 0L && energyStored >= costPerTick);

            Object linkedObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getLinkedControllers", "getControllers", "getLinkedControllerCount", "getControllerCount" },
                new String[] { "linkedControllers", "controllers", "controllerPositions" });
            int linkedControllers = StoragePlusModProbe.sizeOf(linkedObj);

            Object unassignedObj = StoragePlusModProbe.readProp(
                te,
                new String[] { "getUnassignedDisplayCount", "getUnassignedDisplays", "getUnassignedCount", "getDisplayCount" },
                new String[] { "unassignedDisplayCount", "unassignedDisplays", "unassignedCount" });
            int unassignedDisplayCount = StoragePlusModProbe.sizeOf(unassignedObj);

            m.put("powered", Boolean.valueOf(powered));
            m.put("energyStored", Long.valueOf(Math.max(0L, energyStored)));
            m.put("maxEnergy", Long.valueOf(Math.max(0L, maxEnergy)));
            m.put("costPerTick", Long.valueOf(Math.max(0L, costPerTick)));
            m.put("linkedControllers", Integer.valueOf(Math.max(0, linkedControllers)));
            m.put("unassignedDisplayCount", Integer.valueOf(Math.max(0, unassignedDisplayCount)));
            m.put("owner", StoragePlusModProbe.extractTileOwner(te));
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Map<String, Object> readDrawer(int dim, TileEntity te) {
        try {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("dim", Integer.valueOf(dim));
            m.put("x", Integer.valueOf(te.xCoord));
            m.put("y", Integer.valueOf(te.yCoord));
            m.put("z", Integer.valueOf(te.zCoord));

            String type = resolveDrawerType(te);
            boolean locked = readDrawerLocked(te);
            boolean voidOverflow = StoragePlusModProbe.asBool(
                StoragePlusModProbe.readProp(
                    te,
                    new String[] { "isVoid", "isVoiding", "isVoidOverflow", "hasVoidUpgrade" },
                    new String[] { "voidOverflow", "isVoid", "voiding" }),
                false);
            boolean creative = StoragePlusModProbe.asBool(
                StoragePlusModProbe.readProp(
                    te,
                    new String[] { "isCreative", "hasCreativeUpgrade" },
                    new String[] { "creative", "isCreative" }),
                false);
            int priority = StoragePlusModProbe.asInt(
                StoragePlusModProbe.readProp(
                    te,
                    new String[] { "getPriority" },
                    new String[] { "priority" }),
                0);

            List<Map<String, Object>> slots = extractDrawerSlots(te);
            long maxStorage = StoragePlusModProbe.asLong(
                StoragePlusModProbe.readProp(
                    te,
                    new String[] { "getMaxStorage", "getStorageLimit", "getCapacity", "getSlotCapacity" },
                    new String[] { "maxStorage", "capacity" }),
                0L);
            if (maxStorage <= 0L) {
                for (int i = 0; i < slots.size(); i++) {
                    long cap = StoragePlusModProbe.asLong(slots.get(i).get("capacityLong"), 0L);
                    if (cap > maxStorage) {
                        maxStorage = cap;
                    }
                }
            }

            m.put("type", type);
            m.put("locked", Boolean.valueOf(locked));
            m.put("voidOverflow", Boolean.valueOf(voidOverflow));
            m.put("creative", Boolean.valueOf(creative));
            m.put("maxStorage", Long.valueOf(Math.max(0L, maxStorage)));
            m.put("priority", Integer.valueOf(priority));
            m.put("owner", StoragePlusModProbe.extractTileOwner(te));
            m.put("slots", slots);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean readDrawerLocked(TileEntity te) {
        return StoragePlusModProbe.asBool(
            StoragePlusModProbe.readProp(
                te,
                new String[] { "isLocked", "getLocked" },
                new String[] { "locked", "isLocked" }),
            false);
    }

    private String resolveDrawerType(TileEntity te) {
        String clsSimple = te.getClass().getSimpleName();
        Object dt = StoragePlusModProbe.invokeNoArg(te, "getDrawerType", "getType");
        if (dt != null) {
            String s = String.valueOf(dt).trim();
            if (!s.isEmpty() && !s.contains("@")) {
                if (clsSimple.toLowerCase(Locale.ROOT).contains("fluid") && !s.toLowerCase(Locale.ROOT).contains("fluid")) {
                    return "FLUID_" + s;
                }
                if (clsSimple.toLowerCase(Locale.ROOT).contains("essentia") && !s.toLowerCase(Locale.ROOT).contains("essentia")) {
                    return "ESSENTIA_" + s;
                }
                return s;
            }
        }
        return clsSimple.replace("Tile", "");
    }

    private List<Map<String, Object>> extractDrawerSlots(TileEntity te) {
        List<Map<String, Object>> slots = new ArrayList<Map<String, Object>>();
        String clsLower = te.getClass().getSimpleName().toLowerCase(Locale.ROOT);

        // 1. Check 64-bit IBigFluidHandler first for fluid drawers (avoids 32-bit int truncation)
        Object fluidHandler = null;
        if (clsBigFluidHandler != null && clsBigFluidHandler.isInstance(te)) {
            fluidHandler = te;
        } else {
            fluidHandler = StoragePlusModProbe.readProp(
                te,
                new String[] { "getFluidHandler", "getBigFluidHandler" },
                new String[] { "fluidHandler", "bigFluidHandler" });
            if (fluidHandler == null && clsLower.contains("fluid")) {
                fluidHandler = StoragePlusModProbe.readProp(
                    te,
                    new String[] { "getHandler", "getStorage" },
                    new String[] { "handler", "storage" });
            }
        }
        if (fluidHandler != null) {
            extractBigFluidSlots(fluidHandler, slots);
            if (!slots.isEmpty()) {
                return slots;
            }
        }

        // 2. Check Essentia drawer handler (Thaumcraft integration in GTNH)
        Object essentiaHandler = StoragePlusModProbe.readProp(
            te,
            new String[] { "getEssentiaHandler", "getAspectHandler" },
            new String[] { "essentiaHandler", "aspectHandler" });
        if (essentiaHandler == null && (clsLower.contains("essentia") || clsLower.contains("aspect"))) {
            essentiaHandler = StoragePlusModProbe.readProp(
                te,
                new String[] { "getHandler", "getStorage" },
                new String[] { "handler", "storage" });
        }
        if (essentiaHandler != null) {
            extractEssentiaSlots(essentiaHandler, slots);
            if (!slots.isEmpty()) {
                return slots;
            }
        }

        // 3. Item / Compacting / Ender drawer BigItemHandler
        Object itemHandler = StoragePlusModProbe.readProp(
            te,
            new String[] { "getHandler", "getStorage", "getItemHandler", "getBigItemHandler" },
            new String[] { "handler", "storage", "itemHandler", "bigItemHandler" });
        if (itemHandler != null) {
            if (isBigFluidHandlerObj(itemHandler)) {
                extractBigFluidSlots(itemHandler, slots);
            } else {
                extractBigItemSlots(itemHandler, slots);
            }
        }
        return slots;
    }

    private boolean isBigFluidHandlerObj(Object obj) {
        if (obj == null) {
            return false;
        }
        if (clsBigFluidHandler != null && clsBigFluidHandler.isInstance(obj)) {
            return true;
        }
        String name = obj.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        return name.contains("fluid");
    }

    private void extractBigFluidSlots(Object handler, List<Map<String, Object>> out) {
        // Strategy A: getTanks() + per-tank 64-bit getters (getFluidAmount/getLongAmount/getTankCapacity)
        Object tanksCountObj = StoragePlusModProbe.invokeNoArg(handler, "getTanks", "getTankCount", "getSlots");
        if (tanksCountObj instanceof Number) {
            int tanks = Math.min(32, Math.max(0, ((Number) tanksCountObj).intValue()));
            for (int i = 0; i < tanks; i++) {
                Integer idx = Integer.valueOf(i);
                Object fluidObj = StoragePlusModProbe.invokeSingleArg(handler, "getFluidInTank", int.class, idx);
                if (fluidObj == null) {
                    fluidObj = StoragePlusModProbe.invokeSingleArg(handler, "getBigFluidInTank", int.class, idx);
                }
                if (fluidObj == null) {
                    fluidObj = StoragePlusModProbe.invokeSingleArg(handler, "getFluid", int.class, idx);
                }
                if (fluidObj == null) {
                    fluidObj = StoragePlusModProbe.invokeSingleArg(handler, "getLockedFluid", int.class, idx);
                }

                // Read 64-bit long amount directly so >2.14B mB never overflows!
                Object amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getFluidAmountLong", int.class, idx);
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getLongAmount", int.class, idx);
                }
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getFluidAmount", int.class, idx);
                }
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getRealAmount", int.class, idx);
                }
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getAmount", int.class, idx);
                }
                if (amtObj == null && fluidObj != null) {
                    amtObj = StoragePlusModProbe.readProp(
                        fluidObj,
                        new String[] { "getAmountLong", "getLongAmount", "getAmount" },
                        new String[] { "amount" });
                }

                Object capObj = StoragePlusModProbe.invokeSingleArg(handler, "getTankCapacityLong", int.class, idx);
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getLongTankCapacity", int.class, idx);
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getTankCapacity", int.class, idx);
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getLongCapacity", int.class, idx);
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getCapacity", int.class, idx);
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeNoArg(handler, "getTankCapacity", "getCapacity", "getMaxCapacity");
                }

                long amountLong = Math.max(0L, StoragePlusModProbe.asLong(amtObj, 0L));
                long capacityLong = Math.max(0L, StoragePlusModProbe.asLong(capObj, 0L));
                String name = StoragePlusModProbe.describeFluidStack(fluidObj, assets);
                if (name.isEmpty() && amountLong <= 0L) {
                    continue;
                }
                out.add(buildSlotMap("fluid", name.isEmpty() ? "(Empty)" : name, amountLong, capacityLong));
            }
            if (!out.isEmpty()) {
                return;
            }
        }

        // Strategy B: tank array/collection field or getter (BigFluidTank[] / List<BigFluidTank>)
        Object tankColl = StoragePlusModProbe.readProp(
            handler,
            new String[] { "getTankList", "getBigTanks", "getTanks" },
            new String[] { "tankList", "tanks", "bigTanks", "fluidTanks" });
        if (tankColl != null) {
            List<Object> list = toObjectList(tankColl, 32);
            for (int i = 0; i < list.size(); i++) {
                Object tank = list.get(i);
                if (tank == null) continue;
                Object fluidObj = StoragePlusModProbe.readProp(
                    tank,
                    new String[] { "getFluid", "getFluidStack", "getFilterStack" },
                    new String[] { "fluid", "fluidStack", "filterStack", "lockedFluid" });
                Object amtObj = StoragePlusModProbe.readProp(
                    tank,
                    new String[] { "getFluidAmountLong", "getLongAmount", "getRealAmount", "getFluidAmount", "getAmount" },
                    new String[] { "amount", "fluidAmount", "stored" });
                Object capObj = StoragePlusModProbe.readProp(
                    tank,
                    new String[] { "getCapacityLong", "getLongCapacity", "getRealCapacity", "getCapacity" },
                    new String[] { "capacity", "maxCapacity" });
                long amountLong = Math.max(0L, StoragePlusModProbe.asLong(amtObj, 0L));
                if (amountLong == 0L && fluidObj instanceof FluidStack) {
                    amountLong = Math.max(0L, ((FluidStack) fluidObj).amount);
                }
                long capacityLong = Math.max(0L, StoragePlusModProbe.asLong(capObj, 0L));
                String name = StoragePlusModProbe.describeFluidStack(fluidObj, assets);
                if (name.isEmpty() && amountLong <= 0L) {
                    continue;
                }
                out.add(buildSlotMap("fluid", name.isEmpty() ? "(Empty)" : name, amountLong, capacityLong));
            }
        }
    }

    private void extractEssentiaSlots(Object handler, List<Map<String, Object>> out) {
        Object slotsCountObj = StoragePlusModProbe.invokeNoArg(handler, "getSlots", "getTankCount", "size");
        if (slotsCountObj instanceof Number) {
            int count = Math.min(32, Math.max(0, ((Number) slotsCountObj).intValue()));
            for (int i = 0; i < count; i++) {
                Integer idx = Integer.valueOf(i);
                Object aspectObj = StoragePlusModProbe.invokeSingleArg(handler, "getAspect", int.class, idx);
                if (aspectObj == null) {
                    aspectObj = StoragePlusModProbe.invokeSingleArg(handler, "getAspectInSlot", int.class, idx);
                }
                if (aspectObj == null) {
                    aspectObj = StoragePlusModProbe.invokeSingleArg(handler, "getStoredAspect", int.class, idx);
                }
                Object amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getAmountLong", int.class, idx);
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getAmount", int.class, idx);
                }
                Object capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimitLong", int.class, idx);
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimit", int.class, idx);
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getCapacity", int.class, idx);
                }
                long amountLong = Math.max(0L, StoragePlusModProbe.asLong(amtObj, 0L));
                long capacityLong = Math.max(0L, StoragePlusModProbe.asLong(capObj, 0L));
                String name = StoragePlusModProbe.describeAspect(aspectObj);
                if (name.isEmpty() && amountLong <= 0L) {
                    continue;
                }
                out.add(buildSlotMap("essentia", name.isEmpty() ? "(Empty)" : name, amountLong, capacityLong));
            }
            if (!out.isEmpty()) {
                return;
            }
        }

        Object stored = StoragePlusModProbe.readProp(
            handler,
            new String[] { "getStoredAspects", "getStoredStacks", "getAspects" },
            new String[] { "storedAspects", "storedStacks", "aspects", "slots" });
        if (stored instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) stored;
            long defaultCap = Math.max(0L, StoragePlusModProbe.asLong(
                StoragePlusModProbe.invokeNoArg(handler, "getMaxStorage", "getCapacity", "getSlotLimit"), 0L));
            int n = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (n++ >= 32) break;
                String name = StoragePlusModProbe.describeAspect(e.getKey());
                long amt = Math.max(0L, StoragePlusModProbe.asLong(e.getValue(), 0L));
                if (!name.isEmpty() || amt > 0L) {
                    out.add(buildSlotMap("essentia", name, amt, defaultCap));
                }
            }
        } else if (stored != null) {
            List<Object> list = toObjectList(stored, 32);
            for (int i = 0; i < list.size(); i++) {
                Object entry = list.get(i);
                if (entry == null) continue;
                Object aspect = StoragePlusModProbe.readProp(entry, new String[] { "getAspect" }, new String[] { "aspect" });
                long amt = Math.max(0L, StoragePlusModProbe.asLong(
                    StoragePlusModProbe.readProp(entry, new String[] { "getAmountLong", "getAmount" }, new String[] { "amount" }), 0L));
                long cap = Math.max(0L, StoragePlusModProbe.asLong(
                    StoragePlusModProbe.readProp(entry, new String[] { "getCapacityLong", "getCapacity" }, new String[] { "capacity" }), 0L));
                String name = StoragePlusModProbe.describeAspect(aspect);
                if (!name.isEmpty() || amt > 0L) {
                    out.add(buildSlotMap("essentia", name, amt, cap));
                }
            }
        }
    }

    private void extractBigItemSlots(Object handler, List<Map<String, Object>> out) {
        // Strategy A: getStoredStacks() -> List<BigStack>
        Object storedStacks = StoragePlusModProbe.readProp(
            handler,
            new String[] { "getStoredStacks" },
            new String[] { "storedStacks" });
        if (storedStacks != null) {
            List<Object> list = toObjectList(storedStacks, 32);
            for (int i = 0; i < list.size(); i++) {
                Object bs = list.get(i);
                if (bs == null) continue;
                Object stackObj = StoragePlusModProbe.readProp(
                    bs,
                    new String[] { "getStack", "getItemStack" },
                    new String[] { "stack", "itemStack" });
                Object amtObj = StoragePlusModProbe.readProp(
                    bs,
                    new String[] { "getAmountLong", "getLongAmount", "getAmount" },
                    new String[] { "amount", "count" });
                long amountLong = Math.max(0L, StoragePlusModProbe.asLong(amtObj, 0L));
                if (amountLong == 0L && stackObj instanceof ItemStack) {
                    amountLong = Math.max(0L, ((ItemStack) stackObj).stackSize);
                }
                Object capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimitLong", int.class, Integer.valueOf(i));
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimit", int.class, Integer.valueOf(i));
                }
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeNoArg(handler, "getSlotLimit", "getMaxStorage", "getMultiplier");
                }
                long capacityLong = Math.max(0L, StoragePlusModProbe.asLong(capObj, 0L));
                String name = StoragePlusModProbe.describeItemStack(stackObj, assets);
                if (name.isEmpty() && amountLong <= 0L) {
                    continue;
                }
                out.add(buildSlotMap("item", name.isEmpty() ? "(Empty)" : name, amountLong, capacityLong));
            }
            if (!out.isEmpty()) {
                return;
            }
        }

        // Strategy B: getSlots() + getStackInSlot(i) + getAmount(i) + getSlotLimit(i)
        Object slotsCountObj = StoragePlusModProbe.invokeNoArg(handler, "getSlots", "getSizeInventory");
        if (slotsCountObj instanceof Number) {
            int count = Math.min(32, Math.max(0, ((Number) slotsCountObj).intValue()));
            for (int i = 0; i < count; i++) {
                Integer idx = Integer.valueOf(i);
                Object stackObj = StoragePlusModProbe.invokeSingleArg(handler, "getStackInSlot", int.class, idx);
                if (stackObj == null) {
                    stackObj = StoragePlusModProbe.invokeSingleArg(handler, "getLockedStack", int.class, idx);
                }
                Object amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getAmountLong", int.class, idx);
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getRealAmount", int.class, idx);
                }
                if (amtObj == null) {
                    amtObj = StoragePlusModProbe.invokeSingleArg(handler, "getAmount", int.class, idx);
                }
                long amountLong = Math.max(0L, StoragePlusModProbe.asLong(amtObj, 0L));
                if (amountLong == 0L && stackObj instanceof ItemStack) {
                    amountLong = Math.max(0L, ((ItemStack) stackObj).stackSize);
                }
                Object capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimitLong", int.class, idx);
                if (capObj == null) {
                    capObj = StoragePlusModProbe.invokeSingleArg(handler, "getSlotLimit", int.class, idx);
                }
                long capacityLong = Math.max(0L, StoragePlusModProbe.asLong(capObj, 0L));
                String name = StoragePlusModProbe.describeItemStack(stackObj, assets);
                if (name.isEmpty() && amountLong <= 0L) {
                    continue;
                }
                out.add(buildSlotMap("item", name.isEmpty() ? "(Empty)" : name, amountLong, capacityLong));
            }
        }
    }

    private void readEnderFrequencies(List<Map<String, Object>> out) {
        if (mEnderDataFor == null) {
            return;
        }
        WorldServer overworld = StoragePlusModProbe.getOverworldSafe();
        if (overworld == null) {
            return;
        }
        try {
            Object savedData = mEnderDataFor.invoke(null, overworld);
            if (savedData == null) {
                return;
            }
            Object freqsObj = StoragePlusModProbe.readProp(
                savedData,
                new String[] { "getFrequencies", "getItemHandlers", "getAllFrequencies" },
                new String[] { "frequencies", "itemHandlers", "frequencyMap" });
            if (!(freqsObj instanceof Map)) {
                return;
            }
            Map<?, ?> freqMap = (Map<?, ?>) freqsObj;
            int count = 0;
            for (Map.Entry<?, ?> entry : freqMap.entrySet()) {
                if (count >= MAX_ENDER_FREQS) {
                    break;
                }
                if (entry.getKey() == null || entry.getValue() == null) {
                    continue;
                }
                String freqId = String.valueOf(entry.getKey());
                Object handler = entry.getValue();
                List<Map<String, Object>> slots = new ArrayList<Map<String, Object>>();
                if (isBigFluidHandlerObj(handler)) {
                    extractBigFluidSlots(handler, slots);
                } else {
                    extractBigItemSlots(handler, slots);
                }

                boolean locked = StoragePlusModProbe.asBool(
                    StoragePlusModProbe.readProp(handler, new String[] { "isLocked" }, new String[] { "locked" }),
                    false);
                boolean voidOverflow = StoragePlusModProbe.asBool(
                    StoragePlusModProbe.readProp(handler, new String[] { "isVoid", "isVoiding" }, new String[] { "isVoid", "voidOverflow" }),
                    false);

                String owner = StoragePlusModProbe.asString(
                    StoragePlusModProbe.readProp(
                        handler,
                        new String[] { "getOwnerName", "getOwner", "getPlayerName" },
                        new String[] { "ownerName", "owner", "playerName" }),
                    "");

                Map<String, Object> rec = new LinkedHashMap<String, Object>();
                rec.put("frequency", freqId);
                rec.put("owner", owner);
                rec.put("locked", Boolean.valueOf(locked));
                rec.put("voidOverflow", Boolean.valueOf(voidOverflow));
                rec.put("slots", slots);
                out.add(rec);
                count++;
            }
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.storage_plus] EnderSavedData inspection failed: {}", t.getMessage());
            }
        }
    }

    private static Map<String, Object> buildSlotMap(String kind, String name, long amountLong, long capacityLong) {
        Map<String, Object> s = new LinkedHashMap<String, Object>();
        s.put("kind", kind);
        s.put("name", name);
        s.put("amountLong", Long.valueOf(amountLong));
        s.put("capacityLong", Long.valueOf(capacityLong));
        s.put("fillPct", Double.valueOf(StoragePlusModProbe.computeFillPct(amountLong, capacityLong)));
        return s;
    }

    private static List<Object> toObjectList(Object obj, int maxLen) {
        if (obj == null) {
            return Collections.emptyList();
        }
        List<Object> out = new ArrayList<Object>();
        if (obj instanceof Collection) {
            for (Object item : (Collection<?>) obj) {
                if (out.size() >= maxLen) break;
                out.add(item);
            }
        } else if (obj.getClass().isArray()) {
            int len = Math.min(maxLen, Array.getLength(obj));
            for (int i = 0; i < len; i++) {
                out.add(Array.get(obj, i));
            }
        }
        return out;
    }
}
