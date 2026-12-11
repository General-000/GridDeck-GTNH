package com.general000.griddeck.core.spi;

/**
 * Runtime lifecycle states of a GridDeck extension managed by {@code ExtensionHost}.
 */
public enum ExtensionState {
    /** Discovered via ServiceLoader before validation. */
    DISCOVERED,
    /** Terminal state: incompatible minCoreApi, invalid/duplicate id. */
    REJECTED,
    /** preInit registration completed (blocks/items/entities safely registered). */
    REGISTERED,
    /** One or more required cross-extension contracts are not yet available; auto-recovers on provide(). */
    WAITING_DEP,
    /** Disabled via configuration or runtime admin command; blocks remain registered as placeholders. */
    DISABLED,
    /** Active and serving requests/schedules normally. */
    ENABLED,
    /** Partially degraded (capability probe failure or sustained tick-budget overrun). */
    DEGRADED,
    /** Circuit breaker tripped due to repeated exceptions; all tasks/contracts suspended. */
    TRIPPED
}
