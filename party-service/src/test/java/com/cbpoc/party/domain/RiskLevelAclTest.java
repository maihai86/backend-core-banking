package com.cbpoc.party.domain;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RiskLevelAclTest {

    @ParameterizedTest
    @ValueSource(strings = {"Low", "Medium"})
    void standardRiskGrantsBasicEkycTier(String risk) {
        assertThat(RiskLevelAcl.tierFor(risk)).contains(KycTier.T1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"High", "Pep"})
    void highRiskGrantsNothing(String risk) {
        assertThat(RiskLevelAcl.tierFor(risk)).isEmpty();
    }

    @Test
    void unknownRiskIsRejectedInsteadOfGuessed() {
        assertThatIllegalArgumentException().isThrownBy(() -> RiskLevelAcl.tierFor("VeryLow"));
    }
}
