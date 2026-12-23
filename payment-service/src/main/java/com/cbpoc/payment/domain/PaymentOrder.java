package com.cbpoc.payment.domain;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Everything the ledger entry depends on (codes, amount, fee, value date) is frozen when the order is created, so a
 * retry always sends the same request (03). entryId is the first entry (E1, E2 or E3), finalEntryId is E4 or E5.
 */
public record PaymentOrder(UUID id, String clientId, String idempotencyKey, String requestHash, OrderType type,
                           UUID debtorAccountId, UUID creditorAccountId, UUID debtorPartyId, String debtorCode,
                           String creditorCode, String creditorBank, String creditorAccountNo, long amount, long fee,
                           String currency, LocalDate valueDate,
                           OrderStatus status, String rejectCode, Long entryId, Long finalEntryId) {
}
