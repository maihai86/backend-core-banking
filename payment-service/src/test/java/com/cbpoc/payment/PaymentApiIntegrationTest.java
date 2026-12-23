package com.cbpoc.payment;

import java.time.Duration;
import java.util.HashSet;
import java.util.UUID;

import com.cbpoc.platform.testsupport.TestJwts;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class PaymentApiIntegrationTest extends PaymentIntegrationTestBase {

    @Test
    void transferPostsOneEntryWithFeeAndReplaysTheSameAnswer() {
        var first = transfer(alice, bob, 200_000, "k1");
        var replay = transfer(alice, bob, 200_000, "k1");

        assertThat(first.status()).isEqualTo(201);
        assertThat(first.text("status")).isEqualTo("POSTED");
        assertThat(first.text("fee")).isEqualTo("1000");
        assertThat(replay).isEqualTo(first);
        String id = first.text("paymentId");
        assertThat(ledger.effective(id)).isEqualTo(1);
        assertThat(ledger.calls.get(id).get()).isEqualTo(1);
        assertThat(used(alice, "D:")).isEqualTo(200_000);
        assertThat(dsl.fetchValue("SELECT count(*) FROM outbox WHERE topic = 'payment.completed' "
                + "AND payload->>'paymentId' = ?", id)).isEqualTo(1L);
    }

    @Test
    void concurrentRetriesOfOneKeyDebitOnce() throws Exception {
        ledger.delayMillis = 300;
        var answers = inParallel(20, () -> transfer(alice, bob, 200_000, "same"));
        var last = transfer(alice, bob, 200_000, "same");

        assertThat(answers).extracting(Answer::status).containsOnly(201, 409);
        assertThat(answers).filteredOn(a -> a.status() == 409)
                .allSatisfy(a -> assertThat(a.retryAfter()).isNotNull());
        assertThat(last.status()).isEqualTo(201);
        assertThat(ledger.effective(last.text("paymentId"))).isEqualTo(1);
        assertThat(ledger.overlapped).doesNotContain(last.text("paymentId"));
        assertThat(used(alice, "D:")).isEqualTo(200_000);
        assertThat(dsl.fetchValue("SELECT count(*) FROM payment_orders WHERE debtor_account_id = ?",
                alice.account())).isEqualTo(1L);
    }

    @Test
    void lostLedgerResponseIsUnknownThenRecoveredWithoutASecondDebit() {
        ledger.lostResponses.set(1);
        var unknown = transfer(alice, bob, 200_000, "lost");
        assertThat(unknown.status()).isEqualTo(503);
        assertThat(unknown.text("errorCode")).isEqualTo("OUTCOME_UNKNOWN");

        // The client never retries: the recovery job must finish the order.
        await().atMost(Duration.ofSeconds(20)).until(() -> "POSTED".equals(dsl.fetchValue(
                "SELECT status FROM payment_orders WHERE debtor_account_id = ?", alice.account())));
        var retry = transfer(alice, bob, 200_000, "lost");
        assertThat(retry.status()).isEqualTo(201);
        assertThat(ledger.effective(retry.text("paymentId"))).isEqualTo(1);
        assertThat(ledger.calls.get(retry.text("paymentId")).get()).isEqualTo(2);
        assertThat(used(alice, "D:")).isEqualTo(200_000);
    }

    @Test
    void ledgerOutageKeepsTheOrderOpenAndTheReservation() {
        ledger.outages.set(1);
        assertThat(transfer(alice, bob, 100_000, "down").status()).isEqualTo(503);
        assertThat(used(alice, "D:")).isEqualTo(100_000);
        await().atMost(Duration.ofSeconds(20)).until(() -> transfer(alice, bob, 100_000, "down").status() == 201);
        assertThat(used(alice, "D:")).isEqualTo(100_000);
    }

    @Test
    void insufficientFundsIsFinalAndGivesTheLimitBack() {
        ledger.insufficient = true;
        var refused = transfer(alice, bob, 200_000, "poor");
        ledger.insufficient = false; // money arrives later, but the same key keeps the same answer
        var replay = transfer(alice, bob, 200_000, "poor");

        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.text("errorCode")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(replay).isEqualTo(refused);
        assertThat(ledger.effective(refused.text("paymentId"))).isZero();
        assertThat(used(alice, "")).isZero();
    }

    @Test
    void perTransactionLimitRejectsBeforeTheLedger() {
        var rejected = transfer(alice, bob, 5_000_001, "big");
        assertThat(rejected.status()).isEqualTo(422);
        assertThat(rejected.text("errorCode")).isEqualTo("LIMIT_PER_TRANSACTION");
        assertThat(ledger.calls).doesNotContainKey(rejected.text("paymentId"));
        assertThat(used(alice, "")).isZero();
    }

    @Test
    void parallelTransfersCannotOverrunTheDailyLimit() throws Exception {
        var answers = inParallel(10, () -> transfer(alice, bob, 3_000_000, UUID.randomUUID().toString()));
        // 20,000,000 a day: six fit (18,000,000), the seventh does not.
        assertThat(answers).filteredOn(a -> a.status() == 201).hasSize(6);
        assertThat(answers).filteredOn(a -> a.status() == 422).hasSize(4)
                .allSatisfy(a -> assertThat(a.text("errorCode")).isEqualTo("LIMIT_PER_DAY"));
        assertThat(used(alice, "D:")).isEqualTo(18_000_000);
        assertThat(used(alice, "M:")).isEqualTo(18_000_000);
    }

    @Test
    void monthlyLimitRejectionGivesTheDayBack() {
        String month = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toString().substring(0, 7);
        dsl.execute("INSERT INTO limit_counters (party_id, period, used_amount) VALUES (?, ?, 99000000)",
                alice.party(), "M:" + month);
        assertThat(transfer(alice, bob, 2_000_000, "month").text("errorCode")).isEqualTo("LIMIT_PER_MONTH");
        assertThat(used(alice, "D:")).isZero();
        assertThat(used(alice, "M:")).isEqualTo(99_000_000);
    }

    @Test
    void reusedKeyWithAnotherRequestIsRefusedButKeysOfOthersDoNotCollide() {
        assertThat(transfer(alice, bob, 100_000, "dup").status()).isEqualTo(201);
        var reused = transfer(alice, bob, 100_001, "dup");
        assertThat(reused.status()).isEqualTo(422);
        assertThat(reused.text("errorCode")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(transfer(bob, alice, 50_000, "dup").status()).isEqualTo(201);
    }

    @Test
    void nobodyCanSpendOrReadWhatIsNotTheirs() {
        var stolen = call("/payments", bob.token(), "x", transferJson(alice, bob, 1_000));
        var missing = call("/payments", bob.token(), "x",
                transferJson(new Customer(null, null, UUID.randomUUID()), bob, 1_000));
        assertThat(stolen.status()).isEqualTo(404);
        assertThat(stolen.body()).isEqualTo(missing.body());

        String id = transfer(alice, bob, 1_000, "mine").text("paymentId");
        assertThat(getStatus(id, alice.token())).isEqualTo(200);
        assertThat(getStatus(id, bob.token())).isEqualTo(404);
    }

    @Test
    void scopesAndAudienceAreEnforced() {
        String json = transferJson(alice, bob, 1_000);
        String user = alice.user().toString();
        assertThat(call("/payments", null, "a", json).status()).isEqualTo(401);
        assertThat(call("/payments", TestJwts.token(user, "c", "ledger", "payment:create"), "a", json).status())
                .isEqualTo(401);
        assertThat(call("/payments", TestJwts.token(user, "c", "payment-service", "payment:inbound"), "a", json)
                .status()).isEqualTo(403);
        assertThat(call("/rail/credits", alice.token(), null, "{}").status()).isEqualTo(403);
    }

    @Test
    void internalErrorIsReportedAs500NotAs401() {
        ledger.broken = true;
        try {
            assertThat(transfer(alice, bob, 1_000, "boom").status()).isEqualTo(500);
        } finally {
            ledger.broken = false;
        }
    }

    @Test
    void railNotificationSentTwiceCreditsOnce() {
        String rail = TestJwts.token("svc", "rail-simulator", "payment-service", "payment:inbound");
        String json = """
                {"railRef":"%s","creditorAccountId":"%s","amount":1000000,"currency":"VND"}
                """.formatted(UUID.randomUUID(), alice.account());
        var first = call("/rail/credits", rail, null, json);
        var second = call("/rail/credits", rail, null, json);

        assertThat(first.status()).isEqualTo(201);
        assertThat(second).isEqualTo(first);
        assertThat(ledger.effective(first.text("paymentId"))).isEqualTo(1);
        assertThat(used(alice, "")).isZero();
    }

    @Test
    void reconciliationSeesRailOrdersByTheReferenceBothSidesKnow() {
        String rail = TestJwts.token("svc", "rail-simulator", "payment-service", "payment:inbound");
        String recon = TestJwts.token("svc", "recon-reader", "payment-service", "payment:recon");
        String ref = "ref-" + java.util.UUID.randomUUID();
        call("/rail/credits", rail, null, """
                {"railRef":"%s","creditorAccountId":"%s","amount":700,"currency":"VND"}
                """.formatted(ref, alice.account()));
        String internal = transfer(alice, bob, 1_000, "recon-internal").text("paymentId");
        String lookup = "{\"source\":\"%s\",\"refs\":[\"" + ref + "\",\"" + internal + "\",\"no such\"]}";
        var http = org.springframework.web.client.RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultHeaders(h -> h.setBearerAuth(recon)).build();

        java.util.Map<?, ?>[] found = http.post().uri("/recon/orders/lookup")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(lookup.formatted("rail-simulator")).retrieve().body(java.util.Map[].class);
        assertThat(found).singleElement().satisfies(o -> {
            assertThat(o.get("ref")).isEqualTo(ref);
            assertThat(o.get("direction")).isEqualTo("IN");
            assertThat(o.get("status")).isEqualTo("POSTED");
        });
        // The reference is only unique within the bank that issued it.
        assertThat(http.post().uri("/recon/orders/lookup").contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                .body(lookup.formatted("other-bank")).retrieve().body(java.util.Map[].class)).isEmpty();
        assertThat(http.get().uri("/recon/orders?source=rail-simulator&from=2000-01-01&to=2100-01-01").retrieve()
                .body(java.util.Map[].class)).anySatisfy(o -> assertThat(o.get("ref")).isEqualTo(ref))
                .noneSatisfy(o -> assertThat(o.get("paymentId")).isEqualTo(internal));
        assertThat(call("/recon/orders/lookup", alice.token(), null, "{}").status()).isEqualTo(403);
    }

    @Test
    void invalidRequestsAreRefusedWithoutAnOrder() {
        assertThat(call("/payments", alice.token(), null, transferJson(alice, bob, 1)).status()).isEqualTo(400);
        assertThat(transfer(alice, bob, 0, "z").status()).isEqualTo(400);
        assertThat(transfer(alice, alice, 10, "z").status()).isEqualTo(400);
        assertThat(transfer(alice, bob, 10, "with space").status()).isEqualTo(400);
        assertThat(transfer(alice, new Customer(null, null, UUID.randomUUID()), 10, "z").text("errorCode"))
                .isEqualTo("CREDITOR_NOT_FOUND");
        // None of the above used up the key.
        assertThat(transfer(alice, bob, 10, "z").status()).isEqualTo(201);
        assertThat(new HashSet<>(dsl.fetch("SELECT status FROM payment_orders WHERE debtor_account_id = ?",
                alice.account()).getValues("status", String.class))).containsExactly("POSTED");
    }
}
