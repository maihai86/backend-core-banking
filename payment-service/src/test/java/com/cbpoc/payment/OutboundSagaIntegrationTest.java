package com.cbpoc.payment;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.cbpoc.payment.application.Rail.Status;
import com.cbpoc.platform.testsupport.TestJwts;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class OutboundSagaIntegrationTest extends PaymentIntegrationTestBase {

    static final RuntimeException NO_ANSWER = new IllegalStateException("read timed out");

    Answer send(String accountNo, long amount, String key) {
        return call("/payments/outbound", alice.token(), key, """
                {"debtorAccountId":"%s","creditorBank":"BANKX","creditorAccountNo":"%s","amount":%d,"currency":"VND"}
                """.formatted(alice.account(), accountNo, amount));
    }

    Answer callback(String id, String status) {
        return call("/rail/callbacks",
                TestJwts.token("svc", "rail-simulator", "payment-service", "payment:rail-callback"), null,
                "{\"endToEndId\":\"%s\",\"status\":\"%s\",\"code\":\"CB\"}".formatted(id, status));
    }

    String statusOf(String id) {
        return (String) dsl.fetchValue("SELECT status FROM payment_orders WHERE id = ?", UUID.fromString(id));
    }

    String breakOf(String id) {
        return (String) dsl.fetchValue("SELECT recon_break FROM payment_orders WHERE id = ?", UUID.fromString(id));
    }

    void awaitStatus(String id, String status) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> assertThat(statusOf(id)).isEqualTo(status));
    }

    long events(String id) {
        return (Long) dsl.fetchValue("SELECT count(*) FROM outbox WHERE payload->>'paymentId' = ?", id);
    }

    static String prefundPeriod() {
        return "PREFUND:NAPAS:" + LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
    }

    @Test
    void successIsSettledOnce() {
        var accepted = send(rail.account(Status.SUCCESS), 500_000, "ok");
        assertThat(accepted.status()).isEqualTo(202);
        assertThat(accepted.text("fee")).isEqualTo("2000");
        String id = accepted.text("paymentId");

        awaitStatus(id, "COMPLETED");
        assertThat(ledger.steps(id)).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
        assertThat(used(alice, "D:")).isEqualTo(500_000);
        assertThat(events(id)).isEqualTo(1);
        var replay = send("ignored-because-the-key-decides", 500_000, "ok");
        assertThat(replay.text("errorCode")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void explicitFailureIsReversedAndGivesTheLimitsBack() {
        String id = send(rail.account(Status.FAILED), 500_000, "ko").text("paymentId");
        awaitStatus(id, "REVERSED");
        assertThat(ledger.steps(id)).containsExactly("OUTBOUND_INIT", "OUTBOUND_REVERSE");
        assertThat(used(alice, "")).isZero();
        assertThat(events(id)).isEqualTo(1);
    }

    @Test
    void silenceNeverReversesAndTheTransferIsNotSentTwice() {
        String id = send(rail.account(NO_ANSWER, NO_ANSWER, Status.PENDING, Status.SUCCESS), 500_000, "late")
                .text("paymentId");
        awaitStatus(id, "UNKNOWN_AT_RAIL");
        assertThat(ledger.steps(id)).containsExactly("OUTBOUND_INIT");

        awaitStatus(id, "COMPLETED");
        assertThat(rail.calls.get(UUID.fromString(id))).containsExactly("send", "query", "query", "query");
        assertThat(ledger.steps(id)).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
    }

    @Test
    void aTransferTheRailNeverSawIsSentAgain() {
        String id = send(rail.account(NO_ANSWER, Status.NOT_FOUND, Status.SUCCESS), 500_000, "lost").text("paymentId");
        awaitStatus(id, "COMPLETED");
        assertThat(rail.calls.get(UUID.fromString(id))).containsExactly("send", "query", "send");
    }

    @Test
    void repeatedCallbacksAreHarmlessAndAContradictionIsOnlyRecorded() {
        String id = send(rail.account(Status.PENDING), 500_000, "cb").text("paymentId");
        awaitStatus(id, "UNKNOWN_AT_RAIL");

        assertThat(callback(id, "SUCCESS").status()).isEqualTo(200);
        assertThat(callback(id, "SUCCESS").status()).isEqualTo(200);
        assertThat(statusOf(id)).isEqualTo("COMPLETED");
        assertThat(breakOf(id)).isNull();
        assertThat(events(id)).isEqualTo(1);

        assertThat(callback(id, "FAILED").status()).isEqualTo(200);
        assertThat(statusOf(id)).isEqualTo("COMPLETED");
        assertThat(breakOf(id)).contains("REVERSED contradicts COMPLETED");
        assertThat(ledger.steps(id)).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
        assertThat(used(alice, "D:")).isEqualTo(500_000);
    }

    @Test
    void simultaneousOppositeCallbacksBookExactlyOneOutcome() throws Exception {
        for (int round = 0; round < 5; round++) {
            String id = send(rail.account(Status.PENDING), 10_000, "race-" + round).text("paymentId");
            awaitStatus(id, "UNKNOWN_AT_RAIL");
            var turn = new AtomicInteger();
            var answers = inParallel(6, () -> callback(id, turn.getAndIncrement() % 2 == 0 ? "SUCCESS" : "FAILED"));

            assertThat(answers).extracting(Answer::status).containsOnly(200);
            assertThat(ledger.steps(id)).hasSize(2);
            assertThat(statusOf(id)).isEqualTo(ledger.steps(id).contains("OUTBOUND_SETTLE") ? "COMPLETED" : "REVERSED");
            assertThat(breakOf(id)).isNotNull();
            assertThat(events(id)).isEqualTo(1);
        }
    }

    @Test
    void callbackBeforeClearingIsAskedToRetry() {
        ledger.outages.set(1);
        assertThat(send(rail.account(Status.SUCCESS), 500_000, "early").status()).isEqualTo(503);
        String id = dsl.fetchValue("SELECT id FROM payment_orders WHERE debtor_account_id = ?", alice.account())
                .toString();
        var early = callback(id, "SUCCESS");
        assertThat(early.status()).isEqualTo(409);
        assertThat(ledger.steps(id)).isEmpty();
        awaitStatus(id, "COMPLETED"); // recovery posts E3, then the saga continues
    }

    @Test
    void ledgerOutageDuringSettlementIsRetried() {
        String id = send(rail.account(Status.PENDING), 500_000, "outage").text("paymentId");
        awaitStatus(id, "UNKNOWN_AT_RAIL");
        ledger.outages.set(1);
        assertThat(callback(id, "SUCCESS").status()).isEqualTo(503);
        assertThat(statusOf(id)).isEqualTo("UNKNOWN_AT_RAIL");
        assertThat(callback(id, "SUCCESS").status()).isEqualTo(200);
        assertThat(statusOf(id)).isEqualTo("COMPLETED");
    }

    @Test
    void refusedOrdersNeverReachTheRail() {
        ledger.insufficient = true;
        var poor = send(rail.account(Status.SUCCESS), 500_000, "poor");
        assertThat(poor.status()).isEqualTo(422);
        assertThat(rail.calls).doesNotContainKey(UUID.fromString(poor.text("paymentId")));
        assertThat(used(alice, "")).isZero();
    }

    @Test
    void exhaustedPrefundRejectsAndReleasesTheCustomerLimits() {
        dsl.execute("INSERT INTO limit_counters (party_id, period) VALUES (?, ?) ON CONFLICT DO NOTHING",
                new UUID(0, 0), prefundPeriod());
        dsl.execute("UPDATE limit_counters SET used_amount = used_amount + 1000000000 WHERE period = ?",
                prefundPeriod());
        try {
            assertThat(send(rail.account(Status.SUCCESS), 500_000, "prefund").text("errorCode"))
                    .isEqualTo("PREFUND_EXCEEDED");
            assertThat(used(alice, "")).isZero();
        } finally {
            dsl.execute("UPDATE limit_counters SET used_amount = used_amount - 1000000000 WHERE period = ?",
                    prefundPeriod());
        }
    }

    @Test
    void onlyTheRailMayReportOutcomes() {
        String json = "{\"endToEndId\":\"" + UUID.randomUUID() + "\",\"status\":\"SUCCESS\"}";
        assertThat(call("/rail/callbacks", alice.token(), null, json).status()).isEqualTo(403);
        assertThat(callback(UUID.randomUUID().toString(), "SUCCESS").status()).isEqualTo(404);
        String internal = transfer(alice, bob, 1_000, "internal").text("paymentId");
        assertThat(callback(internal, "FAILED").status()).isEqualTo(404);
    }
}
