package com.general000.griddeck.core.spi;

/**
 * Standardized outcome wrapper returned by cross-extension contract invocations.
 */
public final class ContractResult {

    private final boolean ok;
    private final Object data;
    private final String errorCode;
    private final String errorMessage;
    private final boolean timedOutAfterStart;

    private ContractResult(boolean ok, Object data, String errorCode, String errorMessage, boolean timedOutAfterStart) {
        this.ok = ok;
        this.data = data;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.timedOutAfterStart = timedOutAfterStart;
    }

    public static ContractResult ok(Object data) {
        return new ContractResult(true, data, null, null, false);
    }

    public static ContractResult error(String errorCode, String errorMessage) {
        return new ContractResult(false, null, errorCode, errorMessage, false);
    }

    public static ContractResult error(String errorCode, String errorMessage, Object data) {
        return new ContractResult(false, data, errorCode, errorMessage, false);
    }

    public static ContractResult timeoutAfterStart(String errorCode, String errorMessage, Object settlementFuture) {
        return new ContractResult(false, settlementFuture, errorCode, errorMessage, true);
    }

    public boolean isOk() {
        return ok;
    }

    public Object getData() {
        return data;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public boolean isTimedOutAfterStart() {
        return timedOutAfterStart;
    }
}
