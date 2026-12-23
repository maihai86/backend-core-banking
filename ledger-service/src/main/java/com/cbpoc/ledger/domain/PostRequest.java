package com.cbpoc.ledger.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record PostRequest(UUID transactionId, String entryType, String orderRef, LocalDate valueDate,
                          Long reversesEntryId, String createdBy, List<PostingLine> lines) {
}
