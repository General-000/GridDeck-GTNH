package com.general000.griddeck.core.tier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.scheduler.CoreScheduler;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.spi.TierRegistry;

/**
 * Core-level tier governance framework:
 * - Zero hardcoded business parameters (extensions register their own {@link ParamDescriptor} lists)
 * - Enforces server-admin {@link ServerLimits} hard caps (clamping preset & numeric ranges)
 * - Default tier is L2 when no extension reports scale or before a session customizes
 * - Stores latest extension-reported scale metrics for frontend display
 */
public final class TierGovernor {

    public static final class SessionTierState {
        public TierLevel preset = TierLevel.L2;
        public final Map<String, Map<String, Object>> extOverrides = new ConcurrentHashMap<String, Map<String, Object>>();
    }

    public static final class ScaleSnapshot {
        public final String extId;
        public final String target;
        public final ScaleLevel level;
        public final TierLevel recommendedTier;
        public final Map<String, Object> metrics;
        public final long updatedAt;

        public ScaleSnapshot(String extId, String target, ScaleLevel level, TierLevel recommendedTier,
            Map<String, Object> metrics) {
            this.extId = extId;
            this.target = target;
            this.level = level;
            this.recommendedTier = recommendedTier;
            this.metrics = metrics == null ? Collections.<String, Object>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, Object>(metrics));
            this.updatedAt = System.currentTimeMillis();
        }
    }

    public static final class ApplyResult {
        public final TierLevel effectivePreset;
        public final boolean clamped;
        public final Map<String, Map<String, Object>> effectiveParams;

        public ApplyResult(TierLevel effectivePreset, boolean clamped,
            Map<String, Map<String, Object>> effectiveParams) {
            this.effectivePreset = effectivePreset;
            this.clamped = clamped;
            this.effectiveParams = effectiveParams;
        }
    }

    private final CoreConfig config;
    private final Map<String, List<ParamDescriptor>> paramsByExt = new ConcurrentHashMap<String, List<ParamDescriptor>>();
    private final Map<String, CopyOnWriteArrayList<BiConsumer<String, Map<String, Object>>>> listenersByExt = new ConcurrentHashMap<String, CopyOnWriteArrayList<BiConsumer<String, Map<String, Object>>>>();
    private final Map<String, SessionTierState> sessionStates = new ConcurrentHashMap<String, SessionTierState>();
    private final Map<String, ScaleSnapshot> latestScales = new ConcurrentHashMap<String, ScaleSnapshot>();

    private volatile java.util.function.Consumer<ScaleSnapshot> scaleBroadcastSink;
    private volatile CoreScheduler.ExtensionFaultSink faultSink;

    public TierGovernor(CoreConfig config) {
        this.config = config;
    }

    public void setScaleBroadcastSink(java.util.function.Consumer<ScaleSnapshot> sink) {
        this.scaleBroadcastSink = sink;
    }

    public void setFaultSink(CoreScheduler.ExtensionFaultSink faultSink) {
        this.faultSink = faultSink;
    }

    public void registerParams(String extId, List<ParamDescriptor> descriptors) {
        if (descriptors == null) {
            paramsByExt.remove(extId);
            return;
        }
        paramsByExt.put(extId, Collections.unmodifiableList(new ArrayList<ParamDescriptor>(descriptors)));
    }

    public void clearForExtension(String extId) {
        paramsByExt.remove(extId);
        listenersByExt.remove(extId);
        for (String key : new ArrayList<String>(latestScales.keySet())) {
            if (key.startsWith(extId + ":")) {
                latestScales.remove(key);
            }
        }
    }

    public void removeSession(String sessionId) {
        if (sessionId != null) {
            sessionStates.remove(sessionId);
        }
    }

    public List<ParamDescriptor> getParamsForExtension(String extId) {
        List<ParamDescriptor> list = paramsByExt.get(extId);
        return list == null ? Collections.<ParamDescriptor>emptyList() : list;
    }

    public List<Map<String, Object>> describeParamsForHello(String extId) {
        List<ParamDescriptor> list = getParamsForExtension(extId);
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>(list.size());
        for (ParamDescriptor d : list) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("key", d.key);
            m.put("label", d.label);
            m.put("type", d.type.name());
            m.put("l1Value", d.l1Value);
            m.put("l2Value", d.l2Value);
            m.put("l3Value", d.l3Value);
            if (d.min != null) m.put("min", d.min);
            if (d.max != null) m.put("max", d.max);
            if (d.step != null) m.put("step", d.step);
            if (!d.options.isEmpty()) m.put("options", d.options);
            if (d.maxLength != null) m.put("maxLength", d.maxLength);
            out.add(m);
        }
        return out;
    }

    public ApplyResult applySessionTier(String sessionId, TierLevel requestedPreset,
        Map<String, Map<String, Object>> requestedOverrides) {
        TierLevel maxTier = config.serverLimits.maxTier;
        TierLevel preset = requestedPreset == null ? TierLevel.L2 : requestedPreset;
        boolean clamped = false;

        TierLevel effectivePreset = preset;
        if (preset != TierLevel.CUSTOM && preset.rank() > maxTier.rank()) {
            effectivePreset = maxTier;
            clamped = true;
        }

        SessionTierState st = sessionStates.computeIfAbsent(sessionId, k -> new SessionTierState());
        st.preset = effectivePreset;
        st.extOverrides.clear();

        if (effectivePreset == TierLevel.CUSTOM && requestedOverrides != null) {
            for (Map.Entry<String, Map<String, Object>> extEntry : requestedOverrides.entrySet()) {
                String extId = extEntry.getKey();
                Map<String, Object> rawMap = extEntry.getValue();
                if (rawMap == null) continue;
                Map<String, Object> clean = new LinkedHashMap<String, Object>();
                List<ParamDescriptor> descs = getParamsForExtension(extId);
                for (ParamDescriptor d : descs) {
                    if (!rawMap.containsKey(d.key)) continue;
                    Object val = rawMap.get(d.key);
                    Object clampedVal = sanitizeAndClamp(d, val, maxTier);
                    if (val != null && !val.equals(clampedVal)) {
                        clamped = true;
                    }
                    clean.put(d.key, clampedVal);
                }
                st.extOverrides.put(extId, clean);
            }
        }

        Map<String, Map<String, Object>> effectiveAll = computeEffectiveParamsForSession(sessionId);

        // Notify registered extension listeners
        for (Map.Entry<String, Map<String, Object>> e : effectiveAll.entrySet()) {
            CopyOnWriteArrayList<BiConsumer<String, Map<String, Object>>> listeners = listenersByExt.get(e.getKey());
            if (listeners != null) {
                for (BiConsumer<String, Map<String, Object>> l : listeners) {
                    try {
                        l.accept(sessionId, e.getValue());
                    } catch (Throwable t) {
                        if (t instanceof VirtualMachineError) {
                            throw (VirtualMachineError) t;
                        }
                        CoreScheduler.ExtensionFaultSink sink = faultSink;
                        if (sink != null) {
                            sink.onExtensionException(e.getKey(), "tierListener", t);
                        }
                    }
                }
            }
        }

        return new ApplyResult(effectivePreset, clamped, effectiveAll);
    }

    public Map<String, Map<String, Object>> computeEffectiveParamsForSession(String sessionId) {
        SessionTierState st = sessionStates.get(sessionId);
        TierLevel preset = st == null ? TierLevel.L2 : st.preset;
        TierLevel maxTier = config.serverLimits.maxTier;
        if (preset != TierLevel.CUSTOM && preset.rank() > maxTier.rank()) {
            preset = maxTier;
        }

        Map<String, Map<String, Object>> out = new LinkedHashMap<String, Map<String, Object>>();
        for (Map.Entry<String, List<ParamDescriptor>> e : paramsByExt.entrySet()) {
            String extId = e.getKey();
            Map<String, Object> overrides = st == null ? null : st.extOverrides.get(extId);
            Map<String, Object> extVals = new LinkedHashMap<String, Object>();
            for (ParamDescriptor d : e.getValue()) {
                Object base = d.valueForPreset(preset == TierLevel.CUSTOM ? maxTier : preset);
                if (preset == TierLevel.CUSTOM && overrides != null && overrides.containsKey(d.key)) {
                    extVals.put(d.key, overrides.get(d.key));
                } else {
                    extVals.put(d.key, base);
                }
            }
            out.put(extId, extVals);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public <T> T getEffectiveValue(String sessionId, String extId, String paramKey, Class<T> type) {
        Map<String, Map<String, Object>> all = computeEffectiveParamsForSession(sessionId);
        Map<String, Object> ext = all.get(extId);
        if (ext == null || !ext.containsKey(paramKey)) {
            return null;
        }
        Object v = ext.get(paramKey);
        if (v == null) {
            return null;
        }
        if (type.isInstance(v)) {
            return type.cast(v);
        }
        if (type == Integer.class && v instanceof Number) {
            return (T) Integer.valueOf(((Number) v).intValue());
        }
        if (type == Double.class && v instanceof Number) {
            return (T) Double.valueOf(((Number) v).doubleValue());
        }
        if (type == Float.class && v instanceof Number) {
            return (T) Float.valueOf(((Number) v).floatValue());
        }
        if (type == Boolean.class) {
            return (T) Boolean.valueOf(String.valueOf(v));
        }
        if (type == String.class) {
            return (T) String.valueOf(v);
        }
        return null;
    }

    public void reportScale(String extId, String target, ScaleLevel level, TierLevel recommendedTier,
        Map<String, Object> metrics) {
        if (extId == null || target == null) {
            return;
        }
        ScaleSnapshot snap = new ScaleSnapshot(
            extId,
            target,
            level == null ? ScaleLevel.MEDIUM : level,
            recommendedTier == null ? TierLevel.L2 : recommendedTier,
            metrics);
        latestScales.put(extId + ":" + target, snap);
        java.util.function.Consumer<ScaleSnapshot> sink = scaleBroadcastSink;
        if (sink != null) {
            sink.accept(snap);
        }
    }

    public List<ScaleSnapshot> getLatestScales() {
        return new ArrayList<ScaleSnapshot>(latestScales.values());
    }

    public TierRegistry scoped(final String extId) {
        return new TierRegistry() {
            @Override
            public void registerParams(List<ParamDescriptor> descriptors) {
                TierGovernor.this.registerParams(extId, descriptors);
            }

            @Override
            public <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type) {
                return TierGovernor.this.getEffectiveValue(sessionId, extId, paramKey, type);
            }

            @Override
            public void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener) {
                if (listener != null) {
                    listenersByExt
                        .computeIfAbsent(extId, k -> new CopyOnWriteArrayList<BiConsumer<String, Map<String, Object>>>())
                        .add(listener);
                }
            }
        };
    }

    private Object sanitizeAndClamp(ParamDescriptor d, Object raw, TierLevel maxTier) {
        if (raw == null) {
            return d.valueForPreset(maxTier);
        }
        switch (d.type) {
            case INT: {
                double num;
                try {
                    num = raw instanceof Number ? ((Number) raw).doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
                } catch (NumberFormatException e) {
                    return d.valueForPreset(maxTier);
                }
                if (!Double.isFinite(num)) {
                    return d.valueForPreset(maxTier);
                }
                if (d.min != null) num = Math.max(d.min.doubleValue(), num);
                if (d.max != null) num = Math.min(d.max.doubleValue(), num);
                return Integer.valueOf((int) Math.round(num));
            }
            case FLOAT: {
                double num;
                try {
                    num = raw instanceof Number ? ((Number) raw).doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
                } catch (NumberFormatException e) {
                    return d.valueForPreset(maxTier);
                }
                if (!Double.isFinite(num)) {
                    return d.valueForPreset(maxTier);
                }
                if (d.min != null) num = Math.max(d.min.doubleValue(), num);
                if (d.max != null) num = Math.min(d.max.doubleValue(), num);
                return Double.valueOf(num);
            }
            case BOOL:
                return raw instanceof Boolean ? raw : Boolean.valueOf(String.valueOf(raw));
            case STRING: {
                String s = String.valueOf(raw);
                if (d.maxLength != null && s.length() > d.maxLength.intValue()) {
                    s = s.substring(0, d.maxLength.intValue());
                }
                return s;
            }
            case ENUM: {
                String s = String.valueOf(raw);
                return d.options.isEmpty() || d.options.contains(s) ? s : d.valueForPreset(maxTier);
            }
            case MULTI_SELECT: {
                if (raw instanceof List) {
                    List<String> valid = new ArrayList<String>();
                    for (Object item : (List<?>) raw) {
                        String s = String.valueOf(item);
                        if (d.options.isEmpty() || d.options.contains(s)) {
                            valid.add(s);
                        }
                    }
                    return valid;
                }
                return d.valueForPreset(maxTier);
            }
            default:
                return raw;
        }
    }
}
