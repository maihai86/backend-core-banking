package com.cbpoc.system;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Money through all real services, no doubles. After every test the books must balance. */
class MoneyFlowIT {

    static final UUID ALICE = UUID.fromString("a11ce000-0000-4000-8000-000000000001");
    static final UUID BOB = UUID.fromString("b0b00000-0000-4000-8000-000000000002");
    static final Stack STACK = new Stack();

    static UUID aliceAccount;
    static UUID bobAccount;

    record Answer(int status, Map<?, ?> body) {
        String id() {
            return String.valueOf(body.get("paymentId"));
        }
    }

    @BeforeAll
    static void start() throws Exception {
        STACK.start();
        try (var producer = new KafkaProducer<>(Map.<String, Object>of("bootstrap.servers",
                STACK.kafka.getBootstrapServers()), new StringSerializer(), new StringSerializer())) {
            for (UUID user : new UUID[] {ALICE, BOB}) {
                producer.send(new ProducerRecord<>("kyc.approved", """
                        {"kycCaseId":"%s","userId":"%s","riskLevel":"Low",
                         "approvedAt":"2026-12-22T03:04:05.1234567+00:00"}
                        """.formatted(UUID.randomUUID(), user))).get();
            }
        }
        aliceAccount = awaitAccount(ALICE);
        bobAccount = awaitAccount(BOB);
        assertThat(deposit(aliceAccount, 10_000_000, "seed").status()).isEqualTo(201);
    }

    @AfterAll
    static void stop() {
        STACK.close();
    }

    static UUID awaitAccount(UUID user) {
        var payment = STACK.db("payment");
        await().atMost(Duration.ofMinutes(2)).until(() -> !payment.queryForList(
                "SELECT 1 FROM account_view JOIN party_view USING (party_id) WHERE user_id = ?", user).isEmpty());
        return payment.queryForObject(
                "SELECT account_id FROM account_view JOIN party_view USING (party_id) WHERE user_id = ?", UUID.class,
                user);
    }

    static String token(String... form) {
        var body = new LinkedMultiValueMap<String, String>();
        for (int i = 0; i < form.length; i += 2) {
            body.add(form[i], form[i + 1]);
        }
        Map<?, ?> answer = RestClient.create().post().uri(STACK.realm() + "/protocol/openid-connect/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(body).retrieve().body(Map.class);
        return (String) answer.get("access_token");
    }

    static String user(String name) {
        return token("grant_type", "password", "client_id", "channel-demo", "username", name, "password", name);
    }

    static String service(String client) {
        return token("grant_type", "client_credentials", "client_id", client, "client_secret", client);
    }

    static Answer post(String url, String token, String key, String json) {
        return RestClient.create().post().uri(url).contentType(MediaType.APPLICATION_JSON)
                .headers(h -> {
                    h.setBearerAuth(token);
                    if (key != null) {
                        h.set("Idempotency-Key", key);
                    }
                })
                .body(json)
                .exchange((request, response) -> {
                    byte[] bytes = response.getBody().readAllBytes();
                    Object parsed = bytes.length == 0 ? Map.of()
                            : tools.jackson.databind.json.JsonMapper.shared().readValue(bytes, Object.class);
                    return new Answer(response.getStatusCode().value(),
                            parsed instanceof Map<?, ?> object ? object : Map.of("list", parsed));
                });
    }

    static Answer deposit(UUID account, long amount, String ref) {
        return post(STACK.url("payment") + "/rail/credits", service("rail-simulator"), null, """
                {"railRef":"%s","creditorAccountId":"%s","amount":%d,"currency":"VND"}
                """.formatted(ref, account, amount));
    }

    static Answer transfer(String token, String key, long amount) {
        return post(STACK.url("payment") + "/payments", token, key, """
                {"debtorAccountId":"%s","creditorAccountId":"%s","amount":%d,"currency":"VND"}
                """.formatted(aliceAccount, bobAccount, amount));
    }

    static Answer transferOut(String token, String key, String accountNo, long amount) {
        return post(STACK.url("payment") + "/payments/outbound", token, key, """
                {"debtorAccountId":"%s","creditorBank":"BANKX","creditorAccountNo":"%s","amount":%d,"currency":"VND"}
                """.formatted(aliceAccount, accountNo, amount));
    }

    static long available(String code) {
        return STACK.db("ledger").queryForObject("SELECT sum(available) FROM balances b JOIN ledger_accounts a "
                + "ON a.id = b.ledger_account_id WHERE a.code = ?", Long.class, code);
    }

    static long alice() {
        return available("2101:CASA:" + aliceAccount);
    }

    static java.util.List<String> entries(String order) {
        return STACK.db("ledger").queryForList(
                "SELECT entry_type FROM journal_entries WHERE order_ref = ? ORDER BY id", String.class, order);
    }

    static void awaitStatus(String id, String status) {
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(STACK.db("payment").queryForObject(
                "SELECT status FROM payment_orders WHERE id = ?::uuid", String.class, id)).isEqualTo(status));
    }

    @AfterEach
    void theBooksBalance() {
        var ledger = STACK.db("ledger");
        assertThat(ledger.queryForObject("SELECT COALESCE(sum(CASE side WHEN 'DR' THEN amount ELSE -amount END), 0) "
                + "FROM postings", Long.class)).as("sum DR = sum CR").isZero();
        assertThat(ledger.queryForObject("""
                SELECT count(*) FROM (
                  SELECT a.id, (SELECT sum(booked) FROM balances b WHERE b.ledger_account_id = a.id) AS booked,
                         COALESCE((SELECT sum(CASE WHEN p.side = a.normal_side THEN p.amount ELSE -p.amount END)
                                   FROM postings p WHERE p.ledger_account_id = a.id), 0) AS posted
                  FROM ledger_accounts a) t
                WHERE booked <> posted
                """, Long.class)).as("balances = sum of postings").isZero();
        assertThat(available("2301:Outbound-Clearing")).as("clearing = open outbound orders")
                .isEqualTo(STACK.db("payment").queryForObject("SELECT COALESCE(sum(amount), 0) FROM payment_orders "
                        + "WHERE status IN ('IN_CLEARING','UNKNOWN_AT_RAIL')", Long.class));
        assertThat(STACK.db("payment").queryForObject("SELECT count(*) FROM payment_orders "
                + "WHERE recon_break IS NOT NULL", Long.class)).as("no recon break").isZero();
    }

    @Test
    void parallelRetriesMoveMoneyOnce() throws Exception {
        long before = alice();
        long bob = available("2101:CASA:" + bobAccount);
        String token = user("alice");
        Callable<Answer> pay = () -> transfer(token, "retry", 200_000);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var f : pool.invokeAll(Collections.nCopies(10, pay))) {
                assertThat(f.get().status()).isIn(201, 409);
            }
        }
        var last = transfer(token, "retry", 200_000);

        assertThat(last.status()).isEqualTo(201);
        assertThat(alice()).isEqualTo(before - 201_000);
        assertThat(available("2101:CASA:" + bobAccount)).isEqualTo(bob + 200_000);
        assertThat(entries(last.id())).containsExactly("INTERNAL_TRANSFER");
        assertThat(STACK.db("ledger").queryForObject("SELECT created_by FROM journal_entries WHERE order_ref = ?",
                String.class, last.id())).isEqualTo("payment-service");
    }

    @Test
    void theSameDepositNotificationCreditsOnce() {
        long before = alice();
        assertThat(deposit(aliceAccount, 50_000, "dup").status()).isEqualTo(201);
        assertThat(deposit(aliceAccount, 50_000, "dup").status()).isEqualTo(201);
        assertThat(alice()).isEqualTo(before + 50_000);
    }

    @Test
    void transferWithoutEnoughMoneyIsRefusedByTheRealLedger() {
        long before = available("2101:CASA:" + bobAccount);
        var refused = post(STACK.url("payment") + "/payments", user("bob"), "poor", """
                {"debtorAccountId":"%s","creditorAccountId":"%s","amount":4999999,"currency":"VND"}
                """.formatted(bobAccount, aliceAccount));
        assertThat(refused.status()).isEqualTo(422);
        assertThat(refused.body().get("errorCode")).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(available("2101:CASA:" + bobAccount)).isEqualTo(before);
    }

    @Test
    void outboundSuccessEvenWhenTheCallbackComesTwice() {
        long before = alice();
        long napas = available("1102:Settlement-NAPAS");
        var order = transferOut(user("alice"), "out-ok", "TWICE-001", 500_000);
        assertThat(order.status()).isEqualTo(202);
        awaitStatus(order.id(), "COMPLETED");
        assertThat(entries(order.id())).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
        assertThat(alice()).isEqualTo(before - 502_000);
        assertThat(available("1102:Settlement-NAPAS")).isEqualTo(napas - 500_000);
    }

    @Test
    void outboundFailureGivesPrincipalAndFeeBack() {
        long before = alice();
        var order = transferOut(user("alice"), "out-fail", "FAIL-001", 500_000);
        awaitStatus(order.id(), "REVERSED");
        assertThat(entries(order.id())).containsExactly("OUTBOUND_INIT", "OUTBOUND_REVERSE");
        assertThat(alice()).isEqualTo(before);
    }

    @Test
    void silentRailLeavesTheMoneyInClearingUntilItAnswers() {
        long before = alice();
        var order = transferOut(user("alice"), "out-late", "LATE-001", 500_000);
        awaitStatus(order.id(), "UNKNOWN_AT_RAIL");
        assertThat(entries(order.id())).containsExactly("OUTBOUND_INIT");
        awaitStatus(order.id(), "COMPLETED");
        assertThat(alice()).isEqualTo(before - 502_000);
    }

    @Test
    void requestLostByTheRailIsSentAgain() {
        var order = transferOut(user("alice"), "out-lost", "LOST-001", 500_000);
        awaitStatus(order.id(), "COMPLETED");
        assertThat(entries(order.id())).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
    }

    @Test
    void ledgerCrashIsRecoveredWithoutTheClient() {
        long before = alice();
        String token = user("alice");
        STACK.kill("ledger");
        var unknown = transfer(token, "crash", 100_000);
        assertThat(unknown.status()).isEqualTo(503);
        STACK.restart("ledger");

        await().atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(alice()).isEqualTo(before - 101_000));
        var retry = transfer(token, "crash", 100_000);
        assertThat(retry.status()).isEqualTo(201);
        assertThat(entries(retry.id())).containsExactly("INTERNAL_TRANSFER");
        assertThat(alice()).isEqualTo(before - 101_000);
    }

    @Test
    void paymentCrashDuringAnOutboundTransferIsRecovered() {
        long before = alice();
        var order = transferOut(user("alice"), "out-crash", "LATE-002", 500_000);
        STACK.kill("payment");
        STACK.restart("payment");
        awaitStatus(order.id(), "COMPLETED");
        assertThat(entries(order.id())).containsExactly("OUTBOUND_INIT", "OUTBOUND_SETTLE");
        assertThat(alice()).isEqualTo(before - 502_000);
    }

    static Answer runEod(java.time.LocalDate day, String token) {
        return post(STACK.url("eod") + "/eod/" + day + "/run", token, null, "{}");
    }

    /** Customers keep paying while the day is closed, and the ledger is down for the first attempt. */
    @Test
    void endOfDayRunsNextToLiveTrafficAndTwiceIsTheSameAsOnce() throws Exception {
        var ledger = STACK.db("ledger");
        var day = ledger.queryForObject("SELECT business_date FROM business_days WHERE status = 'OPEN'",
                java.time.LocalDate.class);
        String operator = service("eod-operator");
        String alice = user("alice");
        STACK.kill("ledger");
        assertThat(runEod(day, operator).status()).isEqualTo(500);
        STACK.restart("ledger");

        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var traffic = pool.submit(() -> {
                int paid = 0;
                while (!stop.get()) {
                    assertThat(transfer(alice, "eod-" + paid, 1_000).status()).isEqualTo(201);
                    paid++;
                }
                return paid;
            });
            Answer first;
            try {
                first = runEod(day, operator);
            } finally {
                stop.set(true);
            }
            assertThat(first.status()).as("%s", first).isEqualTo(200);
            assertThat(traffic.get()).isPositive();
        }
        String entriesOfRun = """
                SELECT e.id, e.transaction_id, a.code, p.side, p.amount FROM journal_entries e
                JOIN postings p ON p.entry_id = e.id JOIN ledger_accounts a ON a.id = p.ledger_account_id
                WHERE e.created_by = 'eod-recon-service' ORDER BY p.id
                """;
        var once = ledger.queryForList(entriesOfRun);
        assertThat(runEod(day, operator).status()).isEqualTo(200);
        assertThat(ledger.queryForList(entriesOfRun)).isEqualTo(once);

        // 0.10% a year on each balance of the closed day, per value date.
        assertThat(ledger.queryForObject("SELECT COALESCE(sum(p.amount), 0) FROM postings p JOIN journal_entries e "
                + "ON e.id = p.entry_id WHERE e.entry_type = 'INTEREST_ACCRUAL' AND p.side = 'CR'", Long.class))
                .isEqualTo(ledger.queryForObject("""
                        SELECT COALESCE(sum(interest), 0) FROM (
                          SELECT round(sum(CASE p.side WHEN 'CR' THEN p.amount ELSE -p.amount END
                                           * greatest(e.booking_date - e.value_date + 1, 0)) * 10 / 3650000.0) AS interest
                          FROM postings p JOIN journal_entries e ON e.id = p.entry_id
                          JOIN ledger_accounts a ON a.id = p.ledger_account_id
                          WHERE p.booking_date = ? AND a.code LIKE '2101:CASA:%' GROUP BY a.id) t
                        """, Long.class, day));
        assertThat(ledger.queryForObject("SELECT status FROM business_days WHERE business_date = ?", String.class, day))
                .isEqualTo("CLOSED");
        assertThat(ledger.queryForObject("SELECT count(*) FROM journal_entries WHERE entry_type LIKE 'INTEREST%' "
                + "AND booking_date <= ?", Long.class, day)).as("nothing is booked on a closed day").isZero();
        assertThat(ledger.queryForObject("SELECT sum(booked) FROM balance_snapshots s JOIN ledger_accounts a "
                + "ON a.id = s.ledger_account_id WHERE a.code LIKE '2101:%' AND as_of_date = ?", Long.class, day))
                .isPositive();

        assertThat(runEod(day, alice).status()).isEqualTo(401);
        assertThat(runEod(day, service("eod-recon-service")).status()).isEqualTo(401);
    }

    static String ops(String name) {
        return token("grant_type", "password", "client_id", "ops-console", "username", name, "password", name);
    }

    /** The rail's own list of payouts, plus money that arrived at the bank without any notification. */
    @Test
    void unannouncedMoneyIsFoundParkedAndReleasedByTwoPeople() {
        String eod = STACK.url("eod");
        long bob = available("2101:CASA:" + bobAccount);
        var sent = transferOut(user("alice"), "recon-out", "GOOD-001", 250_000);
        awaitStatus(sent.id(), "COMPLETED");
        assertThat(deposit(aliceAccount, 70_000, "recon-in").status()).isEqualTo(201);

        String today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh")).toString();
        String line = "{\"ref\":\"%s\",\"direction\":\"IN\",\"amount\":%d,\"currency\":\"VND\",\"valueDate\":\"" + today
                + "\"}";
        String paidOut = RestClient.create().get().uri(STACK.url("rail") + "/statement-lines").retrieve()
                .body(String.class);
        assertThat(paidOut).contains(sent.id());
        String statement = "{\"source\":\"rail-simulator\",\"statementDate\":\"" + today + "\",\"lines\":["
                + line.formatted("recon-in", 70_000) + "," + line.formatted("mystery", 300_000)
                + (paidOut.equals("[]") ? "]" : "," + paidOut.substring(1)) + "}";
        String operator = service("eod-operator");
        assertThat(post(eod + "/recon/statements", operator, null, statement).status()).isEqualTo(200);
        assertThat(post(eod + "/recon/statements", operator, null, statement).status()).isEqualTo(200);

        var breaks = STACK.db("eod").queryForList("SELECT id, ref, type, status FROM recon_breaks");
        assertThat(breaks).singleElement().satisfies(b -> {
            assertThat(b.get("ref")).isEqualTo("mystery");
            assertThat(b.get("type")).isEqualTo("MISSING_INTERNAL");
            assertThat(b.get("status")).isEqualTo("PARKED");
        });
        assertThat(available("2901:Suspense")).isEqualTo(300_000);

        String propose = eod + "/recon/breaks/" + breaks.getFirst().get("id") + "/proposals";
        String proposal = "{\"creditorAccountId\":\"%s\",\"reason\":\"note names Bob\"}".formatted(bobAccount);
        assertThat(post(propose, ops("oscar"), null, proposal).status()).as("a checker cannot propose").isEqualTo(403);
        assertThat(post(propose, user("bob"), null, proposal).status()).as("a customer").isEqualTo(401);
        // otto has both roles, and still cannot approve what otto proposed.
        var made = post(propose, ops("otto"), null, proposal);
        assertThat(made.status()).isEqualTo(200);
        String approve = eod + "/recon/approvals/" + made.body().get("id") + "/approve";
        assertThat(post(approve, ops("otto"), null, "{}").status()).isEqualTo(403);
        assertThat(post(approve, ops("olga"), null, "{}").status()).as("a maker cannot approve").isEqualTo(403);
        assertThat(available("2901:Suspense")).isEqualTo(300_000);

        assertThat(post(approve, ops("oscar"), null, "{}").status()).isEqualTo(200);
        assertThat(post(approve, ops("oscar"), null, "{}").status()).isEqualTo(200);
        assertThat(available("2901:Suspense")).isZero();
        assertThat(available("2101:CASA:" + bobAccount)).isEqualTo(bob + 300_000);
        assertThat(entries("recon-break:" + breaks.getFirst().get("id")))
                .containsExactly("SUSPENSE_PARK", "SUSPENSE_SETTLE");
    }

    @Test
    void theLedgerOnlyListensToItsOwnServices() {
        String url = STACK.url("ledger") + "/ledger/entries";
        assertThat(post(url, user("alice"), null, "{}").status()).isEqualTo(401);
        assertThat(post(url, service("account-service"), null, "{}").status()).isEqualTo(403);
        assertThat(transfer(user("bob"), "steal", 1_000).status()).isEqualTo(404);
    }
}
