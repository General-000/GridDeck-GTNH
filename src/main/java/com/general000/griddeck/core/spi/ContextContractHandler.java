package com.general000.griddeck.core.spi;

import java.util.concurrent.CompletableFuture;

/**
 * Context-aware contract handler receiving a host-verified {@link ContractCallContext}.
 */
@FunctionalInterface
public interface ContextContractHandler {

    CompletableFuture<ContractResult> handle(ContractCallContext callCtx, Object payload) throws Exception;
}
