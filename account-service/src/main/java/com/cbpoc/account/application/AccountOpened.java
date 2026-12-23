package com.cbpoc.account.application;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.account.domain.Account;

/** Value of topic account.opened, key = accountId. Published only after the ledger account exists. */
public record AccountOpened(UUID eventId, String eventType, int schemaVersion, Instant occurredAt, UUID accountId,
                            UUID partyId, String productCode, String ledgerAccountCode, String currency) {

    public static final String TOPIC = "account.opened";

    static AccountOpened of(Account a) {
        return new AccountOpened(UUID.randomUUID(), TOPIC, 1, Instant.now(), a.id(), a.partyId(), a.productCode(),
                a.ledgerAccountCode(), a.currency());
    }
}
