package com.cbpoc.ledger.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** request_hash: same transaction_id + same hash = Duplicate; same transaction_id + other hash = Conflict (01). */
public final class RequestHash {

    private RequestHash() {
    }

    public static String of(PostRequest r) {
        var sb = new StringBuilder()
                .append(r.transactionId()).append('|')
                .append(r.entryType()).append('|')
                .append(r.orderRef()).append('|')
                .append(r.valueDate()).append('|')
                .append(r.reversesEntryId()).append('|')
                .append(r.createdBy());
        for (PostingLine l : r.lines()) {
            sb.append('|').append(l.accountCode())
              .append(',').append(l.side())
              .append(',').append(l.amount())
              .append(',').append(l.currency())
              .append(',').append(l.bucketHint());
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
