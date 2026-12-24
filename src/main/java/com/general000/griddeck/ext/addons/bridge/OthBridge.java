package com.general000.griddeck.ext.addons.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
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
import net.minecraft.world.World;
import net.minecraft.world.WorldSavedData;
import net.minecraft.world.WorldServer;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.util.LoadedChunkTeScanner;

/**
 * Pure-reflection telemetry bridge for 123Technology / OTH ({@code com.newmaa.othtech.*}).
 * <p>
 * Reads per-dimension {@code EntanglementPointData} ({@code getBalance()}, {@code creditedLaunches})
 * and scans loaded {@code IGregTechTileEntity} tiles for {@code OTEVoidNexusMatrix}
 * (bounded cap 20,000 TEs, zero implicit chunk loading).
 */
public final class OthBridge implements OthGateway {

    public static final String MOD_ID = "123technology";
    private static final int MAX_MATRICES = 128;

    private static final class MatrixMethods {
        final Method mVirtualPotential;
        final Method mPsionicAcceleration;
        final Method mStageName;
        final Method mStructureTier;
        final Method mConnectedPsionicModuleCount;
        final Method mActivePower;
        final Method mGeneratedPower;
        final Method mWirelessModeEnabled;

        MatrixMethods(Class<?> cls) {
            this.mVirtualPotential = AddonReflectUtil.findAnyMethod(cls, "getVirtualPotential");
            this.mPsionicAcceleration = AddonReflectUtil.findAnyMethod(cls, "getPsionicAcceleration");
            this.mStageName = AddonReflectUtil.findAnyMethod(cls, "getStageName");
            this.mStructureTier = AddonReflectUtil.findAnyMethod(cls, "getStructureTier");
            this.mConnectedPsionicModuleCount = AddonReflectUtil.findAnyMethod(cls, "getConnectedPsionicModuleCount");
            this.mActivePower = AddonReflectUtil.findAnyMethod(cls, "getActivePower");
            this.mGeneratedPower = AddonReflectUtil.findAnyMethod(cls, "getGeneratedPower");
            this.mWirelessModeEnabled = AddonReflectUtil.findAnyMethod(cls, "isWirelessModeEnabled");
        }

        int resolvedCount() {
            int n = 0;
            if (mVirtualPotential != null) n++;
            if (mPsionicAcceleration != null) n++;
            if (mStageName != null) n++;
            if (mStructureTier != null) n++;
            if (mConnectedPsionicModuleCount != null) n++;
            if (mActivePower != null) n++;
            if (mGeneratedPower != null) n++;
            if (mWirelessModeEnabled != null) n++;
            return n;
        }
    }

    private final boolean modLoaded;
    private final String detectedVersion;
    private final String healthStatus;
    private final String healthDetail;
    private final Logger log;

    private final Class<?> clsEntanglementData;
    private final Method mEntanglementGet;
    private final Method mEntanglementGetBalance;
    private final Field fEntanglementBalance;
    private final Field fCreditedLaunches;
    private final Method mCreditedLaunches;
    private final String entanglementDataName;

    private final Class<?> clsVoidNexusMatrix;
    private final Map<Class<?>, MatrixMethods> matrixMethodCache = new ConcurrentHashMap<Class<?>, MatrixMethods>();

    private OthBridge(Logger log) {
        this.log = log;
        this.modLoaded = AddonReflectUtil.isModLoaded(MOD_ID);
        this.detectedVersion = AddonReflectUtil.detectModVersion(MOD_ID);

        if (!modLoaded) {
            this.clsEntanglementData = null;
            this.mEntanglementGet = null;
            this.mEntanglementGetBalance = null;
            this.fEntanglementBalance = null;
            this.fCreditedLaunches = null;
            this.mCreditedLaunches = null;
            this.entanglementDataName = null;
            this.clsVoidNexusMatrix = null;
            this.healthStatus = "SKIPPED";
            this.healthDetail = "123technology not loaded";
            return;
        }

        this.clsEntanglementData = AddonReflectUtil.loadClass(
            "com.newmaa.othtech.common.world.EntanglementPointData",
            "com.newmaa.othtech.world.EntanglementPointData");
        this.mEntanglementGet = findWorldGetter(this.clsEntanglementData);
        this.mEntanglementGetBalance = AddonReflectUtil.findAnyMethod(this.clsEntanglementData, "getBalance");
        this.fEntanglementBalance = AddonReflectUtil.findField(this.clsEntanglementData, "balance", "points");
        this.fCreditedLaunches = AddonReflectUtil.findField(this.clsEntanglementData, "creditedLaunches");
        this.mCreditedLaunches = AddonReflectUtil.findAnyMethod(
            this.clsEntanglementData, "getCreditedLaunches", "creditedLaunches");
        this.entanglementDataName = discoverDataName(this.clsEntanglementData);

        this.clsVoidNexusMatrix = AddonReflectUtil.loadClass(
            "com.newmaa.othtech.machine.OTEVoidNexusMatrix",
            "com.newmaa.othtech.common.machine.OTEVoidNexusMatrix",
            "com.newmaa.othtech.common.machines.OTEVoidNexusMatrix",
            "com.newmaa.othtech.common.tileentities.OTEVoidNexusMatrix");
        int vnmMethods = 0;
        if (this.clsVoidNexusMatrix != null) {
            MatrixMethods mm = new MatrixMethods(this.clsVoidNexusMatrix);
            this.matrixMethodCache.put(this.clsVoidNexusMatrix, mm);
            vnmMethods = mm.resolvedCount();
        }

        if (this.clsEntanglementData != null || this.clsVoidNexusMatrix != null) {
            this.healthStatus = "ACTIVE";
            this.healthDetail = "OTH 123Technology resolved (entanglementData="
                + (this.clsEntanglementData != null) + ", voidNexusMatrix="
                + (this.clsVoidNexusMatrix != null) + ", vnmMethods=" + vnmMethods + "/8)";
        } else {
            this.healthStatus = "FALLBACK";
            this.healthDetail = "123technology loaded; dynamic com.newmaa.othtech.* matching active";
        }
        if (this.log != null) {
            this.log.info("[ext.addons] OthBridge: status={}, version={}, detail={}",
                healthStatus, detectedVersion, healthDetail);
        }
    }

    public static OthBridge create(Logger log) {
        return new OthBridge(log);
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
    public Map<String, Object> scan() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("available", Boolean.valueOf(modLoaded));
        out.put("modVersion", detectedVersion);
        out.put("timestamp", Long.valueOf(System.currentTimeMillis()));

        if (!modLoaded) {
            out.put("scannedTileEntities", Integer.valueOf(0));
            out.put("truncated", Boolean.FALSE);
            out.put("totalEntanglementBalance", Long.valueOf(0L));
            out.put("totalEntanglementBalanceText", "0");
            out.put("totalCreditedLaunches", Integer.valueOf(0));
            out.put("dimensionCount", Integer.valueOf(0));
            out.put("matrixCount", Integer.valueOf(0));
            out.put("entanglementPoints", Collections.emptyList());
            out.put("voidNexusMatrices", Collections.emptyList());
            return out;
        }

        List<Map<String, Object>> entanglementPoints = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> matrices = new ArrayList<Map<String, Object>>();
        BigInteger totalBalanceBig = BigInteger.ZERO;
        long totalLaunchesLong = 0L;

        final AddonReflectUtil.GtTileReflect gt = AddonReflectUtil.gt();
        WorldServer[] worlds = AddonReflectUtil.getLoadedWorlds();
        int scanned = 0;
        boolean truncated = false;

        // 1. Per-dimension EntanglementPointData (BigInteger accumulation to prevent long overflow)
        if (clsEntanglementData != null) {
            for (int wi = 0; wi < worlds.length; wi++) {
                WorldServer ws = worlds[wi];
                if (ws == null) {
                    continue;
                }
                int dim = ws.provider != null ? ws.provider.dimensionId : 0;
                Object data = readEntanglementDataForWorld(ws);
                if (data == null) {
                    continue;
                }
                Object balObj = mEntanglementGetBalance != null
                    ? AddonReflectUtil.invoke(mEntanglementGetBalance, data)
                    : AddonReflectUtil.getField(fEntanglementBalance, data);
                BigInteger balBig = AddonReflectUtil.asBigInteger(balObj);
                long balance = clampBalanceToLong(balBig);
                String balanceText = balBig.toString();

                Object launchesObj = fCreditedLaunches != null
                    ? AddonReflectUtil.getField(fCreditedLaunches, data)
                    : AddonReflectUtil.invoke(mCreditedLaunches, data);
                int launches = countLaunches(launchesObj);

                totalBalanceBig = totalBalanceBig.add(balBig);
                totalLaunchesLong += Math.max(0, launches);

                String owner = AddonReflectUtil.readObjectOwner(data);
                Map<String, Object> dimEntry = new LinkedHashMap<String, Object>();
                dimEntry.put("dim", Integer.valueOf(dim));
                dimEntry.put("dimName", AddonReflectUtil.getWorldDimName(ws, dim));
                dimEntry.put("owner", owner);
                dimEntry.put("balance", Long.valueOf(balance));
                dimEntry.put("balanceText", balanceText);
                dimEntry.put("creditedLaunches", Integer.valueOf(launches));
                entanglementPoints.add(dimEntry);
            }
        }

        // 2. Loaded OTEVoidNexusMatrix machines via fair LoadedChunkTeScanner
        if (gt.isAvailable()) {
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
            scanned = scan.scannedCount;
            truncated = scan.truncated;

            for (int i = 0; i < scan.tiles.size(); i++) {
                TileEntity te = scan.tiles.get(i);
                if (te == null || te.isInvalid()) {
                    continue;
                }
                Object mte = AddonReflectUtil.invoke(gt.mGetMetaTileEntity, te);
                if (mte == null || !isVoidNexusMatrix(mte)) {
                    continue;
                }
                if (matrices.size() >= MAX_MATRICES) {
                    truncated = true;
                    break;
                }
                int dim = AddonReflectUtil.getTileDim(te);
                matrices.add(readVoidNexusMatrix(dim, te, mte, gt));
            }
        }

        int totalLaunches = (int) Math.min((long) Integer.MAX_VALUE, totalLaunchesLong);
        out.put("scannedTileEntities", Integer.valueOf(scanned));
        out.put("truncated", Boolean.valueOf(truncated));
        out.put("totalEntanglementBalance", Long.valueOf(clampBalanceToLong(totalBalanceBig)));
        out.put("totalEntanglementBalanceText", totalBalanceBig.toString());
        out.put("totalCreditedLaunches", Integer.valueOf(totalLaunches));
        out.put("dimensionCount", Integer.valueOf(entanglementPoints.size()));
        out.put("matrixCount", Integer.valueOf(matrices.size()));
        out.put("entanglementPoints", entanglementPoints);
        out.put("voidNexusMatrices", matrices);
        return out;
    }

    /** Overflow-safe BigInteger balance aggregation exposed for direct unit testing. */
    public static BigInteger sumEntanglementBalances(Collection<?> rawBalances) {
        BigInteger total = BigInteger.ZERO;
        if (rawBalances == null) {
            return total;
        }
        for (Object raw : rawBalances) {
            total = total.add(AddonReflectUtil.asBigInteger(raw));
        }
        return total;
    }

    /** Clamps an arbitrary-precision balance into signed 64-bit long range without wrap-around overflow. */
    public static long clampBalanceToLong(BigInteger total) {
        return AddonReflectUtil.clampToLong(total);
    }

    // ---- Helpers ----

    @SuppressWarnings("unchecked")
    private Object readEntanglementDataForWorld(WorldServer ws) {
        if (clsEntanglementData == null) {
            return null;
        }
        // Prefer read-only WorldSavedData lookup when class extends WorldSavedData & dataName is known
        if (WorldSavedData.class.isAssignableFrom(clsEntanglementData) && entanglementDataName != null) {
            Class<? extends WorldSavedData> wsdCls = (Class<? extends WorldSavedData>) clsEntanglementData;
            try {
                if (ws.perWorldStorage != null) {
                    Object d = ws.perWorldStorage.loadData(wsdCls, entanglementDataName);
                    if (d != null) {
                        return d;
                    }
                }
            } catch (Throwable ignored) {}
            try {
                if (ws.mapStorage != null) {
                    Object d = ws.mapStorage.loadData(wsdCls, entanglementDataName);
                    if (d != null) {
                        return d;
                    }
                }
            } catch (Throwable ignored) {}
        }
        // Fallback to static EntanglementPointData.get(World)
        if (mEntanglementGet != null) {
            return AddonReflectUtil.invoke(mEntanglementGet, null, ws);
        }
        return null;
    }

    private boolean isVoidNexusMatrix(Object mte) {
        if (clsVoidNexusMatrix != null && clsVoidNexusMatrix.isInstance(mte)) {
            return true;
        }
        String cn = mte.getClass().getName();
        return cn.startsWith("com.newmaa.othtech.") && mte.getClass().getSimpleName().contains("VoidNexusMatrix");
    }

    private MatrixMethods methodsFor(Class<?> cls) {
        MatrixMethods mm = matrixMethodCache.get(cls);
        if (mm == null) {
            mm = new MatrixMethods(cls);
            matrixMethodCache.put(cls, mm);
        }
        return mm;
    }

    private Map<String, Object> readVoidNexusMatrix(int dim, TileEntity te, Object mte,
        AddonReflectUtil.GtTileReflect gt) {
        MatrixMethods mm = methodsFor(mte.getClass());

        Object vpRaw = AddonReflectUtil.invoke(mm.mVirtualPotential, mte);
        double vp = AddonReflectUtil.round2(AddonReflectUtil.asDouble(vpRaw, 0.0D));
        String vpText = vpRaw != null ? String.valueOf(vpRaw) : "0";

        double psionicAccel = AddonReflectUtil.round2(
            AddonReflectUtil.asDouble(AddonReflectUtil.invoke(mm.mPsionicAcceleration, mte), 0.0D));
        String stageName = AddonReflectUtil.asStr(AddonReflectUtil.invoke(mm.mStageName, mte), "Unknown");
        int structureTier = AddonReflectUtil.asInt(AddonReflectUtil.invoke(mm.mStructureTier, mte), 0);
        int moduleCount = AddonReflectUtil.asInt(AddonReflectUtil.invoke(mm.mConnectedPsionicModuleCount, mte), 0);

        Object activePwrRaw = AddonReflectUtil.invoke(mm.mActivePower, mte);
        long activePower = AddonReflectUtil.asLong(activePwrRaw, 0L);
        String activePowerText = activePwrRaw != null ? String.valueOf(activePwrRaw) : "0";

        Object genPwrRaw = AddonReflectUtil.invoke(mm.mGeneratedPower, mte);
        long generatedPower = AddonReflectUtil.asLong(genPwrRaw, 0L);
        String generatedPowerText = genPwrRaw != null ? String.valueOf(genPwrRaw) : "0";

        boolean wirelessMode = AddonReflectUtil.asBool(AddonReflectUtil.invoke(mm.mWirelessModeEnabled, mte), false);
        boolean active = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsActive, te), false);
        boolean allowedToWork = AddonReflectUtil.asBool(AddonReflectUtil.invoke(gt.mIsAllowedToWork, te), false);
        String owner = AddonReflectUtil.asStr(AddonReflectUtil.invoke(gt.mGetOwnerName, te), "");
        String name = AddonReflectUtil.readMteDisplayName(mte, "Void Nexus Matrix");

        Map<String, Object> entry = new LinkedHashMap<String, Object>();
        entry.put("id", "oth_vnm:" + dim + ":" + te.xCoord + ":" + te.yCoord + ":" + te.zCoord);
        entry.put("name", name);
        entry.put("owner", owner);
        entry.put("dim", Integer.valueOf(dim));
        entry.put("x", Integer.valueOf(te.xCoord));
        entry.put("y", Integer.valueOf(te.yCoord));
        entry.put("z", Integer.valueOf(te.zCoord));
        entry.put("active", Boolean.valueOf(active));
        entry.put("allowedToWork", Boolean.valueOf(allowedToWork));
        entry.put("virtualPotential", Double.valueOf(vp));
        entry.put("virtualPotentialText", vpText);
        entry.put("psionicAcceleration", Double.valueOf(psionicAccel));
        entry.put("stageName", stageName);
        entry.put("structureTier", Integer.valueOf(structureTier));
        entry.put("connectedPsionicModuleCount", Integer.valueOf(moduleCount));
        entry.put("activePower", Long.valueOf(activePower));
        entry.put("activePowerText", activePowerText);
        entry.put("generatedPower", Long.valueOf(generatedPower));
        entry.put("generatedPowerText", generatedPowerText);
        entry.put("wirelessModeEnabled", Boolean.valueOf(wirelessMode));
        return entry;
    }

    private static Method findWorldGetter(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        String[] names = new String[] { "get", "getData", "getOrCreate", "load", "forWorld" };
        for (int i = 0; i < names.length; i++) {
            Method m = AddonReflectUtil.findMethod(cls, names[i], World.class);
            if (m != null && Modifier.isStatic(m.getModifiers())) {
                return m;
            }
            m = AddonReflectUtil.findMethod(cls, names[i], WorldServer.class);
            if (m != null && Modifier.isStatic(m.getModifiers())) {
                return m;
            }
        }
        return null;
    }

    private static String discoverDataName(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        String[] names = new String[] { "DATA_NAME", "NAME", "KEY", "ID", "MAP_NAME" };
        for (int i = 0; i < names.length; i++) {
            Field f = AddonReflectUtil.findField(cls, names[i]);
            if (f != null && Modifier.isStatic(f.getModifiers()) && f.getType() == String.class) {
                Object v = AddonReflectUtil.getField(f, null);
                if (v instanceof String && !((String) v).trim().isEmpty()) {
                    return ((String) v).trim();
                }
            }
        }
        return null;
    }

    private static int countLaunches(Object raw) {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        if (raw instanceof Collection) {
            return ((Collection<?>) raw).size();
        }
        if (raw instanceof Map) {
            return ((Map<?, ?>) raw).size();
        }
        return 0;
    }
}
