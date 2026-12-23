package com.cbpoc.payment.domain;

/** State machine of 03. There is no edge from UNKNOWN_AT_RAIL to REVERSED just because time passed. */
public enum OrderStatus {
    RECEIVED, VALIDATED, IN_CLEARING, UNKNOWN_AT_RAIL, POSTED, COMPLETED, REVERSED, REJECTED;

    /** The first ledger entry of the order has not been confirmed yet. */
    public boolean awaitsLedger() {
        return this == RECEIVED || this == VALIDATED;
    }

    /** The money sits in 2301:Outbound-Clearing until the rail gives a definite answer. */
    public boolean awaitsRail() {
        return this == IN_CLEARING || this == UNKNOWN_AT_RAIL;
    }
}
