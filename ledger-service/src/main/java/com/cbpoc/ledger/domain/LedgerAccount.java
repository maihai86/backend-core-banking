package com.cbpoc.ledger.domain;

public record LedgerAccount(long id, String code, AccountType type, Side normalSide, String currency,
                            String ownerRef, boolean allowNegative, int bucketCount, String status) {
}
