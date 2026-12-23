package com.cbpoc.eod.domain;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * E9 and E10 of 01. The names follow the ledger's rule that an order ends in SETTLE xor REVERSE: whatever goes wrong
 * here, the ledger itself refuses to both release parked money and take it out of suspense again, or to do one twice.
 */
public final class SuspenseEntry {

    static final String BANK = "1101:Settlement-Bank";
    static final String SUSPENSE = "2901:Suspense";

    private SuspenseEntry() {
    }

    public static String orderRef(long breakId) {
        return "recon-break:" + breakId;
    }

    public static LedgerEntry park(long breakId, long amount, LocalDate valueDate) {
        return entry(breakId, "SUSPENSE_PARK", BANK, SUSPENSE, amount, valueDate);
    }

    /** Valued when the money arrived, so the customer also gets the interest of the days it was parked. */
    public static LedgerEntry release(long breakId, UUID creditorAccountId, long amount, LocalDate valueDate) {
        return entry(breakId, "SUSPENSE_SETTLE", SUSPENSE, "2101:CASA:" + creditorAccountId, amount, valueDate);
    }

    /** Idempotency key for reversing the park entry; the ledger builds the lines. */
    public static UUID unparkId(long breakId) {
        return id(breakId, "SUSPENSE_REVERSE");
    }

    private static LedgerEntry entry(long breakId, String type, String debit, String credit, long amount,
                                     LocalDate valueDate) {
        return new LedgerEntry(id(breakId, type), type, orderRef(breakId), valueDate,
                List.of(new LedgerEntry.Line(debit, "DR", amount, "VND"),
                        new LedgerEntry.Line(credit, "CR", amount, "VND")));
    }

    private static UUID id(long breakId, String type) {
        return UUID.nameUUIDFromBytes(("cbpoc-recon|" + breakId + "|" + type).getBytes(StandardCharsets.UTF_8));
    }
}
