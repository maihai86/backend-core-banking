package com.cbpoc.account.adapter.consumer;

import java.util.UUID;

import com.cbpoc.account.application.AccountOpeningService;
import com.cbpoc.platform.messaging.EventReader;
import com.cbpoc.platform.messaging.InvalidMessageException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
public class PartyEventsListener {

    /** Account's own view of the tier: each bounded context keeps its own copy. */
    public enum Tier {
        T0, T1, T2, T3
    }

    public record PartyKycTierChanged(UUID eventId, UUID partyId, Tier newTier) {
    }

    private final EventReader reader;
    private final AccountOpeningService opening;

    public PartyEventsListener(EventReader reader, AccountOpeningService opening) {
        this.reader = reader;
        this.opening = opening;
    }

    @KafkaListener(topics = "party.kyc-tier-changed")
    public void onTierChanged(String body) {
        var event = reader.read(body, PartyKycTierChanged.class);
        if (event.eventId() == null || event.partyId() == null || event.newTier() == null) {
            throw new InvalidMessageException("eventId, partyId and newTier are required");
        }
        if (event.newTier() != Tier.T0) {
            opening.requestCasa(event.eventId(), event.partyId());
        }
    }
}
