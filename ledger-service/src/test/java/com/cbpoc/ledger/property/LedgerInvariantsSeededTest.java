package com.cbpoc.ledger.property;

import com.cbpoc.ledger.LedgerApplication;
import com.cbpoc.ledger.TestcontainersConfiguration;
import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1 done-criterion: 10k concurrent posts -> sum DR = sum CR, balances = sum postings per account,
 * no account negative when allow_negative = false; retries with the same transaction_id never create a second entry.
 * Property test with fixed seeds (plan Task 14 Step 5b): jqwik is not used. Runs on its own Spring context and
 * Postgres container so global invariants are not affected by LedgerSchemaMigrationTest (plan R8).
 */
class LedgerInvariantsSeededTest {

    static final int OPS = 10_000;
    static final int WORKERS = 32;

    private static final Logger log = LoggerFactory.getLogger(LedgerInvariantsSeededTest.class);

    private static ConfigurableApplicationContext ctx;

    @BeforeAll
    static void startLedger() {
        ctx = new SpringApplicationBuilder(LedgerApplication.class, TestcontainersConfiguration.class)
                .run("--server.port=0");
    }

    @AfterAll
    static void stopLedger() {
        if (ctx != null) {
            ctx.close();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {20261212L, 42L, 7340001L})
    void invariantsHoldUnderConcurrentPosts(long seed) throws Exception {
        var runner = new ScenarioRunner(ctx.getBean(LedgerAccountService.class), ctx.getBean(PostingService.class));
        long start = System.nanoTime();
        ScenarioRunner.Outcome outcome = runner.run(Scenario.random(seed, OPS), WORKERS);
        long millis = (System.nanoTime() - start) / 1_000_000;

        Map<String, Long> counts = outcome.resultsByTx().values().stream()
                .flatMap(Collection::stream)
                .collect(Collectors.groupingBy(r -> r.getClass().getSimpleName(), TreeMap::new, Collectors.counting()));
        log.info("seed={} accounts={} requests={} outcomes={} in {} ms",
                seed, outcome.casaCodes().size(), OPS, counts, millis);
        assertThat(counts.values().stream().mapToLong(Long::longValue).sum())
                .as("every request got exactly one outcome").isEqualTo(OPS);

        LedgerInvariants.assertAll(ctx.getBean(JdbcTemplate.class), outcome);
    }
}
