package com.general000.griddeck.ext.rts.bridge.gt;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.apache.logging.log4j.Logger;

/**
 * Startup-cached reflection probe for GregTech 5 Unofficial (GTNH 2.9.0+).
 * Caches every class, method, and field handle once during {@code onEnable()} so runtime inspection incurs
 * zero reflection lookup overhead and zero compile-time transitive dependencies.
 */
public final class GtApiProbe {

    final boolean available;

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
    final Method mGetFrontFacing;
    final Method mGetColorization;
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
    final Method mIsMuffled;
    final Method mSetMuffler;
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
    final Method mGetErrorDisplayID;
    final Method mGetRepairStatus;
    final Method mGetIdealStatus;
    final Method mGetCheckRecipeResult;
    final Method mMultiSetMuffled;
    final Method mSupportsBatchMode;
    final Method mIsBatchModeEnabled;
    final Method mSetBatchMode;
    final Method mSupportsModeSwitch;
    final Method mGetMachineMode;
    final Method mNextMachineMode;
    final Method mSupportsVoidProtection;
    final Method mGetVoidingMode;
    final Method mCheckStructure;
    final Method mFixAllIssues;

    // CheckRecipeResult / ShutDownReason / IMachineMessage handles
    final Method mCheckWasSuccessful;
    final Method mMsgGetDisplayString;
    final Method mShutDownWasCritical;
    final Method mShutDownGetKey;

    private GtApiProbe(Logger log) {
        Class<?> igt = loadClass("gregtech.api.interfaces.tileentity.IGregTechTileEntity");
        Class<?> imte = loadClass("gregtech.api.interfaces.metatileentity.IMetaTileEntity");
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
            this.mGetFrontFacing = null;
            this.mGetColorization = null;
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
            this.mIsMuffled = null;
            this.mSetMuffler = null;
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
            this.mGetErrorDisplayID = null;
            this.mGetRepairStatus = null;
            this.mGetIdealStatus = null;
            this.mGetCheckRecipeResult = null;
            this.mMultiSetMuffled = null;
            this.mSupportsBatchMode = null;
            this.mIsBatchModeEnabled = null;
            this.mSetBatchMode = null;
            this.mSupportsModeSwitch = null;
            this.mGetMachineMode = null;
            this.mNextMachineMode = null;
            this.mSupportsVoidProtection = null;
            this.mGetVoidingMode = null;
            this.mCheckStructure = null;
            this.mFixAllIssues = null;
            this.mCheckWasSuccessful = null;
            this.mMsgGetDisplayString = null;
            this.mShutDownWasCritical = null;
            this.mShutDownGetKey = null;
            return;
        }

        Class<?> baseMte = loadClass("gregtech.api.metatileentity.BaseMetaTileEntity");
        this.clsIGregTechTE = igt;
        this.clsBaseMetaPipeEntity = loadClass("gregtech.api.metatileentity.BaseMetaPipeEntity");
        this.clsMetaPipeEntity = loadClass("gregtech.api.metatileentity.MetaPipeEntity");
        this.clsMultiBlockBase = loadClass("gregtech.api.metatileentity.implementations.MTEMultiBlockBase");
        this.clsExtendedPowerMulti = loadClass("gregtech.api.metatileentity.implementations.MTEExtendedPowerMultiBlockBase");
        this.clsHatch = loadClass("gregtech.api.metatileentity.implementations.MTEHatch");

        this.mGetMetaTileID = findMethod(igt, baseMte, "getMetaTileID");
        this.mGetMetaTileEntity = findMethod(igt, baseMte, "getMetaTileEntity");
        this.mGetOwnerName = findMethod(igt, baseMte, "getOwnerName");
        this.mGetFrontFacing = findMethod(igt, baseMte, "getFrontFacing");
        this.mGetColorization = findMethod(igt, baseMte, "getColorization");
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
        this.mIsMuffled = findMethod(igt, baseMte, "isMuffled");
        this.mSetMuffler = findMethod(baseMte, igt, "setMuffler", boolean.class);
        this.mPrivateAccess = findMethod(igt, baseMte, "privateAccess");

        this.mGetLocalName = findMethod(imte, null, "getLocalName");
        this.mGetMetaName = findMethod(imte, null, "getMetaName");
        this.mGetStackForm = findMethod(imte, null, "getStackForm", long.class);

        this.fMMachine = findField(clsMultiBlockBase, "mMachine");
        this.fMEUt = findField(clsMultiBlockBase, "mEUt");
        this.fLEUt = findField(clsExtendedPowerMulti, "lEUt");
        this.fHasMaintChecks = findField(clsMultiBlockBase, "hasMaintenanceChecks");
        this.fMWrench = findField(clsMultiBlockBase, "mWrench");
        this.fMScrewdriver = findField(clsMultiBlockBase, "mScrewdriver");
        this.fMSoftMallet = findField(clsMultiBlockBase, "mSoftMallet");
        this.fMHardHammer = findField(clsMultiBlockBase, "mHardHammer");
        this.fMSolderingTool = findField(clsMultiBlockBase, "mSolderingTool");
        this.fMCrowbar = findField(clsMultiBlockBase, "mCrowbar");
        this.mGetErrorDisplayID = findMethod(clsMultiBlockBase, null, "getErrorDisplayID");
        this.mGetRepairStatus = findMethod(clsMultiBlockBase, null, "getRepairStatus");
        this.mGetIdealStatus = findMethod(clsMultiBlockBase, null, "getIdealStatus");
        this.mGetCheckRecipeResult = findMethod(clsMultiBlockBase, null, "getCheckRecipeResult");
        this.mMultiSetMuffled = findMethod(clsMultiBlockBase, null, "setMuffled", boolean.class);
        this.mSupportsBatchMode = findMethod(clsMultiBlockBase, null, "supportsBatchMode");
        this.mIsBatchModeEnabled = findMethod(clsMultiBlockBase, null, "isBatchModeEnabled");
        this.mSetBatchMode = findMethod(clsMultiBlockBase, null, "setBatchMode", boolean.class);
        this.mSupportsModeSwitch = findMethod(clsMultiBlockBase, null, "supportsMachineModeSwitch");
        this.mGetMachineMode = findMethod(clsMultiBlockBase, null, "getMachineMode");
        this.mNextMachineMode = findMethod(clsMultiBlockBase, null, "nextMachineMode");
        this.mSupportsVoidProtection = findMethod(clsMultiBlockBase, null, "supportsVoidProtection");
        this.mGetVoidingMode = findMethod(clsMultiBlockBase, null, "getVoidingMode");
        this.mCheckStructure = findMethod(clsMultiBlockBase, null, "checkStructure", boolean.class, igt);
        this.mFixAllIssues = findMethod(clsMultiBlockBase, null, "fixAllIssues");

        Class<?> clsCheckResult = loadClass("gregtech.api.recipe.check.CheckRecipeResult");
        Class<?> clsMsg = loadClass("gregtech.api.util.IMachineMessage");
        Class<?> clsShutdown = loadClass("gregtech.api.util.shutdown.ShutDownReason");

        this.mCheckWasSuccessful = findMethod(clsCheckResult, null, "wasSuccessful");
        this.mMsgGetDisplayString = findMethod(clsMsg, clsCheckResult, "getDisplayString");
        this.mShutDownWasCritical = findMethod(clsShutdown, null, "wasCritical");
        this.mShutDownGetKey = findMethod(clsShutdown, null, "getKey");

        this.available = (mGetMetaTileID != null && mGetMetaTileEntity != null);
        if (log != null) {
            log.info("[ext.rts] GT5U reflection probe: available={}, extendedPower={}, pipeClass={}",
                Boolean.valueOf(this.available),
                Boolean.valueOf(this.fLEUt != null),
                Boolean.valueOf(this.clsBaseMetaPipeEntity != null));
        }
    }

    public static GtMachineAdapter createAdapter(Logger log) {
        GtApiProbe probe = new GtApiProbe(log);
        if (probe.available) {
            return new Gt5uReflectAdapter(probe, log);
        }
        return new FallbackGtAdapter();
    }

    private static Class<?> loadClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> primary, Class<?> fallback, String name, Class<?>... params) {
        if (primary != null) {
            try {
                Method m = primary.getMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
        }
        if (fallback != null) {
            try {
                Method m = fallback.getMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        if (cls == null) return null;
        try {
            Field f = cls.getField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {}
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
