package com.cbpoc.eod.domain;

import java.time.LocalDate;

/** One movement as the other side reports it. ref: the bank's own reference for IN, our end-to-end id for OUT. */
public record StatementLine(String ref, Direction direction, long amount, String currency, LocalDate valueDate) {

    public enum Direction {
        IN, OUT
    }
}
