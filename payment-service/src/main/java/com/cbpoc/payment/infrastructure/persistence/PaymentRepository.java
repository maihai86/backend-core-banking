package com.cbpoc.payment.infrastructure.persistence;

import java.sql.Date;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import com.cbpoc.payment.domain.OrderStatus;
import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

/** Every status change is a compare-and-set, and returns whether this caller made it. */
@Repository
public class PaymentRepository {

    private static final String SELECT = """
            SELECT id, client_id, idempotency_key, request_hash, type, debtor_account_id, creditor_account_id,
                   debtor_party_id, debtor_code, creditor_code, creditor_bank, creditor_account_no, amount, fee,
                   currency, value_date, status, reject_code, entry_id, final_entry_id
            FROM payment_orders
            """;

    private final DSLContext dsl;

    public PaymentRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    public void insertIfAbsent(PaymentOrder o, String requestHash) {
        dsl.execute("""
                INSERT INTO payment_orders (id, client_id, idempotency_key, request_hash, type, debtor_account_id,
                    creditor_account_id, debtor_party_id, debtor_code, creditor_code, creditor_bank,
                    creditor_account_no, amount, fee, currency, value_date, status)
                VALUES (?, ?, ?, ?, ?, ?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, 'RECEIVED')
                ON CONFLICT (client_id, idempotency_key) DO NOTHING
                """, o.id(), o.clientId(), o.idempotencyKey(), requestHash, o.type().name(), o.debtorAccountId(),
                o.creditorAccountId(), o.debtorPartyId(), o.debtorCode(), o.creditorCode(), o.creditorBank(),
                o.creditorAccountNo(), o.amount(), o.fee(), o.currency(), Date.valueOf(o.valueDate()));
    }

    public PaymentOrder findByKey(String clientId, String key) {
        return toDomain(dsl.fetchSingle(SELECT + "WHERE client_id = ? AND idempotency_key = ?", clientId, key));
    }

    public Optional<PaymentOrder> find(UUID id) {
        return Optional.ofNullable(dsl.fetchOne(SELECT + "WHERE id = ?", id)).map(PaymentRepository::toDomain);
    }

    public Optional<PaymentOrder> findByIdAndClient(UUID id, String clientId) {
        return Optional.ofNullable(dsl.fetchOne(SELECT + "WHERE id = ? AND client_id = ?", id, clientId))
                .map(PaymentRepository::toDomain);
    }

    /** Call inside a transaction. */
    public PaymentOrder lock(UUID id) {
        return toDomain(dsl.fetchSingle(SELECT + "WHERE id = ? FOR UPDATE", id));
    }

    public void validated(UUID id) {
        dsl.execute("UPDATE payment_orders SET status = 'VALIDATED', updated_at = now() "
                + "WHERE id = ? AND status = 'RECEIVED'", id);
    }

    public boolean tryLease(UUID id, long seconds) {
        return dsl.execute("""
                UPDATE payment_orders SET lease_until = now() + make_interval(secs => ?), updated_at = now()
                WHERE id = ? AND status = 'VALIDATED' AND (lease_until IS NULL OR lease_until < now())
                """, (double) seconds, id) == 1;
    }

    public boolean posted(UUID id, long entryId) {
        return dsl.execute("""
                UPDATE payment_orders SET status = 'POSTED', entry_id = ?, lease_until = NULL, updated_at = now()
                WHERE id = ? AND status = 'VALIDATED'
                """, entryId, id) == 1;
    }

    /** Also the instruction to the rail: next_rail_at makes the order due at once. */
    public void inClearing(UUID id, long entryId) {
        dsl.execute("""
                UPDATE payment_orders SET status = 'IN_CLEARING', entry_id = ?, lease_until = NULL, next_rail_at = now(),
                       updated_at = now()
                WHERE id = ? AND status = 'VALIDATED'
                """, entryId, id);
    }

    public List<UUID> findDueAtRail(int limit) {
        return dsl.fetch("""
                SELECT id FROM payment_orders
                WHERE status IN ('IN_CLEARING','UNKNOWN_AT_RAIL') AND next_rail_at <= now()
                ORDER BY next_rail_at LIMIT ?
                """, limit).map(r -> r.get("id", UUID.class));
    }

    /**
     * Compare-and-set on next_rail_at: exactly one worker gets the attempt, and the next one is already scheduled in
     * case this worker dies. Returns the attempt number, or 0 when somebody else has it.
     */
    public int claimForRail(UUID id, List<Long> backoffSeconds) {
        Record r = dsl.fetchOne("""
                UPDATE payment_orders SET rail_attempts = rail_attempts + 1, updated_at = now(),
                       next_rail_at = now() + make_interval(secs =>
                           (?::bigint[])[least(rail_attempts + 1, cardinality(?::bigint[]))])
                WHERE id = ? AND status IN ('IN_CLEARING','UNKNOWN_AT_RAIL') AND next_rail_at <= now()
                RETURNING rail_attempts
                """, arrayLiteral(backoffSeconds), arrayLiteral(backoffSeconds), id);
        return r == null ? 0 : r.get("rail_attempts", Integer.class);
    }

    private static String arrayLiteral(List<Long> values) {
        return values.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
    }

    public void unknownAtRail(UUID id) {
        dsl.execute("UPDATE payment_orders SET status = 'UNKNOWN_AT_RAIL', updated_at = now() "
                + "WHERE id = ? AND status = 'IN_CLEARING'", id);
    }

    public boolean finishOutbound(UUID id, OrderStatus to, long finalEntryId, String railCode) {
        return dsl.execute("""
                UPDATE payment_orders SET status = ?, final_entry_id = ?, rail_code = ?, next_rail_at = NULL,
                       updated_at = now()
                WHERE id = ? AND status IN ('IN_CLEARING','UNKNOWN_AT_RAIL')
                """, to.name(), finalEntryId, railCode, id) == 1;
    }

    /** Keeps the first break: it is the one to investigate. */
    public void flagBreak(UUID id, String description) {
        dsl.execute("UPDATE payment_orders SET recon_break = COALESCE(recon_break, ?) WHERE id = ?", description, id);
    }

    public long ageSeconds(UUID id) {
        return ((Number) dsl.fetchValue(
                "SELECT extract(epoch FROM now() - created_at)::bigint FROM payment_orders WHERE id = ?", id)).longValue();
    }

    public boolean reject(UUID id, OrderStatus from, String code) {
        return dsl.execute("""
                UPDATE payment_orders SET status = 'REJECTED', reject_code = ?, lease_until = NULL, updated_at = now()
                WHERE id = ? AND status = ?
                """, code, id, from.name()) == 1;
    }

    public List<UUID> findStuck(long olderThanSeconds, int limit) {
        return dsl.fetch("""
                SELECT id FROM payment_orders
                WHERE status IN ('RECEIVED','VALIDATED') AND created_at < now() - make_interval(secs => ?)
                  AND (lease_until IS NULL OR lease_until < now())
                ORDER BY updated_at LIMIT ?
                """, (double) olderThanSeconds, limit).map(r -> r.get("id", UUID.class));
    }

    private static PaymentOrder toDomain(Record r) {
        return new PaymentOrder(r.get("id", UUID.class), r.get("client_id", String.class),
                r.get("idempotency_key", String.class), r.get("request_hash", String.class),
                OrderType.valueOf(r.get("type", String.class)), r.get("debtor_account_id", UUID.class),
                r.get("creditor_account_id", UUID.class), r.get("debtor_party_id", UUID.class),
                r.get("debtor_code", String.class), r.get("creditor_code", String.class),
                r.get("creditor_bank", String.class), r.get("creditor_account_no", String.class),
                r.get("amount", Long.class), r.get("fee", Long.class), r.get("currency", String.class),
                r.get("value_date", LocalDate.class), OrderStatus.valueOf(r.get("status", String.class)),
                r.get("reject_code", String.class), r.get("entry_id", Long.class),
                r.get("final_entry_id", Long.class));
    }
}
