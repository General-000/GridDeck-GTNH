package com.general000.griddeck.core.util;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import cpw.mods.fml.common.Loader;
import cpw.mods.fml.common.ModContainer;

/**
 * Thread-safe bounded reflection cache and Forge mod version inspector shared across GridDeck Core
 * and all extensions. Eliminates repeated reflection scans on hot server ticks while strictly
 * bounding cache cardinality and never swallowing {@link VirtualMachineError}.
 */
public final class ExtReflectUtil {

    private static final Object MISS = new Object();
    private static final int MAX_CACHED_CLASSES = 2048;
    private static final int MAX_MEMBERS_PER_CLASS = 256;
    private static final int MAX_CLASS_NAME_CACHE = 1024;

    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> MEMBER_CACHE =
        new ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>>();
    private static final ConcurrentHashMap<String, Object> CLASS_CACHE =
        new ConcurrentHashMap<String, Object>();

    private ExtReflectUtil() {}

    /**
     * Looks up a method by exact name and parameter types, walking superclasses and interfaces,
     * setting accessible, and caching both hits and misses.
     */
    public static Method findMethod(Class<?> clazz, String name, Class<?>... paramTypes) {
        if (clazz == null || name == null || name.isEmpty()) {
            return null;
        }
        Class<?>[] params = paramTypes == null ? new Class<?>[0] : paramTypes;
        String key = buildMethodKey(name, params);
        ConcurrentHashMap<String, Object> map = memberMapFor(clazz);
        Object cached = map.get(key);
        if (cached != null) {
            return cached == MISS ? null : (Method) cached;
        }

        Method resolved = resolveMethod(clazz, name, params);
        if (resolved != null) {
            try {
                resolved.setAccessible(true);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        putBoundedMember(map, key, resolved != null ? resolved : MISS);
        return resolved;
    }

    /**
     * Looks up the first matching zero-argument method from {@code names} on {@code clazz}.
     */
    public static Method findMethodAny(Class<?> clazz, String... names) {
        if (clazz == null || names == null) {
            return null;
        }
        for (String name : names) {
            if (name == null || name.isEmpty()) continue;
            Method m = findMethod(clazz, name);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    /**
     * Looks up the first matching method from {@code names} with explicit {@code paramTypes}.
     */
    public static Method findMethodAnyWithParams(Class<?> clazz, Class<?>[] paramTypes, String... names) {
        if (clazz == null || names == null) {
            return null;
        }
        for (String name : names) {
            if (name == null || name.isEmpty()) continue;
            Method m = findMethod(clazz, name, paramTypes);
            if (m != null) {
                return m;
            }
        }
        return null;
    }

    /**
     * Looks up a field by name walking {@code clazz} and all superclasses, setting accessible,
     * and caching both hits and misses.
     */
    public static Field findField(Class<?> clazz, String name) {
        if (clazz == null || name == null || name.isEmpty()) {
            return null;
        }
        String key = "F:" + name;
        ConcurrentHashMap<String, Object> map = memberMapFor(clazz);
        Object cached = map.get(key);
        if (cached != null) {
            return cached == MISS ? null : (Field) cached;
        }

        Field resolved = resolveField(clazz, name);
        if (resolved != null) {
            try {
                resolved.setAccessible(true);
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            }
        }
        putBoundedMember(map, key, resolved != null ? resolved : MISS);
        return resolved;
    }

    /**
     * Looks up the first matching field from {@code names}, walking superclasses.
     */
    public static Field findFieldAny(Class<?> clazz, String... names) {
        if (clazz == null || names == null) {
            return null;
        }
        for (String name : names) {
            if (name == null || name.isEmpty()) continue;
            Field f = findField(clazz, name);
            if (f != null) {
                return f;
            }
        }
        return null;
    }

    /**
     * Loads a class by binary name (without initializing static blocks), caching both hits and misses.
     */
    public static Class<?> loadClass(String className) {
        if (className == null || className.trim().isEmpty()) {
            return null;
        }
        String clean = className.trim();
        Object cached = CLASS_CACHE.get(clean);
        if (cached != null) {
            return cached == MISS ? null : (Class<?>) cached;
        }
        Class<?> resolved = null;
        try {
            resolved = Class.forName(clean, false, ExtReflectUtil.class.getClassLoader());
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            resolved = null;
        }
        if (CLASS_CACHE.size() >= MAX_CLASS_NAME_CACHE) {
            CLASS_CACHE.clear();
        }
        CLASS_CACHE.put(clean, resolved != null ? resolved : MISS);
        return resolved;
    }

    /**
     * Detects a Forge mod's version via {@link Loader#getIndexedModList()}, returning empty string
     * if not loaded or when running outside Forge in unit tests.
     */
    public static String detectModVersion(String modId) {
        if (modId == null || modId.trim().isEmpty()) {
            return "";
        }
        try {
            Loader loader = Loader.instance();
            if (loader == null) {
                return "";
            }
            Map<String, ModContainer> indexed = loader.getIndexedModList();
            if (indexed == null) {
                return "";
            }
            ModContainer container = indexed.get(modId.trim());
            if (container == null) {
                return "";
            }
            String ver = container.getVersion();
            return ver == null ? "" : ver.trim();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return "";
        }
    }

    public static void clearCache() {
        MEMBER_CACHE.clear();
        CLASS_CACHE.clear();
    }

    private static ConcurrentHashMap<String, Object> memberMapFor(Class<?> clazz) {
        ConcurrentHashMap<String, Object> existing = MEMBER_CACHE.get(clazz);
        if (existing != null) {
            return existing;
        }
        if (MEMBER_CACHE.size() >= MAX_CACHED_CLASSES) {
            MEMBER_CACHE.clear();
        }
        ConcurrentHashMap<String, Object> created = new ConcurrentHashMap<String, Object>();
        ConcurrentHashMap<String, Object> raced = MEMBER_CACHE.putIfAbsent(clazz, created);
        return raced != null ? raced : created;
    }

    private static void putBoundedMember(ConcurrentHashMap<String, Object> map, String key, Object val) {
        if (map.size() >= MAX_MEMBERS_PER_CLASS) {
            map.clear();
        }
        map.put(key, val);
    }

    private static Method resolveMethod(Class<?> clazz, String name, Class<?>[] params) {
        try {
            return clazz.getMethod(name, params);
        } catch (NoSuchMethodException ignored) {
            // Walk declared methods on class hierarchy for non-public methods
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
            return null;
        }
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                return null;
            }
        }
        return null;
    }

    private static Field resolveField(Class<?> clazz, String name) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            } catch (Throwable t) {
                if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                return null;
            }
        }
        return null;
    }

    private static String buildMethodKey(String name, Class<?>[] params) {
        if (params.length == 0) {
            return "M:" + name + "()";
        }
        StringBuilder sb = new StringBuilder(32);
        sb.append("M:").append(name).append('(');
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(params[i] == null ? "null" : params[i].getName());
        }
        sb.append(')');
        return sb.toString();
    }
}
