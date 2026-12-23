package com.cbpoc.payment.domain;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** The balanced entries of an order: E1 INBOUND, E2 INTERNAL, E3 + E4 OUTBOUND (01). Pure functions of the frozen order. */
public record LedgerEntry(UUID transactionId, String entryType, String orderRef, LocalDate valueDate,
                          List<Line> lines) {

    public record Line(String accountCode, String side, long amount, String currency) {
    }

    static final String SETTLEMENT = "1101:Settlement-Bank";
    static final String NAPAS = "1102:Settlement-NAPAS";
    static final String CLEARING = "2301:Outbound-Clearing";
    static final String FEE_INCOME = "4101:Fee-Income";

    /** The entry that takes the order out of VALIDATED. */
    public static LedgerEntry first(PaymentOrder o) {
        var lines = new ArrayList<Line>();
        String type = switch (o.type()) {
            case INBOUND -> "DEPOSIT";
            case INTERNAL -> "INTERNAL_TRANSFER";
            case OUTBOUND -> "OUTBOUND_INIT";
        };
        if (o.type() == OrderType.INBOUND) {
            lines.add(new Line(SETTLEMENT, "DR", o.amount(), o.currency()));
        } else {
            lines.add(new Line(o.debtorCode(), "DR", Math.addExact(o.amount(), o.fee()), o.currency()));
        }
        lines.add(new Line(o.type() == OrderType.OUTBOUND ? CLEARING : o.creditorCode(), "CR", o.amount(), o.currency()));
        if (o.fee() > 0) {
            lines.add(new Line(FEE_INCOME, "CR", o.fee(), o.currency()));
        }
        String step = o.type() == OrderType.OUTBOUND ? "INIT" : "POST";
        return new LedgerEntry(transactionId(o.id(), step), type, o.id().toString(), o.valueDate(),
                List.copyOf(lines));
    }

    /** E4: the rail paid out, so the obligation in clearing becomes a payment from the NAPAS settlement account. */
    public static LedgerEntry settle(PaymentOrder o) {
        return new LedgerEntry(transactionId(o.id(), "SETTLE"), "OUTBOUND_SETTLE", o.id().toString(), o.valueDate(),
                List.of(new Line(CLEARING, "DR", o.amount(), o.currency()),
                        new Line(NAPAS, "CR", o.amount(), o.currency())));
    }

    /** Idempotency key of E5; the ledger builds the mirrored lines itself. */
    public static UUID reversalId(PaymentOrder o) {
        return transactionId(o.id(), "REVERSE");
    }

    /** UUIDv5 (RFC 9562 section 5.5): the same order and step always give the same ledger idempotency key. */
    static UUID transactionId(UUID orderId, String step) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            sha1.update(ByteBuffer.allocate(16).putLong(orderId.getMostSignificantBits())
                    .putLong(orderId.getLeastSignificantBits()).array());
            ByteBuffer hash = ByteBuffer.wrap(sha1.digest(step.getBytes(StandardCharsets.UTF_8)));
            long high = (hash.getLong() & 0xFFFFFFFFFFFF0FFFL) | 0x5000L;
            long low = (hash.getLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
            return new UUID(high, low);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
