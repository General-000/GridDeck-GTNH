package com.general000.griddeck.core;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.Test;

import com.general000.griddeck.core.config.CoreConfig;
import com.general000.griddeck.core.spi.ParamDescriptor;
import com.general000.griddeck.core.spi.ScaleLevel;
import com.general000.griddeck.core.spi.TierLevel;
import com.general000.griddeck.core.tier.ServerLimits;
import com.general000.griddeck.core.tier.TierGovernor;

public class TierGovernorTest {

    @Test
    public void clampsMaxTierAndCustomParamRanges() {
        CoreConfig cfg = new CoreConfig();
        cfg.serverLimits = new ServerLimits(TierLevel.L2, 524288, 2.0D, 64);
        TierGovernor gov = new TierGovernor(cfg);

        gov.registerParams("example", Arrays.asList(
            ParamDescriptor.builder("pushMs", "周期", ParamDescriptor.ParamType.INT)
                .presets(4000, 1500, 500).range(500, 10000).build(),
            ParamDescriptor.builder("hz", "频率", ParamDescriptor.ParamType.FLOAT)
                .presets(1.0D, 4.0D, 10.0D).range(0.5D, 10.0D).step(0.5D).build(),
            ParamDescriptor.builder("label", "标签", ParamDescriptor.ParamType.STRING)
                .presets("a", "b", "c").maxLength(5).build()));

        // Requesting L3 when server maxTier=L2 clamps to L2
        TierGovernor.ApplyResult res = gov.applySessionTier("s1", TierLevel.L3, null);
        assertEquals(TierLevel.L2, res.effectivePreset);
        assertTrue(res.clamped);
        assertEquals(Integer.valueOf(1500), gov.getEffectiveValue("s1", "example", "pushMs", Integer.class));

        // Custom overrides clamp out-of-range float & overly long string
        Map<String, Object> ov = new LinkedHashMap<String, Object>();
        ov.put("hz", Double.valueOf(99.0D));
        ov.put("label", "1234567890");
        TierGovernor.ApplyResult customRes = gov.applySessionTier(
            "s1", TierLevel.CUSTOM, Collections.singletonMap("example", ov));
        assertTrue(customRes.clamped);
        assertEquals(Double.valueOf(10.0D), gov.getEffectiveValue("s1", "example", "hz", Double.class));
        assertEquals("12345", gov.getEffectiveValue("s1", "example", "label", String.class));

        gov.reportScale("example", "hub", ScaleLevel.LARGE, TierLevel.L2, Collections.<String, Object>singletonMap("n", 5000));
        assertEquals(1, gov.getLatestScales().size());

        // Non-finite (NaN / Infinity) and unparseable numeric strings fall back safely without crashing
        Map<String, Object> badOv = new LinkedHashMap<String, Object>();
        badOv.put("hz", Double.valueOf(Double.NaN));
        badOv.put("pushMs", "not-a-number");
        TierGovernor.ApplyResult badRes = gov.applySessionTier(
            "s2", TierLevel.CUSTOM, Collections.singletonMap("example", badOv));
        assertTrue(badRes.clamped);
        assertEquals(Double.valueOf(4.0D), gov.getEffectiveValue("s2", "example", "hz", Double.class));
        assertEquals(Integer.valueOf(1500), gov.getEffectiveValue("s2", "example", "pushMs", Integer.class));

        Map<String, Object> infOv = new LinkedHashMap<String, Object>();
        infOv.put("hz", Double.valueOf(Double.POSITIVE_INFINITY));
        gov.applySessionTier("s3", TierLevel.CUSTOM, Collections.singletonMap("example", infOv));
        assertEquals(Double.valueOf(4.0D), gov.getEffectiveValue("s3", "example", "hz", Double.class));
    }
}
