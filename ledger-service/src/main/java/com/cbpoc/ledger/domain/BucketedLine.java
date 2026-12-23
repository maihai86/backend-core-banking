package com.cbpoc.ledger.domain;

public record BucketedLine(PostingLine line, long accountId, int bucketNo) {
}
