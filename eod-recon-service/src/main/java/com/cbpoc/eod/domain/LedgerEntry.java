package com.cbpoc.eod.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** A balanced entry as POST /ledger/entries takes it. */
public record LedgerEntry(UUID transactionId, String entryType, String orderRef, LocalDate valueDate, List<Line> lines) {

    public record Line(String accountCode, String side, long amount, String currency) {
    }
}
