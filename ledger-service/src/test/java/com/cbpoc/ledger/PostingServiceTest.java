package com.cbpoc.ledger;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.Side;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.cbpoc.ledger.Fixtures.CLEARING;
import static com.cbpoc.ledger.Fixtures.FEE;
import static com.cbpoc.ledger.Fixtures.NAPAS;
import static com.cbpoc.ledger.Fixtures.deposit;
import static com.cbpoc.ledger.Fixtures.line;
import static com.cbpoc.ledger.Fixtures.transfer;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PostingServiceTest {

    @Autowired PostingService posting;
    @Autowired LedgerAccountService accounts;
    @Autowired JdbcTemplate jdbc;
    Fixtures fx;

    @BeforeEach
    void setUp() {
        fx = new Fixtures(accounts, posting, jdbc);
    }

    @Test
    void e1DepositIsBookedOnTheOpenBusinessDay() {
        String a = fx.newCasa("A");
        var result = posting.post(deposit(UUID.randomUUID(), a, 1_000_000));

        assertThat(result).isInstanceOfSatisfying(PostResult.Posted.class, p -> {
            assertThat(p.newAvailable()).containsEntry(a, 1_000_000L);
            LocalDate open = jdbc.queryForObject("SELECT business_date FROM business_days WHERE status = 'OPEN'", LocalDate.class);
            LocalDate booked = jdbc.queryForObject("SELECT booking_date FROM journal_entries WHERE id = ?", LocalDate.class, p.entryId());
            assertThat(booked).isEqualTo(open);
        });
        assertThat(fx.booked(a)).isEqualTo(1_000_000);
    }

    @Test
    void e2TransferWithFeeIsOneEntryWithThreePostings() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 1_000_000);
        long feeBefore = fx.booked(FEE);

        var result = posting.post(transfer(UUID.randomUUID(), a, b, 200_000, 1_000));

        assertThat(result).isInstanceOfSatisfying(PostResult.Posted.class, p ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM postings WHERE entry_id = ?", Integer.class, p.entryId()))
                        .isEqualTo(3));
        assertThat(fx.available(a)).isEqualTo(799_000);
        assertThat(fx.available(b)).isEqualTo(200_000);
        assertThat(fx.booked(FEE) - feeBefore).isEqualTo(1_000);
    }

    @Test
    void insufficientFundsRollsBackTheWholeEntry() {
        String a = fx.newCasa("A");
        String b = fx.newCasa("B");
        fx.fund(a, 100);
        UUID tx = UUID.randomUUID();

        assertThat(posting.post(transfer(tx, a, b, 101, 0))).isEqualTo(new PostResult.InsufficientFunds(a));
        assertThat(fx.entriesWith(tx)).isZero();
        assertThat(fx.available(a)).isEqualTo(100);
        assertThat(fx.available(b)).isZero();
    }

    @Test
    void allowNegativeAccountMayGoBelowZero() {
        // 1102:Settlement-NAPAS is ASSET (normal DR) with allow_negative = TRUE (01): a CR decreases it below zero.
        String a = fx.newCasa("A");
        fx.fund(a, 500);
        long napasBefore = fx.booked(NAPAS);
        var req = new PostRequest(UUID.randomUUID(), "NAPAS_POSITION_TEST", null, LocalDate.now(), null, "test",
                List.of(line(a, Side.DR, 500), line(NAPAS, Side.CR, 500)));

        assertThat(posting.post(req)).isInstanceOf(PostResult.Posted.class);
        assertThat(fx.booked(NAPAS)).isEqualTo(napasBefore - 500);
    }

    @Test
    void sameTransactionIdSamePayloadIsDuplicateAndPostsOnce() {
        String a = fx.newCasa("A");
        var req = deposit(UUID.randomUUID(), a, 5_000);

        var first = posting.post(req);
        var second = posting.post(req);

        assertThat(first).isInstanceOf(PostResult.Posted.class);
        assertThat(second).isEqualTo(new PostResult.Duplicate(((PostResult.Posted) first).entryId()));
        assertThat(fx.booked(a)).isEqualTo(5_000);
        assertThat(fx.entriesWith(req.transactionId())).isEqualTo(1);
    }

    @Test
    void sameTransactionIdDifferentPayloadIsConflict() {
        String a = fx.newCasa("A");
        UUID tx = UUID.randomUUID();
        var first = (PostResult.Posted) posting.post(deposit(tx, a, 5_000));

        assertThat(posting.post(deposit(tx, a, 6_000))).isEqualTo(new PostResult.Conflict(first.entryId()));
        assertThat(fx.booked(a)).isEqualTo(5_000);
    }

    @Test
    void invalidRequestIsRejectedBeforeAnyTransaction() {
        String a = fx.newCasa("A");
        var unbalanced = new PostRequest(UUID.randomUUID(), "DEPOSIT", null, LocalDate.now(), null, "test",
                List.of(line(Fixtures.BANK, Side.DR, 10), line(a, Side.CR, 9)));
        assertThat(posting.post(unbalanced)).isInstanceOfSatisfying(PostResult.Rejected.class,
                r -> assertThat(r.reason()).startsWith("entry not balanced"));
    }

    @Test
    void settleAndReverseOfTheSameOrderExcludeEachOther() {
        String a = fx.newCasa("A");
        fx.fund(a, 600_000);
        String order = "ORD-" + UUID.randomUUID();
        var init = new PostRequest(UUID.randomUUID(), "OUTBOUND_INIT", order, LocalDate.now(), null, "test",
                List.of(line(a, Side.DR, 500_000), line(CLEARING, Side.CR, 500_000)));
        var initResult = (PostResult.Posted) posting.post(init);
        var settle = new PostRequest(UUID.randomUUID(), "OUTBOUND_SETTLE", order, LocalDate.now(), null, "test",
                List.of(line(CLEARING, Side.DR, 500_000), line(NAPAS, Side.CR, 500_000)));
        var reverse = new PostRequest(UUID.randomUUID(), "OUTBOUND_REVERSE", order, LocalDate.now(),
                initResult.entryId(), "test",
                List.of(line(CLEARING, Side.DR, 500_000), line(a, Side.CR, 500_000)));
        var secondSettle = new PostRequest(UUID.randomUUID(), "OUTBOUND_SETTLE", order, LocalDate.now(), null, "test",
                List.of(line(CLEARING, Side.DR, 500_000), line(NAPAS, Side.CR, 500_000)));

        assertThat(posting.post(settle)).isInstanceOf(PostResult.Posted.class);
        assertThat(posting.post(reverse))
                .isEqualTo(new PostResult.Rejected("order " + order + " already has OUTBOUND_SETTLE"));
        assertThat(posting.post(secondSettle))
                .isEqualTo(new PostResult.Rejected("order " + order + " already has OUTBOUND_SETTLE"));
        assertThat(fx.available(a)).isEqualTo(100_000);
    }

    private String openOwn(String prefix, AccountType type) {
        String code = prefix + UUID.randomUUID().toString().substring(0, 8);
        accounts.open(code, type, "VND", "overflow-test", false);
        return code;
    }

    /** Lines whose running net fits in a long, but whose per-account delta does not (MAX + 1 on one account). */
    @Test
    void perAccountDeltaOverflowIsRejected() {
        String asset = openOwn("1199:Overflow-", AccountType.ASSET);
        String casa = fx.newCasa("O");
        var req = new PostRequest(UUID.randomUUID(), "DEPOSIT", null, LocalDate.now(), null, "test",
                List.of(line(asset, Side.DR, Long.MAX_VALUE), line(casa, Side.CR, Long.MAX_VALUE),
                        line(asset, Side.DR, 1), line(casa, Side.CR, 1)));

        assertThat(posting.post(req)).isEqualTo(new PostResult.Rejected("amount overflow"));
    }

    /** SQLSTATE 22003: the balances column would overflow BIGINT. */
    @Test
    void balanceOverflowInTheDatabaseIsRejected() {
        String asset = openOwn("1199:Overflow-", AccountType.ASSET);
        String casa = fx.newCasa("O");
        var max = new PostRequest(UUID.randomUUID(), "DEPOSIT", null, LocalDate.now(), null, "test",
                List.of(line(asset, Side.DR, Long.MAX_VALUE), line(casa, Side.CR, Long.MAX_VALUE)));
        assertThat(posting.post(max)).isInstanceOf(PostResult.Posted.class);
        var one = new PostRequest(UUID.randomUUID(), "DEPOSIT", null, LocalDate.now(), null, "test",
                List.of(line(asset, Side.DR, 1), line(casa, Side.CR, 1)));

        assertThat(posting.post(one)).isEqualTo(new PostResult.Rejected("amount overflow"));
        assertThat(fx.booked(casa)).isEqualTo(Long.MAX_VALUE);
    }
}
