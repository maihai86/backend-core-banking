package com.cbpoc.ledger.domain;

import java.util.Comparator;

/** Identifies one balances row. The natural order is THE global lock order (01: no deadlock). */
public record BalanceKey(long accountId, int bucketNo) implements Comparable<BalanceKey> {

    private static final Comparator<BalanceKey> ORDER =
            Comparator.comparingLong(BalanceKey::accountId).thenComparingInt(BalanceKey::bucketNo);

    @Override
    public int compareTo(BalanceKey other) {
        return ORDER.compare(this, other);
    }
}
