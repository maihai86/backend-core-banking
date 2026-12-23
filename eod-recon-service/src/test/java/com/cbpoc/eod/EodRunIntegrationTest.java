package com.cbpoc.eod;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.domain.Accrual;
import com.cbpoc.eod.domain.InterestEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 5% a year. 2027-01-29 is a Friday and the last business day of January. */
class EodRunIntegrationTest {

    static final LocalDate MON = LocalDate.of(2027, 1, 11);
    static final LocalDate FRI = LocalDate.of(2027, 1, 15);
    static final LocalDate MONTH_END = LocalDate.of(2027, 1, 29);
    static final String PAYABLE = "2201:Accrued-Interest-Payable";

    World world;

    World world(LocalDate firstDay) throws Exception {
        world = new World(firstDay);
        return world;
    }

    @AfterEach
    void close() {
        world.close();
    }

    static void assertStops(World w, LocalDate day, String errorCode) {
        assertThatThrownBy(() -> w.eod.run(day)).isInstanceOfSatisfying(EodException.class,
                e -> assertThat(e.errorCode()).isEqualTo(errorCode));
    }

    @Test
    void runningADayTwiceChangesNothing() throws Exception {
        var w = world(MON);
        w.ledger.customer("a", MON, 10_000_000);
        var first = w.eod.run(MON);
        var entries = Map.copyOf(w.ledger.entries);
        int calls = w.ledger.calls;

        assertThat(w.eod.run(MON)).isEqualTo(first);
        assertThat(w.ledger.calls).isEqualTo(calls);
        assertThat(w.ledger.entries).isEqualTo(entries).hasSize(1);
        assertThat(entries.values().iterator().next()).satisfies(e -> {
            assertThat(e.valueDate()).isEqualTo(MON);
            assertThat(e.lines()).containsExactly(
                    new InterestEntry.Line("5101:Interest-Expense", "DR", 1_370, "VND"),
                    new InterestEntry.Line(PAYABLE, "CR", 1_370, "VND"));
        });
    }

    /** The done-criterion of P5 at its hardest: whichever call to the ledger fails, the rerun ends in the same books. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFaultAtAnyCallAndARerunGiveTheSameBooks(boolean responseLost) throws Exception {
        List<?> expected = null;
        for (int failAt = -1; ; failAt++) {
            try (var w = world(MONTH_END)) {
                w.ledger.customer("a", MONTH_END, 10_000_000);
                w.ledger.customer("b", MONTH_END, 7_000_001);
                w.ledger.customer("b", MONTH_END.minusDays(3), 5_000_000);
                w.ledger.customer("c", MONTH_END, 1);                // earns less than half a VND
                w.ledger.failAt = failAt;
                w.ledger.responseLost = responseLost;
                boolean failed = false;
                try {
                    w.eod.run(MONTH_END);
                } catch (IllegalStateException e) {
                    failed = true;
                    w.eod.run(MONTH_END);
                }
                var books = List.of(List.copyOf(w.ledger.entries.values()), List.copyOf(w.ledger.booked),
                        w.jdbc.queryForList("SELECT * FROM accrual_runs ORDER BY account_code"));
                if (failAt == -1) {
                    expected = books;
                    assertThat(w.ledger.entries).hasSize(4);         // E6 and E7 for a and b, nothing for c
                } else if (!failed) {
                    assertThat(failAt).as("every call was tried").isGreaterThan(7);
                    return;
                }
                assertThat(books).as("fault at call " + failAt).isEqualTo(expected);
            }
        }
    }

    @Test
    void mondayCoversTheWeekendAndCorrectsWhatCameAfterTheFridayCutOff() throws Exception {
        var w = world(FRI);
        LocalDate monday = FRI.plusDays(3);
        w.ledger.customer("a", FRI, 10_000_000);
        w.eod.run(FRI);
        assertThat(w.ledger.openDay).isEqualTo(monday);
        w.ledger.customer("late", FRI, 10_000_000);                  // Friday 22:01, booked on Monday
        w.ledger.customer("sunday", FRI.plusDays(2), 10_000_000);
        w.eod.run(monday);

        assertThat(w.posted("a", FRI)).isEqualTo(1_370);
        assertThat(w.posted("a", monday)).isEqualTo(4_109);          // 5,479 for 4 days in total
        assertThat(w.posted("late", monday)).isEqualTo(5_479);
        assertThat(w.posted("sunday", monday)).isEqualTo(2_740);
        assertThat(w.jdbc.queryForList("SELECT account_code FROM accrual_runs WHERE back_value_units <> 0",
                String.class)).containsExactly("2101:CASA:late");
    }

    @Test
    void capitalizedInterestIsPaidOutOnceAndEarnsInterestFromTheNextDay() throws Exception {
        var w = world(MONTH_END);
        long principal = 1_000_000_000_000L;
        long interest = 136_986_301;                                 // principal x 5% / 365
        w.ledger.customer("a", MONTH_END, principal);
        w.eod.run(MONTH_END);
        assertThat(w.ledger.balance("2101:CASA:a")).isEqualTo(principal + interest);
        assertThat(w.ledger.balance(PAYABLE)).isZero();

        LocalDate monday = LocalDate.of(2027, 2, 1);
        w.eod.run(monday);
        // 3 days on the capitalized balance, and no correction for the day it was earned.
        assertThat(w.posted("a", monday)).isEqualTo(Math.round((principal + interest) * 0.05 / 365 * 3));
        assertThat(w.jdbc.queryForObject("SELECT sum(abs(back_value_units)) FROM accrual_runs", Long.class)).isZero();
    }

    @Test
    void aFailedSelfCheckStopsInterestButNotTheNextCutOff() throws Exception {
        var w = world(MON);
        w.ledger.customer("a", MON, 10_000_000);
        w.ledger.selfCheckFails = true;
        assertStops(w, MON, "LEDGER_SELF_CHECK_FAILED");
        assertStops(w, MON.plusDays(1), "EARLIER_DAY_INCOMPLETE");
        assertThat(w.ledger.openDay).isEqualTo(MON.plusDays(2));
        assertThat(w.ledger.entries).isEmpty();

        w.ledger.selfCheckFails = false;
        w.eod.run(MON);
        w.eod.run(MON.plusDays(1));
        assertThat(w.ledger.entries).hasSize(2);
    }

    @Test
    void anUnknownOrFutureDayLeavesNothingBehind() throws Exception {
        var w = world(MON);
        assertStops(w, MON.minusDays(1), "LEDGER_REJECTED");
        assertStops(w, LocalDate.of(2028, 1, 2), "DAY_NOT_OVER");
        assertThat(w.eod.run(MON).status()).isEqualTo("COMPLETED");
    }

    @Test
    void aNewRateDoesNotChangeADayThatHasStarted() throws Exception {
        var w = world(MON);
        w.ledger.customer("a", MON, 10_000_000);
        w.ledger.failAt = 1;                                         // close()
        assertThatThrownBy(() -> w.eod.run(MON)).isInstanceOf(IllegalStateException.class);
        var newRate = w.serviceWithRate(1_000);
        newRate.run(MON);
        newRate.run(MON.plusDays(1));
        assertThat(w.posted("a", MON)).isEqualTo(1_370);
        assertThat(w.posted("a", MON.plusDays(1))).isEqualTo(2_740);
    }

    @Test
    void onlyOneRunAtATime() throws Exception {
        var w = world(MON);
        w.repo.exclusively(() -> {
            assertStops(w, MON, "ALREADY_RUNNING");
            return null;
        });
        assertThat(w.eod.run(MON).status()).isEqualTo("COMPLETED");
    }

    /**
     * Reference model: in whatever order postings arrive, all runs together must have counted exactly
     * sum over calendar days of (final balance by value date) x rate, computed here day by day.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3})
    void interestOfAllRunsEqualsADayByDayCalculation(long seed) throws Exception {
        var w = world(MON);
        var random = new Random(seed);
        for (String account : List.of("a", "b", "c")) {
            w.ledger.customer(account, MON, 200_000_000);
        }
        LocalDate last = null;
        while (!w.ledger.openDay.isAfter(LocalDate.of(2027, 4, 5))) {
            last = w.ledger.openDay;
            for (int i = random.nextInt(4); i > 0; i--) {
                LocalDate valueDate = last.minusDays(random.nextInt(6));
                w.ledger.customer(List.of("a", "b", "c").get(random.nextInt(3)),
                        valueDate.isBefore(MON) ? MON : valueDate, random.nextLong(-1_000_000, 3_000_000));
            }
            w.eod.run(last);
        }
        var expected = new HashMap<String, BigInteger>();
        for (LocalDate d = MON; !d.isAfter(last); d = d.plusDays(1)) {
            for (var b : w.ledger.booked) {
                // What the last run itself posted is booked later and not part of any run yet.
                if (b.account().startsWith("2101:") && !b.bookingDate().isAfter(last) && !b.valueDate().isAfter(d)) {
                    expected.merge(b.account(), BigInteger.valueOf(b.net()).multiply(BigInteger.valueOf(500)),
                            BigInteger::add);
                }
            }
        }
        assertThat(expected).hasSize(3);
        expected.forEach((account, units) -> {
            var row = w.jdbc.queryForMap("SELECT sum(units) AS units, sum(posted_amount) AS posted, "
                    + "sum(capitalized) AS capitalized FROM accrual_runs WHERE account_code = ?", account);
            assertThat(((BigDecimal) row.get("units")).toBigIntegerExact()).as(account).isEqualTo(units);
            BigInteger drift = ((BigDecimal) row.get("posted")).toBigIntegerExact().multiply(Accrual.UNITS_PER_VND)
                    .subtract(units).abs();
            assertThat(drift.shiftLeft(1)).as("at most half a VND off after months")
                    .isLessThanOrEqualTo(Accrual.UNITS_PER_VND);
            assertThat((BigDecimal) row.get("capitalized")).isPositive();
        });
        assertThat(w.ledger.balance(PAYABLE)).isEqualTo(w.jdbc.queryForObject(
                "SELECT sum(posted_amount - capitalized) FROM accrual_runs", Long.class));
    }
}
