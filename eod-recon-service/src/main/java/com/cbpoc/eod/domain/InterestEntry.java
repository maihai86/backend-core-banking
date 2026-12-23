package com.cbpoc.eod.domain;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.cbpoc.eod.domain.LedgerEntry.Line;

/** E6 and E7 of 01. The transaction id depends only on date, account and step, so a rerun can never post twice. */
public final class InterestEntry {

    static final String EXPENSE = "5101:Interest-Expense";
    static final String PAYABLE = "2201:Accrued-Interest-Payable";

    private InterestEntry() {
    }

    /** E6, mirrored when the amount is negative. */
    public static LedgerEntry accrual(String account, LocalDate day, long amount) {
        return amount > 0 ? entry("INTEREST_ACCRUAL", account, day, day, EXPENSE, PAYABLE, amount)
                : entry("INTEREST_ACCRUAL", account, day, day, PAYABLE, EXPENSE, Math.negateExact(amount));
    }

    /** E7. Valued one day later: capitalized interest starts to earn interest the day after the period it was earned in. */
    public static LedgerEntry capitalization(String account, LocalDate day, long amount) {
        return entry("INTEREST_CAPITALIZATION", account, day, day.plusDays(1), PAYABLE, account, amount);
    }

    private static LedgerEntry entry(String type, String account, LocalDate day, LocalDate valueDate, String debit,
                                     String credit, long amount) {
        UUID id = UUID.nameUUIDFromBytes(("cbpoc-eod|" + day + "|" + account + "|" + type)
                .getBytes(StandardCharsets.UTF_8));
        return new LedgerEntry(id, type, null, valueDate,
                List.of(new Line(debit, "DR", amount, "VND"), new Line(credit, "CR", amount, "VND")));
    }
}
