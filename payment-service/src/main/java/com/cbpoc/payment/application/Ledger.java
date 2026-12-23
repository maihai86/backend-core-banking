package com.cbpoc.payment.application;

import java.util.UUID;

import com.cbpoc.payment.domain.LedgerEntry;

/** Port to the ledger. */
public interface Ledger {

    sealed interface Result {
        /** Posted now or earlier (Duplicate): the caller must not see a difference. */
        record Posted(long entryId) implements Result {
        }

        /** A definite "no": nothing was written. */
        record Refused(String code) implements Result {
        }
    }

    /** Throws when the outcome is unknown. The only safe reaction is to send the same entry again later. */
    Result post(LedgerEntry entry);

    /** Mirrors the order's first entry (E5). Refused when the order has already been settled. */
    Result reverseOrder(long entryId, UUID transactionId, String orderRef);
}
