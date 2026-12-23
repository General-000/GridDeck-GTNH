package com.general000.griddeck.ext.addons.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.Map;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.ForgeDirection;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Pure-reflection and Forge/MC 1.7.10 lookup utilities strictly confined inside {@code ext.addons.bridge}.
 * Zero compile-time third-party mod imports (GT5U, AE2, ProgrammableHatches, MessTech, OTH).
 */
public final class AddonReflectUtil {

    static final int MAX_SCAN_TES = 20000;

    private static volatile GtTileReflect gtCache;
    private static volatile AeHostReflect aeCache;

    private AddonReflectUtil() {}

    /** Cached reflection handles for GT5U IGregTechTileEntity / IMetaTileEntity. */
    static final class GtTileReflect {
        final Class<?> clsIGregTechTE;
        final Class<?> clsIMetaTileEntity;
        final Method mGetMetaTileEntity;
        final Method mIsAllowedToWork;
        final Method mIsActive;
        final Method mDisableWorking;
        final Method mGetOwnerName;
        final Method mGetMetaTileID;
        final Method mGetLocalName;
        final Method mGetMetaName;

        GtTileReflect() {
            this.clsIGregTechTE = loadClass("gregtech.api.interfaces.tileentity.IGregTechTileEntity");
            this.clsIMetaTileEntity = loadClass("gregtech.api.interfaces.metatileentity.IMetaTileEntity");
            Class<?> baseMte = loadClass("gregtech.api.metatileentity.BaseMetaTileEntity");
            this.mGetMetaTileEntity = findMethodWithFallback(clsIGregTechTE, baseMte, "getMetaTileEntity");
            this.mIsAllowedToWork = findMethodWithFallback(clsIGregTechTE, baseMte, "isAllowedToWork");
            this.mIsActive = findMethodWithFallback(clsIGregTechTE, baseMte, "isActive");
            this.mDisableWorking = findMethodWithFallback(clsIGregTechTE, baseMte, "disableWorking");
            this.mGetOwnerName = findMethodWithFallback(clsIGregTechTE, baseMte, "getOwnerName");
            this.mGetMetaTileID = findMethodWithFallback(clsIGregTechTE, baseMte, "getMetaTileID");
            this.mGetLocalName = findMethod(clsIMetaTileEntity, "getLocalName");
            this.mGetMetaName = findMethod(clsIMetaTileEntity, "getMetaName");
        }

        boolean isAvailable() {
            return clsIGregTechTE != null && mGetMetaTileEntity != null;
        }
    }

    /** Cached reflection handles for AE2 IPartHost / IGridHost / IGrid. */
    static final class AeHostReflect {
        final Class<?> clsPartHost;
        final Method mGetPart;
        final Class<?> clsGridHost;
        final Method mGetGridNode;
        final Class<?> clsGridNode;
        final Method mGetGrid;
        final Class<?> clsGrid;
        final Method mGetCache;
        final Field fGridCaches;

        AeHostReflect() {
            this.clsPartHost = loadClass("appeng.api.parts.IPartHost");
            this.mGetPart = findMethod(clsPartHost, "getPart", ForgeDirection.class);
            this.clsGridHost = loadClass("appeng.api.networking.IGridHost");
            this.mGetGridNode = findMethod(clsGridHost, "getGridNode", ForgeDirection.class);
            this.clsGridNode = loadClass("appeng.api.networking.IGridNode");
            this.mGetGrid = findMethod(clsGridNode, "getGrid");
            this.clsGrid = loadClass("appeng.api.networking.IGrid");
            this.mGetCache = findMethod(clsGrid, "getCache", Class.class);
            Class<?> gridImpl = loadClass("appeng.me.Grid");
            this.fGridCaches = findField(gridImpl, "caches", "myCaches");
        }
    }

    static GtTileReflect gt() {
        GtTileReflect c = gtCache;
        if (c == null) {
            c = new GtTileReflect();
            gtCache = c;
        }
        return c;
    }

    static AeHostReflect ae() {
        AeHostReflect c = aeCache;
        if (c == null) {
            c = new AeHostReflect();
            aeCache = c;
        }
        return c;
    }

    /** Safe Forge mod presence check (also supports unit tests without Forge Loader initialized). */
    public static boolean isModLoaded(String modId) {
        if (modId == null || modId.trim().isEmpty()) {
            return false;
        }
        String key = modId.trim();
        try {
            if (Loader.isModLoaded(key)) {
                return true;
            }
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    if (mods.containsKey(key)) {
                        return true;
                    }
                    for (String k : mods.keySet()) {
                        if (k != null && k.equalsIgnoreCase(key)) {
                            return true;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Detects real Forge ModContainer version for a loaded mod, or {@code "not_loaded"} when absent. */
    public static String detectModVersion(String modId) {
        if (modId == null || modId.trim().isEmpty()) {
            return "not_loaded";
        }
        String key = modId.trim();
        try {
            Loader loader = Loader.instance();
            if (loader != null) {
                Map<String, ModContainer> mods = loader.getIndexedModList();
                if (mods != null) {
                    ModContainer mc = mods.get(key);
                    if (mc == null) {
                        for (Map.Entry<String, ModContainer> e : mods.entrySet()) {
                            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                                mc = e.getValue();
                                break;
                            }
                        }
                    }
                    if (mc != null) {
                        String ver = mc.getVersion();
                        if (ver != null && !ver.trim().isEmpty()) {
                            return ver.trim();
                        }
                        return "unknown";
                    }
                }
            }
        } catch (Throwable ignored) {}
        return isModLoaded(key) ? "unknown" : "not_loaded";
    }

    static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    static WorldServer[] getLoadedWorlds() {
        MinecraftServer server = getServerSafe();
        if (server == null || server.worldServers == null) {
            return new WorldServer[0];
        }
        return server.worldServers;
    }

    static WorldServer getLoadedWorld(int dim) {
        try {
            WorldServer ws = DimensionManager.getWorld(dim);
            if (ws != null) {
                return ws;
            }
        } catch (Throwable ignored) {}
        WorldServer[] worlds = getLoadedWorlds();
        for (int i = 0; i < worlds.length; i++) {
            WorldServer w = worlds[i];
            if (w != null && w.provider != null && w.provider.dimensionId == dim) {
                return w;
            }
        }
        return null;
    }

    static String getWorldDimName(WorldServer ws, int dim) {
        if (ws != null && ws.provider != null) {
            try {
                String name = ws.provider.getDimensionName();
                if (name != null && !name.trim().isEmpty()) {
                    return name.trim();
                }
            } catch (Throwable ignored) {}
        }
        if (dim == 0) {
            return "Overworld";
        }
        if (dim == -1) {
            return "Nether";
        }
        if (dim == 1) {
            return "The End";
        }
        return "DIM" + dim;
    }

    static Class<?> loadClass(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (int i = 0; i < candidates.length; i++) {
            String name = candidates[i];
            if (name == null || name.isEmpty()) {
                continue;
            }
            try {
                return Class.forName(name);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    static Method findMethodWithFallback(Class<?> primary, Class<?> fallback, String name, Class<?>... params) {
        Method m = findMethod(primary, name, params);
        if (m != null) {
            return m;
        }
        return findMethod(fallback, name, params);
    }

    static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        if (cls == null || name == null) {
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

    static Method findAnyMethod(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            Method m = findMethod(cls, names[i]);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    static Field findField(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            if (name == null) {
                continue;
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
        }
        return null;
    }

    static Object invoke(Method m, Object target, Object... args) {
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(target, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Object getField(Field f, Object target) {
        if (f == null) {
            return null;
        }
        try {
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean asBool(Object v, boolean def) {
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        if (v instanceof Number) {
            return ((Number) v).intValue() != 0;
        }
        if (v instanceof String) {
            String s = ((String) v).trim();
            if ("true".equalsIgnoreCase(s)) {
                return true;
            }
            if ("false".equalsIgnoreCase(s)) {
                return false;
            }
        }
        return def;
    }

    static int asInt(Object v, int def) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        if (v instanceof String) {
            try {
                return Integer.parseInt(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    static long asLong(Object v, long def) {
        if (v instanceof BigInteger) {
            BigInteger bi = (BigInteger) v;
            if (bi.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                return Long.MAX_VALUE;
            }
            if (bi.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0) {
                return Long.MIN_VALUE;
            }
            return bi.longValue();
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        if (v instanceof String) {
            try {
                return Long.parseLong(((String) v).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    static double asDouble(Object v, double def) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
        }
        if (v instanceof String) {
            try {
                double d = Double.parseDouble(((String) v).trim());
                return Double.isNaN(d) || Double.isInfinite(d) ? def : d;
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    static String asStr(Object v, String def) {
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    static double round1(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0D;
        }
        return Math.round(v * 10.0D) / 10.0D;
    }

    static double round2(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0D;
        }
        return Math.round(v * 100.0D) / 100.0D;
    }

    static String readMteDisplayName(Object mte, String fallback) {
        if (mte == null) {
            return fallback;
        }
        GtTileReflect g = gt();
        String local = asStr(invoke(g.mGetLocalName, mte), "");
        if (!local.isEmpty()) {
            return local;
        }
        String meta = asStr(invoke(g.mGetMetaName, mte), "");
        if (!meta.isEmpty()) {
            return meta;
        }
        return fallback;
    }
}
