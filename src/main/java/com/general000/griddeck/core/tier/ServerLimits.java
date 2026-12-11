package com.general000.griddeck.core.tier;

import java.util.LinkedHashMap;
import java.util.Map;

import com.general000.griddeck.core.spi.TierLevel;

/**
 * Server-admin hard guardrails advertised in {@code hello.serverLimits} and enforced server-side.
 */
public final class ServerLimits {

    public final TierLevel maxTier;
    public final int maxBytesPerSecPerSession;
    public final double maxTickBudgetMs;
    public final int maxSubscriptionsPerSession;

    public ServerLimits(TierLevel maxTier, int maxBytesPerSecPerSession, double maxTickBudgetMs,
        int maxSubscriptionsPerSession) {
        this.maxTier = maxTier == null ? TierLevel.L3 : maxTier;
        this.maxBytesPerSecPerSession = Math.max(16384, maxBytesPerSecPerSession);
        this.maxTickBudgetMs = Math.max(0.5D, maxTickBudgetMs);
        this.maxSubscriptionsPerSession = Math.max(4, Math.min(1024, maxSubscriptionsPerSession));
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("maxTier", maxTier.name());
        m.put("maxBytesPerSecPerSession", Integer.valueOf(maxBytesPerSecPerSession));
        m.put("maxTickBudgetMs", Double.valueOf(maxTickBudgetMs));
        m.put("maxSubscriptionsPerSession", Integer.valueOf(maxSubscriptionsPerSession));
        return m;
    }
}
