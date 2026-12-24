package com.general000.griddeck.core.util;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Type-safe JSON parameter extraction helpers for GridDeck Core and extensions.
 * Every primitive accessor strictly verifies {@link JsonElement#isJsonPrimitive()} so adversarial
 * payloads passing {@code {}} or {@code []} in primitive fields never throw {@link UnsupportedOperationException}
 * or {@link NumberFormatException}.
 */
public final class JsonParams {

    private JsonParams() {}

    public static JsonObject asObj(JsonElement el) {
        return (el != null && el.isJsonObject()) ? el.getAsJsonObject() : new JsonObject();
    }

    public static JsonArray asArray(JsonElement el) {
        return (el != null && el.isJsonArray()) ? el.getAsJsonArray() : new JsonArray();
    }

    public static String str(JsonObject obj, String key) {
        JsonPrimitive p = primitive(obj, key);
        return p == null ? null : p.getAsString();
    }

    public static String strOrDefault(JsonObject obj, String key, String defaultValue) {
        String v = str(obj, key);
        return v != null ? v : defaultValue;
    }

    public static String strNonEmpty(JsonObject obj, String key, String defaultValue) {
        String v = str(obj, key);
        return (v != null && !v.trim().isEmpty()) ? v.trim() : defaultValue;
    }

    public static String strNonEmpty(JsonObject obj, String key) {
        String v = str(obj, key);
        if (v == null || v.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少必填参数: " + key);
        }
        return v.trim();
    }

    public static int intVal(JsonObject obj, String key) {
        return intVal(obj, key, 0);
    }

    public static int intVal(JsonObject obj, String key, int defaultValue) {
        Integer v = optInt(obj, key);
        return v != null ? v.intValue() : defaultValue;
    }

    public static long longVal(JsonObject obj, String key) {
        return longVal(obj, key, 0L);
    }

    public static long longVal(JsonObject obj, String key, long defaultValue) {
        Long v = optLong(obj, key);
        return v != null ? v.longValue() : defaultValue;
    }

    public static double doubleVal(JsonObject obj, String key) {
        return doubleVal(obj, key, 0.0D);
    }

    public static double doubleVal(JsonObject obj, String key, double defaultValue) {
        Double v = optDouble(obj, key);
        return v != null ? v.doubleValue() : defaultValue;
    }

    public static boolean boolVal(JsonObject obj, String key) {
        return boolVal(obj, key, false);
    }

    public static boolean boolVal(JsonObject obj, String key, boolean defaultValue) {
        Boolean v = optBool(obj, key);
        return v != null ? v.booleanValue() : defaultValue;
    }

    public static Integer optInt(JsonObject obj, String key) {
        JsonPrimitive p = primitive(obj, key);
        if (p == null) {
            return null;
        }
        try {
            if (p.isNumber()) {
                double d = p.getAsDouble();
                if (!Double.isFinite(d) || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                    return null;
                }
                return Integer.valueOf((int) d);
            }
            if (p.isString()) {
                String s = p.getAsString().trim();
                if (s.isEmpty()) {
                    return null;
                }
                return Integer.valueOf(Integer.parseInt(s));
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    public static Long optLong(JsonObject obj, String key) {
        JsonPrimitive p = primitive(obj, key);
        if (p == null) {
            return null;
        }
        try {
            if (p.isNumber()) {
                return Long.valueOf(p.getAsLong());
            }
            if (p.isString()) {
                String s = p.getAsString().trim();
                if (s.isEmpty()) {
                    return null;
                }
                return Long.valueOf(Long.parseLong(s));
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    public static Double optDouble(JsonObject obj, String key) {
        JsonPrimitive p = primitive(obj, key);
        if (p == null) {
            return null;
        }
        try {
            double d;
            if (p.isNumber()) {
                d = p.getAsDouble();
            } else if (p.isString()) {
                String s = p.getAsString().trim();
                if (s.isEmpty()) {
                    return null;
                }
                d = Double.parseDouble(s);
            } else {
                return null;
            }
            return Double.isFinite(d) ? Double.valueOf(d) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static Boolean optBool(JsonObject obj, String key) {
        JsonPrimitive p = primitive(obj, key);
        if (p == null) {
            return null;
        }
        if (p.isBoolean()) {
            return Boolean.valueOf(p.getAsBoolean());
        }
        if (p.isString()) {
            String s = p.getAsString().trim();
            if ("true".equalsIgnoreCase(s)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s)) {
                return Boolean.FALSE;
            }
            return null;
        }
        if (p.isNumber()) {
            return Boolean.valueOf(p.getAsInt() != 0);
        }
        return null;
    }

    public static List<String> strList(JsonObject obj, String key) {
        List<String> out = new ArrayList<String>();
        if (obj == null || key == null || !obj.has(key)) {
            return out;
        }
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonArray()) {
            return out;
        }
        JsonArray arr = el.getAsJsonArray();
        for (int i = 0; i < arr.size(); i++) {
            JsonElement item = arr.get(i);
            if (item != null && item.isJsonPrimitive()) {
                out.add(item.getAsString());
            }
        }
        return out;
    }

    private static JsonPrimitive primitive(JsonObject obj, String key) {
        if (obj == null || key == null || !obj.has(key)) {
            return null;
        }
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        return el.getAsJsonPrimitive();
    }
}
