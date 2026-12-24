package com.general000.griddeck.ext.quest.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidStack;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure reflection probe for vanilla GTNH 2.9.0 {@code BetterQuesting-3.8.92-GTNH.jar}
 * and {@code bq_standard}. Zero compile-time imports of {@code betterquesting.*} or
 * {@code bq_standard.*}.
 */
public final class BqApiProbe {

    public boolean available;
    public String failureReason = "";

    // Core databases
    public Object questDatabaseInstance;
    public Method mQuestDbGet;
    public Method mQuestDbEntrySet;
    public Method mQuestDbKeySet;

    public Object questLineDatabaseInstance;
    public Method mLineDbOrderedEntries;
    public Method mLineDbEntrySet;
    public Method mLineDbGet;

    // Party & optional caches / sync
    public Class<?> cPartyManager;
    public Object partyManagerInstance;
    public Method mPartyGetParty;
    public Method mPartySyncQuests;
    public boolean partySyncHasBoolArg;

    public Object nameCacheInstance;
    public Method mNameCacheGetUuid;
    public Method mNameCacheGetName;

    public Method mUuidConverterDecode;

    public Method mNetQuestQuickSync;
    public Method mNetQuestSendSync;

    // NativeProps constants
    public Class<?> cPropType;
    public Object propName;
    public Object propDesc;
    public Object propMain;
    public Object propIcon;
    public Object propLogicTask;
    public Object propLogicQuest;
    public Object propRepeatTime;

    // IQuestLine & IQuestLineEntry
    public Method mLineUnlocName;
    public Method mLineUnlocDesc;
    public Method mLineEntrySet;
    public Method mLineGetProperty;
    public Method mLineEntryPosX;
    public Method mLineEntryPosY;
    public Method mLineEntrySizeX;
    public Method mLineEntrySizeY;

    // IQuest
    public Method mQuestIsUnlocked;
    public Method mQuestIsComplete;
    public Method mQuestHasClaimed;
    public Method mQuestSetComplete;
    public Method mQuestSetClaimed;
    public Method mQuestGetCompletionInfo;
    public Method mQuestSetCompletionInfo;
    public Method mQuestGetRequirements;
    public Method mQuestGetTasks;
    public Method mQuestGetRewards;
    public Method mQuestGetProperty;

    // BigItemStack
    public Class<?> cBigItemStack;
    public Method mBigStackGetBaseStack;
    public Field fBigStackSize;
    public Field fBigStackOreDict;
    public Method mBigStackGetOreDict;

    // Tasks
    public Class<?> cTaskRetrieval;
    public Field fRetrievalRequiredItems;
    public Field fRetrievalConsume;
    public Field fRetrievalIgnoreNbt;
    public Field fRetrievalPartialMatch;
    public Method mRetrievalGetProgress;
    public Method mRetrievalSetProgress;
    public Method mRetrievalSetComplete;
    public Method mRetrievalIsComplete;
    public Method mRetrievalSubmitItem;

    public Class<?> cTaskFluid;
    public Field fFluidRequiredFluids;
    public Field fFluidConsume;
    public Field fFluidIgnoreNbt;
    public Method mFluidGetProgress;
    public Method mFluidSetProgress;
    public Method mFluidSetComplete;
    public Method mFluidIsComplete;
    public Method mFluidSubmitFluid;

    public Class<?> cTaskCheckbox;
    public Method mCheckboxSetComplete;
    public Method mCheckboxIsComplete;

    // Rewards
    public Class<?> cRewardItem;
    public Field fRewardItemItems;

    public Class<?> cRewardChoice;
    public Field fRewardChoiceChoices;

    public static QuestBridge createBridge(AssetRegistry assets, Logger log) {
        BqApiProbe probe = probe(log);
        if (probe.available) {
            return new BqReflectBridge(probe, assets, log);
        }
        return new FallbackQuestBridge(probe.failureReason);
    }

    public static String detectBetterQuestingModVersion() {
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get("betterquesting");
                    if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                        return mc.getVersion().trim();
                    }
                }
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
        }
        try {
            return Loader.isModLoaded("betterquesting") ? "unknown" : "not_loaded";
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "unknown";
        }
    }

    public String healthStatus() {
        if (!available) {
            return "FAILED";
        }
        boolean hasRetrieval = cTaskRetrieval != null && mRetrievalSubmitItem != null;
        boolean hasRewards = cRewardItem != null;
        if (hasRetrieval && hasRewards) {
            return "ACTIVE";
        }
        return "FALLBACK";
    }

    public String healthDetail() {
        if (!available) {
            return failureReason != null && !failureReason.trim().isEmpty()
                ? failureReason.trim()
                : "BetterQuesting reflection probe unavailable";
        }
        boolean hasRetrieval = cTaskRetrieval != null && mRetrievalSubmitItem != null;
        boolean hasFluid = cTaskFluid != null && mFluidSubmitFluid != null;
        boolean hasCheckbox = cTaskCheckbox != null;
        boolean hasRewards = cRewardItem != null;
        boolean hasPartySync = mPartySyncQuests != null;
        return "BetterQuesting reflection ready (retrieval=" + hasRetrieval
            + ", fluid=" + hasFluid
            + ", checkbox=" + hasCheckbox
            + ", rewards=" + hasRewards
            + ", partySync=" + hasPartySync + ")";
    }

    public static BqApiProbe probe(Logger log) {
        BqApiProbe p = new BqApiProbe();
        try {
            Class<?> cQuestDb = Class.forName("betterquesting.questing.QuestDatabase");
            Class<?> cLineDb = Class.forName("betterquesting.questing.QuestLineDatabase");
            p.questDatabaseInstance = readStaticField(cQuestDb, "INSTANCE");
            p.questLineDatabaseInstance = readStaticField(cLineDb, "INSTANCE");
            if (p.questDatabaseInstance == null || p.questLineDatabaseInstance == null) {
                p.failureReason = "BetterQuesting QuestDatabase/QuestLineDatabase INSTANCE 为空";
                return p;
            }

            p.mQuestDbGet = findMethodAny(p.questDatabaseInstance.getClass(),
                new String[] { "get", "getValue" }, new Class<?>[] { UUID.class });
            if (p.mQuestDbGet == null) {
                p.mQuestDbGet = findMethodAny(p.questDatabaseInstance.getClass(),
                    new String[] { "get" }, new Class<?>[] { Object.class });
            }
            p.mQuestDbEntrySet = findMethod(p.questDatabaseInstance.getClass(), "entrySet");
            p.mQuestDbKeySet = findMethod(p.questDatabaseInstance.getClass(), "keySet");

            p.mLineDbOrderedEntries = findMethod(p.questLineDatabaseInstance.getClass(), "getOrderedEntries");
            p.mLineDbEntrySet = findMethod(p.questLineDatabaseInstance.getClass(), "entrySet");
            p.mLineDbGet = findMethodAny(p.questLineDatabaseInstance.getClass(),
                new String[] { "get", "getValue" }, new Class<?>[] { UUID.class });
            if (p.mLineDbGet == null) {
                p.mLineDbGet = findMethodAny(p.questLineDatabaseInstance.getClass(),
                    new String[] { "get" }, new Class<?>[] { Object.class });
            }

            if (p.mQuestDbGet == null || (p.mLineDbOrderedEntries == null && p.mLineDbEntrySet == null)) {
                p.failureReason = "BetterQuesting 数据库反射方法不完整";
                return p;
            }

            // NativeProps
            Class<?> cNativeProps = Class.forName("betterquesting.api.properties.NativeProps");
            p.propName = readStaticField(cNativeProps, "NAME");
            p.propDesc = readStaticField(cNativeProps, "DESC");
            p.propMain = readStaticField(cNativeProps, "MAIN");
            p.propIcon = readStaticField(cNativeProps, "ICON");
            p.propLogicTask = readStaticField(cNativeProps, "LOGIC_TASK");
            p.propLogicQuest = readStaticField(cNativeProps, "LOGIC_QUEST");
            p.propRepeatTime = readStaticField(cNativeProps, "REPEAT_TIME");

            Class<?> cPropType = tryClass("betterquesting.api.properties.IPropertyType");
            p.cPropType = cPropType;

            // IQuestLine & IQuestLineEntry
            Class<?> cIQuestLine = Class.forName("betterquesting.api.questing.IQuestLine");
            p.mLineUnlocName = findMethod(cIQuestLine, "getUnlocalisedName");
            p.mLineUnlocDesc = findMethod(cIQuestLine, "getUnlocalisedDescription");
            p.mLineEntrySet = findMethod(cIQuestLine, "entrySet");
            if (cPropType != null) {
                p.mLineGetProperty = findMethod(cIQuestLine, "getProperty", cPropType);
            }

            Class<?> cIQuestLineEntry = Class.forName("betterquesting.api.questing.IQuestLineEntry");
            p.mLineEntryPosX = findMethod(cIQuestLineEntry, "getPosX");
            p.mLineEntryPosY = findMethod(cIQuestLineEntry, "getPosY");
            p.mLineEntrySizeX = findMethod(cIQuestLineEntry, "getSizeX");
            p.mLineEntrySizeY = findMethod(cIQuestLineEntry, "getSizeY");

            // IQuest
            Class<?> cIQuest = Class.forName("betterquesting.api.questing.IQuest");
            p.mQuestIsUnlocked = findMethod(cIQuest, "isUnlocked", UUID.class);
            p.mQuestIsComplete = findMethod(cIQuest, "isComplete", UUID.class);
            p.mQuestHasClaimed = findMethod(cIQuest, "hasClaimed", UUID.class);
            p.mQuestSetComplete = findMethod(cIQuest, "setComplete", UUID.class, long.class);
            p.mQuestSetClaimed = findMethod(cIQuest, "setClaimed", UUID.class, long.class);
            p.mQuestGetCompletionInfo = findMethod(cIQuest, "getCompletionInfo", UUID.class);
            p.mQuestSetCompletionInfo = findMethod(cIQuest, "setCompletionInfo", UUID.class,
                net.minecraft.nbt.NBTTagCompound.class);
            p.mQuestGetRequirements = findMethod(cIQuest, "getRequirements");
            p.mQuestGetTasks = findMethod(cIQuest, "getTasks");
            p.mQuestGetRewards = findMethod(cIQuest, "getRewards");
            if (cPropType != null) {
                p.mQuestGetProperty = findMethod(cIQuest, "getProperty", cPropType);
            }

            // BigItemStack
            p.cBigItemStack = tryClass("betterquesting.api.utils.BigItemStack");
            if (p.cBigItemStack != null) {
                p.mBigStackGetBaseStack = findMethod(p.cBigItemStack, "getBaseStack");
                p.fBigStackSize = findField(p.cBigItemStack, "stackSize");
                p.fBigStackOreDict = findField(p.cBigItemStack, "oreDict");
                p.mBigStackGetOreDict = findMethod(p.cBigItemStack, "getOreDict");
            }

            // PartyManager
            p.cPartyManager = tryClass("betterquesting.questing.party.PartyManager");
            if (p.cPartyManager != null) {
                p.partyManagerInstance = readStaticField(p.cPartyManager, "INSTANCE");
                if (p.partyManagerInstance != null) {
                    p.mPartyGetParty = findMethod(p.partyManagerInstance.getClass(), "getParty", UUID.class);
                }
                probePartySyncMethod(p);
            }

            // Optional NameCache, UuidConverter, NetQuestSync
            Class<?> cNameCache = tryClass("betterquesting.storage.NameCache");
            if (cNameCache != null) {
                p.nameCacheInstance = readStaticField(cNameCache, "INSTANCE");
                if (p.nameCacheInstance != null) {
                    p.mNameCacheGetUuid = findMethod(p.nameCacheInstance.getClass(), "getUUID", String.class);
                    p.mNameCacheGetName = findMethod(p.nameCacheInstance.getClass(), "getName", UUID.class);
                }
            }
            Class<?> cUuidConv = tryClass("betterquesting.api.utils.UuidConverter");
            if (cUuidConv != null) {
                p.mUuidConverterDecode = findMethod(cUuidConv, "decodeUuid", String.class);
            }
            Class<?> cNetSync = tryClass("betterquesting.network.handlers.NetQuestSync");
            if (cNetSync != null) {
                p.mNetQuestQuickSync = findMethod(cNetSync, "quickSync", UUID.class, boolean.class, boolean.class);
                p.mNetQuestSendSync = findMethod(cNetSync, "sendSync",
                    EntityPlayerMP.class, Collection.class, boolean.class, boolean.class);
            }

            // Standard tasks
            p.cTaskRetrieval = tryClass("bq_standard.tasks.TaskRetrieval");
            if (p.cTaskRetrieval != null) {
                p.fRetrievalRequiredItems = findField(p.cTaskRetrieval, "requiredItems");
                p.fRetrievalConsume = findField(p.cTaskRetrieval, "consume");
                p.fRetrievalIgnoreNbt = findField(p.cTaskRetrieval, "ignoreNBT");
                p.fRetrievalPartialMatch = findField(p.cTaskRetrieval, "partialMatch");
                p.mRetrievalGetProgress = findMethod(p.cTaskRetrieval, "getUsersProgress", UUID.class);
                p.mRetrievalSetProgress = findMethodAny(p.cTaskRetrieval,
                    new String[] { "setUserProgress", "setUsersProgress" }, new Class<?>[] { UUID.class, int[].class });
                p.mRetrievalSetComplete = findMethod(p.cTaskRetrieval, "setComplete", UUID.class);
                p.mRetrievalIsComplete = findMethod(p.cTaskRetrieval, "isComplete", UUID.class);
                p.mRetrievalSubmitItem = findSubmitMethod(p.cTaskRetrieval, "submitItem", ItemStack.class);
            }

            p.cTaskFluid = tryClass("bq_standard.tasks.TaskFluid");
            if (p.cTaskFluid != null) {
                p.fFluidRequiredFluids = findField(p.cTaskFluid, "requiredFluids");
                p.fFluidConsume = findField(p.cTaskFluid, "consume");
                p.fFluidIgnoreNbt = findField(p.cTaskFluid, "ignoreNBT");
                p.mFluidGetProgress = findMethod(p.cTaskFluid, "getUsersProgress", UUID.class);
                p.mFluidSetProgress = findMethodAny(p.cTaskFluid,
                    new String[] { "setUserProgress", "setUsersProgress" }, new Class<?>[] { UUID.class, int[].class });
                p.mFluidSetComplete = findMethod(p.cTaskFluid, "setComplete", UUID.class);
                p.mFluidIsComplete = findMethod(p.cTaskFluid, "isComplete", UUID.class);
                p.mFluidSubmitFluid = findSubmitMethod(p.cTaskFluid, "submitFluid", FluidStack.class);
            }

            p.cTaskCheckbox = tryClass("bq_standard.tasks.TaskCheckbox");
            if (p.cTaskCheckbox != null) {
                p.mCheckboxSetComplete = findMethod(p.cTaskCheckbox, "setComplete", UUID.class);
                p.mCheckboxIsComplete = findMethod(p.cTaskCheckbox, "isComplete", UUID.class);
            }

            // Standard rewards
            p.cRewardItem = tryClass("bq_standard.rewards.RewardItem");
            if (p.cRewardItem != null) {
                p.fRewardItemItems = findField(p.cRewardItem, "items");
            }
            p.cRewardChoice = tryClass("bq_standard.rewards.RewardChoice");
            if (p.cRewardChoice != null) {
                p.fRewardChoiceChoices = findField(p.cRewardChoice, "choices");
            }

            p.available = true;
            if (log != null) {
                log.info("[ext.quest] BetterQuesting 反射探针就绪 (retrieval={}, fluid={}, checkbox={}, partySync={})",
                    Boolean.valueOf(p.cTaskRetrieval != null && p.mRetrievalSubmitItem != null),
                    Boolean.valueOf(p.cTaskFluid != null && p.mFluidSubmitFluid != null),
                    Boolean.valueOf(p.cTaskCheckbox != null),
                    Boolean.valueOf(p.mPartySyncQuests != null));
            }
        } catch (ClassNotFoundException cnfe) {
            p.available = false;
            p.failureReason = "未检测到 BetterQuesting 模组 (" + cnfe.getMessage() + ")";
            if (log != null) {
                log.info("[ext.quest] BetterQuesting not detected, using fallback bridge: {}", cnfe.getMessage());
            }
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            p.available = false;
            p.failureReason = "BetterQuesting 反射初始化失败: " + t.getMessage();
            if (log != null) {
                log.warn("[ext.quest] BetterQuesting reflection probe failed", t);
            }
        }
        return p;
    }

    private static void probePartySyncMethod(BqApiProbe p) {
        if (p.cPartyManager == null) return;
        Method[] methods = p.cPartyManager.getMethods();
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            if (!"SyncPartyQuests".equalsIgnoreCase(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && (pt[1] == boolean.class || pt[1] == Boolean.class)) {
                m.setAccessible(true);
                p.mPartySyncQuests = m;
                p.partySyncHasBoolArg = true;
                return;
            }
            if (pt.length == 1 && p.mPartySyncQuests == null) {
                m.setAccessible(true);
                p.mPartySyncQuests = m;
                p.partySyncHasBoolArg = false;
            }
        }
    }

    private static Method findSubmitMethod(Class<?> cls, String name, Class<?> payloadType) {
        Method direct = findMethod(cls, name, UUID.class, Map.Entry.class, payloadType);
        if (direct != null) return direct;
        for (Method m : cls.getMethods()) {
            if (!name.equals(m.getName())) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 3 && pt[0] == UUID.class && pt[2].isAssignableFrom(payloadType)) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Class<?> tryClass(String name) {
        try {
            return Class.forName(name);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    private static Object readStaticField(Class<?> cls, String fieldName) {
        Field f = findField(cls, fieldName);
        if (f == null) return null;
        try {
            return f.get(null);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
    }

    public static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    public static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) return null;
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            // Fall through to walk declared methods across superclass hierarchy.
        }
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static Method findMethodAny(Class<?> cls, String[] names, Class<?>[] params) {
        for (int i = 0; i < names.length; i++) {
            Method m = findMethod(cls, names[i], params);
            if (m != null) return m;
        }
        return null;
    }
}
