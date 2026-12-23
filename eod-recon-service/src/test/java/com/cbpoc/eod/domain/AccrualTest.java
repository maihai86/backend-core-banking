package com.cbpoc.eod.domain;

import java.math.BigInteger;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AccrualTest {

    static final BigInteger HALF = Accrual.UNITS_PER_VND.shiftRight(1);

    /** The worked example of 04: 10,000,000 VND at 5% for 30 days. */
    @Test
    void thirtyDaysAddUpToTheRoundedTotalOfThePeriod() {
        BigInteger daily = BigInteger.valueOf(10_000_000L * 500);
        var posted = new ArrayList<Long>();
        BigInteger carry = BigInteger.ZERO;
        Accrual last = null;
        for (int day = 1; day <= 30; day++) {
            last = Accrual.of(carry, daily, day == 30);
            posted.add(last.posted());
            carry = last.closingUnits();
        }
        assertThat(posted.subList(0, 4)).containsExactly(1_370L, 1_370L, 1_370L, 1_369L);
        assertThat(posted.stream().mapToLong(Long::longValue).sum()).isEqualTo(41_096);
        assertThat(last.capitalized()).isEqualTo(41_096);
    }

    @Test
    void theRoundingDifferenceOfACapitalizationIsCarriedAndNotPaidTwice() {
        var exactlyHalf = Accrual.of(BigInteger.ZERO, HALF, true);
        assertThat(exactlyHalf.posted()).isEqualTo(1);
        assertThat(exactlyHalf.capitalized()).isEqualTo(1);
        assertThat(exactlyHalf.closingUnits()).isEqualTo(HALF.negate());
        // The missing half arrives the next day: nothing more to pay.
        assertThat(Accrual.of(exactlyHalf.closingUnits(), HALF, false).posted()).isZero();
    }

    @Test
    void aCorrectionCanBeNegativeButIsNeverCapitalized() {
        var a = Accrual.of(BigInteger.ZERO, Accrual.UNITS_PER_VND.multiply(BigInteger.valueOf(-3)), true);
        assertThat(a.posted()).isEqualTo(-3);
        assertThat(a.capitalized()).isZero();
        assertThat(a.closingUnits()).isEqualTo(a.units());
    }
}
