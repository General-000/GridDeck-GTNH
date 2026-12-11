package com.general000.griddeck.core.spi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Self-describing tier parameter registered by an extension.
 * Frontend Custom tier controls are dynamically rendered strictly from these descriptors.
 */
public final class ParamDescriptor {

    public enum ParamType {
        INT,
        FLOAT,
        BOOL,
        STRING,
        ENUM,
        MULTI_SELECT
    }

    public final String key;
    public final String label;
    public final ParamType type;
    public final Object l1Value;
    public final Object l2Value;
    public final Object l3Value;
    public final Double min;
    public final Double max;
    public final Double step;
    public final List<String> options;
    public final Integer maxLength;

    private ParamDescriptor(Builder b) {
        this.key = b.key;
        this.label = b.label;
        this.type = b.type;
        this.l1Value = b.l1Value;
        this.l2Value = b.l2Value;
        this.l3Value = b.l3Value;
        this.min = b.min;
        this.max = b.max;
        this.step = b.step;
        this.options = b.options == null ? Collections.<String>emptyList()
            : Collections.unmodifiableList(new ArrayList<String>(b.options));
        this.maxLength = b.maxLength;
    }

    public Object valueForPreset(TierLevel level) {
        if (level == TierLevel.L1) {
            return l1Value;
        }
        if (level == TierLevel.L3) {
            return l3Value;
        }
        return l2Value;
    }

    public static Builder builder(String key, String label, ParamType type) {
        return new Builder(key, label, type);
    }

    public static final class Builder {
        private final String key;
        private final String label;
        private final ParamType type;
        private Object l1Value;
        private Object l2Value;
        private Object l3Value;
        private Double min;
        private Double max;
        private Double step;
        private List<String> options;
        private Integer maxLength;

        private Builder(String key, String label, ParamType type) {
            this.key = key;
            this.label = label;
            this.type = type;
        }

        public Builder presets(Object l1, Object l2, Object l3) {
            this.l1Value = l1;
            this.l2Value = l2;
            this.l3Value = l3;
            return this;
        }

        public Builder range(double min, double max) {
            this.min = Double.valueOf(min);
            this.max = Double.valueOf(max);
            return this;
        }

        public Builder step(double step) {
            this.step = Double.valueOf(step);
            return this;
        }

        public Builder options(List<String> options) {
            this.options = options;
            return this;
        }

        public Builder maxLength(int maxLength) {
            this.maxLength = Integer.valueOf(maxLength);
            return this;
        }

        public ParamDescriptor build() {
            if (key == null || key.trim().isEmpty()) {
                throw new IllegalArgumentException("ParamDescriptor key is required");
            }
            if (type == null) {
                throw new IllegalArgumentException("ParamDescriptor type is required");
            }
            return new ParamDescriptor(this);
        }
    }
}
