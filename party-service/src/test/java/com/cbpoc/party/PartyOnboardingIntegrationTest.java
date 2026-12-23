package com.cbpoc.party;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@Import({TestcontainersConfiguration.class, PartyOnboardingIntegrationTest.Probe.class})
class PartyOnboardingIntegrationTest {

    static class Probe {
        final List<String> tierEvents = new CopyOnWriteArrayList<>();
        final List<String> deadLetters = new CopyOnWriteArrayList<>();

        @KafkaListener(topics = "party.kyc-tier-changed", groupId = "probe")
        void tier(String body) {
            tierEvents.add(body);
        }

        @KafkaListener(topics = "kyc.approved.dlt", groupId = "probe")
        void dead(String body) {
            deadLetters.add(body);
        }
    }

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired DSLContext dsl;
    @Autowired Probe probe;

    static String approved(UUID caseId, UUID userId, String risk) {
        return """
                {"kycCaseId":"%s","userId":"%s","riskLevel":"%s","approvedAt":"2026-12-22T03:04:05.1234567+00:00"}
                """.formatted(caseId, userId, risk);
    }

    void send(String topic, String body) throws Exception {
        kafka.send(topic, body).get(30, TimeUnit.SECONDS);
    }

    String tierOf(UUID userId) {
        return (String) dsl.fetchValue("SELECT kyc_tier FROM parties WHERE user_id = ?", userId);
    }

    long eventsFor(UUID userId) {
        String partyId = dsl.fetchValue("SELECT id FROM parties WHERE user_id = ?", userId).toString();
        return probe.tierEvents.stream().filter(e -> e.contains(partyId)).count();
    }

    /** Sent last on the same single-partition topic: once it is handled, everything sent before it is too. */
    void drainKycTopic() throws Exception {
        UUID marker = UUID.randomUUID();
        send("kyc.approved", approved(UUID.randomUUID(), marker, "Low"));
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(eventsForOrZero(marker)).isEqualTo(1));
    }

    long eventsForOrZero(UUID userId) {
        return tierOf(userId) == null ? 0 : eventsFor(userId);
    }

    @Test
    void redeliveredApprovalRaisesTheTierAndPublishesOnce() throws Exception {
        UUID user = UUID.randomUUID();
        UUID kycCase = UUID.randomUUID();
        send("iam.user-registered", "{\"userId\":\"" + user + "\",\"email\":\"x@example.com\"}");
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(tierOf(user)).isEqualTo("T0"));

        send("kyc.approved", approved(kycCase, user, "Low"));
        send("kyc.approved", approved(kycCase, user, "Low"));
        drainKycTopic();

        assertThat(tierOf(user)).isEqualTo("T1");
        assertThat(eventsFor(user)).isEqualTo(1);
        // Payment needs the user id to decide who owns an account.
        assertThat(probe.tierEvents).anyMatch(e -> e.contains(user.toString()));
    }

    @Test
    void approvalBeforeRegistrationStillEndsWithOneParty() throws Exception {
        UUID user = UUID.randomUUID();
        send("kyc.approved", approved(UUID.randomUUID(), user, "Medium"));
        drainKycTopic();
        send("iam.user-registered", "{\"userId\":\"" + user + "\"}");
        UUID marker = UUID.randomUUID();
        send("iam.user-registered", "{\"userId\":\"" + marker + "\"}");
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(tierOf(marker)).isEqualTo("T0"));

        assertThat(tierOf(user)).isEqualTo("T1");
        assertThat(dsl.fetchValue("SELECT count(*) FROM parties WHERE user_id = ?", user)).isEqualTo(1L);
    }

    @Test
    void highRiskKeepsT0AndPublishesNothing() throws Exception {
        UUID user = UUID.randomUUID();
        send("kyc.approved", approved(UUID.randomUUID(), user, "High"));
        drainKycTopic();

        assertThat(tierOf(user)).isEqualTo("T0");
        assertThat(eventsFor(user)).isZero();
    }

    @Test
    void invalidMessagesGoToTheDeadLetterTopicWithoutBlockingTheRest() throws Exception {
        UUID user = UUID.randomUUID();
        send("kyc.approved", approved(UUID.randomUUID(), user, "Unheard-of"));
        drainKycTopic();

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(probe.deadLetters).anyMatch(b -> b.contains(user.toString())));
        assertThat(tierOf(user)).isNull();
    }
}
