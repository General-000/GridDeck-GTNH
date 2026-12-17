package com.general000.griddeck.core.spi;

/**
 * Host-constructed invocation context passed to {@link ContextContractHandler}.
 * {@link #callerExtId()} is supplied directly by GridDeck Core's scoped {@link ContractRegistry}
 * and cannot be spoofed by caller payloads.
 */
public final class ContractCallContext {

    private final String callerExtId;
    private final String contractKey;
    private final boolean mainSyncShortcut;

    public ContractCallContext(String callerExtId, String contractKey, boolean mainSyncShortcut) {
        this.callerExtId = callerExtId == null ? "" : callerExtId;
        this.contractKey = contractKey == null ? "" : contractKey;
        this.mainSyncShortcut = mainSyncShortcut;
    }

    /** Host-verified calling extension ID (e.g. {@code "vehicle"}, {@code "example"}). */
    public String callerExtId() {
        return callerExtId;
    }

    /** Full contract key invoked (e.g. {@code "rts.anchor.v1"}). */
    public String contractKey() {
        return contractKey;
    }

    /** True if invoked via {@link ContractRegistry#callOnMainSync(String, Object)}. */
    public boolean isMainSyncShortcut() {
        return mainSyncShortcut;
    }
}
