package com.cbpoc.ledger.domain;

/** One requested posting line. bucketHint null = the ledger chooses the bucket (01). */
public record PostingLine(String accountCode, Side side, long amount, String currency, Integer bucketHint) {
}
