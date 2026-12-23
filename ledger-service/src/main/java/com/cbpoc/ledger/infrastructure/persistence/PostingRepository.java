package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.BucketedLine;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.POSTINGS;

@Repository
public class PostingRepository {

    private final DSLContext dsl;

    public PostingRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Step 8: each posting carries its own bucket_no; booking_date = the entry's booking_date. */
    public void insertBatch(long entryId, LocalDate bookingDate, List<BucketedLine> lines) {
        for (BucketedLine b : lines) {
            dsl.insertInto(POSTINGS)
                    .set(POSTINGS.ENTRY_ID, entryId)
                    .set(POSTINGS.LEDGER_ACCOUNT_ID, b.accountId())
                    .set(POSTINGS.BUCKET_NO, (short) b.bucketNo())
                    .set(POSTINGS.SIDE, b.line().side().name())
                    .set(POSTINGS.AMOUNT, b.line().amount())
                    .set(POSTINGS.CURRENCY, b.line().currency())
                    .set(POSTINGS.BOOKING_DATE, bookingDate)
                    .execute();
        }
    }
}
