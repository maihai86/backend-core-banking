package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.BalanceKey;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.BALANCES;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.LEDGER_ACCOUNTS;

@Repository
public class BalanceRepository {

    private final DSLContext dsl;

    public BalanceRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /**
     * Step 5: SELECT ... ORDER BY ledger_account_id, bucket_no FOR UPDATE. Keys are sorted here as well so the order
     * never depends on the query plan (01 caveat). Returns the number of rows locked.
     */
    public int lockInOrder(Collection<BalanceKey> keys) {
        var rows = new TreeSet<>(keys).stream()
                .map(k -> DSL.row(k.accountId(), (short) k.bucketNo()))
                .toList();
        return dsl.select(BALANCES.LEDGER_ACCOUNT_ID, BALANCES.BUCKET_NO)
                .from(BALANCES)
                .where(DSL.row(BALANCES.LEDGER_ACCOUNT_ID, BALANCES.BUCKET_NO).in(rows))
                .orderBy(BALANCES.LEDGER_ACCOUNT_ID, BALANCES.BUCKET_NO)
                .forUpdate()
                .fetch()
                .size();
    }

    /** Step 7a: equivalent to 01 "WHERE available >= :amt OR :allowNegative". 0 rows = insufficient funds. */
    public int decrease(BalanceKey key, long amount, boolean allowNegative) {
        return dsl.update(BALANCES)
                .set(BALANCES.AVAILABLE, BALANCES.AVAILABLE.minus(amount))
                .set(BALANCES.BOOKED, BALANCES.BOOKED.minus(amount))
                .set(BALANCES.VERSION, BALANCES.VERSION.plus(1L))
                .where(BALANCES.LEDGER_ACCOUNT_ID.eq(key.accountId()))
                .and(BALANCES.BUCKET_NO.eq((short) key.bucketNo()))
                .and(allowNegative ? DSL.noCondition() : BALANCES.AVAILABLE.ge(amount))
                .execute();
    }

    /** Step 7b: unconditional; the row always exists because it is pre-created when the account is opened. */
    public int increase(BalanceKey key, long amount) {
        return dsl.update(BALANCES)
                .set(BALANCES.AVAILABLE, BALANCES.AVAILABLE.plus(amount))
                .set(BALANCES.BOOKED, BALANCES.BOOKED.plus(amount))
                .set(BALANCES.VERSION, BALANCES.VERSION.plus(1L))
                .where(BALANCES.LEDGER_ACCOUNT_ID.eq(key.accountId()))
                .and(BALANCES.BUCKET_NO.eq((short) key.bucketNo()))
                .execute();
    }

    /** Available per account code, summed over all buckets. */
    public Map<String, Long> availableByCode(Collection<Long> accountIds) {
        return dsl.select(LEDGER_ACCOUNTS.CODE, DSL.sum(BALANCES.AVAILABLE))
                .from(BALANCES)
                .join(LEDGER_ACCOUNTS).on(LEDGER_ACCOUNTS.ID.eq(BALANCES.LEDGER_ACCOUNT_ID))
                .where(BALANCES.LEDGER_ACCOUNT_ID.in(accountIds))
                .groupBy(LEDGER_ACCOUNTS.CODE)
                .fetch()
                .stream()
                .collect(Collectors.toMap(Record2::value1, r -> toLong(r.value2()), (x, y) -> x, TreeMap::new));
    }

    private static long toLong(BigDecimal value) {
        return value.longValueExact();
    }
}
