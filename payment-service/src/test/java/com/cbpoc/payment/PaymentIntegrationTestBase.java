package com.cbpoc.payment;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.cbpoc.payment.application.Ledger;
import com.cbpoc.payment.application.Rail;
import com.cbpoc.payment.domain.LedgerEntry;
import com.cbpoc.payment.domain.PaymentOrder;
import com.cbpoc.platform.testsupport.TestJwts;
import org.jooq.DSLContext;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Real HTTP, real signed tokens, real Postgres and Kafka. Only the ledger and the rail are doubles. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "cbpoc.payment.lease-seconds=2", "cbpoc.payment.recovery-after-seconds=1",
        "cbpoc.payment.recovery-interval-ms=500", "cbpoc.rail.poll-interval-ms=200", "cbpoc.rail.backoff-seconds=1"})
@Import({TestcontainersConfiguration.class, PaymentIntegrationTestBase.Doubles.class})
abstract class PaymentIntegrationTestBase {

    /** Idempotent by transactionId like the real one, and records whether calls for one order ever overlap. */
    static class FakeLedger implements Ledger {
        final Map<UUID, LedgerEntry> posted = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> active = new ConcurrentHashMap<>();
        final Set<String> overlapped = ConcurrentHashMap.newKeySet();
        final AtomicLong ids = new AtomicLong();
        final AtomicInteger lostResponses = new AtomicInteger();
        final AtomicInteger outages = new AtomicInteger();
        volatile boolean insufficient;
        volatile boolean broken;
        volatile long delayMillis;

        @Override
        public Result post(LedgerEntry entry) {
            calls.computeIfAbsent(entry.orderRef(), k -> new AtomicInteger()).incrementAndGet();
            var running = active.computeIfAbsent(entry.orderRef(), k -> new AtomicInteger());
            if (running.incrementAndGet() > 1) {
                overlapped.add(entry.orderRef());
            }
            try {
                Thread.sleep(delayMillis);
                if (outages.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new IllegalStateException("connection refused");
                }
                if (broken) {
                    return null; // provokes an unexpected error inside PaymentService
                }
                if (insufficient) {
                    return new Result.Refused("INSUFFICIENT_FUNDS");
                }
                if (entry.entryType().equals("OUTBOUND_SETTLE")
                        && !"SETTLE".equals(outcomes.computeIfAbsent(entry.orderRef(), k -> "SETTLE"))) {
                    return new Result.Refused("LEDGER_REJECTED");
                }
                LedgerEntry before = posted.putIfAbsent(entry.transactionId(), entry);
                assertThat(before == null || before.equals(entry)).as("same id, same payload").isTrue();
                if (lostResponses.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                    throw new IllegalStateException("read timed out");
                }
                return new Result.Posted(ids.incrementAndGet());
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                running.decrementAndGet();
            }
        }

        /** SETTLE xor REVERSE per order, like step 3 of the real post(). */
        final Map<String, String> outcomes = new ConcurrentHashMap<>();
        final Map<UUID, String> reversed = new ConcurrentHashMap<>();

        @Override
        public Result reverseOrder(long entryId, UUID transactionId, String orderRef) {
            if (outages.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                throw new IllegalStateException("connection refused");
            }
            if (!"REVERSE".equals(outcomes.computeIfAbsent(orderRef, k -> "REVERSE"))) {
                return new Result.Refused("LEDGER_REJECTED");
            }
            reversed.put(transactionId, orderRef);
            return new Result.Posted(ids.incrementAndGet());
        }

        long effective(String orderRef) {
            return posted.values().stream().filter(e -> e.orderRef().equals(orderRef)).count();
        }

        List<String> steps(String orderRef) {
            var steps = new ArrayList<>(posted.values().stream().filter(e -> e.orderRef().equals(orderRef))
                    .map(LedgerEntry::entryType).sorted().toList());
            reversed.values().stream().filter(orderRef::equals).forEach(o -> steps.add("OUTBOUND_REVERSE"));
            return steps;
        }
    }

    /** Answers are scripted per creditor account number; the last one repeats. An exception means "no answer". */
    static class FakeRail implements Rail {
        final Map<String, Deque<Object>> scripts = new ConcurrentHashMap<>();
        final Map<UUID, List<String>> calls = new ConcurrentHashMap<>();
        final Map<UUID, String> accountOf = new ConcurrentHashMap<>();

        /** Returns a fresh account number that behaves as scripted. */
        String account(Object... answers) {
            String accountNo = "ACC-" + UUID.randomUUID().toString().substring(0, 8);
            scripts.put(accountNo, new ConcurrentLinkedDeque<>(List.of(answers)));
            return accountNo;
        }

        @Override
        public Answer send(PaymentOrder order) {
            accountOf.put(order.id(), order.creditorAccountNo());
            return next(order.id(), "send");
        }

        @Override
        public Answer query(UUID orderId) {
            return next(orderId, "query");
        }

        private Answer next(UUID id, String call) {
            calls.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>()).add(call);
            var script = scripts.get(accountOf.get(id));
            Object answer = script.size() > 1 ? script.poll() : script.peek();
            if (answer instanceof RuntimeException e) {
                throw e;
            }
            return new Answer((Status) answer, "TEST");
        }
    }

    static class Doubles {
        @Bean
        @Primary
        FakeRail fakeRail() {
            return new FakeRail();
        }

        @Bean
        @Primary
        FakeLedger fakeLedger() {
            return new FakeLedger();
        }
    }

    record Answer(int status, Map<?, ?> body, String retryAfter) {
        String text(String field) {
            return String.valueOf(body.get(field));
        }
    }

    record Customer(UUID user, UUID party, UUID account) {
        String token() {
            return TestJwts.token(user.toString(), "channel-demo", "payment-service", "payment:create");
        }
    }

    /** Not in a DynamicPropertyRegistrar bean: Boot picks the JwtDecoder before beans are created. */
    @DynamicPropertySource
    static void localKey(DynamicPropertyRegistry registry) {
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", () -> "");
        registry.add("spring.security.oauth2.resourceserver.jwt.public-key-location", TestJwts::publicKeyLocation);
    }

    @LocalServerPort int port;
    @Autowired FakeLedger ledger;
    @Autowired FakeRail rail;
    @Autowired DSLContext dsl;
    @Autowired KafkaTemplate<String, String> kafka;
    Customer alice;
    Customer bob;

    @BeforeEach
    void twoCustomers() throws Exception {
        ledger.insufficient = false;
        ledger.delayMillis = 0;
        alice = onboard("T1");
        bob = onboard("T1");
    }

    /** Through the real consumers, with the exact fields party-service and account-service publish. */
    Customer onboard(String tier) throws Exception {
        var c = new Customer(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        kafka.send("account.opened", c.account().toString(), """
                {"eventId":"%s","accountId":"%s","partyId":"%s","productCode":"CASA-STD",
                 "ledgerAccountCode":"2101:CASA:%s","currency":"VND"}
                """.formatted(UUID.randomUUID(), c.account(), c.party(), c.account())).get(30, TimeUnit.SECONDS);
        kafka.send("party.kyc-tier-changed", c.party().toString(), """
                {"eventId":"%s","partyId":"%s","userId":"%s","oldTier":"T0","newTier":"%s",
                 "effectiveAt":"2026-12-22T03:04:05.123456Z"}
                """.formatted(UUID.randomUUID(), c.party(), c.user(), tier)).get(30, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(60)).until(() -> (Long) dsl.fetchValue("""
                SELECT count(*) FROM account_view a JOIN party_view p USING (party_id) WHERE a.account_id = ?
                """, c.account()) == 1);
        return c;
    }

    Answer call(String path, String token, String key, String json) {
        return RestClient.create("http://localhost:" + port).post().uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> {
                    if (token != null) {
                        h.setBearerAuth(token);
                    }
                    if (key != null) {
                        h.set("Idempotency-Key", key);
                    }
                })
                .body(json)
                .exchange((request, response) -> new Answer(response.getStatusCode().value(),
                        response.getHeaders().getContentLength() == 0 ? Map.of() : response.bodyTo(Map.class),
                        response.getHeaders().getFirst("Retry-After")));
    }

    static String transferJson(Customer from, Customer to, long amount) {
        return """
                {"debtorAccountId":"%s","creditorAccountId":"%s","amount":%d,"currency":"VND"}
                """.formatted(from.account(), to.account(), amount);
    }

    Answer transfer(Customer from, Customer to, long amount, String key) {
        return call("/payments", from.token(), key, transferJson(from, to, amount));
    }

    long used(Customer c, String prefix) {
        return ((Number) dsl.fetchValue("SELECT COALESCE(sum(used_amount), 0) FROM limit_counters "
                + "WHERE party_id = ? AND period LIKE ?", c.party(), prefix + "%")).longValue();
    }

    static <T> List<T> inParallel(int n, Callable<T> task) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<T>();
            for (var f : pool.invokeAll(java.util.Collections.nCopies(n, task))) {
                results.add(f.get());
            }
            return results;
        }
    }

    int getStatus(String id, String token) {
        return RestClient.create("http://localhost:" + port).get().uri("/payments/{id}", id)
                .headers(h -> h.setBearerAuth(token))
                .exchange((request, response) -> response.getStatusCode().value());
    }
}
