package com.cbpoc.ledger.domain;

import java.util.Optional;

/** One external order, one outcome: <X>_SETTLE and <X>_REVERSE exclude each other (01 step 3). */
public final class OutcomeRules {

    private static final String SETTLE = "_SETTLE";
    private static final String REVERSE = "_REVERSE";

    private OutcomeRules() {
    }

    public static Optional<String> oppositeOf(String entryType) {
        if (entryType.endsWith(SETTLE)) {
            return Optional.of(entryType.substring(0, entryType.length() - SETTLE.length()) + REVERSE);
        }
        if (entryType.endsWith(REVERSE)) {
            return Optional.of(entryType.substring(0, entryType.length() - REVERSE.length()) + SETTLE);
        }
        return Optional.empty();
    }

    /** The order step that reverses an order-bound entry: OUTBOUND_INIT -> OUTBOUND_REVERSE (01 E3/E5). */
    public static String reverseStepOf(String entryType) {
        int cut = entryType.lastIndexOf('_');
        return (cut < 0 ? entryType : entryType.substring(0, cut)) + REVERSE;
    }
}
