package com.cbpoc.ledger.domain;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class RequestHashTest {

    static PostRequest req(UUID tx, long amount) {
        return new PostRequest(tx, "DEPOSIT", null, LocalDate.of(2026, 12, 12), null, "u", List.of(
                new PostingLine("1101:Settlement-Bank", Side.DR, amount, "VND", null),
                new PostingLine("2101:CASA:A", Side.CR, amount, "VND", null)));
    }

    @Test
    void samePayloadSameHashDifferentPayloadDifferentHash() {
        var tx = UUID.randomUUID();
        assertThat(RequestHash.of(req(tx, 100))).isEqualTo(RequestHash.of(req(tx, 100)));
        assertThat(RequestHash.of(req(tx, 100))).isNotEqualTo(RequestHash.of(req(tx, 101)));
    }

    @Test
    void hashIsSha256Hex() {
        assertThat(RequestHash.of(req(UUID.randomUUID(), 1))).matches("[0-9a-f]{64}");
    }
}
