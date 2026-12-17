package com.general000.griddeck.core.spi;

import java.util.concurrent.CompletableFuture;

/**
 * Decoupled cross-extension contract bus.
 * Extensions never import each other's Java packages; all collaboration occurs via versioned contracts.
 */
public interface ContractRegistry {

    /**
     * Registers a contract under key {@code <extId>.<name>.v<version>}.
     * On successful registration, Core automatically re-evaluates all {@link ExtensionState#WAITING_DEP}
     * extensions and activates any whose requirements are now satisfied.
     */
    void provide(String name, int version, ExecutionMode mode, ContractHandler handler);

    /**
     * Registers a contract receiving host-verified caller identity via {@link ContractCallContext}
     * on both asynchronous {@link #call(String, Object, long)} and synchronous {@link #callOnMainSync(String, Object)} paths.
     * Added in Core API v2 as a {@code default} method for full backward compatibility.
     */
    default void provideWithContext(String name, int version, ExecutionMode mode, ContextContractHandler handler) {
        provide(name, version, mode, payload -> handler.handle(new ContractCallContext("", name, false), payload));
    }

    /**
     * Returns {@code true} if the given contract key is currently registered by an active extension.
     */
    boolean isAvailable(String contractKey);

    /**
     * Primary asynchronous invocation entry point.
     * - Safe to call from any thread without blocking the Minecraft main thread;
     * - Enforces {@code timeoutMs} via Core's timer, completing with {@code ContractResult.error("timeout", ...)};
     * - Returns {@code ContractResult.error("extension_unavailable", ...)} immediately when absent/tripped.
     */
    CompletableFuture<ContractResult> call(String contractKey, Object payload, long timeoutMs);

    /**
     * Fast synchronous read shortcut restricted strictly to callers already on the Minecraft server main thread.
     * - Only permits contracts declared with {@link ExecutionMode#MAIN_THREAD};
     * - Throws {@link IllegalStateException} if called off the main thread or targeting an {@link ExecutionMode#ASYNC} contract;
     * - Tracks a thread-local {@code inMainSyncCall} guard and immediately throws
     *   {@code IllegalStateException("nested callOnMainSync is not allowed")} on re-entrant/nested calls.
     */
    ContractResult callOnMainSync(String contractKey, Object payload);
}
