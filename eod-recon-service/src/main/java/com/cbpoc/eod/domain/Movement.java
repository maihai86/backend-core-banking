package com.cbpoc.eod.domain;

import java.time.LocalDate;

/** Net change of an account on a value date, as frozen in the ledger. */
public record Movement(String accountCode, LocalDate valueDate, long net) {
}
