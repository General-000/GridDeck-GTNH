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

    /**
     * Translates an exact Minecraft/mod/BetterQuesting/GT5U {@code .lang} key using Core's
     * persisted server + client-synced {@code zh_CN} dictionary, or {@code null} if unavailable.
     */
    default String translate(String langKey) {
        return null;
    }

    /**
     * Returns the number of loaded {@code zh_CN} localization entries in Core.
     */
    default int translationCount() {
        return 0;
    }

    /**
     * Returns the current localization dictionary fingerprint (changes whenever client lang sync completes).
     */
    default String translationFingerprint() {
        return "";
    }
}
