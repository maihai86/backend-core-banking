package com.cbpoc.eod.domain;

import java.math.BigInteger;

/**
 * Interest of one account in one run (04, "carry"). Amounts are the difference between two rounded running totals, so
 * the entries of a period always add up to the rounded total of the period, however many days it has.
 */
public record Accrual(BigInteger openingUnits, BigInteger units, long posted, long capitalized) {

    /** ACT/365 with the rate in basis points: 365 days x 10,000. */
    public static final BigInteger UNITS_PER_VND = BigInteger.valueOf(3_650_000);

    public static Accrual of(BigInteger opening, BigInteger units, boolean capitalize) {
        BigInteger total = opening.add(units);
        long posted = Math.subtractExact(round(total), round(opening));
        // A negative total (back-value correction larger than the interest so far) stays in the carry.
        return new Accrual(opening, units, posted, capitalize ? Math.max(round(total), 0) : 0);
    }

    /** Opening of the next run. The fraction lost or won by rounding the capitalized amount is kept. */
    public BigInteger closingUnits() {
        return openingUnits.add(units).subtract(BigInteger.valueOf(capitalized).multiply(UNITS_PER_VND));
    }

    /** Half up towards positive infinity: a carry of exactly -0.5 must round to 0, as it was already paid out. */
    static long round(BigInteger units) {
        BigInteger[] qr = units.add(UNITS_PER_VND.shiftRight(1)).divideAndRemainder(UNITS_PER_VND);
        return (qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0]).longValueExact();
    }
}
