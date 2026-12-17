package com.general000.griddeck.ext.rts.bridge.gt;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;

import org.apache.logging.log4j.Logger;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.general000.griddeck.ext.rts.model.RtsMachineInfo;

import cpw.mods.fml.common.registry.GameData;

/**
 * Startup-cached reflection adapter for GregTech 5 Unofficial (GTNH 2.9.0+).
 * <p>
 * Accurately separates:
 * <ul>
 *   <li>Pipes ({@code BaseMetaPipeEntity} / {@code MetaPipeEntity}): classified as {@code kind="pipe", status="pipe"},
 *       NEVER flagged as error/stopped or attributed as owned malfunctioning machines.</li>
 *   <li>Multiblock Controllers ({@code MTEMultiBlockBase} + {@code MTEExtendedPowerMultiBlockBase.lEUt}).</li>
 *   <li>Hatches ({@code MTEHatch}).</li>
 *   <li>Single-block GT machines.</li>
 * </ul>
 * Integrates cleanly with Core {@link AssetRegistry} via {@code IMetaTileEntity.getStackForm(1L)} for
 * dedicated-server localized Chinese names and 32x32 PNG icons.
 */
public final class Gt5uReflectAdapter implements GtMachineAdapter {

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

    private final GtApiProbe probe;
    private final Logger log;
    private final ConcurrentHashMap<Integer, StackDescriptor> stackDescCache = new ConcurrentHashMap<Integer, StackDescriptor>();

    Gt5uReflectAdapter(GtApiProbe probe, Logger log) {
        this.probe = probe;
        this.log = log;
    }

    @Override
    public boolean isAvailable() {
        return probe.available;
    }

    @Override
    public RtsMachineInfo inspect(TileEntity te, int x, int y, int z, AssetRegistry assets) {
        if (!probe.available || te == null || te.isInvalid()) {
            return null;
        }
        if (!probe.clsIGregTechTE.isInstance(te)) {
            return null;
        }

        try {
            int metaTileId = invokeInt(probe.mGetMetaTileID, te, -1);
            Object mte = invokeObj(probe.mGetMetaTileEntity, te);
            if (metaTileId < 0 || mte == null) {
                return null;
            }

            RtsMachineInfo info = new RtsMachineInfo();
            info.x = x;
            info.y = y;
            info.z = z;
            info.metaTileId = metaTileId;

            // Colorization (0..15 or -1)
            info.color = invokeByte(probe.mGetColorization, te, -1);

            // Facing
            Object facingObj = invokeObj(probe.mGetFrontFacing, te);
            info.facing = facingObj != null ? facingObj.toString() : "UNKNOWN";

            // Resolve English fallback name + Core AssetRegistry icon/localized zh_CN name
            String localName = invokeStr(probe.mGetLocalName, mte);
            String metaName = invokeStr(probe.mGetMetaName, mte);
            String fallbackName = notBlank(localName) ? localName : (notBlank(metaName) ? metaName : ("GT #" + metaTileId));
            info.enName = fallbackName;
            info.displayName = fallbackName;

            StackDescriptor sd = resolveStackDescriptor(metaTileId, mte, assets);
            if (sd != null) {
                info.iconKey = sd.iconKey;
                if (assets != null) {
                    String localized = assets.getLocalizedName(sd.iconKey);
                    if (notBlank(localized)) {
                        info.displayName = localized;
                    } else {
                        assets.requestLocalizedName(sd.iconKey, "item", sd.regName, sd.meta);
                    }
                }
            }

            // 1. Pipes (CRITICAL H06 guard: BaseMetaPipeEntity.isActive() is ALWAYS false and storedEU is ALWAYS 0!)
            boolean isPipe = (probe.clsBaseMetaPipeEntity != null && probe.clsBaseMetaPipeEntity.isInstance(te))
                || (probe.clsMetaPipeEntity != null && probe.clsMetaPipeEntity.isInstance(mte));
            if (isPipe) {
                info.kind = "pipe";
                info.status = "pipe";
                info.statusCode = 5;
                info.storedEU = "0";
                info.euCapacity = "0";
                info.eut = "0";
                info.ownerName = "";
                return info;
            }

            // 2. Classify non-pipe machine types
            boolean isMulti = probe.clsMultiBlockBase != null && probe.clsMultiBlockBase.isInstance(mte);
            boolean isHatch = !isMulti && probe.clsHatch != null && probe.clsHatch.isInstance(mte);
            info.kind = isMulti ? "multiblock" : (isHatch ? "hatch" : "machine");
            info.multiblock = isMulti;

            // Common BaseMetaTileEntity telemetry
            String owner = invokeStr(probe.mGetOwnerName, te);
            info.ownerName = owner != null ? owner : "";

            boolean active = invokeBool(probe.mIsActive, te, false);
            boolean allowedToWork = invokeBool(probe.mIsAllowedToWork, te, true);
            info.progress = Math.max(0, invokeInt(probe.mGetProgress, te, 0));
            info.maxProgress = Math.max(0, invokeInt(probe.mGetMaxProgress, te, 0));
            info.progressPct = info.maxProgress > 0
                ? Math.max(0, Math.min(100, (int) ((info.progress * 100L) / info.maxProgress)))
                : 0;

            long storedEu = invokeLong(probe.mGetStoredEU, te, 0L);
            long capEu = invokeLong(probe.mGetEUCapacity, te, 0L);
            info.storedEU = Long.toString(storedEu);
            info.euCapacity = Long.toString(capEu);

            boolean wasShutdown = invokeBool(probe.mWasShutdown, te, false);
            info.wasShutdown = wasShutdown;

            boolean criticalShutdown = false;
            Object shutReasonObj = invokeObj(probe.mGetLastShutDownReason, te);
            if (shutReasonObj != null) {
                criticalShutdown = invokeBool(probe.mShutDownWasCritical, shutReasonObj, false);
                String reasonStr = invokeStr(probe.mMsgGetDisplayString, shutReasonObj);
                if (!notBlank(reasonStr)) {
                    reasonStr = invokeStr(probe.mShutDownGetKey, shutReasonObj);
                }
                if (notBlank(reasonStr) && !"none".equalsIgnoreCase(reasonStr.trim())) {
                    info.shutDownReason = reasonStr.trim();
                }
            }

            // Multiblock-specific telemetry (mMachine, repair/ideal, errorDisplayId, lEUt/mEUt, checkRecipeResult)
            if (isMulti) {
                info.structureValid = readBoolField(probe.fMMachine, mte, false);
                info.errorDisplayId = invokeInt(probe.mGetErrorDisplayID, mte, 0);
                info.repairStatus = invokeInt(probe.mGetRepairStatus, mte, 0);
                info.idealStatus = invokeInt(probe.mGetIdealStatus, mte, 0);

                long eutVal = 0L;
                if (probe.clsExtendedPowerMulti != null
                    && probe.clsExtendedPowerMulti.isInstance(mte)
                    && probe.fLEUt != null) {
                    eutVal = readLongField(probe.fLEUt, mte, 0L);
                } else if (probe.fMEUt != null) {
                    eutVal = readIntField(probe.fMEUt, mte, 0);
                }
                info.eut = Long.toString(eutVal);

                Object checkObj = invokeObj(probe.mGetCheckRecipeResult, mte);
                if (checkObj != null) {
                    String msg = invokeStr(probe.mMsgGetDisplayString, checkObj);
                    if (notBlank(msg)) {
                        info.recipeMessage = msg.trim();
                    }
                }
            } else {
                info.structureValid = true;
                info.eut = "0";
            }

            // Accurate status determination (H06: never mark idle no-recipe machines as red error!)
            if (wasShutdown && criticalShutdown) {
                info.status = "error";
                info.statusCode = 3;
            } else if (isMulti && !info.structureValid) {
                info.status = "warning";
                info.statusCode = 2;
            } else if (isMulti && (info.errorDisplayId != 0 || (info.idealStatus > 0 && info.repairStatus < info.idealStatus))) {
                info.status = "warning";
                info.statusCode = 2;
            } else if (wasShutdown && notBlank(info.shutDownReason)) {
                info.status = "error";
                info.statusCode = 3;
            } else if (!allowedToWork) {
                info.status = "disabled";
                info.statusCode = 4;
            } else if (active) {
                info.status = "running";
                info.statusCode = 1;
            } else {
                info.status = "idle";
                info.statusCode = 0;
            }

            return info;
        } catch (Throwable t) {
            if (log != null) {
                log.debug("[ext.rts] GT5U inspect fallback at ({},{},{}): {}",
                    Integer.valueOf(x), Integer.valueOf(y), Integer.valueOf(z), t.getMessage());
            }
            return null;
        }
    }

    private StackDescriptor resolveStackDescriptor(int metaTileId, Object mte, AssetRegistry assets) {
        Integer keyId = Integer.valueOf(metaTileId);
        StackDescriptor cached = stackDescCache.get(keyId);
        if (cached != null) {
            return cached;
        }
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
            } catch (Throwable ignored) {}
        }
        String iconKey = "item:" + regName + ":" + meta;
        if (assets != null) {
            assets.registerIconDescriptor(iconKey, "item", regName, meta);
            assets.requestLocalizedName(iconKey, "item", regName, meta);
        }
        StackDescriptor desc = new StackDescriptor(iconKey, regName, meta);
        stackDescCache.putIfAbsent(keyId, desc);
        return desc;
    }

    private static Object invokeObj(Method m, Object target) {
        if (m == null || target == null) return null;
        try {
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String invokeStr(Method m, Object target) {
        Object o = invokeObj(m, target);
        return o instanceof String ? (String) o : null;
    }

    private static int invokeInt(Method m, Object target, int def) {
        Object o = invokeObj(m, target);
        return o instanceof Number ? ((Number) o).intValue() : def;
    }

    private static int invokeByte(Method m, Object target, int def) {
        Object o = invokeObj(m, target);
        return o instanceof Number ? ((Number) o).byteValue() : def;
    }

    private static long invokeLong(Method m, Object target, long def) {
        Object o = invokeObj(m, target);
        return o instanceof Number ? ((Number) o).longValue() : def;
    }

    private static boolean invokeBool(Method m, Object target, boolean def) {
        Object o = invokeObj(m, target);
        return o instanceof Boolean ? ((Boolean) o).booleanValue() : def;
    }

    private static boolean readBoolField(Field f, Object target, boolean def) {
        if (f == null || target == null) return def;
        try {
            return f.getBoolean(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int readIntField(Field f, Object target, int def) {
        if (f == null || target == null) return def;
        try {
            return f.getInt(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static long readLongField(Field f, Object target, long def) {
        if (f == null || target == null) return def;
        try {
            return f.getLong(target);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }
}
