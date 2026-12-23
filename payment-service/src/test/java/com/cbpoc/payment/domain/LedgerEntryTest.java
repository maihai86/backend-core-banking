package com.cbpoc.payment.domain;

import java.time.LocalDate;
import java.util.UUID;

import com.cbpoc.payment.domain.LedgerEntry.Line;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerEntryTest {

    static PaymentOrder order(OrderType type, long fee) {
        boolean internal = type != OrderType.INBOUND;
        return new PaymentOrder(UUID.fromString("00000000-0000-4000-8000-000000000001"), "c", "k", "h", type,
                internal ? UUID.randomUUID() : null, UUID.randomUUID(), internal ? UUID.randomUUID() : null,
                internal ? "2101:CASA:A" : null, "2101:CASA:B", "BANKX", "0123456789", 200_000, fee, "VND", LocalDate.of(2026, 12, 22),
                OrderStatus.VALIDATED, null, null, null);
    }

    @Test
    void uuidV5MatchesTheRfcTestVector() {
        // RFC 9562 appendix A.4: name "www.example.com" in the DNS namespace.
        assertThat(LedgerEntry.transactionId(UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8"),
                "www.example.com")).isEqualTo(UUID.fromString("2ed6657d-e927-568b-95e1-2665a8aea6a2"));
    }

    @Test
    void internalTransferIsE2WithTheFeeInTheSameEntry() {
        var entry = LedgerEntry.first(order(OrderType.INTERNAL, 1_000));
        assertThat(entry.entryType()).isEqualTo("INTERNAL_TRANSFER");
        assertThat(entry.lines()).containsExactly(
                new Line("2101:CASA:A", "DR", 201_000, "VND"),
                new Line("2101:CASA:B", "CR", 200_000, "VND"),
                new Line("4101:Fee-Income", "CR", 1_000, "VND"));
    }

    @Test
    void inboundIsE1() {
        var entry = LedgerEntry.first(order(OrderType.INBOUND, 0));
        assertThat(entry.entryType()).isEqualTo("DEPOSIT");
        assertThat(entry.lines()).containsExactly(
                new Line("1101:Settlement-Bank", "DR", 200_000, "VND"),
                new Line("2101:CASA:B", "CR", 200_000, "VND"));
    }

    @Test
    void outboundIsE3ThenE4WithDistinctKeys() {
        var order = order(OrderType.OUTBOUND, 2_000);
        var e3 = LedgerEntry.first(order);
        var e4 = LedgerEntry.settle(order);
        assertThat(e3.entryType()).isEqualTo("OUTBOUND_INIT");
        assertThat(e3.lines()).containsExactly(
                new Line("2101:CASA:A", "DR", 202_000, "VND"),
                new Line("2301:Outbound-Clearing", "CR", 200_000, "VND"),
                new Line("4101:Fee-Income", "CR", 2_000, "VND"));
        assertThat(e4.entryType()).isEqualTo("OUTBOUND_SETTLE");
        assertThat(e4.lines()).containsExactly(
                new Line("2301:Outbound-Clearing", "DR", 200_000, "VND"),
                new Line("1102:Settlement-NAPAS", "CR", 200_000, "VND"));
        assertThat(java.util.Set.of(e3.transactionId(), e4.transactionId(), LedgerEntry.reversalId(order))).hasSize(3);
    }

    @Test
    void sameOrderAlwaysGivesTheSameEntry() {
        var order = order(OrderType.INTERNAL, 1_000);
        assertThat(LedgerEntry.first(order)).isEqualTo(LedgerEntry.first(order));
    }
}
