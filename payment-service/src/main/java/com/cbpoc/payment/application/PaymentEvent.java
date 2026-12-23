package com.cbpoc.payment.application;

import java.time.Instant;
import java.util.UUID;

import com.cbpoc.payment.domain.OrderType;
import com.cbpoc.payment.domain.PaymentOrder;

/** Value of the topics below; key = debtor account, or the creditor account for INBOUND. */
public record PaymentEvent(UUID eventId, String eventType, int schemaVersion, Instant occurredAt, UUID paymentId,
                           OrderType orderType, long entryId, long amount, long fee, String currency,
                           UUID debtorAccountId, UUID creditorAccountId) {

    public static final String COMPLETED = "payment.completed";
    public static final String REVERSED = "payment.reversed";

    static PaymentEvent of(String topic, PaymentOrder o, long entryId) {
        return new PaymentEvent(UUID.randomUUID(), topic, 1, Instant.now(), o.id(), o.type(), entryId, o.amount(),
                o.fee(), o.currency(), o.debtorAccountId(), o.creditorAccountId());
    }

    String key() {
        return (debtorAccountId != null ? debtorAccountId : creditorAccountId).toString();
    }
}
