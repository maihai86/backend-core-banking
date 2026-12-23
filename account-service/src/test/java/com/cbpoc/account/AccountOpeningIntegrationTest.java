package com.cbpoc.account;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.cbpoc.account.application.LedgerAccounts;
import com.cbpoc.account.domain.Account;
import com.cbpoc.account.infrastructure.persistence.AccountRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest
@Import({TestcontainersConfiguration.class, AccountOpeningIntegrationTest.Doubles.class})
class AccountOpeningIntegrationTest {

    /** Ledger double: idempotent by code, like PUT /ledger-accounts/{code}. */
    static class FakeLedger implements LedgerAccounts {
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        volatile int failuresLeft;

        @Override
        public synchronized void open(Account account) {
            calls.computeIfAbsent(account.ledgerAccountCode(), c -> new AtomicInteger()).incrementAndGet();
            if (failuresLeft > 0) {
                failuresLeft--;
                // The dangerous case: the ledger did create the account, but the response was lost.
                throw new IllegalStateException("read timed out");
            }
        }
    }

    static class Probe {
        final List<String> opened = new CopyOnWriteArrayList<>();

        @KafkaListener(topics = "account.opened", groupId = "probe")
        void opened(String body) {
            opened.add(body);
        }
    }

    static class Doubles {
        @Bean
        @Primary
        FakeLedger fakeLedger() {
            return new FakeLedger();
        }

        @Bean
        Probe probe() {
            return new Probe();
        }
    }

    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired AccountRepository accounts;
    @Autowired FakeLedger ledger;
    @Autowired Probe probe;

    void sendTier(UUID eventId, UUID partyId, String newTier) throws Exception {
        kafka.send("party.kyc-tier-changed", partyId.toString(), """
                {"eventId":"%s","eventType":"party.kyc-tier-changed","schemaVersion":1,"partyId":"%s",
                 "oldTier":"T0","newTier":"%s"}
                """.formatted(eventId, partyId, newTier)).get(30, TimeUnit.SECONDS);
    }

    Account awaitActive(UUID partyId) {
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(accounts.findByParty(partyId)).singleElement()
                        .extracting(Account::status).isEqualTo("ACTIVE"));
        return accounts.findByParty(partyId).getFirst();
    }

    long openedEvents(Account a) {
        return probe.opened.stream().filter(e -> e.contains(a.id().toString())).count();
    }

    @Test
    void redeliveryAndASecondUpgradeStillOpenExactlyOneCasa() throws Exception {
        UUID party = UUID.randomUUID();
        UUID event = UUID.randomUUID();
        sendTier(event, party, "T1");
        sendTier(event, party, "T1");
        sendTier(UUID.randomUUID(), party, "T2");

        Account account = awaitActive(party);
        assertThat(account.ledgerAccountCode()).isEqualTo("2101:CASA:" + account.id());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(openedEvents(account)).isEqualTo(1));
        await().during(Duration.ofSeconds(3)).atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(accounts.findByParty(party)).hasSize(1);
            assertThat(openedEvents(account)).isEqualTo(1);
        });
    }

    @Test
    void lostLedgerResponseIsRetriedWithTheSameCode() throws Exception {
        UUID party = UUID.randomUUID();
        ledger.failuresLeft = 2;
        sendTier(UUID.randomUUID(), party, "T1");

        Account account = awaitActive(party);
        assertThat(ledger.calls.get(account.ledgerAccountCode()).get()).isEqualTo(3);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(openedEvents(account)).isEqualTo(1));
    }

    @Test
    void t0OpensNothing() throws Exception {
        UUID t0 = UUID.randomUUID();
        sendTier(UUID.randomUUID(), t0, "T0");
        // Same key, so same partition: once this one is handled, the T0 event has been handled too.
        UUID marker = UUID.randomUUID();
        kafka.send("party.kyc-tier-changed", t0.toString(),
                "{\"eventId\":\"" + UUID.randomUUID() + "\",\"partyId\":\"" + marker + "\",\"newTier\":\"T1\"}")
                .get(30, TimeUnit.SECONDS);
        awaitActive(marker);

        assertThat(accounts.findByParty(t0)).isEmpty();
    }
}
