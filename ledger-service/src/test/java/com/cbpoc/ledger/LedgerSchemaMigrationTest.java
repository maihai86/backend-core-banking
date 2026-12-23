package com.cbpoc.ledger;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerSchemaMigrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PostgreSQLContainer postgres;

    @Test
    void appConnectsAsLedgerSvcNotAsSuperuser() {
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo("ledger_svc");
        assertThat(jdbc.queryForObject("SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class))
                .isFalse();
    }

    @Test
    void exactlyOneOpenBusinessDay() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM business_days WHERE status = 'OPEN'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void bankChartOfAccountsIsSeededWithOneBalanceRowEach() {
        assertThat(jdbc.queryForList("SELECT code FROM ledger_accounts", String.class))
                .contains("1101:Settlement-Bank", "1102:Settlement-NAPAS", "2201:Accrued-Interest-Payable",
                        "2301:Outbound-Clearing", "2901:Suspense", "4101:Fee-Income", "5101:Interest-Expense");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM ledger_accounts a
                WHERE NOT EXISTS (SELECT 1 FROM balances b WHERE b.ledger_account_id = a.id AND b.bucket_no = 0)
                """, Integer.class)).isZero();
    }

    /** Runs as the superuser on purpose: the append-only trigger is the safety net even for the table owner. */
    @Test
    void balancedEntryCommitsAndJournalIsAppendOnly() {
        long entryId = insertRawEntry(100, 100);
        JdbcTemplate su = TestcontainersConfiguration.superuserJdbc(postgres);

        assertThatThrownBy(() -> su.update("UPDATE journal_entries SET created_by = 'x' WHERE id = ?", entryId))
                .hasStackTraceContaining("ledger is append-only");
        assertThatThrownBy(() -> su.update("DELETE FROM postings WHERE entry_id = ?", entryId))
                .hasStackTraceContaining("ledger is append-only");
    }

    @Test
    void unbalancedEntryIsRejectedAtCommitByDeferredTrigger() {
        assertThatThrownBy(() -> insertRawEntry(100, 99))
                .hasStackTraceContaining("is not balanced");
    }

    @Test
    void ledgerSvcCannotTruncateOrUpdateTheJournal() throws Exception {
        String url = dataSource.unwrap(HikariDataSource.class).getJdbcUrl();
        try (Connection c = DriverManager.getConnection(url, "ledger_svc", "ledger_svc");
             Statement s = c.createStatement()) {
            assertSqlState(() -> s.execute("TRUNCATE postings"), "42501");
            assertSqlState(() -> s.execute("UPDATE journal_entries SET created_by = 'x'"), "42501");
        }
    }

    /** Inserts DR 1101 / CR 2901 directly as the superuser (bypassing post()) to test the DB safety net only. */
    private long insertRawEntry(long dr, long cr) {
        DataSource su = TestcontainersConfiguration.superuserDataSource(postgres);
        JdbcTemplate suJdbc = new JdbcTemplate(su);
        return new TransactionTemplate(new DataSourceTransactionManager(su)).execute(status -> {
            Long id = suJdbc.queryForObject("""
                    INSERT INTO journal_entries (transaction_id, entry_type, booking_date, value_date, request_hash, created_by)
                    VALUES (?, 'MIGRATION_TEST', CURRENT_DATE, CURRENT_DATE, 'h', 'migration-test') RETURNING id
                    """, Long.class, UUID.randomUUID());
            insertRawPosting(suJdbc, id, "1101:Settlement-Bank", "DR", dr);
            insertRawPosting(suJdbc, id, "2901:Suspense", "CR", cr);
            return id;
        });
    }

    private static void insertRawPosting(JdbcTemplate suJdbc, long entryId, String code, String side, long amount) {
        suJdbc.update("""
                INSERT INTO postings (entry_id, ledger_account_id, bucket_no, side, amount, currency, booking_date)
                SELECT ?, id, 0, ?, ?, 'VND', CURRENT_DATE FROM ledger_accounts WHERE code = ?
                """, entryId, side, amount, code);
    }

    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void assertSqlState(SqlAction action, String expectedState) {
        assertThatThrownBy(action::run)
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(((SQLException) e).getSQLState()).isEqualTo(expectedState));
    }
}
