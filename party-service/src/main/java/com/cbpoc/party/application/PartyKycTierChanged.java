package com.cbpoc.party.application;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.party.domain.KycTier;

/** Value of topic party.kyc-tier-changed, key = partyId. */
public record PartyKycTierChanged(UUID eventId, String eventType, int schemaVersion, Instant occurredAt,
                                  UUID partyId, UUID userId, KycTier oldTier, KycTier newTier,
                                  Instant effectiveAt) {

    public static final String TOPIC = "party.kyc-tier-changed";

    static PartyKycTierChanged of(UUID partyId, UUID userId, KycTier oldTier, KycTier newTier, Instant effectiveAt) {
        return new PartyKycTierChanged(UUID.randomUUID(), TOPIC, 1, Instant.now(), partyId, userId, oldTier,
                newTier, effectiveAt);
    }
}
