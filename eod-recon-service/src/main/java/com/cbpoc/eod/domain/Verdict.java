package com.cbpoc.eod.domain;

import com.cbpoc.eod.domain.StatementLine.Direction;
import com.cbpoc.eod.domain.RailOrder.Status;

/** Compares the two stories about one movement. Tolerance is zero: 1 VND off is a break. */
public enum Verdict {

    MATCHED, WAITING, MISSING_INTERNAL, AMOUNT_MISMATCH, STATUS_MISMATCH;

    /** order is null when payment-service has never heard of the reference. */
    public static Verdict of(StatementLine line, RailOrder order) {
        if (order == null) {
            return MISSING_INTERNAL;
        }
        if (order.status().inProgress()) {
            return WAITING;
        }
        boolean moneyIn = line.direction() == Direction.IN;
        if (moneyIn && order.status() == Status.REJECTED) {
            return MISSING_INTERNAL;                     // the money is here, but nobody was credited
        }
        if (order.status() == Status.REVERSED || order.status() == Status.REJECTED) {
            return STATUS_MISMATCH;                      // the rail paid out, and the customer has the money back
        }
        return line.amount() == order.amount() && line.currency().equals(order.currency()) ? MATCHED : AMOUNT_MISMATCH;
    }
}
