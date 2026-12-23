package com.cbpoc.ledger;

import com.cbpoc.ledger.application.LedgerAccountService;
import com.cbpoc.ledger.application.PostingService;
import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostResult;
import com.cbpoc.ledger.domain.PostingLine;
import com.cbpoc.ledger.domain.Side;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Builds entries E1/E2 of 01 with the shared chart-of-accounts codes. */
public final class Fixtures {

    public static final String BANK = "1101:Settlement-Bank";
    public static final String NAPAS = "1102:Settlement-NAPAS";
    public static final String CLEARING = "2301:Outbound-Clearing";
    public static final String FEE = "4101:Fee-Income";

    private final LedgerAccountService accounts;
    private final PostingService posting;
    private final JdbcTemplate jdbc;

    public Fixtures(LedgerAccountService accounts, PostingService posting, JdbcTemplate jdbc) {
        this.accounts = accounts;
        this.posting = posting;
        this.jdbc = jdbc;
    }

    public static PostingLine line(String code, Side side, long amount) {
        return new PostingLine(code, side, amount, "VND", null);
    }

    /** E1: DR 1101 / CR 2101:CASA:x. */
    public static PostRequest deposit(UUID tx, String casa, long amount) {
        return new PostRequest(tx, "DEPOSIT", null, LocalDate.now(), null, "test",
                List.of(line(BANK, Side.DR, amount), line(casa, Side.CR, amount)));
    }

    /** E2: DR from (amount + fee) / CR to amount / CR 4101 fee (fee line omitted when fee = 0). */
    public static PostRequest transfer(UUID tx, String from, String to, long amount, long fee) {
        var lines = new ArrayList<PostingLine>();
        lines.add(line(from, Side.DR, amount + fee));
        lines.add(line(to, Side.CR, amount));
        if (fee > 0) {
            lines.add(line(FEE, Side.CR, fee));
        }
        return new PostRequest(tx, "INTERNAL_TRANSFER", null, LocalDate.now(), null, "test", lines);
    }

    public String newCasa(String label) {
        String code = "2101:CASA:" + label + "-" + UUID.randomUUID().toString().substring(0, 8);
        accounts.open(code, AccountType.LIABILITY, "VND", label, false);
        return code;
    }

    public void fund(String casa, long amount) {
        assertThat(posting.post(deposit(UUID.randomUUID(), casa, amount))).isInstanceOf(PostResult.Posted.class);
    }

    public long available(String code) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(b.available), 0) FROM balances b
                JOIN ledger_accounts a ON a.id = b.ledger_account_id WHERE a.code = ?
                """, Long.class, code);
    }

    public long booked(String code) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(b.booked), 0) FROM balances b
                JOIN ledger_accounts a ON a.id = b.ledger_account_id WHERE a.code = ?
                """, Long.class, code);
    }

    public int entriesWith(UUID tx) {
        return jdbc.queryForObject("SELECT count(*) FROM journal_entries WHERE transaction_id = ?", Integer.class, tx);
    }
}
