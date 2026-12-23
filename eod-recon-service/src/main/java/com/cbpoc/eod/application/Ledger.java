package com.cbpoc.eod.application;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.cbpoc.eod.domain.LedgerEntry;
import com.cbpoc.eod.domain.Movement;

/** Port to the ledger. Every call can be repeated. A definite "no" is an EodException, anything unclear any other one. */
public interface Ledger {

    /** Returns the day that is really next, also when the cut-off happened earlier. */
    LocalDate cutOff(LocalDate day, LocalDate nextDay);

    /** Self-check, snapshot, CLOSED. */
    void close(LocalDate day);

    /** One page of a CLOSED day, ordered; pass the last element to get the next page, null for the first. */
    List<Movement> movements(LocalDate day, String accountPrefix, Movement after);

    /** Returns the entry id, whether posted now or by an earlier run. */
    long post(LedgerEntry entry);

    /** Mirrors the first entry of an order. */
    void reverseOrder(long entryId, UUID transactionId, String orderRef);
}
