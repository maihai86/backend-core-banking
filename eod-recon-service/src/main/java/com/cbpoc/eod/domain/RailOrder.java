package com.cbpoc.eod.domain;

import java.time.LocalDate;
import java.util.UUID;

import com.cbpoc.eod.domain.StatementLine.Direction;

/** The same movement as payment-service knows it. */
public record RailOrder(UUID paymentId, Direction direction, String ref, long amount, String currency,
                        LocalDate valueDate, Status status) {

    public enum Status {
        RECEIVED, VALIDATED, IN_CLEARING, UNKNOWN_AT_RAIL, POSTED, COMPLETED, REVERSED, REJECTED;

        /** Payment will still finish this by itself. */
        boolean inProgress() {
            return this == RECEIVED || this == VALIDATED || this == IN_CLEARING || this == UNKNOWN_AT_RAIL;
        }

        /** The customer was debited, so the rail must show it sooner or later. */
        public boolean expectsStatementLine() {
            return this == IN_CLEARING || this == UNKNOWN_AT_RAIL || this == POSTED || this == COMPLETED;
        }
    }
}
