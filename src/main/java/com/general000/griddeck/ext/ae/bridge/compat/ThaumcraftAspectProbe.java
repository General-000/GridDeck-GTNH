package com.general000.griddeck.ext.ae.bridge.compat;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.general000.griddeck.ext.ae.service.AeGuard;

/**
 * Pure-reflection Thaumcraft 4 Aspect metadata probe (vanilla GTNH 2.9.0 compatible).
 * Loads {@code thaumcraft.api.aspects.Aspect.aspects} lazily and gracefully degrades if Thaumcraft is absent.
 */
public final class ThaumcraftAspectProbe {

    /**
     * Pure-Java metadata DTO for a single Thaumcraft Aspect.
     */
    public static final class AspectInfo {
        public final String tag;
        public final String colorHex;
        public final boolean primal;
        public final String[] components;
        public final String localizedName;

        public AspectInfo(String tag, String colorHex, boolean primal, String[] components, String localizedName) {
            this.tag = tag != null ? tag : "";
            this.colorHex = (colorHex != null && !colorHex.isEmpty()) ? colorHex : "#8866cc";
            this.primal = primal;
            this.components = components != null ? components : new String[0];
            this.localizedName = (localizedName != null && !localizedName.isEmpty()) ? localizedName : this.tag;
        }
    }

    /**
     * Lookup abstraction so services and unit tests can resolve Aspect metadata without requiring Thaumcraft on the classpath.
     */
    public interface AspectLookup {
        boolean isAvailable();

        AspectInfo resolve(String tagOrHint);
    }

    public static final AspectLookup INSTANCE = new AspectLookup() {
        @Override
        public boolean isAvailable() {
            return ThaumcraftAspectProbe.isAvailable();
        }

        @Override
        public AspectInfo resolve(String tagOrHint) {
            return ThaumcraftAspectProbe.resolveAspect(tagOrHint);
        }
    };

    private static volatile boolean probed = false;
    private static volatile boolean available = false;
    private static volatile Map<String, AspectInfo> aspectsByTag = Collections.emptyMap();
    private static volatile Map<String, AspectInfo> aspectsByName = Collections.emptyMap();

    private ThaumcraftAspectProbe() {}

    public static boolean isAvailable() {
        ensureProbed();
        return available;
    }

    public static Map<String, AspectInfo> getAllAspects() {
        ensureProbed();
        return aspectsByTag;
    }

    public static AspectInfo getByTag(String tag) {
        if (tag == null || tag.trim().isEmpty()) {
            return null;
        }
        ensureProbed();
        return aspectsByTag.get(tag.trim().toLowerCase(Locale.ROOT));
    }

    /**
     * Resolves aspect metadata from an exact tag, unlocalized key, registry name, or display name hint
     * (e.g. {@code "ignis"}, {@code "essentia:aspect.ignis@0"}, {@code "Ignis Essentia"}).
     */
    public static AspectInfo resolveAspect(String tagOrHint) {
        if (tagOrHint == null || tagOrHint.trim().isEmpty()) {
            return null;
        }
        ensureProbed();
        if (!available || aspectsByTag.isEmpty()) {
            return null;
        }
        String raw = tagOrHint.trim().toLowerCase(Locale.ROOT);
        AspectInfo direct = aspectsByTag.get(raw);
        if (direct != null) {
            return direct;
        }
        AspectInfo byName = aspectsByName.get(raw);
        if (byName != null) {
            return byName;
        }

        // Strip common Essentia/Aspect prefixes & suffixes
        String cleaned = raw;
        int hash = cleaned.indexOf('#');
        if (hash >= 0) cleaned = cleaned.substring(0, hash);
        int at = cleaned.indexOf('@');
        if (at >= 0) cleaned = cleaned.substring(0, at);
        cleaned = cleaned.replace("essentia:", "")
            .replace("aspect:", "")
            .replace("aspect.", "")
            .replace("essentia.", "")
            .replace("gaseous ", "")
            .replace(" essentia", "")
            .replace("源质", "")
            .trim();
        direct = aspectsByTag.get(cleaned);
        if (direct != null) {
            return direct;
        }
        byName = aspectsByName.get(cleaned);
        if (byName != null) {
            return byName;
        }

        // Token fallback: scan alphanumeric segments for a known aspect tag
        String[] tokens = cleaned.split("[^a-z0-9]+");
        for (int i = tokens.length - 1; i >= 0; i--) {
            String tok = tokens[i];
            if (tok.isEmpty()) continue;
            AspectInfo hit = aspectsByTag.get(tok);
            if (hit != null) {
                return hit;
            }
            hit = aspectsByName.get(tok);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    /**
     * Best-effort extraction of an aspect tag name from a stack hint when Thaumcraft is absent or aspect is unrecognized.
     */
    public static String inferFallbackTag(String displayName, String enName, String regName) {
        String candidate = (enName != null && !enName.trim().isEmpty()) ? enName
            : ((displayName != null && !displayName.trim().isEmpty()) ? displayName : regName);
        if (candidate == null) {
            return "unknown";
        }
        String s = candidate.trim().toLowerCase(Locale.ROOT);
        s = s.replace("gaseous ", "").replace(" essentia", "").replace("源质", "").trim();
        int colon = s.lastIndexOf(':');
        if (colon >= 0 && colon + 1 < s.length()) {
            s = s.substring(colon + 1);
        }
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < s.length()) {
            s = s.substring(dot + 1);
        }
        return s.isEmpty() ? "unknown" : s;
    }

    private static void ensureProbed() {
        if (probed) {
            return;
        }
        synchronized (ThaumcraftAspectProbe.class) {
            if (probed) {
                return;
            }
            try {
                Class<?> aspectCls = Class.forName("thaumcraft.api.aspects.Aspect");
                Field aspectsField = aspectCls.getField("aspects");
                Object rawMapObj = aspectsField.get(null);
                if (!(rawMapObj instanceof Map)) {
                    probed = true;
                    return;
                }
                Method getTag = aspectCls.getMethod("getTag");
                Method getColor = aspectCls.getMethod("getColor");
                Method isPrimal = aspectCls.getMethod("isPrimal");
                Method getComponents = aspectCls.getMethod("getComponents");
                Method getName = aspectCls.getMethod("getName");

                Map<String, AspectInfo> byTag = new LinkedHashMap<String, AspectInfo>();
                Map<String, AspectInfo> byName = new LinkedHashMap<String, AspectInfo>();

                Map<?, ?> rawMap = (Map<?, ?>) rawMapObj;
                for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
                    Object aspectObj = entry.getValue();
                    if (aspectObj == null) continue;
                    try {
                        String tag = asString(getTag.invoke(aspectObj));
                        if (tag.isEmpty() && entry.getKey() != null) {
                            tag = String.valueOf(entry.getKey());
                        }
                        if (tag.isEmpty()) continue;

                        int color = 0x8866CC;
                        Object colorObj = getColor.invoke(aspectObj);
                        if (colorObj instanceof Number) {
                            color = ((Number) colorObj).intValue();
                        }
                        String colorHex = String.format(Locale.ROOT, "#%06x", Integer.valueOf(color & 0xFFFFFF));

                        boolean primal = Boolean.TRUE.equals(isPrimal.invoke(aspectObj));
                        String[] components = extractComponents(getComponents.invoke(aspectObj), getTag);
                        String locName = asString(getName.invoke(aspectObj));
                        if (locName.isEmpty()) {
                            locName = tag;
                        }

                        AspectInfo info = new AspectInfo(tag, colorHex, primal, components, locName);
                        byTag.put(tag.toLowerCase(Locale.ROOT), info);
                        byName.put(locName.toLowerCase(Locale.ROOT), info);
                    } catch (Throwable t) {
                        AeGuard.warnOnce("tc.aspectEntry", "Failed inspecting Thaumcraft Aspect entry", t);
                    }
                }

                if (!byTag.isEmpty()) {
                    aspectsByTag = Collections.unmodifiableMap(byTag);
                    aspectsByName = Collections.unmodifiableMap(byName);
                    available = true;
                }
            } catch (Throwable t) {
                AeGuard.rethrowIfFatal(t);
                available = false;
            } finally {
                probed = true;
            }
        }
    }

    private static String[] extractComponents(Object compObj, Method getTag) {
        if (compObj == null || !compObj.getClass().isArray()) {
            return new String[0];
        }
        int len = Array.getLength(compObj);
        if (len <= 0) {
            return new String[0];
        }
        List<String> list = new ArrayList<String>(len);
        for (int i = 0; i < len; i++) {
            Object item = Array.get(compObj, i);
            if (item == null) continue;
            try {
                String t = asString(getTag.invoke(item));
                if (!t.isEmpty()) {
                    list.add(t);
                }
            } catch (Throwable t) {
                AeGuard.warnOnce("tc.aspectComp", "Failed reading Thaumcraft Aspect component tag", t);
            }
        }
        return list.toArray(new String[list.size()]);
    }

    private static String asString(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
