package com.cbpoc.ledger.infrastructure.persistence;

import com.cbpoc.ledger.domain.PostRequest;
import com.cbpoc.ledger.domain.PostingLine;
import com.cbpoc.ledger.domain.Side;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.JOURNAL_ENTRIES;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.LEDGER_ACCOUNTS;
import static com.cbpoc.ledger.infrastructure.persistence.jooq.Tables.POSTINGS;

@Repository
public class JournalRepository {

    private final DSLContext dsl;

    public JournalRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public Optional<ExistingEntry> findByTransactionId(UUID transactionId) {
        return dsl.select(JOURNAL_ENTRIES.ID, JOURNAL_ENTRIES.REQUEST_HASH)
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.TRANSACTION_ID.eq(transactionId))
                .fetchOptional(r -> new ExistingEntry(r.value1(), r.value2()));
    }

    /** Step 2: claim transaction_id BEFORE any balance lock (UNIQUE makes a concurrent duplicate wait, then fail). */
    public long insert(PostRequest req, LocalDate bookingDate, String requestHash) {
        return dsl.insertInto(JOURNAL_ENTRIES)
                .set(JOURNAL_ENTRIES.TRANSACTION_ID, req.transactionId())
                .set(JOURNAL_ENTRIES.ENTRY_TYPE, req.entryType())
                .set(JOURNAL_ENTRIES.BOOKING_DATE, bookingDate)
                .set(JOURNAL_ENTRIES.VALUE_DATE, req.valueDate())
                .set(JOURNAL_ENTRIES.REVERSES_ENTRY_ID, req.reversesEntryId())
                .set(JOURNAL_ENTRIES.ORDER_REF, req.orderRef())
                .set(JOURNAL_ENTRIES.REQUEST_HASH, requestHash)
                .set(JOURNAL_ENTRIES.CREATED_BY, req.createdBy())
                .returningResult(JOURNAL_ENTRIES.ID)
                .fetchSingle()
                .value1();
    }

    /** Step 3: serialise every entry of one external order (advisory lock, no UPDATE privilege needed). */
    public void lockOrder(String orderRef) {
        dsl.fetch("select pg_advisory_xact_lock(hashtextextended(?, 0))", orderRef);
    }

    public boolean existsForOrder(String orderRef, String entryType) {
        return dsl.fetchExists(JOURNAL_ENTRIES,
                JOURNAL_ENTRIES.ORDER_REF.eq(orderRef).and(JOURNAL_ENTRIES.ENTRY_TYPE.eq(entryType)));
    }

    public Optional<StoredEntry> findStored(long entryId) {
        var header = dsl.select(JOURNAL_ENTRIES.ENTRY_TYPE, JOURNAL_ENTRIES.ORDER_REF, JOURNAL_ENTRIES.REVERSES_ENTRY_ID,
                        JOURNAL_ENTRIES.VALUE_DATE)
                .from(JOURNAL_ENTRIES)
                .where(JOURNAL_ENTRIES.ID.eq(entryId))
                .fetchOptional();
        if (header.isEmpty()) {
            return Optional.empty();
        }
        var lines = dsl.select(LEDGER_ACCOUNTS.CODE, POSTINGS.SIDE, POSTINGS.AMOUNT, POSTINGS.CURRENCY, POSTINGS.BUCKET_NO)
                .from(POSTINGS)
                .join(LEDGER_ACCOUNTS).on(LEDGER_ACCOUNTS.ID.eq(POSTINGS.LEDGER_ACCOUNT_ID))
                .where(POSTINGS.ENTRY_ID.eq(entryId))
                .orderBy(POSTINGS.ID)
                .fetch(r -> new PostingLine(r.value1(), Side.valueOf(r.value2()), r.value3(), r.value4(),
                        r.value5().intValue()));
        var h = header.get();
        return Optional.of(new StoredEntry(entryId, h.value1(), h.value2(), h.value3(), h.value4(), lines));
    }
}
