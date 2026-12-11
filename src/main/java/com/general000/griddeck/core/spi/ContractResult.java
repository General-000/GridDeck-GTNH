package com.general000.griddeck.core.spi;

/**
 * Standardized outcome wrapper returned by cross-extension contract invocations.
 */
public final class ContractResult {

    private final boolean ok;
    private final Object data;
    private final String errorCode;
    private final String errorMessage;

    private ContractResult(boolean ok, Object data, String errorCode, String errorMessage) {
        this.ok = ok;
        this.data = data;
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
    }

    public static ContractResult ok(Object data) {
        return new ContractResult(true, data, null, null);
    }

    public static ContractResult error(String errorCode, String errorMessage) {
        return new ContractResult(false, null, errorCode, errorMessage);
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
}
