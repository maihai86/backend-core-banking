package com.cbpoc.eod;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.cbpoc.eod.application.EodException;
import com.cbpoc.eod.domain.RailOrder;
import com.cbpoc.eod.domain.RailOrder.Status;
import com.cbpoc.eod.domain.StatementLine;
import com.cbpoc.eod.domain.StatementLine.Direction;
import com.cbpoc.eod.infrastructure.persistence.ReconRepository.Break;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real Postgres as eod_svc. Ledger and Payment are doubles here and real in MoneyFlowIT. */
class ReconIntegrationTest {

    static final LocalDate DAY = LocalDate.of(2027, 1, 12);
    static final String SUSPENSE = "2901:Suspense";
    static final UUID BOB = UUID.fromString("b0b00000-0000-4000-8000-000000000002");
    static final String BOB_CODE = "2101:CASA:" + BOB;

    World w;

    @BeforeEach
    void world() throws Exception {
        w = new World(DAY);
    }

    @AfterEach
    void close() {
        w.close();
    }

    static StatementLine line(String ref, Direction direction, long amount) {
        return new StatementLine(ref, direction, amount, "VND", DAY);
    }

    void order(String ref, Direction direction, long amount, Status status) {
        w.payments.orders.put(ref, new RailOrder(UUID.randomUUID(), direction, ref, amount, "VND", DAY, status));
    }

    List<Break> reconcile(LocalDate date, StatementLine... lines) {
        return w.recon.reconcile("rail", date, Arrays.asList(lines), "test");
    }

    static void assertRefused(String errorCode, Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(EodException.class,
                e -> assertThat(e.errorCode()).isEqualTo(errorCode));
    }

    double gauge(String status) {
        return w.metrics.get("recon.breaks").tag("status", status).gauge().value();
    }

    /** The done-criterion of P6. */
    @Test
    void unknownMoneyIsParkedOnceAndNeedsTwoPeopleToLeaveSuspense() {
        var mystery = line("mystery", Direction.IN, 300_000);
        order("known", Direction.IN, 5, Status.POSTED);
        var found = reconcile(DAY, mystery, line("known", Direction.IN, 5));
        assertThat(reconcile(DAY, mystery, line("known", Direction.IN, 5))).isEqualTo(found);

        assertThat(found).singleElement().satisfies(b -> {
            assertThat(b.type()).isEqualTo("MISSING_INTERNAL");
            assertThat(b.status()).isEqualTo("PARKED");
        });
        assertThat(w.ledger.balance(SUSPENSE)).isEqualTo(300_000);
        assertThat(gauge("PARKED")).isEqualTo(1);

        long id = found.getFirst().id();
        assertRefused("INVALID_REQUEST", () -> w.approvals.propose(id, null, "close it", "olga"));
        assertRefused("INVALID_REQUEST", () -> w.approvals.propose(id, BOB, " ", "olga"));
        long proposal = w.approvals.propose(id, BOB, "transfer note names Bob", "olga").id();
        assertRefused("ALREADY_PROPOSED", () -> w.approvals.propose(id, BOB, "again", "olga"));
        assertRefused("SAME_PERSON", () -> w.approvals.approve(proposal, "olga"));
        assertThat(w.ledger.balance(BOB_CODE)).isZero();

        var done = w.approvals.approve(proposal, "oscar");
        assertThat(w.approvals.approve(proposal, "oscar")).isEqualTo(done);
        assertThat(done.status()).isEqualTo("EXECUTED");
        assertThat(w.ledger.balance(BOB_CODE)).isEqualTo(300_000);
        assertThat(w.ledger.balance(SUSPENSE)).isZero();
        assertThat(gauge("PARKED")).isZero();
        assertThat(reconcile(DAY, mystery, line("known", Direction.IN, 5))).isEmpty();
        assertThat(w.ledger.entries).hasSize(2);
        assertThat(w.ledger.entries.values()).allSatisfy(e -> assertThat(e.valueDate()).isEqualTo(DAY));
    }

    @Test
    void theDatabaseAlsoRefusesOnePersonInBothRolesAndAnyChangeOfAProposal() {
        long id = reconcile(DAY, line("m", Direction.IN, 7)).getFirst().id();
        long proposal = w.approvals.propose(id, BOB, "r", "olga").id();
        assertThatThrownBy(() -> w.jdbc.update("UPDATE recon_approvals SET status = 'APPROVED', checker = maker "
                + "WHERE id = ?", proposal)).hasMessageContaining("maker_not_checker");
        assertThatThrownBy(() -> w.jdbc.update("UPDATE recon_approvals SET status = 'APPROVED' WHERE id = ?", proposal))
                .hasMessageContaining("decided_by_somebody");
        assertThatThrownBy(() -> w.jdbc.update("UPDATE recon_approvals SET creditor_account_id = gen_random_uuid()"))
                .hasStackTraceContaining("permission denied");
    }

    @Test
    void aRejectedOrImpossibleReleaseLeavesTheMoneyParkedForANewProposal() {
        long id = reconcile(DAY, line("m", Direction.IN, 7)).getFirst().id();
        long first = w.approvals.propose(id, BOB, "r", "olga").id();
        assertThat(w.approvals.reject(first, "oscar", "wrong Bob").status()).isEqualTo("REJECTED");
        assertRefused("WRONG_STATUS", () -> w.approvals.approve(first, "oscar"));

        var nobody = UUID.randomUUID();
        w.ledger.unknownAccount = "2101:CASA:" + nobody;
        long second = w.approvals.propose(id, nobody, "typo", "olga").id();
        assertRefused("LEDGER_REJECTED", () -> w.approvals.approve(second, "oscar"));
        assertThat(w.ledger.balance(SUSPENSE)).isEqualTo(7);

        w.approvals.approve(w.approvals.propose(id, BOB, "right one", "olga").id(), "oscar");
        assertThat(w.ledger.balance(BOB_CODE)).isEqualTo(7);
    }

    @Test
    void anOrderThatArrivesLateTakesTheMoneyOutOfSuspense() {
        var late = line("late", Direction.IN, 900);
        long id = reconcile(DAY, late).getFirst().id();
        long proposal = w.approvals.propose(id, BOB, "r", "olga").id();
        order("late", Direction.IN, 900, Status.POSTED);
        // Releasing now would pay the customer a second time.
        assertRefused("ORDER_ARRIVED", () -> w.approvals.approve(proposal, "oscar"));

        assertThat(reconcile(DAY, late)).isEmpty();
        assertThat(w.ledger.balance(SUSPENSE)).isZero();
        assertThat(w.ledger.balance("1101:Settlement-Bank")).as("only the order's own entry counts").isZero();
        assertRefused("WRONG_STATUS", () -> w.approvals.approve(proposal, "oscar"));
        assertThat(w.ledger.balance(BOB_CODE)).isZero();
    }

    @Test
    void anOrderThatArrivesAfterTheReleaseIsReportedAsPaidTwice() {
        var late = line("late", Direction.IN, 900);
        long id = reconcile(DAY, late).getFirst().id();
        long proposal = w.approvals.propose(id, BOB, "r", "olga").id();
        w.ledger.failAt = w.ledger.calls;
        w.ledger.responseLost = true;                                // released, but nobody knows yet
        assertThatThrownBy(() -> w.approvals.approve(proposal, "oscar")).isInstanceOf(IllegalStateException.class);
        order("late", Direction.IN, 900, Status.POSTED);
        assertThat(reconcile(DAY, late)).extracting(Break::status).containsExactly("PARKED");

        assertThat(w.approvals.approve(proposal, "oscar").status()).isEqualTo("EXECUTED");
        assertThat(w.ledger.balance(BOB_CODE)).isEqualTo(900);
        assertThat(reconcile(DAY, late)).extracting(Break::type).containsExactly("PAID_TWICE");
    }

    @Test
    void everyKindOfDifferenceIsNamedAndNothingElseIsPosted() {
        order("ok-in", Direction.IN, 10, Status.POSTED);
        order("ok-out", Direction.OUT, 10, Status.COMPLETED);
        order("one-off", Direction.OUT, 11, Status.COMPLETED);
        order("refunded", Direction.OUT, 10, Status.REVERSED);
        order("flying", Direction.OUT, 10, Status.UNKNOWN_AT_RAIL);
        order("failed", Direction.OUT, 10, Status.REVERSED);          // not on the statement: both sides agree
        var breaks = reconcile(DAY, line("ok-in", Direction.IN, 10), line("ok-out", Direction.OUT, 10),
                line("one-off", Direction.OUT, 10), line("refunded", Direction.OUT, 10),
                line("flying", Direction.OUT, 10), line("ghost", Direction.OUT, 10),
                line("ok-in", Direction.IN, 10));

        assertThat(breaks).extracting(b -> b.ref() + " " + b.type() + " " + b.status()).containsExactlyInAnyOrder(
                "one-off AMOUNT_MISMATCH OPEN", "refunded STATUS_MISMATCH OPEN", "ghost MISSING_INTERNAL OPEN",
                "ok-in DUPLICATE OPEN");
        assertThat(w.ledger.entries).isEmpty();
        assertThat(gauge("OPEN")).isEqualTo(4);

        order("flying", Direction.OUT, 10, Status.COMPLETED);
        long ghost = breaks.stream().filter(b -> b.ref().equals("ghost")).findFirst().orElseThrow().id();
        assertRefused("INVALID_REQUEST", () -> w.approvals.propose(ghost, BOB, "r", "olga"));
        w.approvals.approve(w.approvals.propose(ghost, null, "claimed back from the rail", "olga").id(), "oscar");
        assertThat(reconcile(DAY.plusDays(1))).extracting(Break::ref)
                .containsExactlyInAnyOrder("one-off", "refunded", "ok-in");
        assertThat(w.ledger.entries).isEmpty();
    }

    @Test
    void anOrderMissingAtTheBankIsABreakOnlyAfterTheGraceDayAndEndsWhenItShowsUp() {
        order("slow", Direction.OUT, 10, Status.COMPLETED);
        order("stuck", Direction.OUT, 10, Status.UNKNOWN_AT_RAIL);
        assertThat(reconcile(DAY)).isEmpty();
        assertThat(reconcile(DAY.plusDays(1))).extracting(b -> b.ref() + " " + b.type())
                .containsExactlyInAnyOrder("slow MISSING_EXTERNAL", "stuck MISSING_EXTERNAL");

        order("stuck", Direction.OUT, 10, Status.REVERSED);
        assertThat(reconcile(DAY.plusDays(2), line("slow", Direction.OUT, 10))).isEmpty();
    }

    @Test
    void invalidOrChangedStatementsAreRefused() {
        reconcile(DAY, line("a", Direction.IN, 1));
        assertRefused("STATEMENT_CHANGED", () -> reconcile(DAY, line("a", Direction.IN, 2)));
        assertRefused("INVALID_REQUEST", () -> reconcile(DAY.plusDays(1), line("a", Direction.IN, 0)));
        assertRefused("INVALID_REQUEST", () -> reconcile(LocalDate.of(2028, 1, 2)));
        assertRefused("INVALID_REQUEST", () -> w.recon.reconcile("other", DAY, List.of(), "test"));
        assertThat(w.ledger.balance(SUSPENSE)).isEqualTo(1);
    }

    /** Park two amounts, one order arrives, the other amount is released, with one failing ledger call anywhere. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFaultAtAnyLedgerCallAndARetryGiveTheSameBooks(boolean responseLost) throws Exception {
        for (int failAt = 0; ; failAt++) {
            w.close();
            w = new World(DAY);
            w.ledger.failAt = failAt;
            w.ledger.responseLost = responseLost;
            StatementLine[] lines = {line("late", Direction.IN, 900), line("bobs", Direction.IN, 50)};
            boolean failed = false;
            try {
                reconcile(DAY, lines);
            } catch (IllegalStateException e) {
                failed = true;                                       // retried below, when the order is there already
            }
            order("late", Direction.IN, 900, Status.POSTED);
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    reconcile(DAY, lines);
                    break;
                } catch (IllegalStateException e) {
                    failed = true;
                }
            }
            long bobs = w.reconRepo.unresolved().getFirst().id();
            long proposal = w.approvals.propose(bobs, BOB, "r", "olga").id();
            try {
                w.approvals.approve(proposal, "oscar");
            } catch (IllegalStateException e) {
                failed = true;
                w.approvals.approve(proposal, "oscar");
            }
            assertThat(w.reconRepo.unresolved()).as("fault at " + failAt).isEmpty();
            assertThat(w.ledger.balance(SUSPENSE)).as("fault at " + failAt).isZero();
            assertThat(w.ledger.balance(BOB_CODE)).as("fault at " + failAt).isEqualTo(50);
            assertThat(w.ledger.balance("1101:Settlement-Bank")).as("fault at " + failAt).isEqualTo(-50);
            if (!failed) {
                assertThat(failAt).as("every call was tried").isEqualTo(4);
                return;
            }
        }
    }
}
