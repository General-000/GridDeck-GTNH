package com.general000.griddeck.core.spi;

import java.util.concurrent.CompletableFuture;

/**
 * Provider-side handler for a versioned cross-extension contract ({@code <extId>.<name>.v<version>}).
 */
public interface ContractHandler {

    /**
     * Executes the contract request.
     * If registered with {@link ExecutionMode#MAIN_THREAD}, this method is invoked on the server main thread
     * and should return an already-completed future without blocking.
     * If registered with {@link ExecutionMode#ASYNC}, this method is invoked on Core's async pool and may
     * return a future completed asynchronously (e.g. from a Minecraft callback).
     */
    CompletableFuture<ContractResult> handle(Object payload) throws Exception;
}
