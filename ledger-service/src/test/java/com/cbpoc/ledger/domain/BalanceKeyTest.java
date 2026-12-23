package com.cbpoc.ledger.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

class BalanceKeyTest {

    @Test
    void totalOrderIsAccountIdThenBucket() {
        var keys = new TreeSet<>(List.of(new BalanceKey(7, 1), new BalanceKey(3, 5), new BalanceKey(7, 0)));
        assertThat(keys).containsExactly(new BalanceKey(3, 5), new BalanceKey(7, 0), new BalanceKey(7, 1));
    }
}
