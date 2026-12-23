package com.general000.griddeck.core.spi;

import java.util.Collections;
import java.util.Set;

/**
 * Sole SPI contract implemented by every GridDeck extension.
 * Discovered via {@code META-INF/services/com.general000.griddeck.core.spi.GridDeckExtension}.
 */
public interface GridDeckExtension {

    /** Globally unique short ID matching {@code ^[a-z][a-z0-9_]{1,23}$}. */
    String id();

    String displayName();

    String version();

    /** Minimum required integer {@code GridDeckCore.API_VERSION}; rejected if Core is older. */
    default int minCoreApi() {
        return 1;
    }

    /** Whether this extension is enabled by default on a fresh config (override false for experimental extensions). */
    default boolean defaultEnabled() {
        return true;
    }

    /**
     * Optional Forge mod IDs required for this extension to activate (AND semantics by default).
     * When any required mod is missing, the extension enters {@link ExtensionState#WAITING_DEP}
     * silently without executing {@link #onEnable} or consuming tick budget.
     */
    default Set<String> requiredMods() {
        return Collections.emptySet();
    }

    /**
     * When {@code true} and {@link #requiredMods()} is non-empty, activates if ANY listed Forge mod is loaded
     * (OR semantics, useful for multi-addon combo extensions).
     */
    default boolean matchAnyRequiredMod() {
        return false;
    }

    /** Hard-required cross-extension contract keys (e.g. {@code "rts.anchor.v1"}). */
    default Set<String> requires() {
        return Collections.emptySet();
    }

    /** Soft-optional cross-extension contract keys; extension must degrade gracefully if absent. */
    default Set<String> optional() {
        return Collections.emptySet();
    }

    /**
     * Invoked strictly during Forge {@code FMLPreInitializationEvent}.
     * Always invoked even if the extension is disabled in config so blocks/items remain registered safely.
     */
    default void onRegister(RegistrationContext reg) {}

    /** Activates extension handlers, tier params, contracts, and scheduled jobs. */
    void onEnable(GridDeckContext ctx);

    /**
     * Invoked during Forge {@code FMLServerStoppingEvent} (BEFORE final world save),
     * allowing extensions to release temporary chunk tickets or flush world-scoped state cleanly.
     * Added in Core API v2 as a {@code default} method.
     */
    default void onServerStopping() {}

    /** Deactivates extension; Core also cleans up all registered handlers, tasks, contracts, and subscriptions. */
    void onDisable();

    /** Panel keys exposed to the frontend {@code panelRegistry}. */
    Set<String> providedPanels();

    /** Runtime capabilities advertised in {@code hello.capabilities}. */
    Set<String> capabilities();
}
