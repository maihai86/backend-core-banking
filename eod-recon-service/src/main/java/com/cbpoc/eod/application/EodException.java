package com.cbpoc.eod.application;

/** The run stopped for a known reason. Running it again is always safe. */
public class EodException extends RuntimeException {

    private final String errorCode;

    public EodException(String errorCode, String detail) {
        super(detail);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
