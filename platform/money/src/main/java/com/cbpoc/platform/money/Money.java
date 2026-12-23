package com.cbpoc.platform.money;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/** Money as integer minor units (BIGINT in the DB) plus currency. No floating point anywhere. */
public record Money(long minorUnits, Currency currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
    }

    public static Money of(long minorUnits, Currency currency) {
        return new Money(minorUnits, currency);
    }

    /** Converts a major-unit amount (e.g. 10.005 USD) to minor units with an explicit rounding rule. */
    public static Money ofMajor(BigDecimal major, Currency currency, RoundingMode rounding) {
        Objects.requireNonNull(major, "major");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(rounding, "rounding");
        long minor = major.setScale(currency.exponent(), rounding)
                .movePointRight(currency.exponent())
                .longValueExact();
        return new Money(minor, currency);
    }

    public BigDecimal toMajor() {
        return BigDecimal.valueOf(minorUnits, currency.exponent());
    }

    public Money plus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(minorUnits, other.minorUnits), currency);
    }

    public Money minus(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(minorUnits, other.minorUnits), currency);
    }

    public boolean isPositive() {
        return minorUnits > 0;
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other");
        if (other.currency != currency) {
            throw new IllegalArgumentException("currency mismatch: " + currency + " vs " + other.currency);
        }
    }
}
