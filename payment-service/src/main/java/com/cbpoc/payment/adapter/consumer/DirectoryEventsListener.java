package com.cbpoc.payment.adapter.consumer;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.payment.infrastructure.persistence.AccountDirectory;
import com.cbpoc.platform.messaging.EventReader;
import com.cbpoc.platform.messaging.InvalidMessageException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class DirectoryEventsListener {

    public enum Tier {
        T0, T1, T2, T3
    }

    public record PartyKycTierChanged(UUID partyId, UUID userId, Tier newTier, Instant effectiveAt) {
    }

    public record AccountOpened(UUID accountId, UUID partyId, String ledgerAccountCode, String currency) {
    }

    private final EventReader reader;
    private final AccountDirectory directory;

    public DirectoryEventsListener(EventReader reader, AccountDirectory directory) {
        this.reader = reader;
        this.directory = directory;
    }

    @KafkaListener(topics = "party.kyc-tier-changed")
    public void onTierChanged(String body) {
        var e = reader.read(body, PartyKycTierChanged.class);
        if (e.partyId() == null || e.userId() == null || e.newTier() == null || e.effectiveAt() == null) {
            throw new InvalidMessageException("partyId, userId, newTier and effectiveAt are required");
        }
        directory.upsertParty(e.partyId(), e.userId(), e.newTier().name(), e.effectiveAt());
    }

    @KafkaListener(topics = "account.opened")
    public void onAccountOpened(String body) {
        var e = reader.read(body, AccountOpened.class);
        if (e.accountId() == null || e.partyId() == null || e.ledgerAccountCode() == null || e.currency() == null) {
            throw new InvalidMessageException("accountId, partyId, ledgerAccountCode and currency are required");
        }
        directory.upsertAccount(new AccountDirectory.Account(e.accountId(), e.partyId(), e.ledgerAccountCode(),
                e.currency()));
    }
}
