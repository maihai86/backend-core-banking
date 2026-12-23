package com.cbpoc.ledger.application;

/** Rolls back the posting transaction; post() answers Rejected(reason). */
class RejectSignal extends RuntimeException {
    RejectSignal(String reason) {
        super(reason, null, false, false);
    }
}
