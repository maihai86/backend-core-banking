package com.cbpoc.party.adapter.consumer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import com.cbpoc.party.application.PartyOnboardingService;
import com.cbpoc.platform.messaging.EventReader;
import com.cbpoc.platform.messaging.InvalidMessageException;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Fixtures were written by MassTransit 8.3.6 DefaultKafkaSerializerFactory from the real .NET record shapes. */
class DotnetContractTest {

    static final UUID USER = UUID.fromString("0f0e9d3c-1111-4222-8333-444455556666");

    final PartyOnboardingService onboarding = mock(PartyOnboardingService.class);
    final IdentityEventsListener listener =
            new IdentityEventsListener(new EventReader(JsonMapper.builder().build()), onboarding);

    static String fixture(String name) throws IOException {
        return new ClassPathResource("contracts/" + name).getContentAsString(StandardCharsets.UTF_8);
    }

    @Test
    void readsUserRegistered() throws IOException {
        listener.onUserRegistered(fixture("iam.user-registered.json"));
        verify(onboarding).userRegistered(USER);
    }

    @Test
    void readsKycApprovedWithSevenDigitFraction() throws IOException {
        listener.onKycApproved(fixture("kyc.approved.json"));
        verify(onboarding).kycApproved(UUID.fromString("7b6c2f0e-3a51-4b0e-9a55-0d6b1f1f0a01"), USER, "Low",
                Instant.parse("2026-12-22T03:04:05.123456700Z"));
    }

    @Test
    void malformedOrIncompleteMessagesAreInvalid() {
        assertThatExceptionOfType(InvalidMessageException.class).isThrownBy(() -> listener.onKycApproved("not json"));
        assertThatExceptionOfType(InvalidMessageException.class).isThrownBy(() -> listener.onKycApproved("{}"));
        assertThatExceptionOfType(InvalidMessageException.class).isThrownBy(() -> listener.onUserRegistered("{}"));
        verifyNoInteractions(onboarding);
    }
}
