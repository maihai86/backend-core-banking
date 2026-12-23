package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.AccountType;
import com.cbpoc.ledger.domain.LedgerAccount;
import com.cbpoc.ledger.domain.Side;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Sequences.LEDGER_ACCOUNT_ID_SEQ;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.BALANCES;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.LEDGER_ACCOUNTS;

@Repository
public class LedgerAccountRepository {

    private final DSLContext dsl;

    public LedgerAccountRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Map<String, LedgerAccount> findByCodes(Collection<String> codes) {
        return dsl.selectFrom(LEDGER_ACCOUNTS)
                .where(LEDGER_ACCOUNTS.CODE.in(codes))
                .fetch()
                .stream()
                .map(LedgerAccountRepository::toDomain)
                .collect(Collectors.toMap(LedgerAccount::code, a -> a));
    }

    public Optional<LedgerAccount> findByCode(String code) {
        return dsl.selectFrom(LEDGER_ACCOUNTS)
                .where(LEDGER_ACCOUNTS.CODE.eq(code))
                .fetchOptional()
                .map(LedgerAccountRepository::toDomain);
    }

    /**
     * Step 6 of post(): plain SELECT inside the posting transaction, after the balances rows are locked. Re-reads the
     * whole row (status, allow_negative, bucket_count, normal_side) so step 7 never decides on the pre-tx snapshot.
     */
    public Map<Long, LedgerAccount> reloadInTx(Collection<Long> ids) {
        return dsl.selectFrom(LEDGER_ACCOUNTS)
                .where(LEDGER_ACCOUNTS.ID.in(ids))
                .fetch()
                .stream()
                .map(LedgerAccountRepository::toDomain)
                .collect(Collectors.toMap(LedgerAccount::id, a -> a));
    }

    /**
     * Inserts the account with bucket_count = 1 and its single balances row (01: rows are pre-created so increases
     * never miss a row). Returns false when the code already exists. Must run inside a transaction.
     */
    public boolean insertIfAbsent(String code, AccountType type, String currency, String ownerRef,
                                  boolean allowNegative) {
        Long id = dsl.nextval(LEDGER_ACCOUNT_ID_SEQ);
        int inserted = dsl.insertInto(LEDGER_ACCOUNTS)
                .set(LEDGER_ACCOUNTS.ID, id)
                .set(LEDGER_ACCOUNTS.CODE, code)
                .set(LEDGER_ACCOUNTS.TYPE, type.name())
                .set(LEDGER_ACCOUNTS.NORMAL_SIDE, type.normalSide().name())
                .set(LEDGER_ACCOUNTS.CURRENCY, currency)
                .set(LEDGER_ACCOUNTS.OWNER_REF, ownerRef)
                .set(LEDGER_ACCOUNTS.ALLOW_NEGATIVE, allowNegative)
                .onConflict(LEDGER_ACCOUNTS.CODE).doNothing()
                .execute();
        if (inserted == 0) {
            return false;
        }
        dsl.insertInto(BALANCES)
                .set(BALANCES.LEDGER_ACCOUNT_ID, id)
                .set(BALANCES.BUCKET_NO, (short) 0)
                .set(BALANCES.BOOKED, 0L)
                .set(BALANCES.AVAILABLE, 0L)
                .set(BALANCES.VERSION, 0L)
                .execute();
        return true;
    }

    static LedgerAccount toDomain(Record r) {
        return new LedgerAccount(
                r.get(LEDGER_ACCOUNTS.ID),
                r.get(LEDGER_ACCOUNTS.CODE),
                AccountType.valueOf(r.get(LEDGER_ACCOUNTS.TYPE)),
                Side.valueOf(r.get(LEDGER_ACCOUNTS.NORMAL_SIDE)),
                r.get(LEDGER_ACCOUNTS.CURRENCY),
                r.get(LEDGER_ACCOUNTS.OWNER_REF),
                r.get(LEDGER_ACCOUNTS.ALLOW_NEGATIVE),
                r.get(LEDGER_ACCOUNTS.BUCKET_COUNT),
                r.get(LEDGER_ACCOUNTS.STATUS));
    }
}
