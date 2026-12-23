package com.general000.griddeck.ext.gtsr.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.ext.gtsr.model.GtsrModels;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure-reflection bridge for GT Steam Reborn ({@code gtsr}, verified against {@code gtsr-v1.21.1.jar}).
 * <p>
 * Guarantees:
 * <ul>
 *   <li>Zero compile-time {@code com.miaokatze.*}, {@code gregtech.*}, or {@code appeng.*} imports.</li>
 *   <li>Zero implicit chunk loading: scans {@code WorldServer.loadedTileEntityList} and always checks
 *       {@code world.blockExists(x, y, z)} before positional {@code getTileEntity(x, y, z)}.</li>
 *   <li>Safe write subset only: teleport, recycle, and upgrade are intentionally unexposed.</li>
 *   <li>Graceful empty fallback when GTSR or Minecraft runtime is absent (e.g. unit tests / vanilla GTNH).</li>
 * </ul>
 */
public final class GtsrReflectBridge implements GtsrWorldBridge {

    public static final int MAX_SCAN_TES = 20000;
    public static final int MAX_CONTROLLERS_PER_KIND = 128;
    public static final int MAX_NODES_PER_HUB = 256;

    private static final String CLS_IGT_TE = "gregtech.api.interfaces.tileentity.IGregTechTileEntity";
    private static final String CLS_IMTE = "gregtech.api.interfaces.metatileentity.IMetaTileEntity";
    private static final String CLS_BASE_MTE = "gregtech.api.metatileentity.BaseMetaTileEntity";

    private static final String CLS_HUB_BASE = "com.miaokatze.gtsr.common.machine.base.MTEHubArrayBase";
    private static final String CLS_STEAM_HUB = "com.miaokatze.gtsr.common.machine.MTESteamHubArray";
    private static final String CLS_WATER_HUB = "com.miaokatze.gtsr.common.machine.MTEWaterHubArray";
    private static final String CLS_DRILL_HUB = "com.miaokatze.gtsr.common.machine.MTESingularityDrillingHub";
    private static final String CLS_CLUSTER = "com.miaokatze.gtsr.common.machine.cluster.MTESteamMineralLogisticsCluster";
    private static final String CLS_TCDS = "com.miaokatze.gtsr.common.machine.tcds.MTEThermoChemicalDenseSteamGenerator";
    private static final String CLS_CLUSTER_TERM = "com.miaokatze.gtsr.common.terminal.ClusterTerminalData";
    private static final String CLS_BOOSTER_STATE = "com.miaokatze.gtsr.common.machine.cluster.BoosterState";
    private static final String CLS_CHAIN_LINK = "com.miaokatze.gtsr.common.machine.cluster.ChainLink";

    private final Logger log;
    private final String detectedVersion;
    private final boolean modLoaded;
    private final boolean available;
    private final int resolvedControllers;

    // GT5U tile/MTE handles
    private final Class<?> clsIGregTechTE;
    private final Method mGetMetaTileEntity;
    private final Method mIsActive;
    private final Method mGetLocalName;
    private final Method mGetMetaName;

    // GTSR controller classes
    private final Class<?> clsHubBase;
    private final Class<?> clsSteamHub;
    private final Class<?> clsWaterHub;
    private final Class<?> clsDrillHub;
    private final Class<?> clsCluster;
    private final Class<?> clsTcds;

    // MTEHubArrayBase handles
    private final Method mHubGetStoredFluidAmount;
    private final Method mHubGetTotalCapacity;
    private final Method mHubDisplayFluidName;
    private final Method mHubStoredFluidName;
    private final Method mHubIsFormed;
    private final Method mHubGetCacheNodeListTag;
    private final Method mHubRenameNode;
    private final Method mHubSetMode;
    private final Method mHubSetRate;
    private final Method mHubSetCapacity;
    private final Method mHubSetAuto;
    private final Field fHubMemoryFluidName;
    private final Field fHubClientFluidName;

    // MTESingularityDrillingHub handles
    private final Method mDrillGetNodeListTag;
    private final Method mDrillIsMachineRunning;
    private final Method mDrillSetNodeActive;
    private final Method mDrillRenameNode;
    private final Field fDrillSteamCost;
    private final Field fDrillSteamInsufficient;
    private final Field fDrillSuperheated;
    private final Field fDrillActivelyRunning;

    // MTESteamMineralLogisticsCluster handles
    private final Method mClusterIsFormed;
    private final Method mClusterIsEnabled;
    private final Method mClusterGetHeatPercent;
    private final Method mClusterGetSteamLps;
    private final Method mClusterGetLubricantLps;
    private final Method mClusterGetSupplyFlags;
    private final Method mClusterGetLastThroughput;
    private final Method mClusterGetThroughput;
    private final Method mClusterGetExtensionCount;
    private final Method mClusterGetTopology;
    private final Method mClusterFirstFailingLink;
    private final Method mClusterBoosterSnapshot;
    private final Method mBoosterGetActiveCount;
    private final Method mBoosterGetFailedCount;
    private final Method mBoosterAggregate;
    private final String[] chainLinkNames;

    // MTEThermoChemicalDenseSteamGenerator (TCDS) handles
    private final Field fTcdsHeat;
    private final Field fTcdsOutputTier;
    private final Field fTcdsFlow;
    private final Field fTcdsSteamBuffer;
    private final Field fTcdsOutputEquiv;
    private final Field fTcdsSuperheated;
    private final Method mTcdsGetFlow;
    private final Method mTcdsSetFlow;
    private final Method mTcdsHeatCapDisplay;
    private final Method mTcdsMaxHeatForTier;
    private final Method mTcdsFlowEfficiency;

    private GtsrReflectBridge(Logger log) {
        this.log = log;
        String ver = detectGtsrModVersion();
        this.detectedVersion = ver;
        this.modLoaded = !"not_loaded".equals(ver);

        this.clsIGregTechTE = loadClass(CLS_IGT_TE);
        Class<?> clsImte = loadClass(CLS_IMTE);
        Class<?> clsBaseMte = loadClass(CLS_BASE_MTE);
        this.mGetMetaTileEntity = findMethod(this.clsIGregTechTE, clsBaseMte, "getMetaTileEntity");
        this.mIsActive = findMethod(this.clsIGregTechTE, clsBaseMte, "isActive");
        this.mGetLocalName = findMethod(clsImte, null, "getLocalName");
        this.mGetMetaName = findMethod(clsImte, null, "getMetaName");

        this.clsHubBase = loadClass(CLS_HUB_BASE);
        this.clsSteamHub = loadClass(CLS_STEAM_HUB);
        this.clsWaterHub = loadClass(CLS_WATER_HUB);
        this.clsDrillHub = loadClass(CLS_DRILL_HUB);
        this.clsCluster = loadClass(CLS_CLUSTER);
        this.clsTcds = loadClass(CLS_TCDS);

        int count = 0;
        if (this.clsSteamHub != null) count++;
        if (this.clsWaterHub != null) count++;
        if (this.clsDrillHub != null) count++;
        if (this.clsCluster != null) count++;
        if (this.clsTcds != null) count++;
        this.resolvedControllers = count;

        // MTEHubArrayBase handles
        this.mHubGetStoredFluidAmount = findMethod(this.clsHubBase, this.clsSteamHub, "getStoredFluidAmount");
        this.mHubGetTotalCapacity = findMethod(this.clsHubBase, this.clsSteamHub, "getTotalCapacity");
        this.mHubDisplayFluidName = findMethod(this.clsHubBase, null, "displayFluidNameForSync");
        this.mHubStoredFluidName = findMethod(this.clsHubBase, null, "storedFluidNameForSync");
        this.mHubIsFormed = findMethod(this.clsHubBase, null, "isFormed");
        this.mHubGetCacheNodeListTag = findMethod(this.clsHubBase, null, "getCacheNodeListTag");
        this.mHubRenameNode = findMethod(
            this.clsHubBase, null, "renameCacheNodeFromGui", int.class, int.class, int.class, int.class, String.class);
        this.mHubSetMode = findMethod(
            this.clsHubBase, null, "setCacheNodeModeFromGui", int.class, int.class, int.class, int.class, boolean.class);
        this.mHubSetRate = findMethod(
            this.clsHubBase, null, "setCacheNodeRateFromGui", int.class, int.class, int.class, int.class, long.class);
        this.mHubSetCapacity = findMethod(
            this.clsHubBase, null, "setCacheNodeCapacityFromGui", int.class, int.class, int.class, int.class, long.class);
        this.mHubSetAuto = findMethod(
            this.clsHubBase, null, "setCacheNodeAutoFromGui", int.class, int.class, int.class, int.class, boolean.class);
        this.fHubMemoryFluidName = findField(this.clsHubBase, "mMemoryFluidName");
        this.fHubClientFluidName = findField(this.clsHubBase, "mClientFluidName");

        // MTESingularityDrillingHub handles
        this.mDrillGetNodeListTag = findMethod(this.clsDrillHub, null, "getNodeListTag");
        this.mDrillIsMachineRunning = findMethod(this.clsDrillHub, null, "isMachineRunning");
        this.mDrillSetNodeActive = findMethod(
            this.clsDrillHub, null, "setNodeActiveFromGui", int.class, int.class, int.class, int.class, boolean.class);
        this.mDrillRenameNode = findMethod(
            this.clsDrillHub, null, "renameNodeFromGui", int.class, int.class, int.class, int.class, String.class);
        this.fDrillSteamCost = findField(this.clsDrillHub, "mSteamCost");
        this.fDrillSteamInsufficient = findField(this.clsDrillHub, "mSteamInsufficient");
        this.fDrillSuperheated = findField(this.clsDrillHub, "mIsSuperheated");
        this.fDrillActivelyRunning = findField(this.clsDrillHub, "mIsActivelyRunning");

        // MTESteamMineralLogisticsCluster handles
        this.mClusterIsFormed = findMethod(this.clsCluster, null, "isClusterStructureFormed");
        this.mClusterIsEnabled = findMethod(this.clsCluster, null, "isMachineEnabled");
        this.mClusterGetHeatPercent = findMethod(this.clsCluster, null, "getHeatPercent");
        this.mClusterGetSteamLps = findMethod(this.clsCluster, null, "getSteamLps");
        this.mClusterGetLubricantLps = findMethod(this.clsCluster, null, "getLubricantLps");
        this.mClusterGetSupplyFlags = findMethod(this.clsCluster, null, "getSupplyFlags");
        this.mClusterGetLastThroughput = findMethod(this.clsCluster, null, "getLastThroughputOrePerSec");
        this.mClusterGetThroughput = findMethod(this.clsCluster, null, "getThroughputPerSec");
        this.mClusterGetExtensionCount = findMethod(this.clsCluster, null, "getExtensionCount");
        this.mClusterGetTopology = findMethod(this.clsCluster, null, "getTopology");

        Class<?> clsClusterTerm = loadClass(CLS_CLUSTER_TERM);
        Class<?> clsBoosterState = loadClass(CLS_BOOSTER_STATE);
        Class<?> clsChainLink = loadClass(CLS_CHAIN_LINK);
        this.mClusterFirstFailingLink = (clsClusterTerm != null && this.clsCluster != null)
            ? findMethod(clsClusterTerm, null, "firstFailingLink", this.clsCluster) : null;
        this.mClusterBoosterSnapshot = (clsClusterTerm != null && this.clsCluster != null)
            ? findMethod(clsClusterTerm, null, "boosterSnapshot", this.clsCluster) : null;
        this.mBoosterGetActiveCount = findMethod(clsBoosterState, null, "getActiveCount");
        this.mBoosterGetFailedCount = findMethod(clsBoosterState, null, "getFailedCount");
        this.mBoosterAggregate = findMethod(clsBoosterState, null, "aggregate", List.class);
        this.chainLinkNames = resolveEnumNames(clsChainLink);

        // TCDS handles
        this.fTcdsHeat = findField(this.clsTcds, "mHeat");
        this.fTcdsOutputTier = findField(this.clsTcds, "mOutputTier");
        this.fTcdsFlow = findField(this.clsTcds, "mFlow");
        this.fTcdsSteamBuffer = findField(this.clsTcds, "mSteamEquivalentBuffer");
        this.fTcdsOutputEquiv = findField(this.clsTcds, "mCurrentOutputEquivalent");
        this.fTcdsSuperheated = findField(this.clsTcds, "mSuperheatedTier");
        this.mTcdsGetFlow = findMethod(this.clsTcds, null, "getFlow");
        this.mTcdsSetFlow = findMethod(this.clsTcds, null, "setFlow", int.class);
        this.mTcdsHeatCapDisplay = findMethod(this.clsTcds, null, "heatCapDisplay");
        this.mTcdsMaxHeatForTier = findMethod(this.clsTcds, null, "maxHeatForTier", int.class);
        this.mTcdsFlowEfficiency = findMethod(this.clsTcds, null, "flowEfficiency", int.class);

        this.available = (this.clsIGregTechTE != null && this.mGetMetaTileEntity != null && this.resolvedControllers > 0);
        if (log != null) {
            log.info("[ext.gtsr] GTSR reflection probe: available={}, version={}, controllers={}/5",
                Boolean.valueOf(this.available), this.detectedVersion, Integer.valueOf(this.resolvedControllers));
        }
    }

    public static GtsrWorldBridge create(Logger log) {
        return new GtsrReflectBridge(log);
    }

    @Override
    public boolean isGtsrAvailable() {
        return available;
    }

    @Override
    public String getHealthStatus() {
        if (available && resolvedControllers == 5) {
            return "ACTIVE";
        }
        if (available) {
            return "FALLBACK";
        }
        return modLoaded ? "FAILED" : "SKIPPED";
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        if (available && resolvedControllers == 5) {
            return "All 5 GTSR controllers resolved (SteamHub, WaterHub, DrillingHub, LogisticsCluster, TCDS)";
        }
        if (available) {
            return "Partial GTSR reflection (" + resolvedControllers + "/5 controllers resolved)";
        }
        if (modLoaded) {
            return "GTSR mod detected (" + detectedVersion + ") but target controller classes failed to resolve";
        }
        return "GTSR mod not loaded; returning clean empty fallback";
    }

    @Override
    public GtsrModels.GtsrOverviewSnapshot scanAll() {
        GtsrModels.GtsrOverviewSnapshot snap = new GtsrModels.GtsrOverviewSnapshot();
        snap.gtsrAvailable = available;
        snap.detectedVersion = detectedVersion;

        if (!available) {
            return snap;
        }
        MinecraftServer server = getServerSafe();
        if (server == null || server.worldServers == null) {
            return snap;
        }

        int scanned = 0;
        WorldServer[] worlds = server.worldServers;
        outer:
        for (int wi = 0; wi < worlds.length; wi++) {
            WorldServer ws = worlds[wi];
            if (ws == null || ws.loadedTileEntityList == null) {
                continue;
            }
            int dim = ws.provider != null ? ws.provider.dimensionId : 0;
            List<Object> snapshot = new ArrayList<Object>(ws.loadedTileEntityList);
            for (int i = 0; i < snapshot.size(); i++) {
                if (scanned >= MAX_SCAN_TES) {
                    snap.truncated = true;
                    break outer;
                }
                scanned++;
                Object obj = snapshot.get(i);
                if (!(obj instanceof TileEntity)) {
                    continue;
                }
                TileEntity te = (TileEntity) obj;
                if (te.isInvalid() || !clsIGregTechTE.isInstance(te)) {
                    continue;
                }
                Object mte = invokeObj(mGetMetaTileEntity, te);
                if (mte == null) {
                    continue;
                }

                if (isHubArray(mte)) {
                    if (snap.hubs.size() < MAX_CONTROLLERS_PER_KIND) {
                        GtsrModels.HubArrayEntry entry = readHubArray(dim, te, mte);
                        if (entry != null) {
                            snap.hubs.add(entry);
                        }
                    } else {
                        snap.truncated = true;
                    }
                } else if (clsDrillHub != null && clsDrillHub.isInstance(mte)) {
                    if (snap.drills.size() < MAX_CONTROLLERS_PER_KIND) {
                        GtsrModels.DrillingHubEntry entry = readDrillingHub(dim, te, mte);
                        if (entry != null) {
                            snap.drills.add(entry);
                        }
                    } else {
                        snap.truncated = true;
                    }
                } else if (clsCluster != null && clsCluster.isInstance(mte)) {
                    if (snap.clusters.size() < MAX_CONTROLLERS_PER_KIND) {
                        GtsrModels.LogisticsClusterEntry entry = readLogisticsCluster(dim, te, mte);
                        if (entry != null) {
                            snap.clusters.add(entry);
                        }
                    } else {
                        snap.truncated = true;
                    }
                } else if (clsTcds != null && clsTcds.isInstance(mte)) {
                    if (snap.tcds.size() < MAX_CONTROLLERS_PER_KIND) {
                        GtsrModels.TcdsEntry entry = readTcds(dim, te, mte);
                        if (entry != null) {
                            snap.tcds.add(entry);
                        }
                    } else {
                        snap.truncated = true;
                    }
                }
            }
        }
        snap.scannedTileEntities = scanned;
        return snap;
    }

    @Override
    public GtsrModels.GtsrActionResult performHubAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, String name, Boolean outputMode, Long rate, Long capacity, Boolean auto) {
        if (!available) {
            return GtsrModels.GtsrActionResult.error("gtsr_unavailable", "GTSR 模组未加载或反射不可用");
        }
        ResolvedTarget target = resolveTarget(hubDim, hubX, hubY, hubZ);
        if (target.error != null) {
            return target.error;
        }
        if (!isHubArray(target.mte)) {
            return GtsrModels.GtsrActionResult.error("wrong_controller", "目标坐标不是蒸汽/蓄水枢纽阵列控制器");
        }

        // GTSR MTEHubArrayBase.*FromGui methods take (int x, int y, int z, int dim, ...)
        try {
            if ("rename".equals(op)) {
                if (mHubRenameNode == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "renameCacheNodeFromGui 不可用");
                }
                mHubRenameNode.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), name);
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("节点名称已更新", "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " name=" + name);
            }
            if ("set_mode".equals(op)) {
                if (mHubSetMode == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "setCacheNodeModeFromGui 不可用");
                }
                boolean out = outputMode != null && outputMode.booleanValue();
                mHubSetMode.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), Boolean.valueOf(out));
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("节点模式已切换",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " mode=" + (out ? "output" : "input"));
            }
            if ("set_rate".equals(op)) {
                if (mHubSetRate == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "setCacheNodeRateFromGui 不可用");
                }
                long r = rate != null ? Math.max(0L, rate.longValue()) : 0L;
                mHubSetRate.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), Long.valueOf(r));
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("节点传输速率已更新",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " rate=" + r);
            }
            if ("set_capacity".equals(op)) {
                if (mHubSetCapacity == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "setCacheNodeCapacityFromGui 不可用");
                }
                long cap = capacity != null ? Math.max(0L, capacity.longValue()) : 0L;
                mHubSetCapacity.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), Long.valueOf(cap));
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("节点容量上限已更新",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " capacity=" + cap);
            }
            if ("set_auto".equals(op)) {
                if (mHubSetAuto == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "setCacheNodeAutoFromGui 不可用");
                }
                boolean en = auto != null && auto.booleanValue();
                mHubSetAuto.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), Boolean.valueOf(en));
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("节点自动输出已切换",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " auto=" + en);
            }
            return GtsrModels.GtsrActionResult.error("invalid_op", "不支持的枢纽操作: " + op);
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[ext.gtsr] hub.action failed op={} hub={}: {}", op, coordKey(hubDim, hubX, hubY, hubZ), t.toString());
            }
            return GtsrModels.GtsrActionResult.error("reflect_error", "执行枢纽操作失败: " + rootMessage(t));
        }
    }

    @Override
    public GtsrModels.GtsrActionResult performDrillAction(int hubDim, int hubX, int hubY, int hubZ,
        int nodeDim, int nodeX, int nodeY, int nodeZ,
        String op, Boolean active, String name) {
        if (!available) {
            return GtsrModels.GtsrActionResult.error("gtsr_unavailable", "GTSR 模组未加载或反射不可用");
        }
        ResolvedTarget target = resolveTarget(hubDim, hubX, hubY, hubZ);
        if (target.error != null) {
            return target.error;
        }
        if (clsDrillHub == null || !clsDrillHub.isInstance(target.mte)) {
            return GtsrModels.GtsrActionResult.error("wrong_controller", "目标坐标不是奇点钻井枢纽控制器");
        }

        // GTSR MTESingularityDrillingHub.*FromGui methods take (int x, int y, int z, int dim, ...)
        try {
            if ("toggle".equals(op)) {
                if (mDrillSetNodeActive == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "setNodeActiveFromGui 不可用");
                }
                boolean en = active != null && active.booleanValue();
                mDrillSetNodeActive.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), Boolean.valueOf(en));
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok(en ? "钻井节点已启动" : "钻井节点已暂停",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " active=" + en);
            }
            if ("rename".equals(op)) {
                if (mDrillRenameNode == null) {
                    return GtsrModels.GtsrActionResult.error("unsupported", "renameNodeFromGui 不可用");
                }
                mDrillRenameNode.invoke(target.mte, Integer.valueOf(nodeX), Integer.valueOf(nodeY),
                    Integer.valueOf(nodeZ), Integer.valueOf(nodeDim), name);
                target.te.markDirty();
                return GtsrModels.GtsrActionResult.ok("钻井节点已重命名",
                    "node=" + coordKey(nodeDim, nodeX, nodeY, nodeZ) + " name=" + name);
            }
            return GtsrModels.GtsrActionResult.error("invalid_op", "不支持的钻井操作: " + op);
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[ext.gtsr] drill.action failed op={} hub={}: {}", op, coordKey(hubDim, hubX, hubY, hubZ), t.toString());
            }
            return GtsrModels.GtsrActionResult.error("reflect_error", "执行钻井枢纽操作失败: " + rootMessage(t));
        }
    }

    @Override
    public GtsrModels.GtsrActionResult setTcdsFlow(int dim, int x, int y, int z, int flow) {
        if (!available) {
            return GtsrModels.GtsrActionResult.error("gtsr_unavailable", "GTSR 模组未加载或反射不可用");
        }
        ResolvedTarget target = resolveTarget(dim, x, y, z);
        if (target.error != null) {
            return target.error;
        }
        if (clsTcds == null || !clsTcds.isInstance(target.mte)) {
            return GtsrModels.GtsrActionResult.error("wrong_controller", "目标坐标不是 TCDS 致密蒸汽发生器控制器");
        }
        if (mTcdsSetFlow == null) {
            return GtsrModels.GtsrActionResult.error("unsupported", "TCDS setFlow(int) 不可用");
        }
        try {
            mTcdsSetFlow.invoke(target.mte, Integer.valueOf(flow));
            target.te.markDirty();
            int actualFlow = invokeInt(mTcdsGetFlow, target.mte, flow);
            return GtsrModels.GtsrActionResult.ok("TCDS 流量已设置为 " + actualFlow, "flow=" + actualFlow);
        } catch (Throwable t) {
            if (log != null) {
                log.warn("[ext.gtsr] tcds.flow failed coord={} flow={}: {}", coordKey(dim, x, y, z), Integer.valueOf(flow), t.toString());
            }
            return GtsrModels.GtsrActionResult.error("reflect_error", "设置 TCDS 流量失败: " + rootMessage(t));
        }
    }

    // ---- Readers ----

    private GtsrModels.HubArrayEntry readHubArray(int dim, TileEntity te, Object mte) {
        try {
            GtsrModels.HubArrayEntry e = new GtsrModels.HubArrayEntry();
            boolean isWater = (clsWaterHub != null && clsWaterHub.isInstance(mte))
                || mte.getClass().getSimpleName().toLowerCase(Locale.ROOT).contains("water");
            e.kind = isWater ? "water" : "steam";
            e.name = resolveMteName(mte, isWater ? "Water Hub Array" : "Steam Hub Array");
            e.dim = dim;
            e.x = te.xCoord;
            e.y = te.yCoord;
            e.z = te.zCoord;
            e.stored = invokeLong(mHubGetStoredFluidAmount, mte, 0L);
            e.capacity = invokeLong(mHubGetTotalCapacity, mte, 0L);
            e.fluidName = resolveHubFluidName(mte, isWater ? "water" : "steam");
            e.active = invokeBool(mIsActive, te, false);
            e.formed = invokeBool(mHubIsFormed, mte, true);

            Object listObj = invokeObj(mHubGetCacheNodeListTag, mte);
            if (listObj instanceof NBTTagList) {
                NBTTagList list = (NBTTagList) listObj;
                int n = Math.min(list.tagCount(), MAX_NODES_PER_HUB);
                for (int i = 0; i < n; i++) {
                    NBTTagCompound tag = list.getCompoundTagAt(i);
                    if (tag == null) {
                        continue;
                    }
                    GtsrModels.HubNodeEntry node = new GtsrModels.HubNodeEntry();
                    node.idx = i;
                    node.x = tag.getInteger("x");
                    node.y = tag.getInteger("y");
                    node.z = tag.getInteger("z");
                    node.dim = tag.getInteger("dim");
                    node.type = safeStr(tag.getString("type"));
                    String customName = safeStr(tag.getString("name"));
                    node.name = customName.isEmpty() ? node.type : customName;
                    node.fluid = safeStr(tag.getString("fluid"));
                    node.stored = tag.getLong("stored");
                    node.capacity = tag.getLong("cap");
                    node.maxCap = tag.getLong("maxCap");
                    node.capPct = tag.getInteger("capPct");
                    node.ratePct = tag.getInteger("rate");
                    long actualRate = tag.getLong("actualRate");
                    node.rate = actualRate > 0L ? actualRate : (long) node.ratePct;
                    node.maxRate = tag.getLong("maxRate");
                    node.out = tag.getBoolean("out");
                    node.mode = node.out ? "output" : "input";
                    node.auto = tag.getBoolean("auto");
                    node.modeLocked = tag.getBoolean("modeLocked");
                    e.boundNodes.add(node);
                }
            }
            return e;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.gtsr] readHubArray skipped at {}: {}", coordKey(dim, te.xCoord, te.yCoord, te.zCoord), t.toString());
            }
            return null;
        }
    }

    private GtsrModels.DrillingHubEntry readDrillingHub(int dim, TileEntity te, Object mte) {
        try {
            GtsrModels.DrillingHubEntry e = new GtsrModels.DrillingHubEntry();
            e.name = resolveMteName(mte, "Singularity Drilling Hub");
            e.dim = dim;
            e.x = te.xCoord;
            e.y = te.yCoord;
            e.z = te.zCoord;
            e.steamCost = getIntField(fDrillSteamCost, mte, 0);
            e.steamInsufficient = getBoolField(fDrillSteamInsufficient, mte, false);
            e.superheated = getBoolField(fDrillSuperheated, mte, false);
            boolean running = invokeBool(mDrillIsMachineRunning, mte, false);
            if (!running) {
                running = getBoolField(fDrillActivelyRunning, mte, false) || invokeBool(mIsActive, te, false);
            }
            e.active = running;

            Object listObj = invokeObj(mDrillGetNodeListTag, mte);
            if (listObj instanceof NBTTagList) {
                NBTTagList list = (NBTTagList) listObj;
                int n = Math.min(list.tagCount(), MAX_NODES_PER_HUB);
                for (int i = 0; i < n; i++) {
                    NBTTagCompound tag = list.getCompoundTagAt(i);
                    if (tag == null) {
                        continue;
                    }
                    GtsrModels.DrillNodeEntry node = new GtsrModels.DrillNodeEntry();
                    node.idx = i;
                    node.x = tag.getInteger("x");
                    node.y = tag.getInteger("y");
                    node.z = tag.getInteger("z");
                    node.dim = tag.getInteger("dim");
                    node.isMiner = tag.getBoolean("isMiner");
                    node.tier = tag.getInteger("tier");
                    node.working = tag.getBoolean("working");
                    node.active = tag.getBoolean("allowed");
                    String customName = safeStr(tag.getString("name"));
                    node.name = customName.isEmpty()
                        ? ((node.isMiner ? "Miner" : "Drill") + " #" + (i + 1))
                        : customName;
                    e.boundNodes.add(node);
                }
            }
            return e;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.gtsr] readDrillingHub skipped at {}: {}", coordKey(dim, te.xCoord, te.yCoord, te.zCoord), t.toString());
            }
            return null;
        }
    }

    private GtsrModels.LogisticsClusterEntry readLogisticsCluster(int dim, TileEntity te, Object mte) {
        try {
            GtsrModels.LogisticsClusterEntry e = new GtsrModels.LogisticsClusterEntry();
            e.name = resolveMteName(mte, "Steam Mineral Logistics Cluster");
            e.dim = dim;
            e.x = te.xCoord;
            e.y = te.yCoord;
            e.z = te.zCoord;
            e.formed = invokeBool(mClusterIsFormed, mte, false);
            boolean enabled = invokeBool(mClusterIsEnabled, mte, false);
            e.active = (e.formed && enabled) || invokeBool(mIsActive, te, false);
            e.heatPct = invokeInt(mClusterGetHeatPercent, mte, 0);
            e.steamPerSec = invokeInt(mClusterGetSteamLps, mte, 0);
            e.lubePerSec = invokeInt(mClusterGetLubricantLps, mte, 0);

            int supplyFlags = invokeInt(mClusterGetSupplyFlags, mte, 0);
            e.steamShortage = (supplyFlags & 1) != 0;
            e.lubeShortage = (supplyFlags & 2) != 0;

            int failingIdx = invokeStaticInt(mClusterFirstFailingLink, mte, 0);
            e.firstFailingLinkIndex = failingIdx;
            e.firstFailingLink = resolveChainLinkName(failingIdx);

            double oreRate = invokeDouble(mClusterGetLastThroughput, mte, -1.0D);
            if (oreRate < 0.0D) {
                oreRate = (double) invokeInt(mClusterGetThroughput, mte, 0);
            }
            e.orePerSec = Math.max(0.0D, oreRate);

            Object booster = invokeStaticObj(mClusterBoosterSnapshot, mte);
            if (booster == null && mClusterGetTopology != null && mBoosterAggregate != null) {
                Object topo = invokeObj(mClusterGetTopology, mte);
                if (topo != null) {
                    Method mGetBoosters = findMethod(topo.getClass(), null, "getBoosterUnits");
                    Object units = invokeObj(mGetBoosters, topo);
                    if (units instanceof List) {
                        booster = invokeStaticObj(mBoosterAggregate, units);
                    }
                }
            }
            if (booster != null) {
                e.boostersActive = invokeInt(mBoosterGetActiveCount, booster, 0);
                e.boostersFailed = invokeInt(mBoosterGetFailedCount, booster, 0);
            }
            e.segmentCount = invokeInt(mClusterGetExtensionCount, mte, 0);
            return e;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.gtsr] readLogisticsCluster skipped at {}: {}", coordKey(dim, te.xCoord, te.yCoord, te.zCoord), t.toString());
            }
            return null;
        }
    }

    private GtsrModels.TcdsEntry readTcds(int dim, TileEntity te, Object mte) {
        try {
            GtsrModels.TcdsEntry e = new GtsrModels.TcdsEntry();
            e.name = resolveMteName(mte, "Thermo-Chemical Dense Steam Generator");
            e.dim = dim;
            e.x = te.xCoord;
            e.y = te.yCoord;
            e.z = te.zCoord;
            e.active = invokeBool(mIsActive, te, false);
            e.heat = getDoubleField(fTcdsHeat, mte, 0.0D);
            e.outputTier = getIntField(fTcdsOutputTier, mte, 100);
            int flow = invokeInt(mTcdsGetFlow, mte, -1);
            if (flow < 0) {
                flow = getIntField(fTcdsFlow, mte, 1);
            }
            e.flow = flow;
            e.steamBuffer = getLongField(fTcdsSteamBuffer, mte, 0L);
            e.outputEquivalent = getIntField(fTcdsOutputEquiv, mte, 0);
            e.superheated = getBoolField(fTcdsSuperheated, mte, false);
            Object capStr = invokeObj(mTcdsHeatCapDisplay, mte);
            e.heatCap = capStr != null ? String.valueOf(capStr) : "";
            e.maxHeat = invokeStaticInt(mTcdsMaxHeatForTier, Integer.valueOf(e.outputTier), 0);
            e.efficiency = invokeStaticDouble(mTcdsFlowEfficiency, Integer.valueOf(e.flow), 1.0D);
            return e;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.gtsr] readTcds skipped at {}: {}", coordKey(dim, te.xCoord, te.yCoord, te.zCoord), t.toString());
            }
            return null;
        }
    }

    // ---- Helpers ----

    private static final class ResolvedTarget {
        final TileEntity te;
        final Object mte;
        final GtsrModels.GtsrActionResult error;

        ResolvedTarget(TileEntity te, Object mte, GtsrModels.GtsrActionResult error) {
            this.te = te;
            this.mte = mte;
            this.error = error;
        }
    }

    private ResolvedTarget resolveTarget(int dim, int x, int y, int z) {
        MinecraftServer server = getServerSafe();
        if (server == null || server.worldServers == null) {
            return new ResolvedTarget(null, null,
                GtsrModels.GtsrActionResult.error("server_unavailable", "服务端世界不可用"));
        }
        WorldServer ws = findWorld(server, dim);
        if (ws == null) {
            return new ResolvedTarget(null, null,
                GtsrModels.GtsrActionResult.error("dim_not_loaded", "维度 " + dim + " 未加载"));
        }
        // Strictly avoid force-loading unloaded chunks
        if (!ws.blockExists(x, y, z)) {
            return new ResolvedTarget(null, null,
                GtsrModels.GtsrActionResult.error("chunk_unloaded", "目标区块未加载，拒绝隐式加载"));
        }
        TileEntity te = ws.getTileEntity(x, y, z);
        if (te == null || te.isInvalid() || !clsIGregTechTE.isInstance(te)) {
            return new ResolvedTarget(null, null,
                GtsrModels.GtsrActionResult.error("not_found", "坐标处未找到有效的 GregTech 控制器"));
        }
        Object mte = invokeObj(mGetMetaTileEntity, te);
        if (mte == null) {
            return new ResolvedTarget(null, null,
                GtsrModels.GtsrActionResult.error("not_found", "控制器 MetaTileEntity 为空"));
        }
        return new ResolvedTarget(te, mte, null);
    }

    private static WorldServer findWorld(MinecraftServer server, int dim) {
        WorldServer[] worlds = server.worldServers;
        for (int i = 0; i < worlds.length; i++) {
            WorldServer ws = worlds[i];
            if (ws != null && ws.provider != null && ws.provider.dimensionId == dim) {
                return ws;
            }
        }
        return null;
    }

    private boolean isHubArray(Object mte) {
        if (mte == null) {
            return false;
        }
        if (clsHubBase != null && clsHubBase.isInstance(mte)) {
            return true;
        }
        if (clsSteamHub != null && clsSteamHub.isInstance(mte)) {
            return true;
        }
        return clsWaterHub != null && clsWaterHub.isInstance(mte);
    }

    private String resolveMteName(Object mte, String fallback) {
        Object local = invokeObj(mGetLocalName, mte);
        if (local instanceof String && !((String) local).trim().isEmpty()) {
            return ((String) local).trim();
        }
        Object meta = invokeObj(mGetMetaName, mte);
        if (meta instanceof String && !((String) meta).trim().isEmpty()) {
            return ((String) meta).trim();
        }
        return fallback;
    }

    private String resolveHubFluidName(Object mte, String fallback) {
        Object disp = invokeObj(mHubDisplayFluidName, mte);
        if (disp instanceof String && !((String) disp).trim().isEmpty()) {
            return ((String) disp).trim();
        }
        Object stored = invokeObj(mHubStoredFluidName, mte);
        if (stored instanceof String && !((String) stored).trim().isEmpty()) {
            return ((String) stored).trim();
        }
        String mem = getStrField(fHubMemoryFluidName, mte);
        if (!mem.isEmpty()) {
            return mem;
        }
        String client = getStrField(fHubClientFluidName, mte);
        if (!client.isEmpty()) {
            return client;
        }
        return fallback;
    }

    private String resolveChainLinkName(int failingIdx) {
        if (failingIdx <= 0) {
            return "";
        }
        int ord = failingIdx - 1;
        if (chainLinkNames != null && ord >= 0 && ord < chainLinkNames.length) {
            return chainLinkNames[ord];
        }
        return "LINK#" + failingIdx;
    }

    public static String detectGtsrModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get("gtsr");
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable ignored) {}
        try {
            return Loader.isModLoaded("gtsr") ? "unknown" : "not_loaded";
        } catch (Throwable ignored) {
            return "not_loaded";
        }
    }

    private static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> primary, Class<?> fallback, String name, Class<?>... params) {
        Method m = findMethodInHierarchy(primary, name, params);
        if (m != null) {
            return m;
        }
        return findMethodInHierarchy(fallback, name, params);
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null) {
            return null;
        }
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static String[] resolveEnumNames(Class<?> enumCls) {
        if (enumCls == null) {
            return new String[0];
        }
        try {
            Object[] constants = enumCls.getEnumConstants();
            if (constants == null) {
                return new String[0];
            }
            String[] names = new String[constants.length];
            for (int i = 0; i < constants.length; i++) {
                names[i] = constants[i] != null ? constants[i].toString() : ("LINK#" + (i + 1));
            }
            return names;
        } catch (Throwable ignored) {
            return new String[0];
        }
    }

    private static Object invokeObj(Method m, Object target, Object... args) {
        if (m == null || target == null) {
            return null;
        }
        try {
            return m.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object invokeStaticObj(Method m, Object... args) {
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(null, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean invokeBool(Method m, Object target, boolean def) {
        Object r = invokeObj(m, target);
        return r instanceof Boolean ? ((Boolean) r).booleanValue() : def;
    }

    private static int invokeInt(Method m, Object target, int def) {
        Object r = invokeObj(m, target);
        return r instanceof Number ? ((Number) r).intValue() : def;
    }

    private static long invokeLong(Method m, Object target, long def) {
        Object r = invokeObj(m, target);
        return r instanceof Number ? ((Number) r).longValue() : def;
    }

    private static double invokeDouble(Method m, Object target, double def) {
        Object r = invokeObj(m, target);
        return r instanceof Number ? ((Number) r).doubleValue() : def;
    }

    private static int invokeStaticInt(Method m, Object arg, int def) {
        Object r = invokeStaticObj(m, arg);
        return r instanceof Number ? ((Number) r).intValue() : def;
    }

    private static double invokeStaticDouble(Method m, Object arg, double def) {
        Object r = invokeStaticObj(m, arg);
        return r instanceof Number ? ((Number) r).doubleValue() : def;
    }

    private static int getIntField(Field f, Object target, int def) {
        if (f == null || target == null) {
            return def;
        }
        try {
            Object v = f.get(target);
            return v instanceof Number ? ((Number) v).intValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long getLongField(Field f, Object target, long def) {
        if (f == null || target == null) {
            return def;
        }
        try {
            Object v = f.get(target);
            return v instanceof Number ? ((Number) v).longValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static double getDoubleField(Field f, Object target, double def) {
        if (f == null || target == null) {
            return def;
        }
        try {
            Object v = f.get(target);
            return v instanceof Number ? ((Number) v).doubleValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean getBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) {
            return def;
        }
        try {
            Object v = f.get(target);
            return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String getStrField(Field f, Object target) {
        if (f == null || target == null) {
            return "";
        }
        try {
            Object v = f.get(target);
            return v != null ? String.valueOf(v).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String coordKey(int dim, int x, int y, int z) {
        return "D" + dim + "(" + x + "," + y + "," + z + ")";
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() != null ? cur.getMessage() : cur.getClass().getSimpleName();
    }
}
