package com.cbpoc.payment.infrastructure.persistence;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Repository;

@Repository
public class ReconQueries {

    /** ref = what both sides know the transfer by: the bank's own reference for IN, our end-to-end id for OUT. */
    public record ReconOrder(UUID paymentId, String direction, String ref, long amount, String currency,
                             LocalDate valueDate, String status) {
    }

    private static final int PAGE = 500;
    private static final String SELECT = """
            SELECT id, CASE type WHEN 'INBOUND' THEN 'IN' ELSE 'OUT' END AS direction,
                   CASE type WHEN 'INBOUND' THEN idempotency_key ELSE id::text END AS ref,
                   amount, currency, value_date, status
            FROM payment_orders
            """;

    private final DSLContext dsl;

    public ReconQueries(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Inbound orders belong to the client that reported them; outbound ones all go to the only rail there is. */
    public List<ReconOrder> byValueDate(String source, LocalDate from, LocalDate to, UUID after) {
        return dsl.fetch(SELECT + """
                WHERE (type = 'OUTBOUND' OR (type = 'INBOUND' AND client_id = ?))
                  AND value_date BETWEEN ?::date AND ?::date AND id > ?
                ORDER BY id LIMIT ?
                """, "RAIL:" + source, from.toString(), to.toString(), after, PAGE).map(ReconQueries::toOrder);
    }

    public List<ReconOrder> byRef(String source, List<String> refs) {
        var ids = new ArrayList<UUID>();
        for (String ref : refs) {
            try {
                ids.add(UUID.fromString(ref));
            } catch (IllegalArgumentException e) {
                // not one of our ids, so it can only be the reference of an inbound order
            }
        }
        return dsl.fetch(SELECT + """
                WHERE (type = 'INBOUND' AND client_id = ? AND idempotency_key = ANY(?))
                   OR (type = 'OUTBOUND' AND id = ANY(?))
                """, "RAIL:" + source, refs.toArray(String[]::new), ids.toArray(UUID[]::new))
                .map(ReconQueries::toOrder);
    }

    private static ReconOrder toOrder(Record r) {
        return new ReconOrder(r.get("id", UUID.class), r.get("direction", String.class), r.get("ref", String.class),
                r.get("amount", Long.class), r.get("currency", String.class), r.get("value_date", LocalDate.class),
                r.get("status", String.class));
    }
}
