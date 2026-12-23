package com.cbpoc.ledger.domain;

import java.time.LocalDate;

/** Net change of one account on one value date, positive = the balance grew. */
public record ValueDateMovement(String accountCode, LocalDate valueDate, long net) {
}
