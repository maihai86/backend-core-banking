package com.cbpoc.ledger;

import com.cbpoc.ledger.application.BusinessDayService;
import com.cbpoc.ledger.application.BusinessDayService.DayNotClosedException;
import com.cbpoc.ledger.application.BusinessDayService.Result;
import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.Side;
import com.cbpoc.ledger.domain.ValueDateMovement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.cbpoc.ledger.Fixtures.BANK;
import static com.cbpoc.ledger.Fixtures.deposit;
import static com.cbpoc.ledger.Fixtures.line;
import static com.cbpoc.ledger.Fixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Moves the business day, so it does not share its database with other test classes. */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
@DirtiesContext
class BusinessDayTest {

    @Autowired BusinessDayService days;
    @Autowired PostingService posting;
    @Autowired LedgerAccountService accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PostgreSQLContainer postgres;
    Fixtures fx;
    LocalDate day;

    @BeforeEach
    void setUp() {
        fx = new Fixtures(accounts, posting, jdbc);
        day = openDay();
        // Every test starts with all earlier days closed.
        jdbc.queryForList("SELECT business_date FROM business_days WHERE status = 'CLOSING' ORDER BY 1", LocalDate.class)
                .forEach(d -> assertThat(days.close(d)).isEqualTo(new Result.Done()));
    }

    LocalDate openDay() {
        return jdbc.queryForObject("SELECT business_date FROM business_days WHERE status = 'OPEN'", LocalDate.class);
    }

    Long snapshot(String code, LocalDate asOf) {
        return jdbc.queryForObject("SELECT s.booked FROM balance_snapshots s JOIN ledger_accounts a "
                + "ON a.id = s.ledger_account_id WHERE a.code = ? AND s.as_of_date = ?", Long.class, code, asOf);
    }

    @Test
    void closingIsRepeatableAndIgnoresTheNextDay() {
        String a = fx.newCasa("A");
        fx.fund(a, 1_000);
        assertThat(days.close(day)).isInstanceOf(Result.Refused.class);
        assertThat(days.cutOff(day, day.plusDays(1))).isEqualTo(new Result.CutOff(day.plusDays(1)));
        fx.fund(a, 500);                                            // booked on the next day
        assertThat(days.cutOff(day, day.plusDays(9))).isEqualTo(new Result.CutOff(day.plusDays(1)));
        assertThat(openDay()).isEqualTo(day.plusDays(1));

        assertThat(days.close(day)).isEqualTo(new Result.Done());
        assertThat(days.close(day)).isEqualTo(new Result.Done());
        assertThat(snapshot(a, day)).isEqualTo(1_000);

        days.cutOff(day.plusDays(1), day.plusDays(4));
        assertThat(days.close(day.plusDays(1))).isEqualTo(new Result.Done());
        assertThat(snapshot(a, day.plusDays(1))).isEqualTo(1_500);
    }

    @Test
    void aDayWaitsForTheDayBefore() {
        days.cutOff(day, day.plusDays(1));
        days.cutOff(day.plusDays(1), day.plusDays(2));
        assertThat(days.close(day.plusDays(1))).isInstanceOf(Result.Refused.class);
        assertThat(days.close(day)).isEqualTo(new Result.Done());
        assertThat(days.close(day.plusDays(1))).isEqualTo(new Result.Done());
    }

    @Test
    void aTamperedBalanceKeepsTheDayOpenForInvestigationWhilePostingGoesOn() {
        String a = fx.newCasa("T");
        fx.fund(a, 1_000);
        days.cutOff(day, day.plusDays(1));
        var su = TestcontainersConfiguration.superuserJdbc(postgres);
        String change = "UPDATE balances SET booked = booked + ?, available = available + ? WHERE ledger_account_id = "
                + "(SELECT id FROM ledger_accounts WHERE code = ?)";
        su.update(change, 1, 1, a);

        assertThat(days.close(day)).isInstanceOfSatisfying(Result.CheckFailed.class,
                f -> assertThat(f.problems()).singleElement().asString().contains(a));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM balance_snapshots WHERE as_of_date = ?", Long.class, day))
                .isZero();
        assertThat(posting.post(deposit(UUID.randomUUID(), a, 10))).isInstanceOf(PostResult.Posted.class);

        su.update(change, 0, 1, a);                                 // now booked is off by 1 and available by 2
        assertThat(days.close(day)).isInstanceOf(Result.CheckFailed.class);
        su.update(change, -1, -2, a);
        assertThat(days.close(day)).isEqualTo(new Result.Done());
    }

    @Test
    void anEntryWithoutPostingsIsFound() {
        var su = TestcontainersConfiguration.superuserJdbc(postgres);
        days.cutOff(day, day.plusDays(1));
        Long id = su.queryForObject("INSERT INTO journal_entries (transaction_id, entry_type, booking_date, value_date, "
                + "request_hash, created_by) VALUES (gen_random_uuid(), 'X', ?, ?, 'h', 'x') RETURNING id", Long.class,
                day, day);
        assertThat(days.close(day)).isInstanceOfSatisfying(Result.CheckFailed.class,
                f -> assertThat(f.problems()).singleElement().asString().contains("entry " + id));
        // Only for this test's cleanup: a real day would be closed by a documented exception.
        su.execute("ALTER TABLE journal_entries DISABLE TRIGGER journal_no_mutation");
        su.update("DELETE FROM journal_entries WHERE id = ?", id);
        su.execute("ALTER TABLE journal_entries ENABLE TRIGGER journal_no_mutation");
    }

    @Test
    void movementsAreNetPerValueDateAndOnlyForClosedDays() {
        String a = fx.newCasa("M1");
        String b = fx.newCasa("M2");
        fx.fund(a, 1_000);
        posting.post(transfer(UUID.randomUUID(), a, b, 300, 0));
        LocalDate earlier = LocalDate.now().minusDays(3);
        posting.post(new PostRequest(UUID.randomUUID(), "DEPOSIT", null, earlier, null, "test",
                List.of(line(BANK, Side.DR, 50), line(a, Side.CR, 50))));
        days.cutOff(day, day.plusDays(1));
        assertThatThrownBy(() -> days.movements(day, "2101:CASA:", "", LocalDate.EPOCH, 10))
                .isInstanceOf(DayNotClosedException.class);
        days.close(day);

        var paged = new ArrayList<ValueDateMovement>();
        String code = "";
        LocalDate valueDate = LocalDate.EPOCH;
        for (var page = days.movements(day, "2101:CASA:M", code, valueDate, 1); !page.isEmpty();
             page = days.movements(day, "2101:CASA:M", code, valueDate, 1)) {
            paged.addAll(page);
            code = page.getLast().accountCode();
            valueDate = page.getLast().valueDate();
        }
        assertThat(paged).containsExactlyInAnyOrder(new ValueDateMovement(a, earlier, 50),
                new ValueDateMovement(a, LocalDate.now(), 700), new ValueDateMovement(b, LocalDate.now(), 300));
    }

    @Test
    void daysCloseCorrectlyUnderConstantTraffic() throws Exception {
        String a = fx.newCasa("L1");
        String b = fx.newCasa("L2");
        fx.fund(a, 1_000_000);
        var stop = new AtomicBoolean();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var workers = new ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 8; i++) {
                workers.add(pool.submit(() -> {
                    int posted = 0;
                    while (!stop.get()) {
                        assertThat(posting.post(transfer(UUID.randomUUID(), a, b, 1, 0)))
                                .isInstanceOf(PostResult.Posted.class);
                        posted++;
                    }
                    return posted;
                }));
            }
            try {
                for (int i = 0; i < 10; i++) {
                    LocalDate d = day.plusDays(i);
                    Thread.sleep(50);
                    assertThat(days.cutOff(d, d.plusDays(1))).isEqualTo(new Result.CutOff(d.plusDays(1)));
                    assertThat(days.close(d)).as("close " + d).isEqualTo(new Result.Done());
                }
            } finally {
                stop.set(true);
            }
            int posted = 0;
            for (var w : workers) {
                posted += w.get();
            }
            assertThat(posted).isPositive();
            assertThat(fx.booked(b)).isEqualTo(posted);
        }
        LocalDate last = day.plusDays(9);
        assertThat(snapshot(b, last)).isPositive().isEqualTo(jdbc.queryForObject("SELECT sum(amount) FROM postings p "
                + "JOIN ledger_accounts a ON a.id = p.ledger_account_id WHERE a.code = ? AND booking_date <= ?",
                Long.class, b, last));
    }
}
