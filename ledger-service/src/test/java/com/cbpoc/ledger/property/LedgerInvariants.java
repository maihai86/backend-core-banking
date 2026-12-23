package com.cbpoc.ledger.property;

import com.cbpoc.ledger.domain.PostResult;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The P1 done-criteria, checked against the database (the log), not against in-memory state. */
public final class LedgerInvariants {

    private LedgerInvariants() {
    }

    public static void assertAll(JdbcTemplate jdbc, ScenarioRunner.Outcome outcome) {
        // Invariant 1: sum DR = sum CR per currency over the whole ledger.
        assertThat(jdbc.queryForList("""
                SELECT currency, SUM(CASE side WHEN 'DR' THEN amount ELSE -amount END) AS net
                FROM postings GROUP BY currency
                HAVING SUM(CASE side WHEN 'DR' THEN amount ELSE -amount END) <> 0
                """)).as("sum DR = sum CR per currency").isEmpty();

        // Invariant 4: balances (projection) = sum of postings by normal side, for every account; no holds in P1.
        assertThat(jdbc.queryForList("""
                SELECT a.code, b.booked, b.available, COALESCE(p.net, 0) AS from_postings
                FROM (SELECT ledger_account_id, SUM(booked) AS booked, SUM(available) AS available
                      FROM balances GROUP BY ledger_account_id) b
                JOIN ledger_accounts a ON a.id = b.ledger_account_id
                LEFT JOIN (SELECT p.ledger_account_id,
                                  SUM(CASE WHEN p.side = la.normal_side THEN p.amount ELSE -p.amount END) AS net
                           FROM postings p JOIN ledger_accounts la ON la.id = p.ledger_account_id
                           GROUP BY p.ledger_account_id) p ON p.ledger_account_id = b.ledger_account_id
                WHERE b.booked <> COALESCE(p.net, 0) OR b.available <> b.booked
                """)).as("balances = sum(postings) per account").isEmpty();

        // No overdraft where allow_negative = false.
        assertThat(jdbc.queryForList("""
                SELECT a.code, b.bucket_no, b.booked, b.available
                FROM balances b JOIN ledger_accounts a ON a.id = b.ledger_account_id
                WHERE NOT a.allow_negative AND (b.booked < 0 OR b.available < 0)
                """)).as("no negative balance when allow_negative = false").isEmpty();

        // The final state alone misses an overdraft that later deposits repaid: also check the balance each Posted saw
        // (newAvailable is read under the balance locks, so it is the exact state right after that entry).
        var casa = Set.copyOf(outcome.casaCodes());
        assertThat(outcome.resultsByTx().values().stream().flatMap(List::stream)
                .filter(r -> r instanceof PostResult.Posted)
                .flatMap(r -> ((PostResult.Posted) r).newAvailable().entrySet().stream())
                .filter(e -> casa.contains(e.getKey()) && e.getValue() < 0)
                .toList()).as("no CASA (allow_negative = false) ever negative after a Posted entry").isEmpty();

        // Idempotency: one transaction_id -> at most one Posted and at most one journal entry.
        long postedTotal = 0;
        for (Map.Entry<UUID, List<PostResult>> e : outcome.resultsByTx().entrySet()) {
            List<PostResult> results = e.getValue();
            long posted = results.stream().filter(r -> r instanceof PostResult.Posted).count();
            postedTotal += posted;
            assertThat(posted).as("Posted count for %s", e.getKey()).isLessThanOrEqualTo(1);
            assertThat(results).as("no Conflict/Rejected for valid, identical retries")
                    .noneMatch(r -> r instanceof PostResult.Conflict || r instanceof PostResult.Rejected);
            boolean exists = results.stream()
                    .anyMatch(r -> r instanceof PostResult.Posted || r instanceof PostResult.Duplicate);
            Integer rows = jdbc.queryForObject(
                    "SELECT count(*) FROM journal_entries WHERE transaction_id = ?", Integer.class, e.getKey());
            assertThat(rows).as("journal rows for %s", e.getKey()).isEqualTo(exists ? 1 : 0);
        }
        assertThat(postedTotal).as("the scenario actually moved money").isGreaterThan(500);
    }
}
