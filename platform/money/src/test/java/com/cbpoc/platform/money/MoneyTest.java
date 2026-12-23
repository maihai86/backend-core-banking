package com.cbpoc.platform.money;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static com.cbpoc.platform.money.Currency.USD;
import static com.cbpoc.platform.money.Currency.VND;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MoneyTest {

    @Test
    void addsAndSubtractsInSameCurrency() {
        assertThat(Money.of(1_000, VND).plus(Money.of(500, VND))).isEqualTo(Money.of(1_500, VND));
        Money negative = Money.of(100, VND).minus(Money.of(150, VND));
        assertThat(negative.minorUnits()).isEqualTo(-50);
        assertThat(negative.isPositive()).isFalse();
    }

    @Test
    void currencyMismatchIsAnError() {
        assertThatThrownBy(() -> Money.of(1, VND).plus(Money.of(1, USD)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("currency mismatch: VND vs USD");
    }

    @Test
    void overflowIsAnErrorNotAWrapAround() {
        assertThatThrownBy(() -> Money.of(Long.MAX_VALUE, VND).plus(Money.of(1, VND)))
                .isInstanceOf(ArithmeticException.class);
    }

    @Test
    void dailyInterestE6RoundsHalfUpToWholeVnd() {
        // 01 E6: 10,000,000 x 5% / 365 = 1,369.86 -> 1,370 VND
        assertThat(Money.ofMajor(new BigDecimal("1369.86"), VND, RoundingMode.HALF_UP))
                .isEqualTo(Money.of(1_370, VND));
    }

    @Test
    void usdUsesTwoMinorDigits() {
        assertThat(Money.ofMajor(new BigDecimal("10.005"), USD, RoundingMode.HALF_EVEN))
                .isEqualTo(Money.of(1_000, USD));
        assertThat(Money.of(1_000, USD).toMajor()).isEqualByComparingTo("10.00");
    }

    @Test
    void currencyIsRequired() {
        assertThatThrownBy(() -> Money.of(1, null)).isInstanceOf(NullPointerException.class);
    }
}
