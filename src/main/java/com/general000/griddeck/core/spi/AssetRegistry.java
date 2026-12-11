package com.general000.griddeck.core.spi;

/**
 * Extension-facing handle to Core's 32x32 PNG icon cache and client-synced localized display name cache.
 */
public interface AssetRegistry {

    void registerIconDescriptor(String key, String kind, String regName, int meta);

    boolean hasCachedIcon(String key);

    /**
     * Returns the client-synced localized display name (e.g. zh_CN on a dedicated server) for {@code key},
     * or {@code null} if not cached yet.
     */
    default String getLocalizedName(String key) {
        return null;
    }

    /**
     * Queues a lightweight non-GL name lookup on any connected client if not already cached.
     */
    default void requestLocalizedName(String key, String kind, String regName, int meta) {}
}
