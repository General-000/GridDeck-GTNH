package com.general000.griddeck.ext.gt.bridge;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fluids.FluidStack;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.core.util.LoadedChunkTeScanner;
import com.general000.griddeck.ext.gt.model.BatteryBufferInfo;
import com.general000.griddeck.ext.gt.model.GtActionResult;
import com.general000.griddeck.ext.gt.model.GtBlockInspectResult;
import com.general000.griddeck.ext.gt.model.GtMachineEntry;
import com.general000.griddeck.ext.gt.model.GtMachineScanResult;
import com.general000.griddeck.ext.gt.model.GtPowerScanResult;
import com.general000.griddeck.ext.gt.model.GtStackSummary;
import com.general000.griddeck.ext.gt.model.LscInfo;
import com.general000.griddeck.ext.gt.model.WirelessPowerInfo;
import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.registry.GameData;

/**
 * Reflection-backed GTNH 2.9.0 vanilla GregTech 5U + KekzTech LSC + WirelessNetworkManager world bridge.
 * <p>
 * Invariants:
 * <ul>
 *   <li>Zero compile-time {@code gregtech.*} or {@code appeng.*} imports.</li>
 *   <li>Zero implicit chunk loading: only scans {@code world.loadedTileEntityList} and always checks
 *       {@code world.blockExists(x, y, z)} before positional {@code getTileEntity}/{@code getBlock}.</li>
 *   <li>Bounded TE scan ({@value #MAX_SCAN_TES} TEs/pass) and bounded machine result ({@value #MAX_MACHINES}).</li>
 * </ul>
 */
public final class Gt5uReflectBridge implements GtWorldBridge {

    public static final int MAX_SCAN_TES = 20000;
    public static final int MAX_MACHINES = 500;
    public static final int MAX_LSCS = 128;
    public static final int MAX_BATTERY_BUFFERS = 256;
    private static final int MAX_IO_STACKS = 12;

    private static final class StackDescriptor {
        final String iconKey;
        final String regName;
        final int meta;

        StackDescriptor(String iconKey, String regName, int meta) {
            this.iconKey = iconKey;
            this.regName = regName;
            this.meta = meta;
        }
    }

    private final Gt5uApiProbe probe;
    private final AssetRegistry assets;
    private final Logger log;
    private final ConcurrentHashMap<Integer, StackDescriptor> stackDescCache = new ConcurrentHashMap<Integer, StackDescriptor>();

    Gt5uReflectBridge(Gt5uApiProbe probe, AssetRegistry assets, Logger log) {
        this.probe = probe;
        this.assets = assets;
        this.log = log;
    }

    @Override
    public boolean isGtAvailable() {
        return probe.available;
    }

    @Override
    public String getHealthStatus() {
        return probe.healthStatus();
    }

    @Override
    public String getDetectedVersion() {
        return probe.detectedVersion();
    }

    @Override
    public String getHealthDetail() {
        return probe.healthDetail();
    }

    @Override
    public GtPowerScanResult scanPower(String requestedOwner, String callerUser) {
        GtPowerScanResult res = new GtPowerScanResult();
        res.gtAvailable = probe.available;
        res.wirelessAvailable = probe.wirelessAvailable;

        MinecraftServer server = getServerSafe();
        if (server == null) {
            return res;
        }

        Set<String> discoveredLscOwners = new LinkedHashSet<String>();
        LoadedChunkTeScanner.ScanResult teScan = LoadedChunkTeScanner.scan(server, MAX_SCAN_TES,
            te -> te != null && !te.isInvalid() && probe.clsIGregTechTE != null && probe.clsIGregTechTE.isInstance(te));
        res.scannedTileEntities = teScan.scannedCount;
        res.truncated = teScan.truncated;

        for (int i = 0; i < teScan.tiles.size(); i++) {
            TileEntity te = teScan.tiles.get(i);
            if (te == null || te.isInvalid()) continue;
            if (probe.clsBaseMetaPipeEntity != null && probe.clsBaseMetaPipeEntity.isInstance(te)) continue;
            int dim = (te.getWorldObj() != null && te.getWorldObj().provider != null)
                ? te.getWorldObj().provider.dimensionId : 0;

            Object mte = invokeObj(probe.mGetMetaTileEntity, te);
            if (mte == null) continue;
            if (probe.clsMetaPipeEntity != null && probe.clsMetaPipeEntity.isInstance(mte)) continue;

            if (probe.isLsc(mte)) {
                if (res.lscs.size() < MAX_LSCS) {
                    LscInfo lsc = readLscInfo(dim, te, mte);
                    if (lsc != null) {
                        res.lscs.add(lsc);
                        if (notBlank(lsc.owner) && discoveredLscOwners.size() < 8) {
                            discoveredLscOwners.add(lsc.owner);
                        }
                    }
                } else {
                    res.truncated = true;
                }
            } else if (probe.isBatteryBuffer(mte)) {
                if (res.batteryBuffers.size() < MAX_BATTERY_BUFFERS) {
                    BatteryBufferInfo bat = readBatteryBufferInfo(dim, te, mte);
                    if (bat != null) {
                        res.batteryBuffers.add(bat);
                    }
                } else {
                    res.truncated = true;
                }
            }
        }

        populateWirelessPower(server, res, requestedOwner, callerUser, discoveredLscOwners);
        return res;
    }

    @Override
    public GtMachineScanResult scanMachines() {
        GtMachineScanResult res = new GtMachineScanResult();
        res.gtAvailable = probe.available;

        MinecraftServer server = getServerSafe();
        if (server == null || server.worldServers == null) {
            return res;
        }

        LoadedChunkTeScanner.ScanResult teScan = LoadedChunkTeScanner.scan(server, MAX_SCAN_TES,
            te -> te != null && !te.isInvalid() && probe.clsIGregTechTE != null && probe.clsIGregTechTE.isInstance(te));
        res.scannedTileEntities = teScan.scannedCount;
        res.truncated = teScan.truncated;

        for (int i = 0; i < teScan.tiles.size(); i++) {
            TileEntity te = teScan.tiles.get(i);
            if (te == null || te.isInvalid()) continue;
            if (probe.clsBaseMetaPipeEntity != null && probe.clsBaseMetaPipeEntity.isInstance(te)) continue;

            Object mte = invokeObj(probe.mGetMetaTileEntity, te);
            if (mte == null) continue;
            if (probe.clsMetaPipeEntity != null && probe.clsMetaPipeEntity.isInstance(mte)) continue;

            boolean isMulti = probe.clsMultiBlockBase != null && probe.clsMultiBlockBase.isInstance(mte);
            boolean isHatch = !isMulti && probe.clsHatch != null && probe.clsHatch.isInstance(mte);
            if (isHatch) continue;

            if (res.machines.size() >= MAX_MACHINES) {
                res.truncated = true;
                break;
            }

            int dim = (te.getWorldObj() != null && te.getWorldObj().provider != null)
                ? te.getWorldObj().provider.dimensionId : 0;
            // Skip expensive getStoredInputs()/getStoredFluids() during list scans (detail-only)
            GtMachineEntry entry = readMachineEntry(dim, te, mte, isMulti, false);
            if (entry != null) {
                res.machines.add(entry);
            }
        }
        return res;
    }

    @Override
    public GtActionResult toggleMachine(int dim, int x, int y, int z, boolean enabled, String actor, boolean isOp) {
        if (!probe.available) {
            return GtActionResult.error("gt_unavailable", "服务端未检测到 GregTech 5U");
        }
        WorldServer ws = getLoadedWorld(dim);
        if (ws == null) {
            return GtActionResult.error("world_unloaded", "维度 D" + dim + " 未加载");
        }
        if (!ws.blockExists(x, y, z)) {
            return GtActionResult.error("chunk_unloaded", "目标坐标所在区块未加载，拒绝隐式加载区块");
        }
        TileEntity te = ws.getTileEntity(x, y, z);
        if (te == null || te.isInvalid() || !probe.clsIGregTechTE.isInstance(te)) {
            return GtActionResult.error("not_gt_machine", "目标位置不是有效的 GT5U 机器");
        }
        if (probe.clsBaseMetaPipeEntity != null && probe.clsBaseMetaPipeEntity.isInstance(te)) {
            return GtActionResult.error("unsupported_target", "GT 管道/线缆不支持启停控制");
        }
        Object mte = invokeObj(probe.mGetMetaTileEntity, te);
        if (mte == null || (probe.clsMetaPipeEntity != null && probe.clsMetaPipeEntity.isInstance(mte))) {
            return GtActionResult.error("unsupported_target", "目标 GT 方块不支持启停控制");
        }

        String owner = invokeStr(probe.mGetOwnerName, te);
        if (!isOp && (!notBlank(owner) || actor == null || !owner.equalsIgnoreCase(actor.trim()))) {
            return GtActionResult.error("forbidden",
                notBlank(owner)
                    ? ("仅机器所有者 (" + owner + ") 或 OP 可远程启停此机器")
                    : "无主机器仅服务器 OP 可远程启停");
        }

        try {
            if (enabled) {
                if (probe.mEnableWorking == null) {
                    return GtActionResult.error("unsupported", "当前 GT 版本不支持 enableWorking");
                }
                probe.mEnableWorking.invoke(te);
            } else {
                if (probe.mDisableWorking == null) {
                    return GtActionResult.error("unsupported", "当前 GT 版本不支持 disableWorking");
                }
                probe.mDisableWorking.invoke(te);
            }
            te.markDirty();
            boolean nowAllowed = invokeBool(probe.mIsAllowedToWork, te, enabled);
            boolean nowActive = invokeBool(probe.mIsActive, te, false);
            String newStatus = !nowAllowed ? "disabled" : (nowActive ? "active" : "idle");
            return GtActionResult.okToggle(enabled ? "已开启机器运行" : "已暂停机器运行", nowAllowed, newStatus);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.warn("[ext.gt] toggleMachine failed at D{} ({},{},{}): {}",
                    Integer.valueOf(dim), Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z), t.getMessage());
            }
            return GtActionResult.error("exec_failed", "启停执行失败: " + t.getMessage());
        }
    }

    @Override
    public GtBlockInspectResult inspectBlock(int dim, int x, int y, int z) {
        WorldServer ws = getLoadedWorld(dim);
        if (ws == null || !ws.blockExists(x, y, z)) {
            return GtBlockInspectResult.unloaded(dim, x, y, z);
        }

        TileEntity te = ws.getTileEntity(x, y, z);
        if (probe.available && te != null && !te.isInvalid() && probe.clsIGregTechTE.isInstance(te)) {
            Object mte = invokeObj(probe.mGetMetaTileEntity, te);
            if (mte != null) {
                GtBlockInspectResult res = new GtBlockInspectResult();
                res.loaded = true;
                res.dim = dim;
                res.x = x;
                res.y = y;
                res.z = z;

                int metaTileId = invokeInt(probe.mGetMetaTileID, te, -1);
                String[] names = resolveDisplayAndEnName(metaTileId, mte);
                StackDescriptor sd = resolveStackDescriptor(metaTileId, mte);
                res.displayName = names[0];
                res.iconKey = sd != null ? sd.iconKey : "";
                res.owner = safeStr(invokeStr(probe.mGetOwnerName, te));
                res.active = invokeBool(probe.mIsActive, te, false);
                res.category = probe.isLsc(mte) ? "lsc" : "gt_machine";

                Block block = ws.getBlock(x, y, z);
                if (block != null) {
                    try {
                        String rn = GameData.getBlockRegistry().getNameForObject(block);
                        res.blockId = rn != null ? rn : "gregtech:gt.blockmachines";
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                        res.blockId = "gregtech:gt.blockmachines";
                    }
                }
                return res;
            }
        }

        return FallbackGtWorldBridge.inspectVanillaOrAeBlock(dim, x, y, z, probe, assets);
    }

    @Override
    public GtActionResult teleportPlayer(String playerName, int dim, int x, int y, int z) {
        return FallbackGtWorldBridge.performSameDimTeleport(playerName, dim, x, y, z, log);
    }

    @Override
    public File getWorldSaveDataDir() {
        return FallbackGtWorldBridge.resolveWorldSaveDataDir();
    }

    // ---- Internal inspection helpers ----

    private LscInfo readLscInfo(int dim, TileEntity te, Object mte) {
        try {
            int metaTileId = invokeInt(probe.mGetMetaTileID, te, -1);
            String[] names = resolveDisplayAndEnName(metaTileId, mte);
            StackDescriptor sd = resolveStackDescriptor(metaTileId, mte);

            LscInfo info = new LscInfo();
            info.id = "lsc:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord;
            info.dim = dim;
            info.x = te.xCoord;
            info.y = te.yCoord;
            info.z = te.zCoord;
            info.name = names[0];
            info.owner = safeStr(invokeStr(probe.mGetOwnerName, te));
            info.iconKey = sd != null ? sd.iconKey : "";
            info.active = invokeBool(probe.mIsActive, te, false);
            info.allowedToWork = invokeBool(probe.mIsAllowedToWork, te, true);
            info.structureValid = readBoolField(probe.fMMachine, mte, false);

            BigInteger stored = readBigInt(probe.mLscGetStored, mte);
            if (stored == null) {
                stored = BigInteger.valueOf(Math.max(0L, invokeLong(probe.mGetStoredEU, te, 0L)));
            }
            BigInteger cap = readBigInt(probe.mLscGetCapacity, mte);
            if (cap == null) {
                cap = BigInteger.valueOf(Math.max(0L, invokeLong(probe.mGetEUCapacity, te, 0L)));
            }
            info.storedEu = stored.toString();
            info.capacityEu = cap.toString();
            info.fillPct = computeFillPct(stored, cap);

            long inAvg = readLongDataAvg(invokeObj(probe.mLscGetInputValues, mte));
            long outAvg = readLongDataAvg(invokeObj(probe.mLscGetOutputValues, mte));
            info.inputEuPerTick = inAvg;
            info.outputEuPerTick = outAvg;
            info.netEuPerTick = inAvg - outAvg;

            info.wirelessMode = invokeBool(probe.mLscIsWirelessMode, mte, false);
            BigInteger wirelessVal = readBigInt(probe.mLscGetWirelessValue, mte);
            info.wirelessValue = wirelessVal != null ? wirelessVal.toString() : "0";
            return info;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.gt] Failed to inspect LSC at D{} ({},{},{}): {}",
                    Integer.valueOf(dim), Integer.valueOf(te.xCoord), Integer.valueOf(te.yCoord),
                    Integer.valueOf(te.zCoord), t.getMessage());
            }
            return null;
        }
    }

    private BatteryBufferInfo readBatteryBufferInfo(int dim, TileEntity te, Object mte) {
        try {
            int metaTileId = invokeInt(probe.mGetMetaTileID, te, -1);
            String[] names = resolveDisplayAndEnName(metaTileId, mte);
            StackDescriptor sd = resolveStackDescriptor(metaTileId, mte);

            BatteryBufferInfo info = new BatteryBufferInfo();
            info.id = "bat:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord;
            info.dim = dim;
            info.x = te.xCoord;
            info.y = te.yCoord;
            info.z = te.zCoord;
            info.metaTileId = metaTileId;
            info.name = names[0];
            info.owner = safeStr(invokeStr(probe.mGetOwnerName, te));
            info.iconKey = sd != null ? sd.iconKey : "";
            info.active = invokeBool(probe.mIsActive, te, false);
            info.storedEu = Math.max(0L, invokeLong(probe.mGetStoredEU, te, 0L));
            info.capacityEu = Math.max(0L, invokeLong(probe.mGetEUCapacity, te, 0L));
            info.fillPct = computeFillPct(BigInteger.valueOf(info.storedEu), BigInteger.valueOf(info.capacityEu));
            return info;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.gt] Failed to inspect battery buffer at D{} ({},{},{}): {}",
                    Integer.valueOf(dim), Integer.valueOf(te.xCoord), Integer.valueOf(te.yCoord),
                    Integer.valueOf(te.zCoord), t.getMessage());
            }
            return null;
        }
    }

    private GtMachineEntry readMachineEntry(int dim, TileEntity te, Object mte, boolean isMulti,
        boolean includeIoStacks) {
        try {
            int metaTileId = invokeInt(probe.mGetMetaTileID, te, -1);
            if (metaTileId < 0) return null;

            String[] names = resolveDisplayAndEnName(metaTileId, mte);
            StackDescriptor sd = resolveStackDescriptor(metaTileId, mte);

            GtMachineEntry entry = new GtMachineEntry();
            entry.id = "gt:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord;
            entry.dim = dim;
            entry.x = te.xCoord;
            entry.y = te.yCoord;
            entry.z = te.zCoord;
            entry.metaTileId = metaTileId;
            entry.name = names[0];
            entry.enName = names[1];
            entry.iconKey = sd != null ? sd.iconKey : "";
            entry.owner = safeStr(invokeStr(probe.mGetOwnerName, te));
            entry.multiblock = isMulti;
            entry.lsc = probe.isLsc(mte);
            entry.batteryBuffer = probe.isBatteryBuffer(mte);

            entry.active = invokeBool(probe.mIsActive, te, false);
            entry.allowedToWork = invokeBool(probe.mIsAllowedToWork, te, true);
            entry.progress = Math.max(0, invokeInt(probe.mGetProgress, te, 0));
            entry.maxProgress = Math.max(0, invokeInt(probe.mGetMaxProgress, te, 0));
            entry.progressPct = entry.maxProgress > 0
                ? Math.max(0, Math.min(100, (int) ((entry.progress * 100L) / entry.maxProgress)))
                : 0;
            entry.storedEu = Math.max(0L, invokeLong(probe.mGetStoredEU, te, 0L));
            entry.euCapacity = Math.max(0L, invokeLong(probe.mGetEUCapacity, te, 0L));
            entry.wasShutdown = invokeBool(probe.mWasShutdown, te, false);

            boolean criticalShutdown = false;
            Object shutReasonObj = invokeObj(probe.mGetLastShutDownReason, te);
            if (shutReasonObj != null) {
                criticalShutdown = invokeBool(probe.mShutDownWasCritical, shutReasonObj, false);
                String reasonStr = invokeStr(probe.mMsgGetDisplayString, shutReasonObj);
                if (!notBlank(reasonStr)) {
                    reasonStr = invokeStr(probe.mShutDownGetKey, shutReasonObj);
                }
                if (notBlank(reasonStr) && !"none".equalsIgnoreCase(reasonStr.trim())) {
                    entry.shutDownReason = FallbackGtWorldBridge.stripColor(reasonStr);
                }
            }

            if (isMulti) {
                entry.structureValid = readBoolField(probe.fMMachine, mte, false);
                entry.errorDisplayId = invokeInt(probe.mGetErrorDisplayID, mte, 0);
                entry.repairStatus = invokeInt(probe.mGetRepairStatus, mte, 0);
                entry.idealStatus = invokeInt(probe.mGetIdealStatus, mte, 0);

                if (probe.clsExtendedPowerMulti != null
                    && probe.clsExtendedPowerMulti.isInstance(mte)
                    && probe.fLEUt != null) {
                    entry.eut = readLongField(probe.fLEUt, mte, 0L);
                } else if (probe.fMEUt != null) {
                    entry.eut = readIntField(probe.fMEUt, mte, 0);
                }

                Object checkObj = invokeObj(probe.mGetCheckRecipeResult, mte);
                if (checkObj != null) {
                    String msg = invokeStr(probe.mMsgGetDisplayString, checkObj);
                    if (notBlank(msg)) {
                        entry.recipeMessage = FallbackGtWorldBridge.stripColor(msg);
                    }
                }

                entry.hasMaintenanceChecks = readBoolField(probe.fHasMaintChecks, mte, true);
                boolean okWrench = readBoolField(probe.fMWrench, mte, true);
                boolean okScrewdriver = readBoolField(probe.fMScrewdriver, mte, true);
                boolean okSoftMallet = readBoolField(probe.fMSoftMallet, mte, true);
                boolean okHardHammer = readBoolField(probe.fMHardHammer, mte, true);
                boolean okSoldering = readBoolField(probe.fMSolderingTool, mte, true);
                boolean okCrowbar = readBoolField(probe.fMCrowbar, mte, true);

                entry.maintenance.put("wrench", Boolean.valueOf(okWrench));
                entry.maintenance.put("screwdriver", Boolean.valueOf(okScrewdriver));
                entry.maintenance.put("softMallet", Boolean.valueOf(okSoftMallet));
                entry.maintenance.put("hardHammer", Boolean.valueOf(okHardHammer));
                entry.maintenance.put("solderingTool", Boolean.valueOf(okSoldering));
                entry.maintenance.put("crowbar", Boolean.valueOf(okCrowbar));

                if (entry.hasMaintenanceChecks) {
                    if (!okWrench) entry.missingMaintenance.add("wrench");
                    if (!okScrewdriver) entry.missingMaintenance.add("screwdriver");
                    if (!okSoftMallet) entry.missingMaintenance.add("softMallet");
                    if (!okHardHammer) entry.missingMaintenance.add("hardHammer");
                    if (!okSoldering) entry.missingMaintenance.add("solderingTool");
                    if (!okCrowbar) entry.missingMaintenance.add("crowbar");
                }

                if (includeIoStacks) {
                    collectItemStacks(invokeObj(probe.mGetStoredInputs, mte), entry.inputItems);
                    collectItemStacks(readObjField(probe.fMOutputItems, mte), entry.outputItems);
                    collectFluidStacks(invokeObj(probe.mGetStoredFluids, mte), entry.inputFluids);
                    collectFluidStacks(readObjField(probe.fMOutputFluids, mte), entry.outputFluids);
                }
            } else {
                entry.structureValid = true;
            }

            boolean maintIssue = isMulti && (entry.errorDisplayId != 0
                || (entry.idealStatus > 0 && entry.repairStatus < entry.idealStatus)
                || (entry.hasMaintenanceChecks && !entry.missingMaintenance.isEmpty()));
            boolean structIssue = isMulti && !entry.structureValid;
            boolean shutdownIssue = entry.wasShutdown && (criticalShutdown || notBlank(entry.shutDownReason));

            if (shutdownIssue || structIssue || maintIssue) {
                entry.status = "issue";
                entry.hasIssue = true;
            } else if (!entry.allowedToWork) {
                entry.status = "disabled";
                entry.hasIssue = false;
            } else if (entry.active) {
                entry.status = "active";
                entry.hasIssue = false;
            } else {
                entry.status = "idle";
                entry.hasIssue = false;
            }

            return entry;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) {
                log.debug("[ext.gt] Failed to inspect machine at D{} ({},{},{}): {}",
                    Integer.valueOf(dim), Integer.valueOf(te.xCoord), Integer.valueOf(te.yCoord),
                    Integer.valueOf(te.zCoord), t.getMessage());
            }
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void populateWirelessPower(MinecraftServer server, GtPowerScanResult res,
        String requestedOwner, String callerUser, Set<String> discoveredLscOwners) {
        if (!probe.wirelessAvailable || probe.mWirelessGetUserEU == null) {
            return;
        }

        Map<UUID, String> targets = new LinkedHashMap<UUID, String>();
        List<EntityPlayerMP> online = server.getConfigurationManager() != null
            ? server.getConfigurationManager().playerEntityList
            : null;

        if (notBlank(requestedOwner)) {
            resolvePlayerUuid(server, online, requestedOwner.trim(), targets);
        } else {
            if (online != null) {
                for (int i = 0; i < online.size(); i++) {
                    EntityPlayerMP p = online.get(i);
                    if (p != null && p.getUniqueID() != null) {
                        targets.put(p.getUniqueID(), p.getCommandSenderName());
                    }
                }
            }
            if (notBlank(callerUser)
                && !"local".equalsIgnoreCase(callerUser.trim())
                && !"guest".equalsIgnoreCase(callerUser.trim())
                && !containsIgnoreCase(targets.values(), callerUser.trim())) {
                resolvePlayerUuid(server, online, callerUser.trim(), targets);
            }
            if (targets.isEmpty() && discoveredLscOwners != null) {
                for (String ownerName : discoveredLscOwners) {
                    resolvePlayerUuid(server, online, ownerName, targets);
                }
            }
        }

        BigInteger totalEu = BigInteger.ZERO;
        WirelessPowerInfo matchedCaller = null;

        for (Map.Entry<UUID, String> e : targets.entrySet()) {
            UUID uuid = e.getKey();
            String name = e.getValue();
            BigInteger eu = queryUserWirelessEu(uuid);
            WirelessPowerInfo wpi = new WirelessPowerInfo(name, uuid.toString(), eu.toString());
            res.wirelessOwners.add(wpi);
            totalEu = totalEu.add(eu);
            if (notBlank(callerUser) && callerUser.trim().equalsIgnoreCase(name)) {
                matchedCaller = wpi;
            }
        }

        if (notBlank(requestedOwner) && !res.wirelessOwners.isEmpty()) {
            WirelessPowerInfo first = res.wirelessOwners.get(0);
            res.primaryWirelessOwner = first.owner;
            res.primaryWirelessUuid = first.uuid;
            res.primaryWirelessStoredEu = first.storedEu;
        } else if (matchedCaller != null) {
            res.primaryWirelessOwner = matchedCaller.owner;
            res.primaryWirelessUuid = matchedCaller.uuid;
            res.primaryWirelessStoredEu = matchedCaller.storedEu;
        } else if (res.wirelessOwners.size() == 1) {
            WirelessPowerInfo only = res.wirelessOwners.get(0);
            res.primaryWirelessOwner = only.owner;
            res.primaryWirelessUuid = only.uuid;
            res.primaryWirelessStoredEu = only.storedEu;
        } else if (!res.wirelessOwners.isEmpty()) {
            res.primaryWirelessOwner = "all_online";
            res.primaryWirelessUuid = "";
            res.primaryWirelessStoredEu = totalEu.toString();
        }
    }

    private void resolvePlayerUuid(MinecraftServer server, List<EntityPlayerMP> online,
        String nameOrUuid, Map<UUID, String> out) {
        if (!notBlank(nameOrUuid)) return;
        if (online != null) {
            for (int i = 0; i < online.size(); i++) {
                EntityPlayerMP p = online.get(i);
                if (p != null && nameOrUuid.equalsIgnoreCase(p.getCommandSenderName()) && p.getUniqueID() != null) {
                    out.put(p.getUniqueID(), p.getCommandSenderName());
                    return;
                }
            }
        }
        try {
            if (server.func_152358_ax() != null) {
                GameProfile gp = server.func_152358_ax().func_152655_a(nameOrUuid);
                if (gp != null && gp.getId() != null) {
                    out.put(gp.getId(), gp.getName() != null ? gp.getName() : nameOrUuid);
                    return;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            UUID direct = UUID.fromString(nameOrUuid);
            out.put(direct, nameOrUuid);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
    }

    private BigInteger queryUserWirelessEu(UUID uuid) {
        if (uuid == null || probe.mWirelessGetUserEU == null) {
            return BigInteger.ZERO;
        }
        try {
            Object val = probe.mWirelessGetUserEU.invoke(null, uuid);
            if (val instanceof BigInteger) {
                return (BigInteger) val;
            }
            if (val instanceof Number) {
                return BigInteger.valueOf(((Number) val).longValue());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) log.debug("[ext.gt] queryUserWirelessEu failed for {}: {}", uuid, t.getMessage());
        }
        return BigInteger.ZERO;
    }

    private long readLongDataAvg(Object longData) {
        if (longData == null) return 0L;
        try {
            if (probe.mLongDataSize != null) {
                Object szObj = probe.mLongDataSize.invoke(longData);
                if (szObj instanceof Number && ((Number) szObj).intValue() <= 0) {
                    return 0L;
                }
            }
            if (probe.mLongDataAvgLong != null) {
                Object v = probe.mLongDataAvgLong.invoke(longData);
                if (v instanceof Number) return ((Number) v).longValue();
            }
            if (probe.mLongDataAvg != null) {
                Object v = probe.mLongDataAvg.invoke(longData);
                if (v instanceof Number) {
                    double d = ((Number) v).doubleValue();
                    if (!Double.isNaN(d) && !Double.isInfinite(d)) {
                        return Math.round(d);
                    }
                }
            }
            if (probe.mLongDataSum != null && probe.mLongDataSize != null) {
                Object sumObj = probe.mLongDataSum.invoke(longData);
                Object szObj = probe.mLongDataSize.invoke(longData);
                if (sumObj instanceof Number && szObj instanceof Number) {
                    int sz = ((Number) szObj).intValue();
                    if (sz > 0) return ((Number) sumObj).longValue() / sz;
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            if (log != null) log.debug("[ext.gt] readLongDataAvg failed: {}", t.getMessage());
        }
        return 0L;
    }

    private void collectItemStacks(Object raw, List<GtStackSummary> out) {
        if (raw == null || out == null) return;
        Map<String, Long> totals = new LinkedHashMap<String, Long>();
        if (raw instanceof ItemStack[]) {
            ItemStack[] arr = (ItemStack[]) raw;
            for (int i = 0; i < arr.length; i++) {
                accumulateItem(arr[i], totals);
            }
        } else if (raw instanceof Collection) {
            for (Object o : (Collection<?>) raw) {
                if (o instanceof ItemStack) {
                    accumulateItem((ItemStack) o, totals);
                }
            }
        }
        int added = 0;
        for (Map.Entry<String, Long> e : totals.entrySet()) {
            if (added >= MAX_IO_STACKS) break;
            out.add(new GtStackSummary(e.getKey(), e.getValue().longValue(), false));
            added++;
        }
    }

    private void accumulateItem(ItemStack st, Map<String, Long> totals) {
        if (st == null || st.getItem() == null || st.stackSize <= 0) return;
        String name = resolveItemStackName(st);
        if (!notBlank(name)) return;
        Long prev = totals.get(name);
        totals.put(name, Long.valueOf((prev != null ? prev.longValue() : 0L) + st.stackSize));
    }

    private String resolveItemStackName(ItemStack st) {
        try {
            Item it = st.getItem();
            if (assets != null && it != null) {
                String rn = GameData.getItemRegistry().getNameForObject(it);
                if (notBlank(rn)) {
                    int meta = st.getItemDamage();
                    String key = "item:" + rn + "@" + meta;
                    String localized = assets.getLocalizedName(key);
                    if (notBlank(localized)) {
                        return FallbackGtWorldBridge.stripColor(localized);
                    }
                    assets.requestLocalizedName(key, "item", rn, meta);
                }
            }
            String dn = st.getDisplayName();
            if (notBlank(dn)) return FallbackGtWorldBridge.stripColor(dn);
            return FallbackGtWorldBridge.stripColor(st.getUnlocalizedName());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "";
        }
    }

    private void collectFluidStacks(Object raw, List<GtStackSummary> out) {
        if (raw == null || out == null) return;
        Map<String, Long> totals = new LinkedHashMap<String, Long>();
        if (raw instanceof FluidStack[]) {
            FluidStack[] arr = (FluidStack[]) raw;
            for (int i = 0; i < arr.length; i++) {
                accumulateFluid(arr[i], totals);
            }
        } else if (raw instanceof Collection) {
            for (Object o : (Collection<?>) raw) {
                if (o instanceof FluidStack) {
                    accumulateFluid((FluidStack) o, totals);
                }
            }
        }
        int added = 0;
        for (Map.Entry<String, Long> e : totals.entrySet()) {
            if (added >= MAX_IO_STACKS) break;
            out.add(new GtStackSummary(e.getKey(), e.getValue().longValue(), true));
            added++;
        }
    }

    private void accumulateFluid(FluidStack fs, Map<String, Long> totals) {
        if (fs == null || fs.getFluid() == null || fs.amount <= 0) return;
        String name;
        try {
            name = fs.getLocalizedName();
            if (!notBlank(name)) {
                name = fs.getFluid().getLocalizedName(fs);
            }
            if (!notBlank(name)) {
                name = fs.getFluid().getName();
            }
            name = FallbackGtWorldBridge.stripColor(name);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            name = "";
        }
        if (!notBlank(name)) return;
        Long prev = totals.get(name);
        totals.put(name, Long.valueOf((prev != null ? prev.longValue() : 0L) + fs.amount));
    }

    private String[] resolveDisplayAndEnName(int metaTileId, Object mte) {
        String localName = invokeStr(probe.mGetLocalName, mte);
        String metaName = invokeStr(probe.mGetMetaName, mte);
        String enName = notBlank(localName)
            ? FallbackGtWorldBridge.stripColor(localName)
            : (notBlank(metaName) ? FallbackGtWorldBridge.stripColor(metaName) : ("GT #" + metaTileId));
        String displayName = enName;

        StackDescriptor sd = resolveStackDescriptor(metaTileId, mte);
        if (sd != null && assets != null) {
            String localized = assets.getLocalizedName(sd.iconKey);
            if (notBlank(localized)) {
                displayName = FallbackGtWorldBridge.stripColor(localized);
            } else {
                assets.requestLocalizedName(sd.iconKey, "item", sd.regName, sd.meta);
            }
        }
        return new String[] { displayName, enName };
    }

    private StackDescriptor resolveStackDescriptor(int metaTileId, Object mte) {
        if (metaTileId < 0) return null;
        Integer keyId = Integer.valueOf(metaTileId);
        StackDescriptor cached = stackDescCache.get(keyId);
        if (cached != null) return cached;

        String regName = "gregtech:gt.blockmachines";
        int meta = metaTileId;
        if (probe.mGetStackForm != null) {
            try {
                Object res = probe.mGetStackForm.invoke(mte, Long.valueOf(1L));
                if (res instanceof ItemStack) {
                    ItemStack st = (ItemStack) res;
                    Item it = st.getItem();
                    if (it != null) {
                        String rn = GameData.getItemRegistry().getNameForObject(it);
                        if (notBlank(rn)) {
                            regName = rn;
                            meta = st.getItemDamage();
                        }
                    }
                }
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                if (log != null) log.debug("[ext.gt] mGetStackForm failed for metaTileId={}: {}", keyId, t.getMessage());
            }
        }
        String iconKey = "item:" + regName + "@" + meta;
        if (assets != null) {
            assets.registerIconDescriptor(iconKey, "item", regName, meta);
            assets.requestLocalizedName(iconKey, "item", regName, meta);
        }
        StackDescriptor desc = new StackDescriptor(iconKey, regName, meta);
        stackDescCache.putIfAbsent(keyId, desc);
        return desc;
    }

    static double computeFillPct(BigInteger stored, BigInteger capacity) {
        if (stored == null || capacity == null || capacity.signum() <= 0 || stored.signum() <= 0) {
            return 0.0D;
        }
        if (stored.compareTo(capacity) >= 0) {
            return 100.0D;
        }
        BigDecimal pct = new BigDecimal(stored)
            .multiply(BigDecimal.valueOf(100L))
            .divide(new BigDecimal(capacity), 2, RoundingMode.HALF_UP);
        return Math.max(0.0D, Math.min(100.0D, pct.doubleValue()));
    }

    private static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static WorldServer getLoadedWorld(int dim) {
        try {
            return DimensionManager.getWorld(dim);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static Object invokeObj(Method m, Object target) {
        if (m == null || target == null) return null;
        try {
            return m.invoke(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static BigInteger readBigInt(Method m, Object target) {
        Object o = invokeObj(m, target);
        if (o instanceof BigInteger) return (BigInteger) o;
        if (o instanceof Number) return BigInteger.valueOf(((Number) o).longValue());
        return null;
    }

    private static String invokeStr(Method m, Object target) {
        Object o = invokeObj(m, target);
        return o instanceof String ? (String) o : null;
    }

    private static int invokeInt(Method m, Object target, int def) {
        Object o = invokeObj(m, target);
        return o instanceof Number ? ((Number) o).intValue() : def;
    }

    private static long invokeLong(Method m, Object target, long def) {
        Object o = invokeObj(m, target);
        return o instanceof Number ? ((Number) o).longValue() : def;
    }

    private static boolean invokeBool(Method m, Object target, boolean def) {
        Object o = invokeObj(m, target);
        return o instanceof Boolean ? ((Boolean) o).booleanValue() : def;
    }

    private static Object readObjField(Field f, Object target) {
        if (f == null || target == null) return null;
        try {
            return f.get(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static boolean readBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) return def;
        try {
            return f.getBoolean(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static int readIntField(Field f, Object target, int def) {
        if (f == null || target == null) return def;
        try {
            return f.getInt(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static long readLongField(Field f, Object target, long def) {
        if (f == null || target == null) return def;
        try {
            return f.getLong(target);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return def;
        }
    }

    private static boolean containsIgnoreCase(Collection<String> values, String target) {
        for (String v : values) {
            if (v != null && v.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s != null ? s : "";
    }
}
