package com.general000.griddeck.ext.addons.bridge;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.WorldServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.LoadedChunkTeScanner;

/**
 * Pure-reflection nuclear safety telemetry &amp; emergency shutdown bridge for MessTech ({@code com.MessTech.*}).
 * <p>
 * Scans loaded {@code IGregTechTileEntity} tiles whose {@code getMetaTileEntity()} is {@code MTReactor}
 * (bounded cap 20,000 TEs, zero implicit chunk loading).
 */
public final class MessTechBridge implements MessTechGateway {

    public static final String MOD_ID = "MessTech";
    public static final double CRITICAL_HEAT_THRESHOLD = 80.0D;
    private static final double WARNING_HEAT_THRESHOLD = 60.0D;
    private static final int MAX_REACTORS = 128;

    private static final class ReactorMethods {
        final Method mHottestPageHeatPercent;
        final Method mPageHeatPercents;
        final Method mReactorStable;
        final Method mCyclesToMeltdown;
        final Method mMeltdownCountdownActive;
        final Method mMeltdownCountdownSeconds;
        final Method mRatedEUPerTick;
        final Method mFluidMode;
        final Method mMissingLockedComponents;

        ReactorMethods(Class<?> cls) {
            this.mHottestPageHeatPercent = AddonReflectUtil.findAnyMethod(cls, "getHottestPageHeatPercent");
            this.mPageHeatPercents = AddonReflectUtil.findAnyMethod(cls, "getPageHeatPercents");
            this.mReactorStable = AddonReflectUtil.findAnyMethod(cls, "isReactorStable");
            this.mCyclesToMeltdown = AddonReflectUtil.findAnyMethod(cls, "getCyclesToMeltdown");
            this.mMeltdownCountdownActive = AddonReflectUtil.findAnyMethod(cls, "isMeltdownCountdownActive");
            this.mMeltdownCountdownSeconds = AddonReflectUtil.findAnyMethod(cls, "getMeltdownCountdownSeconds");
            this.mRatedEUPerTick = AddonReflectUtil.findAnyMethod(cls, "getRatedEUPerTick");
            this.mFluidMode = AddonReflectUtil.findAnyMethod(cls, "isFluidMode");
            this.mMissingLockedComponents = AddonReflectUtil.findAnyMethod(cls, "hasMissingLockedComponents");
        }

        int resolvedCount() {
            int n = 0;
            if (mHottestPageHeatPercent != null) n++;
            if (mPageHeatPercents != null) n++;
            if (mReactorStable != null) n++;
            if (mCyclesToMeltdown != null) n++;
            if (mMeltdownCountdownActive != null) n++;
            if (mMeltdownCountdownSeconds != null) n++;
            if (mRatedEUPerTick != null) n++;
            if (mFluidMode != null) n++;
            if (mMissingLockedComponents != null) n++;
            return n;
        }
    }

    private final boolean modLoaded;
    private final String detectedVersion;
    private final String healthStatus;
    private final String healthDetail;
    private final Logger log;

    private final Class<?> clsMtReactor;
    private final Map<Class<?>, ReactorMethods> methodCache = new ConcurrentHashMap<Class<?>, ReactorMethods>();

    private MessTechBridge(Logger log) {
        this.log = log;
        this.modLoaded = AddonReflectUtil.isModLoaded(MOD_ID);
        this.detectedVersion = AddonReflectUtil.detectModVersion(MOD_ID);

        if (!modLoaded) {
            this.clsMtReactor = null;
            this.healthStatus = "SKIPPED";
            this.healthDetail = "MessTech not loaded";
            return;
        }

        this.clsMtReactor = AddonReflectUtil.loadClass(
            "com.MessTech.common.machine.MTReactor",
            "com.MessTech.common.tileentities.MTReactor",
            "com.MessTech.tileentities.MTReactor",
            "com.MessTech.common.tileentities.machines.multi.MTReactor",
            "com.MessTech.machines.MTReactor",
            "com.MessTech.MTReactor");

        if (this.clsMtReactor != null) {
            ReactorMethods rm = new ReactorMethods(this.clsMtReactor);
            this.methodCache.put(this.clsMtReactor, rm);
            int cnt = rm.resolvedCount();
            this.healthStatus = cnt >= 5 ? "ACTIVE" : "FALLBACK";
            this.healthDetail = "Resolved MTReactor (" + cnt + "/9 telemetry methods)";
        } else {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "MessTech loaded; dynamic com.MessTech.* MTReactor matching active";
        }
        if (this.log != null) {
            this.log.info("[ext.addons] MessTechBridge: status={}, version={}, detail={}",
                healthStatus, detectedVersion, healthDetail);
        }
    }

    public static MessTechBridge create(Logger log) {
        return new MessTechBridge(log);
    }

    @Override
    public boolean isModLoaded() {
        return modLoaded;
    }

    @Override
    public String getHealthStatus() {
        return healthStatus;
    }

    @Override
    public String getDetectedVersion() {
        return detectedVersion;
    }

    @Override
    public String getHealthDetail() {
        return healthDetail;
    }

    @Override
    public Map<String, Object> scanReactors() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.valueOf(modLoaded));
        out.put("modVersion", detectedVersion);
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        if (!modLoaded) {
            out.put("scannedTileEntities", Integer.valueOf(0));
            out.put("truncated", Boolean.FALSE);
            out.put("degraded", Boolean.FALSE);
            out.put("reactorCount", Integer.valueOf(0));
            out.put("criticalCount", Integer.valueOf(0));
            out.put("meltdownCount", Integer.valueOf(0));
            out.put("maxHeatPercent", Double.valueOf(0.0D));
            out.put("reactors", Collections.emptyList());
            return out;
        }

        final AddonReflectUtil.GtTileReflect gt = AddonReflectUtil.gt();
        if (!gt.isAvailable()) {
            out.put("scannedTileEntities", Integer.valueOf(0));
            out.put("truncated", Boolean.FALSE);
            out.put("degraded", Boolean.FALSE);
            out.put("reactorCount", Integer.valueOf(0));
            out.put("criticalCount", Integer.valueOf(0));
            out.put("meltdownCount", Integer.valueOf(0));
            out.put("maxHeatPercent", Double.valueOf(0.0D));
            out.put("reactors", Collections.emptyList());
            return out;
        }

        List<Map<String, Object>> reactors = new ArrayList<Map<String, Object>>();
        MinecraftServer server = AddonReflectUtil.getServerSafe();
        LoadedChunkTeScanner.ScanResult scan = LoadedChunkTeScanner.scan(
            server,
            AddonReflectUtil.MAX_SCAN_TES,
            new Predicate<TileEntity>() {
                @Override
                public boolean test(TileEntity te) {
                    return te != null && !te.isInvalid() && gt.clsIGregTechTE.isInstance(te);
                }
            });

        int scanned = scan.scannedCount;
        boolean truncated = scan.truncated;

        for (int i = 0; i < scan.tiles.size(); i++) {
            TileEntity te = scan.tiles.get(i);
            if (te == null || te.isInvalid()) {
                continue;
            }
            Object mte = AddonReflectUtil.invoke(gt.mGetMetaTileEntity, te);
            if (mte == null || !isMtReactor(mte)) {
                continue;
            }
            if (reactors.size() >= MAX_REACTORS) {
                truncated = true;
                break;
            }
            int dim = AddonReflectUtil.getTileDim(te);
            reactors.add(readReactor(dim, te, mte, gt));
        }

        int criticalCount = 0;
        int meltdownCount = 0;
        double maxHeat = 0.0D;
        for (int i = 0; i < reactors.size(); i++) {
            Map<String, Object> r = reactors.get(i);
            double h = AddonReflectUtil.asDouble(r.get("hottestPageHeatPercent"), 0.0D);
            if (h > maxHeat) {
                maxHeat = h;
            }
            if (Boolean.TRUE.equals(r.get("critical"))) {
                criticalCount++;
            }
            if (Boolean.TRUE.equals(r.get("meltdownCountdownActive"))) {
                meltdownCount++;
            }
        }

        out.put("scannedTileEntities", Integer.valueOf(scanned));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("degraded", Boolean.valueOf(truncated));
        if (truncated) {
            out.put("warning", "TileEntity 扫描达到上限，部分 MessTech 核反应堆可能未展示");
            if (log != null) {
                log.warn("[ext.addons] MessTechBridge.scanReactors truncated (scanned={}, reactors={})",
                    Integer.valueOf(scanned), Integer.valueOf(reactors.size()));
            }
        }
        out.put("reactorCount", Integer.valueOf(reactors.size()));
        out.put("criticalCount", Integer.valueOf(criticalCount));
        out.put("meltdownCount", Integer.valueOf(meltdownCount));
        out.put("maxHeatPercent", Double.valueOf(AddonReflectUtil.round1(maxHeat)));
        out.put("reactors", reactors);
        return out;
    }

    @Override
    public Map<String, Object> emergencyStopReactor(int dim, int x, int y, int z, String callerUser, boolean isOp) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("dim", Integer.valueOf(dim));
        out.put("x", Integer.valueOf(x));
        out.put("y", Integer.valueOf(y));
        out.put("z", Integer.valueOf(z));

        if (!modLoaded) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "mod_not_loaded");
            out.put("message", "MessTech 模组未加载");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }
        AddonReflectUtil.GtTileReflect gt = AddonReflectUtil.gt();
        if (!gt.isAvailable() || gt.mDisableWorking == null) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "gt_unavailable");
            out.put("message", "GT5U IGregTechTileEntity.disableWorking 不可用");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }

        WorldServer ws = AddonReflectUtil.getLoadedWorld(dim);
        if (ws == null) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "world_unloaded");
            out.put("message", "维度 D" + dim + " 未加载");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }
        if (!ws.blockExists(x, y, z)) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "chunk_unloaded");
            out.put("message", "目标反应堆所在区块未加载，拒绝隐式加载区块");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }

        TileEntity te = ws.getTileEntity(x, y, z);
        if (te == null || te.isInvalid() || !gt.clsIGregTechTE.isInstance(te)) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "not_gt_tile");
            out.put("message", "目标坐标不是有效的 GT5U 方块实体");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }

        Object mte = AddonReflectUtil.invoke(gt.mGetMetaTileEntity, te);
        if (mte == null || !isMtReactor(mte)) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "not_mt_reactor");
            out.put("message", "目标坐标不是 MessTech MTReactor 核反应堆");
            out.put("heatPercent", Double.valueOf(0.0D));
            return out;
        }

        ReactorMethods rm = methodsFor(mte.getClass());
        String name = AddonReflectUtil.readMteDisplayName(mte, "MTReactor");
        return executeStopOnTile(
            dim, x, y, z, te, mte,
            gt.mGetOwnerName, gt.mDisableWorking, gt.mIsAllowedToWork,
            rm.mHottestPageHeatPercent, rm.mMeltdownCountdownActive,
            name, callerUser, isOp);
    }

    /**
     * Enforces reactor owner authorization, directly invokes {@code disableWorking()} (reporting
     * {@code invoke_failed} on exception), and verifies {@code isAllowedToWork() == false} before
     * returning {@code ok: true, code: "stopped"}. Exposed for direct reflection unit testing.
     */
    public static Map<String, Object> executeStopOnTile(
        int dim, int x, int y, int z,
        Object te, Object mte,
        Method mGetOwnerName, Method mDisableWorking, Method mIsAllowedToWork,
        Method mHottestPageHeatPercent, Method mMeltdownCountdownActive,
        String displayName, String callerUser, boolean isOp) {

        String owner = AddonReflectUtil.asStr(AddonReflectUtil.invoke(mGetOwnerName, te), "");
        if (!isOp) {
            String caller = callerUser == null ? "" : callerUser.trim();
            if (caller.isEmpty() || owner.isEmpty() || !owner.equalsIgnoreCase(caller)) {
                throw new SecurityException("无权操作他人或未归属的 MessTech 核反应堆");
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("dim", Integer.valueOf(dim));
        out.put("x", Integer.valueOf(x));
        out.put("y", Integer.valueOf(y));
        out.put("z", Integer.valueOf(z));
        out.put("owner", owner);

        double heat = AddonReflectUtil.round1(
            AddonReflectUtil.asDouble(AddonReflectUtil.invoke(mHottestPageHeatPercent, mte), 0.0D));
        boolean meltdown = AddonReflectUtil.asBool(
            AddonReflectUtil.invoke(mMeltdownCountdownActive, mte), false);
        String name = (displayName != null && !displayName.trim().isEmpty()) ? displayName.trim() : "MTReactor";

        out.put("name", name);
        out.put("heatPercent", Double.valueOf(heat));
        out.put("meltdownCountdownActive", Boolean.valueOf(meltdown));

        if (mDisableWorking == null) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "gt_unavailable");
            out.put("allowedToWork", Boolean.TRUE);
            out.put("message", "GT5U IGregTechTileEntity.disableWorking 不可用");
            return out;
        }

        try {
            mDisableWorking.invoke(te);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            Throwable cause = (t instanceof InvocationTargetException && t.getCause() != null) ? t.getCause() : t;
            String errMsg = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            out.put("ok", Boolean.FALSE);
            out.put("code", "invoke_failed");
            out.put("allowedToWork", Boolean.TRUE);
            out.put("message", "紧急停堆调用失败: " + errMsg);
            return out;
        }

        boolean allowedAfter;
        if (mIsAllowedToWork == null) {
            allowedAfter = true;
        } else {
            try {
                Object rawAllowed = mIsAllowedToWork.invoke(te);
                allowedAfter = AddonReflectUtil.asBool(rawAllowed, true);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                allowedAfter = true;
            }
        }

        out.put("allowedToWork", Boolean.valueOf(allowedAfter));
        if (allowedAfter) {
            out.put("ok", Boolean.FALSE);
            out.put("code", "still_running");
            out.put("message", name + " 执行 disableWorking 后仍处于允许运行状态，请立即进服手动处理！");
            return out;
        }

        out.put("ok", Boolean.TRUE);
        out.put("code", "stopped");
        out.put("message", "已对 " + name + " 执行紧急停堆 (disableWorking)，当前最高页热量 " + heat + "%");
        return out;
    }

    // ---- Helpers ----

    private boolean isMtReactor(Object mte) {
        if (clsMtReactor != null && clsMtReactor.isInstance(mte)) {
            return true;
        }
        String cn = mte.getClass().getName();
        return cn.startsWith("com.MessTech.") && mte.getClass().getSimpleName().contains("MTReactor");
    }

    private ReactorMethods methodsFor(Class<?> cls) {
        ReactorMethods rm = methodCache.get(cls);
        if (rm == null) {
            rm = new ReactorMethods(cls);
            methodCache.put(cls, rm);
        }
        return rm;
    }

    private Map<String, Object> readReactor(int dim, TileEntity te, Object mte, AddonReflectUtil.GtTileReflect gt) {
        ReactorMethods rm = methodsFor(mte.getClass());
        double hottestHeat = AddonReflectUtil.round1(
            AddonReflectUtil.asDouble(AddonReflectUtil.invoke(rm.mHottestPageHeatPercent, mte), 0.0D));
        List<Double> pageHeats = readDoubleList(AddonReflectUtil.invoke(rm.mPageHeatPercents, mte));
        boolean stable = AddonReflectUtil.asBool(AddonReflectUtil.invoke(rm.mReactorStable, mte), true);
        int cyclesToMeltdown = AddonReflectUtil.asInt(AddonReflectUtil.invoke(rm.mCyclesToMeltdown, mte), -1);
        boolean meltdownActive = AddonReflectUtil.asBool(
            AddonReflectUtil.invoke(rm.mMeltdownCountdownActive, mte), false);
        double meltdownSec = AddonReflectUtil.round1(
            AddonReflectUtil.asDouble(AddonReflectUtil.invoke(rm.mMeltdownCountdownSeconds, mte), 0.0D));
        Object ratedRaw = AddonReflectUtil.invoke(rm.mRatedEUPerTick, mte);
        long ratedEu = AddonReflectUtil.asLong(ratedRaw, 0L);
        String ratedEuText = ratedRaw != null ? String.valueOf(ratedRaw) : "0";
        boolean fluidMode = AddonReflectUtil.asBool(AddonReflectUtil.invoke(rm.mFluidMode, mte), false);
        boolean missingLocked = AddonReflectUtil.asBool(
            AddonReflectUtil.invoke(rm.mMissingLockedComponents, mte), false);
        boolean allowedToWork = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsAllowedToWork, te), false);
        boolean active = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsActive, te), false);
        String owner = AddonReflectUtil.asStr(AddonReflectUtil.invoke(gt.mGetOwnerName, te), "");
        String name = AddonReflectUtil.readMteDisplayName(mte, "MTReactor");

        boolean critical = meltdownActive || hottestHeat >= CRITICAL_HEAT_THRESHOLD;
        boolean warning = !critical && (hottestHeat >= WARNING_HEAT_THRESHOLD || !stable || missingLocked);
        String status;
        if (meltdownActive) {
            status = "meltdown";
        } else if (critical) {
            status = "critical";
        } else if (warning) {
            status = "warning";
        } else if (!allowedToWork) {
            status = "stopped";
        } else {
            status = "ok";
        }

        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("id", "mt_reactor:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord);
        entry.put("name", name);
        entry.put("owner", owner);
        entry.put("dim", Integer.valueOf(dim));
        entry.put("x", Integer.valueOf(te.xCoord));
        entry.put("y", Integer.valueOf(te.yCoord));
        entry.put("z", Integer.valueOf(te.zCoord));
        entry.put("hottestPageHeatPercent", Double.valueOf(hottestHeat));
        entry.put("pageHeatPercents", pageHeats);
        entry.put("reactorStable", Boolean.valueOf(stable));
        entry.put("cyclesToMeltdown", Integer.valueOf(cyclesToMeltdown));
        entry.put("meltdownCountdownActive", Boolean.valueOf(meltdownActive));
        entry.put("meltdownCountdownSeconds", Double.valueOf(meltdownSec));
        entry.put("ratedEUPerTick", Long.valueOf(ratedEu));
        entry.put("ratedEUPerTickText", ratedEuText);
        entry.put("fluidMode", Boolean.valueOf(fluidMode));
        entry.put("missingLockedComponents", Boolean.valueOf(missingLocked));
        entry.put("allowedToWork", Boolean.valueOf(allowedToWork));
        entry.put("active", Boolean.valueOf(active));
        entry.put("critical", Boolean.valueOf(critical));
        entry.put("status", status);
        return entry;
    }

    private static List<Double> readDoubleList(Object raw) {
        if (raw == null) {
            return Collections.emptyList();
        }
        List<Double> out = new ArrayList<Double>();
        if (raw.getClass().isArray()) {
            int len = Math.min(64, Array.getLength(raw));
            for (int i = 0; i < len; i++) {
                out.add(Double.valueOf(AddonReflectUtil.round1(AddonReflectUtil.asDouble(Array.get(raw, i), 0.0D))));
            }
        } else if (raw instanceof Collection) {
            int count = 0;
            for (Object item : (Collection<?>) raw) {
                if (count++ >= 64) {
                    break;
                }
                out.add(Double.valueOf(AddonReflectUtil.round1(AddonReflectUtil.asDouble(item, 0.0D))));
            }
        }
        return out;
    }
}
