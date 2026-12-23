package com.cbpoc.account.infrastructure.persistence;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.cbpoc.account.domain.Account;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private static final String COLUMNS =
            "SELECT id, party_id, product_code, currency, ledger_account_code, status, attempts FROM accounts ";

    private final DSLContext dsl;

    public AccountRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public void insertPendingCasaIfAbsent(UUID partyId) {
        UUID id = UUID.randomUUID();
        dsl.execute("""
                INSERT INTO accounts (id, party_id, product_code, product_version, currency, ledger_account_code, status)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING')
                ON CONFLICT (party_id, product_code) WHERE status <> 'CLOSED' DO NOTHING
                """, id, partyId, Account.CASA_PRODUCT, Account.CASA_PRODUCT_VERSION, Account.CASA_CURRENCY,
                Account.casaLedgerCode(id));
    }

    public List<Account> findDuePending(int limit) {
        return dsl.fetch(COLUMNS + """
                WHERE status = 'PENDING' AND next_attempt_at <= now() ORDER BY next_attempt_at LIMIT ?
                """, limit).map(AccountRepository::toDomain);
    }

    public List<Account> findByParty(UUID partyId) {
        return dsl.fetch(COLUMNS + "WHERE party_id = ? ORDER BY created_at", partyId)
                .map(AccountRepository::toDomain);
    }

    /** Compare-and-set: true only for the caller that made the transition. */
    public boolean activate(UUID id) {
        return dsl.execute("""
                UPDATE accounts SET status = 'ACTIVE', opened_at = now(), last_error = NULL
                WHERE id = ? AND status = 'PENDING'
                """, id) == 1;
    }

    public void recordFailure(UUID id, String error, Duration wait) {
        dsl.execute("""
                UPDATE accounts SET attempts = attempts + 1, last_error = left(?, 500),
                       next_attempt_at = now() + make_interval(secs => ?)
                WHERE id = ? AND status = 'PENDING'
                """, error, (double) wait.toSeconds(), id);
    }

    private static Account toDomain(Record r) {
        return new Account(r.get("id", UUID.class), r.get("party_id", UUID.class), r.get("product_code", String.class),
                r.get("currency", String.class), r.get("ledger_account_code", String.class),
                r.get("status", String.class), r.get("attempts", Integer.class));
    }
}
