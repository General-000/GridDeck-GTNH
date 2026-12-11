package com.general000.griddeck.core.spi;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Extension-scoped registry for self-describing display/load tier parameters.
 */
public interface TierRegistry {

    /** Registers this extension's tier parameters; frontend Custom UI renders strictly from these. */
    void registerParams(List<ParamDescriptor> descriptors);

    /** Returns the currently effective (clamped) parameter value for a given WS session. */
    <T> T getEffectiveValue(String sessionId, String paramKey, Class<T> type);

    /** Registers a callback invoked when a session changes its tier or custom overrides. */
    void onSessionTierChanged(BiConsumer<String, Map<String, Object>> listener);
}
