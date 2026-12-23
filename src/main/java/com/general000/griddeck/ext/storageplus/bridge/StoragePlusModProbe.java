package com.general000.griddeck.ext.storageplus.bridge;

import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChunkCoordinates;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidStack;

import com.general000.griddeck.core.spi.AssetRegistry;
import com.mojang.authlib.GameProfile;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;
import cpw.mods.fml.common.registry.GameData;

/**
 * Shared Forge mod presence/version probe, Minecraft 1.7.10 runtime lookup, and pure-reflection
 * utilities for {@code ext.storage_plus}. Zero compile-time third-party mod imports.
 */
public final class StoragePlusModProbe {

    public static final String MOD_FUNCTIONALSTORAGE = "functionalstorage";
    public static final String MOD_AE2PATTERNGEN = "ae2patterngen";
    public static final String MOD_AEINFINITYCELL = "aeinfinitycell";
    public static final String MOD_AE2THING = "ae2thing";
    public static final String MOD_WTCT = "wtct";

    public static final Set<String> ALL_REQUIRED_MODS = Collections.unmodifiableSet(
        new LinkedHashSet<String>(
            Arrays.asList(
                MOD_FUNCTIONALSTORAGE,
                MOD_AE2PATTERNGEN,
                MOD_AEINFINITYCELL,
                MOD_AE2THING,
                MOD_WTCT)));

    private static final BigInteger BIG_LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static final BigInteger BIG_LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);

    /**
     * Injectable mod presence &amp; version provider (defaults to Forge {@link Loader}, overridable in tests).
     */
    public interface ModPresence {
        boolean isModLoaded(String modId);

        String getModVersion(String modId);
    }

    private static final ModPresence FORGE_MOD_PRESENCE = new ModPresence() {
        @Override
        public boolean isModLoaded(String modId) {
            if (modId == null || modId.trim().isEmpty()) {
                return false;
            }
            try {
                return Loader.isModLoaded(modId.trim());
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public String getModVersion(String modId) {
            if (modId == null || modId.trim().isEmpty()) {
                return "not_loaded";
            }
            String clean = modId.trim();
            try {
                Loader loader = Loader.instance();
                if (loader != null) {
                    Map<String, ModContainer> mods = loader.getIndexedModList();
                    if (mods != null) {
                        ModContainer mc = mods.get(clean);
                        if (mc != null && mc.getVersion() != null && !mc.getVersion().trim().isEmpty()) {
                            return mc.getVersion().trim();
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return isModLoaded(clean) ? "unknown" : "not_loaded";
        }
    };

    private final ModPresence presence;

    public StoragePlusModProbe() {
        this(FORGE_MOD_PRESENCE);
    }

    public StoragePlusModProbe(ModPresence presence) {
        this.presence = presence != null ? presence : FORGE_MOD_PRESENCE;
    }

    public boolean isModLoaded(String modId) {
        return presence.isModLoaded(modId);
    }

    public String detectModVersion(String modId) {
        if (!presence.isModLoaded(modId)) {
            return "not_loaded";
        }
        String v = presence.getModVersion(modId);
        return (v == null || v.trim().isEmpty()) ? "unknown" : v.trim();
    }

    // ---- Reflection helpers ----

    public static Class<?> findClass(String... classNames) {
        if (classNames == null) {
            return null;
        }
        for (int i = 0; i < classNames.length; i++) {
            String name = classNames[i];
            if (name == null || name.isEmpty()) {
                continue;
            }
            try {
                return Class.forName(name);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static Method findMethod(Class<?> cls, String name, Class<?>... paramTypes) {
        if (cls == null || name == null || name.isEmpty()) {
            return null;
        }
        try {
            Method m = cls.getMethod(name, paramTypes);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static Method findMethodByNameAndArity(Class<?> cls, String name, int arity) {
        if (cls == null || name == null || name.isEmpty()) {
            return null;
        }
        try {
            Method[] pub = cls.getMethods();
            for (int i = 0; i < pub.length; i++) {
                if (name.equals(pub[i].getName()) && pub[i].getParameterTypes().length == arity) {
                    pub[i].setAccessible(true);
                    return pub[i];
                }
            }
        } catch (Throwable ignored) {}
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method[] decl = cur.getDeclaredMethods();
                for (int i = 0; i < decl.length; i++) {
                    if (name.equals(decl[i].getName()) && decl[i].getParameterTypes().length == arity) {
                        decl[i].setAccessible(true);
                        return decl[i];
                    }
                }
            } catch (Throwable ignored) {}
            cur = cur.getSuperclass();
        }
        return null;
    }

    public static Method findNoArgMethod(Class<?> cls, String... names) {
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

    public static Field findField(Class<?> cls, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            if (name == null || name.isEmpty()) {
                continue;
            }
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

    public static Object invokeNoArg(Object target, String... methodNames) {
        if (target == null || methodNames == null) {
            return null;
        }
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;
        for (int i = 0; i < methodNames.length; i++) {
            Method m = findMethod(cls, methodNames[i]);
            if (m != null) {
                try {
                    return m.invoke(receiver);
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    public static Object invokeSingleArg(Object target, String methodName, Class<?> paramType, Object arg) {
        if (target == null || methodName == null) {
            return null;
        }
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;
        Method m = findMethod(cls, methodName, paramType);
        if (m == null) {
            m = findMethodByNameAndArity(cls, methodName, 1);
        }
        if (m != null) {
            try {
                return m.invoke(receiver, arg);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static Object readField(Object target, String... fieldNames) {
        if (target == null || fieldNames == null) {
            return null;
        }
        boolean isStatic = target instanceof Class<?>;
        Class<?> cls = isStatic ? (Class<?>) target : target.getClass();
        Object receiver = isStatic ? null : target;
        Field f = findField(cls, fieldNames);
        if (f != null) {
            try {
                return f.get(receiver);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    public static Object readProp(Object target, String[] methodNames, String[] fieldNames) {
        Object v = invokeNoArg(target, methodNames);
        if (v != null) {
            return v;
        }
        return readField(target, fieldNames);
    }

    public static Object resolveSingleton(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        Object inst = invokeNoArg(cls, "getInstance", "instance", "get");
        if (inst != null) {
            return inst;
        }
        return readField(cls, "INSTANCE", "instance", "INSTANCE_SERVER");
    }

    // ---- Safe coercion helpers ----

    public static long asLong(Object v, long def) {
        if (v == null) {
            return def;
        }
        if (v instanceof BigInteger) {
            BigInteger bi = (BigInteger) v;
            if (bi.compareTo(BIG_LONG_MAX) > 0) return Long.MAX_VALUE;
            if (bi.compareTo(BIG_LONG_MIN) < 0) return Long.MIN_VALUE;
            return bi.longValue();
        }
        if (v instanceof BigDecimal) {
            return asLong(((BigDecimal) v).toBigInteger(), def);
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) return def;
            return Long.parseLong(s);
        } catch (Throwable ignored) {
            return def;
        }
    }

    public static int asInt(Object v, int def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            String s = String.valueOf(v).trim();
            if (s.isEmpty()) return def;
            return Integer.parseInt(s);
        } catch (Throwable ignored) {
            return def;
        }
    }

    public static double asDouble(Object v, double def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? def : d;
        }
        try {
            double d = Double.parseDouble(String.valueOf(v).trim());
            return (Double.isNaN(d) || Double.isInfinite(d)) ? def : d;
        } catch (Throwable ignored) {
            return def;
        }
    }

    public static boolean asBool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        if (v instanceof Number) {
            return ((Number) v).longValue() != 0L;
        }
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) return false;
        return def;
    }

    public static String asString(Object v, String def) {
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    public static int sizeOf(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return Math.max(0, ((Number) v).intValue());
        }
        if (v instanceof Collection) {
            return ((Collection<?>) v).size();
        }
        if (v instanceof Map) {
            return ((Map<?, ?>) v).size();
        }
        if (v.getClass().isArray()) {
            return Array.getLength(v);
        }
        Object sz = invokeNoArg(v, "size", "getSize", "count", "getCount", "length");
        if (sz instanceof Number) {
            return Math.max(0, ((Number) sz).intValue());
        }
        return 0;
    }

    public static double computeFillPct(long amount, long capacity) {
        if (capacity <= 0L || amount <= 0L) {
            return 0.0D;
        }
        if (amount >= capacity) {
            return 100.0D;
        }
        double pct = ((double) amount * 100.0D) / (double) capacity;
        return Math.round(pct * 100.0D) / 100.0D;
    }

    public static String stripColor(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\u00A7' && i + 1 < raw.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }

    // ---- Minecraft 1.7.10 Runtime Helpers ----

    public static MinecraftServer getServerSafe() {
        try {
            return MinecraftServer.getServer();
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static WorldServer getLoadedWorld(int dim) {
        try {
            WorldServer ws = DimensionManager.getWorld(dim);
            if (ws != null) {
                return ws;
            }
        } catch (Throwable ignored) {}
        MinecraftServer srv = getServerSafe();
        if (srv != null && srv.worldServers != null) {
            for (int i = 0; i < srv.worldServers.length; i++) {
                WorldServer ws = srv.worldServers[i];
                if (ws != null && ws.provider != null && ws.provider.dimensionId == dim) {
                    return ws;
                }
            }
        }
        return null;
    }

    public static WorldServer getOverworldSafe() {
        WorldServer ws = getLoadedWorld(0);
        if (ws != null) {
            return ws;
        }
        MinecraftServer srv = getServerSafe();
        if (srv != null && srv.worldServers != null) {
            for (int i = 0; i < srv.worldServers.length; i++) {
                if (srv.worldServers[i] != null) {
                    return srv.worldServers[i];
                }
            }
        }
        return null;
    }

    public static File resolveWorldDir() {
        try {
            WorldServer ws = getOverworldSafe();
            if (ws != null && ws.getSaveHandler() != null) {
                File dir = ws.getSaveHandler().getWorldDirectory();
                if (dir != null) {
                    return dir;
                }
            }
        } catch (Throwable ignored) {}
        try {
            File root = DimensionManager.getCurrentSaveRootDirectory();
            if (root != null) {
                return root;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static File resolveWorldDataDir() {
        File worldDir = resolveWorldDir();
        return worldDir != null ? new File(worldDir, "data") : null;
    }

    @SuppressWarnings("unchecked")
    public static EntityPlayerMP findOnlinePlayer(String username) {
        if (username == null || username.trim().isEmpty()) {
            return null;
        }
        MinecraftServer srv = getServerSafe();
        if (srv == null || srv.getConfigurationManager() == null) {
            return null;
        }
        String target = username.trim();
        try {
            List<?> players = srv.getConfigurationManager().playerEntityList;
            if (players != null) {
                for (int i = 0; i < players.size(); i++) {
                    Object o = players.get(i);
                    if (o instanceof EntityPlayerMP) {
                        EntityPlayerMP p = (EntityPlayerMP) o;
                        if (target.equalsIgnoreCase(p.getCommandSenderName())) {
                            return p;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static UUID resolvePlayerUuid(String usernameOrUuid) {
        if (usernameOrUuid == null || usernameOrUuid.trim().isEmpty()) {
            return null;
        }
        String clean = usernameOrUuid.trim();
        try {
            return UUID.fromString(clean);
        } catch (IllegalArgumentException ignored) {}

        EntityPlayerMP online = findOnlinePlayer(clean);
        if (online != null && online.getUniqueID() != null) {
            return online.getUniqueID();
        }
        MinecraftServer srv = getServerSafe();
        if (srv != null) {
            try {
                if (srv.func_152358_ax() != null) {
                    GameProfile gp = srv.func_152358_ax().func_152655_a(clean);
                    if (gp != null && gp.getId() != null) {
                        return gp.getId();
                    }
                }
            } catch (Throwable ignored) {}
        }
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + clean).getBytes(StandardCharsets.UTF_8));
    }

    public static String describeItemStack(Object obj, AssetRegistry assets) {
        if (obj == null) {
            return "";
        }
        if (obj instanceof ItemStack) {
            ItemStack st = (ItemStack) obj;
            Item item = st.getItem();
            if (item == null) {
                return "";
            }
            try {
                String rn = GameData.getItemRegistry().getNameForObject(item);
                if (assets != null && rn != null && !rn.isEmpty()) {
                    int meta = st.getItemDamage();
                    String key = "item:" + rn + ":" + meta;
                    String loc = assets.getLocalizedName(key);
                    if (loc != null && !loc.trim().isEmpty()) {
                        return stripColor(loc);
                    }
                    assets.requestLocalizedName(key, "item", rn, meta);
                }
            } catch (Throwable ignored) {}
            try {
                String dn = st.getDisplayName();
                if (dn != null && !dn.trim().isEmpty()) {
                    return stripColor(dn);
                }
            } catch (Throwable ignored) {}
            try {
                String un = st.getUnlocalizedName();
                if (un != null && !un.trim().isEmpty()) {
                    return stripColor(un);
                }
            } catch (Throwable ignored) {}
            try {
                String rn = GameData.getItemRegistry().getNameForObject(item);
                if (rn != null && !rn.isEmpty()) {
                    return rn + "@" + st.getItemDamage();
                }
            } catch (Throwable ignored) {}
            return item.getClass().getSimpleName();
        }
        // Fallback for AE2 IAEItemStack or wrapper objects
        Object unwrapped = invokeNoArg(obj, "getItemStack", "getStack", "copy");
        if (unwrapped instanceof ItemStack) {
            return describeItemStack(unwrapped, assets);
        }
        Object name = invokeNoArg(obj, "getDisplayName", "getLocalizedName", "getName");
        if (name != null) {
            return stripColor(String.valueOf(name));
        }
        return stripColor(String.valueOf(obj));
    }

    public static String describeFluidStack(Object obj, AssetRegistry assets) {
        if (obj == null) {
            return "";
        }
        if (obj instanceof FluidStack) {
            FluidStack fs = (FluidStack) obj;
            Fluid f = fs.getFluid();
            if (f != null && assets != null && f.getName() != null && !f.getName().isEmpty()) {
                String key = "fluid:" + f.getName();
                String loc = assets.getLocalizedName(key);
                if (loc != null && !loc.trim().isEmpty()) {
                    return stripColor(loc);
                }
                assets.requestLocalizedName(key, "fluid", f.getName(), 0);
            }
            try {
                String loc = fs.getLocalizedName();
                if (loc != null && !loc.trim().isEmpty()) {
                    return stripColor(loc);
                }
            } catch (Throwable ignored) {}
            if (f != null && f.getName() != null) {
                return f.getName();
            }
            return "";
        }
        Object unwrapped = invokeNoArg(obj, "getFluidStack", "getFluid", "asFluidStack");
        if (unwrapped instanceof FluidStack) {
            return describeFluidStack(unwrapped, assets);
        }
        if (unwrapped instanceof Fluid) {
            Fluid f = (Fluid) unwrapped;
            try {
                String loc = f.getLocalizedName(new FluidStack(f, 1000));
                if (loc != null && !loc.trim().isEmpty()) {
                    return stripColor(loc);
                }
            } catch (Throwable ignored) {}
            return f.getName() != null ? f.getName() : "";
        }
        Object name = invokeNoArg(obj, "getLocalizedName", "getDisplayName", "getName");
        return name != null ? stripColor(String.valueOf(name)) : stripColor(String.valueOf(obj));
    }

    public static String describeAspect(Object obj) {
        if (obj == null) {
            return "";
        }
        Object unwrapped = invokeNoArg(obj, "getAspect", "aspect");
        Object target = unwrapped != null ? unwrapped : obj;
        Object name = invokeNoArg(target, "getName", "getLocalizedDescription", "getTag");
        if (name != null) {
            String s = stripColor(String.valueOf(name));
            if (!s.isEmpty()) {
                return s;
            }
        }
        Object tag = readField(target, "tag", "name");
        if (tag != null) {
            return stripColor(String.valueOf(tag));
        }
        return stripColor(String.valueOf(target));
    }

    public static Map<String, Object> extractCoordMap(Object posObj, int defaultDim) {
        if (posObj == null) {
            return null;
        }
        if (posObj instanceof TileEntity) {
            TileEntity te = (TileEntity) posObj;
            int dim = defaultDim;
            if (te.getWorldObj() != null && te.getWorldObj().provider != null) {
                dim = te.getWorldObj().provider.dimensionId;
            }
            return coordMap(dim, te.xCoord, te.yCoord, te.zCoord);
        }
        if (posObj instanceof ChunkCoordinates) {
            ChunkCoordinates cc = (ChunkCoordinates) posObj;
            return coordMap(defaultDim, cc.posX, cc.posY, cc.posZ);
        }
        if (posObj instanceof NBTTagCompound) {
            NBTTagCompound tag = (NBTTagCompound) posObj;
            int x = tag.hasKey("x") ? tag.getInteger("x") : tag.getInteger("X");
            int y = tag.hasKey("y") ? tag.getInteger("y") : tag.getInteger("Y");
            int z = tag.hasKey("z") ? tag.getInteger("z") : tag.getInteger("Z");
            int dim = tag.hasKey("dim") ? tag.getInteger("dim")
                : (tag.hasKey("dimension") ? tag.getInteger("dimension") : defaultDim);
            return coordMap(dim, x, y, z);
        }
        if (posObj instanceof int[]) {
            int[] arr = (int[]) posObj;
            if (arr.length >= 4) {
                return coordMap(arr[0], arr[1], arr[2], arr[3]);
            }
            if (arr.length == 3) {
                return coordMap(defaultDim, arr[0], arr[1], arr[2]);
            }
            return null;
        }
        Object xObj = readProp(posObj, new String[] { "getX", "x", "getPosX" }, new String[] { "x", "xCoord", "posX", "X" });
        Object yObj = readProp(posObj, new String[] { "getY", "y", "getPosY" }, new String[] { "y", "yCoord", "posY", "Y" });
        Object zObj = readProp(posObj, new String[] { "getZ", "z", "getPosZ" }, new String[] { "z", "zCoord", "posZ", "Z" });
        if (xObj == null || yObj == null || zObj == null) {
            // Try nested coord object (e.g., getLocation(), getPos(), getDimensionalCoord())
            Object nested = invokeNoArg(posObj, "getLocation", "getPos", "getCoord", "getDimensionalCoord");
            if (nested != null && nested != posObj) {
                return extractCoordMap(nested, defaultDim);
            }
            return null;
        }
        int dim = defaultDim;
        Object dimObj = readProp(
            posObj,
            new String[] { "getDimension", "getDimensionId", "getDim", "dim" },
            new String[] { "dim", "dimId", "dimension", "dimensionId" });
        if (dimObj instanceof Number) {
            dim = ((Number) dimObj).intValue();
        } else {
            Object wObj = invokeNoArg(posObj, "getWorld", "getWorldObj");
            if (wObj instanceof World) {
                World w = (World) wObj;
                if (w.provider != null) {
                    dim = w.provider.dimensionId;
                }
            }
        }
        return coordMap(dim, asInt(xObj, 0), asInt(yObj, 0), asInt(zObj, 0));
    }

    public static Map<String, Object> coordMap(int dim, int x, int y, int z) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("dim", Integer.valueOf(dim));
        m.put("x", Integer.valueOf(x));
        m.put("y", Integer.valueOf(y));
        m.put("z", Integer.valueOf(z));
        return m;
    }

    public static boolean isClassOrSuperName(Class<?> cls, String pkgPrefix, String simpleSuffix) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            String name = cur.getName();
            if (name.startsWith(pkgPrefix) && name.endsWith(simpleSuffix)) {
                return true;
            }
            cur = cur.getSuperclass();
        }
        return false;
    }
}
