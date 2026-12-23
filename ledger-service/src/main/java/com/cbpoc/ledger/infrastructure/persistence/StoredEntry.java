package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.PostingLine;

import java.time.LocalDate;
import java.util.List;

/** A committed entry with its postings; lines carry the original bucket_no as bucketHint. */
public record StoredEntry(long id, String entryType, String orderRef, Long reversesEntryId, LocalDate valueDate,
                          List<PostingLine> lines) {
}
