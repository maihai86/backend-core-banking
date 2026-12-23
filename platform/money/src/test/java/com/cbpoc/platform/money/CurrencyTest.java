package com.cbpoc.platform.money;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CurrencyTest {

    @Test
    void vndHasZeroMinorDigitsAndUsdHasTwo() {
        assertThat(Currency.of("VND").exponent()).isZero();
        assertThat(Currency.of("USD").exponent()).isEqualTo(2);
    }

    @Test
    void unknownOrLowercaseCodeIsRejected() {
        assertThatThrownBy(() -> Currency.of("XYZ"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("unsupported currency XYZ");
        assertThatThrownBy(() -> Currency.of("vnd")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullCodeIsRejected() {
        assertThatThrownBy(() -> Currency.of(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("currency code is required");
    }
}
