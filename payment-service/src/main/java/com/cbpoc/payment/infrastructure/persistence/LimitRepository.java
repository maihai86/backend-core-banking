package com.cbpoc.payment.infrastructure.persistence;

import java.util.UUID;

import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** Conditional updates only: the check and the reservation are one statement, never read-then-compare in code. */
@Repository
public class LimitRepository {

    private final DSLContext dsl;

    public LimitRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public boolean reserve(UUID partyId, String period, long amount, long limit) {
        dsl.execute("INSERT INTO limit_counters (party_id, period) VALUES (?, ?) ON CONFLICT DO NOTHING", partyId,
                period);
        return dsl.execute("""
                UPDATE limit_counters SET used_amount = used_amount + ?
                WHERE party_id = ? AND period = ? AND used_amount + ? <= ?
                """, amount, partyId, period, amount, limit) == 1;
    }

    public void release(UUID partyId, String period, long amount) {
        dsl.execute("UPDATE limit_counters SET used_amount = used_amount - ? WHERE party_id = ? AND period = ?",
                amount, partyId, period);
    }
}
