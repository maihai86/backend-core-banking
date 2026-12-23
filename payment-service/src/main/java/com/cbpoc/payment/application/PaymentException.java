package com.cbpoc.payment.application;

/** A request that ends without a final order. */
public class PaymentException extends RuntimeException {

    public enum Reason {
        INVALID_REQUEST, DEBTOR_NOT_FOUND, CREDITOR_NOT_FOUND, PAYMENT_NOT_FOUND, IDEMPOTENCY_KEY_REUSED, IN_PROGRESS, OUTCOME_UNKNOWN
    }

    private final Reason reason;

    public PaymentException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public PaymentException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
