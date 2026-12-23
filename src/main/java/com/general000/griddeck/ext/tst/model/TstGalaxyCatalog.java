package com.general000.griddeck.ext.tst.model;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Canonical catalog and formatting helpers for Twist Space Technology's 7 Dyson Sphere galaxies.
 */
public final class TstGalaxyCatalog {

    public static final long SAILS_PER_NODE_CAPACITY = 256L;
    private static final BigInteger BIG_SAILS_PER_NODE = BigInteger.valueOf(SAILS_PER_NODE_CAPACITY);
    private static final String[] METRIC_SUFFIXES = new String[] { "", "K", "M", "G", "T", "P", "E", "Z", "Y" };

    public static final class GalaxyMeta {

        public final String id;
        public final String nameZh;
        public final String nameEn;
        public final int order;

        public GalaxyMeta(String id, String nameZh, String nameEn, int order) {
            this.id = id;
            this.nameZh = nameZh;
            this.nameEn = nameEn;
            this.order = order;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("nameZh", nameZh);
            m.put("nameEn", nameEn);
            m.put("order", Integer.valueOf(order));
            return m;
        }
    }

    private static final List<GalaxyMeta> CANONICAL;
    private static final Map<String, GalaxyMeta> BY_NORMALIZED_KEY;

    static {
        List<GalaxyMeta> list = new ArrayList<GalaxyMeta>(7);
        list.add(new GalaxyMeta("SolarSystem", "太阳系", "Solar System", 0));
        list.add(new GalaxyMeta("Ross128", "罗斯128", "Ross 128", 1));
        list.add(new GalaxyMeta("Barnarda", "巴纳德", "Barnarda", 2));
        list.add(new GalaxyMeta("Vega", "织女星", "Vega", 3));
        list.add(new GalaxyMeta("TCeti", "天仓五", "Tau Ceti", 4));
        list.add(new GalaxyMeta("CentauriB", "半人马座B", "Alpha Centauri B", 5));
        list.add(new GalaxyMeta("AmunRa", "阿蒙拉", "Amun-Ra", 6));
        CANONICAL = Collections.unmodifiableList(list);

        Map<String, GalaxyMeta> lookup = new LinkedHashMap<String, GalaxyMeta>();
        for (int i = 0; i < list.size(); i++) {
            GalaxyMeta gm = list.get(i);
            lookup.put(normalizeKey(gm.id), gm);
            lookup.put(normalizeKey(gm.nameEn), gm);
        }
        // Defensive aliases for potential naming variations
        lookup.put("tauceti", list.get(4));
        lookup.put("alphacentaurib", list.get(5));
        lookup.put("centauri", list.get(5));
        lookup.put("barnard", list.get(2));
        lookup.put("amun", list.get(6));
        BY_NORMALIZED_KEY = Collections.unmodifiableMap(lookup);
    }

    private TstGalaxyCatalog() {}

    public static List<GalaxyMeta> canonicalGalaxies() {
        return CANONICAL;
    }

    public static List<Map<String, Object>> canonicalCatalogMaps() {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(CANONICAL.size());
        for (int i = 0; i < CANONICAL.size(); i++) {
            out.add(CANONICAL.get(i).toMap());
        }
        return out;
    }

    /**
     * Resolves a TST {@code DSP_Galaxy.name()} to canonical metadata (Chinese/English display name and sort order).
     * Unknown future galaxies are preserved cleanly without throwing.
     */
    public static GalaxyMeta resolve(String rawGalaxyName) {
        if (rawGalaxyName == null || rawGalaxyName.trim().isEmpty()) {
            return new GalaxyMeta("Unknown", "未知星系", "Unknown", 99);
        }
        String trimmed = rawGalaxyName.trim();
        GalaxyMeta known = BY_NORMALIZED_KEY.get(normalizeKey(trimmed));
        if (known != null) {
            return known;
        }
        return new GalaxyMeta(trimmed, trimmed, trimmed, 50);
    }

    /**
     * Computes theoretical solar sail capacity {@code 256 * nodes} using arbitrary-precision arithmetic.
     */
    public static BigInteger computeMaxSailCapacity(long nodes) {
        if (nodes <= 0L) {
            return BigInteger.ZERO;
        }
        return BigInteger.valueOf(nodes).multiply(BIG_SAILS_PER_NODE);
    }

    /**
     * Fallback overflow computation when TST's {@code getSolarSailToDelete()} is unavailable:
     * {@code max(0, solarSails - 256 * nodes)}.
     */
    public static long computeFallbackSailToDelete(long solarSails, long nodes) {
        if (solarSails <= 0L) {
            return 0L;
        }
        BigInteger cap = computeMaxSailCapacity(nodes);
        BigInteger diff = BigInteger.valueOf(solarSails).subtract(cap);
        if (diff.signum() <= 0) {
            return 0L;
        }
        if (diff.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
            return Long.MAX_VALUE;
        }
        return diff.longValue();
    }

    /**
     * Parses a decimal BigInteger string safely, returning {@link BigInteger#ZERO} on null or malformed input.
     */
    public static BigInteger parseBigInt(String raw) {
        if (raw == null) {
            return BigInteger.ZERO;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return BigInteger.ZERO;
        }
        try {
            return new BigInteger(s);
        } catch (NumberFormatException e) {
            return BigInteger.ZERO;
        }
    }

    /**
     * Computes percentage {@code (used / max) * 100} safely for arbitrary-precision BigInteger values,
     * clamped to {@code [0.0, 100.0]} rounded to 2 decimal places.
     */
    public static double computeUtilizationPct(BigInteger used, BigInteger max) {
        if (used == null || max == null || max.signum() <= 0 || used.signum() <= 0) {
            return 0.0D;
        }
        if (used.compareTo(max) >= 0) {
            return 100.0D;
        }
        BigDecimal pct = new BigDecimal(used)
            .multiply(BigDecimal.valueOf(100L))
            .divide(new BigDecimal(max), 2, RoundingMode.HALF_UP);
        double d = pct.doubleValue();
        if (d < 0.0D) {
            return 0.0D;
        }
        if (d > 100.0D) {
            return 100.0D;
        }
        return d;
    }

    /**
     * Formats an arbitrary-precision integer value (such as Dyson Sphere power points) into a compact human string
     * without IEEE-754 double overflow (e.g. {@code 1250000 -> "1.25 M"}, {@code 10^27 -> "1.00e27"}).
     */
    public static String formatBigNumber(BigInteger value) {
        if (value == null || value.signum() == 0) {
            return "0";
        }
        boolean neg = value.signum() < 0;
        String digits = value.abs().toString();
        if (digits.length() <= 3) {
            return neg ? ("-" + digits) : digits;
        }
        int group = (digits.length() - 1) / 3;
        if (group < METRIC_SUFFIXES.length) {
            int intLen = digits.length() - group * 3;
            String intPart = digits.substring(0, intLen);
            String fracRaw = digits.substring(intLen, Math.min(digits.length(), intLen + 2));
            String frac = stripTrailingZeros(fracRaw);
            String prefix = neg ? "-" : "";
            if (frac.isEmpty()) {
                return prefix + intPart + " " + METRIC_SUFFIXES[group];
            }
            return prefix + intPart + "." + frac + " " + METRIC_SUFFIXES[group];
        }
        int exp = digits.length() - 1;
        String mantissaFrac = digits.substring(1, Math.min(digits.length(), 3));
        return (neg ? "-" : "") + digits.charAt(0) + "." + mantissaFrac + "e" + exp;
    }

    public static String formatBigNumber(String rawDecimal) {
        return formatBigNumber(parseBigInt(rawDecimal));
    }

    private static String stripTrailingZeros(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '0') {
            end--;
        }
        return s.substring(0, end);
    }

    private static String normalizeKey(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }
}
