package com.cbpoc.ledger.application;

/** Rolls back the posting transaction and asks post() to retry (bounded). */
class RetrySignal extends RuntimeException {
    RetrySignal(String message) {
        super(message, null, false, false);
    }
}
