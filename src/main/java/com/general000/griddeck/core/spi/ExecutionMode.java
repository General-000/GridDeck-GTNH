package com.general000.griddeck.core.spi;

/**
 * Execution thread model declared by a cross-extension contract provider.
 */
public enum ExecutionMode {
    /**
     * Dispatched by Core onto the Minecraft server main thread.
     * Intended for fast, non-blocking world/state reads. Executions exceeding 50ms trigger the watchdog.
     */
    MAIN_THREAD,
    /**
     * Dispatched by Core onto the shared daemon async executor.
     * Intended for multi-tick or asynchronous operations (e.g. AE2 crafting callbacks).
     */
    ASYNC
}
