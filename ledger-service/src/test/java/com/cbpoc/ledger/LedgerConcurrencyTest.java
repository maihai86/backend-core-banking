package com.cbpoc.ledger;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.infrastructure.persistence.DayGate;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.cbpoc.ledger.Fixtures.deposit;
import static com.cbpoc.ledger.Fixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerConcurrencyTest {

    @Autowired PostingService posting;
    @Autowired LedgerAccountService accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PostgreSQLContainer postgres;
    @Autowired MeterRegistry meterRegistry;
    Fixtures fx;

    @BeforeEach
    void setUp() {
        fx = new Fixtures(accounts, posting, jdbc);
    }

    private double retriesSoFar() {
        return meterRegistry.get("ledger.post.retries").counter().count();
    }

    @Test
    void concurrentRetriesOfOneTransactionPostExactlyOnce() throws Exception {
        String a = fx.newCasa("A");
        PostRequest req = deposit(UUID.randomUUID(), a, 7_000);
        List<Future<PostResult>> futures = new ArrayList<>();
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 16; i++) {
                futures.add(vt.submit(() -> posting.post(req)));
            }
        }
        List<PostResult> results = new ArrayList<>();
        for (var f : futures) {
            results.add(f.get());
        }

        long posted = results.stream().filter(r -> r instanceof PostResult.Posted).count();
        long duplicates = results.stream().filter(r -> r instanceof PostResult.Duplicate).count();
        assertThat(posted).isEqualTo(1);
        assertThat(duplicates).isEqualTo(15);
        assertThat(fx.entriesWith(req.transactionId())).isEqualTo(1);
        assertThat(fx.booked(a)).isEqualTo(7_000);
    }

    @Test
    void oppositeTransfersNeverDeadlockBecauseLockOrderIsGlobal() throws Exception {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        fx.fund(b, 1_000_000);
        double retriesBefore = retriesSoFar();
        List<Future<PostResult>> futures = new ArrayList<>();
        try (ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                boolean aToB = i % 2 == 0;
                futures.add(vt.submit(() -> posting.post(
                        transfer(UUID.randomUUID(), aToB ? a : b, aToB ? b : a, 1, 0))));
            }
        }
        for (var f : futures) {
            assertThat(f.get()).isInstanceOf(PostResult.Posted.class);
        }
        assertThat(retriesSoFar() - retriesBefore).as("no 40P01 deadlock retries").isZero();
        assertThat(fx.booked(a) + fx.booked(b)).isEqualTo(2_000_000);
    }

    /** Polls pg_stat_activity (as superuser) until a ledger_svc backend waits on a lock, proving post() is blocked. */
    private void awaitPostingBlockedOnLock() throws InterruptedException {
        JdbcTemplate su = TestcontainersConfiguration.superuserJdbc(postgres);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = su.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE usename = ? AND wait_event_type = 'Lock'
                    """, Integer.class, TestcontainersConfiguration.APP_USER);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(20);
        }
        fail("posting backend never waited on a lock within 10 s");
    }

    /** Ops-side freeze (01): lock the account's balances rows FOR UPDATE, then change the account row. */
    private Connection lockBalancesAndUpdateAccount(String code, String setClause) throws Exception {
        Connection ops = TestcontainersConfiguration.superuserDataSource(postgres).getConnection();
        ops.setAutoCommit(false);
        try (PreparedStatement lock = ops.prepareStatement("""
                SELECT 1 FROM balances WHERE ledger_account_id = (SELECT id FROM ledger_accounts WHERE code = ?)
                FOR UPDATE""");
             PreparedStatement update = ops.prepareStatement(
                     "UPDATE ledger_accounts SET " + setClause + " WHERE code = ?")) {
            lock.setString(1, code);
            lock.executeQuery().close();
            update.setString(1, code);
            update.executeUpdate();
        }
        return ops;
    }

    @Test
    void statusIsRecheckedAfterTheBalanceLockIsHeld() throws Exception {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000);
        try (Connection freezer = lockBalancesAndUpdateAccount(a, "status = 'FROZEN'");
             ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<PostResult> pending = vt.submit(() -> posting.post(transfer(UUID.randomUUID(), a, b, 100, 0)));

            awaitPostingBlockedOnLock();
            assertThat(pending.isDone()).isFalse();
            freezer.commit();

            assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(new PostResult.Rejected("account " + a + " is FROZEN"));
        }
        assertThat(fx.available(a)).isEqualTo(1_000);
    }

    /** Step 6 re-reads allow_negative in-tx: the pre-tx snapshot (allow_negative = true) must not authorise the debit. */
    @Test
    void allowNegativeIsRereadAfterTheBalanceLockIsHeld() throws Exception {
        String a = "2101:CASA:N-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.open(a, AccountType.LIABILITY, "VND", "N", true);
        String b = fx.newCasa("B");
        fx.fund(a, 1_000);
        try (Connection ops = lockBalancesAndUpdateAccount(a, "allow_negative = false");
             ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<PostResult> pending = vt.submit(() -> posting.post(transfer(UUID.randomUUID(), a, b, 5_000, 0)));

            awaitPostingBlockedOnLock();
            ops.commit();

            assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(new PostResult.InsufficientFunds(a));
        }
        assertThat(fx.available(a)).isEqualTo(1_000);
    }

    /** Permanently moves the OPEN business day forward, so the shared context (and its container) is discarded after. */
    @Test
    @DirtiesContext
    void dayGateBlocksPostingDuringCutOffAndBooksOnTheNextDay() throws Exception {
        String a = fx.newCasa("A");
        LocalDate closing;
        // Cut-off is an ops action: ledger_svc only has SELECT on business_days, so it runs as the superuser.
        try (Connection cutOff = TestcontainersConfiguration.superuserDataSource(postgres).getConnection();
             ExecutorService vt = Executors.newVirtualThreadPerTaskExecutor()) {
            cutOff.setAutoCommit(false);
            try (Statement s = cutOff.createStatement()) {
                s.executeQuery("SELECT pg_advisory_xact_lock(" + DayGate.DAY_GATE_KEY + ")").close();
                try (ResultSet rs = s.executeQuery(
                        "UPDATE business_days SET status = 'CLOSING' WHERE status = 'OPEN' RETURNING business_date")) {
                    rs.next();
                    closing = rs.getObject(1, LocalDate.class);
                }
            }
            try (PreparedStatement open = cutOff.prepareStatement(
                    "INSERT INTO business_days (business_date, status) VALUES (?, 'OPEN')")) {
                open.setObject(1, closing.plusDays(1));
                open.executeUpdate();
            }
            Future<PostResult> pending = vt.submit(() -> posting.post(deposit(UUID.randomUUID(), a, 50)));

            awaitPostingBlockedOnLock();
            assertThat(pending.isDone()).isFalse();
            cutOff.commit();

            PostResult result = pending.get(10, TimeUnit.SECONDS);
            assertThat(result).isInstanceOfSatisfying(PostResult.Posted.class, p ->
                    assertThat(jdbc.queryForObject("SELECT booking_date FROM journal_entries WHERE id = ?",
                            LocalDate.class, p.entryId())).isEqualTo(closing.plusDays(1)));
        }
    }
}
