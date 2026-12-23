package com.cbpoc.ledger.domain;

import java.util.Map;

/**
 * Outcome of post(). Differs from 01 by one record: Conflict is split out of Rejected so that the HTTP layer can
 * answer 409 (same transaction_id, different payload) separately from 422 business rejections.
 */
public sealed interface PostResult
        permits PostResult.Posted, PostResult.Duplicate, PostResult.Conflict,
                PostResult.InsufficientFunds, PostResult.Rejected {

    /** newAvailable: available balance per account code (sum of all buckets) after the entry. */
    record Posted(long entryId, Map<String, Long> newAvailable) implements PostResult {
    }

    record Duplicate(long originalEntryId) implements PostResult {
    }

    record Conflict(long originalEntryId) implements PostResult {
    }

    record InsufficientFunds(String accountCode) implements PostResult {
    }

    record Rejected(String reason) implements PostResult {
    }
}
