package com.general000.griddeck.core.spi;

/**
 * Extension-facing handle to Core's 32x32 PNG icon asset cache.
 */
public interface AssetRegistry {

    void registerIconDescriptor(String key, String kind, String regName, int meta);

    boolean hasCachedIcon(String key);
}
