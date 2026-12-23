package com.cbpoc.party.adapter.consumer;

import java.time.OffsetDateTime;
import java.util.UUID;

import com.cbpoc.party.application.PartyOnboardingService;
import com.cbpoc.platform.messaging.EventReader;
import com.cbpoc.platform.messaging.InvalidMessageException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Consumes the .NET services. MassTransit's Kafka rider writes plain camelCase JSON, without an envelope. */
@Component
public class IdentityEventsListener {

    /** Only what Party needs; email and phoneNumber are ignored on purpose. */
    public record UserRegistered(UUID userId) {
    }

    public record KycApproved(UUID kycCaseId, UUID userId, String riskLevel, OffsetDateTime approvedAt) {
    }

    private final EventReader reader;
    private final PartyOnboardingService onboarding;

    public IdentityEventsListener(EventReader reader, PartyOnboardingService onboarding) {
        this.reader = reader;
        this.onboarding = onboarding;
    }

    @KafkaListener(topics = "iam.user-registered")
    public void onUserRegistered(String body) {
        var event = reader.read(body, UserRegistered.class);
        if (event.userId() == null) {
            throw new InvalidMessageException("userId is required");
        }
        onboarding.userRegistered(event.userId());
    }

    @KafkaListener(topics = "kyc.approved")
    public void onKycApproved(String body) {
        var event = reader.read(body, KycApproved.class);
        if (event.kycCaseId() == null || event.userId() == null || event.riskLevel() == null
                || event.approvedAt() == null) {
            throw new InvalidMessageException("kycCaseId, userId, riskLevel and approvedAt are required");
        }
        try {
            onboarding.kycApproved(event.kycCaseId(), event.userId(), event.riskLevel(),
                    event.approvedAt().toInstant());
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException(e.getMessage(), e);
        }
    }
}
