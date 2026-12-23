package com.cbpoc.ledger;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.UUID;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.BALANCES;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.BUSINESS_DAYS;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.JOURNAL_ENTRIES;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.POSTINGS;
import static org.assertj.core.api.Assertions.assertThat;

class JooqCodegenSmokeTest {

    @Test
    void generatedTypesMatchDdlFrom01() {
        assertThat(JOURNAL_ENTRIES.TRANSACTION_ID.getType()).isEqualTo(UUID.class);
        assertThat(POSTINGS.AMOUNT.getType()).isEqualTo(Long.class);
        assertThat(POSTINGS.BUCKET_NO.getType()).isEqualTo(Short.class);
        assertThat(BALANCES.AVAILABLE.getType()).isEqualTo(Long.class);
        assertThat(BUSINESS_DAYS.BUSINESS_DATE.getType()).isEqualTo(LocalDate.class);
    }
}
