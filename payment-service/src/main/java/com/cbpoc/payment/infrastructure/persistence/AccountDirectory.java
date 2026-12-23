package com.cbpoc.payment.infrastructure.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

/** Read models of accounts and parties. Upserts are idempotent, so redelivered events need no dedupe. */
@Repository
public class AccountDirectory {

    public record Account(UUID id, UUID partyId, String ledgerCode, String currency) {
    }

    private static final String SELECT =
            "SELECT a.account_id, a.party_id, a.ledger_account_code, a.currency FROM account_view a ";

    private final DSLContext dsl;

    public AccountDirectory(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Optional<Account> find(UUID accountId) {
        return Optional.ofNullable(dsl.fetchOne(SELECT + "WHERE a.account_id = ?", accountId))
                .map(AccountDirectory::toAccount);
    }

    public Optional<Account> findOwnedBy(UUID accountId, UUID userId) {
        return Optional.ofNullable(dsl.fetchOne(SELECT
                + "JOIN party_view p ON p.party_id = a.party_id WHERE a.account_id = ? AND p.user_id = ?",
                accountId, userId)).map(AccountDirectory::toAccount);
    }

    public String tierOf(UUID partyId) {
        return dsl.fetchSingle("SELECT kyc_tier FROM party_view WHERE party_id = ?", partyId)
                .get("kyc_tier", String.class);
    }

    public void upsertAccount(Account a) {
        dsl.execute("""
                INSERT INTO account_view (account_id, party_id, ledger_account_code, currency) VALUES (?, ?, ?, ?)
                ON CONFLICT (account_id) DO NOTHING
                """, a.id(), a.partyId(), a.ledgerCode(), a.currency());
    }

    /** An older event never overwrites a newer tier. */
    public void upsertParty(UUID partyId, UUID userId, String tier, Instant effectiveAt) {
        dsl.execute("""
                INSERT INTO party_view AS v (party_id, user_id, kyc_tier, effective_at) VALUES (?, ?, ?, ?::timestamptz)
                ON CONFLICT (party_id) DO UPDATE SET kyc_tier = excluded.kyc_tier, effective_at = excluded.effective_at
                WHERE v.effective_at < excluded.effective_at
                """, partyId, userId, tier, OffsetDateTime.ofInstant(effectiveAt, ZoneOffset.UTC));
    }

    private static Account toAccount(Record r) {
        return new Account(r.get("account_id", UUID.class), r.get("party_id", UUID.class),
                r.get("ledger_account_code", String.class), r.get("currency", String.class));
    }
}
