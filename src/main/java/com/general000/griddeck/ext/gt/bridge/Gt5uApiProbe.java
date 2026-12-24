package com.general000.griddeck.ext.gt.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Startup-cached reflection probe for vanilla GTNH 2.9.0 GT5-Unofficial (including merged KekzTech LSC)
 * and WirelessNetworkManager, plus reflection-only AE2 host type detection for Link Scanner classification.
 * Zero compile-time {@code gregtech.*} or {@code appeng.*} imports.
 */
public final class Gt5uApiProbe {

    public final boolean available;
    public final boolean wirelessAvailable;
    public final boolean lscAvailable;

    // WirelessNetworkManager
    final Class<?> clsWirelessManager;
    final Method mWirelessGetUserEU;

    // KekzTech MTELapotronicSuperCapacitor + LongData
    final Class<?> clsLsc;
    final Method mLscGetStored;
    final Method mLscGetCapacity;
    final Method mLscGetInputValues;
    final Method mLscGetOutputValues;
    final Method mLscIsWirelessMode;
    final Method mLscGetWirelessValue;

    final Class<?> clsLongData;
    final Method mLongDataAvg;
    final Method mLongDataAvgLong;
    final Method mLongDataSize;
    final Method mLongDataSum;

    // GT5U tile / MTE hierarchy
    final Class<?> clsIGregTechTE;
    final Class<?> clsBaseMetaPipeEntity;
    final Class<?> clsMetaPipeEntity;
    final Class<?> clsMultiBlockBase;
    final Class<?> clsExtendedPowerMulti;
    final Class<?> clsHatch;

    // IGregTechTileEntity / BaseMetaTileEntity handles
    final Method mGetMetaTileID;
    final Method mGetMetaTileEntity;
    final Method mGetOwnerName;
    final Method mIsActive;
    final Method mIsAllowedToWork;
    final Method mGetProgress;
    final Method mGetMaxProgress;
    final Method mGetStoredEU;
    final Method mGetEUCapacity;
    final Method mWasShutdown;
    final Method mGetLastShutDownReason;
    final Method mEnableWorking;
    final Method mDisableWorking;
    final Method mPrivateAccess;

    // IMetaTileEntity handles
    final Method mGetLocalName;
    final Method mGetMetaName;
    final Method mGetStackForm;

    // MTEMultiBlockBase / MTEExtendedPowerMultiBlockBase handles
    final Field fMMachine;
    final Field fMEUt;
    final Field fLEUt;
    final Field fHasMaintChecks;
    final Field fMWrench;
    final Field fMScrewdriver;
    final Field fMSoftMallet;
    final Field fMHardHammer;
    final Field fMSolderingTool;
    final Field fMCrowbar;
    final Field fMOutputItems;
    final Field fMOutputFluids;

    final Method mGetErrorDisplayID;
    final Method mGetRepairStatus;
    final Method mGetIdealStatus;
    final Method mGetCheckRecipeResult;
    final Method mGetStoredInputs;
    final Method mGetStoredFluids;

    // CheckRecipeResult / IMachineMessage / ShutDownReason
    final Method mMsgGetDisplayString;
    final Method mShutDownWasCritical;
    final Method mShutDownGetKey;

    // Optional AE2 host class handles (pure reflection for Link Scanner auto-classification)
    final Class<?> clsAeGridHost;
    final Class<?> clsAePartHost;

    private Gt5uApiProbe(Logger log) {
        this.clsAeGridHost = loadClass("appeng.api.networking.IGridHost");
        this.clsAePartHost = loadClass("appeng.api.parts.IPartHost");

        Class<?> igt = loadClass("gregtech.api.interfaces.tileentity.IGregTechTileEntity");
        Class<?> imte = loadClass("gregtech.api.interfaces.metatileentity.IMetaTileEntity");
        Class<?> baseMte = loadClass("gregtech.api.metatileentity.BaseMetaTileEntity");

        this.clsWirelessManager = loadClass("gregtech.common.misc.WirelessNetworkManager");
        this.mWirelessGetUserEU = findMethod(this.clsWirelessManager, null, "getUserEU", UUID.class);
        this.wirelessAvailable = this.mWirelessGetUserEU != null;

        this.clsLsc = loadClass("kekztech.common.tileentities.MTELapotronicSuperCapacitor");
        this.mLscGetStored = findMethod(this.clsLsc, null, "getStored");
        this.mLscGetCapacity = findMethod(this.clsLsc, null, "getEnergyCapacity");
        this.mLscGetInputValues = findMethod(this.clsLsc, null, "getEnergyInputValues");
        this.mLscGetOutputValues = findMethod(this.clsLsc, null, "getEnergyOutputValues");
        this.mLscIsWirelessMode = findMethod(this.clsLsc, null, "isWireless_mode");
        this.mLscGetWirelessValue = findMethod(this.clsLsc, null, "getWirelessValue");
        this.lscAvailable = this.clsLsc != null && this.mLscGetStored != null && this.mLscGetCapacity != null;

        this.clsLongData = loadClass("gregtech.api.util.LongData");
        this.mLongDataAvg = findMethod(this.clsLongData, null, "avg");
        this.mLongDataAvgLong = findMethod(this.clsLongData, null, "avgLong");
        this.mLongDataSize = findMethod(this.clsLongData, null, "size");
        this.mLongDataSum = findMethod(this.clsLongData, null, "sum");

        if (igt == null || imte == null) {
            this.available = false;
            this.clsIGregTechTE = null;
            this.clsBaseMetaPipeEntity = null;
            this.clsMetaPipeEntity = null;
            this.clsMultiBlockBase = null;
            this.clsExtendedPowerMulti = null;
            this.clsHatch = null;
            this.mGetMetaTileID = null;
            this.mGetMetaTileEntity = null;
            this.mGetOwnerName = null;
            this.mIsActive = null;
            this.mIsAllowedToWork = null;
            this.mGetProgress = null;
            this.mGetMaxProgress = null;
            this.mGetStoredEU = null;
            this.mGetEUCapacity = null;
            this.mWasShutdown = null;
            this.mGetLastShutDownReason = null;
            this.mEnableWorking = null;
            this.mDisableWorking = null;
            this.mPrivateAccess = null;
            this.mGetLocalName = null;
            this.mGetMetaName = null;
            this.mGetStackForm = null;
            this.fMMachine = null;
            this.fMEUt = null;
            this.fLEUt = null;
            this.fHasMaintChecks = null;
            this.fMWrench = null;
            this.fMScrewdriver = null;
            this.fMSoftMallet = null;
            this.fMHardHammer = null;
            this.fMSolderingTool = null;
            this.fMCrowbar = null;
            this.fMOutputItems = null;
            this.fMOutputFluids = null;
            this.mGetErrorDisplayID = null;
            this.mGetRepairStatus = null;
            this.mGetIdealStatus = null;
            this.mGetCheckRecipeResult = null;
            this.mGetStoredInputs = null;
            this.mGetStoredFluids = null;
            this.mMsgGetDisplayString = null;
            this.mShutDownWasCritical = null;
            this.mShutDownGetKey = null;
            if (log != null) {
                log.info("[ext.gt] GT5U reflection probe: available=false (using FallbackGtWorldBridge)");
            }
            return;
        }

        this.clsIGregTechTE = igt;
        this.clsBaseMetaPipeEntity = loadClass("gregtech.api.metatileentity.BaseMetaPipeEntity");
        this.clsMetaPipeEntity = loadClass("gregtech.api.metatileentity.MetaPipeEntity");
        this.clsMultiBlockBase = loadClass("gregtech.api.metatileentity.implementations.MTEMultiBlockBase");
        this.clsExtendedPowerMulti = loadClass("gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase");
        this.clsHatch = loadClass("gregtech.api.metatileentity.implementations.MTEHatch");

        this.mGetMetaTileID = findMethod(igt, baseMte, "getMetaTileID");
        this.mGetMetaTileEntity = findMethod(igt, baseMte, "getMetaTileEntity");
        this.mGetOwnerName = findMethod(igt, baseMte, "getOwnerName");
        this.mIsActive = findMethod(igt, baseMte, "isActive");
        this.mIsAllowedToWork = findMethod(igt, baseMte, "isAllowedToWork");
        this.mGetProgress = findMethod(igt, baseMte, "getProgress");
        this.mGetMaxProgress = findMethod(igt, baseMte, "getMaxProgress");
        this.mGetStoredEU = findMethod(igt, baseMte, "getStoredEU");
        this.mGetEUCapacity = findMethod(igt, baseMte, "getEUCapacity");
        this.mWasShutdown = findMethod(igt, baseMte, "wasShutdown");
        this.mGetLastShutDownReason = findMethod(igt, baseMte, "getLastShutDownReason");
        this.mEnableWorking = findMethod(igt, baseMte, "enableWorking");
        this.mDisableWorking = findMethod(igt, baseMte, "disableWorking");
        this.mPrivateAccess = findMethod(igt, baseMte, "privateAccess");

        this.mGetLocalName = findMethod(imte, null, "getLocalName");
        this.mGetMetaName = findMethod(imte, null, "getMetaName");
        this.mGetStackForm = findMethod(imte, null, "getStackForm", long.class);

        this.fMMachine = findField(this.clsMultiBlockBase, "mMachine");
        this.fMEUt = findField(this.clsMultiBlockBase, "mEUt");
        this.fLEUt = findField(this.clsExtendedPowerMulti, "lEUt");
        this.fHasMaintChecks = findField(this.clsMultiBlockBase, "hasMaintenanceChecks");
        this.fMWrench = findField(this.clsMultiBlockBase, "mWrench");
        this.fMScrewdriver = findField(this.clsMultiBlockBase, "mScrewdriver");
        this.fMSoftMallet = findField(this.clsMultiBlockBase, "mSoftMallet");
        this.fMHardHammer = findField(this.clsMultiBlockBase, "mHardHammer");
        this.fMSolderingTool = findField(this.clsMultiBlockBase, "mSolderingTool");
        this.fMCrowbar = findField(this.clsMultiBlockBase, "mCrowbar");
        this.fMOutputItems = findField(this.clsMultiBlockBase, "mOutputItems");
        this.fMOutputFluids = findField(this.clsMultiBlockBase, "mOutputFluids");

        this.mGetErrorDisplayID = findMethod(this.clsMultiBlockBase, null, "getErrorDisplayID");
        this.mGetRepairStatus = findMethod(this.clsMultiBlockBase, null, "getRepairStatus");
        this.mGetIdealStatus = findMethod(this.clsMultiBlockBase, null, "getIdealStatus");
        this.mGetCheckRecipeResult = findMethod(this.clsMultiBlockBase, null, "getCheckRecipeResult");
        this.mGetStoredInputs = findMethod(this.clsMultiBlockBase, null, "getStoredInputs");
        this.mGetStoredFluids = findMethod(this.clsMultiBlockBase, null, "getStoredFluids");

        Class<?> clsCheckResult = loadClass("gregtech.api.recipe.check.CheckRecipeResult");
        Class<?> clsMsg = loadClass("gregtech.api.util.IMachineMessage");
        Class<?> clsShutdown = loadClass("gregtech.api.util.shutdown.ShutDownReason");

        this.mMsgGetDisplayString = findMethod(clsMsg, clsCheckResult, "getDisplayString");
        this.mShutDownWasCritical = findMethod(clsShutdown, null, "wasCritical");
        this.mShutDownGetKey = findMethod(clsShutdown, null, "getKey");

        this.available = (this.mGetMetaTileID != null && this.mGetMetaTileEntity != null);
        if (log != null) {
            log.info("[ext.gt] GT5U reflection probe: available={}, wireless={}, lsc={}, extendedPower={}",
                Boolean.valueOf(this.available),
                Boolean.valueOf(this.wirelessAvailable),
                Boolean.valueOf(this.lscAvailable),
                Boolean.valueOf(this.fLEUt != null));
        }
    }

    public static GtWorldBridge createBridge(AssetRegistry assets, Logger log) {
        Gt5uApiProbe probe = new Gt5uApiProbe(log);
        if (probe.available) {
            return new Gt5uReflectBridge(probe, assets, log);
        }
        return new FallbackGtWorldBridge(probe, assets, log);
    }

    public static String detectGregTechModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get("gregtech");
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            return Loader.isModLoaded("gregtech") ? "unknown" : "not_loaded";
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "unknown";
        }
    }

    public String healthStatus() {
        if (available && wirelessAvailable) {
            return "ACTIVE";
        }
        if (available || wirelessAvailable || lscAvailable) {
            return "FALLBACK";
        }
        return "FAILED";
    }

    public String detectedVersion() {
        return detectGregTechModVersion();
    }

    public String healthDetail() {
        if (available && wirelessAvailable) {
            return "GT5U IGregTechTileEntity & WirelessNetworkManager resolved (lsc="
                + lscAvailable + ", extendedPower=" + (fLEUt != null) + ")";
        }
        if (available) {
            return "Partial GT5U reflection: IGregTechTileEntity resolved, WirelessNetworkManager unavailable (lsc="
                + lscAvailable + ", extendedPower=" + (fLEUt != null) + ")";
        }
        if (wirelessAvailable || lscAvailable) {
            return "Partial GT5U reflection: IGregTechTileEntity unavailable (wireless="
                + wirelessAvailable + ", lsc=" + lscAvailable + ")";
        }
        return "GregTech 5U classes not detected; running FallbackGtWorldBridge";
    }

    boolean isLsc(Object mte) {
        if (mte == null) return false;
        if (clsLsc != null && clsLsc.isInstance(mte)) return true;
        return mte.getClass().getName().contains("LapotronicSuperCapacitor");
    }

    boolean isBatteryBuffer(Object mte) {
        if (mte == null || isLsc(mte)) return false;
        return mte.getClass().getName().contains("BatteryBuffer");
    }

    boolean isAeTile(Object te) {
        if (te == null) return false;
        if (clsAeGridHost != null && clsAeGridHost.isInstance(te)) return true;
        if (clsAePartHost != null && clsAePartHost.isInstance(te)) return true;
        String cn = te.getClass().getName();
        return cn.startsWith("appeng.") || cn.startsWith("com.glodblock.github.") || cn.startsWith("thaumicenergistics.");
    }

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static Method findMethod(Class<?> primary, Class<?> fallback, String name, Class<?>... params) {
        Method m = findMethodInHierarchy(primary, name, params);
        if (m != null) return m;
        return findMethodInHierarchy(fallback, name, params);
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) return null;
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null) return null;
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }
}
