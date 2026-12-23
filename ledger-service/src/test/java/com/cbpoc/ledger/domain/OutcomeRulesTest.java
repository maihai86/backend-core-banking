package com.cbpoc.ledger.domain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OutcomeRulesTest {

    @Test
    void settleAndReverseAreMutuallyExclusive() {
        assertThat(OutcomeRules.oppositeOf("OUTBOUND_SETTLE")).contains("OUTBOUND_REVERSE");
        assertThat(OutcomeRules.oppositeOf("OUTBOUND_REVERSE")).contains("OUTBOUND_SETTLE");
    }

    @Test
    void otherStepsHaveNoOpposite() {
        assertThat(OutcomeRules.oppositeOf("OUTBOUND_INIT")).isEmpty();
        assertThat(OutcomeRules.oppositeOf("DEPOSIT")).isEmpty();
    }

    @Test
    void reverseStepOfAnOrderEntry() {
        assertThat(OutcomeRules.reverseStepOf("OUTBOUND_INIT")).isEqualTo("OUTBOUND_REVERSE");
        assertThat(OutcomeRules.reverseStepOf("INBOUND_INIT")).isEqualTo("INBOUND_REVERSE");
    }
}
