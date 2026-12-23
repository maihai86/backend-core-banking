package com.cbpoc.ledger.infrastructure.persistence;

import org.jooq.DSLContext;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Optional;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.BUSINESS_DAYS;

/** Cut-off gate (01): post() takes the SHARED advisory lock first; EOD cut-off takes it EXCLUSIVE. */
@Component
public class DayGate {

    public static final long DAY_GATE_KEY = 7_340_001L;

    private final DSLContext dsl;

    public DayGate(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Must be the first statement of the posting transaction; released at commit/rollback. */
    public void enterShared() {
        dsl.fetch("select pg_advisory_xact_lock_shared(?)", DAY_GATE_KEY);
    }

    /** Plain SELECT after the gate: sees the day committed by a cut-off that finished before us. */
    public Optional<LocalDate> openDay() {
        return dsl.select(BUSINESS_DAYS.BUSINESS_DATE)
                .from(BUSINESS_DAYS)
                .where(BUSINESS_DAYS.STATUS.eq("OPEN"))
                .fetchOptional(BUSINESS_DAYS.BUSINESS_DATE);
    }
}
